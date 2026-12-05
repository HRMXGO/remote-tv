import SwiftUI

/// A remote key: tap sends one press; holding (> 260 ms) starts a brain-paced repeat that the
/// app refreshes every 100 ms and ends on release, on cancel and when the view disappears (plan 4.8).
struct HoldButton<Label: View>: View {
    @Environment(BrainController.self) private var brain
    let key: String
    let accessibility: String
    var repeats = true
    @ViewBuilder let label: () -> Label

    @State private var pressed = false
    @State private var holdId: String?
    @State private var arm: Task<Void, Never>?

    var body: some View {
        label()
            .scaleEffect(pressed ? 0.93 : 1)
            .animation(.easeOut(duration: 0.08), value: pressed)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in
                        guard !pressed else { return }
                        pressed = true
                        Haptics.tap()
                        guard repeats else { return }
                        arm = Task { @MainActor in
                            try? await Task.sleep(nanoseconds: 260_000_000)
                            guard !Task.isCancelled, pressed else { return }
                            holdId = brain.holdBegan(key)
                        }
                    }
                    .onEnded { _ in end(tapIfShort: true) }
            )
            .onDisappear { end(tapIfShort: false) }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(accessibility)
            .accessibilityAddTraits(.isButton)
            .accessibilityAction { Task { await brain.press(key) } }
    }

    private func end(tapIfShort: Bool) {
        arm?.cancel()
        arm = nil
        if let id = holdId {
            brain.holdEnded(id)
        } else if pressed, tapIfShort {
            Task { await brain.press(key) }
        }
        holdId = nil
        pressed = false
    }
}

/// Round key face used across the remote.
struct KeyFace: View {
    let systemImage: String
    var text: String?
    var size: CGFloat = 56
    var tint: Color = .primary

    var body: some View {
        VStack(spacing: 2) {
            Image(systemName: systemImage).font(.system(size: size * 0.36, weight: .semibold))
            if let text { Text(text).font(.caption2.weight(.medium)) }
        }
        .foregroundStyle(tint)
        .frame(width: size, height: size)
        .background(.thinMaterial, in: Circle())
        .overlay(Circle().strokeBorder(.quaternary))
    }
}
