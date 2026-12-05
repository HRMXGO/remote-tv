import AppIntents
import Foundation
import RemoteTVKit

/// Closed set of quick actions exposed to Control Center, Lock Screen, and Action Button (plan 7.3).
public enum TVQuickActionOption: String, AppEnum, Sendable {
    case playPause = "play_pause"
    case pause
    case muteToggle = "mute_toggle"
    case volumeDown = "volume_down"
    case volumeUp = "volume_up"

    public static var typeDisplayRepresentation: TypeDisplayRepresentation {
        TypeDisplayRepresentation(name: "TV Quick Action")
    }

    public static var caseDisplayRepresentations: [TVQuickActionOption: DisplayRepresentation] {
        [
            .playPause: DisplayRepresentation(title: "Play / Pause", image: .init(systemName: "playpause.fill")),
            .pause: DisplayRepresentation(title: "Pause", image: .init(systemName: "pause.fill")),
            .muteToggle: DisplayRepresentation(title: "Toggle Mute", image: .init(systemName: "speaker.slash")),
            .volumeDown: DisplayRepresentation(title: "Volume Down", image: .init(systemName: "speaker.wave.1.fill")),
            .volumeUp: DisplayRepresentation(title: "Volume Up", image: .init(systemName: "speaker.wave.3.fill"))
        ]
    }

    public var hubAction: QuickAction {
        QuickAction(rawValue: rawValue) ?? .playPause
    }

    public var shortLabel: String {
        switch self {
        case .playPause: return "Play/Pause"
        case .pause: return "Pause"
        case .muteToggle: return "Mute"
        case .volumeDown: return "Vol −"
        case .volumeUp: return "Vol +"
        }
    }

    public var symbolName: String {
        hubAction.symbolName
    }
}

/// Configuration intent letting users choose which quick action each Control Center / Lock Screen
/// button performs.
public struct TVControlConfigurationIntent: ControlConfigurationIntent {
    public static var title: LocalizedStringResource = "Configure TV Quick Control"

    @Parameter(title: "Action", default: .playPause)
    public var action: TVQuickActionOption

    public init() {
        self.action = .playPause
    }

    public init(action: TVQuickActionOption) {
        self.action = action
    }
}

/// Default quick-action intent running with `.alwaysAllowed` so Play/Pause, Mute, and Volume
/// work directly from a locked iPhone (plan 7.3).
///
/// If the user enables "Require Unlock" in Settings, the quick credential in Keychain is re-stored as
/// `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`, so this intent fails closed while locked with
/// "Unlock your iPhone to use this control" even before Control Center reloads.
public struct QuickActionIntent: AppIntent {
    public static var title: LocalizedStringResource = "TV Quick Action"
    public static var description = IntentDescription("Sends Play/Pause, Mute, or Volume to the paired TV hub.")
    public static var openAppWhenRun: Bool = false
    public static var authenticationPolicy: IntentAuthenticationPolicy { .alwaysAllowed }

    @Parameter(title: "Action")
    public var action: TVQuickActionOption

    public init() {
        self.action = .playPause
    }

    public init(action: TVQuickActionOption) {
        self.action = action
    }

    public func perform() async throws -> some IntentResult & ProvidesDialog {
        let runner = QuickActionRunner()
        let outcome = try await runner.execute(action: action.hubAction)
        return .result(dialog: IntentDialog(stringLiteral: outcome.message))
    }
}

/// Unlock-first counterpart using `.requiresLocalDeviceAuthentication` so iOS asks for Face ID /
/// Touch ID / passcode before sending the quick action (plan 7.3).
public struct LockedQuickActionIntent: AppIntent {
    public static var title: LocalizedStringResource = "TV Quick Action (Unlock First)"
    public static var description = IntentDescription("Requires device unlock before sending Play/Pause, Mute, or Volume to the paired TV hub.")
    public static var openAppWhenRun: Bool = false
    public static var authenticationPolicy: IntentAuthenticationPolicy { .requiresLocalDeviceAuthentication }

    @Parameter(title: "Action")
    public var action: TVQuickActionOption

    public init() {
        self.action = .playPause
    }

    public init(action: TVQuickActionOption) {
        self.action = action
    }

    public func perform() async throws -> some IntentResult & ProvidesDialog {
        let runner = QuickActionRunner()
        let outcome = try await runner.execute(action: action.hubAction)
        return .result(dialog: IntentDialog(stringLiteral: outcome.message))
    }
}

// Note: Intentionally NO `AppShortcutsProvider` is compiled in (plan 7.3 & 9.7):
// Siri phrases cannot enforce Local-only privacy mode at runtime.
