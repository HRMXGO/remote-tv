import Foundation
import Testing
@testable import RemoteTVKit

@Suite("Hub API Wire Codec (plan 8.2 & HUB_API.md)")
struct HubMessagesTests {
    @Test("Decodes concrete session.welcome from HUB_API.md")
    func decodeSessionWelcome() throws {
        let json = """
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
        let msg = try HubMessageCodec.decode(json)
        guard case .sessionWelcome(let re, let body) = msg else {
            Issue.record("Expected sessionWelcome")
            return
        }
        #expect(re == "01JE7Q8ZK3V5M0C9T2W4X6Y8AA")
        #expect(body.hubId == "hub_3f2a")
        #expect(body.deviceId == "dev_8c1d2e")
        #expect(body.caps?.tier2 == true)
        #expect(body.caps?.inputs.first?.label == "PlayStation")
    }

    @Test("Decodes concrete state.update from HUB_API.md including volume_mode, evidence, and numeric running step")
    func decodeStateUpdate() throws {
        let json = """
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
        let msg = try HubMessageCodec.decode(json)
        guard case .stateUpdate(let state) = msg else {
            Issue.record("Expected stateUpdate")
            return
        }
        #expect(state.power?.value == .on)
        #expect(state.power?.evidence == "strong")
        #expect(state.volume?.value == 18)
        #expect(state.supportsAbsoluteVolume == true)
        #expect(state.channels?["samsung_ws"]?.state == "ok")
        #expect(state.running?.step == "Step 2")
    }

    @Test("Decodes concrete nl.result with undo descriptor and text summary")
    func decodeNLResult() throws {
        let json = """
        {"v":1,"t":"nl.result","re":"01JE7Q8ZK3V5M0C9T2W4X6Y8AG","body":{
            "utt":"u7","status":"verified","text":"Volume is 20",
            "steps":[{"n":1,"status":"verified","channel":"upnp","detail":"volume 20"}],
            "timings_ms":{"route":1,"total":180},
            "undo":{"text":"undo","understood":"Set volume back to 12"}
        }}
        """
        let msg = try HubMessageCodec.decode(json)
        guard case .nlResult(let re, let body) = msg else {
            Issue.record("Expected nlResult")
            return
        }
        #expect(re == "01JE7Q8ZK3V5M0C9T2W4X6Y8AG")
        #expect(body.status == .verified)
        #expect(body.summaryText == "Volume is 20")
        #expect(body.undo?.text == "undo")
        #expect(body.undo?.displayLabel == "Set volume back to 12")
    }

    @Test("Decodes kbd.state with prefill and nl.confirm prompt")
    func decodeKeyboardAndPrompt() throws {
        let kbdJSON = """
        {"v":1,"t":"kbd.state","body":{
            "open":true,"trigger":"flow","method":"network_text",
            "reason":"no USB keyboard on this hub",
            "constraints":{"charset":"any","max_len":256},
            "kbd_session":"k3","prefill":"lo-fi beats"
        }}
        """
        let kbdMsg = try HubMessageCodec.decode(kbdJSON)
        guard case .kbdState(_, let kbd) = kbdMsg else {
            Issue.record("Expected kbdState")
            return
        }
        #expect(kbd.open == true)
        #expect(kbd.trigger == .flow)
        #expect(kbd.prefill == "lo-fi beats")

        let promptJSON = """
        {"v":1,"t":"nl.confirm","re":"01J1","body":{
            "utt":"u9","prompt_id":"p_12","text":"Raise volume from 15 to 80?",
            "options":["yes","no"],"expires_ms":30000
        }}
        """
        let promptMsg = try HubMessageCodec.decode(promptJSON)
        guard case .nlPrompt(let kind, _, let body) = promptMsg else {
            Issue.record("Expected nlPrompt")
            return
        }
        #expect(kind == .confirm)
        #expect(body.promptId == "p_12")
        #expect(body.options == ["yes", "no"])
    }

    @Test("Encodes PairRequest for both secret and human code cleanly")
    func pairRequestModes() throws {
        let encoder = JSONEncoder()
        let codeData = try encoder.encode(PairRequest.withHumanCode("K7QM-3XPD", deviceName: "iPhone"))
        let codeStr = String(data: codeData, encoding: .utf8)!
        #expect(codeStr.contains("\"code\":\"K7QM-3XPD\""))
        #expect(!codeStr.contains("\"secret\""))

        let secretData = try encoder.encode(PairRequest.withSecret("abc123", deviceName: "iPhone"))
        let secretStr = String(data: secretData, encoding: .utf8)!
        #expect(secretStr.contains("\"secret\":\"abc123\""))
        #expect(!secretStr.contains("\"code\""))
    }

    @Test("Rejects outbound WebSocket frames over 64 KiB limit")
    func enforcesFrameSizeLimit() {
        let huge = String(repeating: "A", count: 70_000)
        let env = HubEnvelope(
            t: "cmd.text",
            id: ULID.generate(),
            body: CmdTextBody(kbdSession: "k1", rev: 1, text: huge)
        )
        #expect(throws: HubClientError.self) {
            _ = try HubMessageCodec.encode(env)
        }
    }

    @Test("Ignores unknown envelope types gracefully")
    func unknownMessageType() throws {
        let json = #"{"v":1,"t":"future.event","body":{"x":1}}"#
        let msg = try HubMessageCodec.decode(json)
        #expect(msg == .unknown(type: "future.event"))
    }
}
