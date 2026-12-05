import Foundation

/// Extracts the SubjectPublicKeyInfo from an X.509 certificate (DER), so the gadget pin can be
/// checked as "SHA-256 of the SPKI DER" (SHARED_API.md `gadgetPinSha256`) on iOS, where
/// `SecKeyCopyExternalRepresentation` returns only the bare key without its SPKI wrapper.
public enum SPKI {
    struct TLV { let tag: UInt8; let start: Int; let valueStart: Int; let end: Int }

    static func readTLV(_ d: [UInt8], at i: Int) -> TLV? {
        guard i + 2 <= d.count else { return nil }
        let tag = d[i]
        var len = Int(d[i + 1])
        var p = i + 2
        if len & 0x80 != 0 {
            let n = len & 0x7F
            guard n >= 1, n <= 4, p + n <= d.count else { return nil }
            len = 0
            for k in 0..<n { len = (len << 8) | Int(d[p + k]) }
            p += n
        }
        guard p + len <= d.count else { return nil }
        return TLV(tag: tag, start: i, valueStart: p, end: p + len)
    }

    static func children(_ d: [UInt8], of t: TLV) -> [TLV] {
        var out: [TLV] = []
        var i = t.valueStart
        while i < t.end, let c = readTLV(d, at: i) { out.append(c); i = c.end }
        return out
    }

    /// The full SPKI TLV (SEQUENCE) of the certificate, or nil if the DER is not a certificate.
    public static func extract(fromCertificateDER der: Data) -> Data? {
        let d = [UInt8](der)
        guard let cert = readTLV(d, at: 0), cert.tag == 0x30,
              let tbs = children(d, of: cert).first, tbs.tag == 0x30 else { return nil }
        var fields = children(d, of: tbs)
        if fields.first?.tag == 0xA0 { fields.removeFirst() }      // [0] version
        // serial, signature, issuer, validity, subject, subjectPublicKeyInfo
        guard fields.count >= 6, fields[5].tag == 0x30 else { return nil }
        return Data(d[fields[5].start..<fields[5].end])
    }

    /// Lowercase hex SHA-256 of the SPKI DER.
    public static func sha256Hex(certificateDER der: Data) -> String? {
        extract(fromCertificateDER: der).map(Hex.sha256)
    }
}
