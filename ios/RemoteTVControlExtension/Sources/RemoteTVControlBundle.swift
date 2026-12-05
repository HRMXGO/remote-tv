import AppIntents
import RemoteTVKit
import SwiftUI
import WidgetKit

/// WidgetKit bundle providing Lock Screen, Control Center, and Action Button controls (plan 7.1, 7.3).
///
/// Ships two explicit control kinds per plan 7.3:
/// - `QuickTVControlWidget`: `.alwaysAllowed` (works while locked unless "Require Unlock" is on in Keychain).
/// - `LockedTVControlWidget`: `.requiresLocalDeviceAuthentication` (prompts Face ID / passcode before running).
@main
struct RemoteTVControlBundle: WidgetBundle {
    var body: some Widget {
        QuickTVControlWidget()
        LockedTVControlWidget()
    }
}

struct QuickTVControlWidget: ControlWidget {
    var body: some ControlWidgetConfiguration {
        AppIntentControlConfiguration(
            kind: RemoteTVSharedIdentifiers.controlWidgetKind,
            intent: TVControlConfigurationIntent.self
        ) { configuration in
            ControlWidgetButton(action: QuickActionIntent(action: configuration.action)) {
                Label(configuration.action.shortLabel, systemImage: configuration.action.symbolName)
            }
        }
        .displayName("TV Quick Control")
        .description("Pause, mute, or adjust volume from Control Center, the Lock Screen, or Action Button.")
    }
}

struct LockedTVControlWidget: ControlWidget {
    var body: some ControlWidgetConfiguration {
        AppIntentControlConfiguration(
            kind: RemoteTVSharedIdentifiers.lockedControlWidgetKind,
            intent: TVControlConfigurationIntent.self
        ) { configuration in
            ControlWidgetButton(action: LockedQuickActionIntent(action: configuration.action)) {
                Label(configuration.action.shortLabel, systemImage: configuration.action.symbolName)
            }
        }
        .displayName("TV Quick Control (Unlock First)")
        .description("Requires Face ID or passcode before sending Pause, Mute, or Volume.")
    }
}
