import Foundation

/// One-shot HTTPS client for the Hub API (plan 7.2, 7.3, 8.2, 9.3).
///
/// Security invariants:
/// - Ephemeral `URLSession` with cookies disabled (`httpShouldSetCookies = false`).
/// - Never sends an `Origin` header (plan 9.3).
/// - Sends `Authorization: Bearer <credential>` on authenticated routes; never in URLs.
/// - Uses the shared `HubTrustSessionDelegate` for leaf-cert DER SHA-256 pinning.
public final class HubHTTPClient: Sendable {
    private let session: URLSession
    public let trustDelegate: HubTrustSessionDelegate

    public init(pinPolicy: TLSPinPolicy) {
        let delegate = HubTrustSessionDelegate(policy: pinPolicy)
        self.trustDelegate = delegate
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.httpCookieAcceptPolicy = .never
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = 5.0
        config.timeoutIntervalForResource = 8.0
        self.session = URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
    }

    deinit {
        session.finishTasksAndInvalidate()
    }

    /// `GET /v1/health` (unauthenticated, plan 8.2).
    public func health(endpoint: HubEndpoint, timeout: TimeInterval = 3.0) async throws -> HealthResponse {
        let url = try endpoint.httpURL(path: "/v1/health")
        var request = baseRequest(url: url, method: "GET", timeout: timeout)
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        return try await executeJSON(request, responseType: HealthResponse.self)
    }

    /// `POST /v1/pair` using a 128-bit QR secret (unauthenticated, rate-limited; verifies TLS pin before sending).
    public func pair(
        endpoint: HubEndpoint,
        secret: String,
        deviceName: String,
        timeout: TimeInterval = 5.0
    ) async throws -> PairResponse {
        try await pair(endpoint: endpoint, requestBody: .withSecret(secret, deviceName: deviceName), timeout: timeout)
    }

    /// `POST /v1/pair` using an 8-character human pairing code (`K7QM-3XPD`, HUB_API.md [DEV]).
    public func pairWithCode(
        endpoint: HubEndpoint,
        code: String,
        deviceName: String,
        timeout: TimeInterval = 5.0
    ) async throws -> PairResponse {
        try await pair(endpoint: endpoint, requestBody: .withHumanCode(code, deviceName: deviceName), timeout: timeout)
    }

    private func pair(
        endpoint: HubEndpoint,
        requestBody: PairRequest,
        timeout: TimeInterval
    ) async throws -> PairResponse {
        let url = try endpoint.httpURL(path: "/v1/pair")
        var request = baseRequest(url: url, method: "POST", timeout: timeout)
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = try JSONEncoder().encode(requestBody)
        return try await executeJSON(request, responseType: PairResponse.self)
    }

    /// `GET /v1/apps` (full credential; HUB_API.md [DEV, extra]).
    public func apps(
        endpoint: HubEndpoint,
        credential: String,
        timeout: TimeInterval = 4.0
    ) async throws -> [TVAppInfo] {
        let url = try endpoint.httpURL(path: "/v1/apps")
        var request = baseRequest(url: url, method: "GET", timeout: timeout)
        request.setValue("Bearer \(credential)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        let response = try await executeJSON(request, responseType: AppsListResponse.self)
        return response.apps
    }

    /// `GET /v1/state` (full or quick credential; plan 8.2).
    public func state(
        endpoint: HubEndpoint,
        credential: String,
        timeout: TimeInterval = 3.0
    ) async throws -> TVStateSnapshot {
        let url = try endpoint.httpURL(path: "/v1/state")
        var request = baseRequest(url: url, method: "GET", timeout: timeout)
        request.setValue("Bearer \(credential)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        return try await executeJSON(request, responseType: TVStateSnapshot.self)
    }

    /// `POST /v1/quick` (quick or full credential, 2 s deadline per plan 8.2).
    /// Used by the Control Center / Lock Screen extension without opening the app (plan 7.3).
    public func quick(
        endpoint: HubEndpoint,
        credential: String,
        action: QuickAction,
        requestId: String = ULID.generate(),
        timeout: TimeInterval = 2.0
    ) async throws -> QuickResponse {
        let url = try endpoint.httpURL(path: "/v1/quick")
        var request = baseRequest(url: url, method: "POST", timeout: timeout)
        request.setValue("Bearer \(credential)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = try JSONEncoder().encode(QuickRequest(id: requestId, action: action))
        return try await executeJSON(request, responseType: QuickResponse.self)
    }

    /// `POST /v1/command` (full credential, 5 s deadline per plan 8.2).
    public func command(
        endpoint: HubEndpoint,
        credential: String,
        payload: OneShotCommandRequest,
        timeout: TimeInterval = 5.0
    ) async throws -> NLResultBody {
        let url = try endpoint.httpURL(path: "/v1/command")
        var request = baseRequest(url: url, method: "POST", timeout: timeout)
        request.setValue("Bearer \(credential)", forHTTPHeaderField: "Authorization")
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("application/json", forHTTPHeaderField: "Accept")
        request.httpBody = try JSONEncoder().encode(payload)
        return try await executeJSON(request, responseType: NLResultBody.self)
    }

    private func baseRequest(url: URL, method: String, timeout: TimeInterval) -> URLRequest {
        var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
        request.httpMethod = method
        request.httpShouldHandleCookies = false
        // Explicitly never attach an Origin header (plan 9.3).
        return request
    }

    private func executeJSON<T: Decodable>(_ request: URLRequest, responseType: T.Type) async throws -> T {
        let data: Data
        let response: URLResponse
        do {
            (data, response) = try await session.data(for: request)
        } catch let urlError as URLError {
            if let mismatch = trustDelegate.pinMismatch {
                throw HubClientError.pinMismatch(expected: mismatch.expected, actual: mismatch.actual)
            }
            if urlError.code == .timedOut {
                throw HubClientError.timeout
            }
            throw HubClientError.transport(urlError.localizedDescription)
        } catch {
            if let mismatch = trustDelegate.pinMismatch {
                throw HubClientError.pinMismatch(expected: mismatch.expected, actual: mismatch.actual)
            }
            throw HubClientError.transport(error.localizedDescription)
        }

        guard let http = response as? HTTPURLResponse else {
            throw HubClientError.transport("Unexpected non-HTTP response")
        }

        guard (200...299).contains(http.statusCode) else {
            let errBody = try? JSONDecoder().decode(HubErrorBody.self, from: data)
            throw HubClientError.httpStatus(http.statusCode, errBody)
        }

        do {
            return try JSONDecoder().decode(T.self, from: data)
        } catch {
            throw HubClientError.decodingFailed(error.localizedDescription)
        }
    }
}
