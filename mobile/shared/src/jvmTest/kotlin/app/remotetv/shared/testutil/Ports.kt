package app.remotetv.shared.testutil

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** Free-port helpers. On macOS a wildcard bind succeeds even when another process holds
 *  127.0.0.1:<port>, so probe the loopback address explicitly (bind + connect). */
object Ports {
    private val lo: InetAddress = InetAddress.getByName("127.0.0.1")

    fun free(p: Int): Boolean {
        val bindable = try {
            ServerSocket().use { it.reuseAddress = false; it.bind(InetSocketAddress(lo, p)); true }
        } catch (e: Exception) { false }
        if (!bindable) return false
        val answered = try { Socket().use { it.connect(InetSocketAddress(lo, p), 100); true } } catch (e: Exception) { false }
        return !answered
    }

    /** An OS-assigned free loopback port. */
    fun ephemeral(): Int = ServerSocket(0, 50, lo).use { it.localPort }
}
