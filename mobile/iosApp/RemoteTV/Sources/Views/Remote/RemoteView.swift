import RemoteTVCore
import SwiftUI

struct RemoteView: View {
    @Environment(BrainController.self) private var brain
    @State private var command = ""
    @State private var showKeyboard = false
    @State private var pointerMode = false
    @State private var volumeDraft: Double?
    @FocusState private var commandFocused: Bool

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 20) {
                    StatusStrip()
                    commandField
                    if let o = brain.lastOutcome { OutcomeLine(outcome: o, onEdit: { command = o.input; commandFocused = true }) }
                    TalkButton()
                    topRow
                    dpad
                    volumeAndChannel
                    mediaRow
                    if brain.caps.pointer {
                        Picker("Pad", selection: $pointerMode) {
                            Text("Swipe").tag(false)
                            Text("Pointer").tag(true)
                        }
                        .pickerStyle(.segmented)
                    }
                    SwipePadView(pointerMode: pointerMode && brain.caps.pointer)
                    if !brain.settings.inputs.isEmpty { inputsRow }
                }
                .padding()
            }
            .navigationTitle(brain.settings.tvHost == nil ? "Remote" : "TV")
            .rtvInlineTitle()
            .toolbar {
                ToolbarItem(placement: .primaryAction) {
                    Button { showKeyboard = true } label: { Image(systemName: "keyboard") }
                        .accessibilityLabel("Keyboard")
                }
            }
            .sheet(isPresented: $showKeyboard) { KeyboardSheet().presentationDetents([.medium, .large]) }
        }
    }

    private var commandField: some View {
        HStack {
            TextField("Type a command — “open Netflix”, “volume 20”", text: $command)
                .textFieldStyle(.roundedBorder)
                .focused($commandFocused)
                .submitLabel(.send)
                .onSubmit(sendCommand)
            if brain.isBusy && brain.snapshot.running != nil {
                Button(role: .cancel) { brain.cancelRunning() } label: { Image(systemName: "stop.circle.fill") }
                    .accessibilityLabel("Stop")
            } else {
                Button(action: sendCommand) { Image(systemName: "paperplane.fill") }
                    .disabled(command.trimmingCharacters(in: .whitespaces).isEmpty)
                    .accessibilityLabel("Send command")
            }
        }
    }

    private func sendCommand() {
        let text = command
        command = ""
        commandFocused = false
        Task { await brain.send(text) }
    }

    private var topRow: some View {
        HStack(spacing: 18) {
            HoldButton(key: "power", accessibility: "Power", repeats: false) {
                KeyFace(systemImage: "power", tint: .red)
            }
            HoldButton(key: "home", accessibility: "Home", repeats: false) { KeyFace(systemImage: "house.fill") }
            HoldButton(key: "back", accessibility: "Back", repeats: false) { KeyFace(systemImage: "arrow.uturn.backward") }
            HoldButton(key: "source", accessibility: "Source", repeats: false) { KeyFace(systemImage: "rectangle.on.rectangle") }
            HoldButton(key: "mute", accessibility: "Mute", repeats: false) {
                KeyFace(systemImage: brain.snapshot.muted == true ? "speaker.slash.fill" : "speaker.fill")
            }
        }
    }

    private var dpad: some View {
        VStack(spacing: 6) {
            HoldButton(key: "up", accessibility: "Up") { KeyFace(systemImage: "chevron.up", size: 64) }
            HStack(spacing: 6) {
                HoldButton(key: "left", accessibility: "Left") { KeyFace(systemImage: "chevron.left", size: 64) }
                HoldButton(key: "ok", accessibility: "OK", repeats: false) {
                    Text("OK").font(.title3.weight(.bold))
                        .frame(width: 76, height: 76)
                        .background(Color.accentColor.opacity(0.18), in: Circle())
                }
                HoldButton(key: "right", accessibility: "Right") { KeyFace(systemImage: "chevron.right", size: 64) }
            }
            HoldButton(key: "down", accessibility: "Down") { KeyFace(systemImage: "chevron.down", size: 64) }
        }
    }

    /// Slider with a number when the audio output allows an absolute level; − / + otherwise (plan 3.2, 6.7).
    @ViewBuilder private var volumeAndChannel: some View {
        if brain.snapshot.absoluteVolume, let v = brain.snapshot.volume {
            VStack(alignment: .leading, spacing: 4) {
                HStack {
                    Label("Volume", systemImage: "speaker.wave.2.fill").font(.subheadline)
                    Spacer()
                    Text("\(Int(volumeDraft ?? Double(v)))").monospacedDigit().foregroundStyle(.secondary)
                }
                Slider(value: Binding(get: { volumeDraft ?? Double(v) }, set: { volumeDraft = $0 }),
                       in: 0...100, step: 1) { editing in
                    if !editing, let d = volumeDraft {
                        Task { await brain.setVolume(Int(d)); volumeDraft = nil }
                    }
                }
                .accessibilityLabel("Volume")
            }
        }
        HStack(spacing: 28) {
            VStack(spacing: 6) {
                HoldButton(key: "volume_up", accessibility: "Volume up") { KeyFace(systemImage: "plus") }
                Text("VOL").font(.caption2).foregroundStyle(.secondary)
                HoldButton(key: "volume_down", accessibility: "Volume down") { KeyFace(systemImage: "minus") }
            }
            VStack(spacing: 6) {
                HoldButton(key: "channel_up", accessibility: "Channel up") { KeyFace(systemImage: "chevron.up") }
                Text("CH").font(.caption2).foregroundStyle(.secondary)
                HoldButton(key: "channel_down", accessibility: "Channel down") { KeyFace(systemImage: "chevron.down") }
            }
        }
    }

    private var mediaRow: some View {
        HStack(spacing: 18) {
            HoldButton(key: "rewind", accessibility: "Rewind", repeats: false) { KeyFace(systemImage: "backward.fill", size: 48) }
            HoldButton(key: "play", accessibility: "Play", repeats: false) { KeyFace(systemImage: "play.fill", size: 48) }
            HoldButton(key: "pause", accessibility: "Pause", repeats: false) { KeyFace(systemImage: "pause.fill", size: 48) }
            HoldButton(key: "fast_forward", accessibility: "Fast forward", repeats: false) { KeyFace(systemImage: "forward.fill", size: 48) }
        }
    }

    private var inputsRow: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack {
                ForEach(brain.settings.inputs) { input in
                    Button(input.label ?? input.port) {
                        Haptics.tap()
                        Task { await brain.switchInput(input) }
                    }
                    .buttonStyle(.bordered)
                }
            }
        }
    }
}

/// TV and gadget link state and what is known about the TV. Unknown is shown as unknown (plan 4.4).
struct StatusStrip: View {
    @Environment(BrainController.self) private var brain

    var body: some View {
        let s = brain.snapshot
        HStack(spacing: 12) {
            pill("tv", s.tv)
            if s.gadget != .absent || brain.settings.gadgetHost != nil { pill("cable.connector", s.gadget) }
            Spacer()
            Text("Power: \(s.power ?? "unknown")").font(.caption).foregroundStyle(.secondary)
            if let v = s.volume { Text("Vol \(v)").font(.caption).monospacedDigit().foregroundStyle(.secondary) }
        }
        if s.tv == .unreachable {
            Text("Can't reach the TV. Is it on and on this Wi-Fi? The Samsung remote still works.")
                .font(.caption).foregroundStyle(.orange).frame(maxWidth: .infinity, alignment: .leading)
        } else if s.tv == .needsPairing || s.tv == .denied {
            Text("The TV needs to allow this phone. Open Settings › TV › Pair again.")
                .font(.caption).foregroundStyle(.orange).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func pill(_ symbol: String, _ link: LinkStatus) -> some View {
        Label(link.label, systemImage: symbol)
            .font(.caption.weight(.medium))
            .padding(.horizontal, 10).padding(.vertical, 5)
            .background((link.isUsable ? Color.green : link == .connecting ? Color.yellow : Color.orange).opacity(0.18),
                        in: Capsule())
            .accessibilityLabel("\(symbol == "tv" ? "TV" : "Gadget"): \(link.label)")
    }
}

/// What was understood and how it ended. Tapping puts the text back in the field for correction;
/// an undoable action offers Undo (plan 3.2).
struct OutcomeLine: View {
    @Environment(BrainController.self) private var brain
    let outcome: OutcomeModel
    let onEdit: () -> Void

    var body: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: outcome.status.systemImage)
                .foregroundStyle(outcome.status == .failed ? .orange : .accentColor)
            VStack(alignment: .leading, spacing: 2) {
                Text(outcome.summaryLine).font(.subheadline).lineLimit(3)
                if let tier = outcome.tier {
                    Text(tier == "tier1" ? "Fast path" : tier == "apple-fm" ? "Apple Intelligence" : tier)
                        .font(.caption2).foregroundStyle(.secondary)
                }
            }
            Spacer()
            if outcome.undoable {
                Button("Undo") { Task { await brain.undoLast() } }.buttonStyle(.bordered).controlSize(.small)
            }
            if outcome.status == .sentUnverified {
                Menu {
                    Button("Didn't work? Try again") { Task { await brain.send(outcome.input) } }
                } label: { Image(systemName: "ellipsis.circle") }
            }
        }
        .padding(12)
        .background(.thinMaterial, in: RoundedRectangle(cornerRadius: 14))
        .contentShape(Rectangle())
        .onTapGesture { if outcome.source == "nl" { onEdit() } }
        .accessibilityElement(children: .combine)
    }
}
