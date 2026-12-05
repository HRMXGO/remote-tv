package app.remotetv.shared.exec

/**
 * Pluggable executor transport (8.4 frames). TCP(+TLS) now (5.10); BLE later.
 * `send`/`receive` move whole frame payloads (the JSON body); the transport owns any framing.
 */
interface ExecTransport {
    val description: String
    val isOpen: Boolean
    /** Throws on failure (unreachable, TLS pin mismatch, timeout). */
    suspend fun connect()
    suspend fun send(payload: ByteArray)
    /** Next payload, or null on clean end of stream. Throws FrameError / IO errors. */
    suspend fun receive(): ByteArray?
    suspend fun close()
}

/** A connected byte stream (platform socket). */
interface RawSocket {
    /** Reads up to buf.size bytes; returns -1 on end of stream. */
    suspend fun read(buf: ByteArray): Int
    suspend fun write(bytes: ByteArray)
    fun close()
    /** Hex SHA-256 of the peer certificate's SubjectPublicKeyInfo (TLS only), if known. */
    val peerPinSha256: String?
}

class PinMismatch(expected: String, actual: String?) :
    Exception("executor TLS key pin mismatch (expected $expected, got ${actual ?: "unknown"})")

/**
 * Opens a TCP connection, optionally TLS. With TLS and a non-null [pinSha256], the peer's SPKI
 * SHA-256 (hex) must match or the call throws [PinMismatch]. With a null pin any certificate is
 * accepted (trust on first use); the observed pin is in [RawSocket.peerPinSha256].
 */
expect suspend fun openRawSocket(host: String, port: Int, tls: Boolean, pinSha256: String?, timeoutMs: Long): RawSocket

/** Length-prefixed frames over a byte stream. */
abstract class StreamTransport : ExecTransport {
    private val decoder = FrameDecoder()
    private val ready = ArrayDeque<ByteArray>()
    private val rbuf = ByteArray(8192)

    protected abstract suspend fun rawRead(buf: ByteArray): Int
    protected abstract suspend fun rawWrite(bytes: ByteArray)

    override suspend fun send(payload: ByteArray) = rawWrite(Framing.wrap(payload))

    override suspend fun receive(): ByteArray? {
        while (ready.isEmpty()) {
            val n = rawRead(rbuf)
            if (n < 0) {
                if (decoder.buffered > 0) throw FrameError("truncated frame")
                return null
            }
            ready.addAll(decoder.feed(rbuf, 0, n))
        }
        return ready.removeFirst()
    }
}

/** Remote-executor profile (5.10): TCP on the LAN (default port 8444 on the Pi, 7878 on the gadget), TLS with a pinned key. */
class TcpTransport(
    val host: String,
    val port: Int,
    val tls: Boolean = true,
    val pinSha256: String? = null,
    val connectTimeoutMs: Long = 2000,
) : StreamTransport() {
    private var sock: RawSocket? = null
    /** Pin seen on the last TLS connection (store it after a trust-on-first-use pairing). */
    var observedPinSha256: String? = null
        private set

    override val description: String get() = "${if (tls) "tls" else "tcp"}://$host:$port"
    override val isOpen: Boolean get() = sock != null

    override suspend fun connect() {
        val s = openRawSocket(host, port, tls, pinSha256?.lowercase()?.replace(":", ""), connectTimeoutMs)
        observedPinSha256 = s.peerPinSha256
        sock = s
    }

    override suspend fun rawRead(buf: ByteArray): Int {
        val s = sock ?: return -1
        return s.read(buf)
    }

    override suspend fun rawWrite(bytes: ByteArray) {
        (sock ?: throw IllegalStateException("not connected")).write(bytes)
    }

    override suspend fun close() {
        sock?.close()
        sock = null
    }
}
