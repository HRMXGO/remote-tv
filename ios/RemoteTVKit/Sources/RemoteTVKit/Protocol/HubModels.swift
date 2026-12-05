import Foundation

/// Result status for every command, step, and natural-language request (plan 4.7).
public enum ResultStatus: String, Codable, Sendable, Equatable, CaseIterable {
    case verified
    case sentUnverified = "sent_unverified"
    case failed
    case unsupported
    case needsConfirmation = "needs_confirmation"
    case cancelled

    /// Honest user-facing label per plan 3.4 ("Done" only when verified; otherwise "Sent" etc.).
    public var displayLabel: String {
        switch self {
        case .verified:
            return "Done"
        case .sentUnverified:
            return "Sent"
        case .failed:
            return "Failed"
        case .unsupported:
            return "Unsupported"
        case .needsConfirmation:
            return "Needs confirmation"
        case .cancelled:
            return "Cancelled"
        }
    }

    public var isSuccessLike: Bool {
        self == .verified || self == .sentUnverified
    }
}

/// Cancellation reason reported in `cmd.result` / `nl.result` (plan 8.2 & HUB_API.md).
public enum CancelReason: String, Codable, Sendable, Equatable {
    case preempted
    case promptTimeout = "prompt_timeout"
    case user
    case superseded
    case unknown

    public init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self)
        self = CancelReason(rawValue: raw) ?? .unknown
    }
}

/// Hub protocol and HTTP error codes (plan 8.2).
public enum HubErrorCode: String, Codable, Sendable, Equatable, CaseIterable {
    case auth = "E_AUTH"
    case forbidden = "E_FORBIDDEN"
    case protoVersion = "E_PROTO_VERSION"
    case badRequest = "E_BAD_REQUEST"
    case expired = "E_EXPIRED"
    case busy = "E_BUSY"
    case rate = "E_RATE"
    case unsupported = "E_UNSUPPORTED"
    case notFound = "E_NOT_FOUND"
    case tvUnreachable = "E_TV_UNREACHABLE"
    case channelDown = "E_CHANNEL_DOWN"
    case provider = "E_PROVIDER"
    case `internal` = "E_INTERNAL"
    case unknown = "E_UNKNOWN"

    public init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self)
        self = HubErrorCode(rawValue: raw) ?? .unknown
    }

    /// Plain-language guidance matching the table in plan 8.2.
    public var userGuidance: String {
        switch self {
        case .auth:
            return "Authentication failed. Pair this phone with the hub again."
        case .forbidden:
            return "This phone or credential is not permitted to perform that action."
        case .protoVersion:
            return "Hub and app versions are incompatible. Update the app or hub."
        case .badRequest:
            return "The hub rejected the request as malformed."
        case .expired:
            return "The command expired before reaching the TV."
        case .busy:
            return "Still working on the last request."
        case .rate:
            return "Too many requests. Slow down briefly and try again."
        case .unsupported:
            return "This TV or hub does not support that capability."
        case .notFound:
            return "Requested app, path, or prompt was not found."
        case .tvUnreachable:
            return "The hub cannot reach the TV. Open Connection Doctor or use the Samsung remote."
        case .channelDown:
            return "The required control channel is currently down."
        case .provider:
            return "Every permitted AI provider failed. Tap the transcript to edit and retry."
        case .internal:
            return "The hub encountered an internal error."
        case .unknown:
            return "An unexpected hub error occurred."
        }
    }
}

/// Device role assigned by the hub (plan 9.2).
public enum DeviceRole: String, Codable, Sendable, Equatable {
    case owner
    case member
}

/// Logical key names sent in `cmd.key` (plan 8.2).
public enum LogicalKey: String, Codable, Sendable, Equatable, CaseIterable {
    case power
    case powerOn = "power_on"
    case powerOff = "power_off"
    case volumeUp = "volume_up"
    case volumeDown = "volume_down"
    case mute
    case up
    case down
    case left
    case right
    case ok
    case back
    case home
    case exit
    case menu
    case settings
    case source
    case play
    case pause
    case playPause = "play_pause"
    case stop
    case rewind
    case fastForward = "fast_forward"
    case channelUp = "channel_up"
    case channelDown = "channel_down"
    case info
    case guide
    case red
    case green
    case yellow
    case blue
    case digit0 = "0"
    case digit1 = "1"
    case digit2 = "2"
    case digit3 = "3"
    case digit4 = "4"
    case digit5 = "5"
    case digit6 = "6"
    case digit7 = "7"
    case digit8 = "8"
    case digit9 = "9"
}

/// Key press actions for `cmd.key` (plan 4.8 & 8.2).
public enum KeyAction: String, Codable, Sendable, Equatable {
    case tap
    case down
    case hold
    case up
}

/// Closed list of quick actions accepted by `POST /v1/quick` (plan 7.3 & 8.2).
/// Server list (`Coordinator.quick`): mute_toggle, play_pause, pause, play, volume_up, volume_down.
/// There is no `mute_on` quick action: the hub answers it with 400 E_BAD_REQUEST.
public enum QuickAction: String, Codable, Sendable, Equatable, CaseIterable, Identifiable {
    case playPause = "play_pause"
    case pause
    case muteToggle = "mute_toggle"
    case volumeDown = "volume_down"
    case volumeUp = "volume_up"

    public var id: String { rawValue }

    public var displayTitle: String {
        switch self {
        case .playPause: return "Play / Pause"
        case .pause: return "Pause"
        case .muteToggle: return "Toggle Mute"
        case .volumeDown: return "Volume Down"
        case .volumeUp: return "Volume Up"
        }
    }

    public var symbolName: String {
        switch self {
        case .playPause: return "playpause.fill"
        case .pause: return "pause.fill"
        case .muteToggle: return "speaker.slash"
        case .volumeDown: return "speaker.wave.1.fill"
        case .volumeUp: return "speaker.wave.3.fill"
        }
    }
}

/// Power state values per plan 4.4 and 6.6.
public enum PowerState: String, Codable, Sendable, Equatable {
    case on
    case off
    case standby
    case art
    case unknown

    public init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self)
        self = PowerState(rawValue: raw.lowercased()) ?? .unknown
    }
}

/// Audio output mode per plan 4.4 and 6.7.
public enum AudioOutputMode: String, Codable, Sendable, Equatable {
    case tvSpeakers = "tv_speakers"
    case cecAudioSystem = "cec_audio_system"
    case other
    case unknown

    public init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self).lowercased()
        switch raw {
        // Hub config spellings (`hub/config.example.toml`: "cec_audio", "audio_system").
        case "cec_audio", "audio_system":
            self = .cecAudioSystem
        default:
            self = AudioOutputMode(rawValue: raw) ?? .unknown
        }
    }

    /// True when the UI should offer an absolute volume slider (plan 3.2, 4.5).
    public var supportsAbsoluteVolume: Bool {
        self == .tvSpeakers || self == .cecAudioSystem
    }
}

/// A single TV state field carrying value, source, evidence, and age (plan 4.4, 8.2 & HUB_API.md).
public struct StateField<Value: Codable & Sendable & Equatable>: Codable, Sendable, Equatable {
    public var value: Value?
    public var source: String?
    public var evidence: String?
    public var ageMs: Int?

    enum CodingKeys: String, CodingKey {
        case value
        case source
        case evidence
        case ageMs = "age_ms"
    }

    public init(value: Value? = nil, source: String? = nil, evidence: String? = nil, ageMs: Int? = nil) {
        self.value = value
        self.source = source
        self.evidence = evidence
        self.ageMs = ageMs
    }
}

/// Per-channel status reported inside `state.update` (plan 4.4 & 8.2).
public struct ChannelHealth: Codable, Sendable, Equatable {
    public var state: String
    public var lastError: String?
    public var deliveries: Int?
    public var failures: Int?

    enum CodingKeys: String, CodingKey {
        case state
        case lastError = "last_error"
        case deliveries
        case failures
    }

    public init(state: String, lastError: String? = nil, deliveries: Int? = nil, failures: Int? = nil) {
        self.state = state
        self.lastError = lastError
        self.deliveries = deliveries
        self.failures = failures
    }

    public init(from decoder: Decoder) throws {
        // Tolerates either a plain status string (e.g. "up") or a structured object.
        if let single = try? decoder.singleValueContainer(),
           let simple = try? single.decode(String.self) {
            self.state = simple
            self.lastError = nil
            self.deliveries = nil
            self.failures = nil
            return
        }
        let container = try decoder.container(keyedBy: CodingKeys.self)
        self.state = (try? container.decode(String.self, forKey: .state)) ?? "unknown"
        self.lastError = try? container.decode(String.self, forKey: .lastError)
        self.deliveries = try? container.decode(Int.self, forKey: .deliveries)
        self.failures = try? container.decode(Int.self, forKey: .failures)
    }
}

/// Currently running multi-step sequence announced in `state.update` (plan 4.8, 8.2 & HUB_API.md).
public struct RunningSequence: Codable, Sendable, Equatable {
    public var requestId: String?
    public var deviceName: String?
    public var step: String?

    enum CodingKeys: String, CodingKey {
        case requestId = "request_id"
        case deviceName = "device_name"
        case step
    }

    public init(requestId: String? = nil, deviceName: String? = nil, step: String? = nil) {
        self.requestId = requestId
        self.deviceName = deviceName
        self.step = step
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        self.requestId = try? container.decode(String.self, forKey: .requestId)
        self.deviceName = try? container.decode(String.self, forKey: .deviceName)
        if let strStep = try? container.decode(String.self, forKey: .step) {
            self.step = strStep
        } else if let intStep = try? container.decode(Int.self, forKey: .step) {
            self.step = "Step \(intStep)"
        } else {
            self.step = nil
        }
    }
}

/// Full TV state snapshot carried in `state.update` and `GET /v1/state` (plan 8.2 & HUB_API.md).
public struct TVStateSnapshot: Codable, Sendable, Equatable {
    public var tvId: String?
    public var power: StateField<PowerState>?
    public var app: StateField<String>?
    public var input: StateField<String>?
    public var audioOutput: StateField<AudioOutputMode>?
    public var volume: StateField<Int>?
    public var mute: StateField<Bool>?
    public var volumeMode: String?
    public var channels: [String: ChannelHealth]?
    public var running: RunningSequence?

    enum CodingKeys: String, CodingKey {
        case tvId = "tv_id"
        case power
        case app
        case input
        case audioOutput = "audio_output"
        case volume
        case mute
        case volumeMode = "volume_mode"
        case channels
        case running
    }

    public init(
        tvId: String? = nil,
        power: StateField<PowerState>? = nil,
        app: StateField<String>? = nil,
        input: StateField<String>? = nil,
        audioOutput: StateField<AudioOutputMode>? = nil,
        volume: StateField<Int>? = nil,
        mute: StateField<Bool>? = nil,
        volumeMode: String? = nil,
        channels: [String: ChannelHealth]? = nil,
        running: RunningSequence? = nil
    ) {
        self.tvId = tvId
        self.power = power
        self.app = app
        self.input = input
        self.audioOutput = audioOutput
        self.volume = volume
        self.mute = mute
        self.volumeMode = volumeMode
        self.channels = channels
        self.running = running
    }

    /// True if absolute volume control is allowed (plan 3.2, 4.5 & HUB_API.md `volume_mode`).
    public var supportsAbsoluteVolume: Bool {
        if let mode = volumeMode?.lowercased() {
            return mode == "absolute"
        }
        if let mode = audioOutput?.value {
            return mode.supportsAbsoluteVolume
        }
        return volume?.value != nil
    }

    /// True when the foreground app is known to support TV cursor pointer mode (plan 3.2).
    public var foregroundSupportsPointer: Bool {
        guard let currentApp = app?.value?.lowercased() else { return false }
        return currentApp.contains("browser") || currentApp == "org.tizen.browser"
    }
}

/// Keyboard text entry method (plan 6.9 & 8.2).
public enum KeyboardMethod: String, Codable, Sendable, Equatable, CaseIterable {
    case auto
    case networkText = "network_text"
    case hidTyping = "hid_typing"
    case unsupported

    public var displayName: String {
        switch self {
        case .auto: return "Auto"
        case .networkText: return "TV keyboard"
        case .hidTyping: return "USB keyboard"
        case .unsupported: return "Unsupported"
        }
    }
}

/// Trigger indicating why the keyboard state opened (plan 3.3 & 8.2).
public enum KeyboardTrigger: String, Codable, Sendable, Equatable {
    case user
    case tv
    case flow
    case unknown

    public init(from decoder: Decoder) throws {
        let raw = try decoder.singleValueContainer().decode(String.self)
        self = KeyboardTrigger(rawValue: raw) ?? .unknown
    }
}

/// Constraints returned inside `kbd.state` (plan 6.9 & 8.2).
public struct KeyboardConstraints: Codable, Sendable, Equatable {
    public var charset: String?
    public var maxLen: Int?

    enum CodingKeys: String, CodingKey {
        case charset
        case maxLen = "max_len"
    }

    public init(charset: String? = nil, maxLen: Int? = nil) {
        self.charset = charset
        self.maxLen = maxLen
    }
}

/// State of a keyboard text-entry session (`kbd.state`, plan 6.9, 8.2 & HUB_API.md).
public struct KeyboardState: Codable, Sendable, Equatable {
    public var open: Bool
    public var trigger: KeyboardTrigger?
    public var method: KeyboardMethod
    public var reason: String?
    public var constraints: KeyboardConstraints?
    public var kbdSession: String?
    public var prefill: String?

    enum CodingKeys: String, CodingKey {
        case open
        case trigger
        case method
        case reason
        case constraints
        case kbdSession = "kbd_session"
        case prefill
    }

    public init(
        open: Bool = false,
        trigger: KeyboardTrigger? = nil,
        method: KeyboardMethod = .networkText,
        reason: String? = nil,
        constraints: KeyboardConstraints? = nil,
        kbdSession: String? = nil,
        prefill: String? = nil
    ) {
        self.open = open
        self.trigger = trigger
        self.method = method
        self.reason = reason
        self.constraints = constraints
        self.kbdSession = kbdSession
        self.prefill = prefill
    }
}

/// Samsung TV application metadata (plan 7.5 & 8.3).
public struct TVAppInfo: Codable, Sendable, Equatable, Identifiable, Hashable {
    public var id: String { appId }
    public var appId: String
    public var name: String
    public var candidateIds: [String]
    public var symbolName: String
    public var accentHex: String
    public var isPointerAware: Bool

    enum CodingKeys: String, CodingKey {
        case appId = "app_id"
        case name
        case candidateIds = "candidate_ids"
        case symbolName = "symbol_name"
        case accentHex = "accent_hex"
        case isPointerAware = "is_pointer_aware"
    }

    public init(
        appId: String,
        name: String,
        candidateIds: [String] = [],
        symbolName: String = "tv.fill",
        accentHex: String = "#3B82F6",
        isPointerAware: Bool = false
    ) {
        self.appId = appId
        self.name = name
        self.candidateIds = candidateIds.isEmpty ? [appId] : candidateIds
        self.symbolName = symbolName
        self.accentHex = accentHex
        self.isPointerAware = isPointerAware
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        self.appId = try container.decode(String.self, forKey: .appId)
        self.name = try container.decode(String.self, forKey: .name)
        self.candidateIds = (try? container.decode([String].self, forKey: .candidateIds)) ?? [appId]
        self.symbolName = (try? container.decode(String.self, forKey: .symbolName)) ?? "tv.fill"
        self.accentHex = (try? container.decode(String.self, forKey: .accentHex)) ?? "#3B82F6"
        self.isPointerAware = (try? container.decode(Bool.self, forKey: .isPointerAware)) ?? (appId.lowercased().contains("browser"))
    }
}

/// Configured HDMI / TV input alias (plan 6.8, 8.5 & HUB_API.md).
public struct TVInputItem: Codable, Sendable, Equatable, Identifiable, Hashable {
    public var id: String { port }
    public var port: String
    public var label: String
    public var symbolName: String

    enum CodingKeys: String, CodingKey {
        case port
        case label
        case symbolName = "symbol_name"
    }

    public init(port: String, label: String, symbolName: String = "cable.connector.horizontal") {
        self.port = port
        self.label = label
        self.symbolName = symbolName
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        self.port = try container.decode(String.self, forKey: .port)
        self.label = try container.decode(String.self, forKey: .label)
        self.symbolName = (try? container.decode(String.self, forKey: .symbolName)) ?? "cable.connector.horizontal"
    }
}

/// Structured hub capabilities advertised in `session.welcome` (HUB_API.md).
public struct HubCapabilities: Codable, Sendable, Equatable {
    public var keys: [String]
    public var tools: [String]
    public var volumeMode: String?
    public var textMethods: [String]
    public var pointer: Bool
    public var tier2: Bool
    public var inputs: [TVInputItem]

    enum CodingKeys: String, CodingKey {
        case keys
        case tools
        case volumeMode = "volume_mode"
        case textMethods = "text_methods"
        case pointer
        case tier2
        case inputs
    }

    public init(
        keys: [String] = [],
        tools: [String] = [],
        volumeMode: String? = nil,
        textMethods: [String] = ["network_text"],
        pointer: Bool = false,
        tier2: Bool = false,
        inputs: [TVInputItem] = []
    ) {
        self.keys = keys
        self.tools = tools
        self.volumeMode = volumeMode
        self.textMethods = textMethods
        self.pointer = pointer
        self.tier2 = tier2
        self.inputs = inputs
    }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        self.keys = (try? container.decode([String].self, forKey: .keys)) ?? []
        self.tools = (try? container.decode([String].self, forKey: .tools)) ?? []
        self.volumeMode = try? container.decode(String.self, forKey: .volumeMode)
        self.textMethods = (try? container.decode([String].self, forKey: .textMethods)) ?? ["network_text"]
        self.pointer = (try? container.decode(Bool.self, forKey: .pointer)) ?? false
        self.tier2 = (try? container.decode(Bool.self, forKey: .tier2)) ?? false
        self.inputs = (try? container.decode([TVInputItem].self, forKey: .inputs)) ?? []
    }
}

/// Stored path, recipe, or macro shown in Shortcuts (plan 6.5, 7.1, 8.5).
public struct ShortcutItem: Codable, Sendable, Equatable, Identifiable, Hashable {
    public enum Kind: String, Codable, Sendable {
        case path
        case recipe
        case macro
    }

    public var id: String
    public var name: String
    public var kind: Kind
    public var summary: String
    public var risk: String
    public var toolName: String
    public var toolArgs: [String: JSONValue]

    public init(
        id: String,
        name: String,
        kind: Kind,
        summary: String,
        risk: String = "low",
        toolName: String,
        toolArgs: [String: JSONValue]
    ) {
        self.id = id
        self.name = name
        self.kind = kind
        self.summary = summary
        self.risk = risk
        self.toolName = toolName
        self.toolArgs = toolArgs
    }
}

/// Type-safe Sendable JSON value used for flexible tool arguments and arbitrary hub metadata.
public enum JSONValue: Codable, Sendable, Equatable, Hashable {
    case string(String)
    case int(Int)
    case double(Double)
    case bool(Bool)
    case array([JSONValue])
    case object([String: JSONValue])
    case null

    public init(from decoder: Decoder) throws {
        let container = try decoder.singleValueContainer()
        if container.decodeNil() {
            self = .null
        } else if let b = try? container.decode(Bool.self) {
            self = .bool(b)
        } else if let i = try? container.decode(Int.self) {
            self = .int(i)
        } else if let d = try? container.decode(Double.self) {
            self = .double(d)
        } else if let s = try? container.decode(String.self) {
            self = .string(s)
        } else if let a = try? container.decode([JSONValue].self) {
            self = .array(a)
        } else if let o = try? container.decode([String: JSONValue].self) {
            self = .object(o)
        } else {
            throw DecodingError.dataCorruptedError(in: container, debugDescription: "Unsupported JSON value")
        }
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .string(let s): try container.encode(s)
        case .int(let i): try container.encode(i)
        case .double(let d): try container.encode(d)
        case .bool(let b): try container.encode(b)
        case .array(let a): try container.encode(a)
        case .object(let o): try container.encode(o)
        case .null: try container.encodeNil()
        }
    }

    public var stringValue: String? {
        if case .string(let s) = self { return s }
        return nil
    }

    public var intValue: Int? {
        if case .int(let i) = self { return i }
        return nil
    }

    public var boolValue: Bool? {
        if case .bool(let b) = self { return b }
        return nil
    }
}
