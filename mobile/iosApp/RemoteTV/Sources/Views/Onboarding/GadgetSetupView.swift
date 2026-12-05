import RemoteTVCore
import SwiftUI

/// Gadget setup: Bluetooth discovery in the button window, identity and key pin check, Wi-Fi
/// credentials, then pairing the brain with the gadget over TLS with the pinned key.
struct GadgetSetupView: View {
    @Environment(BrainController.self) private var brain
    var onDone: () -> Void = {}
    var allowSkip = false
    @State private var prov = GadgetProvisioner()
    @State private var ssid = ""
    @State private var password = ""
    @State private var pairResult: PairOutcome?
    @State private var pairing = false

    var body: some View {
        Form {
            switch prov.phase {
            case .idle:
                Section {
                    Text("Plug the RemoteTV gadget into a USB port on the TV, then hold its button for 3 seconds until the light blinks.")
                    Button("Find the gadget") { prov.startScan() }.buttonStyle(.borderedProminent)
                    if allowSkip { Button("Skip — I don't have one", action: onDone) }
                }
            case .bluetoothOff(let why):
                Section { Text(why).foregroundStyle(.orange); Button("Retry") { prov.startScan() } }
            case .scanning:
                Section("Gadgets in setup mode") {
                    if prov.found.isEmpty { HStack { ProgressView(); Text("Searching…") } }
                    ForEach(prov.found) { g in
                        Button { prov.connect(g) } label: {
                            LabeledContent(g.name, value: "\(g.rssi) dBm")
                        }
                    }
                }
            case .connecting(let name):
                Section { HStack { ProgressView(); Text("Connecting to \(name)…") } }
            case .readingInfo:
                Section { HStack { ProgressView(); Text("Reading the gadget's identity…") } }
            case .ready(let info):
                Section {
                    LabeledContent("Gadget", value: info.id)
                    LabeledContent("Firmware", value: info.fw)
                    LabeledContent("Key", value: info.shortPin).font(.body.monospaced())
                } header: { Text("Check") } footer: {
                    Text("The key must match the one on the gadget's label. The phone will only talk to a gadget holding this key.")
                }
                Section("Wi-Fi for the gadget (2.4 GHz)") {
                    TextField("Network name", text: $ssid).rtvPlainEntry()
                    SecureField("Password", text: $password)
                    Button("Send to gadget") { prov.sendWiFi(ssid: ssid, password: password) }
                        .disabled(ssid.isEmpty)
                }
            case .sendingWiFi:
                Section { HStack { ProgressView(); Text("Sending Wi-Fi details…") } }
            case .joining(let msg):
                Section { HStack { ProgressView(); Text(msg) } }
            case .joined(let host, let port, let info):
                Section("Gadget on Wi-Fi") {
                    LabeledContent("Address", value: "\(host):\(port)")
                    if let r = pairResult {
                        Label(r.message, systemImage: r.ok ? "checkmark.circle.fill" : "exclamationmark.triangle.fill")
                            .foregroundStyle(r.ok ? .green : .orange)
                    }
                    if pairResult?.ok == true {
                        Button("Done", action: onDone).buttonStyle(.borderedProminent)
                    } else {
                        Button(pairing ? "Connecting…" : "Connect securely") {
                            Task {
                                pairing = true
                                pairResult = await brain.pairGadget(host: host, port: port, pin: info.pinSHA256,
                                                                    clientKey: prov.clientKey)
                                pairing = false
                            }
                        }
                        .disabled(pairing)
                    }
                }
            case .failed(let why):
                Section {
                    Text(why).foregroundStyle(.orange)
                    Button("Start again") { prov.reset(); prov.startScan() }
                    if allowSkip { Button("Skip for now", action: onDone) }
                }
            }
        }
        .onDisappear { if case .joined = prov.phase {} else { prov.reset() } }
    }
}
