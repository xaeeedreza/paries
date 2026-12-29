import SwiftUI
import AppKit
import UniformTypeIdentifiers

@main
struct PariesMacApp: App {
    @StateObject private var live = GeminiMacLiveClient()
    @State private var orbController: FloatingOrbPanelController?

    var body: some Scene {
        WindowGroup("Paries · پریس v5.2.0") {
            PariesMacMainView(live: live, onHideOrb: { orbController?.hide() }, onShowOrb: { orbController?.show() })
                .environment(\.layoutDirection, .rightToLeft)
                .frame(minWidth: 460, minHeight: 680)
                .onAppear {
                    if orbController == nil {
                        orbController = FloatingOrbPanelController(live: live)
                        orbController?.show()
                    }
                }
        }
        .windowStyle(.hiddenTitleBar)

        MenuBarExtra("Paries", systemImage: "waveform.circle.fill") {
            Text("پریس v5.2.0 · \(live.statusLabel)")
            Button(live.connected || live.connState == "connecting" ? "قطع تماس" : "شروع تماس") {
                if live.connected || live.connState == "connecting" { live.disconnect() } else { live.connect() }
            }
            Button(live.cameraActive ? "خاموش کردن دوربین" : "روشن کردن دوربین") { live.toggleCamera() }
            Button("تغییر صدا (\(live.selectedVoice))") { live.cycleVoice() }
            Button(live.recording ? "توقف ضبط صفحه" : "شروع ضبط صفحه") {
                live.recording = MacAutomation.toggleScreenRecording().recording
            }
            Button("نمایش/مخفی دکمه شناور") { orbController?.toggle() }
            Divider()
            Button("خروج") { NSApp.terminate(nil) }
        }
    }
}

final class FloatingOrbPanelController {
    private let panel: NSPanel
    init(live: GeminiMacLiveClient) {
        panel = NSPanel(
            contentRect: NSRect(x: 80, y: 300, width: 268, height: 240),
            styleMask: [.nonactivatingPanel, .borderless],
            backing: .buffered,
            defer: false
        )
        panel.isFloatingPanel = true
        panel.level = .floating
        panel.isOpaque = false
        panel.backgroundColor = .clear
        panel.isMovableByWindowBackground = true
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        panel.contentView = NSHostingView(rootView: FloatingOrbView(live: live, onClose: { [weak self] in self?.hide() }).environment(\.layoutDirection, .rightToLeft))
    }
    func show() { panel.orderFrontRegardless() }
    func hide() { panel.orderOut(nil) }
    func toggle() { if panel.isVisible { hide() } else { show() } }
}

struct FloatingOrbView: View {
    @ObservedObject var live: GeminiMacLiveClient
    let onClose: () -> Void
    @State private var expanded = false

    var body: some View {
        VStack(alignment: .trailing, spacing: 8) {
            Button { expanded.toggle() } label: {
                ZStack(alignment: .bottomLeading) {
                    Circle().fill(LinearGradient(colors: [Color(red: 0, green: 0.9, blue: 1), Color(red: 0.04, green: 0.25, blue: 0.55)], startPoint: .topLeading, endPoint: .bottomTrailing))
                        .frame(width: 56, height: 56)
                    Image(systemName: "waveform").font(.title2.bold()).foregroundStyle(.white)
                    Circle().fill(live.connected ? Color.green : live.connState == "connecting" ? Color.orange : Color.gray).frame(width: 12, height: 12)
                }
            }.buttonStyle(.plain)

            if expanded {
                VStack(spacing: 6) {
                    Text(live.statusLabel).font(.caption.bold()).foregroundStyle(.white).lineLimit(1)
                    HStack(spacing: 6) {
                        Button(live.connected || live.connState == "connecting" ? "قطع" : "تماس") { if live.connected || live.connState == "connecting" { live.disconnect() } else { live.connect() } }
                        Button(live.cameraActive ? "دوربین✓" : "دوربین") { live.toggleCamera() }
                        Button("صدا: \(live.selectedVoice.prefix(5))") { live.cycleVoice() }
                    }
                    HStack(spacing: 6) {
                        Button(live.recording ? "توقف فیلم" : "فیلم") { live.recording = MacAutomation.toggleScreenRecording().recording }
                        Button("عکس") { _ = MacAutomation.saveScreenshot() }
                        Button("میک") { live.micMuted.toggle() }
                        Button("✕") { onClose() }
                    }
                }
                .padding(10)
                .background(Color(red: 0.03, green: 0.16, blue: 0.35).opacity(0.92))
                .cornerRadius(16)
            }
        }.padding(6)
    }
}

struct PariesMacMainView: View {
    @ObservedObject var live: GeminiMacLiveClient
    let onHideOrb: () -> Void
    let onShowOrb: () -> Void

    @State private var tab = "home"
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
    @State private var showImporter = false
    @State private var attachedURL: URL?
    @State private var showGuide = false

    var body: some View {
        ZStack {
            LinearGradient(colors: [Color(red: 0.04, green: 0.24, blue: 0.52), Color(red: 0.02, green: 0.13, blue: 0.30)], startPoint: .top, endPoint: .bottom).ignoresSafeArea()
            VStack(spacing: 10) {
                HStack {
                    Text("پریس · macOS v5.2.0").font(.headline).foregroundStyle(.white)
                    Spacer()
                    Circle().fill(live.connState == "connected" ? Color.green : live.connState == "connecting" ? Color.orange : live.connState == "error" ? Color.red : Color.gray).frame(width: 8, height: 8)
                    Text(live.statusLabel).font(.caption).foregroundStyle(.cyan).lineLimit(1)
                }

                if tab == "home" {
                    if !live.lastError.isEmpty {
                        Text("⚠️ \(live.lastError)").font(.caption).foregroundStyle(.yellow).padding(8).frame(maxWidth: .infinity, alignment: .leading).background(Color.red.opacity(0.35)).cornerRadius(10)
                    }
                    HStack(spacing: 6) {
                        Button(live.connState == "connected" ? "قطع تماس" : live.connState == "connecting" ? "لغو اتصال..." : "شروع تماس صوتی") {
                            if live.connected || live.connState == "connecting" { live.disconnect() } else { live.connect() }
                        }.buttonStyle(.borderedProminent)
                        Button(live.cameraActive ? "📷 دوربین روشن" : "📷 دوربین") { live.toggleCamera() }
                        Button("راهنمای مجوز") { showGuide = true }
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
                        HStack {
                            Text("📎 \(u.lastPathComponent)").font(.caption).foregroundStyle(.cyan)
                            Spacer()
                            Button("حذف") { attachedURL = nil }.font(.caption)
                        }
                    }
                    HStack(spacing: 6) {
                        Button("📎") { showImporter = true }
                        Button("🎨") {
                            let p = draft.isEmpty ? "تصویر مدرن حرفه‌ای" : draft; draft = ""
                            live.messages.append(("user", "🎨 \(p)"))
                            Task { let (_, m) = await MacMediaAI.generateImage(prompt: p, provider: live.aiProvider); live.messages.append(("model", m)) }
                        }
                        TextField("فرمان، کد یا پرامپت...", text: $draft).textFieldStyle(.roundedBorder)
                        Button("ارسال") {
                            let t = draft; draft = ""
                            if let u = attachedURL {
                                attachedURL = nil; live.messages.append(("user", "📎 \(u.lastPathComponent)\n\(t)"))
                                Task { let (_, m) = await MacMediaAI.analyze(prompt: t, fileURL: u, provider: live.aiProvider); live.messages.append(("model", m)) }
                            } else if (live.aiProvider == "openai" || live.aiProvider == "claude") && !t.isEmpty {
                                live.messages.append(("user", t))
                                Task { let (_, m) = await MacMediaAI.analyze(prompt: t, fileURL: nil, provider: live.aiProvider); live.messages.append(("model", m)) }
                            } else if !t.isEmpty { live.sendText(t) }
                        }
                    }
                } else {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 10) {
                            Group {
                                Text("🔑 کلید Gemini (AIza... یا AQ....)").foregroundStyle(.white).bold()
                                if showKey { TextField("Gemini Key", text: $gemKey).textFieldStyle(.roundedBorder) }
                                else { SecureField("Gemini Key", text: $gemKey).textFieldStyle(.roundedBorder) }
                                HStack {
                                    Button("✓ ذخیره") {
                                        KeychainVault.save(gemKey)
                                        gemMsg = "✓ ذخیره شد — در حال تست..."
                                        Task { let (ok, m) = await MacMediaAI.testGeminiKey(gemKey); gemMsg = "\(ok ? "✓" : "✗") \(m)" }
                                    }
                                    Button("🔍 تست") { Task { let (ok, m) = await MacMediaAI.testGeminiKey(gemKey); gemMsg = "\(ok ? "✓" : "✗") \(m)" } }
                                    Button(showKey ? "مخفی" : "نمایش") { showKey.toggle() }
                                }
                                if !gemMsg.isEmpty { Text(gemMsg).font(.caption).foregroundStyle(gemMsg.hasPrefix("✓") ? .green : .red) }
                            }
                            Divider()
                            Group {
                                Text("🤖 کلید OpenAI / ChatGPT (sk-...)").foregroundStyle(.white).bold()
                                SecureField("OpenAI Key", text: $oaiKey).textFieldStyle(.roundedBorder)
                                HStack {
                                    Button("✓ ذخیره ChatGPT") {
                                        KeychainVault.saveOpenAI(oaiKey)
                                        Task { let (ok, m) = await MacMediaAI.testOpenAIKey(oaiKey); oaiMsg = "\(ok ? "✓" : "✗") \(m)" }
                                    }
                                    Button("🔍 تست OpenAI") { Task { let (ok, m) = await MacMediaAI.testOpenAIKey(oaiKey); oaiMsg = "\(ok ? "✓" : "✗") \(m)" } }
                                }
                                if !oaiMsg.isEmpty { Text(oaiMsg).font(.caption).foregroundStyle(oaiMsg.hasPrefix("✓") ? .green : .red) }
                                Picker("موتور:", selection: $live.aiProvider) {
                                    Text("خودکار").tag("auto"); Text("Gemini").tag("gemini"); Text("Claude").tag("claude"); Text("GPT").tag("openai")
                                }.pickerStyle(.segmented).onChange(of: live.aiProvider) { _, v in UserDefaults.standard.set(v, forKey: "paries_provider") }
                                Text("🧠 کلید Claude / Anthropic (sk-ant-...)").foregroundStyle(.white).bold()
                                SecureField("Claude Key", text: $claudeKey).textFieldStyle(.roundedBorder)
                                HStack {
                                    Button("✓ ذخیره Claude") {
                                        KeychainVault.saveClaude(claudeKey)
                                        Task { let (ok, m) = await MacMediaAI.testClaudeKey(claudeKey); claudeMsg = "\(ok ? "✓" : "✗") \(m)" }
                                    }
                                    Button("🔍 تست Claude") { Task { let (ok, m) = await MacMediaAI.testClaudeKey(claudeKey); claudeMsg = "\(ok ? "✓" : "✗") \(m)" } }
                                }
                                if !claudeMsg.isEmpty { Text(claudeMsg).font(.caption).foregroundStyle(claudeMsg.hasPrefix("✓") ? .green : .red) }
                            }
                            Divider()
                            Group {
                                Text("☁️ Cloudflare Relay (بدون فیلترشکن)").foregroundStyle(.white).bold()
                                Toggle("فعال‌سازی Relay", isOn: $live.useRelay).foregroundStyle(.white)
                                    .onChange(of: live.useRelay) { _, v in UserDefaults.standard.set(v, forKey: "paries_use_relay"); UserDefaults.standard.set(v, forKey: "use_relay") }
                                TextField("https://paries-relay.YOUR.workers.dev", text: $live.relayUrl).textFieldStyle(.roundedBorder)
                                SecureField("RELAY_TOKEN", text: $relayToken).textFieldStyle(.roundedBorder)
                                HStack {
                                    Button("ذخیره و تست Relay") {
                                        UserDefaults.standard.set(live.relayUrl, forKey: "paries_relay_url")
                                        UserDefaults.standard.set(live.relayUrl, forKey: "relay_url")
                                        KeychainVault.saveRelayToken(relayToken)
                                        Task {
                                            guard let u = URL(string: live.relayUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/ ")) + "/health") else { relayMsg = "✗ آدرس نامعتبر"; return }
                                            if let (_, r) = try? await URLSession.shared.data(from: u), (r as? HTTPURLResponse)?.statusCode == 200 { relayMsg = "✓ Relay متصل" }
                                            else { relayMsg = "✗ Relay پاسخ نداد" }
                                        }
                                    }
                                    if !relayMsg.isEmpty { Text(relayMsg).font(.caption).foregroundStyle(relayMsg.hasPrefix("✓") ? .green : .red) }
                                }
                            }
                            Divider()
                            HStack {
                                Button("نمایش دکمه شناور") { onShowOrb() }
                                Button("مخفی دکمه شناور") { onHideOrb() }
                            }
                            Text("🩺 لاگ عیب‌یابی:\n" + live.diagLog.suffix(8).joined(separator: "\n"))
                                .font(.system(size: 10, design: .monospaced)).foregroundStyle(.cyan)
                                .padding(8).frame(maxWidth: .infinity, alignment: .leading).background(Color.black.opacity(0.45)).cornerRadius(8)
                        }
                    }
                }

                HStack {
                    Button("✦ خانه") { tab = "home" }.buttonStyle(.borderedProminent)
                    Button("⚙ تنظیمات") { tab = "settings" }.buttonStyle(.bordered)
                }
            }.padding(14)
        }
        .fileImporter(isPresented: $showImporter, allowedContentTypes: [.image, .movie, .audio, .pdf, .plainText, .sourceCode]) { res in
            if case .success(let u) = res { attachedURL = u }
        }
        .alert("راهنمای مجوزهای macOS", isPresented: $showGuide) {
            Button("باز کردن تنظیمات") { NSWorkspace.shared.open(URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility")!) }
            Button("بستن", role: .cancel) {}
        } message: {
            Text("۱. برای کنترل موس/نگه‌داشتن دکمه: System Settings ← Privacy & Security ← Accessibility ← Paries را روشن کنید.\n۲. برای ضبط صفحه و دوربین: Screen Recording و Camera و Microphone را برای Paries فعال کنید.")
        }
    }
}
