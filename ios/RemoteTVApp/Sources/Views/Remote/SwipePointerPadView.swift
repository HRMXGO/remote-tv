import RemoteTVKit
import SwiftUI
import UIKit

/// Trackpad supporting Swipe mode (default: swipe sends arrow key, tap sends OK, two-finger tap sends Back,
/// with a haptic tick per key) and Pointer mode (`cmd.pointer` cursor moves & clicks; plan 3.2 & 8.2).
public struct SwipePointerPadView: View {
    public let mode: PadControlMode
    public let onKey: (LogicalKey) -> Void
    public let onPointerDelta: (Int, Int) -> Void
    public let onPointerClick: () -> Void

    @State private var lastStepTranslation: CGSize = .zero
    @State private var lastPointerLocation: CGPoint?

    public init(
        mode: PadControlMode,
        onKey: @escaping (LogicalKey) -> Void,
        onPointerDelta: @escaping (Int, Int) -> Void,
        onPointerClick: @escaping () -> Void
    ) {
        self.mode = mode
        self.onKey = onKey
        self.onPointerDelta = onPointerDelta
        self.onPointerClick = onPointerClick
    }

    public var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 24, style: .continuous)
                .fill(.quaternary.opacity(0.45))
                .overlay(
                    RoundedRectangle(cornerRadius: 24, style: .continuous)
                        .strokeBorder(.separator, lineWidth: 1)
                )

            TwoFingerTapOverlay(
                onTwoFingerTap: {
                    HapticFeedback.swipeTick()
                    onKey(.back)
                }
            )

            VStack(spacing: 8) {
                Image(systemName: mode == .pointer ? "cursorarrow.motionlines" : "hand.draw.fill")
                    .font(.title2)
                    .foregroundStyle(.secondary)
                if mode == .pointer {
                    Text("Drag to move TV cursor • Tap to click")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else {
                    Text("Swipe to navigate • Tap for OK • Two-finger tap for Back")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                }
            }
            .padding()
            .allowsHitTesting(false)
        }
        .frame(height: 210)
        .contentShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
        .onTapGesture {
            HapticFeedback.keyTap()
            if mode == .pointer {
                onPointerClick()
            } else {
                onKey(.ok)
            }
        }
        .gesture(
            DragGesture(minimumDistance: mode == .pointer ? 2 : 24)
                .onChanged { value in
                    if mode == .pointer {
                        if let prev = lastPointerLocation {
                            let dx = Int((value.location.x - prev.x) * 2.0)
                            let dy = Int((value.location.y - prev.y) * 2.0)
                            if dx != 0 || dy != 0 {
                                onPointerDelta(dx, dy)
                            }
                        }
                        lastPointerLocation = value.location
                    } else {
                        let dx = value.translation.width - lastStepTranslation.width
                        let dy = value.translation.height - lastStepTranslation.height
                        let threshold: CGFloat = 44
                        if abs(dx) >= threshold || abs(dy) >= threshold {
                            if abs(dx) > abs(dy) {
                                onKey(dx > 0 ? .right : .left)
                            } else {
                                onKey(dy > 0 ? .down : .up)
                            }
                            HapticFeedback.swipeTick()
                            lastStepTranslation = value.translation
                        }
                    }
                }
                .onEnded { _ in
                    lastStepTranslation = .zero
                    lastPointerLocation = nil
                }
        )
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(mode == .pointer ? "TV pointer trackpad" : "TV navigation swipe pad")
        .accessibilityHint(mode == .pointer ? "Drag to move cursor, double tap to click" : "Double tap for OK")
    }
}

/// UIKit gesture recognizer wrapper capturing reliable two-finger taps for Back (plan 3.2).
private struct TwoFingerTapOverlay: UIViewRepresentable {
    let onTwoFingerTap: () -> Void

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        view.backgroundColor = .clear
        let tap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.handleTap))
        tap.numberOfTouchesRequired = 2
        tap.cancelsTouchesInView = false
        view.addGestureRecognizer(tap)
        return view
    }

    func updateUIView(_ uiView: UIView, context: Context) {
        context.coordinator.onTwoFingerTap = onTwoFingerTap
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(onTwoFingerTap: onTwoFingerTap)
    }

    final class Coordinator: NSObject {
        var onTwoFingerTap: () -> Void

        init(onTwoFingerTap: @escaping () -> Void) {
            self.onTwoFingerTap = onTwoFingerTap
        }

        @objc func handleTap() {
            onTwoFingerTap()
        }
    }
}
