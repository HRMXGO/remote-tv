import AppIntents
import SwiftUI
import WidgetKit

/// Control Center / Lock Screen / Action button controls (plan 7.1, 7.3). Two kinds, because an
/// intent's authentication policy is fixed per type: "TV" (works locked) and "TV (unlock first)".
@main
struct RemoteTVControlsBundle: WidgetBundle {
    var body: some Widget {
        TVQuickControl()
        TVUnlockFirstControl()
    }
}

struct TVQuickControl: ControlWidget {
    static let kind = "app.remotetv.phone.control.quick"

    var body: some ControlWidgetConfiguration {
        AppIntentControlConfiguration(kind: Self.kind, intent: TVControlConfiguration.self) { config in
            ControlWidgetButton(action: QuickActionIntent(action: config.action)) {
                Label(config.action.action.title, systemImage: config.action.action.systemImage)
            }
        }
        .displayName("TV")
        .description("Pause, mute or change the volume, even from the Lock Screen.")
    }
}

struct TVUnlockFirstControl: ControlWidget {
    static let kind = "app.remotetv.phone.control.unlock"

    var body: some ControlWidgetConfiguration {
        AppIntentControlConfiguration(kind: Self.kind, intent: TVControlConfiguration.self) { config in
            ControlWidgetButton(action: LockedQuickActionIntent(action: config.action)) {
                Label(config.action.action.title, systemImage: config.action.action.systemImage)
            }
        }
        .displayName("TV (unlock first)")
        .description("Asks for Face ID or your passcode, then pauses, mutes or changes the volume.")
    }
}
