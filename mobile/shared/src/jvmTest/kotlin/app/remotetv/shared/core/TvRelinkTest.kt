package app.remotetv.shared.core

import app.remotetv.shared.AppInfo
import app.remotetv.shared.BrainConfig
import app.remotetv.shared.KeyValueStore
import app.remotetv.shared.LinkState
import app.remotetv.shared.MemoryStore
import app.remotetv.shared.RemoteBrain
import app.remotetv.shared.monoMs
import app.remotetv.shared.tv.TvUnreachable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Real TV (2020 TU7000, 2026-12-05): the phone app started while the TV was booting. The first
 * remote connect failed, nothing retried it, and the app said "Can't reach the TV" for minutes
 * while the TV answered REST as "on". The state poll now reopens the session (stored token only).
 */
class TvRelinkTest {
    /** A paired TV whose first [failFirst] remote connects fail; [fake] holds the rest of its state. */
    private class BootingTv(val fake: FakeTv, var failFirst: Int, val failState: String = "unreachable") : TvDriver by fake {
        var connects = 0
        override suspend fun connect() {
            connects++
            if (failFirst > 0) {
                failFirst--
                fake.connectionState = failState
                throw TvUnreachable("ws connect: refused")
            }
            fake.connect()
        }
        override suspend fun prewarm() = connect()
    }

    private fun brain(tv: TvDriver) = RemoteBrain(BrainConfig(statePollMs = 50), MemoryStore(), emptyList(), driver = tv)

    @Test fun reconnectsAPairedTvThatWasBootingAtStart() = runBlocking<Unit> {
        val tv = BootingTv(FakeTv(connected = false), failFirst = 1)
        val b = brain(tv)
        try {
            b.start()
            withTimeout(5000) { while (b.state.value.tv != LinkState.CONNECTED) delay(20) }
            assertEquals(2, tv.connects)                 // the failed start, then one reconnect
        } finally { b.stop() }
    }

    @Test fun leavesAnAsleepOrRefusingTvAlone() = runBlocking<Unit> {
        // Asleep: REST doesn't say "on", so no connect attempts every poll.
        val asleep = BootingTv(FakeTv(power = "standby", connected = false), failFirst = 1)
        // Refused: "denied" needs the owner (a new attempt could raise an Allow prompt).
        val refused = BootingTv(FakeTv(connected = false), failFirst = 99, failState = "denied")
        for (tv in listOf(asleep, refused)) {
            val b = brain(tv)
            try {
                b.start()
                delay(500)                               // ~10 polls
                assertEquals(1, tv.connects)
            } finally { b.stop() }
        }
    }

    @Test fun pairTvAndStartSavedExposeReadyBeforeSlowCatalogAndConstructorDoesZeroStoreReads() = runBlocking<Unit> {
        val reads = AtomicInteger(0)
        val countingStore = object : KeyValueStore {
            private val backing = MemoryStore()
            override fun get(key: String): String? { reads.incrementAndGet(); return backing.get(key) }
            override fun put(key: String, value: String?) = backing.put(key, value)
        }
        val slowCatalogTv = object : TvDriver by FakeTv(connected = false) {
            var listCalls = 0
            override suspend fun listApps(): List<AppInfo> {
                listCalls++
                delay(2_000)
                return listOf(AppInfo("111299001912", "YouTube"))
            }
        }
        val b = RemoteBrain(
            BrainConfig(tvHost = "192.0.2.10", gadgetHost = "192.0.2.20", statePollMs = 60_000),
            countingStore, emptyList(), driver = slowCatalogTv,
        )
        try {
            assertEquals(0, reads.get(), "RemoteBrain constructor must not read encrypted store synchronously")
            val t0 = monoMs()
            val pr = b.pairTv()
            val pairMs = monoMs() - t0
            assertTrue(pr.ok, pr.message)
            assertEquals(LinkState.CONNECTED, b.state.value.tv)
            assertTrue(pairMs < 800, "pairTv must return promptly without waiting for catalog ($pairMs ms)")
        } finally {
            b.stop()
        }
    }

    @Test fun failedSavedConnectNeverTriggersCatalogSocketAndDegradedIsOffline() = runBlocking<Unit> {
        val listCalls = AtomicInteger(0)
        val fake = FakeTv(connected = false)
        val failingTv = object : TvDriver by fake {
            override suspend fun connect() { fake.connectionState = "unreachable"; throw TvUnreachable("down") }
            override suspend fun prewarm() = connect()
            override suspend fun listApps(): List<AppInfo> { listCalls.incrementAndGet(); return emptyList() }
        }
        val b = RemoteBrain(BrainConfig(statePollMs = 60_000), MemoryStore(), emptyList(), driver = failingTv)
        try {
            b.startSaved()
            delay(150)
            assertEquals(0, listCalls.get(), "failed connect must not trigger catalog.refresh")
            assertFalse(b.state.value.tv == LinkState.CONNECTED)
            // Degraded state must never map to CONNECTED.
            fake.connectionState = "degraded"
            b.resumeSaved()
            delay(50)
            assertEquals(LinkState.UNREACHABLE, b.state.value.tv)
        } finally {
            b.stop()
        }
    }

    @Test fun configureHostChangeInvalidatesStaleCatalogAndPreventsOldHostDispatch() = runBlocking<Unit> {
        val store = MemoryStore()
        val cfgA = BrainConfig(tvHost = "192.0.2.10", tvMac = "AA:BB:CC:DD:EE:01", statePollMs = 60_000)
        val cfgB = BrainConfig(tvHost = "192.0.2.20", tvMac = null, statePollMs = 60_000)
        val b = RemoteBrain(cfgA, store, emptyList())
        try {
            b.configure(cfgB)
            // Immediately dispatch a command after non-suspend configure(): must already see cfgB.
            val o = b.key("home")
            assertEquals("192.0.2.20", b.config.tvHost)
            assertNull(b.config.tvMac)
            assertNull(b.state.value.power)
            assertFalse(o.status == app.remotetv.shared.Status.SENT_UNVERIFIED)
        } finally {
            b.stop()
        }

        // Catalog invalidation discards in-flight results from the previous TV host.
        val persisted = mutableListOf<List<AppInfo>>()
        val cat = Catalog(CoreConfig(), onLoaded = { persisted += it })
        val slowA = object : TvDriver by FakeTv() {
            override suspend fun listApps(): List<AppInfo> {
                delay(200)
                return listOf(AppInfo("999", "OldTvApp"))
            }
        }
        coroutineScope {
            val j = async { cat.refresh(slowA) }
            delay(30)
            cat.invalidate(CoreConfig())
            runCatching { j.await() }
        }
        delay(220)
        assertTrue(persisted.isEmpty(), "stale catalog result after invalidate must not persist: $persisted")
        assertNull(cat.resolve("OldTvApp"))
    }
}
