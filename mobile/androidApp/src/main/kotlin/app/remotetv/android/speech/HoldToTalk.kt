package app.remotetv.android.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Hold-to-talk with the on-device SpeechRecognizer (Android 12+, v4 6.4 / addendum 3).
 * Partial transcripts stream into [state] while the control is held; on release the final text
 * is delivered once to the callback given to [release]. Must be used from the main thread.
 *
 * Privacy: only the on-device recognizer is used unless the user turned on
 * "Allow network speech recognition" in Settings.
 */
class HoldToTalk(private val context: Context, private val allowNetwork: () -> Boolean) {
    data class State(
        val listening: Boolean = false,
        val partial: String = "",
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private var recognizer: SpeechRecognizer? = null
    private var onFinal: ((String) -> Unit)? = null
    private var released = false
    private var lastPartial = ""
    private var lastIntent: Intent? = null

    fun onDeviceAvailable(): Boolean = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    fun available(): Boolean =
        onDeviceAvailable() || (allowNetwork() && SpeechRecognizer.isRecognitionAvailable(context))

    fun engineLabel(): String = when {
        onDeviceAvailable() -> "on-device"
        allowNetwork() && SpeechRecognizer.isRecognitionAvailable(context) -> "network"
        else -> "none"
    }

    fun start() {
        cancel()
        if (!available()) {
            _state.value = State(error = "On-device speech recognition is not available on this phone")
            return
        }
        released = false
        lastPartial = ""
        val r = if (onDeviceAvailable()) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        else SpeechRecognizer.createSpeechRecognizer(context)
        r.setRecognitionListener(listener)
        recognizer = r
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        }
        lastIntent = intent
        _state.value = State(listening = true)
        r.startListening(intent)
    }

    /** Finger lifted: stop capture; [deliver] gets the final transcript (or the last partial). */
    fun release(deliver: (String) -> Unit) {
        onFinal = deliver
        released = true
        val r = recognizer
        if (r != null) r.stopListening()
        else if (_state.value.error == null) finish(lastPartial)  // keep an error visible
    }

    fun cancel() {
        onFinal = null
        recognizer?.cancel()
        recognizer?.destroy()
        recognizer = null
        _state.value = _state.value.copy(listening = false)
    }

    private fun finish(text: String) {
        val cb = onFinal
        onFinal = null
        recognizer?.destroy()
        recognizer = null
        _state.value = State(listening = false, partial = text)
        if (cb != null && text.isNotBlank()) cb(text.trim())
    }

    /** Android 13+: ask the system to fetch the on-device language pack (user-visible, system-managed). */
    private fun requestModelDownload(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return false
        val r = recognizer ?: return false
        val i = lastIntent ?: return false
        return runCatching { r.triggerModelDownload(i); true }.getOrDefault(false)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            if (t.isNotBlank()) {
                lastPartial = t
                _state.value = _state.value.copy(partial = t)
            }
        }

        override fun onResults(results: Bundle?) {
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (released) finish(t ?: lastPartial)
            else { lastPartial = t ?: lastPartial; _state.value = _state.value.copy(partial = lastPartial) }
        }

        override fun onError(error: Int) {
            if (released && lastPartial.isNotBlank()) { finish(lastPartial); return }
            val msg = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that"
                // No speech at all: often a muted or missing microphone (an emulator without -allow-host-audio).
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn't hear anything. Check the microphone and speak while you hold the button."
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is needed"
                SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                    if (requestModelDownload()) "Downloading the on-device speech model; try again in a minute"
                    else "The on-device speech model for this language is not installed"
                else -> "Speech error $error"
            }
            onFinal = null
            recognizer?.destroy()
            recognizer = null
            _state.value = State(listening = false, error = msg)
        }
    }
}
