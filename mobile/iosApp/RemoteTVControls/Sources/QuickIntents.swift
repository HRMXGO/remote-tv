import AppIntents
import Foundation
import RemoteTVCore

/// The closed list of system-surface actions (plan 7.3), as an App Intents enum.
enum TVQuickActionOption: String, AppEnum {
    case playPause = "play_pause"
    case pause
    case muteToggle = "mute_toggle"
    case volumeUp = "volume_up"
    case volumeDown = "volume_down"

    static var typeDisplayRepresentation: TypeDisplayRepresentation { "TV Action" }

    static var caseDisplayRepresentations: [TVQuickActionOption: DisplayRepresentation] {
        [
            .playPause: DisplayRepresentation(title: "Play/Pause", image: .init(systemName: "playpause.fill")),
            .pause: DisplayRepresentation(title: "Pause", image: .init(systemName: "pause.fill")),
            .muteToggle: DisplayRepresentation(title: "Mute", image: .init(systemName: "speaker.slash.fill")),
            .volumeUp: DisplayRepresentation(title: "Volume Up", image: .init(systemName: "speaker.plus.fill")),
            .volumeDown: DisplayRepresentation(title: "Volume Down", image: .init(systemName: "speaker.minus.fill")),
        ]
    }

    var action: QuickAction { QuickAction(rawValue: rawValue) ?? .pause }
}

/// Which action a placed control performs (chosen when the owner adds it to Control Center).
struct TVControlConfiguration: ControlConfigurationIntent {
    static let title: LocalizedStringResource = "TV Control"

    @Parameter(title: "Action", default: .playPause)
    var action: TVQuickActionOption

    init() {}
    init(action: TVQuickActionOption) { self.action = action }
}

/// Runs in the widget extension's process (plan 7.3 assumption). It talks to the TV directly:
/// the Samsung token and certificate pin come from the keychain group shared with the app; with
/// "Require unlock" they are stored WhenUnlocked, so this fails closed on a locked phone.
enum QuickIntentRunner {
    static func run(_ option: TVQuickActionOption) async -> String {
        let service = QuickActionService(secrets: KeychainSecretStore())
        switch await service.perform(option.action) {
        case .sent(let msg): return msg
        case .refused(let why): return why
        }
    }
}

/// Default control intent: allowed on a locked phone (plan 7.3, G1d).
struct QuickActionIntent: AppIntent {
    static let title: LocalizedStringResource = "TV Quick Action"
    static let description = IntentDescription("Pause, mute or change the volume on your TV.")
    static let openAppWhenRun = false
    static var authenticationPolicy: IntentAuthenticationPolicy { .alwaysAllowed }

    @Parameter(title: "Action")
    var action: TVQuickActionOption

    init() { action = .playPause }
    init(action: TVQuickActionOption) { self.action = action }

    func perform() async throws -> some IntentResult & ProvidesDialog {
        if SharedTVSettings.load().requiresUnlock {
            return .result(dialog: "Unlock to use this control, or place the “unlock first” control.")
        }
        return .result(dialog: IntentDialog(stringLiteral: await QuickIntentRunner.run(action)))
    }
}

/// Same actions, but iOS asks for Face ID / passcode first (plan 7.3 "Require unlock").
struct LockedQuickActionIntent: AppIntent {
    static let title: LocalizedStringResource = "TV Quick Action (Unlock First)"
    static let description = IntentDescription("Asks to unlock, then pauses, mutes or changes the volume on your TV.")
    static let openAppWhenRun = false
    static var authenticationPolicy: IntentAuthenticationPolicy { .requiresLocalDeviceAuthentication }

    @Parameter(title: "Action")
    var action: TVQuickActionOption

    init() { action = .playPause }
    init(action: TVQuickActionOption) { self.action = action }

    func perform() async throws -> some IntentResult & ProvidesDialog {
        .result(dialog: IntentDialog(stringLiteral: await QuickIntentRunner.run(action)))
    }
}

// No AppShortcutsProvider on purpose (plan 7.3, 9.7): Siri phrases cannot respect "everything on the phone".
