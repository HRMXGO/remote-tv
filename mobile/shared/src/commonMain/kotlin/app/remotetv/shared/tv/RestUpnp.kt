package app.remotetv.shared.tv

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.cancellation.CancellationException

internal val tvJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** Run a network call; timeouts and transport errors become [TvUnreachable]. */
internal suspend fun <T> net(timeoutMs: Long, what: String, block: suspend () -> T): T {
    try {
        return withTimeout(timeoutMs) { block() }
    } catch (e: TimeoutCancellationException) {
        throw TvUnreachable("$what: timeout")
    } catch (e: CancellationException) {
        throw e
    } catch (e: TvHttpError) {
        throw e
    } catch (e: TvUnreachable) {
        throw e
    } catch (e: Exception) {
        throw TvUnreachable("$what: ${e::class.simpleName}: ${e.message}")
    }
}

/** REST :8001 client (hub/remotetv/tv/http.py `RestClient`). */
class TvRest(private val cfg: TvConfig, private val http: () -> HttpClient) {
    val base: String get() = "http://${cfg.host}:${cfg.restPort}/api/v2/"

    private suspend fun req(method: HttpMethod, path: String, timeoutMs: Long? = null): JsonObject? {
        val text = net(timeoutMs ?: cfg.restTimeoutMs, "rest $path") {
            val r: HttpResponse = http().request(base + path) {
                this.method = method
                // Samsung REST closes the socket after every response without saying so (2020 TU7000).
                // Without this, a pooling client reuses the dead socket and every other call fails.
                header(HttpHeaders.Connection, "close")
            }
            val body = r.bodyAsText()
            if (r.status.value >= 400) throw TvHttpError(r.status.value, body)
            body
        }
        return try { tvJson.parseToJsonElement(text) as? JsonObject } catch (e: Exception) { null }
    }

    suspend fun deviceInfo(timeoutMs: Long? = null): JsonObject = req(HttpMethod.Get, "", timeoutMs) ?: JsonObject(emptyMap())

    /** null if the TV says the app is not installed (404). Uses [TvConfig.appStatusTimeoutMs]. */
    suspend fun appStatus(appId: String): JsonObject? = try {
        req(HttpMethod.Get, "applications/$appId", cfg.appStatusTimeoutMs) ?: JsonObject(emptyMap())
    } catch (e: TvHttpError) {
        if (e.status == 404) null else throw e
    }

    suspend fun launch(appId: String) { req(HttpMethod.Post, "applications/$appId", cfg.launchTimeoutMs) }
    suspend fun closeApp(appId: String) { req(HttpMethod.Delete, "applications/$appId") }
}

/** UPnP RenderingControl over SOAP (hub/remotetv/tv/http.py `UpnpClient`). */
class TvUpnp(private val cfg: TvConfig, private val http: () -> HttpClient) {
    private var controlUrl: String? = null
    val origin: String get() = "http://${cfg.host}:${cfg.upnpPort}"

    private suspend fun discover(): String {
        controlUrl?.let { return it }
        val xml = net(cfg.restTimeoutMs, "upnp description") {
            val r = http().get(origin + cfg.upnpDescPath)
            if (r.status.value >= 400) throw TvHttpError(r.status.value)
            r.bodyAsText()
        }
        var url: String? = null
        val svc = Regex("<(?:\\w+:)?service>([\\s\\S]*?)</(?:\\w+:)?service>")
        for (m in svc.findAll(xml)) {
            val block = m.groupValues[1]
            val stype = tag(block, "serviceType") ?: ""
            if ("RenderingControl" in stype) { url = tag(block, "controlURL"); break }
        }
        var u = (url ?: "/upnp/control/RenderingControl1").trim()
        if (!u.startsWith("http")) u = origin + (if (u.startsWith("/")) "" else "/") + u
        controlUrl = u
        return u
    }

    private suspend fun soap(action: String, args: List<Pair<String, Any>>): String {
        val url = discover()
        val bodyArgs = args.joinToString("") { (k, v) -> "<$k>${xmlEscape(v.toString())}</$k>" }
        val envelope = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>" +
            "<u:$action xmlns:u=\"$RC_SERVICE\">$bodyArgs</u:$action>" +
            "</s:Body></s:Envelope>"
        try {
            return net(cfg.restTimeoutMs, "upnp $action") {
                val r = http().post(url) {
                    header("SOAPACTION", "\"$RC_SERVICE#$action\"")
                    setBody(TextContent(envelope, ContentType.parse("text/xml; charset=\"utf-8\"")))
                }
                val text = r.bodyAsText()
                if (r.status.value >= 400) throw TvHttpError(r.status.value, text)
                text
            }
        } catch (e: TvUnreachable) {
            controlUrl = null   // rediscover next time (address/port may have changed)
            throw e
        }
    }

    suspend fun getVolume(): Int {
        val xml = soap("GetVolume", listOf("InstanceID" to 0, "Channel" to "Master"))
        return field(xml, "CurrentVolume").toInt()
    }

    suspend fun setVolume(level: Int) {
        soap("SetVolume", listOf("InstanceID" to 0, "Channel" to "Master", "DesiredVolume" to level))
    }

    suspend fun getMute(): Boolean {
        val xml = soap("GetMute", listOf("InstanceID" to 0, "Channel" to "Master"))
        return field(xml, "CurrentMute") in setOf("1", "true", "True")
    }

    suspend fun setMute(on: Boolean) {
        soap("SetMute", listOf("InstanceID" to 0, "Channel" to "Master", "DesiredMute" to (if (on) 1 else 0)))
    }

    companion object {
        const val RC_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"

        internal fun tag(xml: String, name: String): String? =
            Regex("<(?:\\w+:)?$name(?:\\s[^>]*)?>([\\s\\S]*?)</(?:\\w+:)?$name>")
                .find(xml)?.groupValues?.get(1)?.trim()

        /** Throws IllegalArgumentException (a "ValueError") if missing. */
        internal fun field(xml: String, name: String): String =
            tag(xml, name) ?: throw IllegalArgumentException("$name missing in SOAP response")

        internal fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
