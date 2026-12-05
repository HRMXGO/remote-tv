import Foundation
import Network
import Security

public enum RawSocketError: Error, Equatable, CustomStringConvertible {
    case pinMismatch(expected: String, actual: String?)
    case timeout
    case failed(String)
    case closed

    public var description: String {
        switch self {
        case .pinMismatch(let e, let a): "executor TLS key pin mismatch (expected \(e), got \(a ?? "unknown"))"
        case .timeout: "connect timed out"
        case .failed(let why): why
        case .closed: "connection closed"
        }
    }
}

/// TCP (+TLS) byte stream on Network.framework with the gadget's key pin checked in the TLS
/// handshake: the SHA-256 of the leaf certificate's SPKI must equal the pin, or the handshake is
/// refused before any frame is sent (v4 5.10). With no pin, any certificate is accepted (trust on
/// first use) and the observed pin is reported.
///
/// This is the iOS answer to SHARED_API.md "Known iOS limits" (ktor-network-tls exposes no peer
/// certificate); the app adapts it to the KMP `RawSocket` interface once shared-core exposes a
/// socket-factory hook (docs/impl2/NOTES.md, ios).
public final class NWRawSocket: @unchecked Sendable {
    private let connection: NWConnection
    private let queue: DispatchQueue
    private let lock = NSLock()
    private var _peerPin: String?

    public var peerPinSHA256: String? { lock.withLock { _peerPin } }

    private init(connection: NWConnection, queue: DispatchQueue) {
        self.connection = connection
        self.queue = queue
    }

    public static func open(host: String, port: Int, tls: Bool, pinSHA256: String?, timeoutMs: Int) async throws -> NWRawSocket {
        guard let nwPort = NWEndpoint.Port(rawValue: UInt16(clamping: port)) else { throw RawSocketError.failed("bad port") }
        let queue = DispatchQueue(label: "app.remotetv.rawsocket.\(host):\(port)")
        let pin = pinSHA256.flatMap(Hex.normalizeFingerprint)
        let observed = PinBox()
        let params: NWParameters
        if tls {
            let opts = NWProtocolTLS.Options()
            sec_protocol_options_set_min_tls_protocol_version(opts.securityProtocolOptions, .TLSv12)
            sec_protocol_options_set_verify_block(opts.securityProtocolOptions, { _, secTrust, complete in
                let trust = sec_trust_copy_ref(secTrust).takeRetainedValue()
                let leaf = (SecTrustCopyCertificateChain(trust) as? [SecCertificate])?.first
                let got = leaf.flatMap { SPKI.sha256Hex(certificateDER: SecCertificateCopyData($0) as Data) }
                observed.set(got)
                // The gadget's certificate is self-signed: the pin is the trust decision, not a CA chain.
                complete(pin == nil ? got != nil : got == pin)
            }, queue)
            params = NWParameters(tls: opts, tcp: .init())
        } else {
            params = .tcp
        }
        let conn = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: params)
        let sock = NWRawSocket(connection: conn, queue: queue)

        try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
            let once = OnceFlag()
            conn.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    if once.fire() { c.resume() }
                case .failed(let err), .waiting(let err):
                    guard once.fire() else { return }
                    conn.cancel()
                    if let pin, let got = observed.get(), got != pin {
                        c.resume(throwing: RawSocketError.pinMismatch(expected: pin, actual: got))
                    } else if case .tls = err, let pin {
                        c.resume(throwing: RawSocketError.pinMismatch(expected: pin, actual: observed.get()))
                    } else {
                        c.resume(throwing: RawSocketError.failed("\(err)"))
                    }
                case .cancelled:
                    if once.fire() { c.resume(throwing: RawSocketError.closed) }
                default: break
                }
            }
            conn.start(queue: queue)
            queue.asyncAfter(deadline: .now() + .milliseconds(max(100, timeoutMs))) {
                if once.fire() { conn.cancel(); c.resume(throwing: RawSocketError.timeout) }
            }
        }
        sock.lock.withLock { sock._peerPin = observed.get() }
        return sock
    }

    /// Up to `maxLength` bytes; nil at end of stream.
    public func read(maxLength: Int) async throws -> Data? {
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<Data?, Error>) in
            connection.receive(minimumIncompleteLength: 1, maximumLength: maxLength) { data, _, isComplete, error in
                if let data, !data.isEmpty { c.resume(returning: data) }
                else if let error { c.resume(throwing: RawSocketError.failed("\(error)")) }
                else if isComplete { c.resume(returning: nil) }
                else { c.resume(returning: Data()) }
            }
        }
    }

    public func write(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (c: CheckedContinuation<Void, Error>) in
            connection.send(content: data, completion: .contentProcessed { error in
                if let error { c.resume(throwing: RawSocketError.failed("\(error)")) } else { c.resume() }
            })
        }
    }

    public func close() { connection.cancel() }
}

final class PinBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value: String?
    func set(_ v: String?) { lock.withLock { value = v } }
    func get() -> String? { lock.withLock { value } }
}

/// 8.4 framing: 4-byte big-endian length + UTF-8 JSON, at most 16 KiB.
public enum ExecFraming {
    public static let maxFrame = 16 * 1024

    public static func wrap(_ payload: Data) -> Data {
        var n = UInt32(payload.count).bigEndian
        return Data(bytes: &n, count: 4) + payload
    }

    /// Reads one frame from a socket (test helper; the KMP core owns framing in the app).
    public static func readFrame(_ s: NWRawSocket, buffer: inout Data) async throws -> Data? {
        while true {
            if buffer.count >= 4 {
                let len = Int(buffer.prefix(4).reduce(UInt32(0)) { ($0 << 8) | UInt32($1) })
                guard len <= maxFrame else { throw RawSocketError.failed("frame too large: \(len)") }
                if buffer.count >= 4 + len {
                    let frame = buffer.subdata(in: buffer.startIndex + 4 ..< buffer.startIndex + 4 + len)
                    buffer = Data(buffer.dropFirst(4 + len))
                    return frame
                }
            }
            guard let chunk = try await s.read(maxLength: 8192) else { return nil }
            buffer.append(chunk)
        }
    }
}
