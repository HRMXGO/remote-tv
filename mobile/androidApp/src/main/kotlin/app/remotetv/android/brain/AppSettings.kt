package app.remotetv.android.brain

import android.content.Context
import app.remotetv.shared.BrainConfig
import app.remotetv.shared.InputPort
import java.net.URI

/** Non-secret settings (secrets live in [KeystoreStore]). */
data class AppSettings(
    val tvHost: String? = null,
    val tvMac: String? = null,
    val tvName: String = "Remote TV (Android)",
    val tvTls: Boolean = true,
    val tvRestPort: Int = 8001,
    val tvWsPort: Int = 8002,
    val tvUpnpPort: Int = 9197,
    val gadgetHost: String? = null,
    val gadgetPort: Int = 7878,
    val gadgetPin: String? = null,
    val audioOutput: String = "tv_speakers",
    /** "HDMI1=PlayStation, HDMI2=Apple TV" style list; empty = HDMI1..HDMI4 unlabeled. */
    val inputs: String = "",
    val useGeminiNano: Boolean = true,
    val useLiteRt: Boolean = true,
    val modelUrl: String = "",
    val modelConsent: Boolean = false,
    /** Off by default: if the phone has no on-device recognizer, voice is unavailable. */
    val allowNetworkSpeech: Boolean = false,
    /** Power mode: Inkling on the family's own AI computer (the DGX Spark), reached over Tailscale or
     *  the LAN, goes first in the model chain. Off keeps the URLs. */
    val powerMode: Boolean = false,
    /** Its OpenAI-compatible model server, e.g. "http://100.x.y.z:8000/v1" (BrainConfig.powerModelUrl). */
    val powerModelUrl: String = "",
    /** Its AI manager (deploy/spark), e.g. "http://100.x.y.z:8090"; empty = the model is always on. */
    val aiWakeUrl: String = "",
) {
    fun inputPorts(): List<InputPort> = parseInputs(inputs)

    fun toBrainConfig(): BrainConfig = BrainConfig(
        tvHost = tvHost?.trim()?.takeIf { it.isNotEmpty() },
        tvMac = tvMac?.trim()?.takeIf { it.isNotEmpty() },
        tvName = tvName,
        tvRestPort = tvRestPort,
        tvWsPort = tvWsPort,
        tvUpnpPort = tvUpnpPort,
        tvTls = tvTls,
        gadgetHost = gadgetHost?.trim()?.takeIf { it.isNotEmpty() },
        gadgetPort = gadgetPort,
        gadgetPinSha256 = gadgetPin?.let { normalizePin(it) }?.takeIf { it.isNotEmpty() },
        audioOutput = audioOutput,
        inputs = inputPorts(),
    ).let { c ->
        // No usable model server: leave the AI manager alone too (it would start a model nothing uses).
        powerModelOrNull()?.let { c.withPowerMode(it, normalizeUrl(aiWakeUrl)) } ?: c
    }

    /** The model server URL when power mode is on and the URL is valid; null otherwise. */
    fun powerModelOrNull(): String? = if (powerMode) normalizeUrl(powerModelUrl, MODEL_PATH) else null

    companion object {
        /** Valid entries only: unknown ports are dropped (see [invalidInputs] for the form). */
        fun parseInputs(text: String): List<InputPort> = parseAll(text).filter { isKnownPort(it.port) }

        /** Port names in [text] the TV has no key for, e.g. "VOLUME15" when a command was typed here by mistake. */
        fun invalidInputs(text: String): List<String> = parseAll(text).map { it.port }.filterNot(::isKnownPort)

        /** HDMI1..HDMI9 and TV (the tuner): the inputs the brain can switch to with a key. */
        fun isKnownPort(port: String): Boolean = port == "TV" || Regex("HDMI[1-9]").matches(port)

        private fun parseAll(text: String): List<InputPort> =
            text.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.map { item ->
                val (port, label) = item.split('=', limit = 2).let { it[0].trim() to it.getOrNull(1)?.trim() }
                InputPort(port.uppercase().replace(" ", ""), label?.takeIf { it.isNotEmpty() })
            }

        /** vLLM serves the OpenAI API under /v1. */
        const val MODEL_PATH = "/v1"

        /** "http(s)://host[:port][/path]", trimmed and without a trailing slash; [defaultPath] when the URL
         *  has no path (a model server typed as "http://host:8000"). null when it isn't such a URL. */
        fun normalizeUrl(text: String, defaultPath: String? = null): String? {
            val t = text.trim().trimEnd('/')
            val u = runCatching { URI(t) }.getOrNull() ?: return null
            if (u.scheme?.lowercase() !in setOf("http", "https") || u.host.isNullOrEmpty()) return null
            if (u.rawQuery != null || u.rawFragment != null || u.rawUserInfo != null) return null
            return if (u.rawPath.isNullOrEmpty() && defaultPath != null) t + defaultPath else t
        }

        /** Accepts "AB:CD:..", "abcd..", "sha256/abcd.." -> lowercase hex. */
        fun normalizePin(pin: String): String =
            pin.trim().removePrefix("sha256/").removePrefix("SHA256:").filter { it.isLetterOrDigit() }.lowercase()

        /** Resolve the MAC when selecting or updating a TV host: never carry a previous host's MAC onto a new host. */
        fun resolvedTvMac(currentHost: String?, currentMac: String?, nextHost: String, nextMac: String?): String? {
            val sameHost = currentHost?.trim()?.equals(nextHost.trim(), ignoreCase = true) == true
            val candidate = nextMac?.trim()?.takeIf { it.isNotEmpty() }
            return candidate ?: if (sameHost) currentMac?.trim()?.takeIf { it.isNotEmpty() } else null
        }
    }
}

class SettingsRepo(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val d = AppSettings()
        return AppSettings(
            tvHost = p.getString("tvHost", d.tvHost),
            tvMac = p.getString("tvMac", d.tvMac),
            tvName = p.getString("tvName", d.tvName) ?: d.tvName,
            tvTls = p.getBoolean("tvTls", d.tvTls),
            tvRestPort = p.getInt("tvRestPort", d.tvRestPort),
            tvWsPort = p.getInt("tvWsPort", d.tvWsPort),
            tvUpnpPort = p.getInt("tvUpnpPort", d.tvUpnpPort),
            gadgetHost = p.getString("gadgetHost", d.gadgetHost),
            gadgetPort = p.getInt("gadgetPort", d.gadgetPort),
            gadgetPin = p.getString("gadgetPin", d.gadgetPin),
            audioOutput = p.getString("audioOutput", d.audioOutput) ?: d.audioOutput,
            inputs = p.getString("inputs", d.inputs) ?: d.inputs,
            useGeminiNano = p.getBoolean("useGeminiNano", d.useGeminiNano),
            useLiteRt = p.getBoolean("useLiteRt", d.useLiteRt),
            modelUrl = p.getString("modelUrl", d.modelUrl) ?: d.modelUrl,
            modelConsent = p.getBoolean("modelConsent", d.modelConsent),
            allowNetworkSpeech = p.getBoolean("allowNetworkSpeech", d.allowNetworkSpeech),
            powerMode = p.getBoolean("powerMode", d.powerMode),
            powerModelUrl = p.getString("powerModelUrl", d.powerModelUrl) ?: d.powerModelUrl,
            aiWakeUrl = p.getString("aiWakeUrl", d.aiWakeUrl) ?: d.aiWakeUrl,
        )
    }

    fun save(s: AppSettings) {
        p.edit()
            .putString("tvHost", s.tvHost).putString("tvMac", s.tvMac).putString("tvName", s.tvName)
            .putBoolean("tvTls", s.tvTls).putInt("tvRestPort", s.tvRestPort).putInt("tvWsPort", s.tvWsPort)
            .putInt("tvUpnpPort", s.tvUpnpPort)
            .putString("gadgetHost", s.gadgetHost).putInt("gadgetPort", s.gadgetPort).putString("gadgetPin", s.gadgetPin)
            .putString("audioOutput", s.audioOutput).putString("inputs", s.inputs)
            .putBoolean("useGeminiNano", s.useGeminiNano).putBoolean("useLiteRt", s.useLiteRt)
            .putString("modelUrl", s.modelUrl).putBoolean("modelConsent", s.modelConsent)
            .putBoolean("allowNetworkSpeech", s.allowNetworkSpeech)
            .putBoolean("powerMode", s.powerMode).putString("powerModelUrl", s.powerModelUrl)
            .putString("aiWakeUrl", s.aiWakeUrl)
            .apply()
    }
}
