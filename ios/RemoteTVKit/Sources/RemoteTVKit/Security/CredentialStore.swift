import Foundation
import Security

/// Shared identifiers for App Group and Keychain Access Group (plan 7.1, 7.3).
/// Replace the team-ID prefix in Xcode entitlements if your signing team differs.
public enum RemoteTVSharedIdentifiers {
    public static let appGroupID = "group.com.remotetv.shared"
    public static let fullKeychainService = "com.remotetv.credentials.full"
    public static let quickKeychainService = "com.remotetv.credentials.quick"
    public static let pinKeychainService = "com.remotetv.credentials.pin"
    public static let sharedKeychainAccessGroup = "group.com.remotetv.shared"
    public static let controlWidgetKind = "com.remotetv.controls.quick"
    public static let lockedControlWidgetKind = "com.remotetv.controls.locked"
}

/// Keychain accessibility policy for the quick credential (plan 7.3).
public enum QuickCredentialUnlockPolicy: String, Codable, Sendable, Equatable {
    /// Default: Control Center / Lock Screen quick actions work while phone is locked
    /// (stored as `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`).
    case allowWhileLocked = "allow_while_locked"
    /// Require unlock: quick credential is re-stored as `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`,
    /// enforcing hardware-backed denial while locked even before Control Center reloads.
    case requireUnlock = "require_unlock"
}

/// Paired hub credentials & metadata.
public struct PairedHubCredentials: Sendable, Equatable {
    public var hubId: String
    public var tvId: String?
    public var deviceId: String
    public var role: DeviceRole
    public var fullCredential: String
    public var quickCredential: String
    public var certSha256Pin: String?

    public init(
        hubId: String,
        tvId: String? = nil,
        deviceId: String,
        role: DeviceRole,
        fullCredential: String,
        quickCredential: String,
        certSha256Pin: String?
    ) {
        self.hubId = hubId
        self.tvId = tvId
        self.deviceId = deviceId
        self.role = role
        self.fullCredential = fullCredential
        self.quickCredential = quickCredential
        self.certSha256Pin = certSha256Pin.map(CertificatePinning.normalizePin)
    }
}

/// Non-secret shared settings stored in the App Group container readable by both the app
/// and the Control Center extension (plan 7.3).
public struct SharedHubSettings: Codable, Sendable, Equatable {
    public var endpoint: HubEndpoint?
    public var hubId: String?
    public var tvId: String?
    public var deviceId: String?
    public var role: DeviceRole
    public var unlockPolicy: QuickCredentialUnlockPolicy
    public var localOnlyMode: Bool
    public var autoOpenKeyboardOnTVPrompt: Bool
    public var earlyCommitEnabled: Bool
    public var usesSoundbarOrReceiver: Bool
    public var onSwitchedPowerStrip: Bool
    public var demoModeEnabled: Bool
    public var tvModelYear: String

    public init(
        endpoint: HubEndpoint? = nil,
        hubId: String? = nil,
        tvId: String? = nil,
        deviceId: String? = nil,
        role: DeviceRole = .owner,
        unlockPolicy: QuickCredentialUnlockPolicy = .allowWhileLocked,
        localOnlyMode: Bool = false,
        autoOpenKeyboardOnTVPrompt: Bool = false,
        earlyCommitEnabled: Bool = false,
        usesSoundbarOrReceiver: Bool = false,
        onSwitchedPowerStrip: Bool = false,
        demoModeEnabled: Bool = false,
        tvModelYear: String = "2022–2023 (Tizen 6.5–7.0)"
    ) {
        self.endpoint = endpoint
        self.hubId = hubId
        self.tvId = tvId
        self.deviceId = deviceId
        self.role = role
        self.unlockPolicy = unlockPolicy
        self.localOnlyMode = localOnlyMode
        self.autoOpenKeyboardOnTVPrompt = autoOpenKeyboardOnTVPrompt
        self.earlyCommitEnabled = earlyCommitEnabled
        self.usesSoundbarOrReceiver = usesSoundbarOrReceiver
        self.onSwitchedPowerStrip = onSwitchedPowerStrip
        self.demoModeEnabled = demoModeEnabled
        self.tvModelYear = tvModelYear
    }
}

/// Abstract credential store allowing real Keychain usage on iOS and deterministic in-memory
/// testing in SwiftPM unit tests.
public protocol CredentialStoreProtocol: Sendable {
    func saveFullCredential(_ token: String, hubId: String) throws
    func loadFullCredential(hubId: String) throws -> String?
    func saveQuickCredential(_ token: String, hubId: String, policy: QuickCredentialUnlockPolicy) throws
    func loadQuickCredential(hubId: String) throws -> String?
    func updateQuickCredentialPolicy(_ policy: QuickCredentialUnlockPolicy, hubId: String) throws
    func saveCertPin(_ pin: String, hubId: String) throws
    func loadCertPin(hubId: String) throws -> String?
    func clearAll(hubId: String) throws
}

/// Abstract shared-settings store (backed by App Group `UserDefaults` on iOS).
public protocol SharedSettingsStoreProtocol: Sendable {
    func load() -> SharedHubSettings
    func save(_ settings: SharedHubSettings)
}

public enum KeychainError: Error, Sendable, Equatable, LocalizedError {
    case interactionNotAllowed
    case unexpectedStatus(OSStatus)

    public var errorDescription: String? {
        switch self {
        case .interactionNotAllowed:
            return "Credential is locked while the device is locked. Unlock to use."
        case .unexpectedStatus(let status):
            return "Keychain operation failed with status \(status)."
        }
    }
}

/// Production Apple Keychain implementation following plan 7.1 and 7.3:
/// - Full credential: `kSecAttrAccessibleWhenUnlockedThisDeviceOnly` in the app's private group.
/// - Quick credential & cert pin: in the shared keychain access group so the Control Center
///   extension can execute `POST /v1/quick` without launching the app.
/// - Re-storing quick credential toggles between `AfterFirstUnlockThisDeviceOnly` and
///   `WhenUnlockedThisDeviceOnly`.
public final class KeychainCredentialStore: CredentialStoreProtocol, @unchecked Sendable {
    private let sharedAccessGroup: String?

    /// Resolves `$(AppIdentifierPrefix)group.com.remotetv.shared` from `Info.plist` when built
    /// in Xcode so Keychain Sharing works for any Apple Developer Team ID without `-34018` errors.
    public static func resolvedSharedAccessGroup(bundle: Bundle = .main) -> String? {
        if let prefix = bundle.object(forInfoDictionaryKey: "AppIdentifierPrefix") as? String,
           !prefix.isEmpty,
           !prefix.contains("$(") {
            return "\(prefix)\(RemoteTVSharedIdentifiers.sharedKeychainAccessGroup)"
        }
        return nil
    }

    public init(sharedAccessGroup: String? = KeychainCredentialStore.resolvedSharedAccessGroup()) {
        self.sharedAccessGroup = sharedAccessGroup
    }

    public func saveFullCredential(_ token: String, hubId: String) throws {
        try upsert(
            value: token,
            service: RemoteTVSharedIdentifiers.fullKeychainService,
            account: hubId,
            accessibility: kSecAttrAccessibleWhenUnlockedThisDeviceOnly,
            accessGroup: nil
        )
    }

    public func loadFullCredential(hubId: String) throws -> String? {
        try read(
            service: RemoteTVSharedIdentifiers.fullKeychainService,
            account: hubId,
            accessGroup: nil
        )
    }

    public func saveQuickCredential(_ token: String, hubId: String, policy: QuickCredentialUnlockPolicy) throws {
        let accessibility: CFString = policy == .requireUnlock
            ? kSecAttrAccessibleWhenUnlockedThisDeviceOnly
            : kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        try upsert(
            value: token,
            service: RemoteTVSharedIdentifiers.quickKeychainService,
            account: hubId,
            accessibility: accessibility,
            accessGroup: sharedAccessGroup
        )
    }

    public func loadQuickCredential(hubId: String) throws -> String? {
        try read(
            service: RemoteTVSharedIdentifiers.quickKeychainService,
            account: hubId,
            accessGroup: sharedAccessGroup
        )
    }

    public func updateQuickCredentialPolicy(_ policy: QuickCredentialUnlockPolicy, hubId: String) throws {
        guard let existing = try loadQuickCredential(hubId: hubId) else { return }
        try saveQuickCredential(existing, hubId: hubId, policy: policy)
    }

    public func saveCertPin(_ pin: String, hubId: String) throws {
        try upsert(
            value: CertificatePinning.normalizePin(pin),
            service: RemoteTVSharedIdentifiers.pinKeychainService,
            account: hubId,
            accessibility: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            accessGroup: sharedAccessGroup
        )
    }

    public func loadCertPin(hubId: String) throws -> String? {
        try read(
            service: RemoteTVSharedIdentifiers.pinKeychainService,
            account: hubId,
            accessGroup: sharedAccessGroup
        )
    }

    public func clearAll(hubId: String) throws {
        delete(service: RemoteTVSharedIdentifiers.fullKeychainService, account: hubId, accessGroup: nil)
        delete(service: RemoteTVSharedIdentifiers.quickKeychainService, account: hubId, accessGroup: sharedAccessGroup)
        delete(service: RemoteTVSharedIdentifiers.pinKeychainService, account: hubId, accessGroup: sharedAccessGroup)
    }

    private func upsert(
        value: String,
        service: String,
        account: String,
        accessibility: CFString,
        accessGroup: String?
    ) throws {
        let data = Data(value.utf8)
        delete(service: service, account: account, accessGroup: accessGroup)

        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrAccessible as String: accessibility,
            kSecValueData as String: data
        ]
        if let accessGroup {
            query[kSecAttrAccessGroup as String] = accessGroup
        }

        let status = SecItemAdd(query as CFDictionary, nil)
        guard status == errSecSuccess else {
            throw mapStatus(status)
        }
    }

    private func read(service: String, account: String, accessGroup: String?) throws -> String? {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne
        ]
        if let accessGroup {
            query[kSecAttrAccessGroup as String] = accessGroup
        }

        var result: AnyObject?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound {
            return nil
        }
        guard status == errSecSuccess else {
            throw mapStatus(status)
        }
        guard let data = result as? Data else {
            return nil
        }
        return String(data: data, encoding: .utf8)
    }

    private func delete(service: String, account: String, accessGroup: String?) {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account
        ]
        if let accessGroup {
            query[kSecAttrAccessGroup as String] = accessGroup
        }
        SecItemDelete(query as CFDictionary)
    }

    private func mapStatus(_ status: OSStatus) -> KeychainError {
        if status == errSecInteractionNotAllowed {
            return .interactionNotAllowed
        }
        return .unexpectedStatus(status)
    }
}

/// App Group `UserDefaults`-backed store for non-secret settings shared with the extension.
public final class AppGroupSettingsStore: SharedSettingsStoreProtocol, @unchecked Sendable {
    private let defaults: UserDefaults
    private let storageKey = "com.remotetv.shared_settings.v1"
    private let lock = NSLock()

    public init(suiteName: String? = RemoteTVSharedIdentifiers.appGroupID) {
        if let suiteName, let suiteDefaults = UserDefaults(suiteName: suiteName) {
            self.defaults = suiteDefaults
        } else {
            self.defaults = .standard
        }
    }

    public func load() -> SharedHubSettings {
        lock.withLock {
            guard let data = defaults.data(forKey: storageKey),
                  let decoded = try? JSONDecoder().decode(SharedHubSettings.self, from: data) else {
                return SharedHubSettings()
            }
            return decoded
        }
    }

    public func save(_ settings: SharedHubSettings) {
        lock.withLock {
            if let data = try? JSONEncoder().encode(settings) {
                defaults.set(data, forKey: storageKey)
            }
        }
    }
}

/// In-memory credential store for unit tests and Demo mode, faithfully enforcing simulated lock states.
public final class InMemoryCredentialStore: CredentialStoreProtocol, @unchecked Sendable {
    private let lock = NSLock()
    private var fullTokens: [String: String] = [:]
    private var quickTokens: [String: (token: String, policy: QuickCredentialUnlockPolicy)] = [:]
    private var certPins: [String: String] = [:]
    public var simulatedDeviceLocked: Bool = false
    public var simulatedBeforeFirstUnlock: Bool = false

    public init() {}

    public func saveFullCredential(_ token: String, hubId: String) throws {
        try lock.withLock {
            if simulatedDeviceLocked || simulatedBeforeFirstUnlock {
                throw KeychainError.interactionNotAllowed
            }
            fullTokens[hubId] = token
        }
    }

    public func loadFullCredential(hubId: String) throws -> String? {
        try lock.withLock {
            if simulatedDeviceLocked || simulatedBeforeFirstUnlock {
                throw KeychainError.interactionNotAllowed
            }
            return fullTokens[hubId]
        }
    }

    public func saveQuickCredential(_ token: String, hubId: String, policy: QuickCredentialUnlockPolicy) throws {
        try lock.withLock {
            if simulatedBeforeFirstUnlock || (policy == .requireUnlock && simulatedDeviceLocked) {
                throw KeychainError.interactionNotAllowed
            }
            quickTokens[hubId] = (token, policy)
        }
    }

    public func loadQuickCredential(hubId: String) throws -> String? {
        try lock.withLock {
            guard let entry = quickTokens[hubId] else { return nil }
            if simulatedBeforeFirstUnlock {
                throw KeychainError.interactionNotAllowed
            }
            if entry.policy == .requireUnlock && simulatedDeviceLocked {
                throw KeychainError.interactionNotAllowed
            }
            return entry.token
        }
    }

    public func updateQuickCredentialPolicy(_ policy: QuickCredentialUnlockPolicy, hubId: String) throws {
        try lock.withLock {
            if simulatedDeviceLocked || simulatedBeforeFirstUnlock {
                throw KeychainError.interactionNotAllowed
            }
            if let existing = quickTokens[hubId] {
                quickTokens[hubId] = (existing.token, policy)
            }
        }
    }

    public func saveCertPin(_ pin: String, hubId: String) throws {
        lock.withLock {
            certPins[hubId] = CertificatePinning.normalizePin(pin)
        }
    }

    public func loadCertPin(hubId: String) throws -> String? {
        lock.withLock { certPins[hubId] }
    }

    public func clearAll(hubId: String) throws {
        lock.withLock {
            fullTokens.removeValue(forKey: hubId)
            quickTokens.removeValue(forKey: hubId)
            certPins.removeValue(forKey: hubId)
        }
    }

    public func quickPolicy(for hubId: String) -> QuickCredentialUnlockPolicy? {
        lock.withLock { quickTokens[hubId]?.policy }
    }
}

/// In-memory settings store for unit tests and SwiftUI previews.
public final class InMemorySettingsStore: SharedSettingsStoreProtocol, @unchecked Sendable {
    private let lock = NSLock()
    private var settings: SharedHubSettings

    public init(initial: SharedHubSettings = SharedHubSettings()) {
        self.settings = initial
    }

    public func load() -> SharedHubSettings {
        lock.withLock { settings }
    }

    public func save(_ settings: SharedHubSettings) {
        lock.withLock { self.settings = settings }
    }
}
