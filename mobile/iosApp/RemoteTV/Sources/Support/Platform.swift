import SwiftUI
#if canImport(UIKit)
import UIKit
#endif

/// Haptics on every press (plan 7.5).
enum Haptics {
    @MainActor static func tap() {
        #if os(iOS)
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        #endif
    }

    @MainActor static func tick() {
        #if os(iOS)
        UISelectionFeedbackGenerator().selectionChanged()
        #endif
    }

    @MainActor static func result(_ ok: Bool) {
        #if os(iOS)
        UINotificationFeedbackGenerator().notificationOccurred(ok ? .success : .warning)
        #endif
    }
}

/// iOS-only modifiers kept in one place so the sources also typecheck against the macOS SDK.
extension View {
    func rtvInlineTitle() -> some View {
        #if os(iOS)
        navigationBarTitleDisplayMode(.inline)
        #else
        self
        #endif
    }

    func rtvPlainEntry() -> some View {
        #if os(iOS)
        textInputAutocapitalization(.never).autocorrectionDisabled()
        #else
        autocorrectionDisabled()
        #endif
    }

    func rtvNumbers() -> some View {
        #if os(iOS)
        keyboardType(.numbersAndPunctuation).textInputAutocapitalization(.never).autocorrectionDisabled()
        #else
        self
        #endif
    }
}
