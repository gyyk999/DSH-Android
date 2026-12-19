package io.github.jackwener.dsh.feature.voice

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.jackwener.dsh.feature.conversation.ComposerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Speech → composer text: the system recognizer streams partial results into the draft, and the
 * final text is sent after a short countdown ([VoiceMachine]) unless the user edits or cancels.
 *
 * Recognizer choice: the on-device one (API 31+) when the system has it, else recognition
 * services other than DSH's own stub, else offline sherpa-onnx in-app. Never the
 * RECOGNIZE_SPEECH activity — its grey system listening box is not our UI.
 */
@Stable
class VoiceInput internal constructor(private val context: Context, private val composer: ComposerState, private val scope: CoroutineScope) {
    private val machine = VoiceMachine()
    var state: VoiceState by mutableStateOf(VoiceState.Idle)
        private set
    val active get() = state is VoiceState.Listening || state is VoiceState.Countdown

    internal var onSend: () -> Unit = {}
    internal var requestPermission: () -> Unit = {}
    /** Download/setup status shown in the strip while the offline model prepares. */
    var statusText: String? by mutableStateOf(null)
        private set
    private var offline: OfflineVoice.Session? = null
    private var offlineJob: Job? = null

    init {
        // Diagnostic: clear the old permanent system_failed ban. A system
        // engine refusal now falls back for that attempt only, never forever.
        context.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().remove("system_failed").apply()
    }

    private var recognizer: SpeechRecognizer? = null
    private var onDevice = false
    private var draft = ""
    private var timer: Job? = null

    fun toggle() = if (state is VoiceState.Listening) stop() else start()

    fun start() {
        cancel()
        draft = composer.text
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { requestPermission(); return }
        // System recognizers first (in-app, no UI of their own); once they have
        // all refused on this device (Xiaomi), go straight to offline sherpa
        // instead of re-walking the chain. Never the RECOGNIZE_SPEECH activity:
        // its grey system "正在倾听" box is not our UI.
        context.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().remove("system_failed").apply()
        val services = serviceRecognizers()
        Log.i("VoiceSystemAsr", "composer services=" +
            services.joinToString { it.flattenToShortString() })
        if (services.isEmpty()) { dispatch(VoiceEvent.Start); startOffline(); return }
        dispatch(VoiceEvent.Start)
        // Xiaomi system engine first (serviceRecognizers ranks it first);
        // on-device recognizer is not preferred over it in this diagnostic.
        listen(onDevice = false, services, 0)
    }

    /** Offline sherpa-onnx in-app recognition; model (~199 MB) downloads once on first use. */
    private fun startOffline() {
        offlineJob = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                if (!OfflineVoice.ready(context)) {
                    statusText = "首次使用：下载离线语音模型（约26MB）…"
                    OfflineVoice.download(context) { f -> statusText = "下载离线语音模型 ${(f * 100).toInt()}%" }
                }
                if (!OfflineVoice.isLoaded()) statusText = "加载离线语音模型…"
                val session = OfflineVoice.create(context)
                offline = session
                statusText = null
                session.run(
                    onReady = { scope.launch { dispatch(VoiceEvent.Ready) } },
                    onLevel = { v -> scope.launch { dispatch(VoiceEvent.Level(v * 10f - 2f)) } },
                    onPartial = { t -> scope.launch { dispatch(VoiceEvent.Partial(t)) } },
                    onFinal = { t -> scope.launch { dispatch(VoiceEvent.Final(t)) } })
            }.onFailure { e ->
                // Keep the concrete reason (which source, HTTP/timeout, how
                // much is already downloaded) in the strip; tapping retries
                // and resumes from the .part files.
                statusText = e.message?.takeIf { it.contains("模型") }
                scope.launch { if (state is VoiceState.Listening) dispatch(VoiceEvent.Error(VoiceError.NoRecognizer)) }
            }
            offline?.release(); offline = null
        }
    }

    /** Stops taking audio: the recognizer then delivers the final result (nothing heard yet: just cancels). */
    fun stop() {
        val s = state as? VoiceState.Listening ?: return
        offline?.let { it.stop(); return }
        val r = recognizer
        if (r != null && s.text.isNotEmpty()) r.stopListening() else cancel()
    }

    /** Keeps whatever is in the composer and sends nothing. */
    fun cancel() { offline?.stop(); statusText = null; if (state != VoiceState.Idle) dispatch(VoiceEvent.Cancel) }

    /** The user typed in the composer while we were writing to it. */
    fun onUserEdit() = cancel()

    internal fun onPermission(granted: Boolean) {
        if (granted) start() else { dispatch(VoiceEvent.Start); dispatch(VoiceEvent.Error(VoiceError.Permission)) }
    }

    internal fun release() { cancel(); destroyRecognizer() }

    private fun listen(onDevice: Boolean, services: List<ComponentName>, index: Int) {
        destroyRecognizer()
        this.onDevice = onDevice
        val service = services.getOrNull(index)
        val r = runCatching {
            if (onDevice && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else SpeechRecognizer.createSpeechRecognizer(context, service)
        }.getOrNull() ?: return fallback(services, index, SpeechRecognizer.ERROR_CLIENT)
        recognizer = r
        r.setRecognitionListener(Listener(r, services, index))
        runCatching { r.startListening(recognizeIntent()) }.onFailure { dispatch(VoiceEvent.Error(VoiceError.Other)) }
    }

    private inner class Listener(private val r: SpeechRecognizer, private val services: List<ComponentName>, private val index: Int) : RecognitionListener {
        private val current get() = recognizer === r
        override fun onReadyForSpeech(params: Bundle?) { if (current) dispatch(VoiceEvent.Ready) }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) { if (current) dispatch(VoiceEvent.Level(rmsdB)) }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onPartialResults(partialResults: Bundle?) { if (current) dispatch(VoiceEvent.Partial(best(partialResults))) }
        override fun onResults(results: Bundle?) { if (current) dispatch(VoiceEvent.Final(best(results))) }
        override fun onError(error: Int) {
            if (!current) return
            val heard = (state as? VoiceState.Listening)?.text.orEmpty()
            // Nothing heard yet and the recognizer itself refused (its own
            // permission/audio/client failure, common with OEM services even
            // when RECORD_AUDIO is granted to us): walk the fallback chain
            // instead of blaming the microphone permission.
            if (heard.isEmpty() && error in FALLBACK_ERRORS) return fallback(services, index, error)
            if (onDevice && heard.isEmpty() && services.isNotEmpty()) return listen(onDevice = false, services, 0)
            dispatch(VoiceEvent.Error(VoiceMachine.errorOf(error)))
        }
    }

    /** Next recognizer in line, then offline sherpa (never the system activity box). */
    private fun fallback(services: List<ComponentName>, index: Int, error: Int) {
        if (onDevice && services.isNotEmpty()) return listen(onDevice = false, services, 0)
        if (index + 1 < services.size) return listen(onDevice = false, services, index + 1)
        destroyRecognizer()
        // Our own permission really is missing: ask again rather than erroring.
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            cancel(); requestPermission(); return
        }
        // Every system recognizer refused this attempt: offline sherpa for
        // now, but no permanent ban -- next tap retries the system engine.
        Log.w("VoiceSystemAsr", "composer all system recognizers refused error=$error, offline this attempt")
        startOffline()
    }

    private fun best(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

    private fun dispatch(e: VoiceEvent) {
        val effect = machine.on(e)
        state = machine.state
        when (val s = state) {
            is VoiceState.Listening -> if (s.text.isNotEmpty()) composer.text = VoiceMachine.join(draft, s.text)
            is VoiceState.Countdown -> if (e !is VoiceEvent.Tick) { composer.text = VoiceMachine.join(draft, s.text); runTimer() }
            is VoiceState.Failed -> if (e !is VoiceEvent.Tick) runTimer()
            VoiceState.Idle -> {}
        }
        when (effect) {
            is VoiceEffect.Send -> onSend()
            VoiceEffect.Release -> destroyRecognizer()
            null -> {}
        }
        if (!active && state !is VoiceState.Failed) { timer?.cancel(); timer = null }
    }

    /** Countdown ticks, or clearing an error after a few seconds. */
    private fun runTimer() {
        timer?.cancel()
        timer = scope.launch {
            if (state is VoiceState.Failed) { delay(if (statusText != null) 30_000L else ERROR_SHOWN_MS); if (state is VoiceState.Failed) { machine.on(VoiceEvent.Cancel); state = machine.state; statusText = null }; return@launch }
            var last = SystemClock.uptimeMillis()
            while (state is VoiceState.Countdown) {
                delay(TICK_MS)
                val now = SystemClock.uptimeMillis()
                dispatch(VoiceEvent.Tick(now - last))
                last = now
            }
        }
    }

    private fun destroyRecognizer() {
        val r = recognizer ?: return
        recognizer = null
        runCatching { r.cancel(); r.destroy() }
    }

    private fun recognizeIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)

    /** Recognition services in try-order: system default (unless our own stub), known good ones, then the rest. */
    private fun serviceRecognizers(): List<ComponentName> {
        val pm = context.packageManager
        val all = runCatching { pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0) }.getOrDefault(emptyList())
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }.distinct().filter { it.packageName != context.packageName }
        val default = runCatching { Settings.Secure.getString(context.contentResolver, "voice_recognition_service") }.getOrNull()
            ?.let(ComponentName::unflattenFromString)
        val ranked = listOf(SystemVoice.XIAOMI) +
            listOfNotNull(all.firstOrNull { it == default }) +
            PREFERRED.flatMap { p -> all.filter { it.packageName == p } }
        return (ranked + all).distinct()
    }

    companion object {
        private const val TICK_MS = 50L
        private const val ERROR_SHOWN_MS = 4000L
        private val FALLBACK_ERRORS = setOf(
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, SpeechRecognizer.ERROR_AUDIO,
            SpeechRecognizer.ERROR_CLIENT, SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        private val PREFERRED = listOf("com.google.android.googlequicksearchbox", "com.google.android.tts", "com.google.android.as")
    }
}

/** A [VoiceInput] writing into [composer]; [onSend] sends the composer as the Send button would. */
@Composable
fun rememberVoiceInput(composer: ComposerState, onSend: () -> Unit): VoiceInput {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val voice = remember(composer) { VoiceInput(context, composer, scope) }
    val send by rememberUpdatedState(onSend)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { voice.onPermission(it) }
    voice.onSend = { send() }
    voice.requestPermission = { permission.launch(Manifest.permission.RECORD_AUDIO) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(voice, lifecycle) {
        // Leaving the screen stops listening and any pending auto-send; the text stays in the draft.
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) voice.cancel() }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs); voice.release() }
    }
    return voice
}
