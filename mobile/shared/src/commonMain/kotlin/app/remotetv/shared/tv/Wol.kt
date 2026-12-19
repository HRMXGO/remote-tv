package app.remotetv.shared.tv

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Datagram
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.utils.io.core.buildPacket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.io.write

/** Wake-on-LAN magic packets (hub/remotetv/tv/wol.py). */
object Wol {
    /** Canonical uppercase AA:BB:CC:DD:EE:FF when [mac] is a valid non-zero, non-broadcast MAC; null otherwise. */
    fun normalizeMac(mac: String?): String? {
        val hex = mac?.trim()?.replace(":", "")?.replace("-", "")?.replace(".", "") ?: return null
        if (hex.length != 12 || !hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        val upper = hex.uppercase()
        if (upper == "000000000000" || upper == "FFFFFFFFFFFF") return null
        return (0 until 12 step 2).joinToString(":") { upper.substring(it, it + 2) }
    }

    fun isValidMac(mac: String?): Boolean = normalizeMac(mac) != null

    fun magicPacket(mac: String): ByteArray {
        val hex = mac.replace(":", "").replace("-", "").replace(".", "")
        require(hex.length == 12 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "bad MAC: $mac" }
        val raw = ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return ByteArray(6) { 0xFF.toByte() } + ByteArray(96) { raw[it % 6] }
    }

    /**
     * Where the magic packets go (hub: wol.wol_targets). [wolHost] (255.255.255.255 by default), and
     * for a TV with an IPv4 address that isn't loopback also its /24 directed broadcast (a.b.c.255,
     * routed out the LAN interface even when the phone's default network isn't Wi-Fi) and the TV's
     * own address (unicast, while the router or phone still has its ARP entry). Ports 9 and 7 when
     * [wolPort] is 9; a custom port (the simulator) stays alone. Deduplicated, in that order.
     */
    fun targets(wolHost: String, wolPort: Int, tvHost: String?): List<Pair<String, Int>> {
        val hosts = mutableListOf(wolHost)
        val octets = tvHost?.split('.')?.takeIf { o -> o.size == 4 && o.all { it.toIntOrNull() in 0..255 } }
        if (octets != null && octets[0] != "127") {
            hosts += "${octets[0]}.${octets[1]}.${octets[2]}.255"
            hosts += tvHost
        }
        val ports = if (wolPort == 9) listOf(9, 7) else listOf(wolPort)
        return hosts.distinct().flatMap { h -> ports.map { h to it } }.distinct()
    }

    /** Send `packets` rounds to every MAC. Returns the number of datagrams sent. */
    suspend fun send(macs: List<String>, host: String = "255.255.255.255", port: Int = 9,
                     packets: Int = 3, intervalMs: Long = 100): Int =
        send(macs, listOf(host to port), packets, intervalMs)

    /** Send `packets` rounds to every MAC at every target. A target that can't be sent to (no route)
     *  is skipped; throws when no datagram at all left. Returns the number sent. */
    suspend fun send(
        macs: List<String>,
        targets: List<Pair<String, Int>>,
        packets: Int = 3,
        intervalMs: Long = 100,
        onFirstPacket: (() -> Unit)? = null,
    ): Int {
        val payloads = macs.map { magicPacket(it) }
        if (payloads.isEmpty() || targets.isEmpty() || packets <= 0) {
            throw IllegalArgumentException("no Wake-on-LAN targets or MACs")
        }
        val selector = SelectorManager(Dispatchers.Default)
        var sent = 0
        var firstError: Exception? = null
        try {
            val sock = aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", 0)) { broadcast = true }
            try {
                val addrs = targets.map { (h, p) -> InetSocketAddress(h, p) }
                for (i in 0 until packets) {
                    for (a in addrs) for (p in payloads) {
                        try {
                            sock.send(Datagram(buildPacket { write(p) }, a))
                            if (sent == 0) onFirstPacket?.invoke()
                            sent++
                        } catch (e: Exception) {
                            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                            if (firstError == null) firstError = e
                        }
                    }
                    if (i < packets - 1) delay(intervalMs)
                }
            } finally {
                sock.close()
            }
        } finally {
            selector.close()
        }
        if (sent == 0) throw (firstError ?: IllegalStateException("no Wake-on-LAN datagrams sent"))
        return sent
    }
}
