import SwiftUI

/// Swipe pad (plan 3.2). Swipe mode (default): a swipe sends one arrow key, a tap sends OK, a
/// two-finger tap (or long press) sends Back, with a haptic tick per key. Pointer mode: moves a
/// cursor through the gadget's USB mouse; offered only when the gadget reports a mouse.
struct SwipePadView: View {
    @Environment(BrainController.self) private var brain
    let pointerMode: Bool

    @State private var lastStep: CGSize = .zero
    @State private var lastPoint: CGPoint?
    @State private var pending: (dx: Double, dy: Double) = (0, 0)

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 24, style: .continuous)
                .fill(.quaternary.opacity(0.5))
                .overlay(RoundedRectangle(cornerRadius: 24, style: .continuous).strokeBorder(.separator))
            VStack(spacing: 6) {
                Image(systemName: pointerMode ? "cursorarrow.motionlines" : "hand.draw")
                    .font(.title2)
                Text(pointerMode ? "Drag to move • Tap to click" : "Swipe to move • Tap for OK • Hold for Back")
                    .font(.caption)
                    .multilineTextAlignment(.center)
            }
            .foregroundStyle(.secondary)
            .allowsHitTesting(false)
        }
        .frame(height: 200)
        .contentShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
        .onTapGesture {
            Haptics.tap()
            if pointerMode { brain.pointer(dx: 0, dy: 0, click: true) } else { Task { await brain.press("ok") } }
        }
        .onLongPressGesture(minimumDuration: 0.5) {
            Haptics.tick()
            Task { await brain.press("back") }
        }
        .simultaneousGesture(
            DragGesture(minimumDistance: pointerMode ? 2 : 24)
                .onChanged { v in pointerMode ? movePointer(v) : swipe(v) }
                .onEnded { _ in
                    lastStep = .zero
                    lastPoint = nil
                    pending = (0, 0)
                }
        )
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(pointerMode ? "TV pointer pad" : "Navigation swipe pad")
        .accessibilityHint(pointerMode ? "Double tap to click" : "Double tap for OK")
    }

    private func swipe(_ v: DragGesture.Value) {
        let dx = v.translation.width - lastStep.width
        let dy = v.translation.height - lastStep.height
        let step: CGFloat = 44
        guard abs(dx) >= step || abs(dy) >= step else { return }
        let key = abs(dx) > abs(dy) ? (dx > 0 ? "right" : "left") : (dy > 0 ? "down" : "up")
        Haptics.tick()
        Task { await brain.press(key) }
        lastStep = v.translation
    }

    private func movePointer(_ v: DragGesture.Value) {
        defer { lastPoint = v.location }
        guard let p = lastPoint else { return }
        pending.dx += (v.location.x - p.x) * 1.8
        pending.dy += (v.location.y - p.y) * 1.8
        let dx = Int(pending.dx), dy = Int(pending.dy)
        guard dx != 0 || dy != 0 else { return }
        pending.dx -= Double(dx)
        pending.dy -= Double(dy)
        brain.pointer(dx: max(-127, min(127, dx)), dy: max(-127, min(127, dy)))
    }
}
