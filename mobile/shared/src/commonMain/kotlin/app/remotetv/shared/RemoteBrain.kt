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
import app.remotetv.shared.tv.ConnState
import app.remotetv.shared.tv.SamsungTv
import app.remotetv.shared.tv.TvConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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
import kotlin.concurrent.Volatile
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
    private var driverGeneration = 0
    private var closed = false
    private var savedOnlyMode = false
    private var knownPaired: Boolean? = if (driver != null) driver.paired else null
    private var driver: TvDriver = driver ?: buildDriver(config, driverGeneration)
    private var executor: ExecutorPort? = executor ?: buildExecutor(config)
    private var gadgetTransport: TcpTransport? = null

    private val coreCfg get() = coreConfig(config)
    private val stateStore = StateStore("tv_01", config.audioOutput)
    // Seeded with DEFAULT_APPS synchronously (no encrypted store reads on the startup thread);
    // cached per-TV apps load asynchronously off the connect critical path.
    private val catalog = Catalog(coreCfg, scope, onLoaded = { apps ->
        val host = config.tvHost
        if (!closed && host != null) store.put("catalog.apps.$host", Catalog.encodeApps(apps))
    }).apply { seed(Catalog.DEFAULT_APPS) }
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

    /** Redacted debug timing hook: (event, elapsedMs, safeDetail). Never passes tokens, hosts or text. */
    var timingLog: ((event: String, elapsedMs: Long, detail: String) -> Unit)? = null

    private var gadgetLink = if (executor != null || config.gadgetHost != null) LinkState.CONNECTING else LinkState.ABSENT
    private var pollJob: Job? = null
    private var warmJob: Job? = null
    private var postConnectJob: Job? = null
    private var postConnectGen = -1
    private var wakeRelinkJob: Job? = null
    private var wakeRelinkGen = -1
    private var activeWake: Deferred<Outcome>? = null
    private var activeWakeGen = -1
    @Volatile private var activeWakeStartMs: Long? = null
    /** Poll cadence while relinking through a slow cold boot after a wake attempt (ms). */
    internal var wakeRelinkPollMs = 1_500L
    private var started = false
    private val configUpdates = Channel<BrainConfig>(Channel.UNLIMITED)

    init {
        if (injectedDriver != null) attachDriverListener(injectedDriver, driverGeneration)
        PowerSequencer(router).also { ps ->
            ps.onWakeNeedsRelink = { startWakeRelink(driverGeneration) }
            ps.onTiming = { ev, ms, d -> timingLog?.invoke(ev, ms, d) }
            router.power = ps
        }
        router.text = kbd
        stateStore.onChange { publishState() }
        waker?.onChange = { publishState() }
        publishState()
        publishCaps()
    }

    // ---- lifecycle ----------------------------------------------------------------------
    /** Connect the TV (may show Allow on a first run) and the gadget in the background. */
    @Throws(Exception::class)
    suspend fun start() = withContext(serial) {
        drainConfigUpdates()
        if (closed || started) return@withContext
        started = true
        val gen = driverGeneration
        warmJob = scope.launch { warm(gen) }
        scope.launch { connectGadget() }
        // The remote opened: start loading the power-mode model (setForeground keeps it loaded).
        if (!foreground) waker?.let { w -> scope.launch { w.wake() } }
        startPollJob()
    }

    /**
     * Saved-only startup (Android): connects immediately only when saved credentials exist, never
     * shows an Allow prompt, keeps silent connects out of the pairing UI, and reuses a healthy
     * connection when already started.
     */
    @Throws(Exception::class)
    suspend fun startSaved() = withContext(serial) {
        drainConfigUpdates()
        if (closed) return@withContext
        startSavedLocked()
    }

    /** Foreground recovery for saved-only startup: reuses a healthy session or reconnects with saved credentials. */
    @Throws(Exception::class)
    suspend fun resumeSaved() = withContext(serial) {
        drainConfigUpdates()
        if (closed) return@withContext
        if (!started) startSavedLocked() else recoverSavedLocked()
    }

    private suspend fun startSavedLocked() {
        savedOnlyMode = true
        (driver as? SamsungTv)?.setSavedOnlyMode(true)
        if (!started) {
            started = true
            val gen = driverGeneration
            warmJob = scope.launch { warmSaved(gen) }
            scope.launch { connectGadget() }
            if (!foreground) waker?.let { w -> scope.launch { w.wake() } }
            startPollJob()
        } else {
            recoverSavedLocked()
        }
    }

    private suspend fun recoverSavedLocked() {
        if (closed || (config.tvHost == null && injectedDriver == null)) return
        val gen = driverGeneration
        val d = driver
        if (d.connectionState == ConnState.CONNECTED) {
            val t0 = monoMs()
            if (d.checkLiveness()) {
                timingLog?.invoke("reused_session", monoMs() - t0, "healthy")
                publishState()
                return
            }
            if (closed || driverGeneration != gen) return
            stateStore.channels["samsung_ws"] = d.connectionState
            publishState()
        }
        if (d.connectionState in RELINK_FROM && warmJob?.isActive != true) {
            warmJob = scope.launch { warmSaved(gen) }
        }
    }

    private fun startPollJob() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive && !closed) {
                delay(config.statePollMs)
                drainConfigUpdates()
                if (!closed && (config.tvHost != null || injectedDriver != null)) {
                    refreshState()
                    relinkTv()
                }
            }
        }
    }

    @Throws(Exception::class)
    suspend fun stop() {
        withContext(serial) {
            closed = true
            pollJob?.cancel(); warmJob?.cancel(); postConnectJob?.cancel(); wakeRelinkJob?.cancel(); activeWake?.cancel(); aiJob?.cancel()
            started = false
            powerModel?.close(); waker?.close()
            runCatching { withTimeout(3000) { driver.close() } }
            runCatching { withTimeout(3000) { executor?.close() } }
        }
        configUpdates.close()
        scope.cancel()
    }

    private suspend fun warm(gen: Int) {
        if (closed || driverGeneration != gen) return
        if (config.tvHost == null && injectedDriver == null) return
        var first = true
        while (!closed && driverGeneration == gen) {
            val ok = connectTv(35_000, gen)
            if (closed || driverGeneration != gen) return
            if (ok) {
                schedulePostConnect(gen)
                return
            }
            if (first) { refreshState(); publishCaps() }
            first = false
            if (driver.paired) return
            if (driver.connectionState !in setOf(ConnState.UNREACHABLE, ConnState.IDLE, ConnState.CLOSED)) return  // refused / missed prompt
            delay(10_000)
        }
    }

    private suspend fun warmSaved(gen: Int) {
        if (closed || driverGeneration != gen) return
        if (config.tvHost == null && injectedDriver == null) {
            publishState()
            return
        }
        val d = driver
        if (d !is SamsungTv) {
            val paired = d.paired
            knownPaired = paired
            if (!paired) {
                if (d.connectionState !in BLOCKED_PAIR_STATES) {
                    stateStore.channels["samsung_ws"] = ConnState.NEEDS_PAIRING
                }
                publishState()
                return
            }
        }
        if (d.connectionState == ConnState.CONNECTED) {
            val t0 = monoMs()
            if (d.checkLiveness()) {
                timingLog?.invoke("reused_session", monoMs() - t0, "healthy")
                publishState()
                return
            }
            if (closed || driverGeneration != gen) return
            stateStore.channels["samsung_ws"] = d.connectionState
            publishState()
        }
        val t0 = monoMs()
        timingLog?.invoke("connect_started", 0, "saved")
        val ok = connectTvSaved(gen)
        if (closed || driverGeneration != gen) return
        if (ok) {
            timingLog?.invoke("authenticated", monoMs() - t0, "saved")
            schedulePostConnect(gen)
        } else if (d.connectionState !in BLOCKED_PAIR_STATES && d.connectionState != ConnState.NEEDS_PAIRING) {
            scope.launch { if (!closed && driverGeneration == gen) refreshState() }
        }
    }

    private suspend fun connectTv(timeoutMs: Long, gen: Int): Boolean {
        if (closed || driverGeneration != gen) return false
        val d = driver
        val ok = try { withTimeout(timeoutMs) { d.connect() }; true } catch (e: kotlinx.coroutines.CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) false else throw e
        } catch (_: Exception) { false }
        if (closed || driverGeneration != gen) return false
        knownPaired = if (ok) true else if (d is SamsungTv) {
            if (d.connectionState in setOf(ConnState.NEEDS_PAIRING, ConnState.UNAUTHORIZED)) false else knownPaired
        } else d.paired
        stateStore.channels["samsung_ws"] = d.connectionState
        publishState()
        return ok
    }

    private suspend fun connectTvSaved(gen: Int): Boolean {
        if (closed || driverGeneration != gen) return false
        val d = driver
        val budgetMs = if (d is SamsungTv) {
            d.cfg.connectTimeoutMs + minOf(d.cfg.savedConnectTimeoutMs, d.cfg.allowTimeoutMs) + 1_000L
        } else 8_000L
        val ok = try {
            withTimeout(budgetMs) {
                if (d is SamsungTv) d.connectSaved()
                else if (!d.paired) false
                else { d.prewarm(); d.connectionState == ConnState.CONNECTED }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) false else throw e
        } catch (_: Exception) { false }
        if (closed || driverGeneration != gen) return false
        knownPaired = if (ok) true else when (d.connectionState) {
            ConnState.NEEDS_PAIRING, ConnState.UNAUTHORIZED -> false
            ConnState.CONNECTED -> true
            else -> if (d is SamsungTv) knownPaired else d.paired
        }
        stateStore.channels["samsung_ws"] = d.connectionState
        publishState()
        return ok
    }

    private fun schedulePostConnect(gen: Int) {
        if (closed || driverGeneration != gen) return
        if (postConnectJob?.isActive == true && postConnectGen == gen) return
        postConnectGen = gen
        postConnectJob?.cancel()
        postConnectJob = scope.launch {
            if (closed || driverGeneration != gen) return@launch
            val host = config.tvHost
            if (host != null && !catalog.loaded) {
                val cached = runCatching { Catalog.decodeApps(store.get("catalog.apps.$host")) }.getOrNull()
                if (!closed && driverGeneration == gen && cached != null) catalog.seed(cached)
            }
            refreshState()
            if (closed || driverGeneration != gen) return@launch
            if (driver.connectionState == ConnState.CONNECTED) {
                catalog.refresh(driver)
            }
            if (!closed && driverGeneration == gen) publishCaps()
        }
    }

    private fun startWakeRelink(gen: Int) {
        if (closed || driverGeneration != gen) return
        if (wakeRelinkJob?.isActive == true && wakeRelinkGen == gen) return
        wakeRelinkGen = gen
        wakeRelinkJob?.cancel()
        wakeRelinkJob = scope.launch {
            val deadline = monoMs() + WAKE_RELINK_WINDOW_MS
            while (!closed && driverGeneration == gen && monoMs() < deadline) {
                val d = driver
                if (d.connectionState == ConnState.CONNECTED) {
                    schedulePostConnect(gen)
                    return@launch
                }
                if (d.connectionState in BLOCKED_PAIR_STATES || !d.paired) return@launch
                refreshState()
                if (closed || driverGeneration != gen) return@launch
                if (d.connectionState == ConnState.CONNECTED) {
                    schedulePostConnect(gen)
                    return@launch
                }
                if (_state.value.power == "on" && d.connectionState in RELINK_FROM) {
                    if (connectTvSaved(gen)) {
                        schedulePostConnect(gen)
                        return@launch
                    }
                }
                delay(wakeRelinkPollMs)
            }
        }
    }

    /**
     * Distinct disconnected ON wake: coalesces duplicate taps, fires the saved-target WoL burst
     * immediately before REST/UPnP/catalog/WS/model waits, never follows WoL with a toggle, and
     * continues relinking through slow TV boots beyond [BrainConfig.wakeTimeoutMs].
     */
    @Throws(Exception::class)
    suspend fun wakeTv(): Outcome = withContext(serial) {
        drainConfigUpdates()
        if (closed) return@withContext Outcome("closed", "tool", "power", Status.FAILED, null, "Closed")
        if (config.tvHost == null && injectedDriver == null) {
            return@withContext Outcome("no_tv", "tool", "power", Status.FAILED, null, "No TV address configured")
        }
        runCoalescedWake("disconnected") {
            coordinator.tool("power", jsonOf("state" to "on", "mode" to "disconnected"))
        }
    }

    private suspend fun runCoalescedWake(detail: String, block: suspend () -> Outcome): Outcome {
        val gen = driverGeneration
        val existing = activeWake
        if (existing != null && existing.isActive && activeWakeGen == gen) {
            return existing.await()
        }
        activeWake?.cancel()
        val t0 = monoMs()
        activeWakeStartMs = t0
        timingLog?.invoke("wake_tap", 0, detail)
        val job = scope.async {
            try {
                noteUse()
                block()
            } finally {
                if (activeWakeGen == gen) activeWakeStartMs = null
            }
        }
        activeWake = job
        activeWakeGen = gen
        return job.await()
    }

    /**
     * The TV answers REST as "on" but has no remote session, and nothing will reopen it: the first
     * connect ran while the TV was still booting (a 2020 TU7000 cold boot takes ~3 min), and the
     * driver only retries after a session it had drops. Reopen it with the stored token, which
     * shows nothing on the TV. Without a token, or after a refusal, it waits for the owner.
     */
    private suspend fun relinkTv() {
        val gen = driverGeneration
        if (closed || !driver.paired || driver.connectionState !in RELINK_FROM || _state.value.power != "on") return
        val ok = connectTvSaved(gen)
        if (ok && !closed && driverGeneration == gen) schedulePostConnect(gen)
    }

    private suspend fun refreshState() {
        val gen = driverGeneration
        val d = driver
        val st = try { withTimeout(4000) { d.getState() } } catch (e: kotlinx.coroutines.CancellationException) {
            if (e is kotlinx.coroutines.TimeoutCancellationException) TVState() else throw e
        } catch (_: Exception) { TVState() }
        if (closed || driverGeneration != gen || driver !== d) return
        stateStore.applyTvState(st)
        stateStore.channels["samsung_ws"] = d.connectionState
        publishState()
    }

    private suspend fun connectGadget(): Boolean {
        val ex = executor ?: run { gadgetLink = LinkState.ABSENT; publishState(); publishCaps(); return false }
        gadgetLink = LinkState.CONNECTING; publishState()
        val caps = runCatching { withTimeout(5000) { ex.capabilities() } }.getOrDefault(emptyMap())
        if (closed || executor !== ex) return false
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
    /** Ask the TV for permission (it shows Allow; ≤ 30 s). Returns promptly once authenticated. */
    @Throws(Exception::class)
    suspend fun pairTv(): PairResult = withContext(serial) {
        drainConfigUpdates()
        if (closed) return@withContext PairResult(false, LinkState.UNREACHABLE, "Closed")
        if (config.tvHost == null && injectedDriver == null)
            return@withContext PairResult(false, LinkState.ABSENT, "No TV address configured")
        val gen = driverGeneration
        val ok = connectTv(35_000, gen)
        if (ok && !closed && driverGeneration == gen) schedulePostConnect(gen)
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
        drainConfigUpdates()
        if (closed) return@withContext PairResult(false, LinkState.UNREACHABLE, "Closed")
        val pin = pinSha256 ?: store.get("gadget.pin.$host")
        if (pinSha256 != null) store.put("gadget.pin.$host", pinSha256.lowercase())
        config = config.copy(gadgetHost = host, gadgetPort = port, gadgetPinSha256 = pin)
        val oldExec = executor
        executor = buildExecutor(config)
        router.executor = executor
        if (oldExec != null) scope.launch { runCatching { withTimeout(3000) { oldExec.close() } } }
        val ok = connectGadget()
        val seen = gadgetTransport?.observedPinSha256
        PairResult(ok, gadgetLink, if (ok) "Gadget connected" else "Gadget not reachable or its key does not match", seen ?: pin)
    }

    /** Apply a new configuration (TV address discovered, gadget moved, ...). Queued immediately so
     *  subsequent commands, pairing, and tiles always execute against the updated configuration. */
    fun configure(update: BrainConfig) {
        configUpdates.trySend(update)
        scope.launch { drainConfigUpdates() }
    }

    private suspend fun drainConfigUpdates() {
        while (true) {
            val update = configUpdates.tryReceive().getOrNull() ?: break
            if (!closed) applyConfigLocked(update)
        }
    }

    private suspend fun applyConfigLocked(update: BrainConfig) {
        val old = config
        config = update
        router.cfg = coreConfig(update)
        if (old.audioOutput != update.audioOutput) {
            stateStore.volumeMode = if (update.audioOutput == "tv_speakers") "absolute" else "relative"
            stateStore.set("audio_output", update.audioOutput, "config")
        }
        val tvChanged = old.tvHost != update.tvHost || old.tvTls != update.tvTls || old.tvWsPort != update.tvWsPort ||
            old.tvRestPort != update.tvRestPort || old.tvMac != update.tvMac || old.tvName != update.tvName
        if (injectedDriver == null && tvChanged) {
            driverGeneration++
            val gen = driverGeneration
            warmJob?.cancel(); warmJob = null
            postConnectJob?.cancel(); postConnectJob = null
            wakeRelinkJob?.cancel(); wakeRelinkJob = null
            activeWake?.cancel(); activeWake = null; activeWakeStartMs = null
            val oldDriver = driver
            if (old.tvHost != update.tvHost) {
                stateStore.clearTvState()
                catalog.invalidate(router.cfg)
                catalog.seed(Catalog.DEFAULT_APPS)
            }
            knownPaired = null
            driver = buildDriver(update, gen)
            if (savedOnlyMode) (driver as? SamsungTv)?.setSavedOnlyMode(true)
            router.driver = driver
            publishState()
            scope.launch { runCatching { withTimeout(3000) { oldDriver.close() } } }
            if (started) {
                warmJob = scope.launch { if (savedOnlyMode) warmSaved(gen) else warm(gen) }
            }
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
            val oldExec = executor
            executor = buildExecutor(update)
            router.executor = executor
            router.caps = emptyMap()
            if (oldExec != null) scope.launch { runCatching { withTimeout(3000) { oldExec.close() } } }
            if (started) scope.launch { if (!closed) connectGadget() }
            else { gadgetLink = if (executor != null) LinkState.CONNECTING else LinkState.ABSENT; publishState() }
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
            drainConfigUpdates()
            if (closed || this@RemoteBrain.foreground == foreground) return@launch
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
    suspend fun key(key: String): Outcome = withContext(serial) {
        drainConfigUpdates()
        if (key == "power_on") runCoalescedWake("key_power_on") { coordinator.key(key) }
        else { noteUse(); coordinator.key(key) }
    }
    @Throws(Exception::class)
    suspend fun keyDown(key: String, holdId: String): Outcome = withContext(serial) { drainConfigUpdates(); noteUse(); coordinator.keyDown(key, holdId) }
    fun keyHold(holdId: String) { scope.launch { coordinator.keyHold(holdId) } }
    @Throws(Exception::class)
    suspend fun keyUp(holdId: String): Outcome = withContext(serial) { drainConfigUpdates(); coordinator.keyUp(holdId) }
    @Throws(Exception::class)
    suspend fun pointer(dx: Int, dy: Int, click: Boolean = false): Outcome = withContext(serial) { drainConfigUpdates(); noteUse(); coordinator.pointer(dx, dy, click) }

    // ---- tools / text / apps --------------------------------------------------------------
    @Throws(Exception::class)
    suspend fun tool(name: String, args: JsonObject = JsonObject(emptyMap())): Outcome = withContext(serial) {
        drainConfigUpdates()
        if (name == "power" && args["state"].str == "on") {
            runCoalescedWake(args["mode"].str ?: "tool_power_on") { coordinator.tool(name, args) }
        } else {
            noteUse()
            coordinator.tool(name, args)
        }
    }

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
        withContext(serial) { drainConfigUpdates(); noteUse(); coordinator.text(text, submit, secret = secret) }

    /** The keyboard the phone types into (hub `kbd.state`): method in force, why, and its limits. */
    val keyboard: StateFlow<KeyboardState?> get() = coordinator.keyboard

    /** Open (or return) the keyboard session; [text] uses it until a submit or [closeKeyboard]. */
    @Throws(Exception::class)
    suspend fun openKeyboard(): KeyboardState = withContext(serial) { drainConfigUpdates(); coordinator.openKeyboard() }

    /** "auto" | "network_text" | "hid_typing". */
    @Throws(Exception::class)
    suspend fun setKeyboardMethod(method: String): KeyboardState = withContext(serial) { drainConfigUpdates(); coordinator.setKeyboardMethod(method) }

    @Throws(Exception::class)
    suspend fun closeKeyboard(): KeyboardState? = withContext(serial) { drainConfigUpdates(); coordinator.closeKeyboard() }

    @Throws(Exception::class)
    suspend fun apps(): List<AppInfo> = withContext(serial) {
        drainConfigUpdates()
        if (!closed && !catalog.loaded && driver.connectionState == ConnState.CONNECTED) catalog.refresh(driver)
        catalog.apps.toList()
    }

    // ---- natural language -------------------------------------------------------------------
    /** Tier 1 -> on-device model chain -> validate -> risk -> dispatch. Suspends while a
     *  confirmation prompt (emitted on [prompts]) waits for [answer]. */
    @Throws(Exception::class)
    suspend fun request(utterance: String): Outcome = withContext(serial) { drainConfigUpdates(); noteUse(); coordinator.request(utterance) }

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
        ConnState.CONNECTED -> LinkState.CONNECTED
        ConnState.CONNECTING -> LinkState.CONNECTING
        ConnState.NEEDS_PAIRING, ConnState.AWAITING_ALLOW, ConnState.UNAUTHORIZED -> LinkState.NEEDS_PAIRING
        ConnState.DENIED -> LinkState.DENIED
        ConnState.DEGRADED, ConnState.UNREACHABLE, "down", ConnState.CERT_MISMATCH -> LinkState.UNREACHABLE
        else -> if (config.tvHost == null && injectedDriver == null) LinkState.ABSENT
                else when (knownPaired) {
                    true -> LinkState.UNREACHABLE
                    false -> LinkState.NEEDS_PAIRING
                    null -> LinkState.CONNECTING
                }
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

    private fun attachDriverListener(drv: TvDriver, gen: Int) {
        val tv = drv as? SamsungTv ?: return
        tv.onFirstWakePacket = {
            val startedAt = activeWakeStartMs
            val elapsed = if (startedAt != null) monoMs() - startedAt else 0L
            timingLog?.invoke("wake_first_packet", elapsed, "wol")
        }
        tv.addListener { event, data ->
            tvEventLog?.invoke("$event (${data.toString().length} B)")
            if (event == "conn_state") {
                val st = data["state"].str ?: tv.connectionState
                scope.launch {
                    if (closed || driver !== tv || driverGeneration != gen) return@launch
                    if (st == ConnState.CONNECTED) knownPaired = true
                    else if (st == ConnState.UNAUTHORIZED || st == ConnState.NEEDS_PAIRING) knownPaired = false
                    stateStore.channels["samsung_ws"] = st
                    publishState()
                    if (st == ConnState.CONNECTED) schedulePostConnect(gen)
                }
            }
        }
    }

    private fun buildDriver(c: BrainConfig, gen: Int): TvDriver {
        val host = c.tvHost ?: return AbsentTv
        return SamsungTv(TvConfig(host = host, name = c.tvName, restPort = c.tvRestPort, wsPort = c.tvWsPort,
            tls = c.tvTls, upnpPort = c.tvUpnpPort, macWired = c.tvMac ?: "", keyIntervalMs = c.keyIntervalMs,
            silentExhaustionDenied = !savedOnlyMode), store)
            .also { attachDriverListener(it, gen) }
    }

    private fun buildExecutor(c: BrainConfig): ExecutorPort? {
        val host = c.gadgetHost ?: return null
        return ExecutorClient({
            val pin = c.gadgetPinSha256 ?: store.get("gadget.pin.$host")
            TcpTransport(host, c.gadgetPort, c.gadgetTls, pin).also { gadgetTransport = it }
        })
    }

    companion object {
        /** Session states [relinkTv] and foreground recovery may leave (never refused/unauthorized/cert_mismatch). */
        private val RELINK_FROM = setOf(ConnState.UNREACHABLE, ConnState.IDLE, ConnState.CLOSED, ConnState.DEGRADED)
        private val BLOCKED_PAIR_STATES = setOf(ConnState.DENIED, ConnState.UNAUTHORIZED, ConnState.CERT_MISMATCH)
        /** How long background boot relinking keeps trying after a wake burst (ms). */
        private const val WAKE_RELINK_WINDOW_MS = 90_000L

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
