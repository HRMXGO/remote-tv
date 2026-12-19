package app.remotetv.shared.core

import app.remotetv.shared.AppInfo
import app.remotetv.shared.Status
import app.remotetv.shared.StepResult
import app.remotetv.shared.ToolCall
import app.remotetv.shared.bool
import app.remotetv.shared.int
import app.remotetv.shared.isNull
import app.remotetv.shared.jsonOf
import app.remotetv.shared.monoMs
import app.remotetv.shared.str
import app.remotetv.shared.tv.TvCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray

/**
 * Channel router + dispatcher (plan 4.5, 4.6, 6.7, 6.8); port of hub/remotetv/core/router.py.
 *
 * Idempotency (4.6): relative actions (keys, steps, text) are sent ONCE on a channel chosen
 * before sending; another channel is tried only when delivery provably failed. Absolute
 * actions (setters, launches) may be verified and fall back.
 */

/** 8.4: executor errors where delivery provably did not happen. */
val PROVABLE = setOf("E_PROTO", "E_BAD_ARG", "E_EXPIRED", "E_SEQ", "E_BUSY", "E_RATE", "E_UNSUPPORTED",
    "E_USB_DOWN", "E_CEC_UNCONFIGURED", "E_PRIV")

val TOOLS = setOf("power", "set_volume", "adjust_volume", "mute", "switch_input", "launch_app", "list_apps",
    "search_app", "type_text", "press_keys", "navigate_menu", "media_control", "set_channel",
    "run_macro", "get_state", "ask_user")

class Cancelled(val reason: String = "user") : Exception(reason)

/** Per-request context threaded through execution. */
class ExecContext(
    var origin: String = "app",            // tier0 | app | tier1 | tier2
    val text: String = "",
    /** Ask the user; returns true/false, or null when nobody answered. null lambda = cannot ask. */
    val confirm: (suspend (String) -> Boolean?)? = null,
    var holdLane: Boolean = false,
) {
    private val cancelSignal = CompletableDeferred<Unit>()
    var cancelReason: String = "user"
    val isCancelled: Boolean get() = cancelSignal.isCompleted

    fun cancel(reason: String = "user") {
        if (!cancelSignal.isCompleted) { cancelReason = reason; cancelSignal.complete(Unit) }
    }

    fun check() { if (isCancelled) throw Cancelled(cancelReason) }

    /** Sleep, waking early (and throwing Cancelled) on cancel. */
    suspend fun sleep(ms: Long) {
        withTimeoutOrNull(ms) { cancelSignal.await() }
        check()
    }
}

/** App catalog: driver list + config entries + aliases (entity resolver input).
 *  The shared refresh runs in [scope]; null = the first caller's context, detached from its Job.
 *  [onLoaded] gets every successful listing (the phone caches it for its next start). */
class Catalog(
    cfg: CoreConfig,
    private val scope: CoroutineScope? = null,
    private val onLoaded: ((List<AppInfo>) -> Unit)? = null,
) {
    private var configured = cfg.apps.map { AppInfo(it.id, it.name) }
    private var configAliases = buildMap { for (a in cfg.apps) for (al in a.aliases) put(al.lowercase(), a.id) }
    var apps: MutableList<AppInfo> = configured.toMutableList()
    val aliases: MutableMap<String, String> = configAliases.toMutableMap()
    var loaded = false
    private var seeded = false
    private var generation = 0
    private var refreshing: Deferred<Unit>? = null

    /** Invalidate any in-flight refresh and reset to defaults (e.g., after switching to another TV). */
    fun invalidate(newCfg: CoreConfig? = null) {
        generation++
        refreshing?.cancel()
        refreshing = null
        if (newCfg != null) {
            configured = newCfg.apps.map { AppInfo(it.id, it.name) }
            configAliases = buildMap { for (a in newCfg.apps) for (al in a.aliases) put(al.lowercase(), a.id) }
        }
        apps = configured.toMutableList()
        aliases.clear()
        aliases.putAll(configAliases)
        loaded = false
        seeded = false
    }

    /** Until the TV's own list arrives (a 2020 TU7000 needs ~25 s), resolve names against [guess]:
     *  the last listing for this TV, or [DEFAULT_APPS]. Without it, "open youtube" right after the
     *  phone app starts misses Tier 1 and waits for a model. The first real listing replaces it. */
    fun seed(guess: List<AppInfo>) {
        if (loaded || guess.isEmpty()) return
        val known = apps.map { it.appId }.toMutableSet()
        for (a in guess) if (known.add(a.appId)) apps.add(a)
        addCatalogAliases(known)
        seeded = true
    }

    /** Single-flight: concurrent callers (warm-up, apps(), the list_apps tool) share one driver
     *  listing instead of stacking requests on a TV that answers them one at a time. A cancelled
     *  caller stops waiting; the shared listing keeps running unless [invalidate] is called. */
    suspend fun refresh(driver: TvDriver) {
        val gen = generation
        val task = refreshing?.takeUnless { it.isCompleted }
            ?: (scope ?: CoroutineScope(currentCoroutineContext().minusKey(Job)))
                .async { refreshNow(driver, gen) }.also { refreshing = it }
        task.await()
    }

    private suspend fun refreshNow(driver: TvDriver, expectedGen: Int) {
        val listed = try {
            withTimeout(REFRESH_TIMEOUT_MS) { driver.listApps() }
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) emptyList() else throw e
        } catch (e: Exception) { emptyList() }
        if (generation != expectedGen) return
        if (listed.isNotEmpty()) {
            if (seeded) {                                        // drop guesses the TV didn't list
                apps = configured.toMutableList()
                aliases.clear(); aliases.putAll(configAliases)
                seeded = false
            }
            val known = apps.map { it.appId }.toMutableSet()
            for (a in listed) if (known.add(a.appId)) apps.add(a)
            addCatalogAliases(known)
            loaded = true
            onLoaded?.invoke(apps.toList())
        }
        if (apps.isEmpty()) apps = DEFAULT_APPS.toMutableList()
    }

    /** Spoken aliases ("amazon", "hbo") from the Samsung catalog, for installed apps only.
     *  Config aliases win over catalog ones. */
    private fun addCatalogAliases(installed: Set<String>) {
        for (e in TvCatalog.CATALOG) {
            val id = e.ids.firstOrNull { it in installed } ?: continue
            for (al in e.aliases) aliases.getOrPut(al.lowercase()) { id }
        }
    }

    fun table(): Map<String, String> = buildMap {
        for (a in apps) put(a.name.lowercase(), a.appId)
        for (a in apps) put(a.appId.lowercase(), a.appId)
        putAll(aliases)
    }

    fun name(appId: String): String = apps.firstOrNull { it.appId == appId }?.name ?: appId

    fun resolve(app: String?): String? = if (app == null) null else Tier1.resolveName(app, table())

    companion object {
        /** A real TV can take ~25 s to list apps (catalog probe at ~1.5 s per app, see SamsungTv). */
        const val REFRESH_TIMEOUT_MS = 60_000L

        /** The app list as stored between runs: `[{"id":…,"name":…}, …]`. */
        fun encodeApps(apps: List<AppInfo>): String =
            JsonArray(apps.map { JsonObject(mapOf("id" to JsonPrimitive(it.appId), "name" to JsonPrimitive(it.name))) }).toString()

        /** Null if [text] is missing or unreadable (then the caller falls back to [DEFAULT_APPS]). */
        fun decodeApps(text: String?): List<AppInfo>? = text?.let {
            runCatching {
                Json.parseToJsonElement(it).jsonArray.map { e ->
                    val o = e.jsonObject
                    AppInfo(o.getValue("id").jsonPrimitive.content, o.getValue("name").jsonPrimitive.content)
                }
            }.getOrNull()
        }?.takeIf { it.isNotEmpty() }

        /** Well-known Samsung app ids [U] (hub/remotetv/core/fakes.py). */
        val DEFAULT_APPS = listOf(
            AppInfo("3201907018807", "Netflix"), AppInfo("111299001912", "YouTube"),
            AppInfo("3201910019365", "Prime Video"), AppInfo("3201901017640", "Disney+"),
            AppInfo("3201606009684", "Spotify"), AppInfo("3201807016597", "Apple TV"),
            AppInfo("3201512006963", "Plex"),
        )
    }
}

internal fun res(call: ToolCall, status: Status, channel: String? = null, detail: String = "",
                 vararg data: Pair<String, Any?>): StepResult =
    StepResult(call, status, channel, detail, jsonOf(*data))

/** Result of an executor op as the router sees it. */
data class ExecOutcome(val ok: Boolean, val provable: Boolean, val code: String, val r: JsonObject)

/** Run [block] with a timeout; a timeout or exception becomes null / the [onError] value. */
internal suspend fun <T> guarded(ms: Long, onError: (Throwable) -> T, block: suspend () -> T): T = try {
    withTimeout(ms) { block() }
} catch (e: TimeoutCancellationException) {
    onError(e)
} catch (e: CancellationException) {
    throw e
} catch (e: Cancelled) {
    throw e
} catch (e: Exception) {
    onError(e)
}

internal fun errText(e: Throwable): String =
    if (e is TimeoutCancellationException) "timeout" else "${e::class.simpleName}: ${e.message}"

class ChannelRouter(
    var cfg: CoreConfig,
    var driver: TvDriver,
    val state: StateStore,
    val catalog: Catalog,
    var executor: ExecutorPort? = null,
    var caps: Map<String, Boolean> = emptyMap(),
) {
    val p: ProfileCfg get() = cfg.profile
    val lane = Mutex()                       // one serial key lane per TV (4.8)
    private var lastKeyT = 0L
    private var mediaPlaying: Boolean? = null
    var power: PowerSequencer? = null        // attached by the brain
    var text: KeyboardManager? = null        // attached by the brain
    var lastVolumeBefore: Int? = null
    private var cecClaimed = false

    /** CEC to the TV (logical address 0, never broadcast); claims an address first (5.4). */
    suspend fun cec(opcode: Int, params: List<Int> = emptyList()): ExecOutcome {
        if (!cecClaimed) {
            val c = execCall("cec.claim", jsonOf("type" to "playback", "osd_name" to "RemoteTV"), 5000)
            cecClaimed = c.ok
        }
        return execCall("cec.tx", jsonOf("to" to 0, "opcode" to opcode, "params" to params), 5000)
    }

    fun hasCap(name: String): Boolean = executor != null && caps[name] == true

    fun keyChannels(logical: String): List<String> {
        val d = Keys.KEYS.getValue(logical)
        val chans = mutableListOf<String>()
        if (d.samsung != null) chans += "samsung_ws"
        if (d.hid != null && hasCap(d.hid.first)) chans += "hid"
        if (d.ir != null && p.irEnabled && hasCap("ir_tx")) chans += "ir"
        return chans
    }

    /** Run an executor op. */
    suspend fun execCall(op: String, args: JsonObject, ttlMs: Int = 1500): ExecOutcome {
        val ex = executor ?: return ExecOutcome(false, true, "E_UNSUPPORTED", JsonObject(emptyMap()))
        val r = try {
            withTimeout(maxOf(2000L, ttlMs + 1000L)) { ex.call(op, args, ttlMs) }
        } catch (e: TimeoutCancellationException) {
            return ExecOutcome(false, false, "E_TIMEOUT", JsonObject(emptyMap()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ExecOutcome(false, false, "E_INTERNAL", JsonObject(emptyMap()))
        }
        if (!r.ok || r.err != null) {
            val code = r.err ?: "E_INTERNAL"
            val provable = if (r.delivery != null) r.delivery == "not_delivered" else code in PROVABLE
            return ExecOutcome(false, provable, code, r.r)
        }
        return ExecOutcome(true, false, "", r.r)
    }

    private suspend fun pace() {
        val wait = lastKeyT + p.keyIntervalMs - monoMs()
        if (wait > 0) delay(wait)
        lastKeyT = monoMs()
    }

    /** Send one key tap, choosing the channel before sending (relative: sent once). */
    suspend fun keyTap(logicalIn: String, pace: Boolean = true): StepResult {
        var logical = logicalIn
        val call = ToolCall("key", jsonOf("key" to logical))
        if (logical == "play_pause") {
            if (p.playPauseMode == "play_key") logical = "play"
            else {
                logical = if (mediaPlaying == false) "play" else "pause"
                mediaPlaying = logical == "play"
            }
        }
        if (logical !in Keys.KEYS) return res(call, Status.FAILED, null, "unknown key $logical")
        if (logical == "play" || logical == "pause") mediaPlaying = logical == "play"
        val chans = keyChannels(logical)
        val healthy = chans.filter { !state.health.isDown(it) }.ifEmpty { chans }
        if (healthy.isEmpty()) return res(call, Status.UNSUPPORTED, null, "no channel can send $logical")
        val d = Keys.KEYS.getValue(logical)
        var last: StepResult? = null
        for (ch in healthy) {
            if (pace) pace()
            if (ch == "samsung_ws") {
                val r = try {
                    withTimeout(3000) { driver.sendKey(d.samsung!!) }
                } catch (e: TimeoutCancellationException) {
                    state.health.record(ch, false, "timeout")
                    return res(call, Status.SENT_UNVERIFIED, ch, "no acknowledgement (not resent)")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    res(call, Status.FAILED, ch, errText(e))
                }
                val provable = r.status == Status.FAILED && r.data["ambiguous"].bool != true &&
                    r.data["delivered"].bool != true
                if (r.status == Status.FAILED) {
                    state.health.record(ch, false, r.detail)
                    if (provable) { last = res(call, Status.FAILED, ch, r.detail); continue }
                    return res(call, Status.SENT_UNVERIFIED, ch, "ambiguous delivery; not resent")
                }
                state.health.record(ch, true)
                return res(call, if (r.status != Status.VERIFIED) Status.SENT_UNVERIFIED else r.status, ch, r.detail)
            }
            val o = if (ch == "hid") {
                val (iface, usage) = d.hid!!
                execCall("hid.key", jsonOf("iface" to iface, "usage" to usage, "mods" to 0, "action" to "tap"))
            } else {
                execCall("ir.tx", jsonOf("proto" to "samsung32", "code" to d.ir, "repeat" to 0))
            }
            if (o.ok) { state.health.record(ch, true); return res(call, Status.SENT_UNVERIFIED, ch) }
            state.health.record(ch, false, o.code)
            if (!o.provable) return res(call, Status.SENT_UNVERIFIED, ch, "${o.code}; ambiguous, not resent")
            last = res(call, Status.FAILED, ch, o.code)
        }
        return last ?: res(call, Status.FAILED, null, "no channel delivered")
    }

    suspend fun inLane(ctx: ExecContext, fn: suspend () -> StepResult): StepResult {
        if (ctx.holdLane) return fn()
        return lane.withLock { ctx.check(); fn() }
    }

    suspend fun keys(ctx: ExecContext, keys: List<String>, repeat: Int = 1, intervalMs: Long? = null,
                     call: ToolCall? = null): StepResult {
        val c = call ?: ToolCall("press_keys", jsonOf("keys" to keys, "repeat" to repeat))
        var sent = 0
        var last: StepResult? = null
        val total = keys.size * maxOf(1, repeat)
        repeat(maxOf(1, repeat)) {
            for (k in keys) {
                ctx.check()
                val r = inLane(ctx) {
                    if (intervalMs != null && intervalMs > 0) delay(intervalMs)
                    keyTap(k)
                }
                last = r
                if (r.status == Status.FAILED || r.status == Status.UNSUPPORTED)
                    return res(c, r.status, r.channel, "stopped after $sent key(s): ${r.detail}", "sent" to sent)
                if (r.detail.startsWith("ambiguous") || "not resent" in r.detail) {
                    if (sent + 1 < total)
                        return res(c, Status.SENT_UNVERIFIED, r.channel, "stopped after ${sent + 1} key(s): ${r.detail}", "sent" to sent + 1)
                }
                sent++
            }
        }
        return res(c, Status.SENT_UNVERIFIED, last?.channel, "", "sent" to sent)
    }

    // ---- tool dispatch ---------------------------------------------------------------
    suspend fun execute(call: ToolCall, ctx: ExecContext = ExecContext()): StepResult = try {
        when (call.name) {
            "power" -> tPower(call, ctx)
            "set_volume" -> tSetVolume(call, ctx)
            "adjust_volume" -> tAdjustVolume(call, ctx)
            "mute" -> tMute(call, ctx)
            "switch_input" -> tSwitchInput(call, ctx)
            "launch_app" -> tLaunchApp(call, ctx)
            "list_apps" -> tListApps(call)
            "search_app" -> tSearchApp(call, ctx)
            "type_text" -> text?.typeOnce(call, ctx) ?: res(call, Status.UNSUPPORTED, null, "text entry not configured")
            "press_keys" -> tPressKeys(call, ctx)
            "media_control" -> tMediaControl(call, ctx)
            "set_channel" -> tSetChannel(call, ctx)
            "get_state" -> tGetState(call)
            "navigate_menu" -> res(call, Status.UNSUPPORTED, null,
                "No stored path for '${call.args["target"].str}' yet (teach mode is not built yet)")
            "run_macro" -> res(call, Status.UNSUPPORTED, null, "No macro named '${call.args["name"].str}'")
            "ask_user" -> res(call, Status.NEEDS_CONFIRMATION, null, call.args["question"].str ?: "")
            else -> res(call, Status.UNSUPPORTED, null, "unknown tool ${call.name}")
        }
    } catch (e: Cancelled) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        res(call, Status.FAILED, null, "internal error: ${e::class.simpleName}")
    }

    private suspend fun tPower(call: ToolCall, ctx: ExecContext): StepResult {
        val ps = power ?: return res(call, Status.UNSUPPORTED, null, "power sequencer not configured")
        return when (call.args["state"].str) {
            "on" -> ps.powerOn(call, ctx)
            "off" -> ps.powerOff(call, ctx)
            "toggle" -> if (state.powerStrongOn()) ps.powerOff(ToolCall("power", jsonOf("state" to "off")), ctx)
                        else ps.powerOn(ToolCall("power", jsonOf("state" to "on")), ctx)
            else -> res(call, Status.FAILED, null, "state must be on or off")
        }
    }

    suspend fun readVolume(): Int? {
        val v = guarded(2000, { null }) { driver.getVolume() }
        if (v != null) {
            state.set("volume", v, "upnp")
            if (p.audioOutput == "tv_speakers" && state.volumeMode != "absolute") {
                state.volumeMode = "absolute"; state.changed()
            }
        }
        return v
    }

    private suspend fun tSetVolume(call: ToolCall, ctx: ExecContext): StepResult {
        val level = call.args["level"].int ?: return res(call, Status.FAILED, null, "level must be 0-100")
        if (level !in 0..100) return res(call, Status.FAILED, null, "level must be 0-100")
        if (p.audioOutput != "tv_speakers")
            return res(call, Status.UNSUPPORTED, null, "the sound system only allows volume up/down", "offer" to "adjust_volume")
        val before = state.get("volume") as Int?
        lastVolumeBefore = before
        val r = guarded(3000, { res(call, Status.FAILED, "upnp", errText(it)) }) { driver.setVolume(level) }
        if (r.status == Status.VERIFIED || r.status == Status.SENT_UNVERIFIED) {
            state.health.record("upnp", true)
            val v = readVolume()
            if (v == level) return res(call, Status.VERIFIED, "upnp", "volume $level", "volume" to v, "before" to before)
            if (v == null) return res(call, Status.SENT_UNVERIFIED, "upnp", "volume set to $level; no readback", "before" to before)
            state.health.unreliableVerifiers += "upnp_volume"
            return res(call, Status.SENT_UNVERIFIED, "upnp", "asked for $level, TV reports $v", "volume" to v, "before" to before)
        }
        state.health.record("upnp", false, r.detail)
        // Fallback: read then step (4.5). Steps are relative: sent once.
        val cur = readVolume() ?: return res(call, Status.UNSUPPORTED, null,
            "can't set an exact level on this TV; use volume up/down", "offer" to "adjust_volume")
        val diff = level - cur
        if (diff == 0) return res(call, Status.VERIFIED, "upnp", "volume already $level", "volume" to cur)
        if (kotlin.math.abs(diff) > 50) return res(call, Status.FAILED, null, "change too large to step")
        val key = if (diff > 0) "volume_up" else "volume_down"
        val r2 = keys(ctx, listOf(key), kotlin.math.abs(diff), call = call)
        val v = readVolume()
        val st = if (v == level) Status.VERIFIED else Status.SENT_UNVERIFIED
        return res(call, st, r2.channel, "stepped ${kotlin.math.abs(diff)}", "volume" to v, "before" to before)
    }

    private suspend fun tAdjustVolume(call: ToolCall, ctx: ExecContext): StepResult {
        val delta = call.args["delta"].int ?: 0
        if (delta == 0 || kotlin.math.abs(delta) > 50) return res(call, Status.FAILED, null, "delta must be 1-50 steps")
        val before = state.get("volume") as Int?
        val key = if (delta > 0) "volume_up" else "volume_down"
        val r = keys(ctx, listOf(key), kotlin.math.abs(delta), call = call)
        if (r.status != Status.SENT_UNVERIFIED) return r
        val v = if (p.audioOutput == "tv_speakers") readVolume() else null
        if (before != null && v != null && v == (before + delta).coerceIn(0, 100))
            return res(call, Status.VERIFIED, r.channel, "volume $v", "volume" to v, "before" to before)
        return res(call, Status.SENT_UNVERIFIED, r.channel,
            "volume ${if (delta > 0) "up" else "down"} ${kotlin.math.abs(delta)}", "volume" to v, "before" to before)
    }

    private suspend fun tMute(call: ToolCall, ctx: ExecContext): StepResult {
        val onEl = call.args["on"]
        val on: Boolean? = onEl.bool
        val toggle = onEl.str == "toggle"
        if (on != null) {
            val r = guarded<StepResult?>(3000, { res(call, Status.FAILED, "upnp", errText(it)) }) { driver.setMute(on) }
            if (r != null && (r.status == Status.VERIFIED || r.status == Status.SENT_UNVERIFIED)) {
                val rb = guarded(2000, { null }) { driver.getMute() }
                if (rb != null) state.set("mute", rb, "upnp")
                return res(call, if (rb == on) Status.VERIFIED else Status.SENT_UNVERIFIED, "upnp",
                    if (on) "muted" else "unmuted", "mute" to rb)
            }
        }
        // No setter: toggle key. If state is known and already matches, do nothing.
        val cur = state.get("mute") as Boolean?
        if (on != null && cur != null && cur == on)
            return res(call, Status.VERIFIED, null, "already " + (if (on) "muted" else "unmuted"), "mute" to cur)
        val r = inLane(ctx) { keyTap("mute") }
        if (r.status != Status.SENT_UNVERIFIED) return res(call, r.status, r.channel, r.detail)
        delay(50)
        val rb = guarded(2000, { null }) { driver.getState().muted }
        if (rb != null) {
            state.set("mute", rb, "upnp")
            val want: Boolean? = if (toggle && cur != null) !cur else on
            if (want != null)
                return res(call, if (rb == want) Status.VERIFIED else Status.FAILED, r.channel,
                    if (rb) "muted" else "unmuted", "mute" to rb)
            return res(call, Status.VERIFIED, r.channel, if (rb) "muted" else "unmuted", "mute" to rb)
        }
        return res(call, Status.SENT_UNVERIFIED, r.channel, "toggled", "toggled" to true)
    }

    fun findInput(source: String): InputCfg? {
        val table = mutableMapOf<String, InputCfg>()
        for (i in cfg.inputs) for (name in listOf(i.port, i.label) + i.aliases) if (name.isNotEmpty()) table[name.lowercase()] = i
        val key = Tier1.resolveName(source, table.keys.associateWith { it })
        if (key != null) return table[key]
        val s = source.replace(" ", "").uppercase()
        if (s.startsWith("HDMI") && s.length > 4 && s.substring(4).all { it.isDigit() })
            return InputCfg(port = s, label = s, mechanism = "key")
        if (s in setOf("TV", "LIVETV", "ANTENNA", "TUNER")) return InputCfg(port = "TV", label = "TV", mechanism = "key")
        return null
    }

    private suspend fun tSwitchInput(call: ToolCall, ctx: ExecContext): StepResult {
        val src = call.args["source"].str ?: ""
        val inp = findInput(src) ?: return res(call, Status.FAILED, null, "unknown input '$src'", "not_found" to true)
        val label = inp.label.ifEmpty { inp.port }
        if (inp.mechanism == "source_list") {
            val r = inLane(ctx) { keyTap("source") }
            return res(call, r.status, r.channel,
                "Opened the source list on the TV: pick $label there (no direct switch proven yet)")
        }
        val portKey = inp.port.lowercase().replace(" ", "")
        if (portKey !in Keys.KEYS) return res(call, Status.UNSUPPORTED, null, "no key for ${inp.port}")
        val r = inLane(ctx) { keyTap(portKey) }
        if (r.status == Status.SENT_UNVERIFIED) {
            state.set("input", inp.port, "hub_command", "weak")
            return res(call, Status.SENT_UNVERIFIED, r.channel,
                "Sent ${inp.port} ($label); the phone can't see the input to confirm")
        }
        return res(call, r.status, r.channel, r.detail)
    }

    private suspend fun tLaunchApp(call: ToolCall, ctx: ExecContext): StepResult {
        val app = call.args["app"].str
        val appId = catalog.resolve(app)
            ?: return res(call, Status.FAILED, null, "I don't know an app called '$app'", "not_found" to true)
        val name = catalog.name(appId)
        val meta = call.args["content"].str?.takeIf { it.isNotEmpty() }
        val r = inLane(ctx) {
            guarded(15_000, { res(call, Status.FAILED, "samsung_rest", errText(it)) }) { driver.launchApp(appId, meta) }
        }
        if (r.status == Status.VERIFIED || r.status == Status.SENT_UNVERIFIED) {
            state.set("app", appId, "hub_launch", if (r.status == Status.VERIFIED) "strong" else "weak")
            return res(call, r.status, r.channel ?: "samsung_rest",
                if (r.status == Status.VERIFIED) "$name is open" else "Asked the TV to open $name", "app_id" to appId)
        }
        return res(call, r.status, r.channel, r.detail.ifEmpty { "couldn't open $name" }, "app_id" to appId)
    }

    private suspend fun tListApps(call: ToolCall): StepResult {
        if (!catalog.loaded) catalog.refresh(driver)
        return res(call, Status.VERIFIED, null, "${catalog.apps.size} apps",
            "apps" to catalog.apps.map { mapOf("app_id" to it.appId, "name" to it.name) })
    }

    private suspend fun tSearchApp(call: ToolCall, ctx: ExecContext): StepResult {
        val app = call.args["app"].str
        val query = call.args["query"].str ?: ""
        val r = tLaunchApp(ToolCall("launch_app", jsonOf("app" to app)), ctx)
        if (r.status != Status.VERIFIED && r.status != Status.SENT_UNVERIFIED) return res(call, r.status, r.channel, r.detail)
        val name = catalog.name(r.data["app_id"].str ?: app ?: "")
        return res(call, Status.SENT_UNVERIFIED, r.channel,
            "Opened $name. No search recipe yet: type \"$query\" with the keyboard", "prefill" to query)
    }

    private suspend fun tPressKeys(call: ToolCall, ctx: ExecContext): StepResult {
        val raw = (call.args["keys"] as? JsonArray)?.map { (it as? JsonPrimitive)?.content } ?: emptyList()
        val keys = raw.map { Keys.normalize(it) }
        if (keys.isEmpty() || keys.any { it == null }) return res(call, Status.FAILED, null, "unknown key in $raw")
        val repeat = call.args["repeat"].int ?: 1
        val iv = call.args["interval_ms"].int
        return keys(ctx, keys.map { it!! }, repeat, iv?.takeIf { it > 0 }?.toLong(), call = call)
    }

    private suspend fun tMediaControl(call: ToolCall, ctx: ExecContext): StepResult {
        val a = (call.args["action"].str ?: "").lowercase()
        val k = mapOf("play" to "play", "pause" to "pause", "play_pause" to "play_pause", "toggle" to "play_pause",
            "stop" to "stop", "rewind" to "rewind", "fast_forward" to "fast_forward", "ff" to "fast_forward")[a]
            ?: return res(call, Status.UNSUPPORTED, null, "media action '$a' not supported")
        val r = inLane(ctx) { keyTap(k) }
        return res(call, r.status, r.channel, r.detail.ifEmpty { a.replace("_", " ") })
    }

    private suspend fun tSetChannel(call: ToolCall, ctx: ExecContext): StepResult {
        val num = call.args["number"]
        val d = call.args["direction"].str
        if (!num.isNull && num.int != null) {
            val digits = num.int.toString().map { it.toString() }
            return keys(ctx, digits + "ok", 1, call = call)
        }
        if (d == "up" || d == "down") return keys(ctx, listOf("channel_$d"), 1, call = call)
        return res(call, Status.FAILED, null, "need number or direction")
    }

    private fun tGetState(call: ToolCall): StepResult {
        val parts = mutableListOf<String>()
        val p = state.get("power") as String?
        parts += if (p != null) "TV is $p" else "I can't tell whether the TV is on"
        (state.get("app") as String?)?.let { parts += "${catalog.name(it)} was last opened" }
        val v = state.get("volume") as Int?
        parts += if (v != null) "volume $v" else "volume unknown"
        if (state.get("mute") == true) parts += "muted"
        return res(call, Status.VERIFIED, null, "I can't see the screen. " + parts.joinToString(", ") + ".")
    }
}
