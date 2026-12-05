package app.remotetv.android.ai

import android.content.Context
import app.remotetv.android.BuildConfig
import app.remotetv.android.brain.AppSettings
import app.remotetv.shared.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Chain step 2 needs a model file (1-2 GB). It is downloaded only on first use and only after
 * explicit consent (addendum 3). Resumable (HTTP Range) into app-private storage; never backed up.
 * An optional Hugging Face token (stored encrypted) allows gated models such as Gemma.
 */
class ModelDownloader(
    private val context: Context,
    private val scope: CoroutineScope,
    private val secrets: KeyValueStore,
    private val settings: () -> AppSettings,
) {
    sealed interface State {
        data object Missing : State
        data class Downloading(val bytes: Long, val total: Long?) : State
        data object Ready : State
        data class Failed(val reason: String) : State
    }

    private val dir = File(context.noBackupFilesDir, "models")
    val modelFile: File get() = File(dir, "fallback.litertlm")
    private val partFile: File get() = File(dir, "fallback.litertlm.part")

    private val _state = MutableStateFlow<State>(if (modelFile.exists()) State.Ready else State.Missing)
    val state: StateFlow<State> = _state
    private var job: Job? = null

    fun url(): String = settings().modelUrl.ifBlank { BuildConfig.DEFAULT_MODEL_URL }

    fun setToken(token: String?) = secrets.put(TOKEN_KEY, token?.trim()?.takeIf { it.isNotEmpty() })

    /** Starts (or resumes) the download. Refuses without consent. */
    fun start(): Boolean {
        if (!settings().modelConsent) {
            _state.value = State.Failed("Download needs your consent first")
            return false
        }
        if (job?.isActive == true) return true
        job = scope.launch(Dispatchers.IO) { runDownload() }
        return true
    }

    fun cancel() {
        job?.cancel()
        _state.value = if (modelFile.exists()) State.Ready else State.Missing
    }

    fun delete() {
        cancel()
        modelFile.delete()
        partFile.delete()
        _state.value = State.Missing
    }

    private suspend fun runDownload() {
        try {
            dir.mkdirs()
            var have = if (partFile.exists()) partFile.length() else 0L
            var conn = open(url(), have)
            if (have > 0 && conn.responseCode != HttpURLConnection.HTTP_PARTIAL) {
                conn.disconnect(); partFile.delete(); have = 0; conn = open(url(), 0)
            }
            if (conn.responseCode !in 200..299) {
                val code = conn.responseCode
                conn.disconnect()
                _state.value = State.Failed(
                    if (code == 401 || code == 403) "The model host refused the download ($code). Gated models need a token."
                    else "Download failed: HTTP $code"
                )
                return
            }
            val len = conn.getHeaderField("Content-Length")?.toLongOrNull()
            val total = len?.let { it + have }
            conn.inputStream.use { input ->
                FileOutputStream(partFile, have > 0).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var last = 0L
                    while (scope.isActive) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        have += n
                        if (have - last > 4 * 1024 * 1024) {
                            last = have
                            _state.value = State.Downloading(have, total)
                        }
                    }
                }
            }
            if (total != null && have < total) {
                _state.value = State.Failed("Download interrupted at ${have / (1024 * 1024)} MB; tap to resume")
                return
            }
            if (!partFile.renameTo(modelFile)) error("could not move the model into place")
            _state.value = State.Ready
        } catch (e: Exception) {
            _state.value = State.Failed("Download failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun open(url: String, from: Long): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "RemoteTV-Android")
        secrets.get(TOKEN_KEY)?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
        return c
    }

    private companion object { const val TOKEN_KEY = "model.download.token" }
}
