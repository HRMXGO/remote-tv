package app.remotetv.shared.exec

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/** Hex SHA-256 of a certificate's SubjectPublicKeyInfo (DER). */
fun spkiSha256(cert: X509Certificate): String =
    MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded).joinToString("") { "%02x".format(it) }

/** Trust manager that accepts exactly one pinned key (or any key when pin is null, recording it). */
private class PinTrustManager(private val pin: String?) : X509TrustManager {
    @Volatile var observed: String? = null
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("client mode only")
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("no certificate")
        val got = spkiSha256(leaf)
        observed = got
        if (pin != null && got != pin) throw CertificateException(PinMismatch(pin, got).message)
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private class JvmRawSocket(private val s: Socket, override val peerPinSha256: String?) : RawSocket {
    private val input: InputStream = s.getInputStream()
    private val output: OutputStream = s.getOutputStream()
    override suspend fun read(buf: ByteArray): Int = withContext(Dispatchers.IO) { input.read(buf) }
    override suspend fun write(bytes: ByteArray) = withContext(Dispatchers.IO) { output.write(bytes); output.flush() }
    override fun close() { runCatching { s.close() } }
}

actual suspend fun openRawSocket(host: String, port: Int, tls: Boolean, pinSha256: String?, timeoutMs: Long): RawSocket =
    withContext(Dispatchers.IO) {
        val plain = Socket()
        try {
            plain.tcpNoDelay = true
            plain.connect(InetSocketAddress(host, port), timeoutMs.toInt())
            if (!tls) return@withContext JvmRawSocket(plain, null)
            val tm = PinTrustManager(pinSha256)
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf(tm), null)
            val ssl = ctx.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            ssl.soTimeout = timeoutMs.toInt()
            try {
                ssl.startHandshake()
            } catch (e: Exception) {
                if (pinSha256 != null && tm.observed != null && tm.observed != pinSha256) throw PinMismatch(pinSha256, tm.observed)
                throw e
            }
            ssl.soTimeout = 0
            JvmRawSocket(ssl, tm.observed)
        } catch (e: Exception) {
            runCatching { plain.close() }
            throw e
        }
    }
