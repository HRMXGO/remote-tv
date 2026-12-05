import CryptoKit
import Foundation
import Security

/// Shared TLS certificate pin evaluator used by the WebSocket, one-shot HTTPS client,
/// and Control Center extension (plan 7.1, 7.2).
///
/// Pin format: the hub publishes `cert_sha256` (in `GET /v1/health`, the console and the
/// `rtv://pair?...&c=` QR parameter) as lowercase hex of SHA-256(DER(leaf certificate))
/// (`hub/remotetv/api/tls.py: hashlib.sha256(der).hexdigest()`). Pins are canonicalized to
/// that hex form; base64 / base64url encodings of the same 32-byte digest are accepted too.
/// Validity dates are intentionally ignored because a hub without an RTC battery cannot
/// guarantee wall-clock time on boot (plan 7.2, 10.5).
public enum CertificatePinning {
    /// Computes the lowercase hex SHA-256 fingerprint of raw DER certificate bytes (hub format).
    public static func sha256Hex(derData: Data) -> String {
        hexEncode(Data(SHA256.hash(data: derData)))
    }

    /// Computes the base64url (unpadded) SHA-256 fingerprint of raw DER certificate bytes.
    public static func sha256Base64URL(derData: Data) -> String {
        let digest = SHA256.hash(data: derData)
        return base64URLEncode(Data(digest))
    }

    /// Computes the hub-format (hex) SHA-256 fingerprint of a `SecCertificate`.
    public static func sha256Hex(certificate: SecCertificate) -> String {
        let der = SecCertificateCopyData(certificate) as Data
        return sha256Hex(derData: der)
    }

    /// Extracts the leaf certificate's SHA-256 pin (lowercase hex, same as the hub's `cert_sha256`)
    /// from a `SecTrust` chain using `SecTrustCopyCertificateChain` (plan 7.1).
    public static func leafPin(from trust: SecTrust) -> String? {
        guard let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate],
              let leaf = chain.first else {
            return nil
        }
        return sha256Hex(certificate: leaf)
    }

    /// Normalizes a pin to lowercase hex when it encodes a 32-byte SHA-256 digest
    /// (hex with optional `:` separators, standard base64, or base64url); otherwise returns it trimmed.
    public static func normalizePin(_ pin: String) -> String {
        let trimmed = pin.trimmingCharacters(in: .whitespacesAndNewlines)
        let hexCandidate = trimmed
            .replacingOccurrences(of: ":", with: "")
            .replacingOccurrences(of: " ", with: "")
        if hexCandidate.count == 64, hexCandidate.allSatisfy(\.isHexDigit) {
            return hexCandidate.lowercased()
        }
        let base64url = trimmed
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
        if let raw = base64URLDecode(base64url), raw.count == 32 {
            return hexEncode(raw)
        }
        return base64url
    }

    /// Constant-time comparison of two normalized certificate pins.
    public static func pinsMatch(_ expected: String, _ actual: String) -> Bool {
        let lhs = Array(normalizePin(expected).utf8)
        let rhs = Array(normalizePin(actual).utf8)
        guard !lhs.isEmpty, lhs.count == rhs.count else { return false }
        var diff: UInt8 = 0
        for idx in lhs.indices {
            diff |= lhs[idx] ^ rhs[idx]
        }
        return diff == 0
    }

    /// Encodes bytes as RFC 4648 base64url without `=` padding.
    public static func base64URLEncode(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    /// Decodes unpadded base64url; returns nil when the string is not valid base64url.
    public static func base64URLDecode(_ string: String) -> Data? {
        var b64 = string
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        let remainder = b64.count % 4
        if remainder == 1 { return nil }
        if remainder > 0 { b64 += String(repeating: "=", count: 4 - remainder) }
        return Data(base64Encoded: b64)
    }

    /// Lowercase hex encoding.
    public static func hexEncode(_ data: Data) -> String {
        data.map { String(format: "%02x", $0) }.joined()
    }
}

/// Pinning mode for `HubTrustSessionDelegate`.
public enum TLSPinPolicy: Sendable, Equatable {
    /// Production default: leaf cert DER SHA-256 must match `cert_sha256` from pairing QR.
    case pinned(certSha256: String)
    /// Explicit local-dev fallback when connecting to a self-signed hub without a QR pin.
    /// Captures the observed leaf pin so the user can inspect or pin it.
    case trustOnFirstUse
    /// Standard OS certificate trust evaluation.
    case systemDefault
}

/// Shared `URLSessionDelegate` implementing `NSURLAuthenticationMethodServerTrust` pin verification.
public final class HubTrustSessionDelegate: NSObject, URLSessionDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var policy: TLSPinPolicy
    private var lastObservedPin: String?
    private var lastPinMismatch: (expected: String, actual: String)?

    public init(policy: TLSPinPolicy) {
        self.policy = policy
        super.init()
    }

    public func updatePolicy(_ newPolicy: TLSPinPolicy) {
        lock.withLock {
            self.policy = newPolicy
            self.lastPinMismatch = nil
        }
    }

    public var observedLeafPin: String? {
        lock.withLock { lastObservedPin }
    }

    public var pinMismatch: (expected: String, actual: String)? {
        lock.withLock { lastPinMismatch }
    }

    public func urlSession(
        _ session: URLSession,
        didReceive challenge: URLAuthenticationChallenge,
        completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void
    ) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              let serverTrust = challenge.protectionSpace.serverTrust else {
            completionHandler(.performDefaultHandling, nil)
            return
        }

        let currentPolicy = lock.withLock { policy }

        switch currentPolicy {
        case .systemDefault:
            completionHandler(.performDefaultHandling, nil)

        case .trustOnFirstUse:
            if let leafPin = CertificatePinning.leafPin(from: serverTrust) {
                lock.withLock { lastObservedPin = leafPin }
                completionHandler(.useCredential, URLCredential(trust: serverTrust))
            } else {
                completionHandler(.cancelAuthenticationChallenge, nil)
            }

        case .pinned(let expectedPin):
            guard let actualPin = CertificatePinning.leafPin(from: serverTrust) else {
                completionHandler(.cancelAuthenticationChallenge, nil)
                return
            }
            lock.withLock { lastObservedPin = actualPin }

            if CertificatePinning.pinsMatch(expectedPin, actualPin) {
                lock.withLock { lastPinMismatch = nil }
                completionHandler(.useCredential, URLCredential(trust: serverTrust))
            } else {
                lock.withLock {
                    lastPinMismatch = (CertificatePinning.normalizePin(expectedPin), actualPin)
                }
                completionHandler(.cancelAuthenticationChallenge, nil)
            }
        }
    }
}
