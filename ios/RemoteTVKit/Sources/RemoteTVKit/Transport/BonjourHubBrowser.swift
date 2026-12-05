import Foundation
import Network

/// A hub discovered on the local network via Bonjour `_remotetv._tcp` (plan 7.1, 7.2, 8.2).
public struct DiscoveredHub: Sendable, Equatable, Identifiable, Hashable {
    public var id: String { hubId ?? serviceName }
    public var serviceName: String
    public var hubId: String?
    public var protocolVersion: Int?
    public var pairingOpen: Bool
    public var host: String?
    public var port: Int

    public init(
        serviceName: String,
        hubId: String? = nil,
        protocolVersion: Int? = nil,
        pairingOpen: Bool = false,
        host: String? = nil,
        port: Int = 8443
    ) {
        self.serviceName = serviceName
        self.hubId = hubId
        self.protocolVersion = protocolVersion
        self.pairingOpen = pairingOpen
        self.host = host
        self.port = port
    }

    public var resolvedHost: String {
        if let host, !host.isEmpty {
            return host
        }
        if let hubId, !hubId.isEmpty {
            return "\(hubId).local"
        }
        return "\(serviceName).local"
    }
}

/// Local network discovery status surfaced in onboarding and Connection Doctor (plan 7.4).
public enum LocalNetworkBrowseState: Sendable, Equatable {
    case idle
    case browsing
    case ready
    case permissionDenied
    case failed(String)
}

/// Discovers RemoteTV hubs advertising `_remotetv._tcp` via `NWBrowser` (plan 7.1, 7.2, 7.4).
///
/// TXT records parsed per plan 8.2:
/// - `id=<hub-id>`
/// - `v=1`
/// - `pair=0|1`
///
/// Detects local network permission denial via `kDNSServiceErr_PolicyDenied` (-65570)
/// on the browser's waiting state (plan 7.4).
public final class BonjourHubBrowser: @unchecked Sendable {
    public static let serviceType = "_remotetv._tcp"
    private static let dnsPolicyDeniedErrorCode: Int32 = -65570

    private let queue = DispatchQueue(label: "com.remotetv.bonjour.browser")
    private var browser: NWBrowser?
    private let lock = NSLock()
    private var currentHubs: [DiscoveredHub] = []
    private var stateHandler: (@Sendable (LocalNetworkBrowseState) -> Void)?
    private var hubsHandler: (@Sendable ([DiscoveredHub]) -> Void)?

    public init() {}

    deinit {
        stop()
    }

    public func start(
        onStateChange: @escaping @Sendable (LocalNetworkBrowseState) -> Void,
        onHubsChange: @escaping @Sendable ([DiscoveredHub]) -> Void
    ) {
        stop()
        lock.withLock {
            self.stateHandler = onStateChange
            self.hubsHandler = onHubsChange
            self.currentHubs = []
        }

        let params = NWParameters()
        params.includePeerToPeer = false
        let descriptor = NWBrowser.Descriptor.bonjourWithTXTRecord(type: Self.serviceType, domain: "local.")
        let nwBrowser = NWBrowser(for: descriptor, using: params)

        nwBrowser.stateUpdateHandler = { [weak self] newState in
            guard let self else { return }
            let mapped = Self.mapBrowserState(newState)
            let handler = self.lock.withLock { self.stateHandler }
            handler?(mapped)
        }

        nwBrowser.browseResultsChangedHandler = { [weak self] results, _ in
            guard let self else { return }
            let hubs = results.compactMap { Self.parseBrowseResult($0) }
                .sorted { $0.serviceName.localizedCaseInsensitiveCompare($1.serviceName) == .orderedAscending }
            let handler = self.lock.withLock { () -> (@Sendable ([DiscoveredHub]) -> Void)? in
                self.currentHubs = hubs
                return self.hubsHandler
            }
            handler?(hubs)
        }

        self.browser = nwBrowser
        onStateChange(.browsing)
        nwBrowser.start(queue: queue)
    }

    public func stop() {
        browser?.cancel()
        browser = nil
        lock.withLock {
            stateHandler = nil
            hubsHandler = nil
        }
    }

    public var discoveredHubs: [DiscoveredHub] {
        lock.withLock { currentHubs }
    }

    private static func mapBrowserState(_ state: NWBrowser.State) -> LocalNetworkBrowseState {
        switch state {
        case .setup:
            return .browsing
        case .ready:
            return .ready
        case .waiting(let error):
            if isLocalNetworkDenied(error) {
                return .permissionDenied
            }
            return .failed(error.localizedDescription)
        case .failed(let error):
            if isLocalNetworkDenied(error) {
                return .permissionDenied
            }
            return .failed(error.localizedDescription)
        case .cancelled:
            return .idle
        @unknown default:
            return .browsing
        }
    }

    /// Checks for `kDNSServiceErr_PolicyDenied` (-65570) per plan 7.4.
    public static func isLocalNetworkDenied(_ error: NWError) -> Bool {
        switch error {
        case .dns(let dnsCode):
            return dnsCode == dnsPolicyDeniedErrorCode
        default:
            return false
        }
    }

    private static func parseBrowseResult(_ result: NWBrowser.Result) -> DiscoveredHub? {
        guard case .service(let name, _, _, _) = result.endpoint else {
            return nil
        }

        var hubId: String?
        var protoVersion: Int?
        var pairingOpen = false

        if case .bonjour(let txtRecord) = result.metadata {
            hubId = txtRecord.stringValue(forKey: "id")
            if let vStr = txtRecord.stringValue(forKey: "v"), let v = Int(vStr) {
                protoVersion = v
            }
            if let pairStr = txtRecord.stringValue(forKey: "pair") {
                pairingOpen = (pairStr == "1" || pairStr.lowercased() == "true")
            }
        }

        let defaultHost = hubId.map { "\($0).local" } ?? "\(name).local"
        return DiscoveredHub(
            serviceName: name,
            hubId: hubId,
            protocolVersion: protoVersion,
            pairingOpen: pairingOpen,
            host: defaultHost,
            port: 8443
        )
    }
}

private extension NWTXTRecord {
    func stringValue(forKey key: String) -> String? {
        guard let entry = getEntry(for: key) else { return nil }
        switch entry {
        case .string(let value):
            return value
        case .data(let data):
            return String(data: data, encoding: .utf8)
        default:
            return nil
        }
    }
}
