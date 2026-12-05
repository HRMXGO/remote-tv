package app.remotetv.shared.core

import app.remotetv.shared.BrainConfig
import app.remotetv.shared.LinkState
import app.remotetv.shared.MemoryStore
import app.remotetv.shared.RemoteBrain
import app.remotetv.shared.tv.TvUnreachable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
