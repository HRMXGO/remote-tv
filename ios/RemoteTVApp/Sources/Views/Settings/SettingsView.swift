import RemoteTVKit
import SwiftUI
import UIKit

/// Settings screen covering Hub status, Connection Doctor, TV Checklist, Lock Screen unlock policy
/// (plan 7.3), Local-only privacy mode (plan 9.7), Keyboard & Speech options, and Demo/Unpair controls.
public struct SettingsView: View {
    @Bindable var store: RemoteStore
    @State private var policyError: String?
    @State private var showUnpairConfirmation = false

    public init(store: RemoteStore) {
        self.store = store
    }

    public var body: some View {
        NavigationStack {
            Form {
                Section("Hub Connection") {
                    LabeledContent("Mode", value: store.settings.demoModeEnabled ? "Demo Simulator" : "Live Hub")
                    LabeledContent("Status", value: store.connectionState.statusTitle)
                    if let endpoint = store.settings.endpoint, !store.settings.demoModeEnabled {
                        LabeledContent("Address", value: "\(endpoint.host):\(endpoint.port)")
                        LabeledContent("Transport", value: endpoint.useTLS ? (endpoint.certSha256Pin != nil ? "TLS 1.3 (Pinned)" : "TLS (Unpinned)") : "Plain HTTP (Dev)")
                    }
                    if let hubId = store.settings.hubId {
                        LabeledContent("Hub ID", value: hubId)
                    }
                    if let version = store.hubVersion {
                        LabeledContent("Hub Version", value: version)
                    }
                    if let rtt = store.lastRoundTripMs {
                        LabeledContent("Latency (RTT)", value: "\(rtt) ms")
                    }
                    LabeledContent("Role", value: store.settings.role.rawValue.capitalized)

                    NavigationLink {
                        ConnectionDoctorView(store: store)
                    } label: {
                        Label("Connection Doctor", systemImage: "stethoscope")
                    }
                }

                Section {
                    Toggle(
                        "Require Unlock for Control Center & Lock Screen",
                        isOn: Binding(
                            get: { store.settings.unlockPolicy == .requireUnlock },
                            set: { requireUnlock in
                                do {
                                    try store.setUnlockPolicy(requireUnlock ? .requireUnlock : .allowWhileLocked)
                                    policyError = nil
                                } catch {
                                    policyError = error.localizedDescription
                                }
                            }
                        )
                    )

                    if let policyError {
                        Text(policyError)
                            .font(.caption)
                            .foregroundStyle(.red)
                    }
                } header: {
                    Text("Lock Screen & Control Center")
                } footer: {
                    Text(
                        store.settings.unlockPolicy == .allowWhileLocked
                            ? "Default: Play/Pause, Mute, and Volume quick controls work while your iPhone is locked using the restricted quick credential. Power, apps, and voice still require unlock."
                            : "Require Unlock is active: the quick credential is stored WhenUnlockedThisDeviceOnly in Keychain and iOS prompts to unlock before sending any command."
                    )
                }

                Section {
                    Toggle(
                        "Local-Only Privacy Mode",
                        isOn: Binding(
                            get: { store.settings.localOnlyMode },
                            set: { store.setLocalOnlyMode($0) }
                        )
                    )
                } header: {
                    Text("Privacy")
                } footer: {
                    Text("Requires strictly on-device speech recognition on this iPhone (refuses cloud fallback) and expects local-only routing on the hub. No Siri App Shortcuts are compiled in.")
                }

                Section("Keyboard & Voice") {
                    Toggle(
                        "Auto-open Keyboard When TV Prompts",
                        isOn: Binding(
                            get: { store.settings.autoOpenKeyboardOnTVPrompt },
                            set: { store.setAutoOpenKeyboard($0) }
                        )
                    )

                    Toggle(
                        "Experimental: Speech Early Commit",
                        isOn: Binding(
                            get: { store.settings.earlyCommitEnabled },
                            set: { store.setEarlyCommitEnabled($0) }
                        )
                    )
                }

                Section("TV Setup") {
                    NavigationLink {
                        TVChecklistView(store: store)
                    } label: {
                        Label("Samsung TV Settings Checklist", systemImage: "checklist")
                    }
                    LabeledContent("Soundbar / Receiver", value: store.settings.usesSoundbarOrReceiver ? "Yes" : "No")
                    LabeledContent("Switched Power Strip", value: store.settings.onSwitchedPowerStrip ? "Yes" : "No")
                }

                Section("Account & Demo") {
                    if store.settings.demoModeEnabled {
                        Button("Exit Demo Mode & Pair a Real Hub") {
                            Task { await store.exitDemoMode() }
                        }
                    } else {
                        Button("Switch to Demo Mode") {
                            Task { await store.enableDemoMode(deviceName: UIDevice.current.name) }
                        }

                        Button("Unpair This Phone", role: .destructive) {
                            showUnpairConfirmation = true
                        }
                    }
                }
            }
            .navigationTitle("Settings")
            .confirmationDialog(
                "Unpair this iPhone from the hub?",
                isPresented: $showUnpairConfirmation,
                titleVisibility: .visible
            ) {
                Button("Unpair", role: .destructive) {
                    Task { await store.unpair() }
                }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("This clears the stored hub credentials and certificate pin from Keychain on this device.")
            }
        }
    }
}
