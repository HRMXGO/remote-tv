import Foundation
import Observation
import RemoteTVCore
#if canImport(WidgetKit)
import WidgetKit
#endif

/// The app's single source of truth: owns the KMP brain, mirrors its state for SwiftUI, keeps
/// settings, and keeps the Control Center extension's shared settings in step.
@MainActor
@Observable
final class BrainController {
    private(set) var settings: BrainSettings
    private(set) var snapshot: TVSnapshotModel = .unknown
    private(set) var caps = CapsModel()
    private(set) var feed: [OutcomeModel] = []
    private(set) var lastOutcome: OutcomeModel?
    var pendingPrompt: PromptModel?
    private(set) var apps: [AppItem] = []
    private(set) var isBusy = false
    private(set) var started = false

    private let secrets: SecretStore
    private var handle: BrainHandle?
    private var holdTimers: [String: Task<Void, Never>] = [:]
    static let feedLimit = 100

    init(secrets: SecretStore = KeychainSecretStore()) {
        self.secrets = secrets
        self.settings = BrainSettings.load()
    }

    // MARK: Lifecycle

    func startIfConfigured() async {
        guard !started, settings.tvHost != nil else { return }
        await start()
    }

    func start() async {
        if handle == nil {
            // Kotlin calls the store and the model on its own threads: they read thread-safe flags.
            SettingsFlags.shared.apply(settings)
            let store = KeychainKeyValueStore(secrets: secrets, requireUnlock: { SettingsFlags.shared.requireUnlock })
            let fm = AppleFoundationModel(enabled: { SettingsFlags.shared.aiEnabled })
            let h = BrainHandle(settings: settings, store: store, models: [fm])
            h.watch(state: { [weak self] in self?.snapshot = $0 },
                    outcomes: { [weak self] in self?.record($0) },
                    prompts: { [weak self] in self?.pendingPrompt = $0 },
                    caps: { [weak self] in self?.caps = $0 })
            handle = h
        }
        started = true
        await handle?.start()
        refreshCaps()
        syncExtensionSettings()
        await loadApps()
    }

    func stop() async {
        releaseAllHolds()
        await handle?.stop()
        started = false
    }

    func sceneBecameInactive() {
        // The app sends `up` on backgrounding (plan 4.8).
        releaseAllHolds()
    }

    private func refreshCaps() {
        if let h = handle { caps = h.capabilities }
    }

    // MARK: Settings

    func update(_ change: (inout BrainSettings) -> Void) {
        var s = settings
        change(&s)
        guard s != settings else { return }
        let unlockChanged = s.requireUnlockForControls != settings.requireUnlockForControls
        settings = s
        s.save()
        SettingsFlags.shared.apply(s)
        handle?.configure(s)
        syncExtensionSettings()
        if unlockChanged { restoreTokenAccessibility() }
    }

    /// Non-secret settings for the Control Center extension (App Group).
    private func syncExtensionSettings() {
        SharedTVSettings(tvHost: settings.tvHost, tvWsPort: settings.wsPort, tvTls: settings.tvTls,
                         tvClientName: settings.tvName,
                         unlockPolicy: settings.requireUnlockForControls ? "require_unlock" : "always_allowed").save()
    }

    /// "Require unlock" is enforced by the keychain (plan 7.3): re-store the TV token and pin with the
    /// matching accessibility, then ask the system to rebuild the controls.
    private func restoreTokenAccessibility() {
        guard let host = settings.tvHost else { return }
        for key in [SecretKeys.tvToken(host: host), SecretKeys.tvCertPin(host: host)] {
            if let v = secrets.get(key) {
                secrets.put(key, v, access: SecretKeys.access(for: key, requireUnlock: settings.requireUnlockForControls))
            }
        }
        #if os(iOS)
        ControlCenter.shared.reloadAllControls()
        #endif
    }

    // MARK: Pairing

    func setTV(host: String, mac: String?, name: String?) {
        update {
            $0.tvHost = host
            if let mac { $0.tvMac = mac }
            _ = name
        }
    }

    /// Asks the TV for permission (one Allow prompt per phone, addendum 01 section 4).
    func pairTV() async -> PairOutcome {
        if handle == nil || !started { await start() }
        guard let h = handle else { return PairOutcome(ok: false, state: .absent, message: "Brain not running") }
        isBusy = true
        defer { isBusy = false }
        let r = await h.pairTV()
        if r.ok { await primeQuickPath() }
        return r
    }

    /// Connects once the way the Control Center extension will (token + TLS), records the TV's
    /// certificate pin for it, and proves the locked-phone path works. Sends no key.
    func primeQuickPath() async {
        guard let host = settings.tvHost, settings.tvTls else { return }
        let token = secrets.get(SecretKeys.tvToken(host: host))
        let remote = SamsungQuickRemote(endpoint: TVEndpoint(host: host, port: settings.wsPort, tls: true,
                                                             clientName: settings.tvName),
                                        token: token, pinnedCertSHA256: secrets.get(SecretKeys.tvCertPin(host: host)))
        if let r = try? await remote.send(keys: []), let fp = r.certSHA256 {
            secrets.put(SecretKeys.tvCertPin(host: host), fp,
                        access: SecretKeys.access(for: SecretKeys.tvCertPin(host: host),
                                                  requireUnlock: settings.requireUnlockForControls))
        }
    }

    func pairGadget(host: String, port: Int, pin: String, clientKey: GadgetClientKey? = nil) async -> PairOutcome {
        if let k = clientKey {
            // Read by the core for `hello` auth (kid + HMAC) once it supports it (docs/impl2/NOTES.md, ios).
            secrets.put(SecretKeys.gadgetKid(host: host), k.kid, access: .privateWhenUnlocked)
            secrets.put(SecretKeys.gadgetKey(host: host), k.key, access: .privateWhenUnlocked)
        }
        update {
            $0.gadgetHost = host
            $0.gadgetPort = port
            $0.gadgetPinSHA256 = pin
        }
        if handle == nil || !started { await start() }
        guard let h = handle else { return PairOutcome(ok: false, state: .absent, message: "Brain not running") }
        isBusy = true
        defer { isBusy = false }
        let r = await h.pairGadget(host: host, port: port, pin: pin)
        refreshCaps()
        return r
    }

    func forgetGadget() {
        if let host = settings.gadgetHost {
            for k in [SecretKeys.gadgetKid(host: host), SecretKeys.gadgetKey(host: host), SecretKeys.gadgetPin(host: host)] {
                secrets.put(k, nil, access: .privateWhenUnlocked)
            }
        }
        update {
            $0.gadgetHost = nil
            $0.gadgetPinSHA256 = nil
        }
    }

    // MARK: Commands

    private func record(_ o: OutcomeModel) {
        if let i = feed.firstIndex(where: { $0.id == o.id }) { feed[i] = o } else { feed.insert(o, at: 0) }
        if feed.count > Self.feedLimit { feed.removeLast(feed.count - Self.feedLimit) }
        if o.source == "nl" || o.source == "tool" || o.source == "text" { lastOutcome = o }
        // A prompt arrives on watchPrompts while request() stays suspended (SHARED_API.md v1.1,
        // "Confirmation flow"); answer() returns the same final Outcome, deduplicated by id above.
    }

    @discardableResult
    func press(_ key: String) async -> OutcomeModel? {
        guard let h = handle else { return nil }
        let o = await h.key(key)
        record(o)
        return o
    }

    /// Press-and-hold (plan 4.8): `keyDown`, a refresh every 100 ms while the finger is down, `keyUp`.
    func holdBegan(_ key: String) -> String {
        let holdId = UUID().uuidString
        guard let h = handle else { return holdId }
        Task { record(await h.keyDown(key, holdId: holdId)) }
        holdTimers[holdId] = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 100_000_000)
                guard !Task.isCancelled else { break }
                self?.handle?.keyHold(holdId)
            }
        }
        return holdId
    }

    func holdEnded(_ holdId: String) {
        holdTimers.removeValue(forKey: holdId)?.cancel()
        guard let h = handle else { return }
        Task { record(await h.keyUp(holdId)) }
    }

    private func releaseAllHolds() {
        for id in Array(holdTimers.keys) { holdEnded(id) }
    }

    func pointer(dx: Int, dy: Int, click: Bool = false) {
        guard let h = handle else { return }
        Task { _ = await h.pointer(dx: dx, dy: dy, click: click) }
    }

    @discardableResult
    func tool(_ name: String, _ args: [String: JSONValue] = [:]) async -> OutcomeModel? {
        guard let h = handle else { return nil }
        isBusy = true
        defer { isBusy = false }
        let o = await h.tool(name, args: .object(args))
        record(o)
        return o
    }

    func setVolume(_ level: Int) async { await tool("set_volume", ["level": .int(max(0, min(100, level)))]) }
    func launch(_ app: AppItem) async { await tool("launch_app", ["app": .string(app.appId), "content": .null]) }
    func switchInput(_ input: InputItem) async { await tool("switch_input", ["source": .string(input.port)]) }
    func setPower(on: Bool) async { await tool("power", ["state": .string(on ? "on" : "off")]) }

    func typeText(_ text: String, submit: Bool) async {
        guard let h = handle else { return }
        let o = await h.text(text, submit: submit)
        record(o)
    }

    /// Natural language, typed or spoken: Tier 1 → Apple FM → validation → risk → dispatch (inside the brain).
    /// If the brain asks for confirmation, this stays suspended until `answer` (or a 30 s timeout).
    @discardableResult
    func send(_ utterance: String) async -> OutcomeModel? {
        let text = utterance.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, let h = handle else { return nil }
        isBusy = true
        defer { isBusy = false }
        let o = await h.request(text)
        record(o)
        pendingPrompt = nil   // the request finished (answered, or the 30 s prompt timeout cancelled it)
        return o
    }

    func answer(_ prompt: PromptModel, option: String) async {
        pendingPrompt = nil
        guard let h = handle else { return }
        isBusy = true
        defer { isBusy = false }
        record(await h.answer(promptId: prompt.id, option: option))
    }

    func undoLast() async { await send("undo") }

    func cancelRunning() { handle?.cancel() }

    func loadApps() async {
        guard let h = handle else { return }
        let list = await h.apps()
        if !list.isEmpty { apps = list }
    }
}

/// Settings the brain's callbacks read from Kotlin threads.
final class SettingsFlags: @unchecked Sendable {
    static let shared = SettingsFlags()
    private let lock = NSLock()
    private var _ai = true
    private var _unlock = false
    var aiEnabled: Bool { lock.withLock { _ai } }
    var requireUnlock: Bool { lock.withLock { _unlock } }
    func apply(_ s: BrainSettings) {
        lock.withLock {
            _ai = s.useAppleIntelligence
            _unlock = s.requireUnlockForControls
        }
    }
}
