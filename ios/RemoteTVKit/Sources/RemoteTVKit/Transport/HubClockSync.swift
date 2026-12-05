import Foundation

/// Maintains an estimate of the hub's monotonic/millisecond clock using ping/pong RTT/2
/// per plan 4.8 and 8.2, without relying on synchronized wall clocks (plan 10.5).
public final class HubClockSync: @unchecked Sendable {
    private let lock = NSLock()
    private let monotonicNowMs: @Sendable () -> Int64
    private var offsetMs: Int64?
    private var lastRTTMs: Int64?

    public init(monotonicNowMs: @escaping @Sendable () -> Int64 = HubClockSync.defaultMonotonicMs) {
        self.monotonicNowMs = monotonicNowMs
    }

    public static func defaultMonotonicMs() -> Int64 {
        Int64(ProcessInfo.processInfo.systemUptime * 1000.0)
    }

    /// Records the initial `hub_ms` from `session.welcome` (RTT assumed 0 until first ping).
    public func seed(hubMs: Int64) {
        let now = monotonicNowMs()
        lock.withLock {
            offsetMs = hubMs - now
        }
    }

    /// Updates the clock offset from a `ping` sent at `sentMonotonicMs` and `pong.hub_ms` received now.
    /// Plan 8.2: "The app's hub-clock estimate is `hub_ms` plus half the round trip."
    @discardableResult
    public func recordPong(hubMs: Int64, pingSentMonotonicMs: Int64) -> Int64 {
        let receivedMs = monotonicNowMs()
        let rtt = max(0, receivedMs - pingSentMonotonicMs)
        let estimatedHubNow = hubMs + (rtt / 2)
        let newOffset = estimatedHubNow - receivedMs
        lock.withLock {
            offsetMs = newOffset
            lastRTTMs = rtt
        }
        return rtt
    }

    /// Returns the estimated current hub timestamp in milliseconds, or `nil` before first sync.
    public func estimatedHubMs() -> Int64? {
        let now = monotonicNowMs()
        return lock.withLock {
            offsetMs.map { now + $0 }
        }
    }

    public var currentMonotonicMs: Int64 {
        monotonicNowMs()
    }

    public var roundTripMs: Int64? {
        lock.withLock { lastRTTMs }
    }

    public func reset() {
        lock.withLock {
            offsetMs = nil
            lastRTTMs = nil
        }
    }
}
