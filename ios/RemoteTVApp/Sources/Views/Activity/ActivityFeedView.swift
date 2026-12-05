import RemoteTVKit
import SwiftUI

/// Chronological outcome feed stating every result honestly (`Done`, `Sent`, `Toggled`,
/// `Failed`, `Unsupported`, `Cancelled`) with Undo, Edit & Resend, and "Didn't work?" (plan 3.4 & 7.1).
public struct ActivityFeedView: View {
    @Bindable var store: RemoteStore
    public let onEditInRemote: (ActivityRecord) -> Void

    public init(store: RemoteStore, onEditInRemote: @escaping (ActivityRecord) -> Void) {
        self.store = store
        self.onEditInRemote = onEditInRemote
    }

    public var body: some View {
        NavigationStack {
            Group {
                if store.activityFeed.isEmpty {
                    ContentUnavailableView(
                        "No Activity Yet",
                        systemImage: "clock.arrow.circlepath",
                        description: Text("Button presses, app launches, and voice commands will appear here with honest verification status.")
                    )
                } else {
                    List(store.activityFeed) { record in
                        VStack(alignment: .leading, spacing: 8) {
                            HStack(alignment: .firstTextBaseline) {
                                Text(record.honestBadgeText)
                                    .font(.caption.weight(.bold))
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 3)
                                    .background(badgeColor(for: record.status).opacity(0.18), in: Capsule())
                                    .foregroundStyle(badgeColor(for: record.status))

                                if let tier = record.tier {
                                    Text("Tier \(tier)")
                                        .font(.caption2.weight(.semibold))
                                        .foregroundStyle(.secondary)
                                }

                                Spacer()
                                Text(record.timestamp, style: .time)
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }

                            Text(record.understood)
                                .font(.subheadline.weight(.semibold))

                            Text(record.summary)
                                .font(.caption)
                                .foregroundStyle(.secondary)

                            if !record.steps.isEmpty {
                                VStack(alignment: .leading, spacing: 3) {
                                    ForEach(record.steps) { step in
                                        HStack(spacing: 6) {
                                            Text("Step \(step.n):")
                                                .font(.caption2.weight(.semibold))
                                            Text(step.status.displayLabel)
                                                .font(.caption2)
                                            if let ch = step.channel {
                                                Text("(\(ch))")
                                                    .font(.caption2.monospaced())
                                                    .foregroundStyle(.secondary)
                                            }
                                        }
                                    }
                                }
                                .padding(.top, 2)
                            }

                            HStack(spacing: 10) {
                                Button("Edit & Resend") {
                                    HapticFeedback.keyTap()
                                    onEditInRemote(record)
                                }
                                .buttonStyle(.bordered)
                                .controlSize(.mini)

                                if let undo = record.undo {
                                    Button("Undo") {
                                        HapticFeedback.keyTap()
                                        Task { await store.runUndo(undo) }
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.mini)
                                }

                                if record.status == .sentUnverified {
                                    Button(record.reportedDidntWork ? "Reported" : "Didn't work?") {
                                        HapticFeedback.warning()
                                        store.markDidntWork(recordId: record.id)
                                    }
                                    .buttonStyle(.bordered)
                                    .controlSize(.mini)
                                    .disabled(record.reportedDidntWork)
                                }
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
            .navigationTitle("Activity")
        }
    }

    private func badgeColor(for status: ResultStatus) -> Color {
        switch status {
        case .verified: return .green
        case .sentUnverified: return .blue
        case .failed: return .red
        case .unsupported: return .orange
        case .needsConfirmation: return .purple
        case .cancelled: return .secondary
        }
    }
}
