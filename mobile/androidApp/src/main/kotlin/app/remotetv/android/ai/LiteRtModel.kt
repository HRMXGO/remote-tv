package app.remotetv.android.ai

import android.content.Context
import android.util.Log
import app.remotetv.shared.LocalModel
import app.remotetv.shared.ModelReply
import app.remotetv.shared.ModelRequest
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Chain step 2: a small open model (default Qwen2.5 1.5B q8; Gemma 3 1B int4 if configured) run
 * by LiteRT-LM on the CPU, for phones without Gemini Nano. The model file is downloaded on first
 * use with consent ([ModelDownloader]). JSON text output, validated by the shared core.
 */
class LiteRtModel(
    private val context: Context,
    private val files: ModelDownloader,
    private val enabled: () -> Boolean,
) : LocalModel {
    override val name: String = "litert-lm"

    private val lock = Mutex()
    private var engine: Engine? = null

    override suspend fun isAvailable(): Boolean = enabled() && files.modelFile.exists()

    /** Loads the engine ahead of the first request (several seconds on mid-range phones). */
    suspend fun warmUpIfReady() {
        if (!isAvailable()) return
        runCatching { lock.withLock { engineLocked() } }.onFailure { Log.w(TAG, "warm-up failed", it) }
    }

    override suspend fun complete(request: ModelRequest): ModelReply = try {
        completeInner(request)
    } catch (t: Throwable) {
        Log.w(TAG, "complete failed: ${t.javaClass.simpleName}: ${t.message}", t)
        throw t
    }

    private suspend fun completeInner(request: ModelRequest): ModelReply = withContext(Dispatchers.Default) {
        lock.withLock {
            val e = engineLocked()
            val config = ConversationConfig(
                systemInstruction = Contents.of(JsonPrompt.system(request)),
                // Greedy, short and no thinking: a plan is ~25-60 tokens (v4 6.10).
                samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 0),
                maxOutputToken = MAX_OUTPUT_TOKENS,
                thinkingConfig = ThinkingConfig(enableThinking = false),
            )
            e.createConversation(config).use { conv ->
                val started = System.nanoTime()
                val reply = withTimeout(request.timeoutMs) {
                    coroutineScope {
                        // The native call ignores coroutine cancellation: stop it explicitly when the
                        // brain gives up (deadline, user cancel), so the CPU is freed at once.
                        var finished = false
                        val stopper = launch {
                            try { awaitCancellation() } finally { if (!finished) runCatching { conv.cancelProcess() } }
                        }
                        try {
                            // "/no_think" turns off Qwen3's thinking preamble; other models ignore it.
                            runInterruptible(Dispatchers.IO) { conv.sendMessage(JsonPrompt.user(request) + "\n/no_think") }
                                .also { finished = true }
                        } finally {
                            stopper.cancel()
                        }
                    }
                }
                val text = reply.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
                Log.i(TAG, "reply in ${(System.nanoTime() - started) / 1_000_000} ms, ${text.length} chars")
                if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "reply text: $text")
                ModelReply(text = text)
            }
        }
    }

    fun close() {
        engine?.close()
        engine = null
    }

    private fun engineLocked(): Engine {
        engine?.let { return it }
        val cfg = EngineConfig(
            modelPath = files.modelFile.absolutePath,
            backend = Backend.CPU(),
            cacheDir = context.cacheDir.absolutePath,
        )
        val t0 = System.nanoTime()
        return Engine(cfg).also {
            it.initialize()
            engine = it
            Log.i(TAG, "engine ready in ${(System.nanoTime() - t0) / 1_000_000} ms")
        }
    }

    private companion object {
        const val TAG = "LiteRtModel"
        const val MAX_OUTPUT_TOKENS = 256
    }
}
