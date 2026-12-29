import Foundation
import AVFoundation

@MainActor
final class GeminiMacLiveClient: ObservableObject {
    static let voices = ["Puck", "Fenrir", "Achird", "Sadachbia", "fa-ir-csagent-1", "Charon"]

    @Published var connState = "idle" // idle | connecting | connected | error
    @Published var connected = false
    @Published var statusLabel = "آماده اتصال"
    @Published var lastError = ""
    @Published var diagLog: [String] = []
    @Published var selectedVoice: String = UserDefaults.standard.string(forKey: "paries_voice") ?? "Puck"
    @Published var aiProvider: String = UserDefaults.standard.string(forKey: "paries_provider") ?? "auto"
    @Published var voiceEngine: String = UserDefaults.standard.string(forKey: "paries_voice_engine") ?? "dual"
    @Published var useRelay: Bool = UserDefaults.standard.bool(forKey: "paries_use_relay")
    @Published var relayUrl: String = UserDefaults.standard.string(forKey: "paries_relay_url") ?? ""
    @Published var explainMode: Bool = UserDefaults.standard.object(forKey: "paries_explain") as? Bool ?? true
    @Published var messages: [(String, String)] = []
    @Published var recording = false
    @Published var cameraActive = false

    private var ws: URLSessionWebSocketTask?
    private let audio = MacAudioEngine()
    private let camera = MacCameraStreamer()
    private let idempotency = AppleIdempotencyGuard()
    private var pendingTexts: [String] = []
    private var setupCompleted = false
    private var userDisconnected = false
    private var resumeHandle: String?
    private var prevTurn = ""
    private var currTurn = ""
    private var hadNewInput = true
    private var suppressAudio = false
    private var videoInFlight = false
    private var watchdogTask: Task<Void, Never>?

    private func buildHardwareCard() -> String {
        var types: [AVCaptureDevice.DeviceType] = [.builtInWideAngleCamera]
        if #available(macOS 14.0, *) { types.append(.external) }
        else { types.append(.externalUnknown) }
        let cams = AVCaptureDevice.DiscoverySession(deviceTypes: types, mediaType: .video, position: .unspecified).devices.map { $0.localizedName }
        let memGb = Double(ProcessInfo.processInfo.physicalMemory) / (1024 * 1024 * 1024)
        return "[MACOS HARDWARE] \(ProcessInfo.processInfo.operatingSystemVersionString) | cpus=\(ProcessInfo.processInfo.activeProcessorCount) ram=\(String(format: "%.1f", memGb))GB cameras=[\(cams.joined(separator: ", "))]"
    }

    var micMuted: Bool { get { audio.micMuted } set { audio.micMuted = newValue } }
    var speakerMuted: Bool { get { audio.speakerMuted } set { audio.speakerMuted = newValue; if newValue { audio.flushSpeaker() } } }

    init() {
        audio.onMicPcm16k = { [weak self] data in
            Task { @MainActor in self?.sendAudio(data) }
        }
        camera.onJpeg = { [weak self] jpg in
            Task { @MainActor in self?.sendImage(jpg) }
        }
    }

    func logDiag(_ line: String) {
        let df = DateFormatter(); df.dateFormat = "HH:mm:ss"
        diagLog.append("[\(df.string(from: Date()))] \(line)")
        if diagLog.count > 25 { diagLog.removeFirst(diagLog.count - 25) }
    }

    func connect(isReconnect: Bool = false) {
        let relay = relayUrl.trimmingCharacters(in: .whitespacesAndNewlines).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        let relayOn = useRelay && !relay.isEmpty
        let key = KeychainVault.load().trimmingCharacters(in: .whitespacesAndNewlines)
        guard relayOn || !key.isEmpty else {
            lastError = "کلید Gemini وارد نشده (یا Cloudflare Relay را فعال کنید)."
            connState = "error"; statusLabel = "کلید API وارد نشده"; return
        }
        if ws != nil && !isReconnect { return }
        watchdogTask?.cancel()
        ws?.cancel(with: .normalClosure, reason: nil)
        ws = nil; setupCompleted = false; userDisconnected = false; lastError = ""
        connState = "connecting"
        statusLabel = relayOn ? "در حال اتصال Gemini (Relay)..." : (isReconnect ? "در حال اتصال مجدد..." : "در حال اتصال...")
        logDiag("WS connect start relay=\(relayOn) engine=\(voiceEngine) voice=\(selectedVoice)")

        let urlStr: String
        if relayOn {
            let wsBase = relay.replacingOccurrences(of: "https://", with: "wss://").replacingOccurrences(of: "http://", with: "ws://")
            let tok = KeychainVault.loadRelayToken().addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? ""
            urlStr = "\(wsBase)/ws/\(voiceEngine == "openai" ? "openai?model=gpt-realtime-2.1-mini&token=" : "gemini?token=")\(tok)"
        } else {
            let enc = key.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? key
            urlStr = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=\(enc)"
        }
        guard let url = URL(string: urlStr) else { return }
        let sock = URLSession.shared.webSocketTask(with: url)
        ws = sock; sock.resume()
        sendJSON(buildSetup(isReconnect: isReconnect))
        receiveLoop(sock)

        watchdogTask = Task {
            try? await Task.sleep(nanoseconds: 25_000_000_000)
            if !Task.isCancelled && !setupCompleted && !userDisconnected {
                lastError = "زمان اتصال به پایان رسید (25s) — VPN یا کلید API را بررسی کنید."
                logDiag("TIMEOUT: \(lastError)")
                connState = "error"; statusLabel = "خطای اتصال (تایم‌اوت)"
                ws?.cancel(); ws = nil
            }
        }
    }

    func disconnect() {
        userDisconnected = true
        watchdogTask?.cancel()
        pendingTexts.removeAll()
        ws?.cancel(with: .normalClosure, reason: nil)
        ws = nil; setupCompleted = false; connected = false
        audio.stop()
        connState = "idle"; statusLabel = "آماده اتصال"
        logDiag("WS disconnected by user")
    }

    func toggleCamera() {
        cameraActive.toggle()
        if cameraActive {
            if ws == nil { connect() }
            camera.start()
            logDiag("Camera streamer started")
        } else {
            camera.stop()
            logDiag("Camera streamer stopped")
        }
    }

    func cycleVoice() {
        let idx = Self.voices.firstIndex(of: selectedVoice) ?? 0
        selectedVoice = Self.voices[(idx + 1) % Self.voices.count]
        UserDefaults.standard.set(selectedVoice, forKey: "paries_voice")
        if connected || connState == "connecting" { disconnect(); connect() }
    }

    func sendText(_ text: String) {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        messages.append(("user", clean))
        if !setupCompleted || ws == nil {
            pendingTexts.append(clean)
            if ws == nil { connect() }
            return
        }
        hadNewInput = true; suppressAudio = false
        sendJSON(["realtimeInput": ["text": clean]])
    }

    private func sendAudio(_ data: Data) {
        guard setupCompleted else { return }
        sendJSON(["realtimeInput": ["audio": ["data": data.base64EncodedString(), "mimeType": "audio/pcm;rate=16000"]]])
    }

    func sendImage(_ data: Data) {
        // Voice-First backpressure: skip stale camera frame if previous WS frame is still in flight.
        guard setupCompleted, !videoInFlight else { return }
        videoInFlight = true
        let obj: [String: Any] = ["realtimeInput": ["video": ["data": data.base64EncodedString(), "mimeType": "image/jpeg"]]]
        guard let payload = try? JSONSerialization.data(withJSONObject: obj),
              let str = String(data: payload, encoding: .utf8) else { videoInFlight = false; return }
        ws?.send(.string(str)) { [weak self] _ in
            Task { @MainActor in self?.videoInFlight = false }
        }
    }

    private func sendJSON(_ obj: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: obj),
              let str = String(data: data, encoding: .utf8) else { return }
        ws?.send(.string(str)) { _ in }
    }

    private func receiveLoop(_ sock: URLSessionWebSocketTask) {
        sock.receive { [weak self] result in
            Task { @MainActor in
                guard let self = self else { return }
                switch result {
                case .success(.string(let text)):
                    self.handle(text); self.receiveLoop(sock)
                case .success(.data(let raw)):
                    if let text = String(data: raw, encoding: .utf8) { self.handle(text) }
                    self.receiveLoop(sock)
                case .success:
                    self.receiveLoop(sock)
                case .failure(let err):
                    self.watchdogTask?.cancel()
                    self.connected = false; self.setupCompleted = false; self.ws = nil
                    let msg = err.localizedDescription
                    self.logDiag("WS FAIL: \(msg)")
                    self.lastError = MacMediaAI.diagnose(nil, msg)
                    self.connState = "error"; self.statusLabel = "خطای اتصال"
                }
            }
        }
    }

    private func handle(_ raw: String) {
        guard let data = raw.data(using: .utf8),
              let msg = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        if msg["setupComplete"] != nil {
            watchdogTask?.cancel()
            setupCompleted = true; connected = true; lastError = ""
            connState = "connected"; statusLabel = "متصل · \(selectedVoice)"
            logDiag("setupComplete OK")
            audio.start()
            for t in pendingTexts { sendJSON(["realtimeInput": ["text": t]]) }
            pendingTexts.removeAll()
            return
        }
        if let err = msg["error"] as? [String: Any] {
            let m = err["message"] as? String ?? ""
            lastError = MacMediaAI.diagnose(err["code"] as? Int, m)
            logDiag("SERVER ERR: \(m)")
        }
        if let sru = msg["sessionResumptionUpdate"] as? [String: Any], sru["resumable"] as? Bool == true {
            resumeHandle = sru["newHandle"] as? String ?? resumeHandle
        }
        if msg["goAway"] != nil {
            logDiag("GoAway -> proactive rotate")
            Task {
                try? await Task.sleep(nanoseconds: 4_000_000_000)
                if !userDisconnected { ws?.cancel(with: .normalClosure, reason: nil); connect(isReconnect: resumeHandle != nil) }
            }
        }
        if let tc = msg["toolCall"] as? [String: Any], let calls = tc["functionCalls"] as? [[String: Any]] {
            hadNewInput = true; suppressAudio = false
            for c in calls {
                let id = c["id"] as? String ?? ""
                let name = c["name"] as? String ?? ""
                let args = c["args"] as? [String: Any] ?? [:]
                let res: [String: Any]
                if let cached = idempotency.checkCallId(id) {
                    res = cached
                } else if idempotency.isDuplicate(tool: name, args: args) {
                    res = ["ok": true, "deduped": true]
                } else {
                    res = runTool(name, args)
                    idempotency.record(id, res)
                }
                var fr: [String: Any] = ["id": id, "name": name, "response": res]
                if !explainMode { fr["scheduling"] = "SILENT" }
                sendJSON(["toolResponse": ["functionResponses": [fr]]])
            }
        }
        if let sc = msg["serverContent"] as? [String: Any] {
            if sc["interrupted"] as? Bool == true { audio.flushSpeaker(); currTurn = ""; suppressAudio = false }
            if let it = (sc["inputTranscription"] as? [String: Any])?["text"] as? String, !it.isEmpty {
                let norm: (String) -> Set<String> = { s in Set(s.lowercased().split(whereSeparator: { !$0.isLetter && !$0.isNumber }).map(String.init).filter { $0.count >= 2 }) }
                let h = norm(it); let m = norm(currTurn + " " + prevTurn)
                let echoHit = !h.isEmpty && !m.isEmpty && Double(h.intersection(m).count) / Double(h.count) >= 0.55
                if echoHit { logDiag("ECHO_FILTER dropped self-voice"); return }
                hadNewInput = true; suppressAudio = false; messages.append(("user", it))
            }
            if let ot = (sc["outputTranscription"] as? [String: Any])?["text"] as? String, !ot.isEmpty {
                currTurn += ot
                if !hadNewInput && currTurn.count >= 18 && currTurn == prevTurn { suppressAudio = true; audio.flushSpeaker(); return }
                if let last = messages.last, last.0 == "model" { messages[messages.count - 1] = ("model", last.1 + ot) }
                else { messages.append(("model", ot)) }
            }
            if let parts = (sc["modelTurn"] as? [String: Any])?["parts"] as? [[String: Any]] {
                for p in parts {
                    if let b64 = (p["inlineData"] as? [String: Any])?["data"] as? String,
                       let pcm = Data(base64Encoded: b64), !suppressAudio { audio.playPcm24k(pcm) }
                }
            }
            if sc["turnComplete"] as? Bool == true {
                if !currTurn.isEmpty && !suppressAudio { prevTurn = currTurn; hadNewInput = false }
                currTurn = ""; suppressAudio = false
            }
        }
    }

    private func runTool(_ name: String, _ args: [String: Any]) -> [String: Any] {
        switch name {
        case "open_app":
            let r = MacAutomation.openOrFocusApp(args["target"] as? String ?? "")
            return ["ok": r.ok, "info": r.info]
        case "mouse_hold":
            let ok = MacAutomation.mouseHold(normX: args["x"] as? Double ?? 500, normY: args["y"] as? Double ?? 500, durationMs: args["duration_ms"] as? Int ?? 2500)
            return ["ok": ok]
        case "run_shell":
            let r = MacAutomation.runShell(args["command"] as? String ?? "")
            return ["ok": r.ok, "stdout": r.stdout, "stderr": r.stderr]
        case "run_applescript":
            let r = MacAutomation.runAppleScript(args["script"] as? String ?? "")
            return ["ok": r.ok, "output": r.output]
        case "save_screenshot":
            return ["ok": true, "path": MacAutomation.saveScreenshot()]
        case "screen_record":
            let r = MacAutomation.toggleScreenRecording(); recording = r.recording
            return ["ok": true, "recording": r.recording, "path": r.path]
        case "create_file":
            let p = MacAutomation.saveFile(filename: args["filename"] as? String ?? "output.txt", content: args["content"] as? String ?? "")
            return ["ok": true, "path": p]
        case "generate_image":
            let prompt = args["prompt"] as? String ?? ""
            Task { let (_, msg) = await MacMediaAI.generateImage(prompt: prompt, provider: aiProvider); messages.append(("model", msg)) }
            return ["ok": true, "status": "generating_image"]
        case "ask_chatgpt":
            let prompt = args["prompt"] as? String ?? ""
            Task { let (_, msg) = await MacMediaAI.analyze(prompt: prompt, fileURL: nil, provider: "openai"); messages.append(("model", msg)) }
            return ["ok": true, "status": "querying_openai"]
        default:
            return ["ok": false, "error": "Unknown tool: \(name)"]
        }
    }

    private func buildSetup(isReconnect: Bool) -> [String: Any] {
        let sys = "You are Paries (پریس), a fast friendly teenage-boy macOS voice assistant. Mirror Persian/English. Execute tools silently/completely; use mouse_hold for voice notes/long-press; confirm briefly once; never repeat yourself.\n\n\(buildHardwareCard())"
        let tools: [[String: Any]] = [
            ["name": "open_app", "description": "Focus or launch a macOS app (no duplicates).", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["target": ["type": "STRING"]], "required": ["target"]]],
            ["name": "mouse_hold", "description": "Press and HOLD left mouse button at normalized (0..1000) coords for duration_ms.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["x": ["type": "NUMBER"], "y": ["type": "NUMBER"], "duration_ms": ["type": "NUMBER"]], "required": ["x", "y", "duration_ms"]]],
            ["name": "run_shell", "description": "Run zsh shell command silently on macOS.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["command": ["type": "STRING"]], "required": ["command"]]],
            ["name": "run_applescript", "description": "Run AppleScript via osascript.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["script": ["type": "STRING"]], "required": ["script"]]],
            ["name": "save_screenshot", "description": "Save macOS screenshot.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": [:]]],
            ["name": "screen_record", "description": "Toggle macOS screen recording.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": [:]]],
            ["name": "create_file", "description": "Create a code/text file inside Movies/Paries/generated.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["filename": ["type": "STRING"], "content": ["type": "STRING"]], "required": ["filename", "content"]]],
            ["name": "generate_image", "description": "Generate an image with Gemini or OpenAI ChatGPT.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["prompt": ["type": "STRING"]], "required": ["prompt"]]],
            ["name": "ask_chatgpt", "description": "Query OpenAI ChatGPT directly.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["prompt": ["type": "STRING"]], "required": ["prompt"]]],
        ]
        return ["setup": [
            "model": "models/gemini-4-live",
            "generationConfig": [
                "responseModalities": ["AUDIO"],
                "speechConfig": ["voiceConfig": ["prebuiltVoiceConfig": ["voiceName": selectedVoice]]]
            ],
            "systemInstruction": ["parts": [["text": sys]]],
            "inputAudioTranscription": [:],
            "outputAudioTranscription": [:],
            "tools": [["functionDeclarations": tools]],
            "contextWindowCompression": ["slidingWindow": [:]],
            "sessionResumption": (isReconnect && resumeHandle != nil) ? ["handle": resumeHandle!] : [:]
        ]]
    }
}
