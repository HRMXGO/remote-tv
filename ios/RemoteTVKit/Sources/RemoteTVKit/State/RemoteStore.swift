import Foundation
import Observation

/// One chronological entry in the Activity feed and Remote outcome banner (plan 3.2, 3.4).
public struct ActivityRecord: Identifiable, Sendable, Equatable {
    public let id: String
    public var timestamp: Date
    public var requestText: String?
    public var understood: String
    public var summary: String
    public var status: ResultStatus
    public var isToggleAction: Bool
    public var tier: Int?
    public var channel: String?
    public var steps: [NLStepOutcome]
    public var undo: NLUndoDescriptor?
    public var cancelReason: CancelReason?
    public var reportedDidntWork: Bool
    public var isWarningMidMenu: Bool

    public init(
        id: String = ULID.generate(),
        timestamp: Date = Date(),
        requestText: String? = nil,
        understood: String,
        summary: String,
        status: ResultStatus,
        isToggleAction: Bool = false,
        tier: Int? = nil,
        channel: String? = nil,
        steps: [NLStepOutcome] = [],
        undo: NLUndoDescriptor? = nil,
        cancelReason: CancelReason? = nil,
        reportedDidntWork: Bool = false,
        isWarningMidMenu: Bool = false
    ) {
        self.id = id
        self.timestamp = timestamp
        self.requestText = requestText
        self.understood = understood
        self.summary = summary
        self.status = status
        self.isToggleAction = isToggleAction
        self.tier = tier
        self.channel = channel
        self.steps = steps
        self.undo = undo
        self.cancelReason = cancelReason
        self.reportedDidntWork = reportedDidntWork
        self.isWarningMidMenu = isWarningMidMenu
    }

    /// Honest status badge label per plan 3.4.
    public var honestBadgeText: String {
        if isToggleAction && status == .sentUnverified {
            return "Toggled"
        }
        return status.displayLabel
    }
}

/// Active interactive prompt (`nl.confirm`, `nl.ask`, or `nl.gate`) with deadline tracking (plan 4.8).
public struct ActiveNLPrompt: Identifiable, Sendable, Equatable {
    public var id: String { body.promptId }
    public var kind: NLPromptKind
    public var body: NLPromptBody
    public var receivedAt: Date
    public var expiresAt: Date

    public init(kind: NLPromptKind, body: NLPromptBody, receivedAt: Date = Date()) {
        self.kind = kind
        self.body = body
        self.receivedAt = receivedAt
        let ms = body.expiresMs ?? kind.defaultExpiryMs
        self.expiresAt = receivedAt.addingTimeInterval(Double(ms) / 1000.0)
    }

    public func remainingSeconds(at now: Date = Date()) -> Int {
        max(0, Int(ceil(expiresAt.timeIntervalSince(now))))
    }
}

/// Active in-flight natural-language utterance state (plan 8.2).
public struct ActiveNLUtterance: Sendable, Equatable {
    public var utt: String
    public var originalText: String
    public var source: NLSource
    public var tier: Int?
    public var understood: String?
    public var planSteps: [NLPlanStep]
    public var stepStatuses: [Int: String]
    public var earlyNotice: String?

    public init(utt: String, originalText: String, source: NLSource) {
        self.utt = utt
        self.originalText = originalText
        self.source = source
        self.planSteps = []
        self.stepStatuses = [:]
    }
}

/// Trackpad input mode (plan 3.2).
public enum PadControlMode: String, CaseIterable, Sendable {
    case dpad = "D-Pad"
    case swipe = "Swipe"
    case pointer = "Pointer"
}

/// Single diagnostic check displayed in Connection Doctor (plan 3.4, 7.4).
public struct DiagnosticCheckResult: Identifiable, Sendable, Equatable {
    public enum Severity: String, Sendable, Equatable {
        case pass
        case warn
        case fail
        case pending
    }

    public var id: String
    public var title: String
    public var status: Severity
    public var detail: String

    public init(id: String, title: String, status: Severity, detail: String) {
        self.id = id
        self.title = title
        self.status = status
        self.detail = detail
    }
}

/// Central `@MainActor @Observable` state store for the iOS RemoteTV app.
@MainActor
@Observable
public final class RemoteStore {
    // MARK: - Persistent Settings & Dependencies

    public var settings: SharedHubSettings
    public private(set) var isPaired: Bool = false

    private let credentialStore: CredentialStoreProtocol
    private let settingsStore: SharedSettingsStoreProtocol
    private let liveSessionFactory: @Sendable () -> HubSessionProtocol
    private let demoSessionFactory: @Sendable () -> HubSessionProtocol
    private let onReloadControls: @Sendable () -> Void

    private var activeSession: HubSessionProtocol?
    private var eventLoopTask: Task<Void, Never>?
    private var promptExpiryTask: Task<Void, Never>?
    private var activeHoldIds: [LogicalKey: String] = [:]
    private var pendingRequestMetadata: [String: (label: String, isToggle: Bool)] = [:]

    // MARK: - Connection & Discovery State

    public var connectionState: HubConnectionState = .disconnected
    public var lastRoundTripMs: Int64?
    public var hubVersion: String?
    public var capabilities: HubCapabilities = HubCapabilities()
    public var bonjourState: LocalNetworkBrowseState = .idle
    public var discoveredHubs: [DiscoveredHub] = []
    private let bonjourBrowser = BonjourHubBrowser()

    // MARK: - TV & Catalog State

    public var tvState: TVStateSnapshot = TVStateSnapshot()
    public var apps: [TVAppInfo] = CuratedAppCatalog.defaultApps
    public var inputs: [TVInputItem] = CuratedAppCatalog.defaultInputs
    public var customApps: [TVAppInfo] = []
    public var padMode: PadControlMode = .swipe
    public var optimisticVolume: Double = 20
    public var isDraggingVolume: Bool = false

    // MARK: - Natural Language, Speech & Outcome State

    public var typedCommandText: String = ""
    public var activeUtterance: ActiveNLUtterance?
    public var activePrompt: ActiveNLPrompt?
    public var latestOutcome: ActivityRecord?
    public var activityFeed: [ActivityRecord] = []
    public var sequenceMidMenuWarning: Bool = false

    // MARK: - Keyboard State (plan 3.3 & 6.9)

    public var keyboardState: KeyboardState = KeyboardState()
    public var isKeyboardSheetPresented: Bool = false
    public var showTVKeyboardPill: Bool = false
    public var keyboardText: String = ""
    public var keyboardRevision: Int = 0
    public var keyboardIsSecret: Bool = false
    public var keyboardPartialReport: String?
    public var keyboardAskDidAppear: Bool = false

    // MARK: - Connection Doctor & Pairing Errors

    public var diagnosticChecks: [DiagnosticCheckResult] = []
    public var isRunningDiagnostics: Bool = false
    public var lastPairingError: String?
    public var isPairingInProgress: Bool = false

    public init(
        credentialStore: CredentialStoreProtocol = KeychainCredentialStore(),
        settingsStore: SharedSettingsStoreProtocol = AppGroupSettingsStore(),
        liveSessionFactory: @escaping @Sendable () -> HubSessionProtocol = { HubWebSocketClient() },
        demoSessionFactory: @escaping @Sendable () -> HubSessionProtocol = { DemoHubSession() },
        onReloadControls: @escaping @Sendable () -> Void = {}
    ) {
        self.credentialStore = credentialStore
        self.settingsStore = settingsStore
        self.liveSessionFactory = liveSessionFactory
        self.demoSessionFactory = demoSessionFactory
        self.onReloadControls = onReloadControls
        self.settings = settingsStore.load()
        refreshPairedFlag()
    }

    // MARK: - Lifecycle & Discovery

    public var isHubReachable: Bool {
        connectionState.isConnected
    }

    public var isPointerAvailable: Bool {
        capabilities.pointer || tvState.foregroundSupportsPointer
    }

    public var foregroundAppDisplayName: String? {
        CuratedAppCatalog.displayName(for: tvState.app?.value, apps: allApps)
    }

    public var allApps: [TVAppInfo] {
        var seen = Set<String>()
        var combined: [TVAppInfo] = []
        for app in apps + customApps {
            if seen.insert(app.appId.lowercased()).inserted {
                combined.append(app)
            }
        }
        return combined
    }

    public func startBonjourDiscovery() {
        bonjourBrowser.start(
            onStateChange: { [weak self] state in
                Task { @MainActor [weak self] in
                    self?.bonjourState = state
                }
            },
            onHubsChange: { [weak self] hubs in
                Task { @MainActor [weak self] in
                    self?.discoveredHubs = hubs
                }
            }
        )
    }

    public func stopBonjourDiscovery() {
        bonjourBrowser.stop()
    }

    public func bootstrapSessionIfReady(deviceName: String) async {
        if settings.demoModeEnabled {
            await connectDemoMode(deviceName: deviceName)
            return
        }
        guard isPaired else { return }
        await connectToPairedHub(deviceName: deviceName)
    }

    public func handleSceneDidBecomeActive(deviceName: String) async {
        if connectionState.isConnected {
            await activeSession?.sendPrewarm()
        } else if settings.demoModeEnabled || isPaired {
            await bootstrapSessionIfReady(deviceName: deviceName)
        }
    }

    /// Plan 4.8: "The app sends `up` on touch end, on backgrounding and when the view disappears."
    public func handleSceneDidEnterBackground() async {
        await releaseAllActiveHolds()
    }

    public func releaseAllActiveHolds() async {
        let holds = Array(activeHoldIds.values)
        activeHoldIds.removeAll()
        for holdId in holds {
            await activeSession?.endHold(holdId: holdId)
        }
    }

    // MARK: - Pairing & Demo Mode

    public func enableDemoMode(deviceName: String) async {
        settings.demoModeEnabled = true
        settingsStore.save(settings)
        isPaired = true
        await connectDemoMode(deviceName: deviceName)
    }

    public func exitDemoMode() async {
        settings.demoModeEnabled = false
        settingsStore.save(settings)
        await disconnectSession()
        refreshPairedFlag()
    }

    private func connectDemoMode(deviceName: String) async {
        await disconnectSession()
        let session = demoSessionFactory()
        attachSession(session)
        let demoEndpoint = HubEndpoint(host: "demo.local", port: 8443, useTLS: true, hubId: "demo_hub")
        await session.connect(endpoint: demoEndpoint, credential: "demo_token", deviceName: deviceName)
        await refreshAppsOverSession()
    }

    /// Pairs using a scanned `rtv://pair?...` QR payload (plan 8.2, 9.1).
    /// Verifies the hub's leaf certificate SHA-256 pin BEFORE transmitting the secret.
    public func pair(qrString: String, deviceName: String) async -> Bool {
        lastPairingError = nil
        isPairingInProgress = true
        defer { isPairingInProgress = false }

        let payload: PairingQRPayload
        do {
            payload = try PairingQRPayload.parse(qrString)
        } catch {
            lastPairingError = error.localizedDescription
            return false
        }

        return await performPairing(
            endpoint: payload.endpoint,
            secret: payload.secret,
            humanCode: nil,
            deviceName: deviceName
        )
    }

    /// Pairs manually using host, port, TLS flag, optional cert pin, and either a human code (`K7QM-3XPD`) or full secret.
    public func pairManually(
        host: String,
        port: Int,
        useTLS: Bool,
        certPin: String?,
        codeOrSecret: String,
        isHumanCode: Bool,
        deviceName: String
    ) async -> Bool {
        lastPairingError = nil
        isPairingInProgress = true
        defer { isPairingInProgress = false }

        let trimmedHost = host.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedSecret = codeOrSecret.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedHost.isEmpty else {
            lastPairingError = "Enter the hub's IP address or .local hostname."
            return false
        }
        guard !trimmedSecret.isEmpty else {
            lastPairingError = "Enter the pairing code shown on the TV or hub console."
            return false
        }

        let normalizedPin = certPin?.trimmingCharacters(in: .whitespacesAndNewlines)
        let endpoint = HubEndpoint(
            host: trimmedHost,
            port: port,
            useTLS: useTLS,
            certSha256Pin: (normalizedPin?.isEmpty == false) ? normalizedPin : nil
        )

        return await performPairing(
            endpoint: endpoint,
            secret: isHumanCode ? nil : trimmedSecret,
            humanCode: isHumanCode ? trimmedSecret : nil,
            deviceName: deviceName
        )
    }

    private func performPairing(
        endpoint: HubEndpoint,
        secret: String?,
        humanCode: String?,
        deviceName: String
    ) async -> Bool {
        let pinPolicy: TLSPinPolicy
        if !endpoint.useTLS {
            pinPolicy = .systemDefault
        } else if let pin = endpoint.certSha256Pin, !pin.isEmpty {
            pinPolicy = .pinned(certSha256: pin)
        } else {
            pinPolicy = .trustOnFirstUse
        }

        let http = HubHTTPClient(pinPolicy: pinPolicy)
        do {
            let response: PairResponse
            if let secret {
                response = try await http.pair(endpoint: endpoint, secret: secret, deviceName: deviceName)
            } else if let humanCode {
                response = try await http.pairWithCode(endpoint: endpoint, code: humanCode, deviceName: deviceName)
            } else {
                lastPairingError = "Missing pairing secret or code."
                return false
            }

            let resolvedPin = endpoint.certSha256Pin ?? http.trustDelegate.observedLeafPin
            var finalEndpoint = endpoint
            finalEndpoint.hubId = response.hubId
            finalEndpoint.certSha256Pin = resolvedPin

            try credentialStore.saveFullCredential(response.fullCredential, hubId: response.hubId)
            try credentialStore.saveQuickCredential(
                response.quickCredential,
                hubId: response.hubId,
                policy: settings.unlockPolicy
            )
            if let resolvedPin, !resolvedPin.isEmpty {
                try credentialStore.saveCertPin(resolvedPin, hubId: response.hubId)
            }

            settings.demoModeEnabled = false
            settings.endpoint = finalEndpoint
            settings.hubId = response.hubId
            settings.tvId = response.tvId
            settings.deviceId = response.deviceId
            settings.role = response.role
            settingsStore.save(settings)

            isPaired = true
            onReloadControls()
            await connectToPairedHub(deviceName: deviceName)
            return true
        } catch {
            lastPairingError = error.localizedDescription
            return false
        }
    }

    public func connectToPairedHub(deviceName: String) async {
        guard let endpoint = settings.endpoint,
              let hubId = settings.hubId else {
            connectionState = .disconnected
            return
        }

        let credential: String
        do {
            guard let loaded = try credentialStore.loadFullCredential(hubId: hubId) else {
                connectionState = .failed("Paired credential not found in Keychain. Pair again.")
                return
            }
            credential = loaded
        } catch {
            connectionState = .failed(error.localizedDescription)
            return
        }

        await disconnectSession()
        let session = liveSessionFactory()
        attachSession(session)
        await session.connect(endpoint: endpoint, credential: credential, deviceName: deviceName)
        await refreshAppsFromHTTPOrSession(endpoint: endpoint, credential: credential)
    }

    public func unpair() async {
        await disconnectSession()
        if let hubId = settings.hubId {
            try? credentialStore.clearAll(hubId: hubId)
        }
        settings.endpoint = nil
        settings.hubId = nil
        settings.tvId = nil
        settings.deviceId = nil
        settings.demoModeEnabled = false
        settingsStore.save(settings)
        isPaired = false
        tvState = TVStateSnapshot()
        latestOutcome = nil
        activityFeed.removeAll()
        onReloadControls()
    }

    public func disconnectSession() async {
        eventLoopTask?.cancel()
        eventLoopTask = nil
        promptExpiryTask?.cancel()
        promptExpiryTask = nil
        await releaseAllActiveHolds()
        if let session = activeSession {
            await session.disconnect()
        }
        activeSession = nil
        connectionState = .disconnected
    }

    private func attachSession(_ session: HubSessionProtocol) {
        self.activeSession = session
        eventLoopTask?.cancel()
        eventLoopTask = Task { [weak self] in
            for await event in session.events {
                guard !Task.isCancelled else { return }
                self?.handleSessionEvent(event)
            }
        }
    }

    private func refreshPairedFlag() {
        if settings.demoModeEnabled {
            isPaired = true
            return
        }
        guard let hubId = settings.hubId, settings.endpoint != nil else {
            isPaired = false
            return
        }
        let token = try? credentialStore.loadFullCredential(hubId: hubId)
        isPaired = (token != nil && !token!.isEmpty)
    }

    // MARK: - Settings Mutations

    public func saveOnboardingAnswers(usesSoundbar: Bool, onSwitchedPowerStrip: Bool, modelYear: String) {
        settings.usesSoundbarOrReceiver = usesSoundbar
        settings.onSwitchedPowerStrip = onSwitchedPowerStrip
        settings.tvModelYear = modelYear
        settingsStore.save(settings)
    }

    /// Updates the Lock Screen / Control Center unlock policy (plan 7.3):
    /// 1. Re-stores quick credential in Keychain (`WhenUnlockedThisDeviceOnly` vs `AfterFirstUnlockThisDeviceOnly`).
    /// 2. Updates shared App Group settings.
    /// 3. Triggers `ControlCenter.shared.reloadControls(ofKind:)`.
    public func setUnlockPolicy(_ policy: QuickCredentialUnlockPolicy) throws {
        if let hubId = settings.hubId, !settings.demoModeEnabled {
            try credentialStore.updateQuickCredentialPolicy(policy, hubId: hubId)
        }
        settings.unlockPolicy = policy
        settingsStore.save(settings)
        onReloadControls()
    }

    public func setLocalOnlyMode(_ enabled: Bool) {
        settings.localOnlyMode = enabled
        settingsStore.save(settings)
    }

    public func setAutoOpenKeyboard(_ enabled: Bool) {
        settings.autoOpenKeyboardOnTVPrompt = enabled
        settingsStore.save(settings)
    }

    public func setEarlyCommitEnabled(_ enabled: Bool) {
        settings.earlyCommitEnabled = enabled
        settingsStore.save(settings)
    }

    // MARK: - Tier 0 Controls (Keys, Holds, Volume, Pointer)

    public func tapKey(_ key: LogicalKey, label: String? = nil) async {
        // Optimistic UI updates for responsive feel (plan 7.5).
        applyOptimisticKey(key)
        do {
            let reqId = try await requireSession().sendKey(key, action: .tap, holdId: nil)
            let isToggle = (key == .mute || key == .power || key == .playPause)
            pendingRequestMetadata[reqId] = (label ?? key.rawValue.replacingOccurrences(of: "_", with: " ").capitalized, isToggle)
        } catch {
            recordTransportFailure(action: label ?? key.rawValue, error: error)
        }
    }

    public func startHoldKey(_ key: LogicalKey) async {
        guard activeHoldIds[key] == nil else { return }
        applyOptimisticKey(key)
        do {
            let holdId = try await requireSession().beginHold(key)
            activeHoldIds[key] = holdId
        } catch {
            recordTransportFailure(action: key.rawValue, error: error)
        }
    }

    public func stopHoldKey(_ key: LogicalKey) async {
        guard let holdId = activeHoldIds.removeValue(forKey: key) else { return }
        await activeSession?.endHold(holdId: holdId)
    }

    public func setAbsoluteVolume(_ level: Int) async {
        let clamped = max(0, min(100, level))
        optimisticVolume = Double(clamped)
        tvState.volume = StateField(value: clamped, source: "optimistic", ageMs: 0)
        do {
            let reqId = try await requireSession().sendTool("set_volume", args: ["level": .int(clamped)])
            pendingRequestMetadata[reqId] = ("Set volume to \(clamped)", false)
        } catch {
            recordTransportFailure(action: "Set volume to \(clamped)", error: error)
        }
    }

    public func toggleMute() async {
        if let current = tvState.mute?.value {
            tvState.mute = StateField(value: !current, source: "optimistic", ageMs: 0)
            do {
                let reqId = try await requireSession().sendTool("mute", args: ["on": .bool(!current)])
                pendingRequestMetadata[reqId] = (!current ? "Mute" : "Unmute", false)
                return
            } catch {
                recordTransportFailure(action: "Mute", error: error)
                return
            }
        }
        await tapKey(.mute, label: "Mute")
    }

    public func sendPower(state: String? = nil) async {
        if let state {
            do {
                let reqId = try await requireSession().sendTool("power", args: ["state": .string(state)])
                pendingRequestMetadata[reqId] = (state == "on" ? "Turn on TV" : "Turn off TV", false)
            } catch {
                recordTransportFailure(action: "Power \(state)", error: error)
            }
        } else {
            await tapKey(.power, label: "Power")
        }
    }

    public func switchInput(_ input: TVInputItem) async {
        do {
            let reqId = try await requireSession().sendTool("switch_input", args: ["source": .string(input.port)])
            pendingRequestMetadata[reqId] = ("Switch to \(input.label)", false)
        } catch {
            recordTransportFailure(action: "Switch to \(input.label)", error: error)
        }
    }

    public func launchApp(_ app: TVAppInfo) async {
        do {
            let reqId = try await requireSession().sendTool("launch_app", args: ["app": .string(app.appId)])
            pendingRequestMetadata[reqId] = ("Open \(app.name)", false)
        } catch {
            recordTransportFailure(action: "Open \(app.name)", error: error)
        }
    }

    public func addCustomApp(appId: String, name: String) {
        let trimmedId = appId.trimmingCharacters(in: .whitespacesAndNewlines)
        let trimmedName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedId.isEmpty, !trimmedName.isEmpty else { return }
        customApps.append(TVAppInfo(appId: trimmedId, name: trimmedName, symbolName: "app.fill", accentHex: "#6366F1"))
    }

    public func runTool(name: String, args: [String: JSONValue], label: String) async {
        do {
            let reqId = try await requireSession().sendTool(name, args: args)
            pendingRequestMetadata[reqId] = (label, false)
        } catch {
            recordTransportFailure(action: label, error: error)
        }
    }

    public func refreshAppsOverSession() async {
        do {
            let reqId = try await requireSession().sendTool("list_apps", args: [:])
            pendingRequestMetadata[reqId] = ("Refresh apps", false)
        } catch {
            // Non-fatal; catalog remains populated.
        }
    }

    private func refreshAppsFromHTTPOrSession(endpoint: HubEndpoint, credential: String) async {
        let pinPolicy: TLSPinPolicy
        if !endpoint.useTLS {
            pinPolicy = .systemDefault
        } else if let pin = endpoint.certSha256Pin, !pin.isEmpty {
            pinPolicy = .pinned(certSha256: pin)
        } else {
            pinPolicy = .trustOnFirstUse
        }
        let http = HubHTTPClient(pinPolicy: pinPolicy)
        if let fetched = try? await http.apps(endpoint: endpoint, credential: credential), !fetched.isEmpty {
            self.apps = CuratedAppCatalog.merge(hubApps: fetched)
        } else {
            await refreshAppsOverSession()
        }
    }

    public func sendPointerDelta(dx: Int, dy: Int) async {
        await activeSession?.sendPointerMove(dx: dx, dy: dy)
    }

    public func sendPointerClick() async {
        do {
            let reqId = try await requireSession().sendPointerClick()
            pendingRequestMetadata[reqId] = ("Pointer click", false)
        } catch {
            recordTransportFailure(action: "Pointer click", error: error)
        }
    }

    // MARK: - Natural Language & Voice (plan 3.2, 6.4, 8.2)

    public func notifyListenStart(utt: String) async {
        await activeSession?.sendListenStart(utt: utt)
    }

    public func notifyListenStop(utt: String) async {
        await activeSession?.sendListenStop(utt: utt)
    }

    public func submitNaturalLanguage(_ text: String, source: NLSource, utt: String = ULID.generate()) async {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        sequenceMidMenuWarning = false
        activeUtterance = ActiveNLUtterance(utt: utt, originalText: trimmed, source: source)
        do {
            _ = try await requireSession().sendNLRequest(
                utt: utt,
                text: trimmed,
                source: source,
                locale: Locale.current.identifier,
                partial: false
            )
            if source == .typed {
                typedCommandText = ""
            }
        } catch {
            activeUtterance = nil
            recordTransportFailure(action: trimmed, error: error)
        }
    }

    public func submitEarlyPartialSpeech(utt: String, partialText: String) async {
        let trimmed = partialText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        activeUtterance = ActiveNLUtterance(utt: utt, originalText: trimmed, source: .speech)
        do {
            _ = try await requireSession().sendNLRequest(
                utt: utt,
                text: trimmed,
                source: .speech,
                locale: Locale.current.identifier,
                partial: true
            )
        } catch {
            // Final transcript will still attempt delivery.
        }
    }

    public func submitFinalSpeech(utt: String, finalText: String, hadEarlyPartial: Bool) async {
        let trimmed = finalText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        if hadEarlyPartial {
            do {
                try await requireSession().sendNLFinal(utt: utt, text: trimmed)
            } catch {
                recordTransportFailure(action: trimmed, error: error)
            }
        } else {
            await submitNaturalLanguage(trimmed, source: .speech, utt: utt)
        }
    }

    public func cancelActiveUtterance() async {
        guard let utt = activeUtterance?.utt else { return }
        do {
            try await requireSession().sendNLCancel(utt: utt)
        } catch {
            activeUtterance = nil
        }
    }

    public func answerPrompt(choice: String) async {
        guard let prompt = activePrompt else { return }
        activePrompt = nil
        promptExpiryTask?.cancel()
        // Hub (coordinator.py `_prompt`): an `nl.ask` choice is fed back into planning, so a local
        // "Cancel"/"no" (default buttons when `options` is empty, or sheet dismissal) must not be sent
        // as an answer; cancel the utterance instead (`nl.cancel` -> `nl.result` cancelled).
        if prompt.kind != .confirm,
           !prompt.body.options.contains(choice),
           ["cancel", "no"].contains(choice.lowercased()),
           let utt = prompt.body.utt ?? activeUtterance?.utt {
            do {
                try await requireSession().sendNLCancel(utt: utt)
            } catch {
                recordTransportFailure(action: "Cancel request", error: error)
            }
            return
        }
        do {
            try await requireSession().sendNLAnswer(promptId: prompt.body.promptId, choice: choice)
        } catch {
            recordTransportFailure(action: "Prompt answer", error: error)
        }
    }

    /// Executes the inverse undo action offered by the hub (plan 3.2 & HUB_API.md).
    public func runUndo(_ undo: NLUndoDescriptor) async {
        if let text = undo.text, !text.isEmpty {
            await submitNaturalLanguage(text, source: .typed)
        } else if let tool = undo.tool {
            await runTool(name: tool, args: undo.args ?? [:], label: undo.displayLabel)
        } else {
            await submitNaturalLanguage("undo", source: .typed)
        }
    }

    /// Plan 3.2: tapping the outcome banner puts the transcript in the text box for correction.
    public func loadOutcomeForEditing(_ record: ActivityRecord) {
        if let original = record.requestText, !original.isEmpty {
            typedCommandText = original
        } else {
            typedCommandText = record.understood
        }
    }

    /// Plan 3.4: "Didn't work?" feedback flag on unverified outcomes.
    public func markDidntWork(recordId: String) {
        if latestOutcome?.id == recordId {
            latestOutcome?.reportedDidntWork = true
        }
        if let idx = activityFeed.firstIndex(where: { $0.id == recordId }) {
            activityFeed[idx].reportedDidntWork = true
        }
    }

    // MARK: - Keyboard Session (plan 3.3, 6.9, HUB_API.md)

    public func openKeyboardSheet() async {
        showTVKeyboardPill = false
        isKeyboardSheetPresented = true
        keyboardPartialReport = nil
        keyboardAskDidAppear = false
        do {
            try await requireSession().openKeyboard()
        } catch {
            recordTransportFailure(action: "Open keyboard", error: error)
        }
    }

    public func closeKeyboardSheet() async {
        isKeyboardSheetPresented = false
        showTVKeyboardPill = false
        keyboardText = ""
        keyboardRevision = 0
        keyboardPartialReport = nil
        try? await activeSession?.closeKeyboard()
    }

    public func setKeyboardMethod(_ method: KeyboardMethod, remember: Bool) async {
        do {
            try await requireSession().setKeyboardMethod(method, remember: remember && settings.role == .owner)
        } catch {
            recordTransportFailure(action: "Switch keyboard method", error: error)
        }
    }

    public func sendKeyboardRevision(text: String, submit: Bool = false, clearFirst: Bool = false) async {
        let sessionId = keyboardState.kbdSession ?? "k_local"
        keyboardRevision += 1
        let rev = keyboardRevision
        let maxLen = keyboardState.constraints?.maxLen ?? 256
        let bounded = String(text.prefix(maxLen))
        do {
            let reqId = try await requireSession().sendText(
                kbdSession: sessionId,
                rev: rev,
                text: bounded,
                submit: submit,
                secret: keyboardIsSecret,
                clearFirst: clearFirst
            )
            pendingRequestMetadata[reqId] = (submit ? "Submit text" : "Type text", false)
        } catch {
            recordTransportFailure(action: "Type text", error: error)
        }
    }

    // MARK: - Connection Doctor (plan 3.4, 7.1, 7.4)

    public func runConnectionDoctor() async {
        isRunningDiagnostics = true
        defer { isRunningDiagnostics = false }

        var checks: [DiagnosticCheckResult] = []

        // 1. Local network permission
        switch bonjourState {
        case .permissionDenied:
            checks.append(DiagnosticCheckResult(
                id: "local_network",
                title: "Local Network Permission",
                status: .fail,
                detail: "Denied by iOS (kDNSServiceErr_PolicyDenied). Enable Local Network for RemoteTV in iOS Settings."
            ))
        case .ready, .browsing:
            checks.append(DiagnosticCheckResult(
                id: "local_network",
                title: "Local Network Discovery",
                status: .pass,
                detail: "Bonjour browsing active (_remotetv._tcp); found \(discoveredHubs.count) hub(s)."
            ))
        case .failed(let msg):
            checks.append(DiagnosticCheckResult(
                id: "local_network",
                title: "Local Network Discovery",
                status: .warn,
                detail: msg
            ))
        case .idle:
            checks.append(DiagnosticCheckResult(
                id: "local_network",
                title: "Local Network Discovery",
                status: .warn,
                detail: "Discovery idle. Tap Re-scan to verify local network access."
            ))
        }

        if settings.demoModeEnabled {
            checks.append(DiagnosticCheckResult(
                id: "demo",
                title: "Demo Mode Active",
                status: .pass,
                detail: "Connected to the in-app simulated Samsung TV. Switch off Demo Mode in Settings to use a real hub."
            ))
            diagnosticChecks = checks
            return
        }

        // 2. Hub HTTPS health + TLS pin
        guard let endpoint = settings.endpoint else {
            checks.append(DiagnosticCheckResult(
                id: "hub_config",
                title: "Hub Pairing",
                status: .fail,
                detail: "No hub configured. Pair this phone with your hub first."
            ))
            diagnosticChecks = checks
            return
        }

        let pinPolicy: TLSPinPolicy
        if !endpoint.useTLS {
            pinPolicy = .systemDefault
        } else if let pin = endpoint.certSha256Pin, !pin.isEmpty {
            pinPolicy = .pinned(certSha256: pin)
        } else {
            pinPolicy = .trustOnFirstUse
        }

        let http = HubHTTPClient(pinPolicy: pinPolicy)
        do {
            let health = try await http.health(endpoint: endpoint)
            checks.append(DiagnosticCheckResult(
                id: "hub_health",
                title: "Hub Reachable (\(endpoint.host):\(endpoint.port))",
                status: .pass,
                detail: "Hub \(health.hubId) v\(health.version) responded cleanly."
            ))
            if endpoint.useTLS {
                let pinDetail = endpoint.certSha256Pin != nil
                    ? "Leaf certificate SHA-256 matched paired pin."
                    : "TLS connected (unpinned dev mode)."
                checks.append(DiagnosticCheckResult(
                    id: "tls_pin",
                    title: "TLS Certificate Pin",
                    status: endpoint.certSha256Pin != nil ? .pass : .warn,
                    detail: pinDetail
                ))
            } else {
                checks.append(DiagnosticCheckResult(
                    id: "tls_pin",
                    title: "Transport Security",
                    status: .warn,
                    detail: "Plain HTTP/WS dev mode (--no-tls). Enable TLS for production use."
                ))
            }
        } catch HubClientError.pinMismatch(let expected, let actual) {
            checks.append(DiagnosticCheckResult(
                id: "tls_pin",
                title: "TLS Certificate Pin Mismatch",
                status: .fail,
                detail: "Expected \(expected.prefix(12))… but hub presented \(actual.prefix(12))…. Re-pair if the hub was reset."
            ))
        } catch {
            checks.append(DiagnosticCheckResult(
                id: "hub_health",
                title: "Hub Unreachable",
                status: .fail,
                detail: "\(error.localizedDescription). Your Samsung remote still works normally."
            ))
        }

        // 3. WebSocket live session
        switch connectionState {
        case .connected(let hubId, let version, _):
            let rttText = lastRoundTripMs.map { " (RTT \($0) ms)" } ?? ""
            checks.append(DiagnosticCheckResult(
                id: "ws_session",
                title: "Live WebSocket Session",
                status: .pass,
                detail: "Authenticated to \(hubId) v\(version)\(rttText)."
            ))
        case .reconnecting(let attempt, let reason):
            checks.append(DiagnosticCheckResult(
                id: "ws_session",
                title: "Live WebSocket Session",
                status: .warn,
                detail: "Reconnecting (attempt \(attempt)): \(reason)"
            ))
        case .connecting:
            checks.append(DiagnosticCheckResult(
                id: "ws_session",
                title: "Live WebSocket Session",
                status: .pending,
                detail: "Connecting to /v1/ws…"
            ))
        case .disconnected, .failed:
            checks.append(DiagnosticCheckResult(
                id: "ws_session",
                title: "Live WebSocket Session",
                status: .fail,
                detail: "Disconnected. Tap Reconnect or check hub status."
            ))
        }

        // 4. TV Channels reported by hub
        if let channels = tvState.channels, !channels.isEmpty {
            let unhealthy = channels.filter {
                let s = $0.value.state.lowercased()
                return s != "ok" && s != "up" && s != "connected" && s != "absent"
            }
            if unhealthy.isEmpty {
                let summary = channels.map { "\($0.key): \($0.value.state)" }.sorted().joined(separator: ", ")
                checks.append(DiagnosticCheckResult(
                    id: "tv_channels",
                    title: "TV Control Channels",
                    status: .pass,
                    detail: summary
                ))
            } else {
                let summary = unhealthy.map { "\($0.key): \($0.value.state)" }.sorted().joined(separator: ", ")
                checks.append(DiagnosticCheckResult(
                    id: "tv_channels",
                    title: "TV Control Channels",
                    status: .warn,
                    detail: "Degraded channels — \(summary). Ensure TV is on the same subnet and Power On With Mobile is enabled."
                ))
            }
        } else {
            checks.append(DiagnosticCheckResult(
                id: "tv_channels",
                title: "TV Control Channels",
                status: .warn,
                detail: "No channel telemetry received yet."
            ))
        }

        diagnosticChecks = checks
    }

    // MARK: - Inbound Session Event Handling

    private func handleSessionEvent(_ event: HubSessionEvent) {
        switch event {
        case .connectionStateChanged(let state):
            connectionState = state

        case .welcome(let welcome):
            hubVersion = welcome.hubVersion
            if let caps = welcome.caps {
                capabilities = caps
                if !caps.inputs.isEmpty {
                    inputs = caps.inputs
                }
            }
            if settings.role != welcome.role {
                settings.role = welcome.role
                settingsStore.save(settings)
            }

        case .roundTripUpdated(let rtt):
            lastRoundTripMs = rtt

        case .stateUpdate(let snapshot):
            tvState = snapshot
            if !isDraggingVolume, let vol = snapshot.volume?.value {
                optimisticVolume = Double(vol)
            }
            if !isPointerAvailable && padMode == .pointer {
                padMode = .swipe
            }

        case .cmdResult(let re, let result):
            let meta = re.flatMap { pendingRequestMetadata.removeValue(forKey: $0) }
            // Check if this was a `list_apps` response carrying apps array.
            if let appsJSON = result.data?["apps"], case .array(let items) = appsJSON {
                let parsed: [TVAppInfo] = items.compactMap { item in
                    guard case .object(let dict) = item,
                          let appId = dict["app_id"]?.stringValue,
                          let name = dict["name"]?.stringValue else {
                        return nil
                    }
                    return TVAppInfo(appId: appId, name: name)
                }
                if !parsed.isEmpty {
                    apps = CuratedAppCatalog.merge(hubApps: parsed)
                }
            }

            // Partial typing progress (plan 6.9: "typed 14 of 20").
            if let typed = result.typed, let total = result.of {
                if typed < total {
                    keyboardPartialReport = "Typed \(typed) of \(total) characters before stopping."
                } else {
                    keyboardPartialReport = nil
                }
            }

            if let meta, meta.label != "Refresh apps" {
                let summary = (result.detail?.isEmpty == false)
                    ? result.detail!
                    : "\(meta.label) (\(result.status.displayLabel))"
                appendOutcome(ActivityRecord(
                    understood: meta.label,
                    summary: summary,
                    status: result.status,
                    isToggleAction: meta.isToggle,
                    channel: result.channel,
                    cancelReason: result.reason
                ))
            }

        case .kbdState(_, let state):
            keyboardState = state
            if state.open {
                if let prefill = state.prefill, !prefill.isEmpty {
                    keyboardText = prefill
                }
                switch state.trigger {
                case .user, .flow:
                    showTVKeyboardPill = false
                    isKeyboardSheetPresented = true
                case .tv:
                    // Plan 3.3: do not steal focus when TV opens IME unless user enabled auto-open.
                    if settings.autoOpenKeyboardOnTVPrompt {
                        showTVKeyboardPill = false
                        isKeyboardSheetPresented = true
                    } else if !isKeyboardSheetPresented {
                        showTVKeyboardPill = true
                    }
                case .unknown, .none:
                    break
                }
            } else {
                showTVKeyboardPill = false
            }

        case .nlRoute(let route):
            if var current = activeUtterance, current.utt == route.utt {
                current.tier = route.tier
                current.understood = route.understood
                activeUtterance = current
            } else {
                var fresh = ActiveNLUtterance(utt: route.utt, originalText: route.understood, source: .typed)
                fresh.tier = route.tier
                fresh.understood = route.understood
                activeUtterance = fresh
            }

        case .nlEarly(let early):
            if var current = activeUtterance, current.utt == early.utt {
                current.earlyNotice = "Acted early: \(early.action) (\(early.status.displayLabel))"
                activeUtterance = current
            }

        case .nlPlan(let plan):
            if var current = activeUtterance, current.utt == plan.utt {
                current.planSteps = plan.steps
                activeUtterance = current
            }

        case .nlProgress(let progress):
            if var current = activeUtterance, current.utt == progress.utt {
                current.stepStatuses[progress.n] = progress.status
                activeUtterance = current
            }

        case .nlPrompt(let kind, _, let body):
            let prompt = ActiveNLPrompt(kind: kind, body: body)
            activePrompt = prompt
            schedulePromptExpiry(for: prompt)

        case .nlResult(_, let result):
            let inFlight = activeUtterance
            if inFlight?.utt == result.utt || result.utt == nil {
                activeUtterance = nil
            }
            if activePrompt?.body.utt == result.utt {
                activePrompt = nil
                promptExpiryTask?.cancel()
            }

            let understood = result.understood ?? inFlight?.understood ?? inFlight?.originalText ?? "Command"
            let summary = result.summaryText ?? "\(understood) — \(result.status.displayLabel)"
            let steps = result.steps ?? []
            let stoppedMidSequence = steps.count > 1 && (result.status == .failed || result.status == .cancelled)
            if stoppedMidSequence {
                sequenceMidMenuWarning = true
            }

            appendOutcome(ActivityRecord(
                requestText: inFlight?.originalText,
                understood: understood,
                summary: summary,
                status: result.status,
                tier: inFlight?.tier,
                channel: steps.last?.channel,
                steps: steps,
                undo: result.undo,
                cancelReason: result.reason,
                isWarningMidMenu: stoppedMidSequence
            ))

        case .hubError(let re, let err):
            let meta = re.flatMap { pendingRequestMetadata.removeValue(forKey: $0) }
            // Plan 8.2: E_EXPIRED is dropped silently for Tier 0 keys, shown for requests.
            if err.code == .expired && meta != nil && activeUtterance == nil {
                return
            }
            if activeUtterance != nil {
                activeUtterance = nil
            }
            let summary = err.msg.isEmpty ? err.code.userGuidance : "\(err.msg) — \(err.code.userGuidance)"
            appendOutcome(ActivityRecord(
                understood: meta?.label ?? err.code.rawValue,
                summary: summary,
                status: .failed
            ))
        }
    }

    private func schedulePromptExpiry(for prompt: ActiveNLPrompt) {
        promptExpiryTask?.cancel()
        let delaySeconds = max(0.5, prompt.expiresAt.timeIntervalSinceNow)
        promptExpiryTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(delaySeconds))
            guard !Task.isCancelled else { return }
            self?.expirePromptIfStillActive(promptId: prompt.id)
        }
    }

    private func expirePromptIfStillActive(promptId: String) {
        guard let current = activePrompt, current.id == promptId else { return }
        activePrompt = nil
        appendOutcome(ActivityRecord(
            understood: current.body.text,
            summary: "Prompt expired and request was cancelled.",
            status: .cancelled,
            cancelReason: .promptTimeout
        ))
    }

    private func applyOptimisticKey(_ key: LogicalKey) {
        switch key {
        case .volumeUp:
            if let v = tvState.volume?.value {
                let next = min(100, v + 1)
                tvState.volume = StateField(value: next, source: "optimistic", ageMs: 0)
                optimisticVolume = Double(next)
            }
            if tvState.mute?.value == true {
                tvState.mute = StateField(value: false, source: "optimistic", ageMs: 0)
            }
        case .volumeDown:
            if let v = tvState.volume?.value {
                let next = max(0, v - 1)
                tvState.volume = StateField(value: next, source: "optimistic", ageMs: 0)
                optimisticVolume = Double(next)
            }
        case .mute:
            if let muted = tvState.mute?.value {
                tvState.mute = StateField(value: !muted, source: "optimistic", ageMs: 0)
            }
        default:
            break
        }
    }

    private func appendOutcome(_ record: ActivityRecord) {
        latestOutcome = record
        activityFeed.insert(record, at: 0)
        if activityFeed.count > 100 {
            activityFeed.removeLast(activityFeed.count - 100)
        }
    }

    private func recordTransportFailure(action: String, error: Error) {
        appendOutcome(ActivityRecord(
            understood: action,
            summary: error.localizedDescription,
            status: .failed
        ))
    }

    private func requireSession() throws -> HubSessionProtocol {
        guard let activeSession else {
            throw HubClientError.notConnected
        }
        return activeSession
    }
}
