import Foundation
import Testing
@testable import RemoteTVKit

@Suite("Early Commit, Credentials & RemoteStore")
struct EarlyCommitAndStoreTests {
    @Test("Early commit matches only closed reversible set and rejects numbers or navigation")
    func earlyCommitClosedSet() {
        #expect(EarlyCommitMatcher.match("Volume up!") == .volumeUp)
        #expect(EarlyCommitMatcher.match("volume down") == .volumeDown)
        #expect(EarlyCommitMatcher.match("mute") == .mute)
        #expect(EarlyCommitMatcher.match("unmute the tv") == .unmute)
        #expect(EarlyCommitMatcher.match("pause") == .pause)
        #expect(EarlyCommitMatcher.match("play") == .play)

        // Unsafe / disallowed commands
        #expect(EarlyCommitMatcher.match("volume 20") == nil)
        #expect(EarlyCommitMatcher.match("volume up 5") == nil)
        #expect(EarlyCommitMatcher.match("open netflix") == nil)
        #expect(EarlyCommitMatcher.match("ok") == nil)
        #expect(EarlyCommitMatcher.match("home") == nil)
        #expect(EarlyCommitMatcher.match("turn off the tv") == nil)
    }

    @Test("Partial stability tracker enforces 150 ms gate")
    func stabilityGate() {
        var tracker = PartialStabilityTracker()
        tracker.recordPartial("mute", nowMs: 1_000)
        #expect(tracker.earlySafeCommand(atReleaseMs: 1_100) == nil)
        #expect(tracker.earlySafeCommand(atReleaseMs: 1_150) == .mute)

        // Updating text resets stability timer
        tracker.recordPartial("volume up", nowMs: 1_160)
        #expect(tracker.earlySafeCommand(atReleaseMs: 1_250) == nil)
        #expect(tracker.earlySafeCommand(atReleaseMs: 1_320) == .volumeUp)
    }

    @Test("Keychain unlock policy enforces locked-phone denial and QuickActionRunner fails closed")
    func unlockPolicyEnforcement() async throws {
        let creds = InMemoryCredentialStore()
        let settingsStore = InMemorySettingsStore(initial: SharedHubSettings(
            endpoint: HubEndpoint(host: "192.168.1.20", port: 8443, useTLS: true, certSha256Pin: "pin"),
            hubId: "hub_1",
            unlockPolicy: .allowWhileLocked
        ))

        try creds.saveFullCredential("full_tok", hubId: "hub_1")
        try creds.saveQuickCredential("quick_tok", hubId: "hub_1", policy: .allowWhileLocked)

        // Locked phone: full token denied, quick token allowed under default policy
        creds.simulatedDeviceLocked = true
        #expect(throws: KeychainError.interactionNotAllowed) {
            _ = try creds.loadFullCredential(hubId: "hub_1")
        }
        #expect(try creds.loadQuickCredential(hubId: "hub_1") == "quick_tok")

        // Unlock, switch policy to requireUnlock, re-lock -> quick token now denied!
        creds.simulatedDeviceLocked = false
        try creds.updateQuickCredentialPolicy(.requireUnlock, hubId: "hub_1")
        #expect(creds.quickPolicy(for: "hub_1") == .requireUnlock)

        creds.simulatedDeviceLocked = true
        #expect(throws: KeychainError.interactionNotAllowed) {
            _ = try creds.loadQuickCredential(hubId: "hub_1")
        }

        let runner = QuickActionRunner(credentialStore: creds, settingsStore: settingsStore)
        do {
            _ = try await runner.execute(action: .muteToggle)
            Issue.record("Expected lockedKeychainUnavailable")
        } catch let error as HubClientError {
            #expect(error == .lockedKeychainUnavailable)
        }
    }

    @Test("RemoteStore Demo Mode end-to-end: volume, undo, loudness guard confirm, search keyboard prefill")
    @MainActor
    func remoteStoreDemoLifecycle() async throws {
        let creds = InMemoryCredentialStore()
        let settingsStore = InMemorySettingsStore()
        let reloadFlag = ReloadCounter()

        let store = RemoteStore(
            credentialStore: creds,
            settingsStore: settingsStore,
            onReloadControls: { reloadFlag.increment() }
        )

        await store.enableDemoMode(deviceName: "Test iPhone")
        try await Task.sleep(for: .milliseconds(50))

        #expect(store.connectionState.isConnected)
        #expect(store.tvState.volume?.value == 22)
        #expect(store.apps.count >= 8)

        // 1. NL volume set + undo
        await store.submitNaturalLanguage("volume 30", source: .typed)
        try await Task.sleep(for: .milliseconds(50))
        #expect(store.tvState.volume?.value == 30)
        #expect(store.latestOutcome?.status == .verified)
        #expect(store.latestOutcome?.honestBadgeText == "Done")
        #expect(store.latestOutcome?.undo != nil)

        if let undo = store.latestOutcome?.undo {
            await store.runUndo(undo)
            try await Task.sleep(for: .milliseconds(50))
            #expect(store.tvState.volume?.value == 22)
        }

        // 2. Loudness guard triggers nl.confirm prompt
        await store.submitNaturalLanguage("volume 85", source: .speech)
        try await Task.sleep(for: .milliseconds(50))
        #expect(store.activePrompt?.kind == .confirm)
        #expect(store.tvState.volume?.value == 22)

        await store.answerPrompt(choice: "yes")
        try await Task.sleep(for: .milliseconds(50))
        #expect(store.activePrompt == nil)
        #expect(store.tvState.volume?.value == 85)

        // 3. Search opens keyboard sheet with prefill (HUB_API.md flow trigger)
        await store.submitNaturalLanguage("search lo-fi beats", source: .typed)
        try await Task.sleep(for: .milliseconds(50))
        #expect(store.isKeyboardSheetPresented == true)
        #expect(store.keyboardText == "lo-fi beats")

        // 4. Policy toggle invokes ControlCenter reload callback
        try store.setUnlockPolicy(.requireUnlock)
        #expect(store.settings.unlockPolicy == .requireUnlock)
        #expect(reloadFlag.count >= 1)

        await store.disconnectSession()
    }
}

private final class ReloadCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var _count = 0
    func increment() { lock.withLock { _count += 1 } }
    var count: Int { lock.withLock { _count } }
}
