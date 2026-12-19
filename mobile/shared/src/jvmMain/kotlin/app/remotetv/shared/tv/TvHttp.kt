package app.remotetv.shared.tv

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

actual fun createTvHttpClient(onPeerCert: (host: String, sha256Hex: String) -> Unit): HttpClient {
    // Accept the TV's self-signed certificate; the driver pins it after the first pairing.
    val tm = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: return
            val fp = MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02x".format(it) }
            onPeerCert("", fp)
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), SecureRandom()) }
    return HttpClient(OkHttp) {
        expectSuccess = false
        install(WebSockets)
        engine {
            config {
                sslSocketFactory(ssl.socketFactory, tm)
                hostnameVerifier { _, _ -> true }
                connectTimeout(4, TimeUnit.SECONDS)
                retryOnConnectionFailure(false)
                pingInterval(30, TimeUnit.SECONDS)
            }
        }
    }
}
