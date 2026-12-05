import Foundation

/// Identifiers shared by the app and the Control Center extension.
/// Change them together with `project.yml` and both `.entitlements` files.
public enum AppGroup {
    /// App Group container for non-secret shared settings (TV host, client name, unlock policy).
    public static let identifier = "group.app.remotetv.phone"
    /// Keychain access group shared by the app and the extension (Keychain Sharing on both targets).
    /// The team prefix is resolved at run time from the app's entitlements when this is nil-prefixed.
    public static let sharedKeychainGroupSuffix = "app.remotetv.phone.shared"
    /// The keychain service name for every item this app stores.
    public static let keychainService = "app.remotetv.phone"

    /// `UserDefaults` for the App Group, or `.standard` when the group is unavailable (tests, macOS CLI).
    public static var defaults: UserDefaults {
        UserDefaults(suiteName: identifier) ?? .standard
    }
}

/// Non-secret settings both processes read. Written by the app, read by the extension.
public struct SharedTVSettings: Codable, Sendable, Equatable {
    public var tvHost: String?
    public var tvWsPort: Int
    public var tvTls: Bool
    /// The client name the brain uses in the Samsung URL. Samsung binds the token to it,
    /// so the extension must send the same name.
    public var tvClientName: String
    /// "always_allowed" (default) or "require_unlock" (plan 7.3).
    public var unlockPolicy: String

    public init(tvHost: String? = nil, tvWsPort: Int = 8002, tvTls: Bool = true,
                tvClientName: String = "RemoteTV", unlockPolicy: String = "always_allowed") {
        self.tvHost = tvHost
        self.tvWsPort = tvWsPort
        self.tvTls = tvTls
        self.tvClientName = tvClientName
        self.unlockPolicy = unlockPolicy
    }

    public static let defaultsKey = "shared.tv.settings.v1"

    public static func load(from defaults: UserDefaults = AppGroup.defaults) -> SharedTVSettings {
        guard let data = defaults.data(forKey: defaultsKey),
              let value = try? JSONDecoder().decode(SharedTVSettings.self, from: data) else {
            return SharedTVSettings()
        }
        return value
    }

    public func save(to defaults: UserDefaults = AppGroup.defaults) {
        if let data = try? JSONEncoder().encode(self) {
            defaults.set(data, forKey: Self.defaultsKey)
        }
    }

    public var requiresUnlock: Bool { unlockPolicy == "require_unlock" }
}
