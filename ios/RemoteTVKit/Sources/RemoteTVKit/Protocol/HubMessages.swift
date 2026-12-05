import Foundation

/// Wire-level WebSocket envelope per Hub API plan 8.2.
///
/// Example:
/// `{"v":1,"t":"cmd.key","id":"01JE...","sent_hub_ms":1796400000123,"ttl_ms":1500,"body":{...}}`
public struct HubEnvelope<Body: Codable & Sendable>: Codable, Sendable {
    public var v: Int
    public var t: String
    public var id: String?
    public var re: String?
    public var sentHubMs: Int64?
    public var ttlMs: Int?
    public var body: Body

    enum CodingKeys: String, CodingKey {
        case v
        case t
        case id
        case re
        case sentHubMs = "sent_hub_ms"
        case ttlMs = "ttl_ms"
        case body
    }

    public init(
        v: Int = HubProtocolVersion.current,
        t: String,
        id: String? = nil,
        re: String? = nil,
        sentHubMs: Int64? = nil,
        ttlMs: Int? = nil,
        body: Body
    ) {
        self.v = v
        self.t = t
        self.id = id
        self.re = re
        self.sentHubMs = sentHubMs
        self.ttlMs = ttlMs
        self.body = body
    }
}

/// Protocol version constants (plan 8.6).
public enum HubProtocolVersion {
    public static let current: Int = 1
    public static let supported: [Int] = [1]
    public static let maxFrameBytes: Int = 65_536
    public static let defaultKeyTTLMs: Int = 1_500
    public static let defaultToolTTLMs: Int = 5_000
}

/// Empty JSON object `{}` for messages with no body fields (`ping`, `tv.prewarm`, `kbd.open`, `kbd.close`).
public struct EmptyBody: Codable, Sendable, Equatable {
    public init() {}
}

// MARK: - Session & Sync

public struct SessionHelloBody: Codable, Sendable, Equatable {
    public var proto: [Int]
    public var appVersion: String
    public var deviceName: String
    public var locale: String
    public var credential: String?

    enum CodingKeys: String, CodingKey {
        case proto
        case appVersion = "app_version"
        case deviceName = "device_name"
        case locale
        case credential
    }

    public init(
        proto: [Int] = HubProtocolVersion.supported,
        appVersion: String,
        deviceName: String,
        locale: String = Locale.current.identifier,
        credential: String? = nil
    ) {
        self.proto = proto
        self.appVersion = appVersion
        self.deviceName = deviceName
        self.locale = locale
        self.credential = credential
    }
}

public struct SessionWelcomeBody: Codable, Sendable, Equatable {
    public var proto: Int
    public var hubId: String
    public var hubVersion: String
    public var tvId: String?
    public var role: DeviceRole
    public var deviceId: String?
    public var hubMs: Int64
    public var caps: HubCapabilities?

    enum CodingKeys: String, CodingKey {
        case proto
        case hubId = "hub_id"
        case hubVersion = "hub_version"
        case tvId = "tv_id"
        case role
        case deviceId = "device_id"
        case hubMs = "hub_ms"
        case caps
    }

    public init(
        proto: Int = 1,
        hubId: String,
        hubVersion: String,
        tvId: String? = nil,
        role: DeviceRole = .owner,
        deviceId: String? = nil,
        hubMs: Int64,
        caps: HubCapabilities? = nil
    ) {
        self.proto = proto
        self.hubId = hubId
        self.hubVersion = hubVersion
        self.tvId = tvId
        self.role = role
        self.deviceId = deviceId
        self.hubMs = hubMs
        self.caps = caps
    }
}

public struct PongBody: Codable, Sendable, Equatable {
    public var hubMs: Int64

    enum CodingKeys: String, CodingKey {
        case hubMs = "hub_ms"
    }

    public init(hubMs: Int64) {
        self.hubMs = hubMs
    }
}

// MARK: - Commands

public struct CmdKeyBody: Codable, Sendable, Equatable {
    public var key: String?
    public var action: KeyAction
    public var holdId: String?

    enum CodingKeys: String, CodingKey {
        case key
        case action
        case holdId = "hold_id"
    }

    public init(key: LogicalKey?, action: KeyAction = .tap, holdId: String? = nil) {
        self.key = key?.rawValue
        self.action = action
        self.holdId = holdId
    }

    public init(rawKey: String? = nil, action: KeyAction = .tap, holdId: String? = nil) {
        self.key = rawKey
        self.action = action
        self.holdId = holdId
    }
}

public struct KbdSetMethodBody: Codable, Sendable, Equatable {
    public var method: KeyboardMethod
    public var remember: Bool

    public init(method: KeyboardMethod, remember: Bool = false) {
        self.method = method
        self.remember = remember
    }
}

public struct CmdTextBody: Codable, Sendable, Equatable {
    public var kbdSession: String
    public var rev: Int
    public var text: String
    public var submit: Bool
    public var secret: Bool
    public var clearFirst: Bool

    enum CodingKeys: String, CodingKey {
        case kbdSession = "kbd_session"
        case rev
        case text
        case submit
        case secret
        case clearFirst = "clear_first"
    }

    public init(
        kbdSession: String,
        rev: Int,
        text: String,
        submit: Bool = false,
        secret: Bool = false,
        clearFirst: Bool = false
    ) {
        self.kbdSession = kbdSession
        self.rev = rev
        self.text = text
        self.submit = submit
        self.secret = secret
        self.clearFirst = clearFirst
    }
}

public struct CmdPointerBody: Codable, Sendable, Equatable {
    public var dx: Int?
    public var dy: Int?
    public var click: Bool?

    public init(dx: Int? = nil, dy: Int? = nil, click: Bool? = nil) {
        self.dx = dx
        self.dy = dy
        self.click = click
    }
}

public struct CmdToolBody: Codable, Sendable, Equatable {
    public var tool: String
    public var args: [String: JSONValue]

    public init(tool: String, args: [String: JSONValue] = [:]) {
        self.tool = tool
        self.args = args
    }
}

public struct CmdResultBody: Codable, Sendable, Equatable {
    public var status: ResultStatus
    public var channel: String?
    public var reason: CancelReason?
    public var detail: String?
    public var typed: Int?
    public var of: Int?
    public var timingsMs: [String: Int]?
    public var data: [String: JSONValue]?

    enum CodingKeys: String, CodingKey {
        case status
        case channel
        case reason
        case detail
        case typed
        case of
        case timingsMs = "timings_ms"
        case data
    }

    public init(
        status: ResultStatus,
        channel: String? = nil,
        reason: CancelReason? = nil,
        detail: String? = nil,
        typed: Int? = nil,
        of: Int? = nil,
        timingsMs: [String: Int]? = nil,
        data: [String: JSONValue]? = nil
    ) {
        self.status = status
        self.channel = channel
        self.reason = reason
        self.detail = detail
        self.typed = typed
        self.of = of
        self.timingsMs = timingsMs
        self.data = data
    }
}

// MARK: - Speech & Natural Language

public enum NLSource: String, Codable, Sendable, Equatable {
    case typed
    case speech
}

public struct ListenBody: Codable, Sendable, Equatable {
    public var utt: String

    public init(utt: String) {
        self.utt = utt
    }
}

public struct NLRequestBody: Codable, Sendable, Equatable {
    public var utt: String
    public var text: String
    public var source: NLSource
    public var locale: String
    public var partial: Bool

    public init(
        utt: String,
        text: String,
        source: NLSource,
        locale: String = Locale.current.identifier,
        partial: Bool = false
    ) {
        self.utt = utt
        self.text = text
        self.source = source
        self.locale = locale
        self.partial = partial
    }
}

public struct NLFinalBody: Codable, Sendable, Equatable {
    public var utt: String
    public var text: String

    public init(utt: String, text: String) {
        self.utt = utt
        self.text = text
    }
}

public struct NLRouteBody: Codable, Sendable, Equatable {
    public var utt: String
    public var tier: Int
    public var understood: String

    public init(utt: String, tier: Int, understood: String) {
        self.utt = utt
        self.tier = tier
        self.understood = understood
    }
}

public struct NLEarlyBody: Codable, Sendable, Equatable {
    public var utt: String
    public var action: String
    public var status: ResultStatus

    public init(utt: String, action: String, status: ResultStatus) {
        self.utt = utt
        self.action = action
        self.status = status
    }
}

public struct NLPlanStep: Codable, Sendable, Equatable, Identifiable {
    public var id: Int { n }
    public var n: Int
    public var summary: String

    public init(n: Int, summary: String) {
        self.n = n
        self.summary = summary
    }
}

public struct NLPlanBody: Codable, Sendable, Equatable {
    public var utt: String
    public var steps: [NLPlanStep]

    public init(utt: String, steps: [NLPlanStep]) {
        self.utt = utt
        self.steps = steps
    }
}

public struct NLProgressBody: Codable, Sendable, Equatable {
    public var utt: String
    public var n: Int
    public var status: String

    public init(utt: String, n: Int, status: String) {
        self.utt = utt
        self.n = n
        self.status = status
    }
}

public enum NLPromptKind: String, Codable, Sendable, Equatable {
    case confirm = "nl.confirm"
    case ask = "nl.ask"
    case gate = "nl.gate"

    /// Default timeout per plan 4.8 (30s for confirm/ask, 120s for gate).
    public var defaultExpiryMs: Int {
        switch self {
        case .confirm, .ask: return 30_000
        case .gate: return 120_000
        }
    }
}

public struct NLPromptBody: Codable, Sendable, Equatable, Identifiable {
    public var id: String { promptId }
    public var utt: String?
    public var re: String?
    public var promptId: String
    public var text: String
    public var options: [String]
    public var expiresMs: Int?

    enum CodingKeys: String, CodingKey {
        case utt
        case re
        case promptId = "prompt_id"
        case text
        case options
        case expiresMs = "expires_ms"
    }

    public init(
        utt: String? = nil,
        re: String? = nil,
        promptId: String,
        text: String,
        options: [String],
        expiresMs: Int? = nil
    ) {
        self.utt = utt
        self.re = re
        self.promptId = promptId
        self.text = text
        self.options = options
        self.expiresMs = expiresMs
    }
}

public struct NLAnswerBody: Codable, Sendable, Equatable {
    public var promptId: String
    public var choice: String

    enum CodingKeys: String, CodingKey {
        case promptId = "prompt_id"
        case choice
    }

    public init(promptId: String, choice: String) {
        self.promptId = promptId
        self.choice = choice
    }
}

public struct NLCancelBody: Codable, Sendable, Equatable {
    public var utt: String

    public init(utt: String) {
        self.utt = utt
    }
}

public struct NLStepOutcome: Codable, Sendable, Equatable, Identifiable {
    public var id: Int { n }
    public var n: Int
    public var status: ResultStatus
    public var channel: String?
    public var detail: String?

    public init(n: Int, status: ResultStatus, channel: String? = nil, detail: String? = nil) {
        self.n = n
        self.status = status
        self.channel = channel
        self.detail = detail
    }
}

public struct NLUndoDescriptor: Codable, Sendable, Equatable {
    /// Text sent as an `nl.request` to undo (HUB_API.md: `{"text":"undo","understood":"Set volume back to 12"}`).
    public var text: String?
    public var understood: String?
    public var label: String?
    public var tool: String?
    public var args: [String: JSONValue]?
    public var raw: JSONValue?

    enum CodingKeys: String, CodingKey {
        case text
        case understood
        case label
        case tool
        case args
    }

    public var displayLabel: String {
        understood ?? label ?? "Undo"
    }

    public init(
        text: String? = nil,
        understood: String? = nil,
        label: String? = nil,
        tool: String? = nil,
        args: [String: JSONValue]? = nil,
        raw: JSONValue? = nil
    ) {
        self.text = text
        self.understood = understood
        self.label = label
        self.tool = tool
        self.args = args
        self.raw = raw
    }

    public init(from decoder: Decoder) throws {
        if let container = try? decoder.container(keyedBy: CodingKeys.self),
           (container.contains(.text) || container.contains(.understood) || container.contains(.tool) || container.contains(.label) || container.contains(.args)) {
            self.text = try? container.decode(String.self, forKey: .text)
            self.understood = try? container.decode(String.self, forKey: .understood)
            self.label = try? container.decode(String.self, forKey: .label)
            self.tool = try? container.decode(String.self, forKey: .tool)
            self.args = try? container.decode([String: JSONValue].self, forKey: .args)
            self.raw = nil
        } else {
            let value = try JSONValue(from: decoder)
            self.text = value.stringValue
            self.understood = nil
            self.label = value.stringValue
            self.tool = nil
            self.args = nil
            self.raw = value
        }
    }

    public func encode(to encoder: Encoder) throws {
        if let raw, text == nil, understood == nil, tool == nil, args == nil {
            try raw.encode(to: encoder)
            return
        }
        var container = encoder.container(keyedBy: CodingKeys.self)
        try container.encodeIfPresent(text, forKey: .text)
        try container.encodeIfPresent(understood, forKey: .understood)
        try container.encodeIfPresent(label, forKey: .label)
        try container.encodeIfPresent(tool, forKey: .tool)
        try container.encodeIfPresent(args, forKey: .args)
    }
}

public enum NLEarlyDisposition: String, Codable, Sendable, Equatable {
    case kept
    case extended
    case undone
}

public struct NLResultBody: Codable, Sendable, Equatable {
    public var utt: String?
    public var status: ResultStatus
    public var reason: CancelReason?
    public var text: String?
    public var detail: String?
    public var understood: String?
    public var steps: [NLStepOutcome]?
    public var timingsMs: [String: Int]?
    public var undo: NLUndoDescriptor?
    public var early: NLEarlyDisposition?

    enum CodingKeys: String, CodingKey {
        case utt
        case status
        case reason
        case text
        case detail
        case understood
        case steps
        case timingsMs = "timings_ms"
        case undo
        case early
    }

    /// Best human-readable summary line from the result payload.
    public var summaryText: String? {
        if let text, !text.isEmpty { return text }
        if let detail, !detail.isEmpty { return detail }
        if let understood, !understood.isEmpty { return understood }
        return nil
    }

    public init(
        utt: String? = nil,
        status: ResultStatus,
        reason: CancelReason? = nil,
        text: String? = nil,
        detail: String? = nil,
        understood: String? = nil,
        steps: [NLStepOutcome]? = nil,
        timingsMs: [String: Int]? = nil,
        undo: NLUndoDescriptor? = nil,
        early: NLEarlyDisposition? = nil
    ) {
        self.utt = utt
        self.status = status
        self.reason = reason
        self.text = text
        self.detail = detail
        self.understood = understood
        self.steps = steps
        self.timingsMs = timingsMs
        self.undo = undo
        self.early = early
    }
}

// MARK: - Errors & HTTPS Payloads

public struct HubErrorBody: Codable, Sendable, Equatable, Error {
    public var code: HubErrorCode
    public var msg: String
    public var retryable: Bool

    public init(code: HubErrorCode, msg: String, retryable: Bool = false) {
        self.code = code
        self.msg = msg
        self.retryable = retryable
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        self.code = (try? container.decode(HubErrorCode.self, forKey: .code)) ?? .unknown
        self.msg = (try? container.decode(String.self, forKey: .msg)) ?? ""
        self.retryable = (try? container.decode(Bool.self, forKey: .retryable)) ?? false
    }
}

public struct HealthResponse: Codable, Sendable, Equatable {
    public var hubId: String
    public var version: String
    public var pairingOpen: Bool
    public var certSha256: String?

    enum CodingKeys: String, CodingKey {
        case hubId = "hub_id"
        case version
        case pairingOpen = "pairing_open"
        case certSha256 = "cert_sha256"
    }

    public init(hubId: String, version: String, pairingOpen: Bool, certSha256: String? = nil) {
        self.hubId = hubId
        self.version = version
        self.pairingOpen = pairingOpen
        self.certSha256 = certSha256
    }
}

public struct AppsListResponse: Codable, Sendable, Equatable {
    public var apps: [TVAppInfo]

    public init(apps: [TVAppInfo]) {
        self.apps = apps
    }
}

public struct PairRequest: Codable, Sendable, Equatable {
    public var secret: String?
    public var code: String?
    public var deviceName: String

    enum CodingKeys: String, CodingKey {
        case secret
        case code
        case deviceName = "device_name"
    }

    public static func withSecret(_ secret: String, deviceName: String) -> PairRequest {
        PairRequest(secret: secret, code: nil, deviceName: deviceName)
    }

    public static func withHumanCode(_ code: String, deviceName: String) -> PairRequest {
        PairRequest(secret: nil, code: code, deviceName: deviceName)
    }

    public init(secret: String? = nil, code: String? = nil, deviceName: String) {
        self.secret = secret
        self.code = code
        self.deviceName = deviceName
    }
}

public struct PairResponse: Codable, Sendable, Equatable {
    public var deviceId: String
    public var role: DeviceRole
    public var fullCredential: String
    public var quickCredential: String
    public var hubId: String
    public var tvId: String?

    enum CodingKeys: String, CodingKey {
        case deviceId = "device_id"
        case role
        case fullCredential = "full_credential"
        case quickCredential = "quick_credential"
        case hubId = "hub_id"
        case tvId = "tv_id"
    }

    public init(
        deviceId: String,
        role: DeviceRole,
        fullCredential: String,
        quickCredential: String,
        hubId: String,
        tvId: String? = nil
    ) {
        self.deviceId = deviceId
        self.role = role
        self.fullCredential = fullCredential
        self.quickCredential = quickCredential
        self.hubId = hubId
        self.tvId = tvId
    }
}

public struct QuickRequest: Codable, Sendable, Equatable {
    public var id: String
    public var action: QuickAction

    public init(id: String = ULID.generate(), action: QuickAction) {
        self.id = id
        self.action = action
    }
}

public struct QuickStateSummary: Codable, Sendable, Equatable {
    public var mute: Bool?
    public var volume: Int?
    public var power: PowerState?

    public init(mute: Bool? = nil, volume: Int? = nil, power: PowerState? = nil) {
        self.mute = mute
        self.volume = volume
        self.power = power
    }
}

public struct QuickResponse: Codable, Sendable, Equatable {
    public var status: ResultStatus
    public var state: QuickStateSummary?

    public init(status: ResultStatus, state: QuickStateSummary? = nil) {
        self.status = status
        self.state = state
    }
}

public struct OneShotCommandRequest: Codable, Sendable, Equatable {
    public var id: String
    public var kind: String
    public var text: String?
    public var key: String?
    public var action: KeyAction?
    public var tool: String?
    public var args: [String: JSONValue]?

    public static func text(_ text: String, id: String = ULID.generate()) -> OneShotCommandRequest {
        OneShotCommandRequest(id: id, kind: "text", text: text)
    }

    public static func key(_ key: LogicalKey, action: KeyAction = .tap, id: String = ULID.generate()) -> OneShotCommandRequest {
        OneShotCommandRequest(id: id, kind: "key", key: key.rawValue, action: action)
    }

    public static func tool(_ tool: String, args: [String: JSONValue] = [:], id: String = ULID.generate()) -> OneShotCommandRequest {
        OneShotCommandRequest(id: id, kind: "tool", tool: tool, args: args)
    }

    public init(
        id: String = ULID.generate(),
        kind: String,
        text: String? = nil,
        key: String? = nil,
        action: KeyAction? = nil,
        tool: String? = nil,
        args: [String: JSONValue]? = nil
    ) {
        self.id = id
        self.kind = kind
        self.text = text
        self.key = key
        self.action = action
        self.tool = tool
        self.args = args
    }
}

// MARK: - Incoming WebSocket Message Dispatch

/// Decoded inbound message from `/v1/ws` (plan 8.2).
public enum IncomingHubMessage: Sendable, Equatable {
    case sessionWelcome(re: String?, SessionWelcomeBody)
    case pong(re: String?, PongBody)
    case stateUpdate(TVStateSnapshot)
    case cmdResult(re: String?, CmdResultBody)
    case kbdState(re: String?, KeyboardState)
    case nlRoute(NLRouteBody)
    case nlEarly(NLEarlyBody)
    case nlPlan(NLPlanBody)
    case nlProgress(NLProgressBody)
    case nlPrompt(kind: NLPromptKind, re: String?, NLPromptBody)
    case nlResult(re: String?, NLResultBody)
    case error(re: String?, HubErrorBody)
    case managementResult(type: String, re: String?, body: [String: JSONValue])
    case unknown(type: String)
}

private struct EnvelopeHeader: Decodable {
    let v: Int?
    let t: String
    let id: String?
    let re: String?
}

/// Decoder for inbound WebSocket JSON text frames.
public enum HubMessageCodec {
    private static let encoder: JSONEncoder = {
        let e = JSONEncoder()
        return e
    }()

    private static let decoder: JSONDecoder = {
        let d = JSONDecoder()
        return d
    }()

    public static func encode<Body: Encodable>(_ envelope: HubEnvelope<Body>) throws -> String {
        let data = try encoder.encode(envelope)
        guard data.count <= HubProtocolVersion.maxFrameBytes else {
            throw HubClientError.frameTooLarge(bytes: data.count)
        }
        guard let text = String(data: data, encoding: .utf8) else {
            throw HubClientError.encodingFailed
        }
        return text
    }

    public static func decode(_ text: String) throws -> IncomingHubMessage {
        guard let data = text.data(using: .utf8) else {
            throw HubClientError.decodingFailed("Invalid UTF-8 frame")
        }
        return try decode(data)
    }

    public static func decode(_ data: Data) throws -> IncomingHubMessage {
        let header = try decoder.decode(EnvelopeHeader.self, from: data)
        switch header.t {
        case "session.welcome":
            let env = try decoder.decode(HubEnvelope<SessionWelcomeBody>.self, from: data)
            return .sessionWelcome(re: env.re, env.body)
        case "pong":
            let env = try decoder.decode(HubEnvelope<PongBody>.self, from: data)
            return .pong(re: env.re, env.body)
        case "state.update":
            let env = try decoder.decode(HubEnvelope<TVStateSnapshot>.self, from: data)
            return .stateUpdate(env.body)
        case "cmd.result":
            let env = try decoder.decode(HubEnvelope<CmdResultBody>.self, from: data)
            return .cmdResult(re: env.re, env.body)
        case "kbd.state":
            let env = try decoder.decode(HubEnvelope<KeyboardState>.self, from: data)
            return .kbdState(re: env.re, env.body)
        case "nl.route":
            let env = try decoder.decode(HubEnvelope<NLRouteBody>.self, from: data)
            return .nlRoute(env.body)
        case "nl.early":
            let env = try decoder.decode(HubEnvelope<NLEarlyBody>.self, from: data)
            return .nlEarly(env.body)
        case "nl.plan":
            let env = try decoder.decode(HubEnvelope<NLPlanBody>.self, from: data)
            return .nlPlan(env.body)
        case "nl.progress":
            let env = try decoder.decode(HubEnvelope<NLProgressBody>.self, from: data)
            return .nlProgress(env.body)
        case "nl.confirm":
            let env = try decoder.decode(HubEnvelope<NLPromptBody>.self, from: data)
            return .nlPrompt(kind: .confirm, re: env.re, env.body)
        case "nl.ask":
            let env = try decoder.decode(HubEnvelope<NLPromptBody>.self, from: data)
            return .nlPrompt(kind: .ask, re: env.re, env.body)
        case "nl.gate":
            let env = try decoder.decode(HubEnvelope<NLPromptBody>.self, from: data)
            return .nlPrompt(kind: .gate, re: env.re, env.body)
        case "nl.result":
            let env = try decoder.decode(HubEnvelope<NLResultBody>.self, from: data)
            return .nlResult(re: env.re, env.body)
        case "error":
            let env = try decoder.decode(HubEnvelope<HubErrorBody>.self, from: data)
            return .error(re: env.re, env.body)
        default:
            if header.t.hasSuffix(".result") {
                let env = try decoder.decode(HubEnvelope<[String: JSONValue]>.self, from: data)
                return .managementResult(type: header.t, re: env.re, body: env.body)
            }
            return .unknown(type: header.t)
        }
    }
}

/// Client-side transport and protocol errors.
public enum HubClientError: Error, Sendable, Equatable, LocalizedError {
    case invalidEndpoint(String)
    case frameTooLarge(bytes: Int)
    case encodingFailed
    case decodingFailed(String)
    case notConnected
    case notPaired
    case lockedKeychainUnavailable
    case pinMismatch(expected: String, actual: String)
    case httpStatus(Int, HubErrorBody?)
    case hubError(HubErrorBody)
    case timeout
    case transport(String)

    public var errorDescription: String? {
        switch self {
        case .invalidEndpoint(let s):
            return "Invalid hub address: \(s)"
        case .frameTooLarge(let bytes):
            return "Message size (\(bytes) bytes) exceeds the 64 KiB protocol limit."
        case .encodingFailed:
            return "Failed to encode message."
        case .decodingFailed(let detail):
            return "Failed to decode hub response: \(detail)"
        case .notConnected:
            return "Not connected to the hub."
        case .notPaired:
            return "This phone is not paired with a hub."
        case .lockedKeychainUnavailable:
            return "Unlock your iPhone to use this control."
        case .pinMismatch:
            return "Hub certificate fingerprint did not match the paired pin."
        case .httpStatus(let code, let body):
            if code == 421 {
                return "Hub rejected the request Host header (HTTP 421)."
            }
            if let body, !body.msg.isEmpty {
                return "\(body.code.rawValue): \(body.msg)"
            }
            return "Hub returned HTTP \(code)."
        case .hubError(let body):
            return body.msg.isEmpty ? body.code.userGuidance : body.msg
        case .timeout:
            return "The hub did not reply in time."
        case .transport(let detail):
            return detail
        }
    }
}
