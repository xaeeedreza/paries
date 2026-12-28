import Foundation
import AppKit
import CoreGraphics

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

    /// Continuous mouse press-and-hold via CGEvent (voice notes, long-press menus, drag-to-lock).
    static func mouseHold(normX: Double, normY: Double, durationMs: Int) -> Bool {
        guard let screen = NSScreen.main else { return false }
        let pt = CGPoint(x: max(0, min(1000, normX)) / 1000.0 * screen.frame.width,
                         y: max(0, min(1000, normY)) / 1000.0 * screen.frame.height)
        guard let down = CGEvent(mouseEventSource: nil, mouseType: .leftMouseDown, mouseCursorPosition: pt, mouseButton: .left),
              let up = CGEvent(mouseEventSource: nil, mouseType: .leftMouseUp, mouseCursorPosition: pt, mouseButton: .left) else { return false }
        down.post(tap: .cghidEventTap)
        usleep(useconds_t(min(max(durationMs, 100), 30000) * 1000))
        up.post(tap: .cghidEventTap)
        return true
    }

    static func saveFile(filename: String, content: String) -> String {
        let dir = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Movies/Paries/generated")
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let safe = filename.replacingOccurrences(of: "/", with: "_")
        let url = dir.appendingPathComponent(safe.isEmpty ? "paries_output.txt" : safe)
        try? content.data(using: .utf8)?.write(to: url)
        return url.path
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
