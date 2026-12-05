import Foundation

/// Live WebSocket session client for `/v1/ws` (plan 4.8, 7.2, 8.2 & HUB_API.md).
///
/// Key behaviors:
/// - TLS 1.3 with leaf-cert DER SHA-256 pinning via `HubTrustSessionDelegate` (or plain WS in `--no-tls` dev mode).
/// - Sends `Authorization: Bearer <credential>` on the upgrade request AND includes `credential` in `session.hello`.
/// - Runs 5-second `ping` / `pong` clock synchronization to populate `sent_hub_ms` on every `cmd.*` and `nl.request`.
/// - Reconnects automatically starting at 300 ms backoff (plan 7.2) and sends `tv.prewarm` on resume/connect.
/// - Manages press-and-hold credit refreshes every 100 ms with hard caps of 5 s and 15 steps for `volume_up` (plan 4.8).
public final class HubWebSocketClient: HubSessionProtocol, @unchecked Sendable {
    public let events: AsyncStream<HubSessionEvent>
    private let continuation: AsyncStream<HubSessionEvent>.Continuation
    private let actorImpl: HubWebSocketActor

    public init(appVersion: String = "ios-0.1.0") {
        var streamContinuation: AsyncStream<HubSessionEvent>.Continuation!
        self.events = AsyncStream<HubSessionEvent>(bufferingPolicy: .bufferingNewest(256)) { cont in
            streamContinuation = cont
        }
        self.continuation = streamContinuation
        self.actorImpl = HubWebSocketActor(appVersion: appVersion, continuation: streamContinuation)
    }

    deinit {
        continuation.finish()
    }

    public func connect(endpoint: HubEndpoint, credential: String, deviceName: String) async {
        await actorImpl.connect(endpoint: endpoint, credential: credential, deviceName: deviceName)
    }

    public func disconnect() async {
        await actorImpl.disconnect()
    }

    public func sendPrewarm() async {
        await actorImpl.sendPrewarm()
    }

    @discardableResult
    public func sendKey(_ key: LogicalKey, action: KeyAction = .tap, holdId: String? = nil) async throws -> String {
        try await actorImpl.sendKey(key, action: action, holdId: holdId)
    }

    public func beginHold(_ key: LogicalKey) async throws -> String {
        try await actorImpl.beginHold(key)
    }

    public func endHold(holdId: String) async {
        await actorImpl.endHold(holdId: holdId)
    }

    @discardableResult
    public func sendTool(_ tool: String, args: [String: JSONValue] = [:]) async throws -> String {
        try await actorImpl.sendTool(tool, args: args)
    }

    public func openKeyboard() async throws {
        try await actorImpl.openKeyboard()
    }

    public func closeKeyboard() async throws {
        try await actorImpl.closeKeyboard()
    }

    public func setKeyboardMethod(_ method: KeyboardMethod, remember: Bool) async throws {
        try await actorImpl.setKeyboardMethod(method, remember: remember)
    }

    @discardableResult
    public func sendText(
        kbdSession: String,
        rev: Int,
        text: String,
        submit: Bool,
        secret: Bool,
        clearFirst: Bool
    ) async throws -> String {
        try await actorImpl.sendText(
            kbdSession: kbdSession,
            rev: rev,
            text: text,
            submit: submit,
            secret: secret,
            clearFirst: clearFirst
        )
    }

    public func sendPointerMove(dx: Int, dy: Int) async {
        await actorImpl.sendPointerMove(dx: dx, dy: dy)
    }

    @discardableResult
    public func sendPointerClick() async throws -> String {
        try await actorImpl.sendPointerClick()
    }

    public func sendListenStart(utt: String) async {
        await actorImpl.sendListenStart(utt: utt)
    }

    public func sendListenStop(utt: String) async {
        await actorImpl.sendListenStop(utt: utt)
    }

    @discardableResult
    public func sendNLRequest(
        utt: String,
        text: String,
        source: NLSource,
        locale: String,
        partial: Bool
    ) async throws -> String {
        try await actorImpl.sendNLRequest(utt: utt, text: text, source: source, locale: locale, partial: partial)
    }

    public func sendNLFinal(utt: String, text: String) async throws {
        try await actorImpl.sendNLFinal(utt: utt, text: text)
    }

    public func sendNLAnswer(promptId: String, choice: String) async throws {
        try await actorImpl.sendNLAnswer(promptId: promptId, choice: choice)
    }

    public func sendNLCancel(utt: String) async throws {
        try await actorImpl.sendNLCancel(utt: utt)
    }
}

private actor HubWebSocketActor {
    private let appVersion: String
    private let continuation: AsyncStream<HubSessionEvent>.Continuation
    private let clockSync = HubClockSync()

    private var endpoint: HubEndpoint?
    private var credential: String?
    private var deviceName: String = "iPhone"

    private var session: URLSession?
    private var trustDelegate: HubTrustSessionDelegate?
    private var webSocketTask: URLSessionWebSocketTask?
    private var receiveTask: Task<Void, Never>?
    private var pingTask: Task<Void, Never>?
    private var reconnectTask: Task<Void, Never>?

    private var shouldStayConnected: Bool = false
    private var reconnectAttempt: Int = 0
    private var pendingPings: [String: Int64] = [:]
    private var activeHolds: [String: Task<Void, Never>] = [:]
    private var isAuthenticated: Bool = false

    init(appVersion: String, continuation: AsyncStream<HubSessionEvent>.Continuation) {
        self.appVersion = appVersion
        self.continuation = continuation
    }

    func connect(endpoint: HubEndpoint, credential: String, deviceName: String) async {
        await tearDownTransport(cancelReconnect: true, releaseHolds: true)
        self.endpoint = endpoint
        self.credential = credential
        self.deviceName = deviceName
        self.shouldStayConnected = true
        self.reconnectAttempt = 0
        await openSocket()
    }

    func disconnect() async {
        shouldStayConnected = false
        await tearDownTransport(cancelReconnect: true, releaseHolds: true)
        continuation.yield(.connectionStateChanged(.disconnected))
    }

    private func openSocket() async {
        guard let endpoint, let credential else {
            continuation.yield(.connectionStateChanged(.failed("Missing hub endpoint or credential")))
            return
        }

        let wsURL: URL
        do {
            wsURL = try endpoint.webSocketURL(path: "/v1/ws")
        } catch {
            continuation.yield(.connectionStateChanged(.failed(error.localizedDescription)))
            return
        }

        if reconnectAttempt == 0 {
            continuation.yield(.connectionStateChanged(.connecting))
        }

        let policy: TLSPinPolicy
        if !endpoint.useTLS {
            policy = .systemDefault
        } else if let pin = endpoint.certSha256Pin, !pin.isEmpty {
            policy = .pinned(certSha256: pin)
        } else {
            policy = .trustOnFirstUse
        }

        let delegate = HubTrustSessionDelegate(policy: policy)
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.waitsForConnectivity = false

        let urlSession = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
        var request = URLRequest(url: wsURL)
        request.setValue("Bearer \(credential)", forHTTPHeaderField: "Authorization")
        request.httpShouldHandleCookies = false
        // Never send Origin header (plan 9.3).

        let wsTask = urlSession.webSocketTask(with: request)
        wsTask.maximumMessageSize = HubProtocolVersion.maxFrameBytes

        self.trustDelegate = delegate
        self.session = urlSession
        self.webSocketTask = wsTask
        self.isAuthenticated = false

        wsTask.resume()

        // Send session.hello immediately (includes credential per HUB_API.md [DEV]).
        let helloId = ULID.generate()
        let helloEnv = HubEnvelope(
            t: "session.hello",
            id: helloId,
            body: SessionHelloBody(
                proto: HubProtocolVersion.supported,
                appVersion: appVersion,
                deviceName: deviceName,
                locale: Locale.current.identifier,
                credential: credential
            )
        )

        do {
            try await sendEnvelope(helloEnv)
        } catch {
            await handleDisconnect(reason: describeTransportError(error))
            return
        }

        startReceiveLoop(for: wsTask)
        startPingLoop()
    }

    private func startReceiveLoop(for task: URLSessionWebSocketTask) {
        receiveTask?.cancel()
        receiveTask = Task { [weak self] in
            while !Task.isCancelled {
                do {
                    let message = try await task.receive()
                    guard let self else { return }
                    switch message {
                    case .string(let text):
                        await self.handleIncomingText(text)
                    case .data(let data):
                        if let text = String(data: data, encoding: .utf8) {
                            await self.handleIncomingText(text)
                        }
                    @unknown default:
                        break
                    }
                } catch {
                    guard let self else { return }
                    await self.handleDisconnect(reason: await self.describeTransportError(error))
                    return
                }
            }
        }
    }

    private func startPingLoop() {
        pingTask?.cancel()
        pingTask = Task { [weak self] in
            // Initial ping after 1 s to calibrate RTT quickly, then every 5 s (plan 4.8 & 8.2).
            try? await Task.sleep(for: .seconds(1))
            while !Task.isCancelled {
                guard let self else { return }
                await self.sendPing()
                try? await Task.sleep(for: .seconds(5))
            }
        }
    }

    private func sendPing() async {
        guard webSocketTask != nil, isAuthenticated else { return }
        let id = ULID.generate()
        pendingPings[id] = clockSync.currentMonotonicMs
        // Trim stale pings to keep dictionary bounded.
        if pendingPings.count > 16 {
            pendingPings.removeAll(keepingCapacity: true)
            pendingPings[id] = clockSync.currentMonotonicMs
        }
        let env = HubEnvelope(t: "ping", id: id, body: EmptyBody())
        try? await sendEnvelope(env)
    }

    private func handleIncomingText(_ text: String) async {
        let decoded: IncomingHubMessage
        do {
            decoded = try HubMessageCodec.decode(text)
        } catch {
            return
        }

        switch decoded {
        case .sessionWelcome(_, let welcome):
            isAuthenticated = true
            reconnectAttempt = 0
            clockSync.seed(hubMs: welcome.hubMs)
            continuation.yield(.welcome(welcome))
            continuation.yield(.connectionStateChanged(
                .connected(hubId: welcome.hubId, version: welcome.hubVersion, role: welcome.role)
            ))
            await sendPrewarm()

        case .pong(let re, let pong):
            if let re, let sentMs = pendingPings.removeValue(forKey: re) {
                let rtt = clockSync.recordPong(hubMs: pong.hubMs, pingSentMonotonicMs: sentMs)
                continuation.yield(.roundTripUpdated(rtt))
            } else {
                clockSync.seed(hubMs: pong.hubMs)
            }

        case .stateUpdate(let snapshot):
            continuation.yield(.stateUpdate(snapshot))

        case .cmdResult(let re, let result):
            continuation.yield(.cmdResult(re: re, result))

        case .kbdState(let re, let state):
            continuation.yield(.kbdState(re: re, state))

        case .nlRoute(let route):
            continuation.yield(.nlRoute(route))

        case .nlEarly(let early):
            continuation.yield(.nlEarly(early))

        case .nlPlan(let plan):
            continuation.yield(.nlPlan(plan))

        case .nlProgress(let progress):
            continuation.yield(.nlProgress(progress))

        case .nlPrompt(let kind, let re, let prompt):
            continuation.yield(.nlPrompt(kind: kind, re: re, prompt))

        case .nlResult(let re, let result):
            continuation.yield(.nlResult(re: re, result))

        case .error(let re, let err):
            continuation.yield(.hubError(re: re, err))
            if err.code == .auth || err.code == .protoVersion {
                shouldStayConnected = false
                await tearDownTransport(cancelReconnect: true, releaseHolds: true)
                continuation.yield(.connectionStateChanged(.failed(err.code.userGuidance)))
            }

        case .managementResult, .unknown:
            break
        }
    }

    private func handleDisconnect(reason: String) async {
        guard webSocketTask != nil else { return }
        await tearDownTransport(cancelReconnect: false, releaseHolds: false)
        clockSync.reset()

        guard shouldStayConnected else {
            continuation.yield(.connectionStateChanged(.disconnected))
            return
        }

        reconnectAttempt += 1
        continuation.yield(.connectionStateChanged(.reconnecting(attempt: reconnectAttempt, reason: reason)))

        // Target 300 ms initial reconnect (plan 7.2), capped exponential backoff up to 5 s.
        let delayMs: UInt64
        switch reconnectAttempt {
        case 1: delayMs = 300
        case 2: delayMs = 600
        case 3: delayMs = 1_200
        case 4: delayMs = 2_500
        default: delayMs = 5_000
        }

        reconnectTask?.cancel()
        reconnectTask = Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(delayMs))
            guard !Task.isCancelled, let self else { return }
            await self.openSocket()
        }
    }

    private func tearDownTransport(cancelReconnect: Bool, releaseHolds: Bool) async {
        if releaseHolds {
            for holdId in Array(activeHolds.keys) {
                await endHold(holdId: holdId)
            }
        } else {
            for (_, task) in activeHolds {
                task.cancel()
            }
            activeHolds.removeAll()
        }

        receiveTask?.cancel()
        receiveTask = nil
        pingTask?.cancel()
        pingTask = nil
        if cancelReconnect {
            reconnectTask?.cancel()
            reconnectTask = nil
        }
        webSocketTask?.cancel(with: .goingAway, reason: nil)
        webSocketTask = nil
        session?.invalidateAndCancel()
        session = nil
        trustDelegate = nil
        pendingPings.removeAll()
        isAuthenticated = false
    }

    private func describeTransportError(_ error: Error) -> String {
        if let mismatch = trustDelegate?.pinMismatch {
            return "Certificate pin mismatch (expected \(mismatch.expected.prefix(12))…)"
        }
        return error.localizedDescription
    }

    private func sendEnvelope<Body: Encodable>(_ envelope: HubEnvelope<Body>) async throws {
        guard let wsTask = webSocketTask else {
            throw HubClientError.notConnected
        }
        let text = try HubMessageCodec.encode(envelope)
        try await wsTask.send(.string(text))
    }

    // MARK: - Outbound Operations

    func sendPrewarm() async {
        guard webSocketTask != nil else { return }
        let env = HubEnvelope(t: "tv.prewarm", id: ULID.generate(), body: EmptyBody())
        try? await sendEnvelope(env)
    }

    @discardableResult
    func sendKey(_ key: LogicalKey, action: KeyAction, holdId: String?) async throws -> String {
        let id = ULID.generate()
        let env = HubEnvelope(
            t: "cmd.key",
            id: id,
            sentHubMs: clockSync.estimatedHubMs(),
            ttlMs: HubProtocolVersion.defaultKeyTTLMs,
            body: CmdKeyBody(key: key, action: action, holdId: holdId)
        )
        try await sendEnvelope(env)
        return id
    }

    /// Starts a press-and-hold sequence with 100 ms credit refreshes, 5 s max duration,
    /// and a 15-step safety cap for `volume_up` (plan 4.8 & HUB_API.md).
    func beginHold(_ key: LogicalKey) async throws -> String {
        let holdId = ULID.generate()
        _ = try await sendKey(key, action: .down, holdId: holdId)

        let maxTicks = key == .volumeUp ? 14 : 50 // 100ms * 50 = 5 s max; vol-up capped <= 15 total steps
        let holdTask = Task { [weak self] in
            for _ in 0..<maxTicks {
                try? await Task.sleep(for: .milliseconds(100))
                if Task.isCancelled { return }
                guard let self else { return }
                await self.sendHoldRefresh(holdId: holdId)
            }
            guard let self else { return }
            await self.endHold(holdId: holdId)
        }
        activeHolds[holdId] = holdTask
        return holdId
    }

    private func sendHoldRefresh(holdId: String) async {
        guard activeHolds[holdId] != nil else { return }
        let env = HubEnvelope(
            t: "cmd.key",
            id: ULID.generate(),
            sentHubMs: clockSync.estimatedHubMs(),
            ttlMs: HubProtocolVersion.defaultKeyTTLMs,
            body: CmdKeyBody(rawKey: nil, action: .hold, holdId: holdId)
        )
        try? await sendEnvelope(env)
    }

    func endHold(holdId: String) async {
        if let task = activeHolds.removeValue(forKey: holdId) {
            task.cancel()
        } else {
            return
        }
        let env = HubEnvelope(
            t: "cmd.key",
            id: ULID.generate(),
            sentHubMs: clockSync.estimatedHubMs(),
            ttlMs: HubProtocolVersion.defaultKeyTTLMs,
            body: CmdKeyBody(rawKey: nil, action: .up, holdId: holdId)
        )
        try? await sendEnvelope(env)
    }

    @discardableResult
    func sendTool(_ tool: String, args: [String: JSONValue]) async throws -> String {
        let id = ULID.generate()
        let env = HubEnvelope(
            t: "cmd.tool",
            id: id,
            sentHubMs: clockSync.estimatedHubMs(),
            ttlMs: HubProtocolVersion.defaultToolTTLMs,
            body: CmdToolBody(tool: tool, args: args)
        )
        try await sendEnvelope(env)
        return id
    }

    func openKeyboard() async throws {
        let env = HubEnvelope(t: "kbd.open", id: ULID.generate(), body: EmptyBody())
        try await sendEnvelope(env)
    }

    func closeKeyboard() async throws {
        let env = HubEnvelope(t: "kbd.close", id: ULID.generate(), body: EmptyBody())
        try await sendEnvelope(env)
    }

    func setKeyboardMethod(_ method: KeyboardMethod, remember: Bool) async throws {
        let env = HubEnvelope(
            t: "kbd.set_method",
            id: ULID.generate(),
            body: KbdSetMethodBody(method: method, remember: remember)
        )
        try await sendEnvelope(env)
    }

    @discardableResult
    func sendText(
        kbdSession: String,
        rev: Int,
        text: String,
        submit: Bool,
        secret: Bool,
        clearFirst: Bool
    ) async throws -> String {
        let id = ULID.generate()
        let env = HubEnvelope(
            t: "cmd.text",
            id: id,
            sentHubMs: clockSync.estimatedHubMs(),
            ttlMs: HubProtocolVersion.defaultToolTTLMs,
            body: CmdTextBody(
                kbdSession: kbdSession,
                rev: rev,
                text: text,
                submit: submit,
                secret: secret,
                clearFirst: clearFirst
            )
        )
        try await sendEnvelope(env)
        return id
    }

    func sendPointerMove(dx: Int, dy: Int) async {
        guard webSocketTask != nil else { return }
        let env = HubEnvelope(
            t: "cmd.pointer",
            id: ULID.generate(),
            sentHubMs: clockSync.estimatedHubMs(),
            ttlMs: HubProtocolVersion.defaultKeyTTLMs,
            body: CmdPointerBody(dx: dx, dy: dy)
        )
        try? await sendEnvelope(env)
    }

    @discardableResult
    func sendPointerClick() async throws -> String {
        let id = ULID.generate()
        let env = HubEnvelope(
            t: "cmd.pointer",
            id: id,
            sentHubMs: clockSync.estimatedHubMs(),
            ttlMs: HubProtocolVersion.defaultKeyTTLMs,
            body: CmdPointerBody(click: true)
        )
        try await sendEnvelope(env)
        return id
    }

    func sendListenStart(utt: String) async {
        guard webSocketTask != nil else { return }
        let env = HubEnvelope(t: "listen.start", id: ULID.generate(), body: ListenBody(utt: utt))
        try? await sendEnvelope(env)
    }

    func sendListenStop(utt: String) async {
        guard webSocketTask != nil else { return }
        let env = HubEnvelope(t: "listen.stop", id: ULID.generate(), body: ListenBody(utt: utt))
        try? await sendEnvelope(env)
    }

    @discardableResult
    func sendNLRequest(
        utt: String,
        text: String,
        source: NLSource,
        locale: String,
        partial: Bool
    ) async throws -> String {
        let id = ULID.generate()
        let env = HubEnvelope(
            t: "nl.request",
            id: id,
            sentHubMs: clockSync.estimatedHubMs(),
            ttlMs: HubProtocolVersion.defaultToolTTLMs,
            body: NLRequestBody(utt: utt, text: text, source: source, locale: locale, partial: partial)
        )
        try await sendEnvelope(env)
        return id
    }

    func sendNLFinal(utt: String, text: String) async throws {
        let env = HubEnvelope(
            t: "nl.final",
            id: ULID.generate(),
            body: NLFinalBody(utt: utt, text: text)
        )
        try await sendEnvelope(env)
    }

    func sendNLAnswer(promptId: String, choice: String) async throws {
        let env = HubEnvelope(
            t: "nl.answer",
            id: ULID.generate(),
            body: NLAnswerBody(promptId: promptId, choice: choice)
        )
        try await sendEnvelope(env)
    }

    func sendNLCancel(utt: String) async throws {
        let env = HubEnvelope(
            t: "nl.cancel",
            id: ULID.generate(),
            body: NLCancelBody(utt: utt)
        )
        try await sendEnvelope(env)
    }
}
