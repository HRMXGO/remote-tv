package app.remotetv.shared.core

/** Port of hub/remotetv/core/config.py (the parts the phone brain uses). */
data class InputCfg(
    val port: String,
    val label: String = "",
    val aliases: List<String> = emptyList(),
    val mechanism: String = "untested",   // "key" | "source_list" | "untested" (treated as "key")
)

data class AppCfg(val name: String, val id: String, val aliases: List<String> = emptyList())

data class WakeCfg(
    val evidenceTimeoutMs: Long = 10_000,
    val wsWaitMs: Long = 10_000,
    val uiReadyMs: Long = 5_000,
    val pollMs: Long = 500,
)

data class ProfileCfg(
    val audioOutput: String = "tv_speakers",   // tv_speakers | cec_audio | other | unknown
    val landing: String = "leave",             // leave | home | app:<id> | last_app
    val keyIntervalMs: Long = 150,
    val holdRepeatMs: Long = 200,
    val cecIvoInputEffect: String = "unknown", // none | switches_to_hub | unknown
    val irDiscreteOn: String = "untested",     // proven | untested | broken
    val irEnabled: Boolean = false,
    val playPauseMode: String = "alternate",   // alternate | play_key
    val wake: WakeCfg = WakeCfg(),
)

data class CoreConfig(
    val profile: ProfileCfg = ProfileCfg(),
    val inputs: List<InputCfg> = emptyList(),
    val apps: List<AppCfg> = emptyList(),
    val textMethod: String? = null,            // force "network_text" | "hid_typing"
    val tvMacs: List<String> = emptyList(),    // for executor wol.tx (gadget topology)
)
