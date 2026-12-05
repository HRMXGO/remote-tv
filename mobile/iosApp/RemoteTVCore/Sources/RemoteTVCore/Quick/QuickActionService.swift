import Foundation

/// Runs one quick action from a system surface: limits, token and pin from the shared stores,
/// one key over the TV's WebSocket, then saves anything learned (rotated token, first pin).
public struct QuickActionService: @unchecked Sendable {  // UserDefaults is thread-safe
    public let secrets: SecretStore
    public let defaults: UserDefaults
    private static let lastMediaKey = "quick.last_media_key"

    public init(secrets: SecretStore, defaults: UserDefaults = AppGroup.defaults) {
        self.secrets = secrets
        self.defaults = defaults
    }

    public enum Outcome: Sendable, Equatable {
        case sent(String)
        case refused(String)
    }

    public func perform(_ action: QuickAction, now: Date = Date()) async -> Outcome {
        let settings = SharedTVSettings.load(from: defaults)
        guard let host = settings.tvHost, !host.isEmpty else {
            return .refused(QuickRemoteError.notPaired.description)
        }
        if let refusal = QuickRateLimiter().admit(action, now: now, defaults: defaults) {
            return .refused(refusal)
        }
        let token = secrets.get(SecretKeys.tvToken(host: host))
        let pin = secrets.get(SecretKeys.tvCertPin(host: host))
        let key = action.samsungKey(lastMediaKey: defaults.string(forKey: Self.lastMediaKey))
        let remote = SamsungQuickRemote(
            endpoint: TVEndpoint(host: host, port: settings.tvWsPort, tls: settings.tvTls,
                                 clientName: settings.tvClientName),
            token: token, pinnedCertSHA256: pin)
        do {
            let r = try await remote.send(keys: [key])
            let access = SecretKeys.access(for: SecretKeys.tvToken(host: host), requireUnlock: settings.requiresUnlock)
            if let t = r.newToken { secrets.put(SecretKeys.tvToken(host: host), t, access: access) }
            if pin == nil, let fp = r.certSHA256 { secrets.put(SecretKeys.tvCertPin(host: host), fp, access: access) }
            if key == "KEY_PLAY" || key == "KEY_PAUSE" { defaults.set(key, forKey: Self.lastMediaKey) }
            return .sent("\(action.title): sent")
        } catch let e as QuickRemoteError {
            return .refused(e.description)
        } catch {
            return .refused(QuickRemoteError.unreachable(SamsungQuickRemote.short(error)).description)
        }
    }
}
