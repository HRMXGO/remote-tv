import Foundation

/// Generates and validates 26-character Crockford Base32 ULIDs per Hub API plan 8.2.
///
/// Format: 48-bit millisecond Unix timestamp (10 chars) + 80-bit cryptographic randomness (16 chars).
public enum ULID {
    private static let alphabet: [Character] = Array("0123456789ABCDEFGHJKMNPQRSTVWXYZ")
    private static let validSet: Set<Character> = Set(alphabet)

    /// Generates a new ULID string for the given timestamp (default: current wall clock).
    public static func generate(timestamp: Date = Date()) -> String {
        let ms = UInt64(max(0, Int64(timestamp.timeIntervalSince1970 * 1000.0)))
        var bytes = [UInt8](repeating: 0, count: 16)

        // 48-bit big-endian timestamp
        bytes[0] = UInt8((ms >> 40) & 0xFF)
        bytes[1] = UInt8((ms >> 32) & 0xFF)
        bytes[2] = UInt8((ms >> 24) & 0xFF)
        bytes[3] = UInt8((ms >> 16) & 0xFF)
        bytes[4] = UInt8((ms >> 8) & 0xFF)
        bytes[5] = UInt8(ms & 0xFF)

        // 80-bit randomness
        var rng = SystemRandomNumberGenerator()
        for idx in 6..<16 {
            bytes[idx] = UInt8.random(in: 0...255, using: &rng)
        }

        return encode(bytes)
    }

    /// Encodes 16 raw ULID bytes into a 26-character Crockford Base32 string.
    public static func encode(_ bytes: [UInt8]) -> String {
        precondition(bytes.count == 16, "ULID requires exactly 16 bytes")
        var chars = [Character]()
        chars.reserveCapacity(26)

        // Timestamp: 48 bits -> 10 chars (top 2 bits zero-padded to 50 bits)
        chars.append(alphabet[Int((bytes[0] & 0xE0) >> 5)])
        chars.append(alphabet[Int(bytes[0] & 0x1F)])
        chars.append(alphabet[Int((bytes[1] & 0xF8) >> 3)])
        chars.append(alphabet[Int(((bytes[1] & 0x07) << 2) | ((bytes[2] & 0xC0) >> 6))])
        chars.append(alphabet[Int((bytes[2] & 0x3E) >> 1)])
        chars.append(alphabet[Int(((bytes[2] & 0x01) << 4) | ((bytes[3] & 0xF0) >> 4))])
        chars.append(alphabet[Int(((bytes[3] & 0x0F) << 1) | ((bytes[4] & 0x80) >> 7))])
        chars.append(alphabet[Int((bytes[4] & 0x7C) >> 2)])
        chars.append(alphabet[Int(((bytes[4] & 0x03) << 3) | ((bytes[5] & 0xE0) >> 5))])
        chars.append(alphabet[Int(bytes[5] & 0x1F)])

        // Randomness: 80 bits -> 16 chars
        chars.append(alphabet[Int((bytes[6] & 0xF8) >> 3)])
        chars.append(alphabet[Int(((bytes[6] & 0x07) << 2) | ((bytes[7] & 0xC0) >> 6))])
        chars.append(alphabet[Int((bytes[7] & 0x3E) >> 1)])
        chars.append(alphabet[Int(((bytes[7] & 0x01) << 4) | ((bytes[8] & 0xF0) >> 4))])
        chars.append(alphabet[Int(((bytes[8] & 0x0F) << 1) | ((bytes[9] & 0x80) >> 7))])
        chars.append(alphabet[Int((bytes[9] & 0x7C) >> 2)])
        chars.append(alphabet[Int(((bytes[9] & 0x03) << 3) | ((bytes[10] & 0xE0) >> 5))])
        chars.append(alphabet[Int(bytes[10] & 0x1F)])
        chars.append(alphabet[Int((bytes[11] & 0xF8) >> 3)])
        chars.append(alphabet[Int(((bytes[11] & 0x07) << 2) | ((bytes[12] & 0xC0) >> 6))])
        chars.append(alphabet[Int((bytes[12] & 0x3E) >> 1)])
        chars.append(alphabet[Int(((bytes[12] & 0x01) << 4) | ((bytes[13] & 0xF0) >> 4))])
        chars.append(alphabet[Int(((bytes[13] & 0x0F) << 1) | ((bytes[14] & 0x80) >> 7))])
        chars.append(alphabet[Int((bytes[14] & 0x7C) >> 2)])
        chars.append(alphabet[Int(((bytes[14] & 0x03) << 3) | ((bytes[15] & 0xE0) >> 5))])
        chars.append(alphabet[Int(bytes[15] & 0x1F)])

        return String(chars)
    }

    /// Returns true if the string is a structurally valid 26-character Crockford Base32 ULID.
    public static func isValid(_ value: String) -> Bool {
        guard value.count == 26 else { return false }
        let upper = value.uppercased()
        guard let first = upper.first, first <= "7" else { return false }
        return upper.allSatisfy { validSet.contains($0) }
    }
}
