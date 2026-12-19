package io.github.jackwener.dsh.feature.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log

/**
 * Continuous call recognition through the phone's system speech engine.
 *
 * Diagnostic route for Xiaomi: bind com.xiaomi.mibrain.speech/.asr.AsrService
 * directly instead of accepting whatever default/on-device recognizer Android
 * picks. SpeechRecognizer is one utterance per session, so this class owns
 * the restart loop (final/error -> short delay -> listen again) and logs the
 * component, partial/final text, error code and elapsed time for every round.
 * It never writes a permanent "system failed" flag: a fatal refusal walks to
 * the next candidate, and the caller falls back to offline for this call only.
 */
class SystemVoice(private val context: Context) {
    interface Callbacks {
        fun onReady(component: ComponentName)
        fun onLevel(level: Float)
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onUnheard()
        fun onFatal(component: ComponentName?, error: Int)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var callbacks: Callbacks? = null
    private var candidates: List<ComponentName> = emptyList()
    private var candidateIndex = 0
    private var generation = 0
    private var round = 0
    private var roundStartedAt = 0L
    private var speechBegan = false
    private var heardPartial = ""
    private var lockedComponent: ComponentName? = null
    private var consecutiveFatal = 0
    @Volatile var running = false
        private set
    val component: ComponentName? get() = lockedComponent ?: candidates.getOrNull(candidateIndex)

    fun start(callbacks: Callbacks) {
        check(Looper.myLooper() == Looper.getMainLooper()) { "SpeechRecognizer must start on main" }
        stop()
        this.callbacks = callbacks
        running = true
        generation++
        candidates = discoverCandidates()
        candidateIndex = 0
        lockedComponent = null
        consecutiveFatal = 0
        Log.i(TAG, "start available=${SpeechRecognizer.isRecognitionAvailable(context)} " +
            "candidates=${candidates.joinToString { it.flattenToShortString() }}")
        if (candidates.isEmpty()) {
            running = false
            callbacks.onFatal(null, SpeechRecognizer.ERROR_CLIENT)
            return
        }
        listen(generation, delayMs = 0)
    }

    fun stop() {
        generation++
        running = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.let { r -> runCatching { r.cancel() }; runCatching { r.destroy() } }
        recognizer = null
        callbacks = null
    }

    private fun discoverCandidates(): List<ComponentName> {
        val pm = context.packageManager
        val queried = runCatching {
            pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
        }.getOrDefault(emptyList())
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
            .distinct().filter { it.packageName != context.packageName }
        val default = runCatching {
            Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
        }.getOrNull()?.let(ComponentName::unflattenFromString)
        Log.i(TAG, "discover default=${default?.flattenToShortString()} " +
            "queried=${queried.joinToString { it.flattenToShortString() }} " +
            "xiaomiPresent=${XIAOMI in queried}")
        // Exact Xiaomi first even when queryIntentServices hides it (package
        // visibility / OEM filtering): binding it is the diagnostic question.
        return (listOf(XIAOMI) + listOfNotNull(default) + queried)
            .filter { it.packageName != context.packageName }.distinct()
    }

    private fun listen(gen: Int, delayMs: Long) {
        if (!running || gen != generation) return
        handler.postDelayed({
            if (!running || gen != generation) return@postDelayed
            val component = lockedComponent ?: candidates.getOrNull(candidateIndex)
            if (component == null) {
                running = false
                callbacks?.onFatal(null, SpeechRecognizer.ERROR_CLIENT)
                return@postDelayed
            }
            recognizer?.let { r -> runCatching { r.destroy() } }
            val r = runCatching { SpeechRecognizer.createSpeechRecognizer(context, component) }
                .getOrElse { e ->
                    Log.e(TAG, "create failed component=${component.flattenToShortString()}", e)
                    advanceOrFatal(gen, component, SpeechRecognizer.ERROR_CLIENT)
                    return@postDelayed
                }
            recognizer = r
            round++
            roundStartedAt = SystemClock.elapsedRealtime()
            speechBegan = false
            heardPartial = ""
            r.setRecognitionListener(Listener(gen, r, component))
            Log.i(TAG, "listen round=$round component=${component.flattenToShortString()}")
            runCatching { r.startListening(recognizeIntent()) }.onFailure { e ->
                Log.e(TAG, "startListening failed round=$round component=${component.flattenToShortString()}", e)
                advanceOrFatal(gen, component, SpeechRecognizer.ERROR_CLIENT)
            }
        }, delayMs)
    }

    private fun recognizeIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
        .putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, true)
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
        .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)

    private fun elapsed() = SystemClock.elapsedRealtime() - roundStartedAt

    private fun restart(gen: Int, delayMs: Long) {
        if (!running || gen != generation) return
        recognizer?.let { r -> runCatching { r.cancel() }; runCatching { r.destroy() } }
        recognizer = null
        listen(gen, delayMs)
    }

    private fun advanceOrFatal(gen: Int, component: ComponentName, error: Int) {
        if (!running || gen != generation) return
        // A component that already produced speech is the right engine; a
        // transient fatal there retries it instead of wandering to Google.
        if (lockedComponent == component && ++consecutiveFatal < 3) {
            Log.w(TAG, "retry locked component=${component.flattenToShortString()} error=$error count=$consecutiveFatal")
            restart(gen, 800)
            return
        }
        if (lockedComponent == null && candidateIndex + 1 < candidates.size) {
            candidateIndex++
            Log.w(TAG, "advance component=${component.flattenToShortString()} error=$error " +
                "next=${candidates[candidateIndex].flattenToShortString()}")
            restart(gen, 300)
            return
        }
        running = false
        Log.e(TAG, "fatal component=${component.flattenToShortString()} error=$error ${errorName(error)}")
        callbacks?.onFatal(component, error)
    }

    private inner class Listener(
        private val gen: Int,
        private val r: SpeechRecognizer,
        private val component: ComponentName,
    ) : RecognitionListener {
        private val current get() = running && gen == generation && recognizer === r
        override fun onReadyForSpeech(params: Bundle?) {
            if (!current) return
            Log.i(TAG, "ready round=$round component=${component.flattenToShortString()} elapsed=${elapsed()}ms")
            callbacks?.onReady(component)
        }
        override fun onBeginningOfSpeech() {
            if (!current) return
            speechBegan = true
            Log.i(TAG, "begin round=$round elapsed=${elapsed()}ms")
        }
        override fun onRmsChanged(rmsdB: Float) {
            if (current) callbacks?.onLevel(((rmsdB + 2f) / 10f).coerceIn(0f, 1f))
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            if (current) Log.i(TAG, "end round=$round elapsed=${elapsed()}ms partial=$heardPartial")
        }
        override fun onEvent(eventType: Int, params: Bundle?) {
            if (current) Log.i(TAG, "event round=$round type=$eventType elapsed=${elapsed()}ms")
        }
        override fun onPartialResults(partialResults: Bundle?) {
            if (!current) return
            val all = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val text = all.firstOrNull().orEmpty()
            if (text.isBlank() || text == heardPartial) return
            heardPartial = text
            speechBegan = true
            lockedComponent = component
            consecutiveFatal = 0
            Log.i(TAG, "partial round=$round elapsed=${elapsed()}ms text=$text alternatives=$all")
            callbacks?.onPartial(text)
        }
        override fun onResults(results: Bundle?) {
            if (!current) return
            val all = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val text = all.firstOrNull().orEmpty()
            Log.i(TAG, "final round=$round component=${component.flattenToShortString()} " +
                "elapsed=${elapsed()}ms text=$text alternatives=$all")
            if (text.isNotBlank()) {
                lockedComponent = component
                consecutiveFatal = 0
                callbacks?.onFinal(text)
            } else if (speechBegan) {
                callbacks?.onUnheard()
            }
            restart(gen, RESTART_AFTER_FINAL_MS)
        }
        override fun onError(error: Int) {
            if (!current) return
            Log.w(TAG, "error round=$round component=${component.flattenToShortString()} " +
                "code=$error ${errorName(error)} elapsed=${elapsed()}ms began=$speechBegan partial=$heardPartial")
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // A partial with no final still counts: deliver it rather
                    // than dropping the tail of the command.
                    if (heardPartial.isNotBlank()) {
                        lockedComponent = component
                        callbacks?.onFinal(heardPartial)
                    } else if (speechBegan) {
                        callbacks?.onUnheard()
                    }
                    restart(gen, RESTART_AFTER_ERROR_MS)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> restart(gen, 800)
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
                    restart(gen, 1_500)
                else -> advanceOrFatal(gen, component, error)
            }
        }
    }

    companion object {
        private const val TAG = "VoiceSystemAsr"
        private const val RESTART_AFTER_FINAL_MS = 180L
        private const val RESTART_AFTER_ERROR_MS = 250L
        val XIAOMI = ComponentName("com.xiaomi.mibrain.speech", "com.xiaomi.mibrain.speech.asr.AsrService")

        fun errorName(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "NETWORK_TIMEOUT"
            SpeechRecognizer.ERROR_NETWORK -> "NETWORK"
            SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
            SpeechRecognizer.ERROR_SERVER -> "SERVER"
            SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
            SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RECOGNIZER_BUSY"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "INSUFFICIENT_PERMISSIONS"
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "TOO_MANY_REQUESTS"
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "SERVER_DISCONNECTED"
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "LANGUAGE_NOT_SUPPORTED"
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "LANGUAGE_UNAVAILABLE"
            SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "CANNOT_CHECK_SUPPORT"
            SpeechRecognizer.ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS -> "CANNOT_LISTEN_TO_DOWNLOAD_EVENTS"
            else -> "UNKNOWN"
        }
    }
}
