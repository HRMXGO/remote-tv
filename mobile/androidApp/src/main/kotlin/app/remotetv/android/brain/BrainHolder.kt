package app.remotetv.android.brain

import android.content.Context
import android.util.Log
import app.remotetv.android.BuildConfig
import app.remotetv.android.ai.GeminiNanoModel
import app.remotetv.android.ai.LiteRtModel
import app.remotetv.android.ai.ModelDownloader
import app.remotetv.shared.LinkState
import app.remotetv.shared.LocalModel
import app.remotetv.shared.RemoteBrain
import app.remotetv.shared.monoMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the single [RemoteBrain] of this phone (addendum 1: the phone is the brain) and the
 * per-platform pieces it needs: secure storage and the LocalModel chain
 * (Gemini Nano -> LiteRT-LM -> none, Tier 1 always runs first inside the brain).
 */
class BrainHolder(context: Context) {
    private val app = context.applicationContext
    val launchMarkMs: Long = monoMs()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settingsRepo = SettingsRepo(app)
    val store = KeystoreStore(app)

    val configLoadMs: Long
    private val _settings: MutableStateFlow<AppSettings>
    val settings: StateFlow<AppSettings>

    init {
        val t0 = monoMs()
        val initial = settingsRepo.load()
        configLoadMs = monoMs() - t0
        _settings = MutableStateFlow(initial)
        settings = _settings
    }

    val downloader = ModelDownloader(app, scope, store) { _settings.value }
    val gemini = GeminiNanoModel { _settings.value.useGeminiNano }
    val liteRt = LiteRtModel(app, downloader) { _settings.value.useLiteRt }
    val models: List<LocalModel> = listOf(gemini, liteRt)

    val brain: RemoteBrain = RemoteBrain(_settings.value.toBrainConfig(), store, models)

    private val startLock = Mutex()
    @Volatile private var started = false
    @Volatile private var foregroundCycleMarkMs: Long = launchMarkMs
    private val loggedStart = AtomicBoolean(false)
    private val loggedReadyFrame = AtomicBoolean(false)
    private val liteRtWarmScheduled = AtomicBoolean(false)

    init {
        if (BuildConfig.DEBUG) {
            logOutcomes()
            logTiming("config_loaded", configLoadMs, if (_settings.value.tvHost.isNullOrBlank()) "unconfigured" else "saved_host")
        }
    }

    /** Idempotent saved-only start. Reconnects only when saved credentials exist; never raises Allow. */
    suspend fun ensureStarted() {
        if (started) return
        startLock.withLock {
            if (started) return
            try {
                brain.startSaved()
                started = true
            } catch (e: Exception) {
                Log.w(TAG, "brain start failed", e)
            }
        }
    }

    fun startSavedInBackground(reason: String = "activity") {
        if (BuildConfig.DEBUG) {
            logOutcomes()
            if (loggedStart.compareAndSet(false, true)) {
                logTiming("start_requested", monoMs() - launchMarkMs, reason)
            }
        }
        scope.launch { ensureStarted() }
        scheduleLiteRtWarmupOnce()
    }

    fun startInBackground() = startSavedInBackground("vm")

    private fun scheduleLiteRtWarmupOnce() {
        if (!liteRtWarmScheduled.compareAndSet(false, true)) return
        scope.launch {
            withTimeoutOrNull(LITE_RT_WARMUP_WAIT_MS) {
                brain.state.first { it.tv == LinkState.CONNECTED }
            }
            delay(LITE_RT_WARMUP_DELAY_MS)
            liteRt.warmUpIfReady()
        }
    }

    /** Called from Activity.onStart: keeps AI foreground policy and recovers/reuses the saved TV session. */
    fun onForeground() {
        foregroundCycleMarkMs = monoMs()
        loggedReadyFrame.set(false)
        brain.setForeground(true)
        if (BuildConfig.DEBUG) logOutcomes()
        scope.launch {
            if (!started) {
                ensureStarted()
            } else {
                try {
                    brain.resumeSaved()
                } catch (e: Exception) {
                    Log.w(TAG, "foreground resume failed", e)
                }
            }
        }
        scheduleLiteRtWarmupOnce()
    }

    /** Called from Activity.onStop: pauses AI keepalives while backgrounded. */
    fun onBackground() {
        brain.setForeground(false)
    }

    /** Debug-only redacted timing hook for the first frame showing the full authenticated remote. */
    fun markFirstReadyFrame(detail: String = "remote") {
        if (BuildConfig.DEBUG && loggedReadyFrame.compareAndSet(false, true)) {
            logTiming("first_ready_frame", monoMs() - foregroundCycleMarkMs, detail)
        }
    }

    /** Debug-only redacted timing hook; never log token, host, MAC or text. */
    fun logTiming(event: String, elapsedMs: Long, detail: String = "") {
        if (!BuildConfig.DEBUG) return
        val sinceLaunch = monoMs() - launchMarkMs
        Log.i(TIMING_TAG, "event=$event since_launch_ms=$sinceLaunch elapsed_ms=$elapsedMs detail=$detail")
    }

    @Volatile private var logging = false

    /** Debug builds only: one logcat line per finished command, for timing on real TVs. */
    private fun logOutcomes() {
        if (logging) return
        logging = true
        brain.tvEventLog = { Log.i(OUTCOME_TAG, "tv event $it") }
        brain.timingLog = { event, elapsedMs, detail -> logTiming(event, elapsedMs, detail) }
        scope.launch {
            brain.outcomes.collect { o ->
                // Typed text can be a password: never log it or its length.
                val input = if (o.source == "text") "<redacted>" else o.input
                Log.i(OUTCOME_TAG, "${o.source} '$input' -> ${o.status.wire} in ${o.elapsedMs} ms" +
                    " via ${o.channel ?: "-"}${o.tier?.let { " ($it)" } ?: ""}: ${o.detail}" +
                    // Text: did the TV report its own keyboard open? network_text reaches only that keyboard.
                    (if (o.source == "text") " [method=${o.data["method"]} ime_open=${o.data["ime_open"]}]" else ""))
                o.steps.forEach { s -> Log.i(OUTCOME_TAG, "  step ${s.n} ${s.tool} -> ${s.status.wire} via ${s.channel ?: "-"}: ${s.detail}") }
            }
        }
        scope.launch {
            brain.state.collect { s ->
                Log.i(OUTCOME_TAG, "state power=${s.power}/${s.powerEvidence} tv=${s.tv} gadget=${s.gadget} " +
                    "vol=${s.volume} muted=${s.muted} app=${s.app} mode=${s.volumeMode}")
            }
        }
    }

    fun update(transform: (AppSettings) -> AppSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        settingsRepo.save(next)
        brain.configure(next.toBrainConfig())
    }

    private companion object {
        const val TAG = "BrainHolder"
        const val OUTCOME_TAG = "RtvOutcome"
        const val TIMING_TAG = "RtvTiming"
        const val LITE_RT_WARMUP_WAIT_MS = 1_500L
        const val LITE_RT_WARMUP_DELAY_MS = 250L
    }
}
