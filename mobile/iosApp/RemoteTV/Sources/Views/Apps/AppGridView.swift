import SwiftUI

/// App grid (plan 7.5): the TV's installed list where the model returns one, else the catalog
/// as probed by the brain. Launch is by app ID and verified by app status.
struct AppGridView: View {
    @Environment(BrainController.self) private var brain
    @State private var filter = ""
    private let columns = [GridItem(.adaptive(minimum: 96), spacing: 14)]

    var body: some View {
        NavigationStack {
            ScrollView {
                if brain.apps.isEmpty {
                    ContentUnavailableView("No apps yet", systemImage: "square.grid.3x3",
                                           description: Text("Connect to the TV to load its apps."))
                        .padding(.top, 60)
                } else {
                    LazyVGrid(columns: columns, spacing: 14) {
                        ForEach(filtered) { app in
                            Button {
                                Haptics.tap()
                                Task { await brain.launch(app) }
                            } label: {
                                VStack(spacing: 8) {
                                    Text(String(app.name.prefix(1)))
                                        .font(.title.weight(.bold))
                                        .frame(width: 64, height: 64)
                                        .background(color(for: app).gradient, in: RoundedRectangle(cornerRadius: 16))
                                        .foregroundStyle(.white)
                                    Text(app.name).font(.caption).lineLimit(1)
                                }
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel("Open \(app.name)")
                        }
                    }
                    .padding()
                }
            }
            .searchable(text: $filter)
            .refreshable { await brain.loadApps() }
            .navigationTitle("Apps")
            .task { if brain.apps.isEmpty { await brain.loadApps() } }
        }
    }

    private var filtered: [AppItem] {
        filter.isEmpty ? brain.apps : brain.apps.filter { $0.name.localizedCaseInsensitiveContains(filter) }
    }

    private func color(for app: AppItem) -> Color {
        let palette: [Color] = [.red, .blue, .indigo, .teal, .orange, .pink, .green, .purple]
        return palette[abs(app.appId.hashValue) % palette.count]
    }
}
