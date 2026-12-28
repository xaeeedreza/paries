import SwiftUI
import AppKit

@main
struct PariesMacApp: App {
    @StateObject private var live = GeminiMacLiveClient()
    @State private var orbController: FloatingOrbPanelController?

    var body: some Scene {
        WindowGroup("Paries · پریس") {
            PariesMacMainView(live: live)
                .frame(minWidth: 440, minHeight: 620)
                .onAppear {
                    if orbController == nil {
                        orbController = FloatingOrbPanelController(live: live)
                        orbController?.show()
                    }
                }
        }
        .windowStyle(.hiddenTitleBar)

        MenuBarExtra("Paries", systemImage: "waveform.circle.fill") {
            Text("پریس · \(live.statusLabel)")
            Button(live.connected ? "قطع تماس" : "شروع تماس") {
                if live.connected { live.disconnect() } else { live.connect() }
            }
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
            contentRect: NSRect(x: 80, y: 300, width: 250, height: 220),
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
        panel.contentView = NSHostingView(rootView: FloatingOrbView(live: live))
    }
    func show() { panel.orderFrontRegardless() }
    func toggle() { if panel.isVisible { panel.orderOut(nil) } else { show() } }
}

struct FloatingOrbView: View {
    @ObservedObject var live: GeminiMacLiveClient
    @State private var expanded = false

    var body: some View {
        VStack(alignment: .trailing, spacing: 8) {
            Button { expanded.toggle() } label: {
                ZStack(alignment: .bottomLeading) {
                    Circle().fill(LinearGradient(colors: [Color(red: 0, green: 0.9, blue: 1), Color(red: 0.04, green: 0.25, blue: 0.55)], startPoint: .topLeading, endPoint: .bottomTrailing))
                        .frame(width: 56, height: 56)
                    Image(systemName: "waveform").font(.title2.bold()).foregroundStyle(.white)
                    Circle().fill(live.connected ? Color.green : Color.gray).frame(width: 12, height: 12)
                }
            }.buttonStyle(.plain)

            if expanded {
                VStack(spacing: 6) {
                    Text(live.statusLabel).font(.caption.bold()).foregroundStyle(.white)
                    HStack(spacing: 6) {
                        Button(live.connected ? "قطع" : "تماس") { if live.connected { live.disconnect() } else { live.connect() } }
                        Button("صدا: \(live.selectedVoice.prefix(5))") { live.cycleVoice() }
                    }
                    HStack(spacing: 6) {
                        Button(live.recording ? "توقف فیلم" : "فیلم") { live.recording = MacAutomation.toggleScreenRecording().recording }
                        Button("عکس") { _ = MacAutomation.saveScreenshot() }
                        Button("میک") { live.micMuted.toggle() }
                    }
                }
                .padding(10)
                .background(.ultraThinMaterial.opacity(0.95))
                .background(Color(red: 0.03, green: 0.16, blue: 0.35).opacity(0.88))
                .cornerRadius(16)
            }
        }.padding(6)
    }
}

struct PariesMacMainView: View {
    @ObservedObject var live: GeminiMacLiveClient
    @State private var draft = ""
    @State private var apiKey = KeychainVault.load()

    var body: some View {
        ZStack {
            LinearGradient(colors: [Color(red: 0.04, green: 0.24, blue: 0.52), Color(red: 0.02, green: 0.13, blue: 0.30)], startPoint: .top, endPoint: .bottom).ignoresSafeArea()
            VStack(spacing: 12) {
                HStack {
                    Text("پریس · Paries macOS v4.0").font(.title3.bold()).foregroundStyle(.white)
                    Spacer()
                    Text(live.statusLabel).font(.caption).foregroundStyle(Color.cyan)
                }
                HStack(spacing: 8) {
                    Button(live.connected ? "قطع تماس" : "شروع تماس صوتی") {
                        if live.connected { live.disconnect() } else { live.connect() }
                    }.buttonStyle(.borderedProminent)
                    Button("تغییر صدا: \(live.selectedVoice)") { live.cycleVoice() }
                    Button(live.recording ? "⏹ توقف ضبط" : "⏺ ضبط صفحه") { live.recording = MacAutomation.toggleScreenRecording().recording }
                }
                ScrollView {
                    VStack(alignment: .leading, spacing: 6) {
                        ForEach(Array(live.messages.enumerated()), id: \.offset) { _, m in
                            Text(m.1).foregroundStyle(.white).padding(8)
                                .background(m.0 == "user" ? Color.cyan.opacity(0.28) : Color.green.opacity(0.22))
                                .cornerRadius(10)
                        }
                    }.frame(maxWidth: .infinity, alignment: .leading)
                }.background(Color.black.opacity(0.25)).cornerRadius(14)
                HStack {
                    TextField("فرمان متنی...", text: $draft).textFieldStyle(.roundedBorder)
                    Button("ارسال") { if !draft.isEmpty { live.sendText(draft); draft = "" } }
                }
                HStack {
                    SecureField("GEMINI_API_KEY (Keychain)", text: $apiKey).textFieldStyle(.roundedBorder)
                    Button("ذخیره کلید") { KeychainVault.save(apiKey) }
                }
            }.padding(16)
        }
    }
}
