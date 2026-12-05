import Foundation

/// Outcome returned by `QuickActionRunner` for WidgetKit Control Center / Lock Screen intents (plan 7.3).
public struct QuickActionOutcome: Sendable, Equatable {
    public var status: ResultStatus
    public var message: String
    public var state: QuickStateSummary?

    public init(status: ResultStatus, message: String, state: QuickStateSummary? = nil) {
        self.status = status
        self.message = message
        self.state = state
    }
}

/// Shared execution core used by `QuickActionIntent` (`.alwaysAllowed`) and
/// `LockedQuickActionIntent` (`.requiresLocalDeviceAuthentication`) inside the Control Center
/// extension without needing the main app process alive (plan 7.3).
public struct QuickActionRunner: Sendable {
    private let credentialStore: CredentialStoreProtocol
    private let settingsStore: SharedSettingsStoreProtocol

    public init(
        credentialStore: CredentialStoreProtocol = KeychainCredentialStore(),
        settingsStore: SharedSettingsStoreProtocol = AppGroupSettingsStore()
    ) {
        self.credentialStore = credentialStore
        self.settingsStore = settingsStore
    }

    public func execute(
        action: QuickAction,
        requestId: String = ULID.generate()
    ) async throws -> QuickActionOutcome {
        let settings = settingsStore.load()

        if settings.demoModeEnabled {
            return QuickActionOutcome(
                status: .verified,
                message: "\(action.displayTitle) (Demo)"
            )
        }

        guard let endpoint = settings.endpoint, let hubId = settings.hubId else {
            throw HubClientError.notPaired
        }

        let quickCredential: String
        do {
            guard let token = try credentialStore.loadQuickCredential(hubId: hubId) else {
                throw HubClientError.notPaired
            }
            quickCredential = token
        } catch KeychainError.interactionNotAllowed {
            throw HubClientError.lockedKeychainUnavailable
        }

        let storedPin = (try? credentialStore.loadCertPin(hubId: hubId)) ?? endpoint.certSha256Pin
        let pinPolicy: TLSPinPolicy
        if !endpoint.useTLS {
            pinPolicy = .systemDefault
        } else if let storedPin, !storedPin.isEmpty {
            pinPolicy = .pinned(certSha256: storedPin)
        } else {
            pinPolicy = .trustOnFirstUse
        }

        let client = HubHTTPClient(pinPolicy: pinPolicy)
        let response = try await client.quick(
            endpoint: endpoint,
            credential: quickCredential,
            action: action,
            requestId: requestId,
            timeout: 2.0
        )

        let label = response.status == .verified ? "Done" : response.status.displayLabel
        return QuickActionOutcome(
            status: response.status,
            message: "\(action.displayTitle): \(label)",
            state: response.state
        )
    }
}
