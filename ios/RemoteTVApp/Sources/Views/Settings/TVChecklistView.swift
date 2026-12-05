import RemoteTVKit
import SwiftUI

/// Samsung TV-side checklist shown with model-year menu paths (plan 3.1 & 10.3).
public struct TVChecklistView: View {
    @Bindable var store: RemoteStore
    @State private var selectedYearGroup: TVModelYearGroup = .y2022_2023

    public init(store: RemoteStore) {
        self.store = store
    }

    public var body: some View {
        List {
            Section {
                Picker("TV Model Year", selection: $selectedYearGroup) {
                    ForEach(TVModelYearGroup.allCases) { group in
                        Text(group.rawValue).tag(group)
                    }
                }
                .onChange(of: selectedYearGroup) { _, newValue in
                    store.saveOnboardingAnswers(
                        usesSoundbar: store.settings.usesSoundbarOrReceiver,
                        onSwitchedPowerStrip: store.settings.onSwitchedPowerStrip,
                        modelYear: newValue.rawValue
                    )
                }
            } footer: {
                Text("Menu paths vary slightly by Tizen version. Choose the closest model year for your Samsung TV.")
            }

            Section("Required for Basic Control") {
                ForEach(TVSetupChecklist.entries(for: selectedYearGroup).filter(\.isRequiredForBasics)) { entry in
                    checklistRow(entry)
                }
            }

            Section("Recommended for Full Reliability") {
                ForEach(TVSetupChecklist.entries(for: selectedYearGroup).filter { !$0.isRequiredForBasics }) { entry in
                    checklistRow(entry)
                }
            }
        }
        .navigationTitle("TV Setup Checklist")
        .onAppear {
            if let match = TVModelYearGroup.allCases.first(where: { $0.rawValue == store.settings.tvModelYear }) {
                selectedYearGroup = match
            }
        }
    }

    private func checklistRow(_ entry: TVChecklistEntry) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(entry.title)
                    .font(.headline)
                Spacer()
                Text(entry.recommendedValue)
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(.blue.opacity(0.14), in: Capsule())
                    .foregroundStyle(.blue)
            }
            Text(entry.menuPath)
                .font(.caption.weight(.medium))
                .foregroundStyle(.primary)
            Text(entry.note)
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .padding(.vertical, 4)
    }
}
