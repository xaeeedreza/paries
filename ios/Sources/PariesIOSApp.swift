import SwiftUI
import AVFoundation
import ReplayKit
import UniformTypeIdentifiers

@MainActor
final class GeminiIOSLiveClient: ObservableObject {
    static let voices = ["Puck", "Fenrir", "Achird", "Sadachbia", "fa-ir-csagent-1", "Charon"]

    @Published var connState = "idle"
    @Published var connected = false
    @Published var statusLabel = "آماده اتصال"
    @Published var lastError = ""
    @Published var diagLog: [String] = []
    @Published var selectedVoice: String = UserDefaults.standard.string(forKey: "paries_voice") ?? "Puck"
    @Published var aiProvider: String = UserDefaults.standard.string(forKey: "paries_provider") ?? "auto"
    @Published var voiceEngine: String = UserDefaults.standard.string(forKey: "paries_voice_engine") ?? "dual"
    @Published var useRelay: Bool = UserDefaults.standard.bool(forKey: "paries_use_relay")
    @Published var relayUrl: String = UserDefaults.standard.string(forKey: "paries_relay_url") ?? ""
    @Published var keepAliveBackground: Bool = UserDefaults.standard.object(forKey: "paries_keep_bg") as? Bool ?? true
    @Published var explainMode: Bool = true
    @Published var recording = false
    @Published var cameraActive = false
    @Published var cameraPreview: UIImage?
    @Published var generatedPreview: UIImage?
    @Published var messages: [(String, String)] = []

    private var ws: URLSessionWebSocketTask?
    private let audio = IOSAudioEngine()
    private let camera = IOSCameraStreamer()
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
        let cams = AVCaptureDevice.DiscoverySession(deviceTypes: [.builtInWideAngleCamera, .builtInUltraWideCamera, .builtInTelephotoCamera], mediaType: .video, position: .unspecified).devices.map { $0.localizedName }
        let memGb = Double(ProcessInfo.processInfo.physicalMemory) / (1024 * 1024 * 1024)
        let lowPower = ProcessInfo.processInfo.isLowPowerModeEnabled
        return "[IOS HARDWARE] \(UIDevice.current.model) iOS \(UIDevice.current.systemVersion) | cpus=\(ProcessInfo.processInfo.activeProcessorCount) ram=\(String(format: "%.1f", memGb))GB lowPower=\(lowPower) cameras=[\(cams.joined(separator: ", "))]"
    }

    var micMuted: Bool { get { audio.micMuted } set { audio.micMuted = newValue } }
    var speakerMuted: Bool { get { audio.speakerMuted } set { audio.speakerMuted = newValue; if newValue { audio.flushSpeaker() } } }

    init() {
        audio.onMicPcm16k = { [weak self] data in
            Task { @MainActor in self?.sendAudio(data) }
        }
        camera.onFrame = { [weak self] jpg, img in
            Task { @MainActor in
                self?.cameraPreview = img
                self?.sendImage(jpg)
            }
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
        watchdogTask?.cancel(); ws?.cancel(); ws = nil; setupCompleted = false; userDisconnected = false; lastError = ""
        connState = "connecting"
        statusLabel = relayOn ? "در حال اتصال (Relay)..." : "در حال اتصال..."
        logDiag("WS connect start relay=\(relayOn) engine=\(voiceEngine)")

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
        let setup: [String: Any] = [
            "setup": [
                "model": "models/gemini-4-live",
                "generationConfig": [
                    "responseModalities": ["AUDIO"],
                    "speechConfig": ["voiceConfig": ["prebuiltVoiceConfig": ["voiceName": selectedVoice]]]
                ],
                "systemInstruction": ["parts": [["text": "You are Paries (پریس), a fast friendly teenage-boy iOS voice assistant. Mirror Persian/English cleanly and never repeat yourself.\n\n\(buildHardwareCard())"]]],
                "inputAudioTranscription": [:],
                "outputAudioTranscription": [:],
                "contextWindowCompression": ["slidingWindow": [:]],
                "sessionResumption": (isReconnect && resumeHandle != nil) ? ["handle": resumeHandle!] : [:]
            ]
        ]
        sendJSON(setup)
        receiveLoop(sock)
        watchdogTask = Task {
            try? await Task.sleep(nanoseconds: 25_000_000_000)
            if !Task.isCancelled && !setupCompleted && !userDisconnected {
                lastError = "زمان اتصال به پایان رسید (25s) — VPN یا کلید API را بررسی کنید."
                logDiag("TIMEOUT")
                connState = "error"; statusLabel = "خطای اتصال (تایم‌اوت)"
                ws?.cancel(); ws = nil
            }
        }
    }

    func disconnect() {
        userDisconnected = true; watchdogTask?.cancel(); pendingTexts.removeAll()
        ws?.cancel(with: .normalClosure, reason: nil); ws = nil; setupCompleted = false
        audio.stop(); connected = false; connState = "idle"; statusLabel = "آماده اتصال"
        logDiag("Disconnected by user")
    }

    func toggleCamera() {
        cameraActive.toggle()
        if cameraActive {
            if ws == nil { connect() }
            camera.start(front: false); logDiag("Camera started")
        } else {
            camera.stop(); cameraPreview = nil; logDiag("Camera stopped")
        }
    }

    func flipCamera() { _ = camera.flip() }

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

    func toggleRecording() {
        let rec = RPScreenRecorder.shared()
        if recording { rec.stopRecording { _, _ in Task { @MainActor in self.recording = false } } }
        else { rec.startRecording { err in Task { @MainActor in self.recording = (err == nil) } } }
    }

    private func sendAudio(_ data: Data) {
        guard setupCompleted else { return }
        sendJSON(["realtimeInput": ["audio": ["data": data.base64EncodedString(), "mimeType": "audio/pcm;rate=16000"]]])
    }

    private func sendImage(_ data: Data) {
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
        sock.receive { [weak self] res in
            Task { @MainActor in
                guard let self = self else { return }
                switch res {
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
                    self.lastError = IOSMediaAI.diagnose(nil, err.localizedDescription)
                    self.logDiag("WS FAIL: \(err.localizedDescription)")
                    self.connState = "error"; self.statusLabel = "خطای اتصال"
                }
            }
        }
    }

    private func handle(_ raw: String) {
        guard let data = raw.data(using: .utf8),
              let msg = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
        if msg["setupComplete"] != nil {
            watchdogTask?.cancel(); setupCompleted = true; connected = true; lastError = ""
            connState = "connected"; statusLabel = "متصل · \(selectedVoice)"
            logDiag("setupComplete OK")
            audio.start(keepAliveBackground: keepAliveBackground)
            for t in pendingTexts { sendJSON(["realtimeInput": ["text": t]]) }
            pendingTexts.removeAll()
            return
        }
        if let err = msg["error"] as? [String: Any] {
            let m = err["message"] as? String ?? ""
            lastError = IOSMediaAI.diagnose(err["code"] as? Int, m)
            logDiag("ERR: \(m)")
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
}

@main
struct PariesIOSApp: App {
    @StateObject private var live = GeminiIOSLiveClient()
    var body: some Scene {
        WindowGroup {
            PariesIOSView(live: live)
                .environment(\.layoutDirection, .rightToLeft)
                .onReceive(NotificationCenter.default.publisher(for: .pariesQuickConnect)) { _ in
                    if !live.connected && live.connState != "connecting" { live.connect() }
                }
        }
    }
}

struct PariesIOSView: View {
    @ObservedObject var live: GeminiIOSLiveClient
    @State private var draft = ""
    @State private var gemKey = KeychainVault.load()
    @State private var oaiKey = KeychainVault.loadOpenAI()
    @State private var claudeKey = KeychainVault.loadClaude()
    @State private var claudeMsg = ""
    @State private var relayToken = KeychainVault.loadRelayToken()
    @State private var relayMsg = ""
    @State private var gemMsg = ""
    @State private var oaiMsg = ""
    @State private var showKey = false
    @State private var showSettings = false
    @State private var showGuide = false
    @State private var showImporter = false
    @State private var attachedURL: URL?
    @State private var orbExpanded = false
    @State private var orbVisible = true

    var body: some View {
        ZStack(alignment: .bottomTrailing) {
            LinearGradient(colors: [Color(red: 0.04, green: 0.24, blue: 0.52), Color(red: 0.02, green: 0.13, blue: 0.30)], startPoint: .top, endPoint: .bottom).ignoresSafeArea()
            VStack(spacing: 10) {
                HStack {
                    Text("پریس · iOS v5.2.0").font(.headline).foregroundStyle(.white)
                    Spacer()
                    Circle().fill(live.connState == "connected" ? Color.green : live.connState == "connecting" ? Color.orange : live.connState == "error" ? Color.red : Color.gray).frame(width: 8, height: 8)
                    Text(live.statusLabel).font(.caption).foregroundStyle(.cyan).lineLimit(1)
                    Button { showSettings.toggle() } label: { Image(systemName: "gearshape.fill").foregroundStyle(.white) }
                }
                if showSettings {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 8) {
                            Text("کلید Gemini (AIza... یا AQ....)").font(.caption.bold()).foregroundStyle(.white)
                            if showKey { TextField("Gemini Key", text: $gemKey).textFieldStyle(.roundedBorder) }
                            else { SecureField("Gemini Key", text: $gemKey).textFieldStyle(.roundedBorder) }
                            HStack {
                                Button("✓ ذخیره") {
                                    KeychainVault.save(gemKey)
                                    gemMsg = "✓ ذخیره شد — در حال تست..."
                                    Task { let (ok, m) = await IOSMediaAI.testGeminiKey(gemKey); gemMsg = "\(ok ? "✓" : "✗") \(m)" }
                                }.buttonStyle(.borderedProminent)
                                Button("🔍 تست") { Task { let (ok, m) = await IOSMediaAI.testGeminiKey(gemKey); gemMsg = "\(ok ? "✓" : "✗") \(m)" } }.buttonStyle(.bordered)
                                Button(showKey ? "مخفی" : "نمایش") { showKey.toggle() }.font(.caption)
                            }
                            if !gemMsg.isEmpty { Text(gemMsg).font(.caption).foregroundStyle(gemMsg.hasPrefix("✓") ? .green : .red) }

                            Text("کلید OpenAI / ChatGPT (sk-...)").font(.caption.bold()).foregroundStyle(.white)
                            SecureField("OpenAI Key", text: $oaiKey).textFieldStyle(.roundedBorder)
                            HStack {
                                Button("✓ ذخیره ChatGPT") {
                                    KeychainVault.saveOpenAI(oaiKey)
                                    Task { let (ok, m) = await IOSMediaAI.testOpenAIKey(oaiKey); oaiMsg = "\(ok ? "✓" : "✗") \(m)" }
                                }.buttonStyle(.bordered)
                                Button("🔍 تست") { Task { let (ok, m) = await IOSMediaAI.testOpenAIKey(oaiKey); oaiMsg = "\(ok ? "✓" : "✗") \(m)" } }.buttonStyle(.bordered)
                            }
                            if !oaiMsg.isEmpty { Text(oaiMsg).font(.caption).foregroundStyle(oaiMsg.hasPrefix("✓") ? .green : .red) }
                            Picker("موتور:", selection: $live.aiProvider) {
                                Text("خودکار").tag("auto"); Text("Gemini").tag("gemini"); Text("Claude").tag("claude"); Text("GPT").tag("openai")
                            }.pickerStyle(.segmented).onChange(of: live.aiProvider) { _, v in UserDefaults.standard.set(v, forKey: "paries_provider") }
                            Text("کلید Claude / Anthropic (sk-ant-...)").font(.caption.bold()).foregroundStyle(.white)
                            SecureField("Claude Key", text: $claudeKey).textFieldStyle(.roundedBorder)
                            HStack {
                                Button("✓ ذخیره Claude") {
                                    KeychainVault.saveClaude(claudeKey)
                                    Task { let (ok, m) = await IOSMediaAI.testClaudeKey(claudeKey); claudeMsg = "\(ok ? "✓" : "✗") \(m)" }
                                }.buttonStyle(.bordered)
                                Button("🔍 تست Claude") { Task { let (ok, m) = await IOSMediaAI.testClaudeKey(claudeKey); claudeMsg = "\(ok ? "✓" : "✗") \(m)" } }.buttonStyle(.bordered)
                            }
                            if !claudeMsg.isEmpty { Text(claudeMsg).font(.caption).foregroundStyle(claudeMsg.hasPrefix("✓") ? .green : .red) }

                            Toggle("فعال‌ماندن صدای پس‌زمینه", isOn: $live.keepAliveBackground).foregroundStyle(.white)
                            Toggle("Cloudflare Relay (بدون فیلترشکن)", isOn: $live.useRelay).foregroundStyle(.white)
                                .onChange(of: live.useRelay) { _, v in UserDefaults.standard.set(v, forKey: "paries_use_relay"); UserDefaults.standard.set(v, forKey: "use_relay") }
                            TextField("https://paries-relay.YOUR.workers.dev", text: $live.relayUrl).textFieldStyle(.roundedBorder)
                            SecureField("RELAY_TOKEN", text: $relayToken).textFieldStyle(.roundedBorder)
                            Button("ذخیره و تست Relay") {
                                UserDefaults.standard.set(live.relayUrl, forKey: "paries_relay_url")
                                UserDefaults.standard.set(live.relayUrl, forKey: "relay_url")
                                KeychainVault.saveRelayToken(relayToken)
                                Task {
                                    guard let u = URL(string: live.relayUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/ ")) + "/health") else { relayMsg = "✗ آدرس نامعتبر"; return }
                                    if let (_, r) = try? await URLSession.shared.data(from: u), (r as? HTTPURLResponse)?.statusCode == 200 { relayMsg = "✓ Relay متصل" }
                                    else { relayMsg = "✗ Relay پاسخ نداد" }
                                }
                            }.buttonStyle(.bordered)
                            if !relayMsg.isEmpty { Text(relayMsg).font(.caption).foregroundStyle(relayMsg.hasPrefix("✓") ? .green : .red) }
                            Button("تغییر صدا: \(live.selectedVoice)") { live.cycleVoice() }.foregroundStyle(.cyan)
                            Button("راهنمای مجوزها و Action Button") { showGuide = true }.foregroundStyle(.yellow)
                            Text("🩺 لاگ:\n" + live.diagLog.suffix(6).joined(separator: "\n")).font(.system(size: 10, design: .monospaced)).foregroundStyle(.cyan)
                        }.padding(12)
                    }.frame(maxHeight: 280).background(Color.white.opacity(0.12)).cornerRadius(16)
                }

                if !live.lastError.isEmpty {
                    Text("⚠️ \(live.lastError)").font(.caption).foregroundStyle(.yellow).padding(8).frame(maxWidth: .infinity, alignment: .leading).background(Color.red.opacity(0.35)).cornerRadius(10)
                }

                HStack(spacing: 8) {
                    Button(live.connState == "connected" ? "قطع تماس" : live.connState == "connecting" ? "لغو اتصال..." : "شروع تماس صوتی") {
                        if live.connected || live.connState == "connecting" { live.disconnect() } else { live.connect() }
                    }.buttonStyle(.borderedProminent)
                    Button(live.cameraActive ? "📷 دوربین✓" : "📷 دوربین") { live.toggleCamera() }.buttonStyle(.bordered)
                    if !orbVisible { Button("🫧") { orbVisible = true }.buttonStyle(.bordered) }
                }

                if let camImg = live.cameraPreview, live.cameraActive {
                    ZStack(alignment: .bottomTrailing) {
                        Image(uiImage: camImg).resizable().scaledToFill().frame(height: 120).clipped().cornerRadius(12)
                        Button("🔄") { live.flipCamera() }.padding(6).background(Color.black.opacity(0.6)).clipShape(Circle()).padding(6)
                    }
                }
                if let genImg = live.generatedPreview {
                    ZStack(alignment: .topTrailing) {
                        Image(uiImage: genImg).resizable().scaledToFill().frame(height: 120).clipped().cornerRadius(12)
                        Button("✕") { live.generatedPreview = nil }.padding(6).background(Color.black.opacity(0.6)).clipShape(Circle()).padding(6)
                    }
                }

                ScrollView {
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(Array(live.messages.enumerated()), id: \.offset) { _, m in
                            Text(m.1).foregroundStyle(.white).padding(8)
                                .background(m.0 == "user" ? Color.cyan.opacity(0.28) : Color.green.opacity(0.22)).cornerRadius(10)
                        }
                    }.frame(maxWidth: .infinity, alignment: .leading)
                }.background(Color.black.opacity(0.25)).cornerRadius(14)

                if let u = attachedURL {
                    HStack { Text("📎 \(u.lastPathComponent)").font(.caption).foregroundStyle(.cyan); Spacer(); Button("حذف") { attachedURL = nil }.font(.caption) }
                }
                HStack(spacing: 6) {
                    Button("📎") { showImporter = true }
                    Button("🎨") {
                        let p = draft.isEmpty ? "تصویر مدرن حرفه‌ای" : draft; draft = ""
                        live.messages.append(("user", "🎨 \(p)"))
                        Task {
                            let (_, m, img) = await IOSMediaAI.generateImage(prompt: p, provider: live.aiProvider)
                            if let i = img { live.generatedPreview = i }
                            live.messages.append(("model", m))
                        }
                    }
                    TextField("فرمان یا پرامپت...", text: $draft).textFieldStyle(.roundedBorder)
                    Button("ارسال") {
                        let t = draft; draft = ""
                        if let u = attachedURL {
                            attachedURL = nil; live.messages.append(("user", "📎 \(u.lastPathComponent)\n\(t)"))
                            Task { let (_, m) = await IOSMediaAI.analyze(prompt: t, fileURL: u, provider: live.aiProvider); live.messages.append(("model", m)) }
                        } else if (live.aiProvider == "openai" || live.aiProvider == "claude") && !t.isEmpty {
                            live.messages.append(("user", t))
                            Task { let (_, m) = await IOSMediaAI.analyze(prompt: t, fileURL: nil, provider: live.aiProvider); live.messages.append(("model", m)) }
                        } else if !t.isEmpty { live.sendText(t) }
                    }.buttonStyle(.borderedProminent)
                }
            }.padding()

            if orbVisible {
                VStack(alignment: .trailing, spacing: 8) {
                    if orbExpanded {
                        VStack(spacing: 6) {
                            Button(live.recording ? "⏹ توقف ضبط" : "⏺ فیلم‌برداری") { live.toggleRecording() }
                            Button(live.cameraActive ? "📷 بستن دوربین" : "📷 دوربین زنده") { live.toggleCamera() }
                            Button("🗣 \(live.selectedVoice)") { live.cycleVoice() }
                            Button(live.micMuted ? "🔇 میک" : "🎙️ میک") { live.micMuted.toggle() }
                            Button(live.speakerMuted ? "🔇 صدا" : "🔊 صدا") { live.speakerMuted.toggle() }
                            Button("✕ مخفی دکمه") { orbExpanded = false; orbVisible = false }
                        }.font(.caption.bold()).foregroundStyle(.white).padding(10).background(Color.black.opacity(0.75)).cornerRadius(14)
                    }
                    Button { orbExpanded.toggle() } label: {
                        Circle().fill(Color.cyan).frame(width: 52, height: 52).overlay(Image(systemName: "waveform").foregroundStyle(.black))
                    }
                }.padding()
            }
        }
        .fileImporter(isPresented: $showImporter, allowedContentTypes: [.image, .movie, .audio, .pdf, .plainText, .sourceCode]) { res in
            if case .success(let u) = res { attachedURL = u }
        }
        .alert("راهنمای تنظیمات iOS", isPresented: $showGuide) {
            Button("باز کردن تنظیمات") { if let u = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(u) } }
            Button("بستن", role: .cancel) {}
        } message: {
            Text("۱. دسترسی Microphone، Camera و Photos را برای Paries روشن کنید.\n۲. در iOS دکمه شناور روی اپ‌های دیگر توسط اپل محدود است؛ برای اجرای فوری از پس‌زمینه گزینه «فعال‌ماندن صدای پس‌زمینه» و میانبر Action Button / Shortcuts (Start Paries Voice Call) استفاده کنید.")
        }
    }
}
