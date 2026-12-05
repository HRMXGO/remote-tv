package app.remotetv.android.ai

import android.util.Log
import app.remotetv.shared.LocalModel
import app.remotetv.shared.ModelReply
import app.remotetv.shared.ModelRequest
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeout

/**
 * Chain step 1: Gemini Nano through the ML Kit GenAI Prompt API (AICore), on supported devices
 * (Pixel 9+, recent Galaxy S, ...). Answers in JSON text (addendum 3: "JSON output constrained by
 * our schema, then validate"). Greedy decoding so the same request gives the same plan.
 *
 * Unverified on hardware (no device tonight): see REPORT_android.md.
 */
class GeminiNanoModel(private val enabled: () -> Boolean) : LocalModel {
    override val name: String = "gemini-nano"

    private val client: GenerativeModel by lazy { Generation.getClient() }

    /** "available" | "downloadable" | "downloading" | "unavailable" | "disabled" | "error: ..." */
    suspend fun status(): String {
        if (!enabled()) return "disabled"
        return try {
            when (client.checkStatus()) {
                FeatureStatus.AVAILABLE -> "available"
                FeatureStatus.DOWNLOADABLE -> "downloadable"
                FeatureStatus.DOWNLOADING -> "downloading"
                else -> "unavailable"
            }
        } catch (e: Exception) {
            "error: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** Asks AICore to fetch Nano (system-managed; the phone decides when). Emits status lines. */
    fun download(): Flow<String> = client.download().map { s ->
        when (s) {
            is DownloadStatus.DownloadStarted -> "Download started"
            is DownloadStatus.DownloadProgress -> "Downloaded ${s.totalBytesDownloaded / (1024 * 1024)} MB"
            is DownloadStatus.DownloadCompleted -> "Gemini Nano is ready"
            is DownloadStatus.DownloadFailed -> "Download failed: ${s.e.message}"
            else -> s.toString()
        }
    }

    override suspend fun isAvailable(): Boolean = status() == "available"

    override suspend fun complete(request: ModelRequest): ModelReply = try {
        completeInner(request)
    } catch (t: Throwable) {
        Log.w("GeminiNano", "complete failed: ${t.javaClass.simpleName}: ${t.message}")
        throw t
    }

    private suspend fun completeInner(request: ModelRequest): ModelReply = withTimeout(request.timeoutMs) {
        val started = System.nanoTime()
        val sysOk = runCatching { client.isSystemPromptAvailable() }.getOrDefault(false)
        val req = if (sysOk) {
            generateContentRequest(SystemInstruction(JsonPrompt.system(request)), TextPart(JsonPrompt.user(request))) {
                temperature = 0f
                topK = 1
                maxOutputTokens = 256
            }
        } else {
            generateContentRequest(TextPart(JsonPrompt.combined(request))) {
                temperature = 0f
                topK = 1
                maxOutputTokens = 256
            }
        }
        val resp = client.generateContent(req)
        val text = resp.candidates.firstOrNull()?.text.orEmpty()
        Log.i("GeminiNano", "reply in ${(System.nanoTime() - started) / 1_000_000} ms, ${text.length} chars")
        ModelReply(text = text)
    }
}
