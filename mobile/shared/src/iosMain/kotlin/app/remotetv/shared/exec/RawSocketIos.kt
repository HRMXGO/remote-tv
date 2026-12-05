package app.remotetv.shared.exec

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.tls.tls
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.coroutineContext

private class KtorRawSocket(
    private val selector: SelectorManager,
    private val s: Socket,
    override val peerPinSha256: String?,
) : RawSocket {
    private val input: ByteReadChannel = s.openReadChannel()
    private val output: ByteWriteChannel = s.openWriteChannel(autoFlush = true)
    override suspend fun read(buf: ByteArray): Int = input.readAvailable(buf, 0, buf.size)
    override suspend fun write(bytes: ByteArray) { output.writeFully(bytes, 0, bytes.size); output.flush() }
    override fun close() { runCatching { s.close() }; runCatching { selector.close() } }
}

/**
 * iOS: TCP via ktor-network, TLS via ktor-network-tls.
 * TODO(pin): ktor-network-tls on Kotlin/Native does not expose the peer certificate, so the SPKI
 * pin is NOT checked on iOS yet (peerPinSha256 = null). Replace with a Network.framework
 * (nw_connection + sec_protocol_options_set_verify_block) transport before shipping. Until then
 * a non-null pin makes TLS connections fail closed rather than run unpinned.
 */
actual suspend fun openRawSocket(host: String, port: Int, tls: Boolean, pinSha256: String?, timeoutMs: Long): RawSocket {
    if (tls && pinSha256 != null) throw PinMismatch(pinSha256, "unverifiable on iOS (pin check not implemented)")
    val selector = SelectorManager(Dispatchers.IO)
    try {
        val raw = withTimeout(timeoutMs) { aSocket(selector).tcp().connect(host, port) }
        val s = if (tls) raw.tls(coroutineContext) { serverName = host } else raw
        return KtorRawSocket(selector, s, null)
    } catch (e: Exception) {
        selector.close()
        throw e
    }
}
