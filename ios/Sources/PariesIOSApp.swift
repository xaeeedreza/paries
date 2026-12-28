import SwiftUI
import ReplayKit

@MainActor
final class GeminiIOSLiveClient: ObservableObject {
    static let voices = ["Puck", "Fenrir", "Achird", "Sadachbia", "fa-ir-csagent-1", "Charon"]

    @Published var connected = false
    @Published var statusLabel = "آماده اتصال"
    @Published var selectedVoice: String = UserDefaults.standard.string(forKey: "paries_voice") ?? "Puck"
    @Published var keepAliveBackground: Bool = UserDefaults.standard.object(forKey: "paries_keep_bg") as? Bool ?? true
    @Published var explainMode: Bool = true
    @Published var recording = false
    @Published var messages: [(String, String)] = []

    private var ws: URLSessionWebSocketTask?
    private let audio = IOSAudioEngine()
    private var userDisconnected = false
    private var resumeHandle: String?
    private var prevTurn = ""
    private var currTurn = ""
    private var hadNewInput = true
    private var suppressAudio = false

    var micMuted: Bool { get { audio.micMuted } set { audio.micMuted = newValue } }
    var speakerMuted: Bool { get { audio.speakerMuted } set { audio.speakerMuted = newValue; if newValue { audio.flushSpeaker() } } }

    init() {
        audio.onMicPcm16k = { [weak self] data in
            Task { @MainActor in self?.sendAudio(data) }
        }
    }

    func connect(isReconnect: Bool = false) {
        let key = KeychainVault.load()
        guard !key.isEmpty else { statusLabel = "کلید API وارد نشده"; return }
        userDisconnected = false
        statusLabel = "در حال اتصال..."
        guard let url = URL(string: "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=\(key)") else { return }
        let sock = URLSession.shared.webSocketTask(with: url)
        ws = sock; sock.resume()
        let setup: [String: Any] = [
            "setup": [
                "model": "models/gemini-4-live",
                "generationConfig": [
                    "responseModalities": ["AUDIO"],
                    "speechConfig": ["voiceConfig": ["prebuiltVoiceConfig": ["voiceName": selectedVoice]]]
                ],
                "systemInstruction": ["parts": [["text": "You are Paries (پریس), a fast friendly teenage-boy iOS voice assistant. Mirror Persian/English cleanly and never repeat yourself."]]],
                "inputAudioTranscription": [:],
                "outputAudioTranscription": [:],
                "contextWindowCompression": ["slidingWindow": [:]],
                "sessionResumption": (isReconnect && resumeHandle != nil) ? ["handle": resumeHandle!] : [:]
            ]
        ]
        sendJSON(setup)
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
        hadNewInput = true; suppressAudio = false
        messages.append(("user", text))
        sendJSON(["realtimeInput": ["text": text]])
    }

    func toggleRecording() {
        let rec = RPScreenRecorder.shared()
        if recording {
            rec.stopRecording { _, _ in
                Task { @MainActor in self.recording = false }
            }
        } else {
            rec.startRecording { err in
                Task { @MainActor in self.recording = (err == nil) }
            }
        }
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
        sock.receive { [weak self] res in
            Task { @MainActor in
                guard let self = self else { return }
                switch res {
                case .success(.string(let text)):
                    self.handle(text); self.receiveLoop(sock)
                case .success: self.receiveLoop(sock)
                case .failure:
                    self.connected = false; self.ws = nil
                    if !self.userDisconnected {
                        self.resumeHandle = nil
                        try? await Task.sleep(nanoseconds: 800_000_000)
                        self.connect(isReconnect: false)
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
            audio.start(keepAliveBackground: keepAliveBackground)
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
        if let sc = msg["serverContent"] as? [String: Any] {
            if sc["interrupted"] as? Bool == true { audio.flushSpeaker(); currTurn = ""; suppressAudio = false }
            if let it = (sc["inputTranscription"] as? [String: Any])?["text"] as? String, !it.isEmpty {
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
                .onReceive(NotificationCenter.default.publisher(for: .pariesQuickConnect)) { _ in
                    if !live.connected { live.connect() }
                }
        }
    }
}

struct PariesIOSView: View {
    @ObservedObject var live: GeminiIOSLiveClient
    @State private var draft = ""
    @State private var apiKey = KeychainVault.load()
    @State private var showSettings = false
    @State private var orbExpanded = false

    var body: some View {
        ZStack(alignment: .bottomTrailing) {
            LinearGradient(colors: [Color(red: 0.04, green: 0.24, blue: 0.52), Color(red: 0.02, green: 0.13, blue: 0.30)], startPoint: .top, endPoint: .bottom).ignoresSafeArea()
            VStack(spacing: 12) {
                HStack {
                    Text("پریس · Paries iOS v4.0").font(.headline).foregroundStyle(.white)
                    Spacer()
                    Text(live.statusLabel).font(.caption).foregroundStyle(.cyan)
                    Button { showSettings.toggle() } label: { Image(systemName: "gearshape.fill").foregroundStyle(.white) }
                }
                if showSettings {
                    VStack(spacing: 8) {
                        SecureField("GEMINI_API_KEY (Keychain)", text: $apiKey).textFieldStyle(.roundedBorder)
                        Button("ذخیره امن کلید") { KeychainVault.save(apiKey) }.buttonStyle(.borderedProminent)
                        Toggle("فعال‌ماندن صدای پس‌زمینه", isOn: $live.keepAliveBackground).foregroundStyle(.white)
                        Button("تغییر صدا: \(live.selectedVoice)") { live.cycleVoice() }.foregroundStyle(.cyan)
                    }.padding(12).background(Color.white.opacity(0.12)).cornerRadius(16)
                }
                Button(live.connected ? "قطع تماس" : "شروع تماس صوتی") {
                    if live.connected { live.disconnect() } else { live.connect() }
                }.buttonStyle(.borderedProminent)
                ScrollView {
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(Array(live.messages.enumerated()), id: \.offset) { _, m in
                            Text(m.1).foregroundStyle(.white).padding(8)
                                .background(m.0 == "user" ? Color.cyan.opacity(0.28) : Color.green.opacity(0.22)).cornerRadius(10)
                        }
                    }.frame(maxWidth: .infinity, alignment: .leading)
                }.background(Color.black.opacity(0.25)).cornerRadius(14)
                HStack {
                    TextField("فرمان متنی...", text: $draft).textFieldStyle(.roundedBorder)
                    Button("ارسال") { if !draft.isEmpty { live.sendText(draft); draft = "" } }.buttonStyle(.borderedProminent)
                }
            }.padding()

            // In-app Floating Orb Quick Dock (Note: iOS sandbox blocks third-party system-wide overlays; Action Button/Shortcuts + Background Audio provide system-level access!)
            VStack(alignment: .trailing, spacing: 8) {
                if orbExpanded {
                    VStack(spacing: 6) {
                        Button(live.recording ? "⏹ توقف ضبط" : "⏺ فیلم‌برداری") { live.toggleRecording() }
                        Button("🗣 \(live.selectedVoice)") { live.cycleVoice() }
                        Button(live.micMuted ? "🔇 میک" : "🎙️ میک") { live.micMuted.toggle() }
                        Button(live.speakerMuted ? "🔇 صدا" : "🔊 صدا") { live.speakerMuted.toggle() }
                    }.font(.caption.bold()).foregroundStyle(.white).padding(10).background(Color.black.opacity(0.65)).cornerRadius(14)
                }
                Button { orbExpanded.toggle() } label: {
                    Circle().fill(Color.cyan).frame(width: 54, height: 54).overlay(Image(systemName: "waveform").foregroundStyle(.black))
                }
            }.padding()
        }
    }
}
