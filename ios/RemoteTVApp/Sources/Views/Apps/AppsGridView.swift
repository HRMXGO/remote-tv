import RemoteTVKit
import SwiftUI

/// Samsung TV application grid with search, foreground highlighting, hub sync,
/// and adding custom app IDs (plan 3.2 & 7.5).
public struct AppsGridView: View {
    @Bindable var store: RemoteStore
    @State private var searchText: String = ""
    @State private var showAddCustomApp: Bool = false
    @State private var customAppName: String = ""
    @State private var customAppId: String = ""

    private let columns = [
        GridItem(.adaptive(minimum: 104, maximum: 140), spacing: 14)
    ]

    public init(store: RemoteStore) {
        self.store = store
    }

    private var filteredApps: [TVAppInfo] {
        let query = searchText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !query.isEmpty else { return store.allApps }
        return store.allApps.filter {
            $0.name.localizedCaseInsensitiveContains(query) ||
            $0.appId.localizedCaseInsensitiveContains(query)
        }
    }

    public var body: some View {
        NavigationStack {
            ScrollView {
                LazyVGrid(columns: columns, spacing: 14) {
                    ForEach(filteredApps) { app in
                        appTile(app)
                    }
                }
                .padding(16)
            }
            .searchable(text: $searchText, prompt: "Search TV apps")
            .navigationTitle("Apps")
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button {
                        HapticFeedback.keyTap()
                        Task { await store.refreshAppsOverSession() }
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    .accessibilityLabel("Refresh installed TV apps")
                }

                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        showAddCustomApp = true
                    } label: {
                        Image(systemName: "plus")
                    }
                    .accessibilityLabel("Add app by Samsung app ID")
                }
            }
            .sheet(isPresented: $showAddCustomApp) {
                NavigationStack {
                    Form {
                        Section("Samsung TV App") {
                            TextField("App Name (e.g. Twitch)", text: $customAppName)
                            TextField("Samsung App ID (e.g. 3201907018807)", text: $customAppId)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .font(.system(.body, design: .monospaced))
                        }
                    }
                    .navigationTitle("Add App by ID")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("Cancel") { showAddCustomApp = false }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("Add") {
                                store.addCustomApp(appId: customAppId, name: customAppName)
                                customAppName = ""
                                customAppId = ""
                                showAddCustomApp = false
                            }
                            .disabled(customAppName.isEmpty || customAppId.isEmpty)
                        }
                    }
                }
                .presentationDetents([.medium])
            }
        }
    }

    private func appTile(_ app: TVAppInfo) -> some View {
        let isForeground = isCurrentForeground(app)
        let tint = Color(hex: app.accentHex) ?? .accentColor

        return Button {
            HapticFeedback.primaryAction()
            Task { await store.launchApp(app) }
        } label: {
            VStack(spacing: 10) {
                ZStack {
                    RoundedRectangle(cornerRadius: 16, style: .continuous)
                        .fill(tint.gradient)
                        .frame(width: 56, height: 56)
                    Image(systemName: app.symbolName)
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(.white)
                }

                Text(app.name)
                    .font(.subheadline.weight(.semibold))
                    .lineLimit(2)
                    .multilineTextAlignment(.center)
                    .foregroundStyle(.primary)

                if isForeground {
                    Text("Running")
                        .font(.caption2.weight(.bold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 2)
                        .background(.green.opacity(0.18), in: Capsule())
                        .foregroundStyle(.green)
                }
            }
            .frame(maxWidth: .infinity, minHeight: 118)
            .padding(10)
            .background(.quaternary.opacity(isForeground ? 0.55 : 0.3), in: RoundedRectangle(cornerRadius: 18))
            .overlay(
                RoundedRectangle(cornerRadius: 18)
                    .strokeBorder(isForeground ? Color.green : Color.clear, lineWidth: 2)
            )
        }
        .buttonStyle(.plain)
        .accessibilityLabel("\(app.name)\(isForeground ? ", currently running" : "")")
    }

    private func isCurrentForeground(_ app: TVAppInfo) -> Bool {
        guard let current = store.tvState.app?.value?.lowercased() else { return false }
        return current == app.appId.lowercased()
            || current == app.name.lowercased()
            || app.candidateIds.contains(where: { $0.lowercased() == current })
    }
}

private extension Color {
    init?(hex: String) {
        let cleaned = hex.trimmingCharacters(in: CharacterSet.alphanumerics.inverted)
        guard cleaned.count == 6, let intVal = UInt64(cleaned, radix: 16) else { return nil }
        let r = Double((intVal >> 16) & 0xFF) / 255.0
        let g = Double((intVal >> 8) & 0xFF) / 255.0
        let b = Double(intVal & 0xFF) / 255.0
        self.init(red: r, green: g, blue: b)
    }
}
