import RemoteTVKit
import SwiftUI

/// Shortcuts screen for HDMI inputs, in-app search recipes, and quick tool presets (plan 7.1, 6.5).
public struct ShortcutsView: View {
    @Bindable var store: RemoteStore
    @State private var searchQuery: String = ""
    @State private var selectedSearchApp: String = "YouTube"

    private let searchableApps = ["YouTube", "Netflix", "Prime Video", "Spotify", "Plex"]

    public init(store: RemoteStore) {
        self.store = store
    }

    public var body: some View {
        NavigationStack {
            List {
                Section("Quick Search in App") {
                    Picker("App", selection: $selectedSearchApp) {
                        ForEach(searchableApps, id: \.self) { app in
                            Text(app).tag(app)
                        }
                    }

                    HStack {
                        TextField("Search query (e.g. lo-fi beats)", text: $searchQuery)
                            .submitLabel(.search)
                            .onSubmit { runSearch() }
                        Button("Go") {
                            runSearch()
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }

                Section("HDMI Inputs") {
                    ForEach(store.inputs) { input in
                        Button {
                            HapticFeedback.keyTap()
                            Task { await store.switchInput(input) }
                        } label: {
                            HStack {
                                Label(input.label, systemImage: input.symbolName)
                                Spacer()
                                Text(input.port)
                                    .font(.caption.monospaced())
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                }

                Section("Quick Actions") {
                    shortcutRow(
                        title: "Turn On TV",
                        subtitle: "Wake-on-LAN & readiness wait",
                        icon: "power",
                        tint: .green
                    ) {
                        await store.sendPower(state: "on")
                    }

                    shortcutRow(
                        title: "Turn Off TV",
                        subtitle: "Discrete standby where supported",
                        icon: "power.dotted",
                        tint: .red
                    ) {
                        await store.sendPower(state: "off")
                    }

                    shortcutRow(
                        title: "Set Volume to 20",
                        subtitle: "Absolute level (when audio output allows)",
                        icon: "speaker.wave.2.fill",
                        tint: .blue
                    ) {
                        await store.setAbsoluteVolume(20)
                    }

                    shortcutRow(
                        title: "What's Playing?",
                        subtitle: "Report foreground app and audio state",
                        icon: "info.circle.fill",
                        tint: .teal
                    ) {
                        await store.submitNaturalLanguage("what's playing?", source: .typed)
                    }
                }

                Section("Taught Paths & Custom Macros") {
                    Label {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Teach Mode Coming Next")
                                .font(.subheadline.weight(.semibold))
                            Text("Menu-path recording (`path.record`) and custom macros (`run_macro`) are deferred in this MVP build. Voice and typed commands work for power, volume, inputs, apps, and search.")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    } icon: {
                        Image(systemName: "wand.and.stars")
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 4)
                }
            }
            .navigationTitle("Shortcuts")
        }
    }

    private func runSearch() {
        let trimmed = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        HapticFeedback.primaryAction()
        searchQuery = ""
        Task {
            await store.runTool(
                name: "search_app",
                args: ["app": .string(selectedSearchApp), "query": .string(trimmed)],
                label: "Search \(selectedSearchApp) for \"\(trimmed)\""
            )
        }
    }

    private func shortcutRow(
        title: String,
        subtitle: String,
        icon: String,
        tint: Color,
        action: @escaping () async -> Void
    ) -> some View {
        Button {
            HapticFeedback.keyTap()
            Task { await action() }
        } label: {
            HStack(spacing: 12) {
                Image(systemName: icon)
                    .font(.headline)
                    .foregroundStyle(tint)
                    .frame(width: 28)
                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.body.weight(.medium))
                        .foregroundStyle(.primary)
                    Text(subtitle)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }
        }
    }
}
