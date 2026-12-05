import Foundation
import UIKit

/// Tactile haptic feedback for every button press, trackpad tick, and outcome (plan 3.2, 7.5).
@MainActor
public enum HapticFeedback {
    private static let lightImpact = UIImpactFeedbackGenerator(style: .light)
    private static let mediumImpact = UIImpactFeedbackGenerator(style: .medium)
    private static let selection = UISelectionFeedbackGenerator()
    private static let notification = UINotificationFeedbackGenerator()

    public static func keyTap() {
        lightImpact.impactOccurred()
    }

    public static func swipeTick() {
        selection.selectionChanged()
    }

    public static func primaryAction() {
        mediumImpact.impactOccurred()
    }

    public static func success() {
        notification.notificationOccurred(.success)
    }

    public static func warning() {
        notification.notificationOccurred(.warning)
    }

    public static func error() {
        notification.notificationOccurred(.error)
    }
}
