import RemoteTVKit
import SwiftUI

/// Primary daily-use remote screen (plan 3.2, 3.4, 4.8, 6.4, 7.5).
public struct RemoteScreenView: View {
    @Bindable var store: RemoteStore
    @Bindable var speechService: SpeechRecognizerService

    @State private var showConnectionDoctor = false
    @State private var showInputsSheet = false
    @FocusState private var nlFieldFocused: Bool

    public init(store: RemoteStore, speechService: SpeechRecognizerService) {
        self.store = store
        self.speechService = speechService
    }

    public var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 16) {
                    statusHeader
                    if !store.isHubReachable && !store.settings.demoModeEnabled {
                        unreachableBanner
                    }
                    if store.sequenceMidMenuWarning {
                        midMenuWarningBanner
                    }
                    activeUtteranceCard
                    outcomeBanner
                    voiceAndTextSection
                    quickControlsRow
                    volumeCard
                    navigationCard
                    mediaRow
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 12)
            }
            .scrollDismissesKeyboard(.interactively)
            .navigationTitle(store.settings.demoModeEnabled ? "Remote (Demo)" : "Remote")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button {
                        HapticFeedback.keyTap()
                        showConnectionDoctor = true
                    } label: {
                        HStack(spacing: 6) {
                            Circle()
                                .fill(connectionDotColor)
                                .frame(width: 9, height: 9)
                            Text(store.connectionState.statusTitle)
                                .font(.caption.weight(.medium))
                        }
                    }
                    .accessibilityLabel("Hub connection status: \(store.connectionState.statusTitle). Open Connection Doctor.")
                }

                ToolbarItem(placement: .topBarTrailing) {
                    Menu {
                        Button {
                            HapticFeedback.primaryAction()
                            Task { await store.sendPower(state: "on") }
                        } label: {
                            Label("Turn On TV", systemImage: "power")
                        }
                        Button(role: .destructive) {
                            HapticFeedback.primaryAction()
                            Task { await store.sendPower(state: "off") }
                        } label: {
                            Label("Turn Off TV", systemImage: "power.dotted")
                        }
                        Divider()
                        Button {
                            HapticFeedback.primaryAction()
                            Task { await store.sendPower(state: nil) }
                        } label: {
                            Label("Smart Power Toggle", systemImage: "power.circle")
                        }
                    } label: {
                        Image(systemName: "power")
                            .font(.headline)
                            .foregroundStyle(store.tvState.power?.value == .on ? .green : .red)
                    }
                    .accessibilityLabel("TV Power")
                }
            }
            .sheet(isPresented: $showConnectionDoctor) {
                NavigationStack {
                    ConnectionDoctorView(store: store)
                        .toolbar {
                            ToolbarItem(placement: .confirmationAction) {
                                Button("Done") { showConnectionDoctor = false }
                            }
                        }
                }
            }
            .sheet(isPresented: $showInputsSheet) {
                inputsPickerSheet
                    .presentationDetents([.medium])
            }
        }
    }

    // MARK: - Status Header

    private var connectionDotColor: Color {
        switch store.connectionState {
        case .connected: return .green
        case .connecting, .reconnecting: return .orange
        case .disconnected, .failed: return .red
        }
    }

    private var statusHeader: some View {
        HStack(spacing: 12) {
            statusChip(
                icon: "power",
                title: powerLabel,
                tint: store.tvState.power?.value == .on ? .green : .secondary
            )
            if let appName = store.foregroundAppDisplayName {
                statusChip(icon: "tv.fill", title: appName, tint: .blue)
            } else if let input = store.tvState.input?.value {
                statusChip(icon: "cable.connector.horizontal", title: input, tint: .indigo)
            } else {
                statusChip(icon: "tv", title: "Source Unknown", tint: .secondary)
            }
            Spacer()
            if store.settings.localOnlyMode {
                Image(systemName: "lock.shield.fill")
                    .foregroundStyle(.teal)
                    .accessibilityLabel("Local-only privacy mode active")
            }
        }
    }

    private var powerLabel: String {
        switch store.tvState.power?.value {
        case .on: return "On"
        case .standby: return "Standby"
        case .off: return "Off"
        case .art: return "Art Mode"
        case .unknown, .none: return "Unknown"
        }
    }

    private func statusChip(icon: String, title: String, tint: Color) -> some View {
        HStack(spacing: 5) {
            Image(systemName: icon)
                .font(.caption.weight(.semibold))
            Text(title)
                .font(.caption.weight(.semibold))
                .lineLimit(1)
        }
        .foregroundStyle(tint)
        .padding(.horizontal, 10)
        .padding(.vertical, 6)
        .background(tint.opacity(0.12), in: Capsule())
    }

    // MARK: - Banners (Unreachable, Mid-Menu Warning, Active NL, Outcome)

    private var unreachableBanner: some View {
        VStack(alignment: .leading, spacing: 8) {
            Label("Hub Unreachable", systemImage: "wifi.exclamationmark")
                .font(.headline)
                .foregroundStyle(.red)
            Text("The app cannot reach your hub right now. Your Samsung remote still works normally.")
                .font(.caption)
                .foregroundStyle(.secondary)
            Button("Open Connection Doctor") {
                showConnectionDoctor = true
            }
            .buttonStyle(.bordered)
            .controlSize(.small)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(12)
        .background(.red.opacity(0.1), in: RoundedRectangle(cornerRadius: 14))
    }

    private var midMenuWarningBanner: some View {
        HStack(alignment: .top, spacing: 10) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundStyle(.orange)
            VStack(alignment: .leading, spacing: 4) {
                Text("Sequence Stopped — TV May Be Mid-Menu")
                    .font(.subheadline.weight(.semibold))
                Text("No further keys will be pressed automatically. Use the D-pad below to steer.")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
            Spacer()
            Button {
                store.sequenceMidMenuWarning = false
            } label: {
                Image(systemName: "xmark")
                    .font(.caption)
            }
            .buttonStyle(.plain)
        }
        .padding(12)
        .background(.orange.opacity(0.14), in: RoundedRectangle(cornerRadius: 14))
    }

    @ViewBuilder
    private var activeUtteranceCard: some View {
        if let active = store.activeUtterance {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    ProgressView()
                        .controlSize(.small)
                    Text(active.understood ?? active.originalText)
                        .font(.subheadline.weight(.semibold))
                    Spacer()
                    if let tier = active.tier {
                        Text("Tier \(tier)")
                            .font(.caption2.weight(.bold))
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(.blue.opacity(0.15), in: Capsule())
                    }
                    Button("Stop", role: .destructive) {
                        HapticFeedback.warning()
                        Task { await store.cancelActiveUtterance() }
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.mini)
                }

                if let early = active.earlyNotice {
                    Text(early)
                        .font(.caption)
                        .foregroundStyle(.teal)
                }

                if !active.planSteps.isEmpty {
                    ForEach(active.planSteps) { step in
                        HStack(spacing: 6) {
                            Image(systemName: active.stepStatuses[step.n] == "verified" ? "checkmark.circle.fill" : "circle.dotted")
                                .font(.caption)
                                .foregroundStyle(active.stepStatuses[step.n] == "verified" ? .green : .secondary)
                            Text("\(step.n). \(step.summary)")
                                .font(.caption)
                                .foregroundStyle(.secondary)
                        }
                    }
                }
            }
            .padding(12)
            .background(.blue.opacity(0.08), in: RoundedRectangle(cornerRadius: 14))
        }
    }

    @ViewBuilder
    private var outcomeBanner: some View {
        if let outcome = store.latestOutcome {
            VStack(alignment: .leading, spacing: 8) {
                Button {
                    // Plan 3.2: tapping the outcome line puts transcript into text field for correction.
                    HapticFeedback.keyTap()
                    store.loadOutcomeForEditing(outcome)
                    nlFieldFocused = true
                } label: {
                    HStack(alignment: .firstTextBaseline, spacing: 8) {
                        Text(outcome.honestBadgeText)
                            .font(.caption.weight(.bold))
                            .padding(.horizontal, 8)
                            .padding(.vertical, 3)
                            .background(badgeColor(for: outcome.status).opacity(0.18), in: Capsule())
                            .foregroundStyle(badgeColor(for: outcome.status))

                        Text(outcome.summary)
                            .font(.subheadline)
                            .foregroundStyle(.primary)
                            .multilineTextAlignment(.leading)

                        Spacer()
                        Image(systemName: "pencil")
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                .buttonStyle(.plain)
                .accessibilityHint("Tap to edit and resend this command")

                HStack(spacing: 10) {
                    if let undo = outcome.undo {
                        Button {
                            HapticFeedback.keyTap()
                            Task { await store.runUndo(undo) }
                        } label: {
                            Label("Undo", systemImage: "arrow.uturn.backward")
                                .font(.caption.weight(.semibold))
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.mini)
                    }

                    // Plan 3.4: "Didn't work?" feedback on sent_unverified outcomes.
                    if outcome.status == .sentUnverified {
                        Button {
                            HapticFeedback.warning()
                            store.markDidntWork(recordId: outcome.id)
                        } label: {
                            Label(
                                outcome.reportedDidntWork ? "Reported" : "Didn't work?",
                                systemImage: outcome.reportedDidntWork ? "checkmark" : "hand.thumbsdown"
                            )
                            .font(.caption)
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.mini)
                        .disabled(outcome.reportedDidntWork)
                    }

                    Spacer()
                    if let channel = outcome.channel {
                        Text(channel)
                            .font(.caption2.monospaced())
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .padding(12)
            .background(.quaternary.opacity(0.4), in: RoundedRectangle(cornerRadius: 14))
        }
    }

    private func badgeColor(for status: ResultStatus) -> Color {
        switch status {
        case .verified: return .green
        case .sentUnverified: return .blue
        case .failed: return .red
        case .unsupported: return .orange
        case .needsConfirmation: return .purple
        case .cancelled: return .secondary
        }
    }

    // MARK: - Hold-to-Talk Voice & Typed Natural Language (plan 3.2 & 6.4)

    private var voiceAndTextSection: some View {
        VStack(spacing: 10) {
            // Large hold-to-talk button
            ZStack {
                RoundedRectangle(cornerRadius: 18, style: .continuous)
                    .fill(speechService.isListening ? Color.red.gradient : Color.accentColor.gradient)

                HStack(spacing: 12) {
                    Image(systemName: speechService.isListening ? "waveform.circle.fill" : "mic.fill")
                        .font(.title2.weight(.semibold))
                        .symbolEffect(.pulse, isActive: speechService.isListening)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(speechService.isListening ? "Listening… Release to Send" : "Hold to Talk")
                            .font(.headline)
                        Text(
                            speechService.isListening
                                ? (speechService.liveTranscript.isEmpty ? "Speak a command (e.g. \"Volume 20\", \"Open Netflix\")" : speechService.liveTranscript)
                                : speechService.activeEngineLabel
                        )
                        .font(.caption)
                        .lineLimit(2)
                        .opacity(0.9)
                    }
                    Spacer()
                }
                .foregroundStyle(.white)
                .padding(.horizontal, 18)
                .padding(.vertical, 14)
            }
            .contentShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { _ in
                        guard !speechService.isListening else { return }
                        HapticFeedback.primaryAction()
                        Task {
                            _ = await speechService.startListening(
                                localOnlyMode: store.settings.localOnlyMode,
                                onStart: { utt in
                                    Task { await store.notifyListenStart(utt: utt) }
                                }
                            )
                        }
                    }
                    .onEnded { _ in
                        guard speechService.isListening else { return }
                        HapticFeedback.keyTap()
                        speechService.finishListening(
                            earlyCommitEnabled: store.settings.earlyCommitEnabled,
                            onStopListen: { utt in
                                Task { await store.notifyListenStop(utt: utt) }
                            },
                            onEarlyCommit: { utt, partialText in
                                Task { await store.submitEarlyPartialSpeech(utt: utt, partialText: partialText) }
                            },
                            onFinal: { utt, finalText, hadEarly in
                                Task { await store.submitFinalSpeech(utt: utt, finalText: finalText, hadEarlyPartial: hadEarly) }
                            }
                        )
                    }
            )
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("Hold to Talk voice command")

            if let speechErr = speechService.lastError {
                Text(speechErr)
                    .font(.caption)
                    .foregroundStyle(.red)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }

            // Typed natural-language command box
            HStack(spacing: 8) {
                TextField("Type a command (e.g. \"Open YouTube\")", text: $store.typedCommandText)
                    .textFieldStyle(.roundedBorder)
                    .focused($nlFieldFocused)
                    .submitLabel(.send)
                    .onSubmit {
                        sendTypedCommand()
                    }

                Button {
                    sendTypedCommand()
                } label: {
                    Image(systemName: "arrow.up.circle.fill")
                        .font(.title2)
                }
                .disabled(store.typedCommandText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .accessibilityLabel("Send typed command")
            }
        }
    }

    private func sendTypedCommand() {
        let text = store.typedCommandText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return }
        HapticFeedback.keyTap()
        nlFieldFocused = false
        Task { await store.submitNaturalLanguage(text, source: .typed) }
    }

    // MARK: - Quick Controls Row (Home, Back, Inputs, Keyboard)

    private var quickControlsRow: some View {
        HStack(spacing: 10) {
            quickActionButton(title: "Back", icon: "arrow.uturn.left") {
                Task { await store.tapKey(.back, label: "Back") }
            }
            quickActionButton(title: "Home", icon: "house.fill") {
                Task { await store.tapKey(.home, label: "Home") }
            }
            quickActionButton(title: "Inputs", icon: "rectangle.on.rectangle") {
                showInputsSheet = true
            }
            quickActionButton(title: "Keyboard", icon: "keyboard.fill") {
                Task { await store.openKeyboardSheet() }
            }
        }
    }

    private func quickActionButton(title: String, icon: String, action: @escaping () -> Void) -> some View {
        Button {
            HapticFeedback.keyTap()
            action()
        } label: {
            VStack(spacing: 5) {
                Image(systemName: icon)
                    .font(.headline)
                Text(title)
                    .font(.caption2.weight(.medium))
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 10)
            .background(.quaternary.opacity(0.45), in: RoundedRectangle(cornerRadius: 14))
        }
        .buttonStyle(.plain)
    }

    // MARK: - Adaptive Volume Control (plan 3.2 & HUB_API.md `volume_mode`)

    private var volumeCard: some View {
        VStack(spacing: 10) {
            HStack {
                Label("Volume", systemImage: store.tvState.mute?.value == true ? "speaker.slash.fill" : "speaker.wave.2.fill")
                    .font(.subheadline.weight(.semibold))
                Spacer()
                if store.tvState.supportsAbsoluteVolume, let vol = store.tvState.volume?.value {
                    Text("\(vol)")
                        .font(.headline.monospacedDigit())
                } else {
                    Text(store.tvState.mute?.value == true ? "Muted" : "Relative")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            }

            if store.tvState.supportsAbsoluteVolume {
                Slider(
                    value: $store.optimisticVolume,
                    in: 0...100,
                    step: 1,
                    onEditingChanged: { editing in
                        store.isDraggingVolume = editing
                        if !editing {
                            HapticFeedback.keyTap()
                            Task { await store.setAbsoluteVolume(Int(store.optimisticVolume.rounded())) }
                        }
                    }
                )
                .accessibilityLabel("TV Volume")
            }

            HStack(spacing: 12) {
                HoldRepeatButton(
                    key: .volumeDown,
                    accessibilityLabel: "Volume Down",
                    onTap: { Task { await store.tapKey(.volumeDown, label: "Volume Down") } },
                    onHoldStart: { Task { await store.startHoldKey(.volumeDown) } },
                    onHoldEnd: { Task { await store.stopHoldKey(.volumeDown) } }
                ) {
                    Label("Vol −", systemImage: "speaker.wave.1.fill")
                        .font(.subheadline.weight(.semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 12))
                }

                Button {
                    HapticFeedback.keyTap()
                    Task { await store.toggleMute() }
                } label: {
                    Label(
                        store.tvState.mute?.value == true ? "Unmute" : "Mute",
                        systemImage: store.tvState.mute?.value == true ? "speaker.slash.fill" : "speaker.slash"
                    )
                    .font(.subheadline.weight(.semibold))
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 10)
                    .background(
                        (store.tvState.mute?.value == true ? Color.orange.opacity(0.25) : Color.secondary.opacity(0.15)),
                        in: RoundedRectangle(cornerRadius: 12)
                    )
                }
                .buttonStyle(.plain)

                HoldRepeatButton(
                    key: .volumeUp,
                    accessibilityLabel: "Volume Up",
                    onTap: { Task { await store.tapKey(.volumeUp, label: "Volume Up") } },
                    onHoldStart: { Task { await store.startHoldKey(.volumeUp) } },
                    onHoldEnd: { Task { await store.stopHoldKey(.volumeUp) } }
                ) {
                    Label("Vol +", systemImage: "speaker.wave.3.fill")
                        .font(.subheadline.weight(.semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 10)
                        .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 12))
                }
            }
        }
        .padding(14)
        .background(.quaternary.opacity(0.28), in: RoundedRectangle(cornerRadius: 18))
    }

    // MARK: - Navigation (D-Pad / Swipe Pad / Pointer Pad)

    private var navigationCard: some View {
        VStack(spacing: 12) {
            Picker("Control Mode", selection: $store.padMode) {
                Text("Swipe").tag(PadControlMode.swipe)
                Text("D-Pad").tag(PadControlMode.dpad)
                if store.isPointerAvailable {
                    Text("Pointer").tag(PadControlMode.pointer)
                }
            }
            .pickerStyle(.segmented)

            if store.padMode == .dpad {
                dpadGrid
            } else {
                SwipePointerPadView(
                    mode: store.padMode,
                    onKey: { key in
                        Task { await store.tapKey(key) }
                    },
                    onPointerDelta: { dx, dy in
                        Task { await store.sendPointerDelta(dx: dx, dy: dy) }
                    },
                    onPointerClick: {
                        Task { await store.sendPointerClick() }
                    }
                )
            }
        }
    }

    private var dpadGrid: some View {
        VStack(spacing: 12) {
            dpadButton(.up, icon: "chevron.up", label: "Up")
            HStack(spacing: 24) {
                dpadButton(.left, icon: "chevron.left", label: "Left")
                Button {
                    HapticFeedback.primaryAction()
                    Task { await store.tapKey(.ok, label: "OK") }
                } label: {
                    Text("OK")
                        .font(.headline.weight(.bold))
                        .frame(width: 76, height: 76)
                        .background(Color.accentColor.opacity(0.18), in: Circle())
                        .overlay(Circle().strokeBorder(Color.accentColor, lineWidth: 2))
                }
                .buttonStyle(.plain)
                .accessibilityLabel("OK")
                dpadButton(.right, icon: "chevron.right", label: "Right")
            }
            dpadButton(.down, icon: "chevron.down", label: "Down")
        }
        .frame(height: 210)
    }

    private func dpadButton(_ key: LogicalKey, icon: String, label: String) -> some View {
        HoldRepeatButton(
            key: key,
            accessibilityLabel: label,
            onTap: { Task { await store.tapKey(key, label: label) } },
            onHoldStart: { Task { await store.startHoldKey(key) } },
            onHoldEnd: { Task { await store.stopHoldKey(key) } }
        ) {
            Image(systemName: icon)
                .font(.title2.weight(.semibold))
                .frame(width: 68, height: 54)
                .background(.quaternary.opacity(0.55), in: RoundedRectangle(cornerRadius: 16))
        }
    }

    // MARK: - Media Transport Row

    private var mediaRow: some View {
        HStack(spacing: 12) {
            mediaButton(.rewind, icon: "backward.fill", label: "Rewind")
            mediaButton(.playPause, icon: "playpause.fill", label: "Play or Pause", emphasized: true)
            mediaButton(.fastForward, icon: "forward.fill", label: "Fast Forward")
            mediaButton(.menu, icon: "line.3.horizontal", label: "TV Menu")
        }
    }

    private func mediaButton(_ key: LogicalKey, icon: String, label: String, emphasized: Bool = false) -> some View {
        Button {
            HapticFeedback.keyTap()
            Task { await store.tapKey(key, label: label) }
        } label: {
            Image(systemName: icon)
                .font(emphasized ? .title3.weight(.bold) : .headline)
                .frame(maxWidth: .infinity)
                .padding(.vertical, 12)
                .background(
                    emphasized ? Color.accentColor.opacity(0.2) : Color.secondary.opacity(0.12),
                    in: RoundedRectangle(cornerRadius: 14)
                )
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }

    // MARK: - Inputs Picker Sheet

    private var inputsPickerSheet: some View {
        NavigationStack {
            List {
                Section("Configured Inputs") {
                    ForEach(store.inputs) { item in
                        Button {
                            HapticFeedback.keyTap()
                            showInputsSheet = false
                            Task { await store.switchInput(item) }
                        } label: {
                            HStack {
                                Label(item.label, systemImage: item.symbolName)
                                Spacer()
                                Text(item.port)
                                    .font(.caption.monospaced())
                                    .foregroundStyle(.secondary)
                            }
                        }
                    }
                }

                Section {
                    Button {
                        HapticFeedback.keyTap()
                        showInputsSheet = false
                        Task { await store.tapKey(.source, label: "Open Source List") }
                    } label: {
                        Label("Open Samsung Source List on TV", systemImage: "tv.and.mediabox")
                    }
                } footer: {
                    Text("If direct HDMI switching is unsupported by your TV model, use the TV's Source menu.")
                }
            }
            .navigationTitle("Switch Input")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { showInputsSheet = false }
                }
            }
        }
    }
}
