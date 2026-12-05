import SwiftUI

/// Large hold-to-talk control (plan 3.2): the transcript shows while speaking; on release the
/// request runs through the brain (Tier 1 → Apple FM → validation → risk).
struct TalkButton: View {
    @Environment(BrainController.self) private var brain
    @Environment(SpeechService.self) private var speech
    @State private var holding = false
    @State private var startTask: Task<Bool, Never>?

    var body: some View {
        VStack(spacing: 8) {
            ZStack {
                Circle()
                    .fill(holding ? Color.red.gradient : Color.accentColor.gradient)
                    .frame(width: 88, height: 88)
                    .shadow(color: .black.opacity(0.15), radius: holding ? 12 : 4)
                    .scaleEffect(holding ? 1.08 : 1)
                Image(systemName: holding ? "waveform" : "mic.fill")
                    .font(.system(size: 32, weight: .semibold))
                    .foregroundStyle(.white)
                    .symbolEffect(.variableColor.iterative, isActive: holding)
            }
            .animation(.spring(duration: 0.2), value: holding)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in
                        guard !holding else { return }
                        holding = true
                        Haptics.tap()
                        let words = brain.apps.map(\.name) + brain.settings.inputs.compactMap(\.label)
                        startTask = Task { await speech.start(contextualWords: words) }
                    }
                    .onEnded { _ in release() }
            )
            .accessibilityLabel("Hold to talk")
            .accessibilityHint("Speak a command for the TV while holding")

            Text(holding ? (speech.liveTranscript.isEmpty ? "Listening…" : speech.liveTranscript)
                         : "Hold to talk")
                .font(.callout)
                .foregroundStyle(holding ? .primary : .secondary)
                .lineLimit(2)
                .multilineTextAlignment(.center)
                .frame(minHeight: 40)
            if let err = speech.lastError, !holding {
                Text(err).font(.caption).foregroundStyle(.orange).multilineTextAlignment(.center)
            }
        }
    }

    private func release() {
        guard holding else { return }
        holding = false
        let starting = startTask
        Task {
            guard await starting?.value == true else { return }
            if let text = await speech.finish() {
                let o = await brain.send(text)
                Haptics.result(o?.status == .verified || o?.status == .sentUnverified)
            }
        }
    }
}
