import Foundation
import RemoteTVKit

/// Standalone SwiftPM verification runner that exercises all RemoteTVKit unit & integration tests
/// using only macOS Command Line Tools (no Xcode / XCTest / Swift Testing framework required).
@main
struct RemoteTVKitVerifier {
    static func main() async {
        var passed = 0
        var failed = 0

        func run(_ name: String, _ block: () async throws -> Void) async {
            do {
                try await block()
                passed += 1
                print("PASS  \(name)")
            } catch {
                failed += 1
                print("FAIL  \(name): \(error)")
            }
        }

        func expect(_ condition: Bool, _ message: String = "Assertion failed") throws {
            if !condition {
                throw VerificationFailure(message: message)
            }
        }

        await run("ULID format, ordering, and validation") {
            let id = ULID.generate()
            try expect(id.count == 26, "Expected 26 chars, got \(id.count)")
            try expect(ULID.isValid(id), "Generated ULID invalid")
            let earlier = ULID.generate(timestamp: Date(timeIntervalSince1970: 1_700_000_000))
            let later = ULID.generate(timestamp: Date(timeIntervalSince1970: 1_700_000_100))
            try expect(earlier.prefix(10) < later.prefix(10), "Expected monotonic timestamp prefix")
            try expect(!ULID.isValid("01JE7Q8ZK3V5M0C9T2W4X6Y8AI"), "I must be rejected")
            try expect(!ULID.isValid("81JE7Q8ZK3V5M0C9T2W4X6Y8AB"), "First char > 7 must be rejected")
            try expect(ULID.isValid("01JE7Q8ZK3V5M0C9T2W4X6Y8AB"), "Known valid ULID failed")
        }

        await run("Pairing QR parse, round-trip, default port, and IPv6 formatting") {
            let uri = "rtv://pair?h=hub_3f2a&a=192.168.1.20&p=8443&c=AbCdEf1234567890-_&s=Zm9vYmFyYmF6cXV4MTIzNA"
            let payload = try PairingQRPayload.parse(uri)
            try expect(payload.hubId == "hub_3f2a")
            try expect(payload.address == "192.168.1.20")
            try expect(payload.port == 8443)
            try expect(payload.certSha256 == "AbCdEf1234567890-_")
            try expect(payload.secret == "Zm9vYmFyYmF6cXV4MTIzNA")
            try expect(try PairingQRPayload.parse(payload.toURIString()) == payload)

            let defaultPort = try PairingQRPayload.parse("rtv://pair?h=h1&a=h1.local&c=pin&s=sec")
            try expect(defaultPort.port == 8443)

            // Exact console output of a real hub (TLS on): `c` is lowercase hex SHA-256 of the cert DER.
            let realQR = "rtv://pair?h=hub_dd6953&a=10.0.0.47&p=28443&c=0d22015e2e1c46ce64d73b37aa62e2ba9fdbba6c9a8227ec29a2fa4ef2a01882&s=6x_KqPV9KF0k-eXU9REjqQ"
            let real = try PairingQRPayload.parse(realQR)
            try expect(real.port == 28443 && real.secret == "6x_KqPV9KF0k-eXU9REjqQ")
            try expect(real.certSha256 == "0d22015e2e1c46ce64d73b37aa62e2ba9fdbba6c9a8227ec29a2fa4ef2a01882")
            try expect(real.endpoint.useTLS && real.endpoint.certSha256Pin == real.certSha256)

            // A `--no-tls` hub prints `c=` with an empty value: plain HTTP/WS, no pin.
            let noTLS = try PairingQRPayload.parse("rtv://pair?h=hub_dd6953&a=10.0.0.47&p=28443&c=&s=6x_KqPV9KF0k-eXU9REjqQ")
            try expect(!noTLS.endpoint.useTLS && noTLS.endpoint.certSha256Pin == nil)
            try expect(try noTLS.endpoint.httpURL(path: "/v1/health").absoluteString == "http://10.0.0.47:28443/v1/health")
            var missingC = false
            do { _ = try PairingQRPayload.parse("rtv://pair?h=h&a=1.2.3.4&s=x") } catch { missingC = true }
            try expect(missingC, "A QR without any c parameter must be rejected")

            let ipv6 = HubEndpoint(host: "fd00::1", port: 8443, useTLS: true)
            try expect(try ipv6.httpURL(path: "/v1/health").absoluteString == "https://[fd00::1]:8443/v1/health")
            try expect(try ipv6.webSocketURL().absoluteString == "wss://[fd00::1]:8443/v1/ws")
        }

        await run("HUB_API.md session.welcome, state.update, nl.result, kbd.state, nl.confirm codec") {
            let welcomeJSON = """
            {"v":1,"t":"session.welcome","re":"01JE7Q8ZK3V5M0C9T2W4X6Y8AA","body":{
                "proto":1,"hub_id":"hub_3f2a","hub_version":"0.1.0","tv_id":"tv_01",
                "role":"owner","device_id":"dev_8c1d2e","hub_ms":1796400000123,
                "caps":{
                    "keys":["power","volume_up"],
                    "tools":["power","set_volume"],
                    "volume_mode":"absolute",
                    "text_methods":["network_text"],
                    "pointer":false,
                    "tier2":true,
                    "inputs":[{"port":"HDMI1","label":"PlayStation"}]
                }
            }}
            """
            guard case .sessionWelcome(_, let welcome) = try HubMessageCodec.decode(welcomeJSON) else {
                throw VerificationFailure(message: "Failed to decode session.welcome")
            }
            try expect(welcome.hubId == "hub_3f2a")
            try expect(welcome.caps?.inputs.first?.label == "PlayStation")

            let stateJSON = """
            {"v":1,"t":"state.update","body":{
                "tv_id":"tv_01",
                "power":{"value":"on","source":"samsung_rest","evidence":"strong","age_ms":420},
                "app":{"value":"3201907018807","source":"hub_launch","age_ms":9000},
                "input":{"value":null,"source":null,"age_ms":null},
                "audio_output":{"value":"tv_speakers","source":"config","age_ms":0},
                "volume":{"value":18,"source":"upnp","age_ms":420},
                "mute":{"value":false,"source":"upnp","age_ms":420},
                "volume_mode":"absolute",
                "channels":{"samsung_ws":"ok","samsung_rest":"ok","upnp":"ok","executor":"absent"},
                "running":{"request_id":"req_1","device_name":"Pat's iPhone","step":2}
            }}
            """
            guard case .stateUpdate(let state) = try HubMessageCodec.decode(stateJSON) else {
                throw VerificationFailure(message: "Failed to decode state.update")
            }
            try expect(state.power?.value == .on)
            try expect(state.power?.evidence == "strong")
            try expect(state.volume?.value == 18)
            try expect(state.supportsAbsoluteVolume)
            try expect(state.running?.step == "Step 2")

            let nlResultJSON = """
            {"v":1,"t":"nl.result","re":"01JE7Q8ZK3V5M0C9T2W4X6Y8AG","body":{
                "utt":"u7","status":"verified","text":"Volume is 20",
                "steps":[{"n":1,"status":"verified","channel":"upnp","detail":"volume 20"}],
                "timings_ms":{"route":1,"total":180},
                "undo":{"text":"undo","understood":"Set volume back to 12"}
            }}
            """
            guard case .nlResult(_, let nlRes) = try HubMessageCodec.decode(nlResultJSON) else {
                throw VerificationFailure(message: "Failed to decode nl.result")
            }
            try expect(nlRes.summaryText == "Volume is 20")
            try expect(nlRes.undo?.text == "undo")
            try expect(nlRes.undo?.displayLabel == "Set volume back to 12")

            let kbdJSON = """
            {"v":1,"t":"kbd.state","body":{
                "open":true,"trigger":"flow","method":"network_text",
                "reason":"no USB keyboard on this hub",
                "constraints":{"charset":"any","max_len":256},
                "kbd_session":"k3","prefill":"lo-fi beats"
            }}
            """
            guard case .kbdState(_, let kbd) = try HubMessageCodec.decode(kbdJSON) else {
                throw VerificationFailure(message: "Failed to decode kbd.state")
            }
            try expect(kbd.prefill == "lo-fi beats")

            let huge = String(repeating: "A", count: 70_000)
            let oversized = HubEnvelope(t: "cmd.text", id: ULID.generate(), body: CmdTextBody(kbdSession: "k1", rev: 1, text: huge))
            var threwOversized = false
            do { _ = try HubMessageCodec.encode(oversized) } catch { threwOversized = true }
            try expect(threwOversized, "Must reject frames > 64 KiB")
        }

        await run("Certificate SHA-256 pin: hub hex format, base64/base64url equivalents, constant-time match") {
            // Hub: hashlib.sha256(der).hexdigest(). SHA-256("abc") vector.
            let hex = CertificatePinning.sha256Hex(derData: Data("abc".utf8))
            try expect(hex == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "Unexpected digest: \(hex)")
            let b64url = CertificatePinning.sha256Base64URL(derData: Data("abc".utf8))
            try expect(b64url == "ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0", "Unexpected digest: \(b64url)")
            try expect(CertificatePinning.normalizePin(b64url) == hex)
            try expect(CertificatePinning.normalizePin(hex.uppercased()) == hex)
            try expect(CertificatePinning.pinsMatch(hex, b64url))
            try expect(CertificatePinning.pinsMatch("ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=", hex))
            try expect(CertificatePinning.pinsMatch("BA:78:16:BF:8F:01:CF:EA:41:41:40:DE:5D:AE:22:23:B0:03:61:A3:96:17:7A:9C:B4:10:FF:61:F2:00:15:AD", hex))
            try expect(!CertificatePinning.pinsMatch(hex, "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ae"))
            try expect(!CertificatePinning.pinsMatch("", ""))
        }

        await run("Real hub frames: every captured WS frame and HTTP body decodes with the Kit codecs") {
            var counts: [String: Int] = [:]
            for raw in RealHubFixtures.wsFrames {
                let msg: IncomingHubMessage
                do { msg = try HubMessageCodec.decode(raw) } catch {
                    throw VerificationFailure(message: "decode threw for \(raw.prefix(120)): \(error)")
                }
                switch msg {
                case .sessionWelcome(let re, let w):
                    try expect(re != nil && w.role == .owner && w.deviceId?.hasPrefix("dev_") == true)
                    try expect(w.caps?.keys.contains("volume_up") == true && w.caps?.keys.contains("power_on") == true)
                    try expect(w.caps?.tools.contains("set_volume") == true && w.caps?.tools.contains("ask_user") == false)
                    try expect(w.caps?.volumeMode == "absolute" && w.caps?.textMethods == ["network_text"])
                    counts["welcome", default: 0] += 1
                case .stateUpdate(let st):
                    try expect(st.tvId == "tv_01" && st.power?.value == .on && st.power?.evidence == "strong")
                    try expect(st.audioOutput?.value == .tvSpeakers && st.volume?.value != nil && st.mute?.value != nil)
                    try expect(st.input?.value == nil && st.input?.ageMs == nil && st.supportsAbsoluteVolume)
                    try expect(st.running == nil)
                    counts["state", default: 0] += 1
                case .pong(let re, let p):
                    try expect(re != nil && p.hubMs > 1_700_000_000_000)
                    counts["pong", default: 0] += 1
                case .cmdResult(let re, let r):
                    try expect(re != nil)
                    if r.data?["taps"] != nil {
                        // hold `up` reply
                        try expect(r.channel == nil && r.data?["repeats"]?.intValue == 1 && r.data?["taps"]?.intValue == 2)
                        counts["hold_up", default: 0] += 1
                    }
                    if case .array(let apps)? = r.data?["apps"] {
                        try expect(apps.count == 7)
                        counts["list_apps", default: 0] += 1
                    }
                    if r.data?["mute"] != nil {
                        try expect(r.data?["mute"]?.boolValue == false, "JSON false must decode as .bool")
                        counts["mute", default: 0] += 1
                    }
                    if r.typed == 5 && r.of == 5 {
                        counts["cmd_text", default: 0] += 1
                    }
                    if r.reason == .superseded {
                        try expect(r.status == .cancelled && r.typed == 0 && r.of == 2)
                        counts["superseded", default: 0] += 1
                    }
                case .kbdState(_, let k):
                    try expect(k.method == .networkText && k.constraints?.maxLen == 256 && k.kbdSession != nil)
                    if k.trigger == .flow {
                        try expect(k.open && k.prefill == "lofi beats" && k.kbdSession == "k2")
                        counts["kbd_flow", default: 0] += 1
                    }
                    counts["kbd", default: 0] += 1
                case .nlRoute(let r):
                    try expect(!r.utt.isEmpty && (r.tier == 1 || r.tier == 2))
                case .nlPlan(let p):
                    try expect(p.steps.first?.n == 1)
                case .nlProgress(let p):
                    try expect(p.n == 1)
                case .nlPrompt(let kind, let re, let body):
                    try expect(re != nil && body.expiresMs == 30_000 && body.utt != nil)
                    if kind == .confirm {
                        try expect(body.options == ["yes", "no"] && body.utt == "u3")
                    } else {
                        try expect(kind == .ask && body.options.isEmpty && body.utt == "u5")
                    }
                    counts[kind.rawValue, default: 0] += 1
                case .nlResult(let re, let r):
                    try expect(re != nil && r.utt != nil)
                    if r.utt == "u1" {
                        try expect(r.status == .verified && r.undo?.text == "undo" && r.steps?.first?.channel == "upnp")
                    }
                    if r.utt == "u5" { try expect(r.status == .needsConfirmation) }
                    if r.utt == "zzz" { try expect(r.status == .cancelled && r.reason == .user) }
                    counts["nl.result", default: 0] += 1
                case .error(let re, let e):
                    try expect(re != nil && e.code != .unknown && !e.msg.isEmpty)
                    counts[e.code.rawValue, default: 0] += 1
                case .nlEarly, .managementResult, .unknown:
                    throw VerificationFailure(message: "unexpected decode for \(raw.prefix(120))")
                }
            }
            try expect(counts["welcome"] == 1 && counts["state"] == 2 && counts["pong"] == 1, "counts: \(counts)")
            try expect(counts["hold_up"] == 1 && counts["list_apps"] == 1 && counts["mute"] == 2, "counts: \(counts)")
            try expect(counts["cmd_text"] == 1 && counts["superseded"] == 1 && counts["kbd_flow"] == 1 && counts["kbd"] == 4, "counts: \(counts)")
            try expect(counts["nl.confirm"] == 1 && counts["nl.ask"] == 1 && counts["nl.result"] == 7, "counts: \(counts)")
            try expect(counts["E_BAD_REQUEST"] == 2 && counts["E_NOT_FOUND"] == 1 && counts["E_EXPIRED"] == 1 && counts["E_AUTH"] == 1, "counts: \(counts)")

            func body(_ key: String) throws -> (Int, Data) {
                guard let (status, text) = RealHubFixtures.http[key] else {
                    throw VerificationFailure(message: "missing http fixture \(key)")
                }
                return (status, Data(text.utf8))
            }
            let dec = JSONDecoder()
            let health = try dec.decode(HealthResponse.self, from: try body("health").1)
            try expect(health.pairingOpen && health.version == "0.1.0")
            try expect(CertificatePinning.pinsMatch(health.certSha256 ?? "", "0d22015e2e1c46ce64d73b37aa62e2ba9fdbba6c9a8227ec29a2fa4ef2a01882"))
            let pair = try dec.decode(PairResponse.self, from: try body("pair").1)
            try expect(pair.role == .owner && pair.tvId == "tv_01" && pair.fullCredential.count == 43)
            let full = try dec.decode(TVStateSnapshot.self, from: try body("state_full").1)
            try expect(full.volumeMode == "absolute" && full.channels != nil)
            let quickState = try dec.decode(TVStateSnapshot.self, from: try body("state_quick").1)
            try expect(quickState.volume?.value == 12 && quickState.app == nil && quickState.volumeMode == nil)
            let apps = try dec.decode(AppsListResponse.self, from: try body("apps").1)
            try expect(apps.apps.first?.name == "Netflix")
            for key in ["quick_mute_toggle", "quick_play"] {
                let (status, data) = try body(key)
                let q = try dec.decode(QuickResponse.self, from: data)
                try expect(status == 200 && q.state?.volume == 12 && q.state?.mute == true)
            }
            let (badStatus, badData) = try body("quick_mute_on")
            let badErr = try dec.decode(HubErrorBody.self, from: badData)
            try expect(badStatus == 400 && badErr.code == .badRequest)
            let (originStatus, originData) = try body("health_foreign_origin")
            try expect(originStatus == 403 && (try dec.decode(HubErrorBody.self, from: originData)).code == .forbidden)
            for key in ["command_key", "command_tool", "command_text"] {
                let r = try dec.decode(NLResultBody.self, from: try body(key).1)
                try expect(r.status.isSuccessLike)
            }

            // Every quick action the app can send is in the hub's accepted list (Coordinator.quick).
            let hubQuick: Set<String> = ["mute_toggle", "play_pause", "pause", "play", "volume_up", "volume_down"]
            try expect(QuickAction.allCases.allSatisfy { hubQuick.contains($0.rawValue) })
        }

        await run("HubClockSync ping/pong RTT/2 estimate") {
            let clock = BoxedClock(now: 10_000)
            let sync = HubClockSync(monotonicNowMs: { clock.now })
            try expect(sync.estimatedHubMs() == nil)
            sync.seed(hubMs: 1_700_000_000_000)
            clock.now = 10_040
            let rtt = sync.recordPong(hubMs: 1_700_000_000_050, pingSentMonotonicMs: 10_000)
            try expect(rtt == 40)
            try expect(sync.estimatedHubMs() == 1_700_000_000_070)
            clock.now = 10_290
            try expect(sync.estimatedHubMs() == 1_700_000_000_320)
        }

        await run("EarlyCommitMatcher closed set and 150 ms stability gate") {
            try expect(EarlyCommitMatcher.match("Volume up!") == .volumeUp)
            try expect(EarlyCommitMatcher.match("pause") == .pause)
            try expect(EarlyCommitMatcher.match("volume 20") == nil)
            try expect(EarlyCommitMatcher.match("open netflix") == nil)
            try expect(EarlyCommitMatcher.match("ok") == nil)

            var tracker = PartialStabilityTracker()
            tracker.recordPartial("mute", nowMs: 1_000)
            try expect(tracker.earlySafeCommand(atReleaseMs: 1_100) == nil)
            try expect(tracker.earlySafeCommand(atReleaseMs: 1_150) == .mute)
        }

        await run("Keychain unlock policy & QuickActionRunner fail-closed when locked") {
            let creds = InMemoryCredentialStore()
            let settingsStore = InMemorySettingsStore(initial: SharedHubSettings(
                endpoint: HubEndpoint(host: "192.168.1.20", port: 8443, useTLS: true, certSha256Pin: "pin"),
                hubId: "hub_1",
                unlockPolicy: .allowWhileLocked
            ))
            try creds.saveFullCredential("full_tok", hubId: "hub_1")
            try creds.saveQuickCredential("quick_tok", hubId: "hub_1", policy: .allowWhileLocked)

            creds.simulatedDeviceLocked = true
            try expect(try creds.loadQuickCredential(hubId: "hub_1") == "quick_tok")

            creds.simulatedDeviceLocked = false
            try creds.updateQuickCredentialPolicy(.requireUnlock, hubId: "hub_1")
            creds.simulatedDeviceLocked = true

            let runner = QuickActionRunner(credentialStore: creds, settingsStore: settingsStore)
            var gotLockedError = false
            do {
                _ = try await runner.execute(action: .muteToggle)
            } catch let e as HubClientError where e == .lockedKeychainUnavailable {
                gotLockedError = true
            }
            try expect(gotLockedError, "QuickActionRunner must fail closed with lockedKeychainUnavailable")
        }

        await run("RemoteStore Demo Mode end-to-end (volume, undo, loudness confirm, search keyboard prefill)") {
            let creds = InMemoryCredentialStore()
            let settingsStore = InMemorySettingsStore()
            let counter = AtomicCount()
            let store = await MainActor.run {
                RemoteStore(
                    credentialStore: creds,
                    settingsStore: settingsStore,
                    onReloadControls: { counter.inc() }
                )
            }

            await store.enableDemoMode(deviceName: "Verify iPhone")
            try await Task.sleep(for: .milliseconds(60))

            let connected = await MainActor.run { store.connectionState.isConnected }
            let startVol = await MainActor.run { store.tvState.volume?.value }
            try expect(connected, "Expected DemoHubSession connected")
            try expect(startVol == 22, "Expected initial demo volume 22")

            await store.submitNaturalLanguage("volume 30", source: .typed)
            try await Task.sleep(for: .milliseconds(60))
            let vol30 = await MainActor.run { store.tvState.volume?.value }
            let undo = await MainActor.run { store.latestOutcome?.undo }
            try expect(vol30 == 30, "Expected volume 30")
            try expect(undo != nil, "Expected undo descriptor")

            if let undo {
                await store.runUndo(undo)
                try await Task.sleep(for: .milliseconds(60))
                let restored = await MainActor.run { store.tvState.volume?.value }
                try expect(restored == 22, "Expected volume restored to 22")
            }

            await store.submitNaturalLanguage("volume 85", source: .speech)
            try await Task.sleep(for: .milliseconds(60))
            let promptKind = await MainActor.run { store.activePrompt?.kind }
            try expect(promptKind == .confirm, "Expected loudness guard nl.confirm")

            await store.answerPrompt(choice: "yes")
            try await Task.sleep(for: .milliseconds(60))
            let vol85 = await MainActor.run { store.tvState.volume?.value }
            try expect(vol85 == 85, "Expected confirmed volume 85")

            await store.submitNaturalLanguage("search lo-fi beats", source: .typed)
            try await Task.sleep(for: .milliseconds(60))
            let kbdShown = await MainActor.run { store.isKeyboardSheetPresented }
            let kbdText = await MainActor.run { store.keyboardText }
            try expect(kbdShown && kbdText == "lo-fi beats", "Expected search flow to open keyboard with prefill")

            try await MainActor.run {
                try store.setUnlockPolicy(.requireUnlock)
            }
            try expect(counter.value >= 1, "Expected ControlCenter reload callback")
            await store.disconnectSession()
        }

        print("\nSummary: \(passed) passed, \(failed) failed")
        if failed > 0 {
            Foundation.exit(1)
        }
    }
}

private struct VerificationFailure: Error, CustomStringConvertible {
    let message: String
    var description: String { message }
}

private final class BoxedClock: @unchecked Sendable {
    private let lock = NSLock()
    private var _now: Int64
    init(now: Int64) { _now = now }
    var now: Int64 {
        get { lock.withLock { _now } }
        set { lock.withLock { _now = newValue } }
    }
}

private final class AtomicCount: @unchecked Sendable {
    private let lock = NSLock()
    private var _value = 0
    func inc() { lock.withLock { _value += 1 } }
    var value: Int { lock.withLock { _value } }
}

// Generated from frames captured against a real hub (python -m remotetv --fake-tv, TLS on)
// by the iOS protocol audit. Exact server output; do not hand-edit the JSON.

enum RealHubFixtures {
    /// Every WebSocket text frame the hub sent during the capture (state.update trimmed to 2).
    static let wsFrames: [String] = [
        #"{"v":1,"t":"session.welcome","re":"01JAUDIT000000000000000007","body":{"proto":1,"hub_id":"hub_dd6953","hub_version":"0.1.0","tv_id":"tv_01","role":"owner","device_id":"dev_e4c7b1","hub_ms":1796453638677,"caps":{"keys":["0","1","2","3","4","5","6","7","8","9","back","backspace","channel_down","channel_up","down","exit","fast_forward","guide","hdmi","hdmi1","hdmi2","hdmi3","hdmi4","home","info","left","menu","mute","ok","pause","play","play_pause","power","power_off","power_on","rewind","right","settings","source","stop","tools","tv","up","volume_down","volume_up"],"tools":["adjust_volume","get_state","launch_app","list_apps","media_control","mute","navigate_menu","power","press_keys","run_macro","search_app","set_channel","set_volume","switch_input","type_text"],"volume_mode":"absolute","text_methods":["network_text"],"pointer":false,"tier2":true,"inputs":[],"components":{"tv":"fake","planner":"remotetv.ai.config.build_planner","executor":"none"}}}}"#,
        #"{"v":1,"t":"state.update","body":{"tv_id":"tv_01","power":{"value":"on","source":"tv","age_ms":28544,"evidence":"strong"},"app":{"value":null,"source":null,"age_ms":null},"input":{"value":null,"source":null,"age_ms":null},"audio_output":{"value":"tv_speakers","source":"config","age_ms":28557},"volume":{"value":20,"source":"upnp","age_ms":6},"mute":{"value":true,"source":"upnp","age_ms":2},"volume_mode":"absolute","channels":{"samsung_ws":"connected","samsung_rest":"unknown","upnp":"unknown","executor":"absent"},"running":null}}"#,
        #"{"v":1,"t":"state.update","body":{"tv_id":"tv_01","power":{"value":"on","source":"tv","age_ms":246,"evidence":"strong"},"app":{"value":null,"source":null,"age_ms":null},"input":{"value":null,"source":null,"age_ms":null},"audio_output":{"value":"tv_speakers","source":"config","age_ms":28804},"volume":{"value":20,"source":"upnp","age_ms":246},"mute":{"value":true,"source":"upnp","age_ms":246},"volume_mode":"absolute","channels":{"samsung_ws":"connected","samsung_rest":"unknown","upnp":"unknown","executor":"absent"},"running":null}}"#,
        #"{"v":1,"t":"pong","re":"01JAUDIT000000000000000008","body":{"hub_ms":1796453639679}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000009","body":{"status":"sent_unverified","channel":"samsung_ws","detail":"","timings_ms":{"queued":0,"emitted":0}}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000010","body":{"status":"sent_unverified","channel":"samsung_ws","detail":"","timings_ms":{"queued":0,"emitted":0}}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000014","body":{"status":"sent_unverified","channel":null,"data":{"repeats":1,"taps":2}}}"#,
        #"{"v":1,"t":"error","re":"01JAUDIT000000000000000015","body":{"code":"E_BAD_REQUEST","msg":"unknown key 'red'","retryable":false}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000016","body":{"status":"verified","channel":null,"detail":"7 apps","data":{"apps":[{"app_id":"3201907018807","name":"Netflix"},{"app_id":"111299001912","name":"YouTube"},{"app_id":"3201910019365","name":"Prime Video"},{"app_id":"3201901017640","name":"Disney+"},{"app_id":"3201606009684","name":"Spotify"},{"app_id":"3201807016597","name":"Apple TV"},{"app_id":"3201512006963","name":"Plex"}]},"timings_ms":{"total":0}}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000017","body":{"status":"verified","channel":"samsung_ws","detail":"unmuted","data":{"mute":false},"timings_ms":{"total":51}}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000018","body":{"status":"verified","channel":"upnp","detail":"unmuted","data":{"mute":false},"timings_ms":{"total":0}}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000019","body":{"status":"verified","channel":null,"detail":"TV is already on","timings_ms":{"total":0}}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000020","body":{"status":"verified","channel":"samsung_rest","detail":"Netflix is open","data":{"app_id":"3201907018807"},"timings_ms":{"total":0}}}"#,
        #"{"v":1,"t":"error","re":"01JAUDIT000000000000000021","body":{"code":"E_NOT_FOUND","msg":"step 1: unknown app 'NoSuchApp'","retryable":false}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000022","body":{"status":"sent_unverified","channel":"samsung_ws","detail":""}}"#,
        #"{"v":1,"t":"kbd.state","re":"01JAUDIT000000000000000023","body":{"open":true,"trigger":"user","method":"network_text","reason":"no USB keyboard on this hub; uses the TV's on-screen keyboard","constraints":{"charset":"any","max_len":256},"kbd_session":"k1"}}"#,
        #"{"v":1,"t":"kbd.state","re":"01JAUDIT000000000000000024","body":{"open":true,"trigger":"user","method":"network_text","reason":"chosen on the phone","constraints":{"charset":"any","max_len":256},"kbd_session":"k1"}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000025","body":{"status":"sent_unverified","channel":"samsung_ws","detail":"","data":{"typed":5,"of":5},"typed":5,"of":5,"kbd_session":"k1"}}"#,
        #"{"v":1,"t":"cmd.result","re":"01JAUDIT000000000000000026","body":{"status":"cancelled","channel":null,"detail":"superseded","reason":"superseded","typed":0,"of":2,"kbd_session":"k1"}}"#,
        #"{"v":1,"t":"kbd.state","re":"01JAUDIT000000000000000027","body":{"open":false,"trigger":"user","method":"network_text","reason":"chosen on the phone","constraints":{"charset":"any","max_len":256},"kbd_session":"k1"}}"#,
        #"{"v":1,"t":"nl.route","re":"01JAUDIT000000000000000028","body":{"utt":"u1","tier":1,"understood":"Set volume to 20"}}"#,
        #"{"v":1,"t":"nl.plan","re":"01JAUDIT000000000000000028","body":{"utt":"u1","steps":[{"n":1,"summary":"Set volume to 20"}]}}"#,
        #"{"v":1,"t":"nl.progress","re":"01JAUDIT000000000000000028","body":{"utt":"u1","n":1,"status":"verified"}}"#,
        #"{"v":1,"t":"nl.result","re":"01JAUDIT000000000000000028","body":{"utt":"u1","status":"verified","text":"volume 20","steps":[{"n":1,"status":"verified","channel":"upnp","detail":"volume 20"}],"timings_ms":{"route":0,"total":1},"undo":{"text":"undo","understood":"Set volume back to 19"}}}"#,
        #"{"v":1,"t":"nl.route","re":"01JAUDIT000000000000000029","body":{"utt":"u2","tier":1,"understood":"Set volume back to 19"}}"#,
        #"{"v":1,"t":"nl.plan","re":"01JAUDIT000000000000000029","body":{"utt":"u2","steps":[{"n":1,"summary":"Set volume to 19"}]}}"#,
        #"{"v":1,"t":"nl.progress","re":"01JAUDIT000000000000000029","body":{"utt":"u2","n":1,"status":"verified"}}"#,
        #"{"v":1,"t":"nl.result","re":"01JAUDIT000000000000000029","body":{"utt":"u2","status":"verified","text":"volume 19","steps":[{"n":1,"status":"verified","channel":"upnp","detail":"volume 19"}],"timings_ms":{"route":0,"total":0},"undo":{"text":"undo","understood":"Set volume back to 20"}}}"#,
        #"{"v":1,"t":"nl.route","re":"01JAUDIT000000000000000030","body":{"utt":"u3","tier":1,"understood":"Set volume to 85"}}"#,
        #"{"v":1,"t":"nl.plan","re":"01JAUDIT000000000000000030","body":{"utt":"u3","steps":[{"n":1,"summary":"Set volume to 85"}]}}"#,
        #"{"v":1,"t":"nl.confirm","re":"01JAUDIT000000000000000030","body":{"prompt_id":"p_1_ce97","text":"Set volume to 85 (now 19)?","options":["yes","no"],"expires_ms":30000,"utt":"u3"}}"#,
        #"{"v":1,"t":"nl.progress","re":"01JAUDIT000000000000000030","body":{"utt":"u3","n":1,"status":"verified"}}"#,
        #"{"v":1,"t":"nl.result","re":"01JAUDIT000000000000000030","body":{"utt":"u3","status":"verified","text":"volume 85","steps":[{"n":1,"status":"verified","channel":"upnp","detail":"volume 85"}],"timings_ms":{"route":0,"total":1},"undo":{"text":"undo","understood":"Set volume back to 19"}}}"#,
        #"{"v":1,"t":"nl.route","re":"01JAUDIT000000000000000032","body":{"utt":"u4","tier":1,"understood":"Search YouTube for \"lofi beats\""}}"#,
        #"{"v":1,"t":"nl.plan","re":"01JAUDIT000000000000000032","body":{"utt":"u4","steps":[{"n":1,"summary":"Search YouTube for \"lofi beats\""}]}}"#,
        #"{"v":1,"t":"kbd.state","re":"01JAUDIT000000000000000032","body":{"open":true,"trigger":"flow","method":"network_text","reason":"no USB keyboard on this hub; uses the TV's on-screen keyboard","constraints":{"charset":"any","max_len":256},"kbd_session":"k2","prefill":"lofi beats"}}"#,
        #"{"v":1,"t":"nl.progress","re":"01JAUDIT000000000000000032","body":{"utt":"u4","n":1,"status":"sent_unverified"}}"#,
        #"{"v":1,"t":"nl.result","re":"01JAUDIT000000000000000032","body":{"utt":"u4","status":"sent_unverified","text":"Opened YouTube. No search recipe yet: type \"lofi beats\" with the keyboard","steps":[{"n":1,"status":"sent_unverified","channel":"samsung_rest","detail":"Opened YouTube. No search recipe yet: type \"lofi beats\" with the keyboard"}],"timings_ms":{"route":0,"total":0}}}"#,
        #"{"v":1,"t":"nl.route","re":"01JAUDIT000000000000000033","body":{"utt":"u5","tier":2,"understood":"Thinking\u2026"}}"#,
        #"{"v":1,"t":"nl.ask","re":"01JAUDIT000000000000000033","body":{"prompt_id":"p_2_afde","text":"The offline assistant doesn't know that one. Try a button, or configure an AI provider.","options":[],"expires_ms":30000,"utt":"u5"}}"#,
        #"{"v":1,"t":"nl.route","re":"01JAUDIT000000000000000033","body":{"utt":"u5","tier":2,"understood":"Thinking\u2026"}}"#,
        #"{"v":1,"t":"nl.result","re":"01JAUDIT000000000000000033","body":{"utt":"u5","status":"needs_confirmation","text":"The offline assistant doesn't know that one. Try a button, or configure an AI provider.","steps":[],"timings_ms":{"route":0,"plan":1,"total":1},"question":"The offline assistant doesn't know that one. Try a button, or configure an AI provider.","options":[]}}"#,
        #"{"v":1,"t":"nl.route","re":"01JAUDIT000000000000000035","body":{"utt":"u6","tier":1,"understood":"Set volume to 12"}}"#,
        #"{"v":1,"t":"nl.plan","re":"01JAUDIT000000000000000035","body":{"utt":"u6","steps":[{"n":1,"summary":"Set volume to 12"}]}}"#,
        #"{"v":1,"t":"nl.progress","re":"01JAUDIT000000000000000035","body":{"utt":"u6","n":1,"status":"verified"}}"#,
        #"{"v":1,"t":"nl.result","re":"01JAUDIT000000000000000035","body":{"utt":"u6","status":"verified","text":"volume 12","steps":[{"n":1,"status":"verified","channel":"upnp","detail":"volume 12"}],"timings_ms":{"route":0,"total":0},"undo":{"text":"undo","understood":"Set volume back to 85"}}}"#,
        #"{"v":1,"t":"nl.result","re":"01JAUDIT000000000000000037","body":{"utt":"zzz","status":"cancelled","reason":"user","steps":[]}}"#,
        #"{"v":1,"t":"error","re":"01JAUDIT000000000000000038","body":{"code":"E_BAD_REQUEST","msg":"unknown type 'bogus.type'","retryable":false}}"#,
        #"{"v":1,"t":"error","re":"01JAUDIT000000000000000039","body":{"code":"E_EXPIRED","msg":"expired 1796453660733 ms before it could run","retryable":false}}"#,
        #"{"v": 1, "t": "error", "body": {"code": "E_AUTH", "msg": "missing, unknown or revoked credential", "retryable": false}, "re": "01JBAD"}"#,
    ]

    /// HTTP bodies keyed by call: (status, body).
    static let http: [String: (Int, String)] = [
        "health": (200, #"{"hub_id": "hub_dd6953", "version": "0.1.0", "pairing_open": true, "cert_sha256": "0d22015e2e1c46ce64d73b37aa62e2ba9fdbba6c9a8227ec29a2fa4ef2a01882"}"#),
        "pair": (200, #"{"device_id": "dev_e4c7b1", "role": "owner", "full_credential": "rIfzkLCEv-pQ5jTr-3_fIXSXdrRZvC46XTkNbq04-hY", "quick_credential": "SbdUBsnltdlnbvM5YajGca5xvdvvxywYYD8lXVXvLmg", "hub_id": "hub_dd6953", "tv_id": "tv_01"}"#),
        "state_full": (200, #"{"tv_id": "tv_01", "power": {"value": "on", "source": "tv", "age_ms": 28230, "evidence": "strong"}, "app": {"value": null, "source": null, "age_ms": null}, "input": {"value": null, "source": null, "age_ms": null}, "audio_output": {"value": "tv_speakers", "source": "config", "age_ms": 28244}, "volume": {"value": 12, "source": "upnp", "age_ms": 28230}, "mute": {"value": false, "source": "upnp", "age_ms": 28230}, "volume_mode": "absolute", "channels": {"samsung_ws": "connected", "samsung_rest": "unknown", "upnp": "unknown", "executor": "absent"}, "running": null}"#),
        "state_quick": (200, #"{"tv_id": "tv_01", "power": {"value": "on", "source": "tv", "age_ms": 28231, "evidence": "strong"}, "volume": {"value": 12, "source": "upnp", "age_ms": 28231}, "mute": {"value": false, "source": "upnp", "age_ms": 28231}}"#),
        "apps": (200, #"{"apps": [{"app_id": "3201907018807", "name": "Netflix"}, {"app_id": "111299001912", "name": "YouTube"}, {"app_id": "3201910019365", "name": "Prime Video"}, {"app_id": "3201901017640", "name": "Disney+"}, {"app_id": "3201606009684", "name": "Spotify"}, {"app_id": "3201807016597", "name": "Apple TV"}, {"app_id": "3201512006963", "name": "Plex"}]}"#),
        "quick_mute_toggle": (200, #"{"status": "verified", "state": {"mute": true, "volume": 12}}"#),
        "quick_mute_on": (400, #"{"code": "E_BAD_REQUEST", "msg": "unknown quick action 'mute_on'", "retryable": false}"#),
        "quick_play": (200, #"{"status": "sent_unverified", "state": {"mute": true, "volume": 12}}"#),
        "command_key": (200, #"{"status": "sent_unverified", "channel": "samsung_ws", "detail": "", "timings_ms": {"queued": 0, "emitted": 151}}"#),
        "command_tool": (200, #"{"status": "verified", "channel": "upnp", "detail": "volume 20", "data": {"volume": 20, "before": 12}, "timings_ms": {"total": 0}}"#),
        "command_text": (200, #"{"utt": "01JAUDIT000000000000000006", "status": "verified", "text": "muted", "steps": [{"n": 1, "status": "verified", "channel": "upnp", "detail": "muted"}], "timings_ms": {"route": 2, "total": 2}, "undo": {"text": "undo", "understood": "Unmute"}}"#),
        "health_foreign_origin": (403, #"{"code": "E_FORBIDDEN", "msg": "cross-origin requests are refused", "retryable": false}"#),
    ]
}
