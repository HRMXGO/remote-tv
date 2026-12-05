import Foundation

/// Early-safe speech command matcher per plan 6.4.
///
/// Early commit is OFF by default (OD-23 & HUB_API.md) and only matches a closed set of
/// trivially reversible commands when a partial transcript has been stable for >= 150 ms:
/// - one volume step up or down
/// - mute / unmute
/// - play / pause
///
/// Numbers ("volume twenty"), navigation, OK, and anything that leaves a screen are NEVER early-safe.
public enum EarlySafeCommand: String, Sendable, Equatable, CaseIterable {
    case volumeUp = "volume_up"
    case volumeDown = "volume_down"
    case mute
    case unmute
    case play
    case pause
}

public struct EarlyCommitMatcher: Sendable {
    public static let minimumStabilityMs: Int64 = 150

    private static let exactMatches: [String: EarlySafeCommand] = [
        "volume up": .volumeUp,
        "louder": .volumeUp,
        "turn it up": .volumeUp,
        "turn up": .volumeUp,
        "volume down": .volumeDown,
        "quieter": .volumeDown,
        "softer": .volumeDown,
        "turn it down": .volumeDown,
        "turn down": .volumeDown,
        "mute": .mute,
        "mute tv": .mute,
        "mute the tv": .mute,
        "unmute": .unmute,
        "unmute tv": .unmute,
        "unmute the tv": .unmute,
        "play": .play,
        "resume": .play,
        "pause": .pause,
        "pause tv": .pause,
        "pause the tv": .pause
    ]

    public init() {}

    /// Matches a normalized transcript against the closed early-safe set.
    /// Rejects anything containing digits or number words to avoid committing partial numbers.
    public static func match(_ transcript: String) -> EarlySafeCommand? {
        let normalized = normalize(transcript)
        guard !normalized.isEmpty else { return nil }
        if normalized.rangeOfCharacter(from: .decimalDigits) != nil {
            return nil
        }
        return exactMatches[normalized]
    }

    public static func normalize(_ text: String) -> String {
        let lower = text.lowercased()
        let allowed = lower.unicodeScalars.map { scalar -> Character in
            if CharacterSet.alphanumerics.contains(scalar) || CharacterSet.whitespaces.contains(scalar) {
                return Character(scalar)
            }
            return " "
        }
        return String(allowed)
            .split(whereSeparator: { $0.isWhitespace })
            .joined(separator: " ")
    }
}

/// Tracks partial transcript stability to enforce the 150 ms stability gate at finger release (plan 6.4).
public struct PartialStabilityTracker: Sendable {
    public private(set) var lastNormalizedText: String = ""
    public private(set) var lastChangedAtMs: Int64?

    public init() {}

    public mutating func reset() {
        lastNormalizedText = ""
        lastChangedAtMs = nil
    }

    public mutating func recordPartial(_ text: String, nowMs: Int64) {
        let normalized = EarlyCommitMatcher.normalize(text)
        if normalized != lastNormalizedText {
            lastNormalizedText = normalized
            lastChangedAtMs = nowMs
        }
    }

    /// Returns the early-safe command if the current partial has remained unchanged for >= 150 ms.
    public func earlySafeCommand(atReleaseMs nowMs: Int64) -> EarlySafeCommand? {
        guard let changedAt = lastChangedAtMs else { return nil }
        guard (nowMs - changedAt) >= EarlyCommitMatcher.minimumStabilityMs else { return nil }
        return EarlyCommitMatcher.match(lastNormalizedText)
    }
}
