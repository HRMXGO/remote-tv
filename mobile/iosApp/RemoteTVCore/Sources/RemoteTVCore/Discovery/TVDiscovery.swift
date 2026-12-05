import Foundation
import Network

/// What the TV says about itself on `GET http://<ip>:8001/api/v2/` (plan 8.1).
public struct TVDeviceInfo: Sendable, Equatable {
    public var host: String
    public var name: String
    public var model: String?
    public var wifiMac: String?
    public var powerState: String?
    public var tokenAuthSupported: Bool

    public init(host: String, name: String, model: String?, wifiMac: String?, powerState: String?, tokenAuthSupported: Bool) {
        self.host = host; self.name = name; self.model = model; self.wifiMac = wifiMac
        self.powerState = powerState; self.tokenAuthSupported = tokenAuthSupported
    }
}

public enum SamsungTVProbe {
    /// Confirms a host is a Samsung TV and reads its name and Wi-Fi MAC (used for Wake-on-LAN).
    public static func probe(host: String, restPort: Int = 8001, timeout: TimeInterval = 2.5) async throws -> TVDeviceInfo {
        guard let url = URL(string: "http://\(host):\(restPort)/api/v2/") else { throw URLError(.badURL) }
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = timeout
        config.timeoutIntervalForResource = timeout
        let session = URLSession(configuration: config)
        defer { session.finishTasksAndInvalidate() }
        let (data, response) = try await session.data(from: url)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else { throw URLError(.badServerResponse) }
        return try parse(data, host: host)
    }

    public static func parse(_ data: Data, host: String) throws -> TVDeviceInfo {
        guard let obj = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw URLError(.cannotParseResponse)
        }
        let dev = obj["device"] as? [String: Any] ?? [:]
        let name = (dev["name"] as? String) ?? (obj["name"] as? String) ?? "Samsung TV"
        let auth = (dev["TokenAuthSupport"] as? String).map { $0.lowercased() == "true" } ?? true
        return TVDeviceInfo(host: host, name: name.removingPercentEncoding ?? name,
                            model: dev["modelName"] as? String, wifiMac: dev["wifiMac"] as? String,
                            powerState: dev["PowerState"] as? String, tokenAuthSupported: auth)
    }
}

/// Finds TVs on the LAN by Bonjour. Samsung Tizen TVs are believed to advertise the multiscreen
/// service `_samsungmsf._tcp` [U: confirm on the owner's TV]; typed IP entry is always offered too.
/// The type must be listed in `NSBonjourServices`; the first browse triggers the local-network prompt.
public final class TVBrowser: @unchecked Sendable {
    public static let serviceType = "_samsungmsf._tcp"
    private var browser: NWBrowser?
    private let queue = DispatchQueue(label: "app.remotetv.tvbrowser")

    public enum Event: Sendable {
        case found([String])          // service names
        case denied                   // local network permission refused (plan 7.4)
        case failed(String)
    }

    public init() {}

    public func start(_ onEvent: @escaping @Sendable (Event) -> Void) {
        stop()
        let b = NWBrowser(for: .bonjour(type: Self.serviceType, domain: nil), using: .tcp)
        b.stateUpdateHandler = { state in
            switch state {
            case .waiting(let err), .failed(let err):
                if case .dns(let code) = err, code == -65570 /* kDNSServiceErr_PolicyDenied */ {
                    onEvent(.denied)
                } else {
                    onEvent(.failed("\(err)"))
                }
            default: break
            }
        }
        b.browseResultsChangedHandler = { results, _ in
            let names: [String] = results.compactMap {
                if case .service(let name, _, _, _) = $0.endpoint { return name }
                return nil
            }
            onEvent(.found(names))
        }
        b.start(queue: queue)
        browser = b
    }

    /// Resolves a Bonjour service name to an IPv4 address by opening (and closing) a connection.
    public func resolve(serviceName: String) async -> String? {
        let endpoint = NWEndpoint.service(name: serviceName, type: Self.serviceType, domain: "local.", interface: nil)
        let params = NWParameters.tcp
        if let ip = params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options { ip.version = .v4 }
        let conn = NWConnection(to: endpoint, using: params)
        return await withCheckedContinuation { (c: CheckedContinuation<String?, Never>) in
            let once = OnceFlag()
            conn.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    var host: String?
                    if case .hostPort(let h, _) = conn.currentPath?.remoteEndpoint {
                        switch h {
                        case .ipv4(let a): host = "\(a)"
                        case .ipv6(let a): host = "\(a)"
                        case .name(let n, _): host = n
                        @unknown default: host = nil
                        }
                    }
                    if once.fire() { conn.cancel(); c.resume(returning: host?.components(separatedBy: "%").first) }
                case .failed, .cancelled:
                    if once.fire() { c.resume(returning: nil) }
                default: break
                }
            }
            conn.start(queue: queue)
            queue.asyncAfter(deadline: .now() + 3) { if once.fire() { conn.cancel(); c.resume(returning: nil) } }
        }
    }

    public func stop() {
        browser?.cancel()
        browser = nil
    }
}

final class OnceFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false
    func fire() -> Bool { lock.withLock { if done { return false }; done = true; return true } }
}
