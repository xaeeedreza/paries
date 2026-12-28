import Foundation
import AppIntents

struct StartPariesCallIntent: AppIntent {
    static var title: LocalizedStringResource = "Start Paries Voice Call"
    static var description = IntentDescription("Opens Paries and connects live voice mode (usable on Action Button or Shortcuts).")
    static var openAppWhenRun: Bool = true

    func perform() async throws -> some IntentResult {
        NotificationCenter.default.post(name: .pariesQuickConnect, object: nil)
        return .result()
    }
}

struct PariesShortcutsProvider: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: StartPariesCallIntent(),
            phrases: ["Talk to \(.applicationName)", "Open \(.applicationName) voice"],
            shortTitle: "Talk to Paries",
            systemImageName: "waveform.circle.fill"
        )
    }
}

extension Notification.Name {
    static let pariesQuickConnect = Notification.Name("pariesQuickConnect")
}
