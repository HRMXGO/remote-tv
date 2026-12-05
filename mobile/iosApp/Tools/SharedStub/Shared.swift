// TYPECHECK STUB ONLY — never linked into the app.
//
// A Swift mirror of how Kotlin/Native 2.x exports `mobile/shared` (package app.remotetv.shared,
// framework `Shared`) to Swift, per docs/impl2/SHARED_API.md and the Kotlin sources. It lets
// `Tools/typecheck.sh` typecheck the app with Command Line Tools while Xcode is not installed.
// Export conventions mirrored:
//  - suspend fun → ObjC method with `completionHandler: (T?, Error?) -> Void` (Unit: `(Error?) -> Void`);
//    Swift also gets an `async throws` variant of the same method.
//  - Int → Int32, Long → Int64, Int? → KotlinInt?, Boolean? → KotlinBoolean?, Map<String,Boolean> → [String: KotlinBoolean]
//  - enum class entries → static properties in lowerCamelCase (`LinkState.needsPairing`)
//  - a property named `description` → `description_`
//  - no default arguments: every constructor parameter must be passed
//  - kotlinx JsonObject → `Kotlinx_serialization_jsonJsonObject` (toString via `description`)
// Keep it in step with SHARED_API.md; if it drifts, the real build in Xcode is the judge.
import Foundation

open class KotlinBase: NSObject {}

public final class KotlinBoolean: NSObject {
    public let boolValue: Bool
    public init(bool: Bool) { boolValue = bool }
}

public final class KotlinInt: NSObject {
    public let int32Value: Int32
    public var intValue: Int { Int(int32Value) }
    public init(int: Int32) { int32Value = int }
}

open class KotlinEnum: KotlinBase {
    public let name: String
    public let ordinal: Int32
    init(name: String, ordinal: Int32) { self.name = name; self.ordinal = ordinal }
}

public final class Kotlinx_serialization_jsonJsonObject: KotlinBase {
    public override var description: String { "{}" }
}

public protocol Kotlinx_coroutines_coreStateFlow {
    var value: Any? { get }
}

public protocol Closeable {
    func close()
}

public protocol KeyValueStore {
    func get(key: String) -> String?
    func put(key: String, value: String?)
}

public final class MemoryStore: KotlinBase, KeyValueStore {
    public override init() {}
    public func get(key: String) -> String? { nil }
    public func put(key: String, value: String?) {}
}

public final class Status: KotlinEnum {
    public static let verified = Status(name: "VERIFIED", ordinal: 0, wire: "verified")
    public static let sentUnverified = Status(name: "SENT_UNVERIFIED", ordinal: 1, wire: "sent_unverified")
    public static let failed = Status(name: "FAILED", ordinal: 2, wire: "failed")
    public static let unsupported = Status(name: "UNSUPPORTED", ordinal: 3, wire: "unsupported")
    public static let needsConfirmation = Status(name: "NEEDS_CONFIRMATION", ordinal: 4, wire: "needs_confirmation")
    public static let cancelled = Status(name: "CANCELLED", ordinal: 5, wire: "cancelled")
    public let wire: String
    init(name: String, ordinal: Int32, wire: String) { self.wire = wire; super.init(name: name, ordinal: ordinal) }
}

public final class LinkState: KotlinEnum {
    public static let absent = LinkState(name: "ABSENT", ordinal: 0)
    public static let connecting = LinkState(name: "CONNECTING", ordinal: 1)
    public static let needsPairing = LinkState(name: "NEEDS_PAIRING", ordinal: 2)
    public static let connected = LinkState(name: "CONNECTED", ordinal: 3)
    public static let unreachable = LinkState(name: "UNREACHABLE", ordinal: 4)
    public static let denied = LinkState(name: "DENIED", ordinal: 5)
}

public final class InputPort: KotlinBase {
    public let port: String
    public let label: String?
    public init(port: String, label: String?) { self.port = port; self.label = label }
}

public final class AppInfo: KotlinBase {
    public let appId: String
    public let name: String
    public init(appId: String, name: String) { self.appId = appId; self.name = name }
}

public final class BrainConfig: KotlinBase {
    public let tvHost: String?
    public let tvMac: String?
    public let tvName: String
    public let tvRestPort: Int32
    public let tvWsPort: Int32
    public let tvUpnpPort: Int32
    public let tvTls: Bool
    public let gadgetHost: String?
    public let gadgetPort: Int32
    public let gadgetTls: Bool
    public let gadgetPinSha256: String?
    public let audioOutput: String
    public let inputs: [InputPort]
    public let planDeadlineMs: Int64
    public let statePollMs: Int64
    public let landing: String
    public let keyIntervalMs: Int64
    public let wakeTimeoutMs: Int64
    public let uiReadyMs: Int64
    public init(tvHost: String?, tvMac: String?, tvName: String, tvRestPort: Int32, tvWsPort: Int32, tvUpnpPort: Int32,
                tvTls: Bool, gadgetHost: String?, gadgetPort: Int32, gadgetTls: Bool, gadgetPinSha256: String?,
                audioOutput: String, inputs: [InputPort], planDeadlineMs: Int64, statePollMs: Int64, landing: String,
                keyIntervalMs: Int64, wakeTimeoutMs: Int64, uiReadyMs: Int64) {
        self.tvHost = tvHost; self.tvMac = tvMac; self.tvName = tvName; self.tvRestPort = tvRestPort
        self.tvWsPort = tvWsPort; self.tvUpnpPort = tvUpnpPort; self.tvTls = tvTls; self.gadgetHost = gadgetHost
        self.gadgetPort = gadgetPort; self.gadgetTls = gadgetTls; self.gadgetPinSha256 = gadgetPinSha256
        self.audioOutput = audioOutput; self.inputs = inputs; self.planDeadlineMs = planDeadlineMs
        self.statePollMs = statePollMs; self.landing = landing; self.keyIntervalMs = keyIntervalMs
        self.wakeTimeoutMs = wakeTimeoutMs; self.uiReadyMs = uiReadyMs
    }
}

public final class BrainPrompt: KotlinBase {
    public let id: String
    public let question: String
    public let options: [String]
    public init(id: String, question: String, options: [String]) { self.id = id; self.question = question; self.options = options }
}

public final class StepOutcome: KotlinBase {
    public let n: Int32
    public let tool: String
    public let args: Kotlinx_serialization_jsonJsonObject
    public let status: Status
    public let channel: String?
    public let detail: String
    init(n: Int32, tool: String, status: Status) {
        self.n = n; self.tool = tool; self.args = .init(); self.status = status; self.channel = nil; self.detail = ""
    }
}

public final class Outcome: KotlinBase {
    public let id: String
    public let source: String
    public let input: String
    public let status: Status
    public let channel: String?
    public let detail: String
    public let tier: String?
    public let steps: [StepOutcome]
    public let prompt: BrainPrompt?
    public let data: Kotlinx_serialization_jsonJsonObject
    public let elapsedMs: Int64
    public let understood: String?
    public let undoable: Bool
    init(id: String) {
        self.id = id; source = "key"; input = ""; status = .verified; channel = nil; detail = ""; tier = nil
        steps = []; prompt = nil; data = .init(); elapsedMs = 0; understood = nil; undoable = false
    }
}

public final class TvSnapshot: KotlinBase {
    public let power: String?
    public let powerEvidence: String?
    public let volume: KotlinInt?
    public let muted: KotlinBoolean?
    public let app: String?
    public let input: String?
    public let volumeMode: String
    public let tv: LinkState
    public let gadget: LinkState
    public let running: String?
    public override init() {
        power = nil; powerEvidence = nil; volume = nil; muted = nil; app = nil; input = nil
        volumeMode = "absolute"; tv = .absent; gadget = .absent; running = nil
    }
}

public final class BrainCaps: KotlinBase {
    public let keys: [String]
    public let tools: [String]
    public let textMethods: [String]
    public let pointer: Bool
    public let gadget: [String: KotlinBoolean]
    public let models: [String]
    public override init() { keys = []; tools = []; textMethods = []; pointer = false; gadget = [:]; models = [] }
}

public final class PairResult: KotlinBase {
    public let ok: Bool
    public let state: LinkState
    public let message: String
    public let pinSha256: String?
    public override init() { ok = false; state = .absent; message = ""; pinSha256 = nil }
}

public final class ToolSpec: KotlinBase {
    public let name: String
    public let description_: String
    public let parametersJson: String
    public init(name: String, description: String, parametersJson: String) {
        self.name = name; self.description_ = description; self.parametersJson = parametersJson
    }
}

public final class ModelRequest: KotlinBase {
    public let system: String
    public let user: String
    public let tools: [ToolSpec]
    public let toolsJson: String
    public let repairError: String?
    public let timeoutMs: Int64
    public init(system: String, user: String, tools: [ToolSpec], toolsJson: String, repairError: String?, timeoutMs: Int64) {
        self.system = system; self.user = user; self.tools = tools; self.toolsJson = toolsJson
        self.repairError = repairError; self.timeoutMs = timeoutMs
    }
}

public final class ModelToolCall: KotlinBase {
    public let name: String
    public let argsJson: String
    public init(name: String, argsJson: String) { self.name = name; self.argsJson = argsJson }
}

public final class ModelReply: KotlinBase {
    public let calls: [ModelToolCall]
    public let text: String
    public init(calls: [ModelToolCall], text: String) { self.calls = calls; self.text = text }
}

public protocol LocalModel {
    var name: String { get }
    func isAvailable(completionHandler: @escaping (KotlinBoolean?, (any Error)?) -> Void)
    func complete(request: ModelRequest, completionHandler: @escaping (ModelReply?, (any Error)?) -> Void)
}

public final class RemoteBrain: KotlinBase {
    public let capabilities: any Kotlinx_coroutines_coreStateFlow
    struct Flow: Kotlinx_coroutines_coreStateFlow { var value: Any? }

    public init(config: BrainConfig, store: any KeyValueStore, models: [any LocalModel]) {
        capabilities = Flow(value: BrainCaps())
    }

    public func start(completionHandler: @escaping ((any Error)?) -> Void) {}
    public func stop(completionHandler: @escaping ((any Error)?) -> Void) {}
    public func pairTv(completionHandler: @escaping (PairResult?, (any Error)?) -> Void) {}
    public func pairGadget(host: String, port: Int32, pinSha256: String?, completionHandler: @escaping (PairResult?, (any Error)?) -> Void) {}
    public func configure(update: BrainConfig) {}
    public func key(key: String, completionHandler: @escaping (Outcome?, (any Error)?) -> Void) {}
    public func keyDown(key: String, holdId: String, completionHandler: @escaping (Outcome?, (any Error)?) -> Void) {}
    public func keyHold(holdId: String) {}
    public func keyUp(holdId: String, completionHandler: @escaping (Outcome?, (any Error)?) -> Void) {}
    public func pointer(dx: Int32, dy: Int32, click: Bool, completionHandler: @escaping (Outcome?, (any Error)?) -> Void) {}
    public func toolJson(name: String, argsJson: String, completionHandler: @escaping (Outcome?, (any Error)?) -> Void) {}
    public func text(text: String, submit: Bool, completionHandler: @escaping (Outcome?, (any Error)?) -> Void) {}
    public func apps(completionHandler: @escaping ([AppInfo]?, (any Error)?) -> Void) {}
    public func request(utterance: String, completionHandler: @escaping (Outcome?, (any Error)?) -> Void) {}
    public func answer(promptId: String, option: String, completionHandler: @escaping (Outcome?, (any Error)?) -> Void) {}
    public func cancel() {}
    public func watchState(onChange: @escaping (TvSnapshot) -> Void) -> any Closeable { Handle() }
    public func watchOutcomes(onOutcome: @escaping (Outcome) -> Void) -> any Closeable { Handle() }
    public func watchPrompts(onPrompt: @escaping (BrainPrompt) -> Void) -> any Closeable { Handle() }
    public func watchCapabilities(onCaps: @escaping (BrainCaps) -> Void) -> any Closeable { Handle() }
    struct Handle: Closeable { func close() {} }
}

// MARK: - PROPOSED (docs/impl2/NOTES.md, ios → shared-core): socket factory hook. Only compiled
// into the app with -D RTV_SWIFT_SOCKETS once shared-core ships it.

public final class KotlinByteArray: KotlinBase {
    private var storage: [Int8]
    public init(size: Int32) { storage = Array(repeating: 0, count: Int(size)) }
    public var size: Int32 { Int32(storage.count) }
    public func get(index: Int32) -> Int8 { storage[Int(index)] }
    public func set(index: Int32, value: Int8) { storage[Int(index)] = value }
}

public protocol RawSocket {
    var peerPinSha256: String? { get }
    func read(buf: KotlinByteArray, completionHandler: @escaping (KotlinInt?, (any Error)?) -> Void)
    func write(bytes: KotlinByteArray, completionHandler: @escaping ((any Error)?) -> Void)
    func close()
}

public protocol RawSocketFactory {
    func open(host: String, port: Int32, tls: Bool, pinSha256: String?, timeoutMs: Int64,
              completionHandler: @escaping ((any RawSocket)?, (any Error)?) -> Void)
}

public final class RawSockets: KotlinBase {
    public static let shared = RawSockets()
    public var factory: (any RawSocketFactory)?
}
