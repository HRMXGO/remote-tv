package app.remotetv.shared.tv

import app.remotetv.shared.AppInfo
import app.remotetv.shared.KeyValueStore
import app.remotetv.shared.Status
import app.remotetv.shared.StepResult
import app.remotetv.shared.TVState
import app.remotetv.shared.ToolCall
import app.remotetv.shared.bool
import app.remotetv.shared.core.TvDriver
import app.remotetv.shared.jsonOf
import app.remotetv.shared.monoMs
import app.remotetv.shared.str
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Samsung Tizen driver over WSS :8002, REST :8001, UPnP :9197 and Wake-on-LAN
 * (port of hub/remotetv/tv/driver.py `SamsungTVDriver`).
 *
 * Status rules (plan 4.6/4.7): relative actions (keys, text, volume steps, toggles) are sent once;
 * `FAILED` means delivery provably did not happen (`data.delivered == false`). A sent key is
 * `SENT_UNVERIFIED`. Absolute actions (launch, set volume, set mute) are verified by readback.
 *
 * The TV token, certificate pin and learned MAC live in [store] under `tv.token.<host>`,
 * `tv.cert.<host>`, `tv.mac.<host>`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SamsungTv(
    val cfg: TvConfig,
    store: KeyValueStore,
    http: HttpClient? = null,
) : TvDriver {
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serial)
    private var lastPeerCert: String? = null
    private val ownsHttp = http == null
    private var httpClient: HttpClient? = http
    private fun http(): HttpClient = httpClient ?: createTvHttpClient { _, fp -> lastPeerCert = fp }.also { httpClient = it }

    val tokens = TvTokens(store, cfg.host)
    private val listeners = mutableListOf<TvListener>()
    val rest = TvRest(cfg, ::http)
    val upnp = TvUpnp(cfg, ::http)
    private val remote = RemoteChannel(cfg, tokens, ::http, ::emit, ::probe, scope,
        peerCert = { lastPeerCert }, resetPeerCert = { lastPeerCert = null })
    private val keyLock = Mutex()
    private var lastKeyAt = 0L
    private var textSession: Int? = null   // remote.imeSession the broadcast was sent for
    private var lastLaunched: String? = null
    private var appsCache: List<AppInfo>? = null
    private var wakeSentAt: Long? = null
    private var restReachable: Boolean? = null
    /** PowerState in the last REST answer ("on", "standby", ...); null = REST didn't answer. Hub: rest_power_state. */
    private var restPowerState: String? = null
    private var restPowerAt: Long? = null
    private var strongOn = false
    /** Redacted timing callback invoked immediately when the first WoL UDP packet leaves. */
    var onFirstWakePacket: (() -> Unit)? = null
    var device: JsonObject = JsonObject(emptyMap())
        private set

    // ------------------------------------------------------------ plumbing
    /** cb(event, data). Events: "conn_state" {"state","detail"}, "cert_changed", and every TV event. */
    fun addListener(cb: TvListener) { listeners.add(cb) }

    private fun emit(event: String, data: JsonObject) {
        for (cb in listeners.toList()) try { cb(event, data) } catch (_: Exception) {}
    }

    private suspend fun probe(): Boolean = try {
        val info = rest.deviceInfo(1500)
        val pf = ((info["device"] as? JsonObject)?.get("PowerState").str ?: "").lowercase()
        pf != "standby" && pf != "off"
    } catch (e: Exception) {
        if (e is kotlin.coroutines.cancellation.CancellationException) throw e; false
    }

    override val connectionState: String get() = remote.state
    override val paired: Boolean get() = remote.hasCredentials()
    override val hasObservedStandby: Boolean
        get() = restPowerState == "standby" && restPowerAt?.let { monoMs() - it <= STANDBY_FRESH_MS } == true
    val imeOpen: Boolean get() = remote.imeOpen
    val certChanged: Boolean get() = remote.certChanged

    private suspend fun <T> on(block: suspend () -> T): T = withContext(serial) { block() }

    // ------------------------------------------------------------ lifecycle
    /** Open the remote channel (pairs if needed: the TV shows Allow; listen for
     *  conn_state=awaiting_allow). Throws [TvUnreachable] / [PairingException]. */
    override suspend fun connect() = on {
        remote.connect(allowPairing = true)
        scope.launch { refreshDeviceInfo() }
        Unit
    }

    /** Explicit pairing from the app. Returns the final connection state value. Never throws. */
    suspend fun pair(): String = on {
        try { remote.connect(allowPairing = true) } catch (_: TvUnreachable) {} catch (_: PairingException) {}
        remote.state
    }

    /** tv.prewarm (6.2): reopen the socket if it dropped, without prompting a new pairing. */
    override suspend fun prewarm() = on { ensureWs(); Unit }

    /** Saved-only connect: requires stored credentials under lock and never prompts Allow. */
    override suspend fun connectSaved(): Boolean = on { ensureWs() }

    /** Bounded liveness check for an existing connected session. */
    override suspend fun checkLiveness(timeoutMs: Long): Boolean = on { remote.checkLiveness(timeoutMs) }

    override fun noteFreshBootEvidence() = remote.noteFreshBootEvidence()

    internal suspend fun setSavedOnlyMode(enabled: Boolean) = on { remote.setSavedOnlyPolicy(enabled) }

    fun forgetPairing() { tokens.token = null }
    fun acceptNewCert() = remote.acceptNewCert()

    override suspend fun close() {
        on { remote.close() }
        if (ownsHttp) httpClient?.close()
        httpClient = null
        scope.cancel()
    }

    /** Close the WebSocket as if the network dropped (tests). */
    suspend fun dropForTest() = on { remote.dropForTest() }

    private suspend fun ensureWs(): Boolean {
        if (remote.connected) return true
        return try {
            remote.connect(allowPairing = false)
            scope.launch { refreshDeviceInfo() }
            true
        } catch (_: TvUnreachable) {
            false
        } catch (_: PairingException) {
            false
        }
    }

    private suspend fun refreshDeviceInfo(): JsonObject {
        val info = try { rest.deviceInfo() } catch (e: TvUnreachable) { return device } catch (e: TvHttpError) { return device }
        device = info
        val mac = (info["device"] as? JsonObject)?.get("wifiMac").str
        val cleanMac = Wol.normalizeMac(mac)
        if (cleanMac != null && cfg.macWireless.isEmpty() && tokens.macWireless != cleanMac) tokens.macWireless = cleanMac
        return info
    }

    suspend fun deviceInfo(): JsonObject = on { refreshDeviceInfo() }

    // ------------------------------------------------------------------ keys
    private suspend fun sendPaced(msg: JsonObject) {
        keyLock.withLock {
            val gap = cfg.keyIntervalMs - (monoMs() - lastKeyAt)
            if (gap > 0) delay(gap)
            try { remote.send(msg) } finally { lastKeyAt = monoMs() }
        }
    }

    override suspend fun sendKey(key: String, press: String): StepResult = on { sendKeyImpl(key, press) }

    private suspend fun sendKeyImpl(key: String, press: String = "Click"): StepResult {
        val args = jsonOf("key" to key, "press" to press)
        if (press !in VALID_PRESS || key.isEmpty())
            return r("send_key", args, Status.FAILED, "samsung_ws", "invalid key or press", "delivered" to false)
        if (!ensureWs())
            return r("send_key", args, Status.FAILED, "samsung_ws", "not connected (${remote.state})",
                "delivered" to false, "conn_state" to remote.state)
        val msg = jsonOf("method" to "ms.remote.control",
            "params" to mapOf("Cmd" to press, "DataOfCmd" to key, "Option" to "false", "TypeOfRemote" to "SendRemoteKey"))
        try {
            sendPaced(msg)
        } catch (e: NotConnected) {
            return r("send_key", args, Status.FAILED, "samsung_ws", e.message ?: "", "delivered" to false,
                "conn_state" to remote.state)
        }
        if (key == "KEY_POWER" || key == "KEY_POWEROFF") strongOn = false
        return r("send_key", args, Status.SENT_UNVERIFIED, "samsung_ws", "sent", "delivered" to true)
    }

    /** Send a sequence once, paced. Stops at the first delivery failure. */
    suspend fun sendKeys(keys: List<String>, repeat: Int = 1): StepResult = on { sendKeysImpl(keys, repeat) }

    private suspend fun sendKeysImpl(keys: List<String>, repeat: Int): StepResult {
        var sent = 0
        val rep = maxOf(1, repeat)
        val total = keys.size * rep
        val args = jsonOf("keys" to keys, "repeat" to repeat)
        repeat(rep) {
            for (k in keys) {
                val res = sendKeyImpl(k)
                if (res.status == Status.FAILED)
                    return r("press_keys", args, if (sent == 0) Status.FAILED else Status.SENT_UNVERIFIED, "samsung_ws",
                        "sent $sent of $total: ${res.detail}", "delivered" to (sent > 0), "sent" to sent, "total" to total)
                sent++
            }
        }
        return r("press_keys", args, Status.SENT_UNVERIFIED, "samsung_ws", "sent",
            "delivered" to true, "sent" to sent, "total" to total)
    }

    /** Pointer move over the remote channel (not paced like keys). */
    override suspend fun movePointer(dx: Int, dy: Int): StepResult = on {
        val args = jsonOf("dx" to dx, "dy" to dy)
        if (!ensureWs()) return@on r("pointer", args, Status.FAILED, "samsung_ws", "not connected", "delivered" to false)
        val msg = jsonOf("method" to "ms.remote.control",
            "params" to mapOf("Cmd" to "Move", "Position" to mapOf("x" to dx, "y" to dy, "Time" to "0"),
                "TypeOfRemote" to "ProcessMouseDevice"))
        try { remote.send(msg) } catch (e: NotConnected) {
            return@on r("pointer", args, Status.FAILED, "samsung_ws", e.message ?: "", "delivered" to false)
        }
        r("pointer", args, Status.SENT_UNVERIFIED, "samsung_ws", "sent", "delivered" to true)
    }

    // ------------------------------------------------------------------ apps
    /** [metaTag]: launch data for the app (a deep link). REST can't carry it, so it goes as a WebSocket
     *  DEEP_LINK launch. What each app accepts is undocumented (v4 5.10; tested per app). */
    override suspend fun launchApp(appId: String, metaTag: String?): StepResult = on {
        // The payload itself may be a search: only its presence is logged.
        val args = if (metaTag.isNullOrEmpty()) jsonOf("app_id" to appId) else jsonOf("app_id" to appId, "deep_link" to true)
        var channel: String? = "samsung_rest"
        if (!metaTag.isNullOrEmpty()) channel = wsLaunch(appId, metaTag)
        else try {
            rest.launch(appId)
        } catch (e: TvHttpError) {
            if (e.status == 404) return@on r("launch_app", args, Status.FAILED, "samsung_rest", "app not installed",
                "delivered" to true, "not_installed" to true)
            channel = wsLaunch(appId)
        } catch (e: TvUnreachable) {
            channel = wsLaunch(appId)
        }
        if (channel == null) return@on r("launch_app", args, Status.FAILED, "samsung_rest",
            "TV unreachable (REST and WebSocket)", "delivered" to false)
        lastLaunched = appId
        val deadline = monoMs() + cfg.launchVerifyMs
        var last: JsonObject? = null
        while (monoMs() < deadline) {
            delay(250)
            last = try { rest.appStatus(appId) } catch (e: TvUnreachable) { break } catch (e: TvHttpError) { break }
            if (last != null && (last["visible"].bool == true || ("visible" !in last && last["running"].bool == true)))
                return@on r("launch_app", args, Status.VERIFIED, channel, "app is in foreground",
                    "delivered" to true, "app_status" to last)
        }
        r("launch_app", args, Status.SENT_UNVERIFIED, channel, "launch sent; foreground not confirmed",
            "delivered" to true, "app_status" to last)
    }

    private suspend fun wsLaunch(appId: String, metaTag: String = ""): String? {
        if (!ensureWs()) return null
        val action = if (metaTag.isNotEmpty()) "DEEP_LINK" else cfg.launchActionType
        val msg = jsonOf("method" to "ms.channel.emit", "params" to mapOf("event" to "ed.apps.launch", "to" to "host",
            "data" to mapOf("action_type" to action, "appId" to appId, "metaTag" to metaTag)))
        return try { remote.send(msg); "samsung_ws" } catch (e: NotConnected) { null }
    }

    suspend fun closeApp(appId: String): StepResult = on {
        try { rest.closeApp(appId) } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            return@on r("close_app", jsonOf("app_id" to appId), Status.FAILED, "samsung_rest", e.message ?: "")
        }
        r("close_app", jsonOf("app_id" to appId), Status.SENT_UNVERIFIED, "samsung_rest", "sent")
    }

    suspend fun appStatus(appId: String): JsonObject? = on { appStatusImpl(appId) }

    private suspend fun appStatusImpl(appId: String): JsonObject? =
        try { rest.appStatus(appId) } catch (e: TvUnreachable) { null } catch (e: TvHttpError) { null }

    override suspend fun listApps(): List<AppInfo> = listApps(refresh = false)

    suspend fun listApps(refresh: Boolean): List<AppInfo> = on {
        appsCache?.let { if (!refresh) return@on it.toList() }
        val apps = mutableListOf<AppInfo>()
        if (ensureWs()) {
            val reply = try {
                remote.waitEvent("ed.installedApp.get", cfg.installedAppsTimeoutMs) {
                    remote.send(jsonOf("method" to "ms.channel.emit",
                        "params" to mapOf("event" to "ed.installedApp.get", "to" to "host")))
                }
            } catch (e: NotConnected) { null }
            val items = ((reply?.get("data") as? JsonObject)?.get("data") as? JsonArray) ?: JsonArray(emptyList())
            for (it in items) {
                val o = it as? JsonObject ?: continue
                val id = o["appId"].str ?: continue
                if (id.isEmpty()) continue
                apps.add(AppInfo(id, o["name"].str?.takeIf { n -> n.isNotEmpty() } ?: id))
            }
        }
        var complete = true
        if (apps.isEmpty()) probeCatalog().let { (found, done) -> apps.addAll(found); complete = done }
        if (apps.isNotEmpty() && complete) appsCache = apps.toList()
        apps.toList()
    }

    /**
     * Probe the known catalog by REST app status, one request at a time.
     *
     * Real sets answer GET applications/<id> slowly and serially (2020 TU7000: ~1.5 s each; three in
     * parallel took 1.5 / 4.6 / 4.6 s), so parallel probing only adds timeouts. The first installed
     * candidate id per app wins and its other ids are skipped. Returns (apps, complete); an incomplete
     * list (the TV stopped answering) is not cached.
     */
    private suspend fun probeCatalog(): Pair<List<AppInfo>, Boolean> {
        val out = mutableListOf<AppInfo>()
        var misses = 0
        for (entry in TvCatalog.CATALOG) {
            for (id in entry.ids) {
                var answered = false
                var st: JsonObject? = null
                for (attempt in 0 until PROBE_ATTEMPTS) {
                    try {
                        st = rest.appStatus(id)
                        answered = true
                        break
                    } catch (e: TvHttpError) {
                        answered = true          // the TV answered (an error is not "installed")
                        break
                    } catch (e: TvUnreachable) {
                        if (attempt + 1 < PROBE_ATTEMPTS) delay(PROBE_RETRY_MS)
                    }
                }
                if (!answered) {
                    if (++misses >= PROBE_GIVE_UP_AFTER) return out to false   // the TV went away
                    continue
                }
                misses = 0
                if (st != null) {
                    // the catalog name, not the TV's ("Spotify - Music and Podcasts"): it is what
                    // people say, and the entity resolver matches it
                    out.add(AppInfo(id, entry.name))
                    break                        // first installed candidate id per name wins
                }
            }
        }
        return out to true
    }

    // ------------------------------------------------------------------ text
    /** network_text (6.9): sends the whole string (replaces the TV keyboard field). */
    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun sendText(text: String, submit: Boolean): StepResult = on {
        val args = jsonOf("text" to if (text.isNotEmpty()) "<redacted>" else "", "submit" to submit)
        if (!ensureWs()) return@on r("type_text", args, Status.FAILED, "samsung_ws", "not connected",
            "delivered" to false, "method" to "network_text")
        // network_text reaches only the TV's own keyboard: send nothing unless the TV reported it open.
        if (!remote.imeOpen) return@on r("type_text", args, Status.FAILED, "samsung_ws", KEYBOARD_CLOSED,
            "delivered" to false, "method" to "network_text", "ime_open" to false, "reason" to "keyboard_closed")
        try {
            // Once per TV keyboard: a 2020 TU7000 ignored text without it and closed the field.
            if (cfg.textReceivedBroadcast && textSession != remote.imeSession)
                remote.send(jsonOf("method" to "ms.channel.emit",
                    "params" to mapOf("event" to "custom.remote.textReceived", "to" to "broadcast")))
            textSession = remote.imeSession
            if (text.isNotEmpty()) {
                remote.send(jsonOf("method" to "ms.remote.control", "params" to mapOf(
                    "Cmd" to Base64.encode(text.encodeToByteArray()), "DataOfCmd" to "base64",
                    "TypeOfRemote" to "SendInputString")))
                remote.textSentAt = monoMs()
            }
        } catch (e: NotConnected) {
            return@on r("type_text", args, Status.FAILED, "samsung_ws", e.message ?: "", "delivered" to false,
                "method" to "network_text")
        }
        var committed = false
        if (submit) {
            // That set also commits the text and closes the field by itself; then submit sends nothing more.
            committed = text.isNotEmpty() && fieldClosed(cfg.textCommitWaitMs)
            if (committed) textSession = null
            else {
                val res = endTextImpl()
                if (res.status == Status.FAILED) return@on r("type_text", args, Status.SENT_UNVERIFIED, "samsung_ws",
                    "text sent; submit failed", "delivered" to true, "method" to "network_text")
            }
        }
        r("type_text", args, Status.SENT_UNVERIFIED, "samsung_ws",
            if (committed) "typed; the TV closed its keyboard" else "sent", "delivered" to true,
            "method" to "network_text", "ime_open" to remote.imeOpen, "committed" to committed)
    }

    /** True once the TV closes its keyboard (it committed the text), within [timeoutMs]. */
    private suspend fun fieldClosed(timeoutMs: Long): Boolean {
        val deadline = monoMs() + timeoutMs
        while (remote.imeOpen && monoMs() < deadline) delay(50)
        return !remote.imeOpen
    }

    /** Submit / close the TV keyboard (SendInputEnd, or Enter per profile). */
    suspend fun endText(): StepResult = on { endTextImpl() }

    private suspend fun endTextImpl(): StepResult {
        textSession = null
        if (cfg.textSubmit == "enter") return sendKeyImpl("KEY_ENTER")
        if (!ensureWs()) return r("end_text", JsonObject(emptyMap()), Status.FAILED, "samsung_ws", "not connected", "delivered" to false)
        try {
            remote.send(jsonOf("method" to "ms.remote.control", "params" to mapOf("TypeOfRemote" to "SendInputEnd")))
        } catch (e: NotConnected) {
            return r("end_text", JsonObject(emptyMap()), Status.FAILED, "samsung_ws", e.message ?: "", "delivered" to false)
        }
        return r("end_text", JsonObject(emptyMap()), Status.SENT_UNVERIFIED, "samsung_ws", "sent", "delivered" to true)
    }

    // ---------------------------------------------------------------- volume
    private val volumeReadable: Boolean get() = cfg.audioOutput == "tv_speakers"

    override suspend fun getVolume(): Int? = on { getVolumeImpl() }

    private suspend fun getVolumeImpl(): Int? {
        if (!volumeReadable) return null
        return try { upnp.getVolume() } catch (e: TvUnreachable) { null } catch (e: TvHttpError) { null }
            catch (e: IllegalArgumentException) { null }
    }

    override suspend fun getMute(): Boolean? = on { getMuteImpl() }

    private suspend fun getMuteImpl(): Boolean? {
        if (!volumeReadable) return null
        return try { upnp.getMute() } catch (e: TvUnreachable) { null } catch (e: TvHttpError) { null }
            catch (e: IllegalArgumentException) { null }
    }

    override suspend fun setVolume(level: Int): StepResult = on {
        val lvl = level.coerceIn(0, 100)
        val args = jsonOf("level" to lvl)
        if (!volumeReadable) return@on r("set_volume", args, Status.UNSUPPORTED, "upnp",
            "absolute volume not available for audio output '${cfg.audioOutput}'; offer up/down", "delivered" to false)
        try { upnp.setVolume(lvl) } catch (e: TvUnreachable) {
            return@on r("set_volume", args, Status.FAILED, "upnp", e.message ?: "", "delivered" to false)
        } catch (e: TvHttpError) {
            return@on r("set_volume", args, Status.FAILED, "upnp", e.message ?: "", "delivered" to false)
        }
        val got = getVolumeImpl()
        if (got == lvl) r("set_volume", args, Status.VERIFIED, "upnp", "volume $got", "delivered" to true, "volume" to got)
        else r("set_volume", args, Status.SENT_UNVERIFIED, "upnp", if (got != null) "readback mismatch" else "no readback",
            "delivered" to true, "volume" to got)
    }

    /** Relative: steps sent once over the WS key channel; readback if any. */
    suspend fun adjustVolume(delta: Int): StepResult = on {
        val args = jsonOf("delta" to delta)
        if (delta == 0) return@on r("adjust_volume", args, Status.VERIFIED, null, "no change")
        val before = getVolumeImpl()
        val res = sendKeysImpl(listOf(if (delta > 0) "KEY_VOLUP" else "KEY_VOLDOWN"), kotlin.math.abs(delta))
        if (res.status == Status.FAILED) return@on r("adjust_volume", args, Status.FAILED, "samsung_ws", res.detail, "delivered" to false)
        delay(50)
        val after = getVolumeImpl()
        val sent = (res.data["sent"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0
        if (before != null && after != null && after == (before + if (delta > 0) sent else -sent).coerceIn(0, 100) &&
            sent == kotlin.math.abs(delta))
            r("adjust_volume", args, Status.VERIFIED, "samsung_ws", "volume $after", "delivered" to true, "volume" to after, "sent" to sent)
        else r("adjust_volume", args, Status.SENT_UNVERIFIED, "samsung_ws", res.detail, "delivered" to true, "volume" to after, "sent" to sent)
    }

    /** UPnP setter, verified by readback; falls back to the toggle key if the setter is not reachable. */
    override suspend fun setMute(on: Boolean): StepResult = on { setMuteImpl(on) }

    /** Toggle mute with KEY_MUTE (reported as "toggled"). */
    suspend fun toggleMute(): StepResult = on { setMuteImpl(null) }

    private suspend fun setMuteImpl(on: Boolean?): StepResult {
        val args = jsonOf("on" to (on ?: "toggle"))
        if (on != null && volumeReadable) {
            try {
                upnp.setMute(on)
                val got = getMuteImpl()
                return if (got == on) r("mute", args, Status.VERIFIED, "upnp", "muted=$got", "delivered" to true, "muted" to got)
                else r("mute", args, Status.SENT_UNVERIFIED, "upnp", "readback mismatch", "delivered" to true, "muted" to got)
            } catch (e: TvUnreachable) {
            } catch (e: TvHttpError) {
            }
        }
        val res = sendKeyImpl("KEY_MUTE")
        return res.copy(tool = ToolCall("mute", args), detail = if (res.status != Status.FAILED) "toggled" else res.detail)
    }

    // ----------------------------------------------------------------- power
    override suspend fun wakeOnLan(): StepResult = on {
        val rawMacs = buildList {
            addAll(cfg.macs)
            tokens.macWireless?.let { if (it !in this) add(it) }
        }
        if (rawMacs.isEmpty()) return@on r("wake_on_lan", JsonObject(emptyMap()), Status.UNSUPPORTED, "wol",
            "no TV MAC known (set macWired/macWireless)", "delivered" to false)
        val macs = rawMacs.mapNotNull { Wol.normalizeMac(it) }.distinct()
        if (macs.isEmpty()) return@on r("wake_on_lan", JsonObject(emptyMap()), Status.FAILED, "wol",
            "invalid TV MAC address", "delivered" to false)
        val n = try {
            Wol.send(macs, Wol.targets(cfg.wolHost, cfg.wolPort, cfg.host), cfg.wolPackets, cfg.wolIntervalMs) {
                onFirstWakePacket?.invoke()
            }
        } catch (e: Exception) {
            if (e is kotlin.coroutines.cancellation.CancellationException) throw e
            return@on r("wake_on_lan", JsonObject(emptyMap()), Status.FAILED, "wol", e.message ?: "no datagrams sent", "delivered" to false)
        }
        if (n <= 0) return@on r("wake_on_lan", JsonObject(emptyMap()), Status.FAILED, "wol",
            "no Wake-on-LAN datagrams sent", "delivered" to false)
        wakeSentAt = monoMs()
        r("wake_on_lan", JsonObject(emptyMap()), Status.SENT_UNVERIFIED, "wol", "$n packets",
            "delivered" to true, "macs" to macs, "packets" to n)
    }

    /**
     * Network standby (2020 TU7000): for ~2 min after power-off the set still answers REST with
     * PowerState "standby" and accepts the remote channel; the power key then turns it on. The key
     * toggles, so it goes only when the TV itself just said "standby" over REST, read again after the
     * channel is up. REST not answering (deep standby, or a TV busy launching an app) never sends it.
     */
    override suspend fun powerKeyIfStandby(): StepResult = on {
        val args = JsonObject(emptyMap())
        // The state read just before (powerOn) decides: no second REST timeout before WoL in deep standby.
        if (restPowerState != "standby")
            return@on r("power_key_if_standby", args, Status.UNSUPPORTED, null, "the TV isn't reporting network standby",
                "delivered" to false)
        if (!ensureWs())
            return@on r("power_key_if_standby", args, Status.FAILED, "samsung_ws",
                "the remote channel isn't available in standby (${remote.state})", "delivered" to false)
        if (reportedPower() != "standby")
            return@on r("power_key_if_standby", args, Status.UNSUPPORTED, null, "the TV left standby", "delivered" to false)
        val k = sendKeyImpl("KEY_POWER")
        if (k.status != Status.SENT_UNVERIFIED)
            return@on r("power_key_if_standby", args, Status.FAILED, "samsung_ws", k.detail, "delivered" to false)
        wakeSentAt = monoMs()
        r("power_key_if_standby", args, Status.SENT_UNVERIFIED, "samsung_ws", "sent the power key in network standby",
            "delivered" to true)
    }

    /** The TV's own PowerState over REST ("on", "standby", ...), or null when REST doesn't answer. */
    private suspend fun reportedPower(): String? = try {
        ((rest.deviceInfo(minOf(1500, cfg.restTimeoutMs))["device"] as? JsonObject)?.get("PowerState").str ?: "").lowercase()
    } catch (e: TvUnreachable) { null } catch (e: TvHttpError) { null }

    /** Poll until REST answers (or timeout). Power evidence is "strong" after an
     *  unreachable->answering transition following WoL. */
    suspend fun waitUntilOn(timeoutMs: Long, pollMs: Long = 500): TVState = on {
        val deadline = monoMs() + timeoutMs
        var st = getStateImpl(false)
        while (st.power != "on" && monoMs() < deadline) {
            delay(pollMs)
            st = getStateImpl(false)
        }
        st
    }

    /** Readiness wait (6.6 step 8): wait for the remote channel to be connected. */
    suspend fun waitWs(timeoutMs: Long): Boolean = on {
        val deadline = monoMs() + timeoutMs
        while (monoMs() < deadline) {
            if (ensureWs()) return@on true
            delay(500)
        }
        remote.connected
    }

    // ----------------------------------------------------------------- state
    override suspend fun getState(): TVState = getState(readVolume = true)

    suspend fun getState(readVolume: Boolean): TVState = on { getStateImpl(readVolume) }

    private suspend fun getStateImpl(readVolume: Boolean): TVState {
        val now = monoMs()
        val ev = mutableMapOf<String, String>()
        val (info, reachable) = try { rest.deviceInfo(minOf(1500, cfg.restTimeoutMs)) to true }
            catch (e: TvUnreachable) { JsonObject(emptyMap()) to false } catch (e: TvHttpError) { JsonObject(emptyMap()) to false }
        val prev = restReachable
        val prevPower = restPowerState
        restReachable = reachable
        restPowerState = if (reachable) ((info["device"] as? JsonObject)?.get("PowerState").str ?: "").lowercase() else null
        restPowerAt = if (reachable) now else null
        if (!reachable) {
            strongOn = false
            if (remote.connected && "ws_session" in cfg.evidenceStrong) return TVState(power = "on", evidence = mapOf("power" to "strong"))
            return TVState(power = "standby", evidence = mapOf("power" to "weak"))   // could be the network (4.4)
        }
        if (info.isNotEmpty()) device = info
        if (prev == false && wakeSentAt != null && now - wakeSentAt!! < WAKE_WINDOW_MS) strongOn = true
        val pf = ((info["device"] as? JsonObject)?.get("PowerState").str ?: "").lowercase()
        val strongField = "rest_power_field" in cfg.evidenceStrong
        val power: String
        if (pf == "standby" || pf == "off") {
            power = "standby"
            ev["power"] = if (strongField) "strong" else "weak"
            strongOn = false
        } else {
            power = "on"
            if (prev == false || prevPower == "standby" || prevPower == "off") {
                remote.noteFreshBootEvidenceNow()
            }
            val strong = strongOn || (pf == "on" && strongField) || (remote.connected && "ws_session" in cfg.evidenceStrong)
            ev["power"] = if (strong) "strong" else "weak"
        }
        var volume: Int? = null
        var muted: Boolean? = null
        var app: String? = null
        if (power == "on" && readVolume && volumeReadable) {
            volume = getVolumeImpl()?.also { ev["volume"] = "strong" }
            muted = getMuteImpl()?.also { ev["muted"] = "strong" }
        }
        val ll = lastLaunched
        if (power == "on" && ll != null) {
            // bounded: a slow app status (e.g. queued behind a catalog probe) leaves only the app unknown
            val s = withTimeoutOrNull(STATE_APP_CHECK_MS) { appStatusImpl(ll) }
            if (s != null && s["visible"].bool == true) { app = ll; ev["app"] = "strong" }
        }
        return TVState(power = power, volume = volume, muted = muted, app = app, evidence = ev)
    }

    companion object {
        val VALID_PRESS = setOf("Click", "Press", "Release")
        /** An unreachable->answering transition this soon after WoL is "strong" evidence. */
        const val WAKE_WINDOW_MS = 120_000L
        /** How long an observed REST "standby" stays fresh for the network-standby power key path. */
        const val STANDBY_FRESH_MS = 30_000L
        /** getState's app check; the brain's state poll allows 4 s in all. */
        const val STATE_APP_CHECK_MS = 2000L
        /** App-status attempts per candidate id, on a dropped or timed-out request. */
        const val PROBE_ATTEMPTS = 2
        const val PROBE_RETRY_MS = 500L
        /** Consecutive unanswered ids: the TV went away, stop probing. */
        const val PROBE_GIVE_UP_AFTER = 3

        private fun r(name: String, args: JsonObject, status: Status, channel: String?, detail: String = "",
                      vararg data: Pair<String, Any?>): StepResult =
            StepResult(ToolCall(name, args), status, channel, detail, jsonOf(*data))
    }
}

/** Typed text with the TV's own keyboard closed: said instead of a silent "sent" (same text as the hub). */
internal const val KEYBOARD_CLOSED = "The TV keyboard isn't open. Open a search box on the TV first; if one is already " +
    "open, close it and open it again. Apps with their own keyboard, like YouTube and Netflix, can't take phone typing."
