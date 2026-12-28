import Foundation

/// Ping-safe idempotency + semantic deduplication guard for macOS & iOS.
final class AppleIdempotencyGuard {
    private var seenCalls: [String: (Date, [String: Any])] = [:]
    private var seenSemantic: [String: Date] = [:]

    func checkCallId(_ id: String) -> [String: Any]? {
        guard !id.isEmpty, let hit = seenCalls[id] else { return nil }
        if Date().timeIntervalSince(hit.0) <= 300 { return hit.1 }
        seenCalls.removeValue(forKey: id)
        return nil
    }

    func isDuplicate(tool: String, args: [String: Any]) -> Bool {
        let exempt: Set<String> = ["save_screenshot", "dump_ax_tree", "device_status"]
        if exempt.contains(tool) { return false }
        let sorted = args.keys.sorted().map { "\($0)=\(args[$0] ?? "")" }.joined(separator: "&")
        let key = "\(tool)|\(sorted.lowercased())"
        let now = Date()
        seenSemantic = seenSemantic.filter { now.timeIntervalSince($0.value) <= 12 }
        let ttl: TimeInterval = (tool == "open_app" || tool == "create_file" || tool == "generate_image") ? 10 : 2.6
        if let prev = seenSemantic[key], now.timeIntervalSince(prev) < ttl { return true }
        seenSemantic[key] = now
        return false
    }

    func record(_ id: String, _ result: [String: Any]) {
        guard !id.isEmpty else { return }
        seenCalls[id] = (Date(), result)
        if seenCalls.count > 200, let oldest = seenCalls.min(by: { $0.value.0 < $1.value.0 })?.key {
            seenCalls.removeValue(forKey: oldest)
        }
    }
}
