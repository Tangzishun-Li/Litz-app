import Foundation
import Security

enum Vault {
    enum Command { case read, write(Credentials), remove }

    /// A single non-synchronizing, app-specific item in the user's Mac keychain.
    static func perform(_ command: Command) async throws -> Credentials? {
        try await Task.detached(priority: .userInitiated) { () throws -> Credentials? in
            let query: [String: Any] = [
                kSecClass as String: kSecClassGenericPassword,
                kSecAttrService as String: "site.litzs.mac.gateway",
                kSecAttrAccount as String: "desktop-readonly",
                kSecAttrSynchronizable as String: false
            ]
            switch command {
            case .read:
                var find = query
                find[kSecReturnData as String] = true
                find[kSecMatchLimit as String] = kSecMatchLimitOne
                var item: CFTypeRef?
                let status = SecItemCopyMatching(find as CFDictionary, &item)
                if status == errSecItemNotFound { return nil }
                guard status == errSecSuccess, let data = item as? Data,
                      let result = try? JSONDecoder().decode(Credentials.self, from: data)
                else { throw DesktopError.keychain }
                return result
            case .write(let credentials):
                let value = [kSecValueData as String: try JSONEncoder().encode(credentials)]
                let status = SecItemUpdate(query as CFDictionary, value as CFDictionary)
                if status == errSecItemNotFound {
                    var attributes = query
                    attributes[kSecValueData as String] = value[kSecValueData as String]
                    guard SecItemAdd(attributes as CFDictionary, nil) == errSecSuccess else { throw DesktopError.keychain }
                } else if status != errSecSuccess {
                    throw DesktopError.keychain
                }
                return credentials
            case .remove:
                let status = SecItemDelete(query as CFDictionary)
                guard status == errSecSuccess || status == errSecItemNotFound else { throw DesktopError.keychain }
                return nil
            }
        }.value
    }
}
