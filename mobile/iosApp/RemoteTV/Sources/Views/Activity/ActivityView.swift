import SwiftUI

/// Outcome feed: every finished command with its status, channel and steps (plan 3.4, 4.7).
struct ActivityView: View {
    @Environment(BrainController.self) private var brain

    var body: some View {
        NavigationStack {
            List {
                if brain.feed.isEmpty {
                    Text("Nothing yet. Commands and their results appear here.").foregroundStyle(.secondary)
                }
                ForEach(brain.feed) { o in
                    DisclosureGroup {
                        if !o.steps.isEmpty {
                            ForEach(o.steps) { step in
                                VStack(alignment: .leading, spacing: 2) {
                                    Label("\(step.n). \(step.tool) — \(step.status.label)", systemImage: step.status.systemImage)
                                        .font(.subheadline)
                                    Text(step.argsJSON).font(.caption.monospaced()).foregroundStyle(.secondary)
                                    if !step.detail.isEmpty { Text(step.detail).font(.caption) }
                                }
                            }
                        }
                        LabeledContent("Channel", value: o.channel ?? "—")
                        if let tier = o.tier { LabeledContent("Understood by", value: tier) }
                        LabeledContent("Time", value: "\(o.elapsedMs) ms")
                    } label: {
                        HStack(alignment: .top) {
                            Image(systemName: o.status.systemImage)
                                .foregroundStyle(o.status == .failed ? .orange : .accentColor)
                            VStack(alignment: .leading) {
                                Text(o.summaryLine).font(.subheadline).lineLimit(2)
                                Text(o.at, style: .time).font(.caption2).foregroundStyle(.secondary)
                            }
                        }
                    }
                }
            }
            .navigationTitle("Activity")
        }
    }
}
