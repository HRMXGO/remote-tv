// RemoteTVCoreVerifier: runs without Xcode (Command Line Tools only).
//   swift run RemoteTVCoreVerifier                       unit checks (+ on-device model if available)
//   swift run RemoteTVCoreVerifier --sim-base 18500      + integration against `python -m sim --port-base 18500`
//   swift run RemoteTVCoreVerifier --fm-live             also run the Apple FM planner on sample requests
import Foundation
import RemoteTVCore
#if canImport(FoundationModels)
import FoundationModels
#endif

nonisolated(unsafe) var passed = 0
nonisolated(unsafe) var failed = 0

func check(_ cond: @autoclosure () -> Bool, _ name: String, _ detail: @autoclosure () -> String = "") {
    if cond() { passed += 1; print("  ok   \(name)") }
    else { failed += 1; print("  FAIL \(name) \(detail())") }
}

func section(_ s: String) { print("\n== \(s)") }

let args = CommandLine.arguments
func argValue(_ flag: String) -> String? {
    guard let i = args.firstIndex(of: flag), i + 1 < args.count else { return nil }
    return args[i + 1]
}

func tempDefaults() -> UserDefaults {
    let name = "rtv.verifier.\(UUID().uuidString)"
    let d = UserDefaults(suiteName: name)!
    d.removePersistentDomain(forName: name)
    return d
}

// MARK: - Unit checks

section("JSONValue")
do {
    let v = try JSONValue.parse(#"{"b":true,"n":null,"i":20,"d":1.5,"a":["x"],"o":{"k":"v"}}"#)
    check(v["i"] == .int(20), "integer stays integer")
    check(v["b"] == .bool(true), "bool stays bool")
    check(v["n"] == .null, "null")
    check(v.jsonString == #"{"a":["x"],"b":true,"d":1.5,"i":20,"n":null,"o":{"k":"v"}}"#, "sorted compact output", v.jsonString)
} catch { check(false, "JSONValue parse", "\(error)") }

section("Hex / fingerprints")
let fpHex = String(repeating: "ab", count: 32)
check(Hex.normalizeFingerprint(fpHex.uppercased()) == fpHex, "upper hex")
check(Hex.normalizeFingerprint(stride(from: 0, to: 64, by: 2).map { i -> String in
    let s = fpHex.index(fpHex.startIndex, offsetBy: i); return String(fpHex[s..<fpHex.index(s, offsetBy: 2)]) }
    .joined(separator: ":")) == fpHex, "colon hex")
let b64url = Data(repeating: 0xAB, count: 32).base64EncodedString()
    .replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
check(Hex.normalizeFingerprint(b64url) == fpHex, "base64url")
check(Hex.normalizeFingerprint("abcd") == nil, "short rejected")
check(Hex.sha256(Data("abc".utf8)) == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "sha256 vector")

section("Samsung URL")
let ep = TVEndpoint(host: "192.168.1.20", clientName: "RemoteTV")
let url = ep.remoteURL(token: "12345678")?.absoluteString ?? ""
check(url == "wss://192.168.1.20:8002/api/v2/channels/samsung.remote.control?name=UmVtb3RlVFY=&token=12345678", "wss url", url)
check(TVEndpoint(host: "h", port: 8001, tls: false).remoteURL(token: "x")?.absoluteString.contains("token") == false,
      "plain ws carries no token")

section("Quick actions")
check(QuickAction.muteToggle.samsungKey(lastMediaKey: nil) == "KEY_MUTE", "mute → KEY_MUTE")
check(QuickAction.playPause.samsungKey(lastMediaKey: nil) == "KEY_PAUSE", "play/pause first press pauses")
check(QuickAction.playPause.samsungKey(lastMediaKey: "KEY_PAUSE") == "KEY_PLAY", "play/pause alternates")
do {
    let d = tempDefaults()
    let lim = QuickRateLimiter()
    let t0 = Date()
    var refused = 0
    for i in 0..<6 { if lim.admit(.volumeUp, now: t0.addingTimeInterval(Double(i)), defaults: d) != nil { refused += 1 } }
    check(refused == 1, "6th volume-up in a minute refused", "\(refused)")
    check(lim.admit(.volumeUp, now: t0.addingTimeInterval(61), defaults: d) == nil, "window slides after 60 s")
    let d2 = tempDefaults()
    var r2 = 0
    for i in 0..<31 { if lim.admit(.muteToggle, now: t0.addingTimeInterval(Double(i) / 10), defaults: d2) != nil { r2 += 1 } }
    check(r2 == 1, "31st action in a minute refused", "\(r2)")
}

section("Secret key policy")
check(SecretKeys.access(for: "tv.token.1.2.3.4", requireUnlock: false) == .sharedAfterFirstUnlock, "TV token shared after first unlock")
check(SecretKeys.access(for: "tv.token.1.2.3.4", requireUnlock: true) == .sharedWhenUnlocked, "require unlock → when unlocked")
check(SecretKeys.access(for: "gadget.pin.1.2.3.4", requireUnlock: false) == .privateWhenUnlocked, "gadget pin private")

section("Gadget BLE codec")
do {
    let info = try GadgetCodec.decodeInfo(Data(#"{"id":"rtvg-3f2a9c","fw":"0.1.0","proto":[1],"caps":{"kbd":true,"cec":false},"pin_sha256":"\#(fpHex.uppercased())","port":7878}"#.utf8))
    check(info.pinSHA256 == fpHex, "pin normalized")
    check(info.shortPin == "ABAB-ABAB", "short pin", info.shortPin)
    check(info.caps["kbd"] == true && info.port == 7878, "caps/port")
    let w = try GadgetWiFiCredentials(ssid: "Home", psk: "password123").encoded()
    check(String(decoding: w, as: UTF8.self) == #"{"psk":"password123","ssid":"Home"}"#, "wifi payload", String(decoding: w, as: UTF8.self))
    check((try? GadgetWiFiCredentials(ssid: "", psk: "password123").encoded()) == nil, "empty ssid refused")
    check((try? GadgetWiFiCredentials(ssid: "x", psk: "short").encoded()) == nil, "short psk refused")
    check((try? GadgetWiFiCredentials(ssid: "open", psk: "").encoded()) != nil, "open network allowed")
    let st = try GadgetCodec.decodeStatus(Data(#"{"state":"failed","err":"auth"}"#.utf8))
    check(st.state == .failed && st.userMessage == "Wrong Wi-Fi password", "status decode")
    check((try? GadgetCodec.decodeInfo(Data(#"{"id":"x","fw":"0","proto":[1],"caps":{},"pin_sha256":"abcd","port":1}"#.utf8))) == nil,
          "bad pin rejected")
    // The firmware's own info_json shape (extra "keys" field) decodes.
    let fwInfo = try GadgetCodec.decodeInfo(Data(#"{"id":"rtvg-3f2a9c","fw":"0.1.0","proto":[1],"caps":{"kbd":true,"consumer":true,"mouse":true,"ir_tx":true,"cec":false,"wol":true},"pin_sha256":"\#(fpHex)","port":7878,"keys":1}"#.utf8))
    check(fwInfo.caps["wol"] == true, "firmware info_json decodes")
    let ck = GadgetClientKey.generate()
    check(ck.key.count == 64 && ck.kid.count <= 16 && ck.kid.hasPrefix("ios-"), "client key: 256-bit, kid ≤ 16", ck.kid)
    check(GadgetClientKey.generate().key != ck.key, "client keys are random")
    let keyJSON = String(decoding: try GadgetClientKey(kid: "ios-a", key: String(repeating: "0", count: 64)).encoded(), as: UTF8.self)
    check(keyJSON == #"{"key":"0000000000000000000000000000000000000000000000000000000000000000","kid":"ios-a"}"#, "key payload", keyJSON)
    let auth = GadgetAuth.helloAuth(keyHex: Hex.encode(Data((0..<32).map { UInt8($0) })), kid: "ios-test", nonce: "n1")
    check(auth == "573ffc09420ebd989e961b8428db215ab08e4eb61fda6daadcee8dd1d572785f", "hello HMAC = Python hmac vector", auth ?? "nil")
    let st2 = try GadgetCodec.decodeStatus(Data(#"{"state":"idle","port":7878,"key":"ok"}"#.utf8))
    check(st2.key == "ok", "status key result")
} catch { check(false, "gadget codec", "\(error)") }

section("Tool specs")
let specs = ReferenceToolSpecs.all
check(specs.count == 16, "16 tools (8.3)", "\(specs.count)")
let pk = specs.first { $0.name == "press_keys" }!
check(pk.propertyNames == ["keys", "repeat", "interval_ms"], "required order")
check(pk.completeArguments(["keys": .array([.string("KEY_UP")])])["repeat"] == .null, "missing nullable → null")
let la = specs.first { $0.name == "launch_app" }!
check(JSONValue.object(la.completeArguments(["app": .string("Netflix")])).jsonString == #"{"app":"Netflix","content":null}"#,
      "reserved content filled with null")

#if canImport(FoundationModels)
if #available(macOS 26.0, *) {
    section("Foundation Models schema conversion")
    for s in specs {
        do { _ = try JSONSchemaConverter.generationSchema(for: s); check(true, "schema \(s.name)") }
        catch { check(false, "schema \(s.name)", "\(error)") }
    }
    let gc = try? GeneratedContent(json: #"{"level":20,"on":"toggle","keys":["KEY_UP"],"x":1.5}"#)
    if let gc {
        let j = JSONSchemaConverter.json(from: gc)
        check(j["level"] == .int(20) && j["on"] == .string("toggle") && j["x"] == .double(1.5), "GeneratedContent → JSON", j.jsonString)
    }
    let n1 = FoundationModelsPlanner.normalize([.init(name: "get_state", argsJSON: "{}"), .init(name: "ask_user", argsJSON: "{}"),
                                                .init(name: "launch_app", argsJSON: "{}")])
    check(n1.map(\.name) == ["ask_user"], "normalize: ask_user stands alone")
    let n2 = FoundationModelsPlanner.normalize([.init(name: "get_state", argsJSON: "{}"), .init(name: "set_volume", argsJSON: "{}")])
    check(n2.map(\.name) == ["set_volume"], "normalize: get_state preamble dropped")
    check(FoundationModelsPlanner.normalize([.init(name: "get_state", argsJSON: "{}")]).map(\.name) == ["get_state"],
          "normalize: lone get_state kept")
    let (avail, why) = FoundationModelsPlanner.availability()
    print("  info Apple Intelligence on this Mac: \(avail ? "available" : "unavailable (\(why))")")
}
#endif

// MARK: - Live on-device model (optional)

#if canImport(FoundationModels)
if args.contains("--fm-live"), #available(macOS 26.0, *) {
    section("Foundation Models live planning (this Mac's on-device model)")
    if !FoundationModelsPlanner.availability().available {
        print("  skip: \(FoundationModelsPlanner.availability().reason)")
    } else {
        let system = (try? String(contentsOfFile: argValue("--system-file") ?? "", encoding: .utf8))
            ?? "You turn one spoken or typed request into calls to the TV-control tools. You control one Samsung TV."
        let cases: [(String, String)] = [
            ("set the volume to 20", "set_volume"),
            ("open netflix", "launch_app"),
            ("pause", "media_control"),
            ("press up three times", "press_keys"),
            ("what's the weather tomorrow", "ask_user"),
            ("turn it up a bit", "adjust_volume"),
            ("put on youtube and search for lofi beats", "search_app"),
            ("switch to hdmi 2", "switch_input"),
        ]
        let apps = #"[{"id":"3201907018807","name":"Netflix"},{"id":"111299001912","name":"YouTube"}]"#
        var hits = 0
        for (utt, expected) in cases {
            let user = "<tv_data>\n{\"state\":{\"power\":\"on\",\"volume\":12,\"muted\":false,\"foreground_app\":\"unknown\",\"input\":\"unknown\"},\"apps\":\(apps),\"inputs\":[\"HDMI1\",\"HDMI2\",\"TV\"],\"paths\":[],\"macros\":[]}\n</tv_data>\n<request>\n\"\(utt)\"\n</request>"
            do {
                let r = try await FoundationModelsPlanner().plan(system: system, user: user, tools: specs, repairError: nil, timeoutMs: 15000)
                let names = r.calls.map(\.name)
                print("  info \(utt) → \(r.calls.map { "\($0.name)\($0.argsJSON)" }) [\(r.elapsedMs) ms] text=\(r.text.prefix(80))")
                if names.contains(expected) { hits += 1 } else { print("  miss fm: \(utt) → expected \(expected), got \(names)") }
            } catch {
                print("  miss fm: \(utt) → \(error)")
            }
        }
        // A quality measurement, not a pass/fail test: the brain validates every plan anyway.
        print("  score Apple FM first-round tool choice: \(hits)/\(cases.count)")
    }
}
#endif

// MARK: - Integration with the Python Samsung simulator

func simGET(_ base: Int, _ path: String) async throws -> [String: Any] {
    let (data, _) = try await URLSession.shared.data(from: URL(string: "http://127.0.0.1:\(base)\(path)")!)
    return (try JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
}

func simPOST(_ base: Int, _ path: String, _ body: [String: Any] = [:]) async throws {
    var req = URLRequest(url: URL(string: "http://127.0.0.1:\(base)\(path)")!)
    req.httpMethod = "POST"
    req.httpBody = try JSONSerialization.data(withJSONObject: body)
    req.setValue("application/json", forHTTPHeaderField: "Content-Type")
    _ = try await URLSession.shared.data(for: req)
}

if let baseText = argValue("--sim-base"), let base = Int(baseText) {
    section("Samsung simulator integration (port base \(base))")
    let wss = TVEndpoint(host: "127.0.0.1", port: base + 2, tls: true, clientName: "RemoteTV-ios-verifier")
    do {
        let state0 = try await simGET(base, "/_sim/state")
        let simCert = state0["cert_sha256"] as? String
        check(simCert != nil, "sim reports cert sha256")

        // 0. REST probe (name, MAC for Wake-on-LAN).
        let info = try await SamsungTVProbe.probe(host: "127.0.0.1", restPort: base + 1)
        check(!info.name.isEmpty && info.wifiMac != nil, "REST probe: \(info.name), mac \(info.wifiMac ?? "nil")")

        // 1. No token → the quick path refuses to pair from a system surface.
        do {
            _ = try await SamsungQuickRemote(endpoint: wss, token: nil, pinnedCertSHA256: nil).send(keys: ["KEY_MUTE"])
            check(false, "no token refused")
        } catch let e as QuickRemoteError { check(e == .notPaired, "no token refused", "\(e)") }

        // 2. First connection (as the app's pairing would): Allow (sim auto) → token + cert learned.
        let first = try await SamsungQuickRemote(endpoint: wss, token: nil, pinnedCertSHA256: nil, timeout: 5)
            .send(keys: ["KEY_VOLUP"], requireToken: false)
        check(first.newToken != nil, "token issued on Allow", "\(first)")
        check(first.certSHA256 == simCert, "TOFU cert = sim DER sha256", "\(first.certSHA256 ?? "nil") vs \(simCert ?? "nil")")
        let token = first.newToken ?? ""

        // 3. Pinned + token: mute toggles.
        let muted0 = (try await simGET(base, "/_sim/state"))["muted"] as? Bool ?? false
        let r = try await SamsungQuickRemote(endpoint: wss, token: token, pinnedCertSHA256: simCert).send(keys: ["KEY_MUTE"])
        check(r.status == "sent_unverified", "status sent_unverified")
        try await Task.sleep(nanoseconds: 200_000_000)
        let muted1 = (try await simGET(base, "/_sim/state"))["muted"] as? Bool ?? false
        check(muted1 != muted0, "KEY_MUTE reached the TV", "\(muted0) → \(muted1)")

        // 4. Wrong pin → fail closed.
        do {
            _ = try await SamsungQuickRemote(endpoint: wss, token: token, pinnedCertSHA256: fpHex).send(keys: ["KEY_MUTE"])
            check(false, "wrong pin refused")
        } catch let e as QuickRemoteError {
            if case .certificateMismatch = e { check(true, "wrong pin refused (certificateMismatch)") }
            else { check(false, "wrong pin refused", "\(e)") }
        }
        let muted2 = (try await simGET(base, "/_sim/state"))["muted"] as? Bool ?? false
        check(muted2 == muted1, "no key delivered on pin failure")

        // 5. QuickActionService end to end with shared settings and stores.
        let d = tempDefaults()
        SharedTVSettings(tvHost: "127.0.0.1", tvWsPort: base + 2, tvTls: true, tvClientName: "RemoteTV-ios-verifier").save(to: d)
        let store = MemorySecretStore([SecretKeys.tvToken(host: "127.0.0.1"): token])
        let svc = QuickActionService(secrets: store, defaults: d)
        let vol0 = (try await simGET(base, "/_sim/state"))["volume"] as? Int ?? -1
        var sent = 0
        for _ in 0..<6 { if case .sent = await svc.perform(.volumeUp) { sent += 1 } }
        try await Task.sleep(nanoseconds: 200_000_000)
        let vol1 = (try await simGET(base, "/_sim/state"))["volume"] as? Int ?? -1
        check(sent == 5, "service: 5 of 6 volume-ups sent (cap)", "\(sent)")
        check(vol1 - vol0 == 5, "sim volume +5", "\(vol0) → \(vol1)")
        check(store.get(SecretKeys.tvCertPin(host: "127.0.0.1")) == simCert, "service learned the pin on first use")
        if case .sent = await svc.perform(.playPause) { check(true, "play/pause sent") } else { check(false, "play/pause sent") }
        check(d.string(forKey: "quick.last_media_key") == "KEY_PAUSE", "last media key remembered")

        // 6. Token revoked and TV denies → unauthorized, nothing pressed.
        try await simPOST(base, "/_sim/tokens/clear")
        try await simPOST(base, "/_sim/pairing", ["mode": "deny"])
        let outcome = await svc.perform(.muteToggle)
        check(outcome == .refused(QuickRemoteError.unauthorized.description), "revoked token → refused", "\(outcome)")
        try await simPOST(base, "/_sim/pairing", ["mode": "auto"])

        // 7. TV in standby → unreachable, quickly.
        try await simPOST(base, "/_sim/power", ["state": "standby"])
        let t0 = Date()
        let off = await QuickActionService(secrets: MemorySecretStore([SecretKeys.tvToken(host: "127.0.0.1"): "x"]), defaults: d)
            .perform(.pause)
        let ms = Int(Date().timeIntervalSince(t0) * 1000)
        if case .refused(let why) = off { check(why.contains("not reachable"), "standby → not reachable (\(ms) ms)", why) }
        else { check(false, "standby → refused") }
        try await simPOST(base, "/_sim/power", ["state": "on"])
    } catch {
        check(false, "simulator integration", "\(error)")
    }
}

// MARK: - Executor over TLS with the gadget key pin (mock executor behind Tools/exec_tls_proxy.py)

func execHello(_ s: NWRawSocket) async throws -> JSONValue? {
    let req = #"{"k":"req","id":"01JE7Q8ZK3V5M0C9T2W4X6Y8AB","seq":1,"op":"hello","ttl_ms":1500,"a":{"proto":[1],"nonce":"ios-verifier"}}"#
    try await s.write(ExecFraming.wrap(Data(req.utf8)))
    var buf = Data()
    guard let frame = try await ExecFraming.readFrame(s, buffer: &buf) else { return nil }
    return try JSONValue.parse(String(decoding: frame, as: UTF8.self))
}

if let portText = argValue("--exec-tls"), let port = Int(portText), let pin = argValue("--exec-pin") {
    section("Executor TLS + SPKI pin (port \(port))")
    do {
        let s = try await NWRawSocket.open(host: "127.0.0.1", port: port, tls: true, pinSHA256: pin, timeoutMs: 3000)
        check(s.peerPinSHA256 == Hex.normalizeFingerprint(pin), "pinned TLS connect; peer SPKI pin matches")
        let hello = try await execHello(s)
        check(hello?["ok"] == .bool(true), "hello ok over pinned TLS", hello?.jsonString ?? "nil")
        check(hello?["r"]?["caps"]?.objectValue != nil, "hello returns caps")
        // A tap on the consumer interface (mute) after hello, seq 2.
        let tap = #"{"k":"req","id":"01JE7Q8ZK3V5M0C9T2W4X6Y8AC","seq":2,"op":"hid.key","ttl_ms":1500,"a":{"iface":"consumer","usage":226,"mods":0,"action":"tap"}}"#
        try await s.write(ExecFraming.wrap(Data(tap.utf8)))
        var buf = Data()
        let r = try await ExecFraming.readFrame(s, buffer: &buf).map { try JSONValue.parse(String(decoding: $0, as: UTF8.self)) }
        check(r?["id"] == .string("01JE7Q8ZK3V5M0C9T2W4X6Y8AC") && r?["k"] == .string("res"), "hid.key answered", r?.jsonString ?? "nil")
        s.close()
    } catch { check(false, "pinned TLS connect", "\(error)") }

    do {
        _ = try await NWRawSocket.open(host: "127.0.0.1", port: port, tls: true, pinSHA256: fpHex, timeoutMs: 3000)
        check(false, "wrong pin refused")
    } catch let e as RawSocketError {
        if case .pinMismatch(_, let got) = e { check(got == Hex.normalizeFingerprint(pin), "wrong pin refused (reports actual pin)", "\(e)") }
        else { check(false, "wrong pin refused", "\(e)") }
    } catch { check(false, "wrong pin refused", "\(error)") }

    do {
        let s = try await NWRawSocket.open(host: "127.0.0.1", port: port, tls: true, pinSHA256: nil, timeoutMs: 3000)
        check(s.peerPinSHA256 == Hex.normalizeFingerprint(pin), "trust on first use reports the SPKI pin")
        s.close()
    } catch { check(false, "TOFU connect", "\(error)") }
}

print("\n\(passed) passed, \(failed) failed")
exit(failed == 0 ? 0 : 1)
