package app.remotetv.android.gadget

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * BLE provisioning protocol between the phone and the ESP32-S3 gadget. It is the same contract as
 * the iOS app (`RemoteTVCore/Gadget/GadgetBLEProtocol.swift`) and the firmware
 * (`firmware/esp32s3/src/device/ble_prov.cpp`, payloads in `lib/rtvcore/src/rtv/prov.h`).
 * Everything that must match the firmware is in this file.
 *
 * Flow: read `info` (identity + TLS key pin) -> write `key` (this phone's 256-bit key, confirmed on
 * `status.key`) -> write `wifi` -> wait for `status.state == "connected"` -> hand ip, port, pin, kid
 * and key to the brain. The link is LE Secure Connections with the gadget's static 6-digit passkey
 * (the system shows the passkey prompt; nothing to code).
 */
object GadgetBle {
    // 128-bit UUIDs; the last 12 hex digits spell "remote".
    val SERVICE: UUID = UUID.fromString("8F2E0001-2A8C-4C1E-9D5A-72656D6F7465")
    val INFO: UUID = UUID.fromString("8F2E0002-2A8C-4C1E-9D5A-72656D6F7465")    // read
    val WIFI: UUID = UUID.fromString("8F2E0003-2A8C-4C1E-9D5A-72656D6F7465")    // write with response
    val STATUS: UUID = UUID.fromString("8F2E0004-2A8C-4C1E-9D5A-72656D6F7465")  // read + notify
    val KEY: UUID = UUID.fromString("8F2E0005-2A8C-4C1E-9D5A-72656D6F7465")     // write with response

    /** Client Characteristic Configuration descriptor (enables notifications). */
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val LOCAL_NAME_PREFIX = "RemoteTV-"

    /** Largest single write the phone sends (same limit as iOS; SSID <= 32 and PSK <= 64 bytes fit). */
    const val MAX_WRITE_BYTES = 180

    /** ATT MTU the phone asks for, so `status` notifications (~80 bytes) are not cut at 20 bytes. */
    const val MTU = 247

    /** Brain store keys for the executor `hello` auth (same names as iOS, read by the shared core). */
    fun storeKidKey(host: String) = "gadget.kid.$host"
    fun storeKeyKey(host: String) = "gadget.key.$host"
}

internal val gadgetJson = Json { ignoreUnknownKeys = true; explicitNulls = false }

/** `info` characteristic (JSON, UTF-8). */
@Serializable
data class GadgetInfo(
    val id: String,
    val fw: String,
    val proto: List<Int> = emptyList(),
    val caps: Map<String, Boolean> = emptyMap(),
    @SerialName("pin_sha256") val pinSha256: String,
    val port: Int = 7878,
    /** Phones that already hold a key on this gadget (max 4). */
    val keys: Int? = null,
) {
    /** Short form for the owner to compare with the label or serial log (first 4 bytes), e.g. "3F2A-9C01". */
    val shortPin: String get() = pinSha256.take(8).uppercase().let { "${it.take(4)}-${it.drop(4)}" }
}

/** `wifi` characteristic write: `{"psk":"…","ssid":"…"}` (keys sorted, as on iOS). */
data class WifiCredentials(val ssid: String, val psk: String) {
    enum class Problem { SSID_LENGTH, PSK_LENGTH, TOO_LARGE }

    class Invalid(val problem: Problem) : IllegalArgumentException(problem.name)

    /** Same limits as the firmware's `parse_wifi_json`: ssid 1..32 bytes, psk empty or 8..64. */
    fun problem(): Problem? {
        val s = ssid.toByteArray(Charsets.UTF_8).size
        val p = psk.toByteArray(Charsets.UTF_8).size
        return when {
            s !in 1..32 -> Problem.SSID_LENGTH
            p != 0 && p !in 8..64 -> Problem.PSK_LENGTH
            encodeUnchecked().size > GadgetBle.MAX_WRITE_BYTES -> Problem.TOO_LARGE
            else -> null
        }
    }

    fun encode(): ByteArray {
        problem()?.let { throw Invalid(it) }
        return encodeUnchecked()
    }

    private fun encodeUnchecked(): ByteArray =
        JsonObject(sortedMapOf("psk" to JsonPrimitive(psk), "ssid" to JsonPrimitive(ssid))).toString().toByteArray(Charsets.UTF_8)

    override fun toString() = "WifiCredentials(ssid=$ssid, psk=<${psk.length} chars>)"
}

/** `status` characteristic (JSON, UTF-8), notified on every change. */
@Serializable
data class GadgetStatus(
    val state: String = "idle",          // idle | connecting | connected | failed
    val ip: String? = null,
    val port: Int? = null,
    val err: String? = null,             // auth | no_ap | dhcp | config | ...
    val key: String? = null,             // result of the last key write: "ok" or an error word
) {
    val isConnected: Boolean get() = state == "connected" && !ip.isNullOrBlank()
    val isFailed: Boolean get() = state == "failed"

    val userMessage: String get() = when (state) {
        "idle" -> "Waiting for Wi-Fi details"
        "connecting" -> "The gadget is joining Wi-Fi…"
        "connected" -> "The gadget is on Wi-Fi at ${ip ?: "?"}"
        "failed" -> when (err) {
            "auth" -> "Wrong Wi-Fi password"
            "no_ap" -> "Network not found (the gadget needs 2.4 GHz Wi-Fi)"
            "dhcp" -> "Joined Wi-Fi but got no address"
            "psk" -> "The Wi-Fi password must be 8 to 64 characters (or empty for an open network)"
            "ssid" -> "The network name must be 1 to 32 bytes"
            null, "" -> "Wi-Fi setup failed"
            else -> "Wi-Fi setup failed ($err)"
        }
        else -> "Gadget state: $state"
    }

    companion object {
        /** Words the firmware puts in `status.key` (prov.h `apply_key_json`, plus `window_closed`). */
        fun keyErrorMessage(word: String): String = when (word) {
            "keys_full" -> "The gadget already holds 4 phones. Remove one first (hold its button 10 s to clear all)."
            "window_closed" -> "The gadget's setup window is closed. Hold its button for 2 s and try again."
            else -> "The gadget refused this phone's key ($word)."
        }
    }
}

/**
 * `key` characteristic write: `{"key":"<64 hex>","kid":"and-…"}` (op defaults to "add"). Each phone has
 * its own revocable key; the brain proves it in the executor `hello` (see [GadgetAuth]).
 */
data class GadgetClientKey(val kid: String, val key: String) {
    init {
        require(KID.matches(kid)) { "kid must be 1..16 of [A-Za-z0-9._-]" }
        require(HEX64.matches(key)) { "key must be 64 lowercase hex chars" }
    }

    fun encode(): ByteArray =
        JsonObject(sortedMapOf("key" to JsonPrimitive(key), "kid" to JsonPrimitive(kid))).toString().toByteArray(Charsets.UTF_8)

    override fun toString() = "GadgetClientKey(kid=$kid, key=<secret>)"

    companion object {
        private val KID = Regex("[A-Za-z0-9._-]{1,16}")
        private val HEX64 = Regex("[0-9a-f]{64}")

        /** A fresh key and a key id unique to this phone ("and-" + 8 hex). */
        fun generate(random: SecureRandom = SecureRandom()): GadgetClientKey {
            val key = ByteArray(32).also(random::nextBytes)
            val id = ByteArray(4).also(random::nextBytes)
            return GadgetClientKey(kid = "and-" + id.toHex(), key = key.toHex())
        }
    }
}

/**
 * Client authentication inside `hello` on the executor link (firmware keystore.h):
 * `auth = hex(HMAC-SHA256(key, "rtv-exec-hello-v1|" + kid + "|" + nonce))`, nonce 16..128 chars.
 * The shared core does the hello; this is here so the app can test the key it wrote.
 */
object GadgetAuth {
    fun helloAuth(keyHex: String, kid: String, nonce: String): String? {
        val key = keyHex.hexToBytesOrNull()?.takeIf { it.size == 32 } ?: return null
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal("rtv-exec-hello-v1|$kid|$nonce".toByteArray(Charsets.UTF_8)).toHex()
    }
}

object GadgetCodec {
    class Unreadable(message: String) : IllegalArgumentException(message)

    fun decodeInfo(bytes: ByteArray): GadgetInfo {
        val info = try {
            gadgetJson.decodeFromString(GadgetInfo.serializer(), bytes.toString(Charsets.UTF_8))
        } catch (e: Exception) {
            throw Unreadable("info is not valid JSON: ${e.message}")
        }
        val pin = normalizePin(info.pinSha256) ?: throw Unreadable("pin_sha256 is not 32 bytes of hex")
        return info.copy(pinSha256 = pin)
    }

    /** null if the bytes are not a whole status object (e.g. a notification cut at the MTU). */
    fun decodeStatus(bytes: ByteArray): GadgetStatus? = try {
        gadgetJson.decodeFromString(GadgetStatus.serializer(), bytes.toString(Charsets.UTF_8))
    } catch (e: Exception) {
        null
    }

    /** "AB:CD:…", "abcd…", "sha256/abcd…" -> 64 lowercase hex chars, or null. */
    fun normalizePin(pin: String): String? =
        pin.trim().removePrefix("sha256/").removePrefix("SHA256:").filter { it != ':' && !it.isWhitespace() }
            .lowercase().takeIf { Regex("[0-9a-f]{64}").matches(it) }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun String.hexToBytesOrNull(): ByteArray? {
    if (length % 2 != 0 || !all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    return ByteArray(length / 2) { i -> substring(2 * i, 2 * i + 2).toInt(16).toByte() }
}
