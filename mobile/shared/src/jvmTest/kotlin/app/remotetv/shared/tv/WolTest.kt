package app.remotetv.shared.tv

import kotlinx.coroutines.runBlocking
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WolTest {
    @Test fun targetsAddTheSubnetBroadcastTheTvAndPort7() {
        // Hub: test_wol_targets.
        assertEquals(
            listOf("255.255.255.255" to 9, "255.255.255.255" to 7, "192.0.2.255" to 9, "192.0.2.255" to 7,
                "192.0.2.10" to 9, "192.0.2.10" to 7),
            Wol.targets("255.255.255.255", 9, "192.0.2.10"))
        // The simulator's custom port and loopback host stay alone; a hostname adds nothing.
        assertEquals(listOf("127.0.0.1" to 28009), Wol.targets("127.0.0.1", 28009, "127.0.0.1"))
        assertEquals(listOf("255.255.255.255" to 9, "255.255.255.255" to 7), Wol.targets("255.255.255.255", 9, "tv.local"))
        assertEquals(listOf("192.0.2.255" to 9, "192.0.2.255" to 7, "192.0.2.10" to 9, "192.0.2.10" to 7),
            Wol.targets("192.0.2.255", 9, "192.0.2.10"))
    }

    @Test fun aTargetThatFailsIsSkipped() = runBlocking<Unit> {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { rx ->
            rx.soTimeout = 2000
            val n = Wol.send(listOf("02:00:5E:10:00:02"), listOf("no-such-host.invalid" to 9, "127.0.0.1" to rx.localPort),
                packets = 2, intervalMs = 10)
            assertEquals(2, n)
            val buf = ByteArray(200)
            repeat(2) {
                val p = DatagramPacket(buf, buf.size)
                rx.receive(p)
                assertEquals(102, p.length)
            }
        }
        assertFailsWith<Exception> { Wol.send(listOf("02:00:5E:10:00:02"), listOf("no-such-host.invalid" to 9), packets = 1) }
    }
}
