import Foundation
import Security

enum KeychainVault {
    private static let service = "com.paries.assistant"

    static func save(_ value: String, account: String = "gemini_api_key") {
        let data = Data(value.trimmingCharacters(in: .whitespacesAndNewlines).utf8)
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
        ]
        SecItemDelete(query as CFDictionary)
        var attrs = query
        attrs[kSecValueData as String] = data
        SecItemAdd(attrs as CFDictionary, nil)
    }

    static func load(account: String = "gemini_api_key") -> String {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var ref: AnyObject?
        guard SecItemCopyMatching(query as CFDictionary, &ref) == errSecSuccess,
              let data = ref as? Data,
              let str = String(data: data, encoding: .utf8) else {
            if account == "gemini_api_key" {
                return ProcessInfo.processInfo.environment["GEMINI_API_KEY"] ?? ""
            }
            return ProcessInfo.processInfo.environment["OPENAI_API_KEY"] ?? ""
        }
        return str
    }

    static func saveOpenAI(_ value: String) { save(value, account: "openai_api_key") }
    static func loadOpenAI() -> String { load(account: "openai_api_key") }
    static func saveClaude(_ value: String) { save(value, account: "claude_api_key") }
    static func loadClaude() -> String {
        let s = load(account: "claude_api_key")
        return s.isEmpty ? (ProcessInfo.processInfo.environment["ANTHROPIC_API_KEY"] ?? "") : s
    }
    static func saveRelayToken(_ value: String) { save(value, account: "relay_token") }
    static func loadRelayToken() -> String { load(account: "relay_token") }
    static func loadRelayUrl() -> String { UserDefaults.standard.string(forKey: "relay_url") ?? "" }
    static func useRelay() -> Bool { UserDefaults.standard.bool(forKey: "use_relay") }
}
