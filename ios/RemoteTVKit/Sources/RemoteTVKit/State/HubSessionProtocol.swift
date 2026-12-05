import Foundation

/// High-level connection lifecycle state for the hub session.
public enum HubConnectionState: Sendable, Equatable {
    case disconnected
    case connecting
    case connected(hubId: String, version: String, role: DeviceRole)
    case reconnecting(attempt: Int, reason: String)
    case failed(String)

    public var isConnected: Bool {
        if case .connected = self { return true }
        return false
    }

    public var statusTitle: String {
        switch self {
        case .disconnected: return "Disconnected"
        case .connecting: return "Connecting…"
        case .connected: return "Connected"
        case .reconnecting(let attempt, _): return "Reconnecting (\(attempt))…"
        case .failed: return "Unavailable"
        }
    }
}

/// Inbound events emitted by any `HubSessionProtocol` implementation (live WebSocket or Demo simulator).
public enum HubSessionEvent: Sendable, Equatable {
    case connectionStateChanged(HubConnectionState)
    case welcome(SessionWelcomeBody)
    case stateUpdate(TVStateSnapshot)
    case cmdResult(re: String?, CmdResultBody)
    case kbdState(re: String?, KeyboardState)
    case nlRoute(NLRouteBody)
    case nlEarly(NLEarlyBody)
    case nlPlan(NLPlanBody)
    case nlProgress(NLProgressBody)
    case nlPrompt(kind: NLPromptKind, re: String?, NLPromptBody)
    case nlResult(re: String?, NLResultBody)
    case hubError(re: String?, HubErrorBody)
    case roundTripUpdated(Int64)
}

/// Protocol abstracting the live `/v1/ws` hub connection and the in-app Demo simulator (plan 7.5).
public protocol HubSessionProtocol: AnyObject, Sendable {
    var events: AsyncStream<HubSessionEvent> { get }

    func connect(endpoint: HubEndpoint, credential: String, deviceName: String) async
    func disconnect() async
    func sendPrewarm() async

    @discardableResult
    func sendKey(_ key: LogicalKey, action: KeyAction, holdId: String?) async throws -> String

    func beginHold(_ key: LogicalKey) async throws -> String
    func endHold(holdId: String) async

    @discardableResult
    func sendTool(_ tool: String, args: [String: JSONValue]) async throws -> String

    func openKeyboard() async throws
    func closeKeyboard() async throws
    func setKeyboardMethod(_ method: KeyboardMethod, remember: Bool) async throws

    @discardableResult
    func sendText(
        kbdSession: String,
        rev: Int,
        text: String,
        submit: Bool,
        secret: Bool,
        clearFirst: Bool
    ) async throws -> String

    func sendPointerMove(dx: Int, dy: Int) async
    @discardableResult
    func sendPointerClick() async throws -> String

    func sendListenStart(utt: String) async
    func sendListenStop(utt: String) async

    @discardableResult
    func sendNLRequest(
        utt: String,
        text: String,
        source: NLSource,
        locale: String,
        partial: Bool
    ) async throws -> String

    func sendNLFinal(utt: String, text: String) async throws
    func sendNLAnswer(promptId: String, choice: String) async throws
    func sendNLCancel(utt: String) async throws
}
