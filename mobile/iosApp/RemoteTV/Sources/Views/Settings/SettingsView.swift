import RemoteTVCore
import SwiftUI

struct SettingsView: View {
    @Environment(BrainController.self) private var brain
    @State private var pairResult: PairOutcome?
    @State private var newPort = "HDMI1"
    @State private var newLabel = ""
    @State private var devBase = ""

    var body: some View {
        NavigationStack {
            Form {
                tvSection
                gadgetSection
                inputsSection
                audioSection
                aiSection
                controlsSection
                developerSection
                Section("About") {
                    LabeledContent("Speech", value: SpeechService.preferredEngineLabel)
                    Text("Everything runs on this phone. The TV token and keys stay in the keychain; voice is recognised on device.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
            }
            .navigationTitle("Settings")
        }
    }

    private var tvSection: some View {
        Section("TV") {
            LabeledContent("Address", value: brain.settings.tvHost ?? "Not set")
            LabeledContent("Link", value: brain.snapshot.tv.label)
            LabeledContent("Power", value: brain.snapshot.power ?? "unknown")
            Button("Pair again (Allow on the TV)") { Task { pairResult = await brain.pairTV() } }
            if let r = pairResult { Text(r.message).font(.footnote).foregroundStyle(r.ok ? .green : .orange) }
            NavigationLink("Change TV") { FindTVStep { } }
        }
    }

    private var gadgetSection: some View {
        Section {
            if let host = brain.settings.gadgetHost {
                LabeledContent("Address", value: "\(host):\(brain.settings.gadgetPort)")
                LabeledContent("Link", value: brain.snapshot.gadget.label)
                let caps = brain.caps.gadget.filter(\.value).keys.sorted().joined(separator: ", ")
                LabeledContent("Can do", value: caps.isEmpty ? "—" : caps)
                Button("Forget gadget", role: .destructive) { brain.forgetGadget() }
            }
            NavigationLink(brain.settings.gadgetHost == nil ? "Set up a gadget" : "Set up again") { GadgetSetupView() }
        } header: { Text("Gadget") } footer: {
            Text("The gadget adds a USB keyboard and pointer, infrared, and (when enabled) HDMI-CEC.")
        }
    }

    private var inputsSection: some View {
        Section {
            ForEach(brain.settings.inputs) { i in LabeledContent(i.port, value: i.label ?? "") }
                .onDelete { idx in brain.update { $0.inputs.remove(atOffsets: idx) } }
            HStack {
                Picker("Port", selection: $newPort) {
                    ForEach(["HDMI1", "HDMI2", "HDMI3", "HDMI4", "TV"], id: \.self) { Text($0) }
                }
                .labelsHidden()
                TextField("Name, e.g. PlayStation", text: $newLabel)
                Button("Add") {
                    let item = InputItem(port: newPort, label: newLabel.isEmpty ? nil : newLabel)
                    brain.update { s in s.inputs.removeAll { $0.port == item.port }; s.inputs.append(item) }
                    newLabel = ""
                }
            }
        } header: { Text("Inputs") } footer: {
            Text("Names let you say “switch to the PlayStation”.")
        }
    }

    private var audioSection: some View {
        Section("Sound") {
            Picker("Audio output", selection: Binding(get: { brain.settings.audioOutput },
                                                      set: { v in brain.update { $0.audioOutput = v } })) {
                Text("TV speakers").tag("tv_speakers")
                Text("Soundbar").tag("soundbar")
                Text("Receiver").tag("receiver")
            }
        }
    }

    private var aiSection: some View {
        Section {
            Toggle("Use Apple Intelligence", isOn: Binding(get: { brain.settings.useAppleIntelligence },
                                                           set: { v in brain.update { $0.useAppleIntelligence = v } }))
            LabeledContent("Status", value: AppleFoundationModel.availabilityText)
            LabeledContent("Chain", value: (brain.caps.models + ["fast path"]).joined(separator: " → "))
        } header: { Text("Understanding requests") } footer: {
            Text("Simple requests (“volume 20”, “open Netflix”) use the instant fast path. Others go to Apple Intelligence on this iPhone when available. Every plan is checked before anything runs.")
        }
    }

    private var controlsSection: some View {
        Section {
            Toggle("Require unlock", isOn: Binding(get: { brain.settings.requireUnlockForControls },
                                                   set: { v in brain.update { $0.requireUnlockForControls = v } }))
        } header: { Text("Control Center & Lock Screen") } footer: {
            Text(brain.settings.requireUnlockForControls
                 ? "Controls work only after you unlock. Place the “TV (unlock first)” control for a Face ID prompt."
                 : "Pause, mute and volume work from a locked phone; anyone holding it can use them, and nothing else.")
        }
    }

    private var developerSection: some View {
        Section {
            Toggle("Encrypted TV connection (wss)", isOn: Binding(get: { brain.settings.tvTls },
                                                                 set: { v in brain.update { $0.tvTls = v } }))
            HStack {
                TextField("Simulator port base", text: $devBase).rtvNumbers()
                Button("Apply") { brain.update { $0.devPortBase = Int(devBase) } }
            }
            if let b = brain.settings.devPortBase {
                Text("Using the simulator: REST \(b + 1), WebSocket \(b + 2), UPnP \(b + 197).").font(.footnote)
            }
            Button("Run setup again") { brain.update { $0.onboarded = false } }
        } header: { Text("Developer") }
        .onAppear { devBase = brain.settings.devPortBase.map(String.init) ?? "" }
    }
}
