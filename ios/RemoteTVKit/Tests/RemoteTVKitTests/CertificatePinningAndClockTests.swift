import Foundation
import Testing
@testable import RemoteTVKit

@Suite("Certificate Pinning & Hub Clock Sync")
struct CertificatePinningAndClockTests {
    @Test("SHA-256 base64url matches known RFC vector without padding")
    func sha256Base64URLVector() {
        // SHA-256("abc") = ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad
        // base64url without '=' = "ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0"
        let actual = CertificatePinning.sha256Base64URL(derData: Data("abc".utf8))
        #expect(actual == "ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0")
    }

    @Test("Pin comparison normalizes padded standard base64 vs unpadded base64url")
    func pinNormalizationAndMatching() {
        let stdBase64 = "ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0="
        let base64url = "ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa0"
        #expect(CertificatePinning.pinsMatch(stdBase64, base64url))
        #expect(!CertificatePinning.pinsMatch(base64url, "ungWv48Bz-pBQUDeXa4iI7ADYaOWF3qctBD_YfIAFa1"))
        #expect(!CertificatePinning.pinsMatch("", ""))
    }

    @Test("Clock sync computes hub_ms + rtt/2 and advances monotonically")
    func clockSyncEstimate() {
        let clockBox = LockedClock(now: 10_000)
        let sync = HubClockSync(monotonicNowMs: { clockBox.now })

        #expect(sync.estimatedHubMs() == nil)
        sync.seed(hubMs: 1_700_000_000_000)
        #expect(sync.estimatedHubMs() == 1_700_000_000_000)

        // Send ping at t=10_000, receive pong at t=10_040 (RTT = 40 ms), hub reports 1_700_000_000_050.
        // Estimated hub now = 1_700_000_000_050 + 20 = 1_700_000_000_070.
        clockBox.now = 10_040
        let rtt = sync.recordPong(hubMs: 1_700_000_000_050, pingSentMonotonicMs: 10_000)
        #expect(rtt == 40)
        #expect(sync.estimatedHubMs() == 1_700_000_000_070)

        // Advance local monotonic clock by 250 ms
        clockBox.now = 10_290
        #expect(sync.estimatedHubMs() == 1_700_000_000_320)
    }
}

private final class LockedClock: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Int64

    init(now: Int64) { self.value = now }

    var now: Int64 {
        get { lock.withLock { value } }
        set { lock.withLock { value = newValue } }
    }
}
