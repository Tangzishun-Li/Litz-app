import CryptoKit
import Foundation
import Security

/// The ad hoc build has no team access group. Keep a dedicated, non-synchronizing
/// random wrapping key in Keychain. Only ciphertext lives in the backup-excluded
/// sandbox folder. No gateway, widget, iCloud, user-defaults or clipboard fallback.
enum PCVault {
    enum Command: Sendable {
        case read, write(PCLink), remove
    }

    private static let service = "site.litzs.mac.computer.pc1"
    private static var query: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: "local-wrapping-key",
            kSecAttrSynchronizable as String: false,
        ]
    }

    private static func key(create: Bool) throws -> SymmetricKey {
        var request = query
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound && create {
            let key = SymmetricKey(size: .bits256)
            var item = query
            item[kSecValueData as String] = key.withUnsafeBytes { Data($0) }
            guard SecItemAdd(item as CFDictionary, nil) == errSecSuccess else { throw PCProblem.keychain }
            return key
        }
        guard status == errSecSuccess, let data = result as? Data, data.count == 32 else { throw PCProblem.keychain }
        return SymmetricKey(data: data)
    }

    static func seal(_ link: PCLink, using key: SymmetricKey) throws -> Data {
        guard let bytes = try AES.GCM.seal(link.serialized, using: key, authenticating: Data(service.utf8)).combined
        else { throw PCProblem.keychain }
        return bytes
    }

    static func open(_ bytes: Data, using key: SymmetricKey) throws -> PCLink {
        let box = try AES.GCM.SealedBox(combined: bytes)
        var plain = try AES.GCM.open(box, using: key, authenticating: Data(service.utf8))
        defer { plain.resetBytes(in: 0..<plain.count) }
        guard let value = String(data: plain, encoding: .ascii) else { throw PCProblem.keychain }
        return try PCLink(value)
    }

    static func perform(_ command: Command) async throws -> PCLink? {
        try await Task.detached(priority: .userInitiated) { () throws -> PCLink? in
            let manager = FileManager.default
            guard let root = manager.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            else { throw PCProblem.keychain }
            var folder = root.appendingPathComponent(service, isDirectory: true)
            let file = folder.appendingPathComponent("pc1.sealed")
            do {
                if manager.fileExists(atPath: folder.path) {
                    let properties = try folder.resourceValues(forKeys: [.isSymbolicLinkKey, .isDirectoryKey])
                    guard properties.isSymbolicLink != true, properties.isDirectory == true else { throw PCProblem.keychain }
                }
                if manager.fileExists(atPath: file.path) {
                    let info = try file.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
                    guard info.isRegularFile == true, info.isSymbolicLink != true else { throw PCProblem.keychain }
                }
                switch command {
                case .read:
                    guard manager.fileExists(atPath: file.path) else { return nil }
                    guard let count = try file.resourceValues(forKeys: [.fileSizeKey]).fileSize,
                          (29...256).contains(count) else { throw PCProblem.keychain }
                    return try open(Data(contentsOf: file), using: key(create: false))
                case .write(let link):
                    try manager.createDirectory(at: folder, withIntermediateDirectories: true,
                                                attributes: [.posixPermissions: 0o700])
                    guard try folder.resourceValues(forKeys: [.isSymbolicLinkKey]).isSymbolicLink != true
                    else { throw PCProblem.keychain }
                    var values = URLResourceValues()
                    values.isExcludedFromBackup = true
                    try folder.setResourceValues(values)
                    let encrypted = try seal(link, using: key(create: true))
                    try encrypted.write(to: file, options: .atomic)
                    return link
                case .remove:
                    if manager.fileExists(atPath: file.path) { try manager.removeItem(at: file) }
                    let status = SecItemDelete(query as CFDictionary)
                    guard status == errSecSuccess || status == errSecItemNotFound else { throw PCProblem.keychain }
                    return nil
                }
            } catch { throw PCProblem.keychain }
        }.value
    }
}
