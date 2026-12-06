package app.remotetv.shared

import app.remotetv.shared.ai.AiWake
import app.remotetv.shared.ai.AiWaker
import app.remotetv.shared.ai.LocalPlanner
import app.remotetv.shared.ai.OpenAiCompatModel
import app.remotetv.shared.core.Catalog
import app.remotetv.shared.core.ChannelRouter
import app.remotetv.shared.core.Coordinator
import app.remotetv.shared.core.CoreConfig
import app.remotetv.shared.core.ExecutorPort
import app.remotetv.shared.core.InputCfg
import app.remotetv.shared.core.KeyboardManager
import app.remotetv.shared.core.Keys
import app.remotetv.shared.core.NlPlanner
import app.remotetv.shared.core.PlanOutput
import app.remotetv.shared.core.PowerSequencer
import app.remotetv.shared.core.ProfileCfg
import app.remotetv.shared.core.StateStore
import app.remotetv.shared.core.TOOLS
import app.remotetv.shared.core.TvDriver
import app.remotetv.shared.core.WakeCfg
import app.remotetv.shared.exec.ExecutorClient
import app.remotetv.shared.exec.TcpTransport
import app.remotetv.shared.tv.SamsungTv
import app.remotetv.shared.tv.TvConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The phone brain (addendum 01): Samsung driver + gadget executor client + router, power
 * sequencer, keyboard, coordinator (Tier 0/1/2) + on-device model chain. See docs/impl2/SHARED_API.md.
 *
 * All brain work runs on one serial dispatcher (the Python brain is single-threaded asyncio),
 * so public methods are safe to call from any thread. Callbacks/flows emit on that dispatcher:
 * hop to the main thread in the UI.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteBrain(
    config: BrainConfig,
    private val store: KeyValueStore,
    models: List<LocalModel> = emptyList(),
    /** Test/advanced hooks: inject a driver or executor instead of building them from [config]. */
    driver: TvDriver? = null,
    executor: ExecutorPort? = null,
) {
    constructor(config: BrainConfig, store: KeyValueStore, models: List<LocalModel>) :
        this(config, store, models, null, null)

    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serial)
    var config: BrainConfig = config
        private set

    private val injectedDriver = driver
    private val injectedExecutor = executor
    private var driver: TvDriver = driver ?: buildDriver(config)
    private var executor: ExecutorPort? = executor ?: buildExecutor(config)
    private var gadgetTransport: TcpTransport? = null

    private val coreCfg get() = coreConfig(config)
    private val stateStore = StateStore("tv_01", config.audioOutput)
    // Seeded with the last app list for this TV (or the usual apps), so "open youtube" resolves in
    // Tier 1 while a slow TV is still listing its apps (2020 TU7000: ~25 s after each start).
    private val catalog = Catalog(coreCfg, scope, onLoaded = { apps ->
        appsKey()?.let { store.put(it, Catalog.encodeApps(apps)) }
    }).apply { seed(Catalog.decodeApps(appsKey()?.let { store.get(it) }) ?: Catalog.DEFAULT_APPS) }
    private val router = ChannelRouter(coreCfg, this.driver, stateStore, catalog, this.executor, emptyMap())
    private val kbd = KeyboardManager(router)
    // Power mode (BrainConfig.powerModelUrl) goes first, then the on-device models.
    private val onDeviceModels = models
    private var powerModel: OpenAiCompatModel? = buildPowerModel(config)
    private var waker: AiWaker? = buildWaker(config)
    private val planner = LocalPlanner(modelChain(), deadlineMs = config.planDeadlineMs,
        inputs = config.inputs.map { it.port }.ifEmpty { null }, waker = waker)
    private var modelNames = modelChain().map { it.name }
    private var foreground = false
    private var aiJob: Job? = null
    private var aiUsedAt: TimeMark? = null      // last command (button, sentence, app...), for the keepalive
    /** While the model loads, check the AI manager's status this often (the UI sees "ready" soon). */
    internal var aiLoadingPollMs = 5_000L

    private val _state = MutableStateFlow(TvSnapshot())
    val state: StateFlow<TvSnapshot> = _state.asStateFlow()
    private val _outcomes = MutableSharedFlow<Outcome>(extraBufferCapacity = 64)
    val outcomes: SharedFlow<Outcome> = _outcomes.asSharedFlow()
    private val _prompts = MutableSharedFlow<BrainPrompt>(extraBufferCapacity = 16)
    val prompts: SharedFlow<BrainPrompt> = _prompts.asSharedFlow()
    private val _caps = MutableStateFlow(BrainCaps())
    val capabilities: StateFlow<BrainCaps> = _caps.asStateFlow()

    private val coordinator = Coordinator(router, kbd, stateStore, catalog, plannerAdapter(), scope,
        emitOutcome = { _outcomes.tryEmit(it) }, emitPrompt = { _prompts.tryEmit(it) })

    /** Diagnostics for debug builds: the name of each event the TV sends (ms.remote.imeStart, …) and
     *  the size of its data, never the data itself (it can hold typed text). */
    var tvEventLog: ((String) -> Unit)? = null

    private var gadgetLink = if (executor != null || config.gadgetHost != null) LinkState.CONNECTING else LinkState.ABSENT
    private var pollJob: Job? = null
    private var warmJob: Job? = null
    private var started = false

    init {
        PowerSequencer(router).also { router.power = it }
        router.text = kbd
        stateStore.onChange { publishState() }
        waker?.onChange = { publishState() }
        publishState()
        publishCaps()
    }

    private fun appsKey(): String? = config.tvHost?.let { "catalog.apps.$it" }

    // ---- lifecycle ----------------------------------------------------------------------
    /** Connect the TV (may show Allow on a first run) and the gadget in the background. */
    @Throws(Exception::class)
    suspend fun start() = withContext(serial) {
        if (started) return@withContext
        started = true
        warmJob = scope.launch { warm() }
        scope.launch { connectGadget() }
        // The remote opened: start loading the power-mode model (setForeground keeps it loaded).
        if (!foreground) waker?.let { w -> scope.launch { w.wake() } }
        pollJob = scope.launch {
            while (isActive) {
                delay(config.statePollMs)
                if (config.tvHost != null || injectedDriver != null) { refreshState(); relinkTv() }
            }
        }
    }

    @Throws(Exception::class)
    suspend fun stop() {
        withContext(serial) {
            pollJob?.cancel(); warmJob?.cancel(); aiJob?.cancel()
            started = false
            powerModel?.close(); waker?.close()
            runCatching { withTimeout(3000) { driver.close() } }
            runCatching { withTimeout(3000) { executor?.close() } }
        }
        scope.cancel()
    }

    private suspend fun warm() {
        if (config.tvHost == null && injectedDriver == null) return
        var first = true
        while (true) {
            val ok = connectTv(35_000)
            if (first || ok) { catalog.refresh(driver); refreshState(); publishCaps() }
            first = false
            if (ok || driver.paired) return
            if (driver.connectionState !in setOf("unreachable", "idle", "closed")) return  // refused / missed prompt
            delay(10_000)
        }
    }

    private suspend fun connectTv(timeoutMs: Long): Boolean {
        val ok = try { withTimeout(timeoutMs) { driver.connect() }; true } catch (e: kotlinx.coroutines.CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) false else throw e
        } catch (e: Exception) { false }
        stateStore.channels["samsung_ws"] = driver.connectionState
        publishState()
        return ok
    }

    /**
     * The TV answers REST as "on" but has no remote session, and nothing will reopen it: the first
     * connect ran while the TV was still booting (a 2020 TU7000 cold boot takes ~3 min), and the
     * driver only retries after a session it had drops. Reopen it with the stored token, which
     * shows nothing on the TV. Without a token, or after a refusal, it waits for the owner.
     */
    private suspend fun relinkTv() {
        if (!driver.paired || driver.connectionState !in RELINK_FROM || _state.value.power != "on") return
        try { withTimeout(8000) { driver.prewarm() } } catch (e: kotlinx.coroutines.CancellationException) {
            if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e
        } catch (e: Exception) { }
        stateStore.channels["samsung_ws"] = driver.connectionState
        publishState()
    }

    private suspend fun refreshState() {
        val st = try { withTimeout(4000) { driver.getState() } } catch (e: kotlinx.coroutines.CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) TVState() else throw e
        } catch (e: Exception) { TVState() }
        stateStore.applyTvState(st)
        stateStore.channels["samsung_ws"] = driver.connectionState
        publishState()
    }

    private suspend fun connectGadget(): Boolean {
        val ex = executor ?: run { gadgetLink = LinkState.ABSENT; publishState(); publishCaps(); return false }
        gadgetLink = LinkState.CONNECTING; publishState()
        val caps = runCatching { withTimeout(5000) { ex.capabilities() } }.getOrDefault(emptyMap())
        router.caps = caps
        val any = caps.values.any { it }
        gadgetLink = if (any) LinkState.CONNECTED else LinkState.UNREACHABLE
        gadgetTransport?.observedPinSha256?.let { pin ->
            config.gadgetHost?.let { h -> if (store.get("gadget.pin.$h") == null) store.put("gadget.pin.$h", pin) }
        }
        publishState(); publishCaps()
        return any
    }

    // ---- pairing / configuration ----------------------------------------------------------
    /** Ask the TV for permission (it shows Allow; ≤ 30 s). */
    @Throws(Exception::class)
    suspend fun pairTv(): PairResult = withContext(serial) {
        if (config.tvHost == null && injectedDriver == null)
            return@withContext PairResult(false, LinkState.ABSENT, "No TV address configured")
        val ok = connectTv(35_000)
        if (ok) { catalog.refresh(driver); refreshState(); publishCaps() }
        val ls = linkOf(driver.connectionState)
        PairResult(ok, ls, if (ok) "TV connected" else when (ls) {
            LinkState.DENIED -> "The TV refused (choose Allow on the TV, or remove the phone from the TV's device list)"
            LinkState.NEEDS_PAIRING -> "Choose Allow on the TV"
            else -> "TV not reachable (is it on and on the same Wi-Fi?)"
        })
    }

    /** Connect to the gadget at host:port with TLS. pinSha256 = expected SPKI SHA-256 hex
     *  (from BLE provisioning); null = trust on first use (the observed pin is stored and returned). */
    @Throws(Exception::class)
    suspend fun pairGadget(host: String, port: Int, pinSha256: String?): PairResult = withContext(serial) {
        val pin = pinSha256 ?: store.get("gadget.pin.$host")
        if (pinSha256 != null) store.put("gadget.pin.$host", pinSha256.lowercase())
        config = config.copy(gadgetHost = host, gadgetPort = port, gadgetPinSha256 = pin)
        runCatching { executor?.close() }
        executor = buildExecutor(config)
        router.executor = executor
        val ok = connectGadget()
        val seen = gadgetTransport?.observedPinSha256
        PairResult(ok, gadgetLink, if (ok) "Gadget connected" else "Gadget not reachable or its key does not match", seen ?: pin)
    }

    /** Apply a new configuration (TV address discovered, gadget moved, ...). */
    fun configure(update: BrainConfig) {
        scope.launch {
            val old = config
            config = update
            if (injectedDriver == null && (old.tvHost != update.tvHost || old.tvTls != update.tvTls || old.tvWsPort != update.tvWsPort ||
                    old.tvRestPort != update.tvRestPort || old.tvMac != update.tvMac || old.tvName != update.tvName)) {
                runCatching { driver.close() }
                driver = buildDriver(update)
                router.driver = driver
                if (started) { warmJob?.cancel(); warmJob = scope.launch { warm() } }
            }
            if (old.powerModelUrl != update.powerModelUrl || old.powerModelId != update.powerModelId ||
                    old.powerModelTimeoutMs != update.powerModelTimeoutMs) {
                powerModel?.close()
                powerModel = buildPowerModel(update)
                planner.models = modelChain()
                modelNames = planner.models.map { it.name }
                publishCaps()
            }
            if (old.aiWakeUrl != update.aiWakeUrl || old.aiKeepaliveMs != update.aiKeepaliveMs ||
                    old.aiWakeTimeoutMs != update.aiWakeTimeoutMs || old.aiActiveWindowMs != update.aiActiveWindowMs) {
                aiJob?.cancel(); aiJob = null
                waker?.close()
                waker = buildWaker(update)?.also { it.onChange = { publishState() } }
                planner.waker = waker
                publishState()
                if (foreground) restartKeepalive() else if (started) waker?.wake()
            }
            if (injectedExecutor == null && (old.gadgetHost != update.gadgetHost || old.gadgetPort != update.gadgetPort ||
                    old.gadgetPinSha256 != update.gadgetPinSha256 || old.gadgetTls != update.gadgetTls)) {
                runCatching { executor?.close() }
                executor = buildExecutor(update)
                router.executor = executor
                router.caps = emptyMap()
                if (started) connectGadget() else { gadgetLink = if (executor != null) LinkState.CONNECTING else LinkState.ABSENT; publishState() }
            }
        }
    }

    // ---- AI on demand ---------------------------------------------------------------------
    /**
     * Tell the brain whether the remote is on screen. In the foreground, with an AI manager
     * configured ([BrainConfig.aiWakeUrl]), it wakes the power-mode model now, then every
     * [BrainConfig.aiKeepaliveMs] while the remote is in use (a command in the last
     * [BrainConfig.aiActiveWindowMs]); on screen but unused it only checks the status. In the
     * background it sends nothing. Either way the machine unloads the model after its own idle
     * time. Android: call from onStart/onStop; iOS: from scenePhase.
     */
    fun setForeground(foreground: Boolean) {
        scope.launch {
            if (this@RemoteBrain.foreground == foreground) return@launch
            this@RemoteBrain.foreground = foreground
            restartKeepalive()
        }
    }

    private fun restartKeepalive() {
        aiJob?.cancel(); aiJob = null
        val w = waker ?: return
        if (foreground) aiJob = scope.launch { keepalive(w) }
    }

    private fun aiInUse(): Boolean {
        val w = waker ?: return false
        return aiUsedAt?.let { it.elapsedNow().inWholeMilliseconds < w.activeWindowMs } ?: false
    }

    /** A command from the user (on the serial dispatcher). After a quiet spell it wakes the AI now. */
    private fun noteUse() {
        val quiet = !aiInUse()
        aiUsedAt = TimeSource.Monotonic.markNow()
        if (quiet && foreground) restartKeepalive()
    }

    /** Port of hub/remotetv/core/hub.py `_ai_keepalive`: "a phone is connected" = foreground, and
     *  (re)starting this loop = the hub's kick (remote opened, or used after a quiet spell). */
    private suspend fun keepalive(w: AiWaker) {
        var kicked = true
        while (true) {
            val inUse = kicked || aiInUse()
            kicked = false
            if (inUse) w.wake() else w.status()
            var waited = 0L
            while (waited < w.keepaliveMs) {
                // while it loads, poll so the UI sees "ready" soon; an unused remote doesn't poll "off"
                val loading = w.state == "starting" || (inUse && w.state == "off")
                val step = if (loading) minOf(aiLoadingPollMs, w.keepaliveMs - waited) else w.keepaliveMs - waited
                delay(step)
                waited += step
                if (loading && waited < w.keepaliveMs) w.status()
            }
        }
    }

    // ---- Tier 0 ---------------------------------------------------------------------------
    @Throws(Exception::class)
    suspend fun key(key: String): Outcome = withContext(serial) { noteUse(); coordinator.key(key) }
    @Throws(Exception::class)
    suspend fun keyDown(key: String, holdId: String): Outcome = withContext(serial) { noteUse(); coordinator.keyDown(key, holdId) }
    fun keyHold(holdId: String) { scope.launch { coordinator.keyHold(holdId) } }
    @Throws(Exception::class)
    suspend fun keyUp(holdId: String): Outcome = withContext(serial) { coordinator.keyUp(holdId) }
    @Throws(Exception::class)
    suspend fun pointer(dx: Int, dy: Int, click: Boolean = false): Outcome = withContext(serial) { noteUse(); coordinator.pointer(dx, dy, click) }

    // ---- tools / text / apps --------------------------------------------------------------
    @Throws(Exception::class)
    suspend fun tool(name: String, args: JsonObject = JsonObject(emptyMap())): Outcome = withContext(serial) { noteUse(); coordinator.tool(name, args) }

    @Throws(Exception::class)
    suspend fun toolJson(name: String, argsJson: String): Outcome {
        val args = runCatching { Json.parseToJsonElement(argsJson) as JsonObject }.getOrNull()
            ?: return Outcome("bad", "tool", name, Status.FAILED, null, "args must be a JSON object")
        return tool(name, args)
    }

    @Throws(Exception::class)
    suspend fun text(text: String, submit: Boolean = false): Outcome = text(text, submit, secret = false)

    /** [secret]: a password or PIN. It is still typed, but kept out of logs and outcomes
     *  (input "<secret>", no counts). A separate overload so Swift's text(text:submit:) stays. */
    @Throws(Exception::class)
    suspend fun text(text: String, submit: Boolean, secret: Boolean): Outcome =
        withContext(serial) { noteUse(); coordinator.text(text, submit, secret = secret) }

    /** The keyboard the phone types into (hub `kbd.state`): method in force, why, and its limits. */
    val keyboard: StateFlow<KeyboardState?> get() = coordinator.keyboard

    /** Open (or return) the keyboard session; [text] uses it until a submit or [closeKeyboard]. */
    @Throws(Exception::class)
    suspend fun openKeyboard(): KeyboardState = withContext(serial) { coordinator.openKeyboard() }

    /** "auto" | "network_text" | "hid_typing". */
    @Throws(Exception::class)
    suspend fun setKeyboardMethod(method: String): KeyboardState = withContext(serial) { coordinator.setKeyboardMethod(method) }

    @Throws(Exception::class)
    suspend fun closeKeyboard(): KeyboardState? = withContext(serial) { coordinator.closeKeyboard() }

    @Throws(Exception::class)
    suspend fun apps(): List<AppInfo> = withContext(serial) {
        if (!catalog.loaded) catalog.refresh(driver)
        catalog.apps.toList()
    }

    // ---- natural language -------------------------------------------------------------------
    /** Tier 1 -> on-device model chain -> validate -> risk -> dispatch. Suspends while a
     *  confirmation prompt (emitted on [prompts]) waits for [answer]. */
    @Throws(Exception::class)
    suspend fun request(utterance: String): Outcome = withContext(serial) { noteUse(); coordinator.request(utterance) }

    /** Answer a prompt ("Confirm"/"Cancel"/"Yes"/"No"/an option). Returns the request's final outcome. */
    @Throws(Exception::class)
    suspend fun answer(promptId: String, option: String): Outcome {
        // Suspends (without holding the serial dispatcher) until the asking request finishes.
        return withContext(serial) { noteUse(); coordinator.answer(promptId, option) }
    }

    fun cancel() { scope.launch { coordinator.cancel() } }

    // ---- observers for Swift ----------------------------------------------------------------
    fun watchState(onChange: (TvSnapshot) -> Unit): Closeable {
        val j = scope.launch { state.collect { onChange(it) } }
        return Closeable { j.cancel() }
    }

    fun watchOutcomes(onOutcome: (Outcome) -> Unit): Closeable {
        val j = scope.launch { outcomes.collect { onOutcome(it) } }
        return Closeable { j.cancel() }
    }

    fun watchPrompts(onPrompt: (BrainPrompt) -> Unit): Closeable {
        val j = scope.launch { prompts.collect { onPrompt(it) } }
        return Closeable { j.cancel() }
    }

    fun watchCapabilities(onCaps: (BrainCaps) -> Unit): Closeable {
        val j = scope.launch { capabilities.collect { onCaps(it) } }
        return Closeable { j.cancel() }
    }

    fun watchKeyboard(onChange: (KeyboardState) -> Unit): Closeable {
        val j = scope.launch { keyboard.collect { if (it != null) onChange(it) } }
        return Closeable { j.cancel() }
    }

    // ---- internals ----------------------------------------------------------------------------
    private fun plannerAdapter(): NlPlanner = object : NlPlanner {
        override val models: List<String> get() = modelNames
        override suspend fun plan(text: String, state: TVState, apps: List<AppInfo>): PlanOutput {
            val r = planner.planDetailed(text, state, apps)
            return when (r.status) {
                Status.FAILED, Status.CANCELLED -> PlanOutput(emptyList(), r.status, r.message, r.provider)
                else -> PlanOutput(r.calls, null, r.message, r.provider)
            }
        }
        override fun remember(text: String, calls: List<ToolCall>) = planner.remember(text, calls)
        override fun confirm(id: String): List<ToolCall>? = planner.confirm(id)
        override fun cancel(id: String) = planner.cancel(id)
    }

    private fun linkOf(cs: String): LinkState = when (cs) {
        "connected", "degraded" -> LinkState.CONNECTED
        "connecting" -> LinkState.CONNECTING
        "needs_pairing", "awaiting_allow", "unauthorized" -> LinkState.NEEDS_PAIRING
        "denied" -> LinkState.DENIED
        "unreachable", "down", "cert_mismatch" -> LinkState.UNREACHABLE
        else -> if (config.tvHost == null && injectedDriver == null) LinkState.ABSENT
                else if (driver.paired) LinkState.UNREACHABLE else LinkState.NEEDS_PAIRING
    }

    private fun publishState() {
        val f = stateStore.f
        _state.value = TvSnapshot(
            power = f.getValue("power").value as String?,
            powerEvidence = f.getValue("power").evidence,
            volume = f.getValue("volume").value as Int?,
            muted = f.getValue("mute").value as Boolean?,
            app = f.getValue("app").value as String?,
            input = f.getValue("input").value as String?,
            volumeMode = stateStore.volumeMode,
            tv = if (config.tvHost == null && injectedDriver == null) LinkState.ABSENT else linkOf(driver.connectionState),
            gadget = gadgetLink,
            running = stateStore.running,
            ai = waker?.state ?: AiWake.NONE,
        )
    }

    private fun publishCaps() {
        _caps.value = BrainCaps(
            keys = (Keys.KEYS.keys + setOf("power_on", "power_off")).sorted(),
            tools = (TOOLS - "ask_user").sorted(),
            textMethods = kbd.available(),
            pointer = router.hasCap("mouse"),
            gadget = router.caps,
            models = modelNames,
        )
    }

    private fun modelChain(): List<LocalModel> = listOfNotNull(powerModel) + onDeviceModels

    private fun buildPowerModel(c: BrainConfig): OpenAiCompatModel? =
        c.powerModelUrl?.let { OpenAiCompatModel(it, c.powerModelId, timeoutMs = c.powerModelTimeoutMs) }

    private fun buildWaker(c: BrainConfig): AiWaker? =
        c.aiWakeUrl?.let { AiWaker(it, keepaliveMs = c.aiKeepaliveMs, timeoutMs = c.aiWakeTimeoutMs, activeWindowMs = c.aiActiveWindowMs) }

    private fun buildDriver(c: BrainConfig): TvDriver {
        val host = c.tvHost ?: return AbsentTv
        return SamsungTv(TvConfig(host = host, name = c.tvName, restPort = c.tvRestPort, wsPort = c.tvWsPort,
            tls = c.tvTls, upnpPort = c.tvUpnpPort, macWired = c.tvMac ?: "", keyIntervalMs = c.keyIntervalMs), store)
            .also { tv -> tv.addListener { event, data -> tvEventLog?.invoke("$event (${data.toString().length} B)") } }
    }

    private fun buildExecutor(c: BrainConfig): ExecutorPort? {
        val host = c.gadgetHost ?: return null
        val pin = c.gadgetPinSha256 ?: store.get("gadget.pin.$host")
        return ExecutorClient({ TcpTransport(host, c.gadgetPort, c.gadgetTls, pin).also { gadgetTransport = it } })
    }

    companion object {
        /** Session states [relinkTv] may leave (never "denied"/"unauthorized": those need the owner). */
        private val RELINK_FROM = setOf("unreachable", "idle", "closed")

        fun coreConfig(c: BrainConfig) = CoreConfig(
            profile = ProfileCfg(audioOutput = c.audioOutput, landing = c.landing, keyIntervalMs = c.keyIntervalMs,
                wake = WakeCfg(evidenceTimeoutMs = c.wakeTimeoutMs, uiReadyMs = c.uiReadyMs)),
            inputs = c.inputs.map { InputCfg(port = it.port, label = it.label ?: "") },
            tvMacs = listOfNotNull(c.tvMac),
        )
    }
}

/** Driver used before a TV address is known: everything fails as "not configured". */
internal object AbsentTv : TvDriver {
    override val connectionState: String = "idle"
    override val paired: Boolean = false
    private fun no(name: String) = StepResult(ToolCall(name), Status.FAILED, null, "no TV configured", jsonOf("delivered" to false))
    override suspend fun connect() { throw IllegalStateException("no TV configured") }
    override suspend fun close() {}
    override suspend fun sendKey(key: String, press: String) = no("key")
    override suspend fun launchApp(appId: String, metaTag: String?) = no("launch_app")
    override suspend fun listApps(): List<AppInfo> = emptyList()
    override suspend fun sendText(text: String, submit: Boolean) = no("type_text")
    override suspend fun getVolume(): Int? = null
    override suspend fun setVolume(level: Int) = no("set_volume")
    override suspend fun getState() = TVState()
    override suspend fun wakeOnLan() = no("power")
}
