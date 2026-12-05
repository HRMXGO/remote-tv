import CryptoKit
import Foundation
import Security

/// BLE provisioning protocol between the phone and the ESP32-S3 gadget (addendum 01 section 4,
/// v4 5.10 "Provisioning"). Proposed by the ios lane in docs/impl2/NOTES.md; the dongle lane owns
/// the firmware side. Everything that must match the firmware is in this one file.
///
/// Flow (the `key` step was added by the dongle lane; see firmware/esp32s3/lib/rtvcore/src/rtv/prov.h):
/// 1. The owner holds the gadget's button: it advertises `serviceUUID` for 120 s (presence proof).
/// 2. The phone reads `info`: identity, firmware, protocol versions, caps, and the SHA-256 of the
///    gadget's TLS public key (SPKI). The phone shows the short form for the owner to compare with
///    the label (or blink code) and pins it.
/// 2b. The phone writes `key`: its own key id and a fresh 256-bit key, used to authenticate `hello`
///    on the executor link (HMAC, `GadgetAuth`); each phone gets its own revocable key.
/// 3. The phone writes `wifi` with the network credentials (BLE link encrypted: LE Secure Connections,
///    Just Works, accepted only inside the button window).
/// 4. The phone subscribes to `status` and waits for `connected` with the gadget's IP and port.
/// 5. The phone hands host, port and pin to the brain (`RemoteBrain.pairGadget(host, port, pin)`),
///    which opens TLS to the executor (8.4 framing) and checks the pin.
public enum GadgetBLE {
    // 128-bit UUIDs; last 12 hex digits spell "remote".
    public static let serviceUUID = "8F2E0001-2A8C-4C1E-9D5A-72656D6F7465"
    public static let infoCharacteristicUUID = "8F2E0002-2A8C-4C1E-9D5A-72656D6F7465"    // read
    public static let wifiCharacteristicUUID = "8F2E0003-2A8C-4C1E-9D5A-72656D6F7465"    // write (with response)
    public static let statusCharacteristicUUID = "8F2E0004-2A8C-4C1E-9D5A-72656D6F7465"  // read + notify
    /// Per-phone client key (dongle lane addition: firmware/esp32s3/lib/rtvcore/src/rtv/prov.h).
    public static let keyCharacteristicUUID = "8F2E0005-2A8C-4C1E-9D5A-72656D6F7465"     // write (with response)
    public static let localNamePrefix = "RemoteTV-"

    /// Largest single GATT write the phone sends; longer payloads are refused (no chunking needed:
    /// SSID ≤ 32 bytes, PSK ≤ 64 bytes).
    public static let maxWriteBytes = 180
}

/// `info` characteristic (JSON, UTF-8).
public struct GadgetInfo: Codable, Sendable, Equatable {
    public var id: String                 // e.g. "rtvg-3f2a9c"
    public var fw: String                 // firmware version
    public var proto: [Int]               // executor protocol versions (8.4 hello)
    public var caps: [String: Bool]       // kbd, mouse, consumer, ir_tx, cec ...
    public var pinSHA256: String          // hex SHA-256 of the TLS public key (SPKI DER)
    public var port: Int                  // executor TLS port

    enum CodingKeys: String, CodingKey {
        case id, fw, proto, caps, port
        case pinSHA256 = "pin_sha256"
    }

    public init(id: String, fw: String, proto: [Int], caps: [String: Bool], pinSHA256: String, port: Int) {
        self.id = id; self.fw = fw; self.proto = proto; self.caps = caps; self.pinSHA256 = pinSHA256; self.port = port
    }

    /// Short form for the owner to compare (first 4 bytes, grouped), e.g. "3F2A-9C01".
    public var shortPin: String {
        let hex = (Hex.normalizeFingerprint(pinSHA256) ?? pinSHA256).uppercased()
        let p = hex.prefix(8)
        return "\(p.prefix(4))-\(p.suffix(4))"
    }
}

/// `wifi` characteristic write (JSON, UTF-8).
public struct GadgetWiFiCredentials: Codable, Sendable, Equatable {
    public var ssid: String
    public var psk: String
    /// Optional: a fixed IP is not supported; the gadget uses DHCP and reports its address.
    public init(ssid: String, psk: String) { self.ssid = ssid; self.psk = psk }

    public enum ValidationError: Error, Equatable {
        case ssidLength, pskLength, tooLarge
    }

    public func encoded() throws -> Data {
        guard (1...32).contains(ssid.utf8.count) else { throw ValidationError.ssidLength }
        guard psk.isEmpty || (8...64).contains(psk.utf8.count) else { throw ValidationError.pskLength }
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        let data = try enc.encode(self)
        guard data.count <= GadgetBLE.maxWriteBytes else { throw ValidationError.tooLarge }
        return data
    }
}

/// `status` characteristic (JSON, UTF-8), notified on every change.
public struct GadgetStatus: Codable, Sendable, Equatable {
    public enum State: String, Codable, Sendable {
        case idle, connecting, connected, failed
    }
    public var state: State
    public var ip: String?
    public var port: Int?
    public var err: String?     // "auth", "no_ap", "dhcp", ...
    public var key: String?     // result of the last key write: "ok" or an error word

    public init(state: State, ip: String? = nil, port: Int? = nil, err: String? = nil, key: String? = nil) {
        self.state = state; self.ip = ip; self.port = port; self.err = err; self.key = key
    }

    public var userMessage: String {
        switch state {
        case .idle: "Waiting for Wi-Fi details"
        case .connecting: "Gadget is joining Wi-Fi…"
        case .connected: "Gadget is on Wi-Fi at \(ip ?? "?")"
        case .failed:
            switch err {
            case "auth": "Wrong Wi-Fi password"
            case "no_ap": "Network not found (the gadget needs 2.4 GHz Wi-Fi)"
            case "dhcp": "Joined Wi-Fi but got no address"
            default: "Wi-Fi setup failed\(err.map { " (\($0))" } ?? "")"
            }
        }
    }
}

/// `key` characteristic write: `{"key":"<64 hex>","kid":"ios-…"}` (op defaults to "add").
public struct GadgetClientKey: Codable, Sendable, Equatable {
    public var kid: String
    public var key: String      // 64 lowercase hex chars

    public init(kid: String, key: String) { self.kid = kid; self.key = key }

    /// A fresh key from the system RNG and a key id unique to this phone (≤ 16 chars of [A-Za-z0-9._-]).
    public static func generate() -> GadgetClientKey {
        var bytes = [UInt8](repeating: 0, count: 32)
        _ = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        var idBytes = [UInt8](repeating: 0, count: 4)
        _ = SecRandomCopyBytes(kSecRandomDefault, idBytes.count, &idBytes)
        return GadgetClientKey(kid: "ios-" + Hex.encode(Data(idBytes)), key: Hex.encode(Data(bytes)))
    }

    public func encoded() throws -> Data {
        let enc = JSONEncoder()
        enc.outputFormatting = [.sortedKeys]
        return try enc.encode(self)
    }
}

/// Client authentication inside `hello` on the executor link (firmware keystore.h):
/// `auth = hex(HMAC-SHA256(key, "rtv-exec-hello-v1|" + kid + "|" + nonce))`, nonce 16..128 chars.
public enum GadgetAuth {
    public static func helloAuth(keyHex: String, kid: String, nonce: String) -> String? {
        guard let key = Hex.decode(keyHex), key.count == 32 else { return nil }
        let msg = Data("rtv-exec-hello-v1|\(kid)|\(nonce)".utf8)
        let mac = HMAC<SHA256>.authenticationCode(for: msg, using: SymmetricKey(data: key))
        return Hex.encode(Data(mac))
    }
}

public enum GadgetCodec {
    public static func decodeInfo(_ data: Data) throws -> GadgetInfo {
        let info = try JSONDecoder().decode(GadgetInfo.self, from: data)
        guard let pin = Hex.normalizeFingerprint(info.pinSHA256) else {
            throw DecodingError.dataCorrupted(.init(codingPath: [], debugDescription: "pin_sha256 is not 32 bytes"))
        }
        var out = info
        out.pinSHA256 = pin
        return out
    }

    public static func decodeStatus(_ data: Data) throws -> GadgetStatus {
        try JSONDecoder().decode(GadgetStatus.self, from: data)
    }
}
