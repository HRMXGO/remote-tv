import Foundation
import Security

/// Where a secret may be read from.
public enum SecretAccess: Sendable {
    /// Readable after the first unlock until restart, shared with the Control Center extension.
    /// Used for the Samsung TV token and the TV certificate pin (plan 7.3 "quick" path).
    case sharedAfterFirstUnlock
    /// Shared with the extension but readable only while the phone is unlocked ("Require unlock").
    case sharedWhenUnlocked
    /// App-private, readable only while unlocked (gadget pin, anything the extension never needs).
    case privateWhenUnlocked
}

/// String secrets keyed by name. `KeyValueStore` for the KMP brain is built on this.
public protocol SecretStore: AnyObject, Sendable {
    func get(_ key: String) -> String?
    func put(_ key: String, _ value: String?, access: SecretAccess)
}

/// In-memory store for previews, tests and the macOS verifier.
public final class MemorySecretStore: SecretStore, @unchecked Sendable {
    private var values: [String: String] = [:]
    private let lock = NSLock()
    public init(_ initial: [String: String] = [:]) { values = initial }
    public func get(_ key: String) -> String? { lock.withLock { values[key] } }
    public func put(_ key: String, _ value: String?, access: SecretAccess) {
        lock.withLock { values[key] = value }
    }
}

/// Keychain-backed store. Items in the shared group are visible to the extension.
public final class KeychainSecretStore: SecretStore, @unchecked Sendable {
    private let service: String
    private let sharedGroup: String?

    /// - Parameter sharedGroup: full keychain access group, e.g. "ABCDE12345.app.remotetv.phone.shared".
    ///   When nil it is resolved from the `keychain-access-groups` entitlement at first use.
    public init(service: String = AppGroup.keychainService, sharedGroup: String? = nil) {
        self.service = service
        self.sharedGroup = sharedGroup ?? KeychainSecretStore.resolveSharedGroup()
    }

    /// Finds the entitlement group that ends with the shared suffix by writing and reading back a probe
    /// item: the default group the system assigns reveals the team prefix.
    static func resolveSharedGroup() -> String? {
        let probe: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "app.remotetv.phone.probe",
            kSecAttrAccount as String: "probe",
            kSecReturnAttributes as String: true,
            kSecUseDataProtectionKeychain as String: true,
        ]
        var result: CFTypeRef?
        var status = SecItemCopyMatching(probe as CFDictionary, &result)
        if status == errSecItemNotFound {
            var add = probe
            add.removeValue(forKey: kSecReturnAttributes as String)
            add[kSecValueData as String] = Data()
            add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            SecItemAdd(add as CFDictionary, nil)
            status = SecItemCopyMatching(probe as CFDictionary, &result)
        }
        guard status == errSecSuccess,
              let attrs = result as? [String: Any],
              let group = attrs[kSecAttrAccessGroup as String] as? String,
              let dot = group.firstIndex(of: ".") else { return nil }
        let prefix = group[..<dot]
        return "\(prefix).\(AppGroup.sharedKeychainGroupSuffix)"
    }

    private func baseQuery(_ key: String, shared: Bool) -> [String: Any] {
        var q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
            kSecUseDataProtectionKeychain as String: true,
        ]
        if shared, let sharedGroup { q[kSecAttrAccessGroup as String] = sharedGroup }
        return q
    }

    public func get(_ key: String) -> String? {
        // Shared group first (where the TV token lives), then the app-private default group.
        for shared in [true, false] {
            var q = baseQuery(key, shared: shared)
            q[kSecReturnData as String] = true
            q[kSecMatchLimit as String] = kSecMatchLimitOne
            var out: CFTypeRef?
            if SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess, let data = out as? Data {
                return String(data: data, encoding: .utf8)
            }
            if sharedGroup == nil { break }
        }
        return nil
    }

    public func put(_ key: String, _ value: String?, access: SecretAccess) {
        for shared in [true, false] {
            SecItemDelete(baseQuery(key, shared: shared) as CFDictionary)
        }
        guard let value else { return }
        let shared: Bool
        let accessible: CFString
        switch access {
        case .sharedAfterFirstUnlock: shared = true; accessible = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        case .sharedWhenUnlocked: shared = true; accessible = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        case .privateWhenUnlocked: shared = false; accessible = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        }
        var q = baseQuery(key, shared: shared)
        q[kSecValueData as String] = Data(value.utf8)
        q[kSecAttrAccessible as String] = accessible
        SecItemAdd(q as CFDictionary, nil)
    }
}

/// Key names used by the KMP brain (SHARED_API.md section 2) and by this app.
public enum SecretKeys {
    public static func tvToken(host: String) -> String { "tv.token.\(host)" }
    public static func gadgetPin(host: String) -> String { "gadget.pin.\(host)" }
    /// This phone's executor client key for the gadget at `host` (written over BLE at setup).
    public static func gadgetKid(host: String) -> String { "gadget.kid.\(host)" }
    public static func gadgetKey(host: String) -> String { "gadget.key.\(host)" }
    /// SHA-256 (hex) of the TV's WSS leaf certificate DER, learned at pairing (TOFU), used by the extension.
    public static func tvCertPin(host: String) -> String { "tv.cert_sha256.\(host)" }

    /// Which keychain class a brain key belongs in. The TV token must be readable by the
    /// Control Center extension on a locked phone unless the owner chose "Require unlock".
    public static func access(for key: String, requireUnlock: Bool) -> SecretAccess {
        if key.hasPrefix("tv.token.") || key.hasPrefix("tv.cert_sha256.") {
            return requireUnlock ? .sharedWhenUnlocked : .sharedAfterFirstUnlock
        }
        return .privateWhenUnlocked
    }
}
