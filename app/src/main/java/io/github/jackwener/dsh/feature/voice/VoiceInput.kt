package io.github.jackwener.dsh.feature.voice

import android.Manifest
import android.app.Activity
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
 * Recognizer choice: try, in order, the on-device recognizer (API 31+), then every
 * recognition service other than DSH's own stub (system default first, then the OEM's —
 * Xiaomi/MIUI — then Google, then the rest; when DSH is the default assistant, the system
 * default recognizer *is* that stub), then the RECOGNIZE_SPEECH activity of some app, else
 * the keyboard. OEM services routinely refuse (error 9) for apps they don't know, so one
 * refusal must not end the attempt while another recognizer remains untried.
 */
@Stable
class VoiceInput internal constructor(private val context: Context, private val composer: ComposerState, private val scope: CoroutineScope) {
    private val machine = VoiceMachine()
    var state: VoiceState by mutableStateOf(VoiceState.Idle)
        private set
    val active get() = state is VoiceState.Listening || state is VoiceState.Countdown

    internal var onSend: () -> Unit = {}
    internal var requestPermission: () -> Unit = {}
    internal var launchActivity: (Intent) -> Boolean = { false }

    private var recognizer: SpeechRecognizer? = null
    /** Untried recognizers this attempt, in order: null = on-device, else the service component. */
    private var candidates: List<ComponentName?> = emptyList()
    private var candidateIndex = 0
    private var draft = ""
    private var timer: Job? = null

    fun toggle() = if (state is VoiceState.Listening) stop() else start()

    fun start() {
        cancel()
        draft = composer.text
        val services = serviceRecognizers()
        val canOnDevice = Build.VERSION.SDK_INT >= 31 && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
        if (!canOnDevice && services.isEmpty()) {
            // No in-app recognizer: a recognizer activity needs no microphone permission of ours.
            if (launchActivity(recognizeIntent())) dispatch(VoiceEvent.Start) else dispatch(VoiceEvent.Start).also { dispatch(VoiceEvent.Error(VoiceError.NoRecognizer)) }
            return
        }
        if (!permissionGranted()) { requestPermission(); return }
        candidates = (if (canOnDevice) listOf(null) else emptyList()) + services
        candidateIndex = 0
        dispatch(VoiceEvent.Start)
        listen(candidates[0])
    }

    /** Stops taking audio: the recognizer then delivers the final result (nothing heard yet: just cancels). */
    fun stop() {
        val s = state as? VoiceState.Listening ?: return
        val r = recognizer
        if (r != null && s.text.isNotEmpty()) r.stopListening() else cancel()
    }

    /** Keeps whatever is in the composer and sends nothing. */
    fun cancel() { if (state != VoiceState.Idle) dispatch(VoiceEvent.Cancel) }

    /** The user typed in the composer while we were writing to it. */
    fun onUserEdit() = cancel()

    internal fun onPermission(granted: Boolean) {
        if (granted || permissionGranted()) start() else { dispatch(VoiceEvent.Start); dispatch(VoiceEvent.Error(VoiceError.Permission)) }
    }

    /** Back in the foreground (e.g. from system settings): a permission failure must not outlive the grant. */
    internal fun onResume() { if (state == VoiceState.Failed(VoiceError.Permission) && permissionGranted()) cancel() }

    private fun permissionGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    internal fun onActivityResult(resultCode: Int, data: Intent?) {
        val text = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
        // The recognizer activity covering the panel stopped it (and so cancelled): listen again to take the result.
        if (resultCode == Activity.RESULT_OK && text.isNotBlank()) { dispatch(VoiceEvent.Start); dispatch(VoiceEvent.Final(text)) } else cancel()
    }

    internal fun release() { cancel(); destroyRecognizer() }

    /** [service] null = the on-device recognizer. A recognizer that cannot even be created falls through to the next candidate. */
    private fun listen(service: ComponentName?) {
        destroyRecognizer()
        val r = runCatching {
            if (service == null && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else SpeechRecognizer.createSpeechRecognizer(context, service)
        }.getOrNull() ?: return advanceOrFail(SpeechRecognizer.ERROR_CLIENT)
        recognizer = r
        r.setRecognitionListener(Listener(r))
        runCatching { r.startListening(recognizeIntent()) }.onFailure { advanceOrFail(SpeechRecognizer.ERROR_CLIENT) }
    }

    /** Next untried recognizer; exhausted, the RECOGNIZE_SPEECH activity; that too unavailable, surface [error]. */
    private fun advanceOrFail(error: Int) {
        candidateIndex++
        val next = candidates.getOrNull(candidateIndex)
        if (next != null || candidateIndex < candidates.size) return listen(next)
        destroyRecognizer()
        if (launchActivity(recognizeIntent())) return
        dispatch(VoiceEvent.Error(VoiceMachine.errorOf(error, permissionGranted())))
    }

    private inner class Listener(private val r: SpeechRecognizer) : RecognitionListener {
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
            // Nothing heard yet: this recognizer refused/failed — try the next one (OEM
            // services error 9 for unknown apps while another recognizer works fine).
            // Heard text counts as the result instead of retrying over it.
            if (heard.isEmpty() && error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) return advanceOrFail(error)
            dispatch(VoiceEvent.Error(VoiceMachine.errorOf(error, permissionGranted())))
        }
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
            if (state is VoiceState.Failed) { delay(ERROR_SHOWN_MS); if (state is VoiceState.Failed) { machine.on(VoiceEvent.Cancel); state = machine.state }; return@launch }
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
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)

    /** Every recognition service but our own stub, best first: system default, OEM (Xiaomi/MIUI), Google, the rest. */
    private fun serviceRecognizers(): List<ComponentName> {
        val pm = context.packageManager
        val all = runCatching { pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0) }.getOrDefault(emptyList())
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
            .filter { it.packageName != context.packageName }.distinct()
        val default = runCatching { Settings.Secure.getString(context.contentResolver, "voice_recognition_service") }.getOrNull()
            ?.let(ComponentName::unflattenFromString)
        fun rank(c: ComponentName) = when {
            c == default -> 0
            OEM_PREFIXES.any { c.packageName.startsWith(it) } -> 1
            c.packageName in PREFERRED -> 2
            else -> 3
        }
        return all.sortedBy { rank(it) }
    }

    companion object {
        private const val TICK_MS = 50L
        private const val ERROR_SHOWN_MS = 4000L
        private val PREFERRED = listOf("com.google.android.googlequicksearchbox", "com.google.android.tts", "com.google.android.as")
        private val OEM_PREFIXES = listOf("com.miui.", "com.xiaomi.")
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
    val activity = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { voice.onActivityResult(it.resultCode, it.data) }
    voice.onSend = { send() }
    voice.requestPermission = { permission.launch(Manifest.permission.RECORD_AUDIO) }
    voice.launchActivity = { i -> i.resolveActivity(context.packageManager) != null && runCatching { activity.launch(i) }.isSuccess }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(voice, lifecycle) {
        // Leaving the screen stops listening and any pending auto-send (the text stays in the draft);
        // returning clears a permission failure the user may just have fixed in system settings.
        val obs = LifecycleEventObserver { _, e -> when (e) { Lifecycle.Event.ON_STOP -> voice.cancel(); Lifecycle.Event.ON_RESUME -> voice.onResume(); else -> {} } }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs); voice.release() }
    }
    return voice
}
