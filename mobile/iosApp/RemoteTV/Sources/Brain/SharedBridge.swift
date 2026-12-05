@preconcurrency import Shared
import Foundation
import RemoteTVCore

// The only file (with AppleFoundationModel.swift) that touches Kotlin types from the KMP framework.
// Everything crossing it becomes a Swift value type (BrainModels.swift).

// MARK: - Kotlin → Swift conversion

extension LinkStatus {
    init(_ s: LinkState) {
        switch s {
        case .connected: self = .connected
        case .connecting: self = .connecting
        case .needsPairing: self = .needsPairing
        case .unreachable: self = .unreachable
        case .denied: self = .denied
        default: self = .absent
        }
    }
}

extension OutcomeStatus {
    init(_ s: Status) {
        self = OutcomeStatus(rawValue: s.wire) ?? .failed
    }
}

extension TVSnapshotModel {
    init(_ s: TvSnapshot) {
        self.init(power: s.power, powerEvidence: s.powerEvidence, volume: s.volume?.intValue,
                  muted: s.muted?.boolValue, app: s.app, input: s.input,
                  absoluteVolume: s.volumeMode == "absolute", tv: LinkStatus(s.tv), gadget: LinkStatus(s.gadget),
                  running: s.running)
    }
}

extension PromptModel {
    init(_ p: BrainPrompt) { self.init(id: p.id, question: p.question, options: p.options) }
}

extension OutcomeModel {
    init(_ o: Outcome) {
        self.init(id: o.id, source: o.source, input: o.input, status: OutcomeStatus(o.status), channel: o.channel,
                  detail: o.detail, tier: o.tier,
                  steps: o.steps.map { StepModel(n: Int($0.n), tool: $0.tool, argsJSON: String(describing: $0.args),
                                                 status: OutcomeStatus($0.status), channel: $0.channel, detail: $0.detail) },
                  prompt: o.prompt.map(PromptModel.init), dataJSON: String(describing: o.data),
                  elapsedMs: Int(o.elapsedMs), understood: o.understood, undoable: o.undoable)
    }
}

extension CapsModel {
    init(_ c: BrainCaps) {
        self.init(keys: c.keys, tools: c.tools, textMethods: c.textMethods, pointer: c.pointer,
                  gadget: c.gadget.mapValues { $0.boolValue }, models: c.models)
    }
}

extension PairOutcome {
    init(_ r: PairResult) { self.init(ok: r.ok, state: LinkStatus(r.state), message: r.message, pinSHA256: r.pinSha256) }
}

// MARK: - Config

/// Builds `BrainConfig`. Kotlin/Native exports no default arguments, so every field is passed here;
/// when shared-core adds a field, this is the one place to update (see docs/impl2/NOTES.md, ios).
enum BrainConfigFactory {
    static func make(_ s: BrainSettings) -> BrainConfig {
        BrainConfig(
            tvHost: s.tvHost, tvMac: s.tvMac, tvName: s.tvName,
            tvRestPort: Int32(s.restPort), tvWsPort: Int32(s.wsPort), tvUpnpPort: Int32(s.upnpPort), tvTls: s.tvTls,
            gadgetHost: s.gadgetHost, gadgetPort: Int32(s.gadgetPort), gadgetTls: true,
            gadgetPinSha256: s.gadgetPinSHA256,
            audioOutput: s.audioOutput,
            inputs: s.inputs.map { InputPort(port: $0.port, label: $0.label) },
            planDeadlineMs: 8000, statePollMs: 5000, landing: s.landing,
            keyIntervalMs: 150, wakeTimeoutMs: 10_000, uiReadyMs: 5_000)
    }
}

// MARK: - Secure storage for the brain

/// `KeyValueStore` on the keychain. TV tokens go in the group shared with the Control Center
/// extension (readable after first unlock, or only while unlocked under "Require unlock");
/// everything else stays app-private (plan 7.3, 9.4).
final class KeychainKeyValueStore: NSObject, KeyValueStore, @unchecked Sendable {
    private let secrets: SecretStore
    private let requireUnlock: @Sendable () -> Bool

    init(secrets: SecretStore, requireUnlock: @escaping @Sendable () -> Bool) {
        self.secrets = secrets
        self.requireUnlock = requireUnlock
    }

    func get(key: String) -> String? { secrets.get(key) }

    func put(key: String, value: String?) {
        secrets.put(key, value, access: SecretKeys.access(for: key, requireUnlock: requireUnlock()))
    }
}

// MARK: - Calling the brain

/// Wraps a Kotlin callback so it can be carried across concurrency domains. Kotlin objects are
/// immutable data classes or thread-safe brain entry points, which is why this is sound here.
struct UncheckedBox<T>: @unchecked Sendable { let value: T }

/// Thin async layer over `RemoteBrain`. Each method calls the completion-handler form of the
/// exported suspend function from the main actor and converts the result before it leaves.
@MainActor
final class BrainHandle {
    let brain: RemoteBrain
    private var watchers: [any Closeable] = []

    init(settings: BrainSettings, store: KeychainKeyValueStore, models: [any LocalModel]) {
        brain = RemoteBrain(config: BrainConfigFactory.make(settings), store: store, models: models)
    }

    private func outcome(_ input: String, _ call: (@escaping (Outcome?, (any Error)?) -> Void) -> Void) async -> OutcomeModel {
        await withCheckedContinuation { (cont: CheckedContinuation<OutcomeModel, Never>) in
            call { o, e in
                if let o { cont.resume(returning: OutcomeModel(o)) }
                else { cont.resume(returning: .local(input, status: .failed, detail: e?.localizedDescription ?? "No result")) }
            }
        }
    }

    func start() async {
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            brain.start { _ in cont.resume() }
        }
    }

    func stop() async {
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            brain.stop { _ in cont.resume() }
        }
    }

    func configure(_ settings: BrainSettings) {
        brain.configure(update: BrainConfigFactory.make(settings))
    }

    func pairTV() async -> PairOutcome {
        await withCheckedContinuation { (cont: CheckedContinuation<PairOutcome, Never>) in
            brain.pairTv { r, e in
                cont.resume(returning: r.map(PairOutcome.init)
                    ?? PairOutcome(ok: false, state: .unreachable, message: e?.localizedDescription ?? "Pairing failed"))
            }
        }
    }

    func pairGadget(host: String, port: Int, pin: String?) async -> PairOutcome {
        await withCheckedContinuation { (cont: CheckedContinuation<PairOutcome, Never>) in
            brain.pairGadget(host: host, port: Int32(port), pinSha256: pin) { r, e in
                cont.resume(returning: r.map(PairOutcome.init)
                    ?? PairOutcome(ok: false, state: .unreachable, message: e?.localizedDescription ?? "Gadget pairing failed"))
            }
        }
    }

    func key(_ key: String) async -> OutcomeModel {
        await outcome(key) { brain.key(key: key, completionHandler: $0) }
    }

    func keyDown(_ key: String, holdId: String) async -> OutcomeModel {
        await outcome(key) { brain.keyDown(key: key, holdId: holdId, completionHandler: $0) }
    }

    func keyHold(_ holdId: String) { brain.keyHold(holdId: holdId) }

    func keyUp(_ holdId: String) async -> OutcomeModel {
        await outcome("release") { brain.keyUp(holdId: holdId, completionHandler: $0) }
    }

    func pointer(dx: Int, dy: Int, click: Bool) async -> OutcomeModel {
        await outcome("pointer") { brain.pointer(dx: Int32(dx), dy: Int32(dy), click: click, completionHandler: $0) }
    }

    func tool(_ name: String, args: JSONValue) async -> OutcomeModel {
        await outcome(name) { brain.toolJson(name: name, argsJson: args.jsonString, completionHandler: $0) }
    }

    func text(_ text: String, submit: Bool) async -> OutcomeModel {
        await outcome("keyboard") { brain.text(text: text, submit: submit, completionHandler: $0) }
    }

    func request(_ utterance: String) async -> OutcomeModel {
        await outcome(utterance) { brain.request(utterance: utterance, completionHandler: $0) }
    }

    func answer(promptId: String, option: String) async -> OutcomeModel {
        await outcome(option) { brain.answer(promptId: promptId, option: option, completionHandler: $0) }
    }

    func cancel() { brain.cancel() }

    func apps() async -> [AppItem] {
        await withCheckedContinuation { (cont: CheckedContinuation<[AppItem], Never>) in
            brain.apps { list, _ in
                cont.resume(returning: (list ?? []).map { AppItem(appId: $0.appId, name: $0.name) })
            }
        }
    }

    var capabilities: CapsModel {
        (brain.capabilities.value as? BrainCaps).map(CapsModel.init) ?? CapsModel()
    }

    /// Callbacks fire on the brain's background dispatcher (SHARED_API.md section 1, Threading):
    /// convert first, then hop to the main actor.
    func watch(state: @escaping @MainActor (TVSnapshotModel) -> Void,
               outcomes: @escaping @MainActor (OutcomeModel) -> Void,
               prompts: @escaping @MainActor (PromptModel) -> Void,
               caps: @escaping @MainActor (CapsModel) -> Void) {
        let s = UncheckedBox(value: state), o = UncheckedBox(value: outcomes), p = UncheckedBox(value: prompts)
        let c = UncheckedBox(value: caps)
        watchers.append(brain.watchCapabilities { cap in
            let m = CapsModel(cap)
            Task { @MainActor in c.value(m) }
        })
        watchers.append(brain.watchState { snap in
            let m = TVSnapshotModel(snap)
            Task { @MainActor in s.value(m) }
        })
        watchers.append(brain.watchOutcomes { out in
            let m = OutcomeModel(out)
            Task { @MainActor in o.value(m) }
        })
        watchers.append(brain.watchPrompts { pr in
            let m = PromptModel(pr)
            Task { @MainActor in p.value(m) }
        })
    }

    func unwatch() {
        watchers.forEach { $0.close() }
        watchers.removeAll()
    }
}
