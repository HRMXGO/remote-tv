import CryptoKit
import Foundation

public enum Hex {
    public static func encode(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }

    public static func decode(_ text: String) -> Data? {
        let s = text.lowercased().filter { !$0.isWhitespace && $0 != ":" }
        guard s.count % 2 == 0 else { return nil }
        var out = Data(capacity: s.count / 2)
        var idx = s.startIndex
        while idx < s.endIndex {
            let next = s.index(idx, offsetBy: 2)
            guard let b = UInt8(s[idx..<next], radix: 16) else { return nil }
            out.append(b)
            idx = next
        }
        return out
    }

    public static func sha256(_ data: Data) -> String {
        encode(Data(SHA256.hash(data: data)))
    }

    /// Accepts hex (with or without colons) or base64/base64url; returns lowercase hex or nil.
    public static func normalizeFingerprint(_ text: String) -> String? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if let d = decode(trimmed), d.count == 32 { return encode(d) }
        var b64 = trimmed.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while b64.count % 4 != 0 { b64.append("=") }
        if let d = Data(base64Encoded: b64), d.count == 32 { return encode(d) }
        return nil
    }
}
