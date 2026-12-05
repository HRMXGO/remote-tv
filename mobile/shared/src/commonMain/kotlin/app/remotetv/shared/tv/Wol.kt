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
    fun magicPacket(mac: String): ByteArray {
        val hex = mac.replace(":", "").replace("-", "").replace(".", "")
        require(hex.length == 12 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) { "bad MAC: $mac" }
        val raw = ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return ByteArray(6) { 0xFF.toByte() } + ByteArray(96) { raw[it % 6] }
    }

    /** Send `packets` rounds to every MAC. Returns the number of datagrams sent. */
    suspend fun send(macs: List<String>, host: String = "255.255.255.255", port: Int = 9,
                     packets: Int = 3, intervalMs: Long = 100): Int {
        val payloads = macs.map { magicPacket(it) }
        val selector = SelectorManager(Dispatchers.Default)
        var sent = 0
        try {
            val sock = aSocket(selector).udp().bind(InetSocketAddress("0.0.0.0", 0)) { broadcast = true }
            try {
                val target = InetSocketAddress(host, port)
                for (i in 0 until packets) {
                    for (p in payloads) {
                        sock.send(Datagram(buildPacket { write(p) }, target))
                        sent++
                    }
                    if (i < packets - 1) delay(intervalMs)
                }
            } finally {
                sock.close()
            }
        } finally {
            selector.close()
        }
        return sent
    }
}
