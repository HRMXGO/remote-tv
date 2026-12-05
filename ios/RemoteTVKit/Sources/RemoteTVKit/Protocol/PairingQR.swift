import Foundation

/// Parsed pairing QR payload per plan 8.2:
/// `rtv://pair?h=<hub-id>&a=<address>&p=8443&c=<cert_sha256>&s=<one-time secret>`
///
/// `c` is the lowercase hex SHA-256 of the hub's leaf certificate DER. A hub started with
/// `--no-tls` prints `c=` with an empty value; that payload maps to a plain HTTP/WS endpoint.
public struct PairingQRPayload: Sendable, Equatable {
    public var hubId: String
    public var address: String
    public var port: Int
    public var certSha256: String
    public var secret: String

    public init(
        hubId: String,
        address: String,
        port: Int = 8443,
        certSha256: String,
        secret: String
    ) {
        self.hubId = hubId
        self.address = address
        self.port = port
        self.certSha256 = CertificatePinning.normalizePin(certSha256)
        self.secret = secret
    }

    public enum ParseError: Error, Sendable, Equatable, LocalizedError {
        case invalidURL
        case unsupportedScheme(String?)
        case unsupportedHost(String?)
        case missingField(String)
        case invalidPort(String)

        public var errorDescription: String? {
            switch self {
            case .invalidURL: return "The scanned code is not a valid URL."
            case .unsupportedScheme(let s): return "Expected rtv:// pairing code (got \(s ?? "none"))."
            case .unsupportedHost(let h): return "Expected rtv://pair code (got \(h ?? "none"))."
            case .missingField(let f): return "Pairing code is missing required parameter '\(f)'."
            case .invalidPort(let p): return "Invalid port in pairing code: \(p)."
            }
        }
    }

    /// Parses a scanned `rtv://pair?...` string.
    public static func parse(_ raw: String) throws -> PairingQRPayload {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let components = URLComponents(string: trimmed) else {
            throw ParseError.invalidURL
        }
        guard components.scheme?.lowercased() == "rtv" else {
            throw ParseError.unsupportedScheme(components.scheme)
        }
        guard components.host?.lowercased() == "pair" else {
            throw ParseError.unsupportedHost(components.host)
        }

        var params: [String: String] = [:]
        var presentNames = Set<String>()
        for item in components.queryItems ?? [] {
            presentNames.insert(item.name)
            if let value = item.value, !value.isEmpty {
                params[item.name] = value
            }
        }

        guard let hubId = params["h"], !hubId.isEmpty else {
            throw ParseError.missingField("h")
        }
        guard let address = params["a"], !address.isEmpty else {
            throw ParseError.missingField("a")
        }
        // `c=` present but empty: the hub runs without TLS (dev `--no-tls`).
        guard presentNames.contains("c") else {
            throw ParseError.missingField("c")
        }
        let cert = params["c"] ?? ""
        guard let secret = params["s"], !secret.isEmpty else {
            throw ParseError.missingField("s")
        }

        let port: Int
        if let rawPort = params["p"] {
            guard let parsed = Int(rawPort), (1...65535).contains(parsed) else {
                throw ParseError.invalidPort(rawPort)
            }
            port = parsed
        } else {
            port = 8443
        }

        return PairingQRPayload(
            hubId: hubId,
            address: address,
            port: port,
            certSha256: cert,
            secret: secret
        )
    }

    /// Encodes back into the canonical `rtv://pair?...` URI string.
    public func toURIString() -> String {
        var components = URLComponents()
        components.scheme = "rtv"
        components.host = "pair"
        components.queryItems = [
            URLQueryItem(name: "h", value: hubId),
            URLQueryItem(name: "a", value: address),
            URLQueryItem(name: "p", value: String(port)),
            URLQueryItem(name: "c", value: certSha256),
            URLQueryItem(name: "s", value: secret)
        ]
        return components.string ?? ""
    }

    /// Converts the parsed QR payload into a HubEndpoint configured for pinned TLS.
    public var endpoint: HubEndpoint {
        HubEndpoint(
            host: address,
            port: port,
            useTLS: !certSha256.isEmpty,
            certSha256Pin: certSha256.isEmpty ? nil : certSha256,
            hubId: hubId
        )
    }
}

/// Connection coordinates for a hub instance.
public struct HubEndpoint: Codable, Sendable, Equatable, Hashable {
    public var host: String
    public var port: Int
    public var useTLS: Bool
    public var certSha256Pin: String?
    public var hubId: String?

    public init(
        host: String,
        port: Int = 8443,
        useTLS: Bool = true,
        certSha256Pin: String? = nil,
        hubId: String? = nil
    ) {
        self.host = host.trimmingCharacters(in: .whitespacesAndNewlines)
        self.port = port
        self.useTLS = useTLS
        self.certSha256Pin = certSha256Pin.map(CertificatePinning.normalizePin)
        self.hubId = hubId
    }

    /// Formats IPv6 literals with brackets for URL construction (plan 9.3).
    public var formattedHostForURL: String {
        if host.contains(":") && !host.hasPrefix("[") {
            return "[\(host)]"
        }
        return host
    }

    public func httpURL(path: String) throws -> URL {
        let scheme = useTLS ? "https" : "http"
        let cleanPath = path.hasPrefix("/") ? path : "/\(path)"
        guard let url = URL(string: "\(scheme)://\(formattedHostForURL):\(port)\(cleanPath)") else {
            throw HubClientError.invalidEndpoint("\(host):\(port)")
        }
        return url
    }

    public func webSocketURL(path: String = "/v1/ws") throws -> URL {
        let scheme = useTLS ? "wss" : "ws"
        let cleanPath = path.hasPrefix("/") ? path : "/\(path)"
        guard let url = URL(string: "\(scheme)://\(formattedHostForURL):\(port)\(cleanPath)") else {
            throw HubClientError.invalidEndpoint("\(host):\(port)")
        }
        return url
    }
}
