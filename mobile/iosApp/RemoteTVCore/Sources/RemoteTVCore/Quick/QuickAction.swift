import Foundation

/// The closed list of actions a Control Center / Lock Screen control may perform (plan 7.3).
/// Power, keys, text, tools and natural language are not reachable from a system surface.
public enum QuickAction: String, CaseIterable, Codable, Sendable {
    case playPause = "play_pause"
    case pause
    case muteToggle = "mute_toggle"
    case volumeUp = "volume_up"
    case volumeDown = "volume_down"

    public var title: String {
        switch self {
        case .playPause: "Play/Pause"
        case .pause: "Pause"
        case .muteToggle: "Mute"
        case .volumeUp: "Volume Up"
        case .volumeDown: "Volume Down"
        }
    }

    public var systemImage: String {
        switch self {
        case .playPause: "playpause.fill"
        case .pause: "pause.fill"
        case .muteToggle: "speaker.slash.fill"
        case .volumeUp: "speaker.plus.fill"
        case .volumeDown: "speaker.minus.fill"
        }
    }

    /// Samsung WSS key name (hub/remotetv/core/keys.py). Samsung has no single play/pause key on
    /// the network channel [U], so `play_pause` alternates PLAY and PAUSE using the last one sent.
    public func samsungKey(lastMediaKey: String?) -> String {
        switch self {
        case .playPause: lastMediaKey == "KEY_PAUSE" ? "KEY_PLAY" : "KEY_PAUSE"
        case .pause: "KEY_PAUSE"
        case .muteToggle: "KEY_MUTE"
        case .volumeUp: "KEY_VOLUP"
        case .volumeDown: "KEY_VOLDOWN"
        }
    }
}

/// Local caps for system-surface actions (plan 7.3): 30 actions a minute in total, and at most
/// five volume-up steps a minute because the volume cannot be read from the extension.
public struct QuickRateLimiter: Sendable {
    public static let totalPerMinute = 30
    public static let volumeUpPerMinute = 5
    private static let key = "quick.rate.log.v1"

    public init() {}

    /// Returns nil when allowed (and records the action), or a user-facing refusal.
    public func admit(_ action: QuickAction, now: Date = Date(),
                      defaults: UserDefaults = AppGroup.defaults) -> String? {
        let cutoff = now.timeIntervalSince1970 - 60
        var log = (defaults.array(forKey: Self.key) as? [[String: Any]] ?? [])
            .filter { ($0["t"] as? Double ?? 0) > cutoff }
        if log.count >= Self.totalPerMinute {
            return "Too many quick actions this minute. Open the app."
        }
        if action == .volumeUp,
           log.filter({ $0["a"] as? String == QuickAction.volumeUp.rawValue }).count >= Self.volumeUpPerMinute {
            return "Volume up is limited to 5 steps a minute from Control Center."
        }
        log.append(["t": now.timeIntervalSince1970, "a": action.rawValue])
        defaults.set(log, forKey: Self.key)
        return nil
    }
}
