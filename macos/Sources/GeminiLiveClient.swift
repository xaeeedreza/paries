import Foundation

@MainActor
final class GeminiMacLiveClient: ObservableObject {
    static let voices = ["Puck", "Fenrir", "Achird", "Sadachbia", "fa-ir-csagent-1", "Charon"]

    @Published var connected = false
    @Published var statusLabel = "آماده اتصال"
    @Published var selectedVoice: String = UserDefaults.standard.string(forKey: "paries_voice") ?? "Puck"
    @Published var explainMode: Bool = UserDefaults.standard.object(forKey: "paries_explain") as? Bool ?? true
    @Published var messages: [(String, String)] = []
    @Published var recording = false

    private var ws: URLSessionWebSocketTask?
    private let audio = MacAudioEngine()
    private var userDisconnected = false
    private var resumeHandle: String?
    private var prevTurn = ""
    private var currTurn = ""
    private var hadNewInput = true
    private var suppressAudio = false

    var micMuted: Bool {
        get { audio.micMuted }
        set { audio.micMuted = newValue }
    }
    var speakerMuted: Bool {
        get { audio.speakerMuted }
        set { audio.speakerMuted = newValue; if newValue { audio.flushSpeaker() } }
    }

    init() {
        audio.onMicPcm16k = { [weak self] data in
            Task { @MainActor in self?.sendAudio(data) }
        }
    }

    func connect(isReconnect: Bool = false) {
        let key = KeychainVault.load()
        guard !key.isEmpty else { statusLabel = "کلید API وارد نشده"; return }
        userDisconnected = false
        statusLabel = isReconnect ? "در حال اتصال مجدد..." : "در حال اتصال..."
        let urlStr = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=\(key)"
        guard let url = URL(string: urlStr) else { return }
        let sock = URLSession.shared.webSocketTask(with: url)
        ws = sock
        sock.resume()
        sendJSON(buildSetup(isReconnect: isReconnect))
        receiveLoop(sock)
    }

    func disconnect() {
        userDisconnected = true
        ws?.cancel(with: .normalClosure, reason: nil)
        ws = nil
        audio.stop()
        connected = false
        statusLabel = "آماده اتصال"
    }

    func cycleVoice() {
        let idx = Self.voices.firstIndex(of: selectedVoice) ?? 0
        selectedVoice = Self.voices[(idx + 1) % Self.voices.count]
        UserDefaults.standard.set(selectedVoice, forKey: "paries_voice")
        if connected { disconnect(); connect() }
    }

    func sendText(_ text: String) {
        hadNewInput = true
        suppressAudio = false
        messages.append(("user", text))
        sendJSON(["realtimeInput": ["text": text]])
    }

    private func sendAudio(_ data: Data) {
        guard connected else { return }
        sendJSON(["realtimeInput": ["audio": ["data": data.base64EncodedString(), "mimeType": "audio/pcm;rate=16000"]]])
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
                    self.handle(text)
                    self.receiveLoop(sock)
                case .success:
                    self.receiveLoop(sock)
                case .failure(let err):
                    self.connected = false
                    self.ws = nil
                    if !self.userDisconnected {
                        self.resumeHandle = nil
                        try? await Task.sleep(nanoseconds: 800_000_000)
                        self.connect(isReconnect: false)
                    } else {
                        self.statusLabel = "قطع شد: \(err.localizedDescription)"
                    }
                }
            }
        }
    }

    private func handle(_ raw: String) {
        guard let data = raw.data(using: .utf8),
              let msg = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        if msg["setupComplete"] != nil {
            connected = true
            audio.start()
            statusLabel = "متصل · \(selectedVoice)"
            return
        }
        if let sru = msg["sessionResumptionUpdate"] as? [String: Any], sru["resumable"] as? Bool == true {
            resumeHandle = sru["newHandle"] as? String ?? resumeHandle
        }
        if msg["goAway"] != nil {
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
                let res = runTool(name, args)
                var fr: [String: Any] = ["id": id, "name": name, "response": res]
                if !explainMode { fr["scheduling"] = "SILENT" }
                sendJSON(["toolResponse": ["functionResponses": [fr]]])
            }
        }
        if let sc = msg["serverContent"] as? [String: Any] {
            if sc["interrupted"] as? Bool == true { audio.flushSpeaker(); currTurn = ""; suppressAudio = false }
            if let it = (sc["inputTranscription"] as? [String: Any])?["text"] as? String, !it.isEmpty {
                hadNewInput = true; suppressAudio = false
                messages.append(("user", it))
            }
            if let ot = (sc["outputTranscription"] as? [String: Any])?["text"] as? String, !ot.isEmpty {
                currTurn += ot
                if !hadNewInput && currTurn.count >= 18 && currTurn == prevTurn {
                    suppressAudio = true; audio.flushSpeaker(); return
                }
                if let last = messages.last, last.0 == "model" {
                    messages[messages.count - 1] = ("model", last.1 + ot)
                } else { messages.append(("model", ot)) }
            }
            if let parts = (sc["modelTurn"] as? [String: Any])?["parts"] as? [[String: Any]] {
                for p in parts {
                    if let b64 = (p["inlineData"] as? [String: Any])?["data"] as? String,
                       let pcm = Data(base64Encoded: b64), !suppressAudio {
                        audio.playPcm24k(pcm)
                    }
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
        case "run_shell":
            let r = MacAutomation.runShell(args["command"] as? String ?? "")
            return ["ok": r.ok, "stdout": r.stdout, "stderr": r.stderr]
        case "run_applescript":
            let r = MacAutomation.runAppleScript(args["script"] as? String ?? "")
            return ["ok": r.ok, "output": r.output]
        case "save_screenshot":
            return ["ok": true, "path": MacAutomation.saveScreenshot()]
        case "screen_record":
            let r = MacAutomation.toggleScreenRecording()
            recording = r.recording
            return ["ok": true, "recording": r.recording, "path": r.path]
        default:
            return ["ok": false, "error": "Unknown tool: \(name)"]
        }
    }

    private func buildSetup(isReconnect: Bool) -> [String: Any] {
        let sys = "You are Paries (پریس), a fast friendly teenage-boy macOS voice assistant. Mirror Persian/English. Execute tools silently/completely; confirm briefly once; never repeat yourself."
        let tools: [[String: Any]] = [
            ["name": "open_app", "description": "Focus or launch a macOS app (no duplicates).", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["target": ["type": "STRING"]], "required": ["target"]]],
            ["name": "run_shell", "description": "Run zsh shell command silently on macOS.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["command": ["type": "STRING"]], "required": ["command"]]],
            ["name": "run_applescript", "description": "Run AppleScript via osascript.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": ["script": ["type": "STRING"]], "required": ["script"]]],
            ["name": "save_screenshot", "description": "Save macOS screenshot to Movies/Paries.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": [:]]],
            ["name": "screen_record", "description": "Toggle macOS screen recording.", "behavior": "NON_BLOCKING", "parameters": ["type": "OBJECT", "properties": [:]]],
        ]
        var setup: [String: Any] = [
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
        ]
        _ = setup["model"]
        return ["setup": setup]
    }
}
