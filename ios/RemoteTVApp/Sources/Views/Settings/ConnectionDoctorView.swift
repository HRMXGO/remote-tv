import RemoteTVKit
import SwiftUI
import UIKit

/// Connection Doctor diagnostics screen per plan 3.4, 7.1, 7.4.
public struct ConnectionDoctorView: View {
    @Bindable var store: RemoteStore

    public init(store: RemoteStore) {
        self.store = store
    }

    public var body: some View {
        List {
            Section {
                HStack(spacing: 12) {
                    Image(systemName: store.isHubReachable ? "checkmark.shield.fill" : "stethoscope")
                        .font(.title2)
                        .foregroundStyle(store.isHubReachable ? .green : .orange)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(store.isHubReachable ? "Hub Connected" : "Connection Check")
                            .font(.headline)
                        Text("If the hub is offline, your Samsung physical remote continues to work independently.")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .padding(.vertical, 4)
            }

            Section("Diagnostics") {
                if store.isRunningDiagnostics {
                    HStack(spacing: 10) {
                        ProgressView()
                        Text("Running checks…")
                    }
                }

                ForEach(store.diagnosticChecks) { check in
                    HStack(alignment: .top, spacing: 12) {
                        Image(systemName: symbol(for: check.status))
                            .foregroundStyle(color(for: check.status))
                            .font(.headline)
                            .padding(.top, 2)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(check.title)
                                .font(.subheadline.weight(.semibold))
                            Text(check.detail)
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 3)
                }
            }

            Section("Actions") {
                Button {
                    HapticFeedback.keyTap()
                    store.startBonjourDiscovery()
                    Task { await store.runConnectionDoctor() }
                } label: {
                    Label("Re-run Diagnostics", systemImage: "arrow.clockwise")
                }
                .disabled(store.isRunningDiagnostics)

                if !store.settings.demoModeEnabled && store.isPaired {
                    Button {
                        HapticFeedback.primaryAction()
                        Task {
                            await store.connectToPairedHub(deviceName: UIDevice.current.name)
                            await store.runConnectionDoctor()
                        }
                    } label: {
                        Label("Reconnect to Hub", systemImage: "bolt.horizontal.circle")
                    }
                }

                if store.bonjourState == .permissionDenied,
                   let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                    Link(destination: settingsURL) {
                        Label("Open iOS Settings (Local Network)", systemImage: "gear")
                    }
                }
            }
        }
        .navigationTitle("Connection Doctor")
        .task {
            store.startBonjourDiscovery()
            await store.runConnectionDoctor()
        }
        .onDisappear {
            store.stopBonjourDiscovery()
        }
    }

    private func symbol(for severity: DiagnosticCheckResult.Severity) -> String {
        switch severity {
        case .pass: return "checkmark.circle.fill"
        case .warn: return "exclamationmark.triangle.fill"
        case .fail: return "xmark.octagon.fill"
        case .pending: return "clock.fill"
        }
    }

    private func color(for severity: DiagnosticCheckResult.Severity) -> Color {
        switch severity {
        case .pass: return .green
        case .warn: return .orange
        case .fail: return .red
        case .pending: return .secondary
        }
    }
}
