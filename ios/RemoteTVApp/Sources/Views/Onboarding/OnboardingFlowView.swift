import RemoteTVKit
import SwiftUI
import UIKit

/// First-run onboarding and pairing flow per plan 3.1 & HUB_API.md.
///
/// Steps:
/// 1. Settle iOS local-network permission in the foreground & browse `_remotetv._tcp` via Bonjour.
/// 2. Pair via QR scan (`rtv://pair?...`) or manual hub address + 8-character code (`K7QM-3XPD`) / secret.
/// 3. Capture two safety questions (soundbar/receiver, switched power strip) and display the
///    two essential Samsung TV settings (Power On With Mobile, Access Notification).
/// 4. Also offers one-tap "Try Demo Mode" with a simulated TV for App Review or offline evaluation (plan 7.5).
public struct OnboardingFlowView: View {
    @Bindable var store: RemoteStore

    @State private var step: OnboardingStep = .discoverAndPair
    @State private var showQRScanner = false

    // Manual pairing inputs
    @State private var manualHost: String = ""
    @State private var manualPort: String = "8443"
    @State private var manualCodeOrSecret: String = ""
    @State private var manualUseHumanCode: Bool = true
    @State private var manualUseTLS: Bool = true
    @State private var manualCertPin: String = ""
    @State private var showAdvancedFields: Bool = false

    // Two safety questions (plan 3.1 step 4)
    @State private var usesSoundbar: Bool = false
    @State private var onSwitchedPowerStrip: Bool = false
    @State private var selectedYearGroup: TVModelYearGroup = .y2022_2023

    private enum OnboardingStep {
        case discoverAndPair
        case safetyAndChecklist
    }

    public init(store: RemoteStore) {
        self.store = store
    }

    public var body: some View {
        NavigationStack {
            Group {
                switch step {
                case .discoverAndPair:
                    discoverAndPairForm
                case .safetyAndChecklist:
                    safetyAndChecklistForm
                }
            }
            .navigationTitle(step == .discoverAndPair ? "Connect to Hub" : "TV Setup")
            .sheet(isPresented: $showQRScanner) {
                QRScannerSheetView { qrString in
                    Task {
                        let ok = await store.pair(qrString: qrString, deviceName: UIDevice.current.name)
                        if ok {
                            step = .safetyAndChecklist
                        }
                    }
                }
            }
            .onAppear {
                // Plan 3.1 step 2 & 7.3: settle local-network permission in the foreground first.
                store.startBonjourDiscovery()
            }
            .onDisappear {
                store.stopBonjourDiscovery()
            }
        }
    }

    private var discoverAndPairForm: some View {
        Form {
            Section {
                VStack(alignment: .leading, spacing: 8) {
                    Label("RemoteTV Hub", systemImage: "tv.and.hifispeaker.fill")
                        .font(.title2.bold())
                    Text("Control your Samsung TV over your home network with buttons, keyboard, and on-device voice.")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                .padding(.vertical, 4)
            }

            if store.bonjourState == .permissionDenied {
                Section {
                    Label {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Local Network Permission Denied")
                                .font(.headline)
                            Text("Enable Local Network for RemoteTV in iOS Settings so the app and Lock Screen controls can reach your hub.")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    } icon: {
                        Image(systemName: "wifi.exclamationmark")
                            .foregroundStyle(.red)
                    }
                }
            }

            Section("Quick Pair with QR Code") {
                Button {
                    HapticFeedback.primaryAction()
                    showQRScanner = true
                } label: {
                    Label("Scan Hub QR Code", systemImage: "qrcode.viewfinder")
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 6)
                }
                .buttonStyle(.borderedProminent)
                .disabled(store.isPairingInProgress)

                Text("Full hub: switch TV to the hub HDMI input and press the hub button. Software hub: start with `--pair` and scan the console QR.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            Section("Hubs Found on Local Network") {
                if store.discoveredHubs.isEmpty {
                    HStack(spacing: 10) {
                        ProgressView()
                        Text("Searching for _remotetv._tcp…")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                } else {
                    ForEach(store.discoveredHubs) { hub in
                        Button {
                            manualHost = hub.resolvedHost
                            manualPort = String(hub.port)
                            HapticFeedback.keyTap()
                        } label: {
                            HStack {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(hub.serviceName)
                                        .font(.headline)
                                    Text(hub.resolvedHost)
                                        .font(.caption)
                                        .foregroundStyle(.secondary)
                                }
                                Spacer()
                                if hub.pairingOpen {
                                    Text("Pairing Open")
                                        .font(.caption.weight(.semibold))
                                        .padding(.horizontal, 8)
                                        .padding(.vertical, 4)
                                        .background(.green.opacity(0.18), in: Capsule())
                                        .foregroundStyle(.green)
                                }
                            }
                        }
                    }
                }
            }

            Section("Pair by Address & Code") {
                TextField("Hub IP or hostname (e.g. 192.168.1.20)", text: $manualHost)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .keyboardType(.URL)

                Picker("Credential Format", selection: $manualUseHumanCode) {
                    Text("8-Char Code").tag(true)
                    Text("Full Secret").tag(false)
                }
                .pickerStyle(.segmented)

                TextField(
                    manualUseHumanCode ? "Pairing code (e.g. K7QM-3XPD)" : "128-bit pairing secret",
                    text: $manualCodeOrSecret
                )
                .textInputAutocapitalization(manualUseHumanCode ? .characters : .never)
                .autocorrectionDisabled()
                .font(.system(.body, design: .monospaced))

                DisclosureGroup("Advanced Connection Options", isExpanded: $showAdvancedFields) {
                    TextField("Port", text: $manualPort)
                        .keyboardType(.numberPad)
                    Toggle("Use TLS (HTTPS / WSS)", isOn: $manualUseTLS)
                    if manualUseTLS {
                        TextField("Optional cert_sha256 pin (hex from hub console)", text: $manualCertPin)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                            .font(.system(.footnote, design: .monospaced))
                    }
                }

                if let err = store.lastPairingError {
                    Text(err)
                        .font(.footnote)
                        .foregroundStyle(.red)
                }

                Button {
                    HapticFeedback.primaryAction()
                    let port = Int(manualPort) ?? 8443
                    Task {
                        let ok = await store.pairManually(
                            host: manualHost,
                            port: port,
                            useTLS: manualUseTLS,
                            certPin: manualCertPin.isEmpty ? nil : manualCertPin,
                            codeOrSecret: manualCodeOrSecret,
                            isHumanCode: manualUseHumanCode,
                            deviceName: UIDevice.current.name
                        )
                        if ok {
                            step = .safetyAndChecklist
                        }
                    }
                } label: {
                    if store.isPairingInProgress {
                        HStack {
                            ProgressView()
                            Text("Pairing…")
                        }
                        .frame(maxWidth: .infinity)
                    } else {
                        Text("Pair Phone")
                            .font(.headline)
                            .frame(maxWidth: .infinity)
                    }
                }
                .disabled(manualHost.isEmpty || manualCodeOrSecret.isEmpty || store.isPairingInProgress)
            }

            Section {
                Button {
                    HapticFeedback.keyTap()
                    Task {
                        await store.enableDemoMode(deviceName: UIDevice.current.name)
                    }
                } label: {
                    Label("Try Demo Mode (Simulated TV)", systemImage: "play.tv")
                        .frame(maxWidth: .infinity)
                }
            } footer: {
                Text("Demo Mode simulates a Samsung TV locally on your iPhone with no hub required.")
            }
        }
    }

    private var safetyAndChecklistForm: some View {
        Form {
            Section("Two Quick Safety Questions") {
                Toggle("I use a soundbar or AV receiver", isOn: $usesSoundbar)
                Toggle("TV or hub is on a switched power strip", isOn: $onSwitchedPowerStrip)
            }

            Section("Essential Samsung TV Settings") {
                Picker("TV Model Year", selection: $selectedYearGroup) {
                    ForEach(TVModelYearGroup.allCases) { group in
                        Text(group.rawValue).tag(group)
                    }
                }

                ForEach(TVSetupChecklist.entries(for: selectedYearGroup).filter(\.isRequiredForBasics)) { entry in
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            Text(entry.title).font(.headline)
                            Spacer()
                            Text(entry.recommendedValue)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.blue)
                        }
                        Text(entry.menuPath)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                        Text(entry.note)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 4)
                }
            }

            Section {
                Button {
                    HapticFeedback.success()
                    store.saveOnboardingAnswers(
                        usesSoundbar: usesSoundbar,
                        onSwitchedPowerStrip: onSwitchedPowerStrip,
                        modelYear: selectedYearGroup.rawValue
                    )
                } label: {
                    Text("Start Using Remote")
                        .font(.headline)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 6)
                }
                .buttonStyle(.borderedProminent)
            } footer: {
                Text("You can view the complete TV checklist and finish setup anytime in Settings.")
            }
        }
    }
}
