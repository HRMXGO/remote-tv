import RemoteTVKit
import SwiftUI

/// Interactive modal for `nl.confirm`, `nl.ask`, and `nl.gate` prompts (plan 3.4, 4.8 & HUB_API.md).
///
/// - Displays live countdown timer (30 s for confirm/ask, 120 s for user gate).
/// - During a `nl.gate` ("Pick your profile on the TV, then tap Continue"), exposes compact D-pad
///   controls because plan 4.8 explicitly allows Tier 0 keys to pass through a parked user gate.
public struct NLPromptSheetView: View {
    @Bindable var store: RemoteStore
    public let prompt: ActiveNLPrompt

    public init(store: RemoteStore, prompt: ActiveNLPrompt) {
        self.store = store
        self.prompt = prompt
    }

    public var body: some View {
        NavigationStack {
            TimelineView(.periodic(from: .now, by: 1.0)) { context in
                let remaining = prompt.remainingSeconds(at: context.date)
                ScrollView {
                    VStack(spacing: 20) {
                        HStack {
                            Label(headerTitle, systemImage: headerSymbol)
                                .font(.headline)
                                .foregroundStyle(headerColor)
                            Spacer()
                            Text("\(remaining)s")
                                .font(.subheadline.monospacedDigit().weight(.semibold))
                                .padding(.horizontal, 10)
                                .padding(.vertical, 4)
                                .background(.secondary.opacity(0.15), in: Capsule())
                        }

                        Text(prompt.body.text)
                            .font(.title3.weight(.semibold))
                            .frame(maxWidth: .infinity, alignment: .leading)

                        if prompt.kind == .gate {
                            VStack(spacing: 10) {
                                Text("Use the D-pad below if you need to select an item on the TV before continuing:")
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                                    .frame(maxWidth: .infinity, alignment: .leading)

                                HStack(spacing: 14) {
                                    miniKeyButton(.left, symbol: "chevron.left", label: "Left")
                                    VStack(spacing: 10) {
                                        miniKeyButton(.up, symbol: "chevron.up", label: "Up")
                                        miniKeyButton(.ok, symbol: "checkmark.circle.fill", label: "OK")
                                        miniKeyButton(.down, symbol: "chevron.down", label: "Down")
                                    }
                                    miniKeyButton(.right, symbol: "chevron.right", label: "Right")
                                }
                                .padding(.vertical, 8)
                            }
                            .padding()
                            .background(.quaternary.opacity(0.35), in: RoundedRectangle(cornerRadius: 16))
                        }

                        VStack(spacing: 12) {
                            ForEach(prompt.body.options.isEmpty ? defaultOptions : prompt.body.options, id: \.self) { option in
                                Button {
                                    HapticFeedback.primaryAction()
                                    Task { await store.answerPrompt(choice: option) }
                                } label: {
                                    Text(option.capitalized)
                                        .font(.headline)
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 10)
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(tintForOption(option))
                            }
                        }
                    }
                    .padding()
                }
            }
            .navigationTitle(headerTitle)
            .navigationBarTitleDisplayMode(.inline)
        }
    }

    private var headerTitle: String {
        switch prompt.kind {
        case .confirm: return "Confirm Action"
        case .ask: return "Quick Question"
        case .gate: return "Action Needed on TV"
        }
    }

    private var headerSymbol: String {
        switch prompt.kind {
        case .confirm: return "exclamationmark.shield.fill"
        case .ask: return "questionmark.circle.fill"
        case .gate: return "hand.raised.fill"
        }
    }

    private var headerColor: Color {
        switch prompt.kind {
        case .confirm: return .orange
        case .ask: return .blue
        case .gate: return .purple
        }
    }

    private var defaultOptions: [String] {
        switch prompt.kind {
        case .confirm: return ["yes", "no"]
        case .ask: return ["Continue", "Cancel"]
        case .gate: return ["Continue", "Cancel"]
        }
    }

    private func tintForOption(_ option: String) -> Color {
        let lower = option.lowercased()
        if lower == "no" || lower == "cancel" {
            return .secondary
        }
        return prompt.kind == .confirm ? .orange : .blue
    }

    private func miniKeyButton(_ key: LogicalKey, symbol: String, label: String) -> some View {
        Button {
            HapticFeedback.keyTap()
            Task { await store.tapKey(key, label: label) }
        } label: {
            Image(systemName: symbol)
                .font(.title3.weight(.semibold))
                .frame(width: 52, height: 44)
        }
        .buttonStyle(.bordered)
        .accessibilityLabel(label)
    }
}
