import Foundation
import AppKit

enum MacAutomation {
    static var recorderProcess: Process?
    static var activeRecPath: String = ""

    static func runShell(_ cmd: String) -> (ok: Bool, stdout: String, stderr: String) {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/bin/zsh")
        p.arguments = ["-lc", cmd]
        let out = Pipe(); let err = Pipe()
        p.standardOutput = out; p.standardError = err
        do {
            try p.run()
            p.waitUntilExit()
            let so = String(data: out.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
            let se = String(data: err.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
            return (p.terminationStatus == 0, String(so.suffix(2500)), String(se.suffix(1500)))
        } catch {
            return (false, "", error.localizedDescription)
        }
    }

    static func runAppleScript(_ script: String) -> (ok: Bool, output: String) {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/bin/osascript")
        p.arguments = ["-e", script]
        let out = Pipe()
        p.standardOutput = out; p.standardError = out
        do {
            try p.run(); p.waitUntilExit()
            let txt = String(data: out.fileHandleForReading.readDataToEndOfFile(), encoding: .utf8) ?? ""
            return (p.terminationStatus == 0, txt.trimmingCharacters(in: .whitespacesAndNewlines))
        } catch {
            return (false, error.localizedDescription)
        }
    }

    /// Cross-app single-instance focus via NSWorkspace before launching!
    static func openOrFocusApp(_ name: String) -> (ok: Bool, info: String) {
        let low = name.lowercased()
        if let running = NSWorkspace.shared.runningApplications.first(where: {
            ($0.localizedName ?? "").lowercased().contains(low) ||
            ($0.bundleIdentifier ?? "").lowercased().contains(low)
        }) {
            running.activate(options: [.activateAllWindows])
            return (true, "Focused existing app: \(running.localizedName ?? name)")
        }
        let r = runShell("open -a \"\(name.replacingOccurrences(of: "\"", with: ""))\"")
        return (r.ok, r.ok ? "Opened \(name)" : r.stderr)
    }

    static func saveScreenshot() -> String {
        let dir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Movies/Paries")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let df = DateFormatter(); df.dateFormat = "yyyyMMdd_HHmmss"
        let path = dir.appendingPathComponent("shot_\(df.string(from: Date())).png").path
        _ = runShell("/usr/sbin/screencapture -x \"\(path)\"")
        return path
    }

    static func toggleScreenRecording() -> (recording: Bool, path: String) {
        if let p = recorderProcess, p.isRunning {
            p.interrupt()
            recorderProcess = nil
            return (false, activeRecPath)
        }
        let dir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Movies/Paries")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let df = DateFormatter(); df.dateFormat = "yyyyMMdd_HHmmss"
        let path = dir.appendingPathComponent("paries_\(df.string(from: Date())).mov").path
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/sbin/screencapture")
        p.arguments = ["-v", "-x", path]
        try? p.run()
        recorderProcess = p
        activeRecPath = path
        return (true, path)
    }
}
