import Foundation

/// Full in-app simulated Hub + Samsung TV implementing `HubSessionProtocol` for Demo Mode,
/// App Review, and offline previews (plan 7.5).
public final class DemoHubSession: HubSessionProtocol, @unchecked Sendable {
    public let events: AsyncStream<HubSessionEvent>
    private let continuation: AsyncStream<HubSessionEvent>.Continuation
    private let actorImpl: DemoHubActor

    public init() {
        var cont: AsyncStream<HubSessionEvent>.Continuation!
        self.events = AsyncStream<HubSessionEvent>(bufferingPolicy: .bufferingNewest(128)) { c in
            cont = c
        }
        self.continuation = cont
        self.actorImpl = DemoHubActor(continuation: cont)
    }

    deinit {
        continuation.finish()
    }

    public func connect(endpoint: HubEndpoint, credential: String, deviceName: String) async {
        await actorImpl.connect(deviceName: deviceName)
    }

    public func disconnect() async {
        await actorImpl.disconnect()
    }

    public func sendPrewarm() async {
        await actorImpl.emitState()
    }

    @discardableResult
    public func sendKey(_ key: LogicalKey, action: KeyAction = .tap, holdId: String? = nil) async throws -> String {
        await actorImpl.sendKey(key, action: action, holdId: holdId)
    }

    public func beginHold(_ key: LogicalKey) async throws -> String {
        await actorImpl.beginHold(key)
    }

    public func endHold(holdId: String) async {
        await actorImpl.endHold(holdId: holdId)
    }

    @discardableResult
    public func sendTool(_ tool: String, args: [String: JSONValue] = [:]) async throws -> String {
        await actorImpl.sendTool(tool, args: args)
    }

    public func openKeyboard() async throws {
        await actorImpl.openKeyboard(trigger: .user, prefill: nil)
    }

    public func closeKeyboard() async throws {
        await actorImpl.closeKeyboard()
    }

    public func setKeyboardMethod(_ method: KeyboardMethod, remember: Bool) async throws {
        await actorImpl.setKeyboardMethod(method)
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
        await actorImpl.sendText(kbdSession: kbdSession, rev: rev, text: text, submit: submit, secret: secret)
    }

    public func sendPointerMove(dx: Int, dy: Int) async {
        // Coalesced, no reply per plan 8.2.
    }

    @discardableResult
    public func sendPointerClick() async throws -> String {
        await actorImpl.sendPointerClick()
    }

    public func sendListenStart(utt: String) async {}
    public func sendListenStop(utt: String) async {}

    @discardableResult
    public func sendNLRequest(
        utt: String,
        text: String,
        source: NLSource,
        locale: String,
        partial: Bool
    ) async throws -> String {
        await actorImpl.sendNLRequest(utt: utt, text: text, partial: partial)
    }

    public func sendNLFinal(utt: String, text: String) async throws {
        _ = await actorImpl.sendNLRequest(utt: utt, text: text, partial: false)
    }

    public func sendNLAnswer(promptId: String, choice: String) async throws {
        await actorImpl.sendNLAnswer(promptId: promptId, choice: choice)
    }

    public func sendNLCancel(utt: String) async throws {
        await actorImpl.sendNLCancel(utt: utt)
    }
}

private actor DemoHubActor {
    private let continuation: AsyncStream<HubSessionEvent>.Continuation

    private var power: PowerState = .on
    private var volume: Int = 22
    private var muted: Bool = false
    private var foregroundApp: String? = "111299001912" // YouTube
    private var currentInput: String? = "HDMI1"
    private var kbdOpen: Bool = false
    private var kbdMethod: KeyboardMethod = .networkText
    private var kbdSession: String = "demo_k1"
    private var lastUndoVolume: Int?
    private var pendingHighVolumePrompt: (promptId: String, utt: String, targetVolume: Int)?
    private var activeHoldTasks: [String: (key: LogicalKey, task: Task<Void, Never>, count: Int)] = [:]

    private let demoApps: [TVAppInfo] = Array(CuratedAppCatalog.defaultApps.prefix(8)) + [
        CuratedAppCatalog.defaultApps.last! // Internet (pointer-aware)
    ]

    private let demoInputs: [TVInputItem] = [
        TVInputItem(port: "HDMI1", label: "Apple TV", symbolName: "appletv.fill"),
        TVInputItem(port: "HDMI2", label: "PlayStation", symbolName: "gamecontroller.fill"),
        TVInputItem(port: "HDMI3", label: "Nintendo Switch", symbolName: "gamecontroller")
    ]

    init(continuation: AsyncStream<HubSessionEvent>.Continuation) {
        self.continuation = continuation
    }

    func connect(deviceName: String) async {
        continuation.yield(.connectionStateChanged(.connecting))
        let welcome = SessionWelcomeBody(
            proto: 1,
            hubId: "demo_hub",
            hubVersion: "0.1.0-demo",
            tvId: "demo_samsung_tv",
            role: .owner,
            deviceId: "demo_phone",
            hubMs: Int64(Date().timeIntervalSince1970 * 1000),
            caps: HubCapabilities(
                keys: LogicalKey.allCases.map(\.rawValue),
                tools: ["power", "set_volume", "adjust_volume", "mute", "switch_input", "launch_app", "list_apps", "search_app", "type_text", "media_control", "get_state"],
                volumeMode: "absolute",
                textMethods: ["network_text", "hid_typing"],
                pointer: true,
                tier2: true,
                inputs: demoInputs
            )
        )
        continuation.yield(.welcome(welcome))
        continuation.yield(.connectionStateChanged(.connected(hubId: "demo_hub", version: "0.1.0-demo", role: .owner)))
        continuation.yield(.roundTripUpdated(4))
        emitState()
    }

    func disconnect() async {
        for (_, item) in activeHoldTasks {
            item.task.cancel()
        }
        activeHoldTasks.removeAll()
        continuation.yield(.connectionStateChanged(.disconnected))
    }

    func emitState() {
        let snapshot = TVStateSnapshot(
            tvId: "demo_samsung_tv",
            power: StateField(value: power, source: "demo_sim", evidence: "strong", ageMs: 12),
            app: StateField(value: foregroundApp, source: "demo_sim", ageMs: 12),
            input: StateField(value: currentInput, source: "demo_cec", ageMs: 12),
            audioOutput: StateField(value: .tvSpeakers, source: "config", ageMs: 0),
            volume: StateField(value: volume, source: "upnp_sim", ageMs: 12),
            mute: StateField(value: muted, source: "upnp_sim", ageMs: 12),
            volumeMode: "absolute",
            channels: [
                "samsung_ws": ChannelHealth(state: "ok", deliveries: 42, failures: 0),
                "samsung_rest": ChannelHealth(state: "ok", deliveries: 18, failures: 0),
                "upnp": ChannelHealth(state: "ok", deliveries: 25, failures: 0),
                "executor": ChannelHealth(state: "ok", deliveries: 5, failures: 0)
            ],
            running: nil
        )
        continuation.yield(.stateUpdate(snapshot))
    }

    func sendKey(_ key: LogicalKey, action: KeyAction, holdId: String?) async -> String {
        let id = ULID.generate()
        var status: ResultStatus = .sentUnverified
        var detail = "Sent \(key.rawValue)"

        switch key {
        case .power:
            power = (power == .on) ? .standby : .on
            status = .verified
            detail = power == .on ? "TV turned on" : "TV placed in standby"
        case .powerOn:
            power = .on
            status = .verified
            detail = "TV turned on"
        case .powerOff:
            power = .standby
            status = .verified
            detail = "TV turned off"
        case .volumeUp:
            lastUndoVolume = volume
            volume = min(100, volume + 1)
            muted = false
            status = .verified
            detail = "Volume \(volume)"
        case .volumeDown:
            lastUndoVolume = volume
            volume = max(0, volume - 1)
            status = .verified
            detail = "Volume \(volume)"
        case .mute:
            muted.toggle()
            status = .verified
            detail = muted ? "Muted" : "Unmuted"
        case .home:
            foregroundApp = nil
            status = .sentUnverified
            detail = "Home pressed"
        default:
            status = .sentUnverified
        }

        emitState()
        continuation.yield(.cmdResult(
            re: id,
            CmdResultBody(status: status, channel: "samsung_ws", detail: detail, timingsMs: ["emitted": 6])
        ))
        return id
    }

    func beginHold(_ key: LogicalKey) async -> String {
        let holdId = ULID.generate()
        _ = await sendKey(key, action: .down, holdId: holdId)

        let maxRepeats = key == .volumeUp ? 14 : 25
        let task = Task { [weak self] in
            for _ in 0..<maxRepeats {
                try? await Task.sleep(for: .milliseconds(160))
                if Task.isCancelled { return }
                guard let self else { return }
                await self.applyHoldTick(holdId: holdId)
            }
            guard let self else { return }
            await self.endHold(holdId: holdId)
        }
        activeHoldTasks[holdId] = (key, task, 1)
        return holdId
    }

    private func applyHoldTick(holdId: String) {
        guard var entry = activeHoldTasks[holdId] else { return }
        entry.count += 1
        activeHoldTasks[holdId] = entry
        switch entry.key {
        case .volumeUp:
            volume = min(100, volume + 1)
            muted = false
            emitState()
        case .volumeDown:
            volume = max(0, volume - 1)
            emitState()
        default:
            break
        }
    }

    func endHold(holdId: String) async {
        guard let entry = activeHoldTasks.removeValue(forKey: holdId) else { return }
        entry.task.cancel()
        continuation.yield(.cmdResult(
            re: holdId,
            CmdResultBody(
                status: .sentUnverified,
                channel: "samsung_ws",
                detail: "Hold ended (\(entry.count) repeats)",
                data: ["repeats": .int(entry.count)]
            )
        ))
    }

    func sendTool(_ tool: String, args: [String: JSONValue]) async -> String {
        let id = ULID.generate()
        switch tool {
        case "list_apps":
            let appValues: [JSONValue] = demoApps.map { app in
                .object(["app_id": .string(app.appId), "name": .string(app.name)])
            }
            continuation.yield(.cmdResult(
                re: id,
                CmdResultBody(status: .verified, channel: "samsung_rest", detail: "Loaded \(demoApps.count) apps", data: ["apps": .array(appValues)])
            ))

        case "set_volume":
            if let level = args["level"]?.intValue {
                lastUndoVolume = volume
                volume = max(0, min(100, level))
                muted = false
                emitState()
                continuation.yield(.cmdResult(
                    re: id,
                    CmdResultBody(status: .verified, channel: "upnp", detail: "Volume is \(volume)")
                ))
            } else {
                continuation.yield(.cmdResult(re: id, CmdResultBody(status: .failed, detail: "Missing level")))
            }

        case "mute":
            if let on = args["on"]?.boolValue {
                muted = on
            } else {
                muted.toggle()
            }
            emitState()
            continuation.yield(.cmdResult(
                re: id,
                CmdResultBody(status: .verified, channel: "upnp", detail: muted ? "Muted" : "Unmuted")
            ))

        case "launch_app":
            let query = (args["app"]?.stringValue ?? "").lowercased()
            if let matched = demoApps.first(where: {
                $0.appId.lowercased() == query || $0.name.lowercased() == query
            }) {
                power = .on
                foregroundApp = matched.appId
                emitState()
                continuation.yield(.cmdResult(
                    re: id,
                    CmdResultBody(status: .verified, channel: "samsung_rest", detail: "\(matched.name) is open")
                ))
            } else if !query.isEmpty {
                power = .on
                foregroundApp = args["app"]?.stringValue
                emitState()
                continuation.yield(.cmdResult(
                    re: id,
                    CmdResultBody(status: .sentUnverified, channel: "samsung_rest", detail: "Launched \(args["app"]?.stringValue ?? "")")
                ))
            } else {
                continuation.yield(.cmdResult(re: id, CmdResultBody(status: .failed, detail: "Unknown app")))
            }

        case "switch_input":
            let source = args["source"]?.stringValue ?? "HDMI1"
            let matched = demoInputs.first(where: {
                $0.port.caseInsensitiveCompare(source) == .orderedSame ||
                $0.label.caseInsensitiveCompare(source) == .orderedSame
            })
            currentInput = matched?.port ?? source
            foregroundApp = nil
            emitState()
            continuation.yield(.cmdResult(
                re: id,
                CmdResultBody(status: .sentUnverified, channel: "samsung_ws", detail: "Switched to \(matched?.label ?? source)")
            ))

        case "power":
            let target = args["state"]?.stringValue ?? "on"
            power = (target == "off") ? .standby : .on
            emitState()
            continuation.yield(.cmdResult(
                re: id,
                CmdResultBody(status: .verified, channel: "cec", detail: power == .on ? "TV is on" : "TV is off")
            ))

        case "navigate_menu", "run_macro":
            continuation.yield(.cmdResult(
                re: id,
                CmdResultBody(status: .unsupported, detail: "Teach mode and custom macros are deferred in MVP.")
            ))

        default:
            continuation.yield(.cmdResult(
                re: id,
                CmdResultBody(status: .sentUnverified, channel: "samsung_ws", detail: "Ran \(tool)")
            ))
        }
        return id
    }

    func openKeyboard(trigger: KeyboardTrigger, prefill: String?) {
        kbdOpen = true
        kbdSession = "demo_\(ULID.generate().suffix(6))"
        continuation.yield(.kbdState(
            re: nil,
            KeyboardState(
                open: true,
                trigger: trigger,
                method: kbdMethod,
                reason: "Demo simulated keyboard",
                constraints: KeyboardConstraints(charset: "any", maxLen: 256),
                kbdSession: kbdSession,
                prefill: prefill
            )
        ))
    }

    func closeKeyboard() {
        kbdOpen = false
        continuation.yield(.kbdState(
            re: nil,
            KeyboardState(open: false, trigger: .user, method: kbdMethod, kbdSession: kbdSession)
        ))
    }

    func setKeyboardMethod(_ method: KeyboardMethod) {
        kbdMethod = (method == .auto) ? .networkText : method
        continuation.yield(.kbdState(
            re: nil,
            KeyboardState(
                open: kbdOpen,
                trigger: .user,
                method: kbdMethod,
                reason: "User selected \(kbdMethod.displayName)",
                constraints: KeyboardConstraints(charset: "any", maxLen: 256),
                kbdSession: kbdSession
            )
        ))
    }

    func sendText(kbdSession: String, rev: Int, text: String, submit: Bool, secret: Bool) -> String {
        let id = ULID.generate()
        let count = text.count
        continuation.yield(.cmdResult(
            re: id,
            CmdResultBody(
                status: .sentUnverified,
                channel: kbdMethod == .hidTyping ? "hid" : "samsung_ws",
                detail: submit ? "Submitted text" : (secret ? "Typed hidden text" : "Typed \(count) characters"),
                typed: count,
                of: count
            )
        ))
        return id
    }

    func sendPointerClick() -> String {
        let id = ULID.generate()
        continuation.yield(.cmdResult(
            re: id,
            CmdResultBody(status: .sentUnverified, channel: "hid", detail: "Pointer click")
        ))
        return id
    }

    func sendNLRequest(utt: String, text: String, partial: Bool) async -> String {
        let id = ULID.generate()
        let lower = text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()

        if partial {
            return id
        }

        if lower == "undo", let prev = lastUndoVolume {
            let old = volume
            volume = prev
            lastUndoVolume = old
            emitState()
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: "Set volume back to \(prev)")))
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(
                    utt: utt,
                    status: .verified,
                    text: "Volume restored to \(prev)",
                    steps: [NLStepOutcome(n: 1, status: .verified, channel: "upnp")],
                    timingsMs: ["route": 1, "total": 25]
                )
            ))
            return id
        }

        // Loudness guard demo (plan 6.7): > 60 or jump > 30 asks confirmation via nl.confirm.
        if let volMatch = parseVolumeNumber(lower) {
            if volMatch > 60 || (volMatch - volume) > 30 {
                let promptId = "demo_p_\(ULID.generate().suffix(6))"
                pendingHighVolumePrompt = (promptId, utt, volMatch)
                continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: "Set volume to \(volMatch)")))
                continuation.yield(.nlPrompt(
                    kind: .confirm,
                    re: id,
                    NLPromptBody(
                        utt: utt,
                        promptId: promptId,
                        text: "Raise volume from \(volume) to \(volMatch)?",
                        options: ["yes", "no"],
                        expiresMs: 30_000
                    )
                ))
                return id
            }
            let previous = volume
            lastUndoVolume = previous
            volume = max(0, min(100, volMatch))
            muted = false
            emitState()
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: "Set volume to \(volume)")))
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(
                    utt: utt,
                    status: .verified,
                    text: "Volume is \(volume)",
                    steps: [NLStepOutcome(n: 1, status: .verified, channel: "upnp")],
                    timingsMs: ["route": 1, "total": 30],
                    undo: NLUndoDescriptor(text: "undo", understood: "Set volume back to \(previous)")
                )
            ))
            return id
        }

        if lower.contains("mute") {
            let wantMute = !lower.contains("unmute")
            muted = wantMute
            emitState()
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: wantMute ? "Mute TV" : "Unmute TV")))
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(
                    utt: utt,
                    status: .verified,
                    text: wantMute ? "TV muted" : "TV unmuted",
                    steps: [NLStepOutcome(n: 1, status: .verified, channel: "upnp")],
                    timingsMs: ["route": 1, "total": 20]
                )
            ))
            return id
        }

        if lower.contains("what") && lower.contains("playing") {
            let appName = CuratedAppCatalog.displayName(for: foregroundApp, apps: demoApps) ?? "Home screen"
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: "Check TV state")))
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(
                    utt: utt,
                    status: .verified,
                    text: "I can't see the screen. Foreground: \(appName), volume \(volume)\(muted ? " (muted)" : "").",
                    timingsMs: ["route": 1, "total": 12]
                )
            ))
            return id
        }

        if lower.hasPrefix("search ") {
            let query = text.dropFirst(7).trimmingCharacters(in: .whitespaces)
            foregroundApp = "111299001912"
            emitState()
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 2, understood: "Open YouTube and search \"\(query)\"")))
            continuation.yield(.nlPlan(NLPlanBody(utt: utt, steps: [
                NLPlanStep(n: 1, summary: "Launch YouTube"),
                NLPlanStep(n: 2, summary: "Open keyboard with query")
            ])))
            continuation.yield(.nlProgress(NLProgressBody(utt: utt, n: 1, status: "verified")))
            openKeyboard(trigger: .flow, prefill: query)
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(
                    utt: utt,
                    status: .sentUnverified,
                    text: "Opened YouTube and prepared keyboard for \"\(query)\"",
                    steps: [
                        NLStepOutcome(n: 1, status: .verified, channel: "samsung_rest"),
                        NLStepOutcome(n: 2, status: .sentUnverified, channel: "samsung_ws")
                    ],
                    timingsMs: ["route": 2, "total": 140]
                )
            ))
            return id
        }

        if let matchedApp = demoApps.first(where: { lower.contains($0.name.lowercased()) }) {
            power = .on
            foregroundApp = matchedApp.appId
            emitState()
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: "Open \(matchedApp.name)")))
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(
                    utt: utt,
                    status: .verified,
                    text: "\(matchedApp.name) is open",
                    steps: [NLStepOutcome(n: 1, status: .verified, channel: "samsung_rest")],
                    timingsMs: ["route": 1, "total": 45]
                )
            ))
            return id
        }

        if let matchedInput = demoInputs.first(where: { lower.contains($0.label.lowercased()) || lower.contains($0.port.lowercased()) }) {
            currentInput = matchedInput.port
            foregroundApp = nil
            emitState()
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: "Switch to \(matchedInput.label)")))
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(
                    utt: utt,
                    status: .sentUnverified,
                    text: "Switched to \(matchedInput.label) (\(matchedInput.port))",
                    steps: [NLStepOutcome(n: 1, status: .sentUnverified, channel: "samsung_ws")],
                    timingsMs: ["route": 1, "total": 35]
                )
            ))
            return id
        }

        if lower.contains("turn off") || lower.contains("power off") {
            power = .standby
            emitState()
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: "Turn off TV")))
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(utt: utt, status: .verified, text: "TV placed in standby", timingsMs: ["route": 1, "total": 40])
            ))
            return id
        }

        if lower.contains("turn on") || lower.contains("power on") {
            power = .on
            emitState()
            continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 1, understood: "Turn on TV")))
            continuation.yield(.nlResult(
                re: id,
                NLResultBody(utt: utt, status: .verified, text: "TV is on", timingsMs: ["route": 1, "total": 40])
            ))
            return id
        }

        continuation.yield(.nlRoute(NLRouteBody(utt: utt, tier: 2, understood: "Demo simulated command")))
        continuation.yield(.nlResult(
            re: id,
            NLResultBody(
                utt: utt,
                status: .unsupported,
                text: "Demo mode supports volume, mute, power, apps (Netflix, YouTube, Internet…), inputs (PlayStation, Apple TV), and search.",
                timingsMs: ["route": 2, "total": 20]
            )
        ))
        return id
    }

    func sendNLAnswer(promptId: String, choice: String) async {
        guard let pending = pendingHighVolumePrompt, pending.promptId == promptId else { return }
        pendingHighVolumePrompt = nil
        if choice.lowercased() == "yes" {
            let prev = volume
            lastUndoVolume = prev
            volume = max(0, min(100, pending.targetVolume))
            muted = false
            emitState()
            continuation.yield(.nlResult(
                re: nil,
                NLResultBody(
                    utt: pending.utt,
                    status: .verified,
                    text: "Volume is \(volume)",
                    steps: [NLStepOutcome(n: 1, status: .verified, channel: "upnp")],
                    undo: NLUndoDescriptor(text: "undo", understood: "Set volume back to \(prev)")
                )
            ))
        } else {
            continuation.yield(.nlResult(
                re: nil,
                NLResultBody(
                    utt: pending.utt,
                    status: .cancelled,
                    reason: .user,
                    text: "Volume change cancelled"
                )
            ))
        }
    }

    func sendNLCancel(utt: String) async {
        pendingHighVolumePrompt = nil
        continuation.yield(.nlResult(
            re: nil,
            NLResultBody(utt: utt, status: .cancelled, reason: .user, text: "Cancelled")
        ))
    }

    private func parseVolumeNumber(_ text: String) -> Int? {
        guard text.contains("volume") || text.contains("vol ") else { return nil }
        let digits = text.split { !$0.isNumber }
        if let first = digits.first, let num = Int(first) {
            return num
        }
        return nil
    }
}
