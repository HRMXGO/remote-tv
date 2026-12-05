package app.remotetv.android.brain

import android.content.Context
import android.util.Log
import app.remotetv.android.BuildConfig
import app.remotetv.android.ai.GeminiNanoModel
import app.remotetv.android.ai.LiteRtModel
import app.remotetv.android.ai.ModelDownloader
import app.remotetv.shared.LocalModel
import app.remotetv.shared.RemoteBrain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns the single [RemoteBrain] of this phone (addendum 1: the phone is the brain) and the
 * per-platform pieces it needs: secure storage and the LocalModel chain
 * (Gemini Nano -> LiteRT-LM -> none, Tier 1 always runs first inside the brain).
 */
class BrainHolder(context: Context) {
    private val app = context.applicationContext
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val settingsRepo = SettingsRepo(app)
    val store = KeystoreStore(app)

    private val _settings = MutableStateFlow(settingsRepo.load())
    val settings: StateFlow<AppSettings> = _settings

    val downloader = ModelDownloader(app, scope, store) { _settings.value }
    val gemini = GeminiNanoModel { _settings.value.useGeminiNano }
    val liteRt = LiteRtModel(app, downloader) { _settings.value.useLiteRt }
    val models: List<LocalModel> = listOf(gemini, liteRt)

    val brain: RemoteBrain = RemoteBrain(_settings.value.toBrainConfig(), store, models)

    private val startLock = Mutex()
    @Volatile private var started = false

    /** Idempotent. Connects the TV (may raise the Allow prompt) and the gadget in the background. */
    suspend fun ensureStarted() {
        if (started) return
        startLock.withLock {
            if (started) return
            try {
                brain.start()
                started = true
            } catch (e: Exception) {
                Log.w(TAG, "brain start failed", e)
            }
        }
    }

    fun startInBackground() {
        if (BuildConfig.DEBUG) logOutcomes()
        scope.launch {
            ensureStarted()
            liteRt.warmUpIfReady()
        }
    }

    @Volatile private var logging = false

    /** Debug builds only: one logcat line per finished command, for timing on real TVs. */
    private fun logOutcomes() {
        if (logging) return
        logging = true
        brain.tvEventLog = { Log.i(OUTCOME_TAG, "tv event $it") }
        scope.launch {
            brain.outcomes.collect { o ->
                // Typed text can be a password: never log it.
                val input = if (o.source == "text") "<${o.input.length} chars>" else o.input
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
    }
}
