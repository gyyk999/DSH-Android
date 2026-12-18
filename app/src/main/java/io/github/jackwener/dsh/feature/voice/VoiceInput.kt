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
 * Recognizer choice: try, in order, the on-device recognizer (API 31+), the implicit
 * system-default binding (createSpeechRecognizer(context) — the framework resolves
 * Settings.Secure.voice_recognition_service even when queryIntentServices cannot
 * enumerate that component, which is how the pre-chain version worked on Xiaomi),
 * then every enumerated service other than DSH's own stub in the original order
 * (system default, Google, OEM, rest). In-app only: never the RECOGNIZE_SPEECH
 * activity (its system white-box popup is not our UI); exhausted candidates surface
 * a short error in the composer strip and fall back to the keyboard.
 */
@Stable
class VoiceInput internal constructor(private val context: Context, private val composer: ComposerState, private val scope: CoroutineScope) {
    private val machine = VoiceMachine()
    var state: VoiceState by mutableStateOf(VoiceState.Idle)
        private set
    val active get() = state is VoiceState.Listening || state is VoiceState.Countdown

    /** Download/setup status shown in the strip while the offline model prepares. */
    var statusText: String? by mutableStateOf(null)
        private set
    private var offline: OfflineVoice.Session? = null
    private var offlineJob: Job? = null
    internal var onSend: () -> Unit = {}
    internal var requestPermission: () -> Unit = {}

    private var recognizer: SpeechRecognizer? = null
    /** One recognizer to try: on-device, implicit system default, or an enumerated service. */
    private sealed interface Candidate {
        data object OnDevice : Candidate
        data object SystemDefault : Candidate
        data class Service(val component: ComponentName) : Candidate
    }
    private var candidates: List<Candidate> = emptyList()
    private var candidateIndex = 0
    private var draft = ""
    private var timer: Job? = null

    fun toggle() = if (state is VoiceState.Listening) stop() else start()

    fun start() {
        cancel()
        draft = composer.text
        if (!permissionGranted()) { requestPermission(); return }
        startOffline()
    }

    /** Offline sherpa-onnx first (Xiaomi exposes no system recognizer); system chain only if it fails. */
    private fun startOffline() {
        dispatch(VoiceEvent.Start)
        offlineJob = scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                if (!OfflineVoice.ready(context)) {
                    statusText = "首次使用：下载离线语音模型…"
                    OfflineVoice.download(context) { f -> statusText = "下载离线语音模型 ${(f * 100).toInt()}%" }
                }
                statusText = "加载离线语音模型…"
                val session = OfflineVoice.create(context)
                offline = session
                statusText = null
                session.run(
                    onReady = { scope.launch { dispatch(VoiceEvent.Ready) } },
                    onLevel = { v -> scope.launch { dispatch(VoiceEvent.Level(v * 10f - 2f)) } },
                    onPartial = { t -> scope.launch { dispatch(VoiceEvent.Partial(t)) } },
                    onFinal = { t -> scope.launch { dispatch(VoiceEvent.Final(t)) } })
            }.onFailure {
                statusText = null
                if (state is VoiceState.Listening && (state as VoiceState.Listening).text.isEmpty()) startSystem()
            }
            offline?.release(); offline = null
        }
    }

    private fun startSystem() {
        val services = serviceRecognizers()
        val canOnDevice = Build.VERSION.SDK_INT >= 31 && runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
        // Implicit default binding counts as a candidate unless the default is
        // our own stub (DSH set as default assistant) or nothing is set.
        val default = runCatching { Settings.Secure.getString(context.contentResolver, "voice_recognition_service") }.getOrNull()
            ?.let(ComponentName::unflattenFromString)
        val canDefault = default != null && default.packageName != context.packageName
        if (!canOnDevice && !canDefault && services.isEmpty()) {
            dispatch(VoiceEvent.Start); dispatch(VoiceEvent.Error(VoiceError.NoRecognizer))
            return
        }
        if (!permissionGranted()) { requestPermission(); return }
        candidates = (if (canOnDevice) listOf(Candidate.OnDevice) else emptyList()) +
            (if (canDefault) listOf(Candidate.SystemDefault) else emptyList()) +
            services.map { Candidate.Service(it) }
        candidateIndex = 0
        dispatch(VoiceEvent.Start)
        listen(candidates[0])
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
        if (granted || permissionGranted()) start() else { dispatch(VoiceEvent.Start); dispatch(VoiceEvent.Error(VoiceError.Permission)) }
    }

    /** Back in the foreground (e.g. from system settings): a permission failure must not outlive the grant. */
    internal fun onResume() { if (state == VoiceState.Failed(VoiceError.Permission) && permissionGranted()) cancel() }

    private fun permissionGranted() = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    internal fun release() { cancel(); destroyRecognizer() }

    /** A recognizer that cannot even be created falls through to the next candidate. */
    private fun listen(candidate: Candidate) {
        destroyRecognizer()
        val r = runCatching {
            when (candidate) {
                Candidate.OnDevice -> SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                Candidate.SystemDefault -> SpeechRecognizer.createSpeechRecognizer(context)
                is Candidate.Service -> SpeechRecognizer.createSpeechRecognizer(context, candidate.component)
            }
        }.getOrNull() ?: return advanceOrFail(SpeechRecognizer.ERROR_CLIENT)
        recognizer = r
        r.setRecognitionListener(Listener(r))
        runCatching { r.startListening(recognizeIntent()) }.onFailure { advanceOrFail(SpeechRecognizer.ERROR_CLIENT) }
    }

    /** Next untried recognizer; exhausted, surface [error] in the composer strip. */
    private fun advanceOrFail(error: Int) {
        candidateIndex++
        val next = candidates.getOrNull(candidateIndex)
        if (next != null) return listen(next)
        destroyRecognizer()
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

    /** Every recognition service but our own stub, original order: system default, Google, OEM (Xiaomi/MIUI), the rest. */
    private fun serviceRecognizers(): List<ComponentName> {
        val pm = context.packageManager
        val all = runCatching { pm.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0) }.getOrDefault(emptyList())
            .map { ComponentName(it.serviceInfo.packageName, it.serviceInfo.name) }
            .filter { it.packageName != context.packageName }.distinct()
        val default = runCatching { Settings.Secure.getString(context.contentResolver, "voice_recognition_service") }.getOrNull()
            ?.let(ComponentName::unflattenFromString)
        fun rank(c: ComponentName) = when {
            c == default -> 0
            c.packageName in PREFERRED -> 1
            OEM_PREFIXES.any { c.packageName.startsWith(it) } -> 2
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
    voice.onSend = { send() }
    voice.requestPermission = { permission.launch(Manifest.permission.RECORD_AUDIO) }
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
