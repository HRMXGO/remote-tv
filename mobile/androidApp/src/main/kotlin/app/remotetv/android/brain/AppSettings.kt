package app.remotetv.android.brain

import android.content.Context
import app.remotetv.shared.BrainConfig
import app.remotetv.shared.InputPort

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
    )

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

        /** Accepts "AB:CD:..", "abcd..", "sha256/abcd.." -> lowercase hex. */
        fun normalizePin(pin: String): String =
            pin.trim().removePrefix("sha256/").removePrefix("SHA256:").filter { it.isLetterOrDigit() }.lowercase()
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
            .apply()
    }
}
