import Foundation
import Security

public struct TVEndpoint: Sendable, Equatable {
    public var host: String
    public var port: Int
    public var tls: Bool
    public var clientName: String

    public init(host: String, port: Int = 8002, tls: Bool = true, clientName: String = "RemoteTV") {
        self.host = host
        self.port = port
        self.tls = tls
        self.clientName = clientName
    }

    /// `wss://host:8002/api/v2/channels/samsung.remote.control?name=<b64>&token=<t>` (plan 8.1).
    public func remoteURL(token: String?) -> URL? {
        // Same shape as the Python driver (hub/remotetv/tv/remote.py): raw base64 name, raw token.
        let name = Data(clientName.utf8).base64EncodedString()
            .replacingOccurrences(of: "+", with: "%2B").replacingOccurrences(of: "/", with: "%2F")
        var s = "\(tls ? "wss" : "ws")://\(host):\(port)/api/v2/channels/samsung.remote.control?name=\(name)"
        if let token, !token.isEmpty, tls,
           let t = token.addingPercentEncoding(withAllowedCharacters: .alphanumerics) {
            s += "&token=\(t)"
        }
        return URL(string: s)
    }
}

public enum QuickRemoteError: Error, Equatable, CustomStringConvertible {
    case notPaired
    case unreachable(String)
    case unauthorized
    case certificateMismatch(expected: String, got: String)
    case timeout
    case badURL

    public var description: String {
        switch self {
        case .notPaired: "Open RemoteTV once to pair with the TV."
        case .unreachable(let why): "TV not reachable (\(why)). Is it on and on this Wi-Fi?"
        case .unauthorized: "The TV refused this phone. Open RemoteTV to pair again."
        case .certificateMismatch: "The TV's certificate changed. Open RemoteTV to confirm it."
        case .timeout: "The TV did not answer in time."
        case .badURL: "Bad TV address."
        }
    }
}

public struct QuickSendResult: Sendable, Equatable {
    /// Always `sent_unverified`: a key press has no read-back on the network channel (plan 4.7).
    public var status: String
    public var keys: [String]
    public var newToken: String?
    /// SHA-256 (hex) of the TV certificate seen on this connection.
    public var certSHA256: String?
}

/// Minimal one-shot Samsung WSS key sender for the Control Center extension.
///
/// It does not pair (no Allow prompt from a locked phone): with no token it fails with `.notPaired`.
/// The TV certificate is self-signed, so trust is a pin of the leaf certificate's DER SHA-256,
/// learned by the app at pairing (or on first use when no pin exists yet).
public final class SamsungQuickRemote: NSObject, URLSessionDelegate, URLSessionTaskDelegate, @unchecked Sendable {
    public let endpoint: TVEndpoint
    private let token: String?
    private let pinnedCertSHA256: String?
    private let timeout: TimeInterval
    private let lock = NSLock()
    private var _seenCert: String?
    private var _pinFailure: (String, String)?

    public init(endpoint: TVEndpoint, token: String?, pinnedCertSHA256: String?, timeout: TimeInterval = 3.0) {
        self.endpoint = endpoint
        self.token = token
        self.pinnedCertSHA256 = pinnedCertSHA256.flatMap(Hex.normalizeFingerprint)
        self.timeout = timeout
    }

    public func send(keys: [String], requireToken: Bool = true) async throws -> QuickSendResult {
        if requireToken, endpoint.tls, (token ?? "").isEmpty { throw QuickRemoteError.notPaired }
        guard let url = endpoint.remoteURL(token: token) else { throw QuickRemoteError.badURL }

        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeout
        config.httpShouldSetCookies = false
        let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        let task = session.webSocketTask(with: url)
        task.resume()

        let deadline = Date().addingTimeInterval(timeout)
        var newToken: String?
        // Wait for ms.channel.connect (or a refusal).
        while true {
            let message: URLSessionWebSocketTask.Message
            do {
                message = try await receive(task, until: deadline)
            } catch let e as QuickRemoteError {
                throw e
            } catch {
                if let (exp, got) = lock.withLock({ _pinFailure }) {
                    throw QuickRemoteError.certificateMismatch(expected: exp, got: got)
                }
                throw QuickRemoteError.unreachable(Self.short(error))
            }
            guard case .string(let text) = message,
                  let obj = try? JSONSerialization.jsonObject(with: Data(text.utf8)) as? [String: Any],
                  let event = obj["event"] as? String else { continue }
            if event == "ms.channel.connect" {
                if let data = obj["data"] as? [String: Any], let t = data["token"] {
                    let s = "\(t)"
                    if s != token { newToken = s }
                }
                break
            }
            if event == "ms.channel.unauthorized" || event == "ms.channel.timeOut" {
                task.cancel(with: .normalClosure, reason: nil)
                throw QuickRemoteError.unauthorized
            }
        }

        for key in keys {
            let frame: [String: Any] = [
                "method": "ms.remote.control",
                "params": ["Cmd": "Click", "DataOfCmd": key, "Option": "false", "TypeOfRemote": "SendRemoteKey"],
            ]
            let data = try JSONSerialization.data(withJSONObject: frame, options: [.sortedKeys])
            try await task.send(.string(String(decoding: data, as: UTF8.self)))
        }
        task.cancel(with: .normalClosure, reason: nil)
        return QuickSendResult(status: "sent_unverified", keys: keys, newToken: newToken,
                               certSHA256: lock.withLock { _seenCert })
    }

    private func receive(_ task: URLSessionWebSocketTask, until deadline: Date) async throws -> URLSessionWebSocketTask.Message {
        let remaining = deadline.timeIntervalSinceNow
        guard remaining > 0 else { throw QuickRemoteError.timeout }
        return try await withThrowingTaskGroup(of: URLSessionWebSocketTask.Message.self) { group in
            group.addTask { try await task.receive() }
            group.addTask {
                try await Task.sleep(nanoseconds: UInt64(remaining * 1_000_000_000))
                throw QuickRemoteError.timeout
            }
            defer { group.cancelAll() }
            guard let first = try await group.next() else { throw QuickRemoteError.timeout }
            return first
        }
    }

    static func short(_ error: Error) -> String {
        let ns = error as NSError
        return ns.localizedDescription.isEmpty ? "\(ns.domain) \(ns.code)" : ns.localizedDescription
    }

    // MARK: - Trust: pin the TV's self-signed leaf certificate

    public func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge)
        async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        evaluate(challenge)
    }

    public func urlSession(_ session: URLSession, task: URLSessionTask, didReceive challenge: URLAuthenticationChallenge)
        async -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        evaluate(challenge)
    }

    private func evaluate(_ challenge: URLAuthenticationChallenge) -> (URLSession.AuthChallengeDisposition, URLCredential?) {
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodServerTrust,
              let trust = challenge.protectionSpace.serverTrust,
              let fp = TrustPin.leafSHA256(trust) else {
            return (.performDefaultHandling, nil)
        }
        lock.withLock { _seenCert = fp }
        if let pin = pinnedCertSHA256, pin != fp {
            lock.withLock { _pinFailure = (pin, fp) }
            return (.cancelAuthenticationChallenge, nil)
        }
        return (.useCredential, URLCredential(trust: trust))
    }
}

public enum TrustPin {
    /// SHA-256 (lowercase hex) of the leaf certificate's DER bytes, like the Python driver's pin.
    public static func leafSHA256(_ trust: SecTrust) -> String? {
        guard let chain = SecTrustCopyCertificateChain(trust) as? [SecCertificate], let leaf = chain.first else {
            return nil
        }
        return Hex.sha256(SecCertificateCopyData(leaf) as Data)
    }
}
