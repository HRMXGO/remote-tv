import RemoteTVKit
import SwiftUI

/// Accessible remote button supporting single tap AND press-and-hold repeats paced by the hub
/// with 100 ms credit refreshes and automatic `up` on release, cancellation, or disappear (plan 4.8).
public struct HoldRepeatButton<Label: View>: View {
    private let key: LogicalKey
    private let accessibilityLabelText: String
    private let onTap: () -> Void
    private let onHoldStart: () -> Void
    private let onHoldEnd: () -> Void
    private let label: () -> Label

    @State private var isPressed: Bool = false
    @State private var didEnterHold: Bool = false
    @State private var holdArmTask: Task<Void, Never>?

    public init(
        key: LogicalKey,
        accessibilityLabel: String,
        onTap: @escaping () -> Void,
        onHoldStart: @escaping () -> Void,
        onHoldEnd: @escaping () -> Void,
        @ViewBuilder label: @escaping () -> Label
    ) {
        self.key = key
        self.accessibilityLabelText = accessibilityLabel
        self.onTap = onTap
        self.onHoldStart = onHoldStart
        self.onHoldEnd = onHoldEnd
        self.label = label
    }

    public var body: some View {
        label()
            .scaleEffect(isPressed ? 0.94 : 1.0)
            .animation(.easeOut(duration: 0.1), value: isPressed)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in
                        guard !isPressed else { return }
                        isPressed = true
                        didEnterHold = false
                        HapticFeedback.keyTap()

                        holdArmTask?.cancel()
                        holdArmTask = Task { @MainActor in
                            try? await Task.sleep(for: .milliseconds(260))
                            guard !Task.isCancelled, isPressed else { return }
                            didEnterHold = true
                            onHoldStart()
                        }
                    }
                    .onEnded { _ in
                        endPress()
                    }
            )
            .onDisappear {
                if didEnterHold {
                    onHoldEnd()
                }
                holdArmTask?.cancel()
                isPressed = false
                didEnterHold = false
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(accessibilityLabelText)
            .accessibilityAddTraits(.isButton)
            .accessibilityAction {
                HapticFeedback.keyTap()
                onTap()
            }
    }

    private func endPress() {
        holdArmTask?.cancel()
        holdArmTask = nil
        if didEnterHold {
            onHoldEnd()
        } else if isPressed {
            onTap()
        }
        isPressed = false
        didEnterHold = false
    }
}
