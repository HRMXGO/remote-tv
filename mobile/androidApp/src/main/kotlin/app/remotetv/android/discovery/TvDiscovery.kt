package app.remotetv.android.discovery

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL

data class FoundTv(val host: String, val name: String? = null, val model: String? = null, val mac: String? = null)

/**
 * Finds Samsung TVs on the Wi-Fi with SSDP (urn:samsung.com:device:RemoteControlReceiver:1),
 * then reads name, model and Wi-Fi MAC (for Wake-on-LAN) from REST `GET :8001/api/v2/`.
 * Only the local network is touched.
 */
class TvDiscovery(private val context: Context) {

    suspend fun scan(timeoutMs: Int = 3000, restPort: Int = 8001): List<FoundTv> = withContext(Dispatchers.IO) {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("remotetv-ssdp").apply { setReferenceCounted(false); acquire() }
        val hosts = linkedSetOf<String>()
        try {
            MulticastSocket(null).use { sock ->
                sock.reuseAddress = true
                sock.bind(InetSocketAddress(0))
                sock.soTimeout = 400
                val group = InetAddress.getByName("239.255.255.250")
                for (st in SEARCH_TARGETS) {
                    val msg = mSearch(st).toByteArray()
                    repeat(2) { sock.send(DatagramPacket(msg, msg.size, group, 1900)) }
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try { sock.receive(pkt) } catch (_: SocketTimeoutException) { continue }
                    val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    parseSsdp(text)?.let { hosts += it } ?: pkt.address?.hostAddress?.let {
                        if (text.contains("samsung", ignoreCase = true)) hosts += it
                    }
                }
            }
        } finally {
            lock.release()
        }
        keepTvs(hosts.map { describe(it, restPort) })
    }

    suspend fun describe(host: String, restPort: Int = 8001): FoundTv = withContext(Dispatchers.IO) {
        try {
            val c = URL("http://$host:$restPort/api/v2/").openConnection()
            c.connectTimeout = 1500; c.readTimeout = 1500
            parseDeviceInfo(host, c.getInputStream().bufferedReader().readText())
        } catch (_: Exception) {
            FoundTv(host)
        }
    }

    companion object {
        const val ST_SAMSUNG = "urn:samsung.com:device:RemoteControlReceiver:1"
        const val ST_DIAL = "urn:dial-multiscreen-org:service:dial:1"
        const val ST_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"

        /** A 2020 TU7000 doesn't answer ST_SAMSUNG at all (2026-12-05); it answers DIAL and the UPnP
         *  MediaRenderer with "SERVER: Samsung-Linux/4.1". Older and newer sets answer ST_SAMSUNG. */
        val SEARCH_TARGETS = listOf(ST_SAMSUNG, ST_DIAL, ST_RENDERER)

        /** A Samsung soundbar also answers MediaRenderer: keep the hosts whose /api/v2/ named a TV,
         *  unless none did (then show them all; the owner picks). */
        fun keepTvs(found: List<FoundTv>): List<FoundTv> =
            found.filter { it.name != null || it.model != null }.ifEmpty { found }

        fun mSearch(st: String): String =
            "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n"

        /** Returns the host of the LOCATION header of a Samsung SSDP answer, else null. */
        fun parseSsdp(response: String): String? {
            val headers = response.split("\r\n", "\n").drop(1).mapNotNull { line ->
                val i = line.indexOf(':')
                if (i <= 0) null else line.substring(0, i).trim().lowercase() to line.substring(i + 1).trim()
            }.toMap()
            val st = headers["st"] ?: headers["nt"] ?: ""
            val server = headers["server"] ?: ""
            if (!st.contains("samsung", true) && !server.contains("samsung", true)) return null
            val loc = headers["location"] ?: return null
            return runCatching { URI(loc).host }.getOrNull()?.takeIf { it.isNotEmpty() }
        }

        /** Parses `GET /api/v2/` (`{"device":{"name","modelName","wifiMac",...}, "name": ...}`). */
        fun parseDeviceInfo(host: String, body: String): FoundTv {
            val root = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return FoundTv(host)
            val dev = root["device"] as? JsonObject
            fun s(o: JsonObject?, k: String) = o?.get(k)?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
            return FoundTv(
                host = host,
                name = s(dev, "name") ?: s(root, "name"),
                model = s(dev, "modelName"),
                mac = s(dev, "wifiMac"),
            )
        }
    }
}
