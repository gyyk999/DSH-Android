package io.github.jackwener.dsh.feature.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.os.Build
import android.graphics.Rect
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import android.util.Log
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.designsystem.BtnVariant
import io.github.jackwener.dsh.core.designsystem.DButton
import io.github.jackwener.dsh.core.designsystem.DIcon
import io.github.jackwener.dsh.core.designsystem.Dsh
import io.github.jackwener.dsh.core.designsystem.DshType
import io.github.jackwener.dsh.core.designsystem.Radius
import io.github.jackwener.dsh.core.designsystem.pressable
import io.github.jackwener.dsh.core.platform.CallIslandGate
import io.github.jackwener.dsh.core.platform.Notifications
import io.github.jackwener.dsh.core.session.SessionLive
import io.github.jackwener.dsh.core.session.VoicePrompt
import io.github.jackwener.dsh.core.session.o
import io.github.jackwener.dsh.core.session.textOf
import io.github.jackwener.dsh.feature.conversation.ConversationController
import io.github.jackwener.dsh.feature.settings.PermissionCatalog
import io.github.jackwener.dsh.service.DshAccessibilityService
import io.github.jackwener.dsh.service.VoiceCallService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * System-voice speaker, tuned: best installed Chinese voice (offline
 * preferred), breath chunks queued with QUEUE_ADD plus silent pause
 * utterances -- never QUEUE_FLUSH per chunk, whose restarts clicked and
 * broke the breath (the static Evan heard). Volume 0.92 avoids clipping.
 * One reply at a time: a new reply or user turn replaces queued speech.
 */
private class Speaker(
    private val context: Context,
    private val scope: CoroutineScope,
    /** Mouth choice from Settings: "edge" (Xiaoxiao) or "system". */
    private val mouth: () -> String,
    /** Edge failure reason, shown to the user; never silently fall back. */
    private val onMouthError: (String) -> Unit,
) {
    private var edgeJob: Job? = null
    private var edgeSession: EdgeTtsSession? = null
    private var edgeSessions: List<EdgeTtsSession> = emptyList()
    private var edgePlayer: Mp3StreamPlayer? = null
    private var lastPrewarmAt = 0L
    /** Warm Edge connection while model thinks (throttled). */
    fun prewarm() { if (mouth() != "edge") return; val now = System.currentTimeMillis(); if (now - lastPrewarmAt < 20_000) return; lastPrewarmAt = now; prewarmEdgeConnection() }
    var speaking by mutableStateOf(false)
        private set
    /** Chunk actually playing now, for echo checks. */
    var currentText: String = ""
        private set
    var chineseMissing by mutableStateOf(false)
        private set
    private var ready = false
    private var generation = 0
    private var seq = 0
    /** Utterance id -> chunk text (pause utterances map to ""). */
    private val queued = mutableMapOf<String, String>()
    private var queuedTextsState: List<String> = emptyList()
    val queuedTexts: List<String> get() = queuedTextsState
    /** Chunks waiting for the engine to come up. */
    private var waiting: List<String> = emptyList()
    /** Echo checks only while actually speaking; after playback, user repetition is user speech. */
    fun echoTexts(): List<String> = if (speaking) queuedTextsState else emptyList()

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        scope.launch {
            if (status != TextToSpeech.SUCCESS) {
                chineseMissing = true; waiting = emptyList(); finishSpeech(); return@launch
            }
            val r = tts.setLanguage(Locale.SIMPLIFIED_CHINESE)
            chineseMissing = r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED
            if (chineseMissing) tts.language = Locale.getDefault()
            runCatching {
                tts.voices?.filter { it.locale.language == "zh" }
                    ?.maxByOrNull { voice ->
                        VoiceCallText.voiceScore(
                            name = voice.name,
                            languageTag = voice.locale.toLanguageTag(),
                            quality = voice.quality,
                            latency = voice.latency,
                            networkRequired = voice.isNetworkConnectionRequired,
                            notInstalled = voice.features?.contains(
                                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED,
                            ) == true,
                        )
                    }?.let { tts.voice = it }
            }
            runCatching {
                // VOICE_COMMUNICATION, not MEDIA: pairs playback with the
                // VOICE_COMMUNICATION mic source so the platform AEC has a
                // reference signal to cancel our own voice with.
                tts.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            }
            ready = true
            if (waiting.isNotEmpty()) { val w = waiting; waiting = emptyList(); enqueue(w) }
        }
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { scope.launch {
                val text = queued[id] ?: return@launch
                if (text.isNotEmpty()) { currentText = text; speaking = true }
            } }
            override fun onDone(id: String?) { scope.launch { onUtteranceDone(id) } }
            @Deprecated("deprecated") override fun onError(id: String?) { scope.launch { onUtteranceDone(id) } }
            override fun onError(id: String?, code: Int) { scope.launch { onUtteranceDone(id) } }
        })
    }

    private fun onUtteranceDone(id: String?) {
        if (id == null || queued.remove(id) == null) return
        if (queued.isEmpty()) finishSpeech()
    }

    private fun finishSpeech() {
        // Hold speaking state briefly between chunks instead of flapping.
        val gen = generation
        scope.launch {
            delay(SPEAKING_HOLD_MS)
            if (gen == generation && queued.isEmpty() && waiting.isEmpty()) {
                speaking = false; currentText = ""; queuedTextsState = emptyList()
            }
        }
    }

    /** Speak one assistant reply exactly as written (no oral summary). */
    fun speakReply(text: String) {
        val spoken = VoiceCallText.spokenReply(text)
        if (spoken.isBlank()) return
        speakChunks(VoiceCallText.speechChunks(spoken))
    }

    /** Speak already-shaped text (announcements, continuation batches). */
    fun speakText(text: String) {
        if (text.isBlank()) return
        speakChunks(VoiceCallText.speechChunks(text))
    }

    /** Short announcement (approval, error): replaces queued speech, never queues behind it. */
    fun announce(text: String) = speakText(text)

    private fun speakChunks(chunks: List<String>) {
        if (chunks.isEmpty()) return
        stop()
        queuedTextsState = chunks
        currentText = chunks.first()
        speaking = true
        if (mouth() != "edge") {
            enqueueOrWait(chunks)
            return
        }
        val gen = generation
        // First sentence synthesises alone so speech starts fast; the rest
        // is ONE whole-paragraph session (Xiaoxiao breaks sentences herself)
        // synthesised concurrently and buffered, then played in order --
        // no per-chunk gaps, no waiting for the whole reply.
        val segments = if (chunks.size > 1) listOf(chunks.first(), chunks.drop(1).joinToString("")) else chunks
        val queues = segments.map { java.util.concurrent.LinkedBlockingQueue<ByteArray?>() }
        val sessions = segments.mapIndexed { i, seg -> EdgeTtsSession(seg, sink = { queues[i].offer(it) }) }
        edgeSessions = sessions; edgeSession = sessions.firstOrNull()
        val player = Mp3StreamPlayer { if (gen == generation) chineseMissing = false }
        edgePlayer = player; player.start()
        edgeJob = scope.launch {
            try {
                val jobs = sessions.mapIndexed { i, session -> async(Dispatchers.IO) {
                    try { session.run {} } finally { queues[i].offer(null) }
                } }
                withContext(Dispatchers.IO) {
                    for (q in queues) {
                        while (true) { val chunk = q.take() ?: break; if (gen == generation) player.offer(chunk) }
                    }
                    player.markFinished(); while (gen == generation && !player.finishAndAwait(35_000)) { /* long original reply: keep speaking state until playback really ends */ }
                }
                jobs.forEach { it.await() }
                if (gen == generation) finishSpeech()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: EdgeTtsException) {
                if (gen == generation) { onMouthError(e.message ?: "Edge 语音失败"); finishSpeech() }
            } catch (t: Throwable) {
                if (gen == generation) { onMouthError("Edge 语音失败：${t.message ?: t.javaClass.simpleName}"); finishSpeech() }
            } finally {
                if (gen == generation) { edgeSession = null; edgeSessions = emptyList(); edgePlayer = null; edgeJob = null }
            }
        }
    }

    private fun enqueueOrWait(chunks: List<String>) {
        if (!ready) {
            waiting = chunks
            val gen = generation
            scope.launch {
                delay(READY_TIMEOUT_MS)
                if (gen == generation && !ready && waiting.isNotEmpty()) {
                    waiting = emptyList(); finishSpeech()
                }
            }
            return
        }
        enqueue(chunks)
    }

    private fun enqueue(chunks: List<String>) {
        // Rate/pitch set once for the whole reply: per-chunk changes on a
        // queued engine are a static/hoarse source.
        tts.setSpeechRate(0.98f); tts.setPitch(1.0f)
        chunks.forEach { chunk ->
            val id = "vc${seq++}"
            queued[id] = chunk
            val params = android.os.Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            if (tts.speak(chunk, TextToSpeech.QUEUE_ADD, params, id) == TextToSpeech.ERROR) {
                queued.remove(id)
            }
        }
        if (queued.isEmpty()) finishSpeech()
    }

    fun stop() {
        generation++
        edgeSession?.stop(); edgeSession = null
        edgeSessions.forEach { it.stop() }; edgeSessions = emptyList()
        edgePlayer?.stop(); edgePlayer = null
        edgeJob?.cancel(); edgeJob = null
        waiting = emptyList(); queued.clear()
        queuedTextsState = emptyList(); currentText = ""; speaking = false
        runCatching { tts.stop() }
    }

    fun shutdown() { stop(); runCatching { tts.shutdown() } }

    private companion object {
        const val READY_TIMEOUT_MS = 3_000L
        const val SPEAKING_HOLD_MS = 700L
    }
}

/**
 * Voice call (Skydive-style): continuous offline listening, every finished
 * sentence goes into the current conversation (steered in while the agent
 * runs, so speaking is also how you redirect it), replies are read aloud,
 * and 停/等一下 stops speech, the run and any queued screen action.
 * Process-wide singleton so the call survives navigation/config changes;
 * the foreground service keeps mic access while other apps are in front.
 */
@Stable
class VoiceCallController private constructor(private val appContext: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    var active by mutableStateOf(false)
        private set
    var minimized by mutableStateOf(false)
    var preparing by mutableStateOf<String?>(null)
        private set
    var note by mutableStateOf<String?>(null)
        private set
    var partial by mutableStateOf("")
        private set
    var lastHeard by mutableStateOf("")
        private set
    var lastReply by mutableStateOf("")
        private set
    var level by mutableFloatStateOf(0f)
        private set
    var sessionId: String? by mutableStateOf(null)
        private set

    private var vm: ConversationController? = null
    private var speaker: Speaker? = null
    val speaking: Boolean get() = speaker?.speaking == true
    val ttsChineseMissing: Boolean get() = speaker?.chineseMissing == true

    private var offlineSession: OfflineVoice.Session? = null
    private var doubaoSession: DoubaoVoice? = null
    private var listenGen = 0
    /** Recognition ear: only "offline" (local model) or "doubao" (cloud),
     *  chosen in Settings, never on the call page. Legacy "system"
     *  (Xiaomi, removed) migrates to Doubao cloud. */
    var engine by mutableStateOf(
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .getString("call_engine", "doubao")
            .takeIf { it == "offline" } ?: "doubao")
        private set
    val engineLabel: String get() =
        if (engine == "doubao") "豆包云端识别" else "本地离线模型"
    /** Mouth: only "edge" (Edge Xiaoxiao) or "system" (system voice),
     *  chosen in Settings. Default Edge, as Evan picked Xiaoxiao natural. */
    var mouth by mutableStateOf(
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .getString("call_mouth", "edge")
            .takeIf { it == "system" } ?: "edge")
        private set
    /** Last Edge failure reason, shown in Settings and on the call. */
    var mouthError by mutableStateOf<String?>(null)
        private set
    fun chooseMouth(value: String) {
        val next = if (value == "system") "system" else "edge"
        if (next == mouth) return
        mouth = next
        mouthError = null
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .edit().putString("call_mouth", mouth).apply()
        speaker?.stop()
    }
    /** One cross-fallback per call segment, so two failing engines
     *  cannot bounce between each other forever. */
    private var fallbackUsed = false
    var doubaoKeyTick by mutableStateOf(0)
        private set
    /** Doubao key in encrypted SecretStore; legacy plaintext prefs value
     *  is migrated on first read and then deleted. */
    fun doubaoKey(): String {
        val store = io.github.jackwener.dsh.core.data.SecretStore(appContext)
        store.read("doubao")?.takeIf { it.isNotBlank() }?.let { return it }
        val legacy = appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .getString("doubao_api_key", "") ?: ""
        if (legacy.isNotBlank()) {
            runCatching { store.write("doubao", legacy) }
            appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
                .edit().remove("doubao_api_key").apply()
        }
        return legacy
    }
    val hasDoubaoKey: Boolean get() {
        doubaoKeyTick
        return doubaoKey().isNotBlank()
    }
    fun setDoubaoKey(key: String) {
        val store = io.github.jackwener.dsh.core.data.SecretStore(appContext)
        if (key.isBlank()) store.clear("doubao") else store.write("doubao", key.trim())
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .edit().remove("doubao_api_key").apply()
        doubaoKeyTick++
        note = if (key.isBlank()) "豆包 API Key 已清除" else "豆包 API Key 已保存"
        if (active && engine == "doubao") { stopListening(); startListening() }
    }
    private var jobs = mutableListOf<Job>()
    private var baselineSeq = Long.MAX_VALUE
    private val seenLocalSeq = mutableSetOf<Long>()
    private var announcedApproval: String? = null
    private val instructedSessions = mutableSetOf<String>()
    private var lastUtteranceAt = 0L
    private var lastUtterance = ""
    private var callStartedAt = 0L
    private var lastLoudAt = 0L
    /** Last utterance the intent gate accepted / last reply heard: the engaged window. */
    private var lastAcceptedAt = 0L
    /** Quick command already fired from a partial; its final must not fire again. */
    // Hard quick-command latch: one spoken command fires exactly once.
    // Re-armed only when its final is consumed or clearly new speech
    // arrives -- never by a timer, so ASR resends cannot replay it and
    // saying it again as a new utterance still works.
    private var quickLatchText = ""
    private var quickLatchSteps = 0
    private var fastPartialAt = 0L
    private var lastReplyAt = 0L
    /** Cancel preemption generation: bumped by 不用了/算了/new basic op.
     *  Queued quick steps and the cancelled turn's late reply check it. */
    private var cancelGen = 0
    private var suppressNextReply = false
    private var lastUnheardAt = 0L
    private var lastStopAt = 0L
    private var savedAudioMode = AudioManager.MODE_NORMAL
    private var savedVoiceVol = -1
    /** Consecutive unheard announcements with no accepted utterance between:
     *  capped, so a misheard echo can never re-trigger the announcement. */
    private var unheardStreak = 0
    /** Displayed call phase (VoiceCallText.stablePhase hysteresis). */
    var phase by mutableStateOf(VoiceCallText.CallPhase.LISTENING)
        private set
    private var phaseSince = 0L
    private var phaseCandidate: VoiceCallText.CallPhase? = null
    private var phaseCandidateTicks = 0
    private fun echoTexts(): List<String> = speaker?.echoTexts().orEmpty()
    private var lastSpeakingAt = 0L
    private var lastEchoTexts: List<String> = emptyList()
    /** Speaking now, or within 1.5 s after: the ASR final of our own
     *  short announcement ("好"/"已打开") lands after playback ends and
     *  must still be judged as echo, not a new command. */
    private fun inEchoTail(): Boolean =
        speaking || (lastSpeakingAt > 0 && System.currentTimeMillis() - lastSpeakingAt < 1_500)
    /** True when [text] is our own TTS heard back. A short stop word the
     *  user shouts over the reply is never treated as echo. */
    private fun isOwnEcho(text: String): Boolean =
        inEchoTail() && VoiceCallText.isEchoOfAny(text, echoTexts().ifEmpty { lastEchoTexts }) &&
            !(VoiceCallText.isStopCommand(text) && VoiceCallText.normalize(text).length <= 3)
    /** Unheard announcement with loop breakers: never in the echo tail
     *  (that hearing is probably our own voice misheard), never more
     *  than twice without an accepted utterance in between. */
    private fun announceUnheard() {
        if (inEchoTail() || unheardStreak >= 2) return
        val now = System.currentTimeMillis()
        if (now - lastUnheardAt < 4_000) return
        lastUnheardAt = now; unheardStreak++
        speaker?.announce("没听清，你再说一下。")
    }
    private var lastQuickSeq: List<VoiceCallText.QuickCommand>? = null
    // Quick-record merge: consecutive same commands within the window become one ×N notice.
    private var flashOn = false
    private var pendingRecordLabel: String? = null
    private var pendingRecordCount = 0
    private var pendingRecordJob: Job? = null
    private fun recordQuickMerged(label: String) {
        val sid = sessionId ?: vm?.id ?: return
        if (pendingRecordLabel == label) pendingRecordCount++ else {
            flushQuickRecord(); pendingRecordLabel = label; pendingRecordCount = 1
        }
        pendingRecordJob?.cancel()
        pendingRecordJob = scope.launch { delay(1_200); flushQuickRecord() }
    }
    private fun flushQuickRecord() {
        val label = pendingRecordLabel ?: return
        val sid = sessionId ?: vm?.id
        pendingRecordLabel = null; val count = pendingRecordCount; pendingRecordCount = 0
        pendingRecordJob?.cancel(); pendingRecordJob = null
        if (sid != null) vm?.recordQuick(sid, "⚡ " + label + if (count > 1) " ×$count" else "")
    }
    /** Installed launcher app package by exact/normalised label; null = unknown or ambiguous (model decides). */
    private fun resolveInstalledApp(name: String): String? {
        VoiceCallText.QUICK_APPS[name]?.let { return it }
        val pm = appContext.packageManager
        val want = VoiceCallText.normalize(name)
        val hits = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .filter { VoiceCallText.normalize(it.loadLabel(pm).toString()) == want }
            .map { it.activityInfo.packageName }.distinct()
        return hits.singleOrNull()
    }
    private var cachedLauncherPkg: String? = null
    private fun launcherPackage(): String? {
        cachedLauncherPkg?.let { return it }
        val resolved = runCatching {
            appContext.packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                ?.activityInfo?.packageName
        }.getOrNull()
        cachedLauncherPkg = resolved
        return resolved
    }
    private fun quickSeqViable(seq: List<VoiceCallText.QuickCommand>, partial: Boolean): Boolean =
        seq.all { step ->
            when (step.kind) {
                VoiceCallText.Quick.OPEN_APP, VoiceCallText.Quick.CLOSE_APP ->
                    step.appName.isEmpty() || resolveInstalledApp(step.appName) != null
                VoiceCallText.Quick.INPUT_TEXT -> !partial
                else -> true
            }
        }
    private var quickJobs = mutableListOf<Job>()
    /** Screen cache (P1): last accessibility snapshot + package + time,
     *  so 评论/点赞 do not full-scan the tree on every command. */
    private var cachedSnapshot: io.github.jackwener.dsh.service.ScreenSnapshot? = null
    private var cachedPkg: String? = null
    private var cachedAt = 0L
    private var cachedLayoutVersion = -1L
    private var cachedW = 0
    private var cachedH = 0
    private fun latency(stage: String, sinceMs: Long) {
        Log.i("VoiceLatency", stage + " " + (System.currentTimeMillis() - sinceMs) + "ms")
    }
    private var focusRequest: AudioFocusRequest? = null
    private var shownNote: String? = null
    private var shownNoteSince = 0L
    private fun transientNote(n: String): Boolean =
        n.startsWith("已停") || n.startsWith("没找到") || n.contains("没打开")
    /** Live snapshot of the call's own session, independent of screen navigation. */
    var callLive by mutableStateOf<SessionLive?>(null)
        private set

    fun micGranted() = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    fun accessibilityOn() = PermissionCatalog.byId("accessibility")?.check?.invoke(appContext) == true

    /** Starts the call on [vm]'s current conversation. Caller ensures mic permission. */
    fun start(vm: ConversationController) {
        if (active) { minimized = false; return }
        this.vm = vm
        // Session first, then listen: a quick-command-only call must still
        // leave a conversation in the drawer (was: no row until first send).
        vm.ensureCallSession()
        sessionId = vm.id
        active = true; minimized = false; note = null; partial = ""; lastHeard = ""; lastReply = ""
        announcedApproval = null; quickLatchText = ""; quickLatchSteps = 0
        // Full per-call reset: nothing from the last call may leak in.
        suppressNextReply = false; lastUtterance = ""; lastUtteranceAt = 0L
        lastQuickSeq = null; lastStopAt = 0L; lastUnheardAt = 0L; unheardStreak = 0
        mouthError = null; pendingRecordLabel = null; pendingRecordCount = 0
        pendingRecordJob?.cancel(); pendingRecordJob = null
        flashOn = false; cachedSnapshot = null; cachedPkg = null; cachedAt = 0L
        cachedLayoutVersion = -1L; cachedW = 0; cachedH = 0
        lastSpeakingAt = 0L; lastEchoTexts = emptyList()
        instructedSessions.clear()
        callStartedAt = System.currentTimeMillis(); lastLoudAt = 0L; lastAcceptedAt = 0L; lastReplyAt = 0L
        unheardStreak = 0; fallbackUsed = false; phase = VoiceCallText.CallPhase.LISTENING
        phaseSince = callStartedAt; phaseCandidate = null; phaseCandidateTicks = 0
        baselineSeq = vm.live.value.events.maxOfOrNull { it.seq } ?: 0L
        seenLocalSeq.clear()
        seenLocalSeq += vm.live.value.events.filter { it.seq < 0 }.map { it.seq }
        speaker = Speaker(appContext, scope, mouth = { mouth }, onMouthError = { reason ->
            mouthError = reason
            note = reason + "（设置里可切系统语音）"
        })
        VoiceCallService.onHangup = { scope.launch { end() } }
        // The call owns this conversation's island from here (CallIslandGate): drop any running /
        // completed island already up, and SessionStore suppresses new ones until hangup.
        CallIslandGate.sessionId = sessionId
        sessionId?.let { Notifications.cancelLive(appContext, it) }
        VoiceCallService.start(appContext, sessionId, callStartedAt)
        requestFocus()
        observeLive(vm)
        islandLoop(vm)
        startListening()
    }

    /** Settings-page engine choice; restarts listening if a call is live. */
    fun chooseEngine(value: String) {
        val next = if (value == "doubao") "doubao" else "offline"
        if (next == engine && active) return
        engine = next
        fallbackUsed = false
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .edit().putString("call_engine", engine).apply()
        if (active) { stopListening(); partial = ""; startListening() }
    }

    private fun stopListening() {
        listenGen++
        offlineSession?.stop(); offlineSession = null
        doubaoSession?.stop(); doubaoSession = null
    }

    private fun startListening() {
        if (engine == "doubao") startDoubaoListening() else startOfflineListening()
    }

    private fun startDoubaoListening() {
        val key = doubaoKey()
        if (key.isBlank()) {
            note = "还没填豆包 API Key（设置里填），已切本地离线模型"
            engine = "offline"
            startOfflineListening()
            return
        }
        preparing = "连接豆包云端识别…"
        val appNames = runCatching {
            val pm = appContext.packageManager
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.loadLabel(pm).toString() }.distinct()
        }.getOrDefault(emptyList())
        val dv = DoubaoVoice(appContext, key, appNames)
        doubaoSession = dv
        dv.start(object : DoubaoVoice.Callbacks {
            override fun onReady() { scope.launch {
                if (!active || doubaoSession !== dv) return@launch
                preparing = null; note = "豆包云端识别已连接"
            } }
            override fun onLevel(level: Float) { scope.launch {
                if (!active || doubaoSession !== dv) return@launch
                this@VoiceCallController.level = level
                if (level >= VoiceCallText.LOUD_LEVEL) lastLoudAt = System.currentTimeMillis()
            } }
            override fun onPartial(text: String) {
                scope.launch { if (active && doubaoSession === dv) handlePartial(text) }
            }
            override fun onFinal(text: String) {
                scope.launch { if (active && doubaoSession === dv) onUtterance(text) }
            }
            override fun onUnheard() {
                scope.launch { if (active && doubaoSession === dv) this@VoiceCallController.onUnheard() }
            }
            override fun onFatal(reason: String) { scope.launch {
                if (!active || doubaoSession !== dv) return@launch
                dv.stop() // never leave mic+socket alive beside the fallback
                doubaoSession = null
                if (!fallbackUsed) {
                    fallbackUsed = true
                    engine = "offline"
                    note = reason + "，已切本地离线模型"
                    speaker?.announce(reason + "，已切本地识别。")
                    startOfflineListening()
                } else {
                    note = reason + "（设置里换识别引擎后重试）"
                    speaker?.announce(reason + "，去设置里换个引擎再试。")
                }
            } }
        })
    }

    private fun startOfflineListening() {
        val gen = listenGen
        preparing = if (OfflineVoice.ready(appContext)) "加载本地离线模型…" else "下载本地离线模型…"
        jobs += scope.launch(Dispatchers.IO) {
            runCatching {
                if (!OfflineVoice.ready(appContext)) {
                    OfflineVoice.download(appContext) { f ->
                        scope.launch { if (active && gen == listenGen) preparing = "下载本地离线模型 ${(f * 100).toInt()}%" }
                    }
                }
                if (!active || gen != listenGen) return@launch
                val session = OfflineVoice.create(appContext)
                if (!active || gen != listenGen) return@launch
                offlineSession = session
                session.runContinuous(
                    onReady = { scope.launch { if (active && gen == listenGen) { preparing = null; note = "本地离线模型已就绪" } } },
                    onLevel = { v -> scope.launch {
                        if (active && gen == listenGen) {
                            level = v
                            if (v >= VoiceCallText.LOUD_LEVEL) lastLoudAt = System.currentTimeMillis()
                        }
                    } },
                    onPartial = { t -> scope.launch { if (active && gen == listenGen) handlePartial(t) } },
                    onUtterance = { t -> scope.launch { if (active && gen == listenGen) onUtterance(t) } },
                    onUnheard = { scope.launch { if (active && gen == listenGen) onUnheard() } })
            }.onFailure { e ->
                scope.launch {
                    if (active && gen == listenGen) {
                        preparing = null
                        note = "本地离线模型启动失败：" + (e.message ?: "未知错误") + "（设置里可切豆包云端）"
                        speaker?.announce("本地识别没接上，去设置里切豆包识别。")
                    }
                }
            }
        }
    }

    /** Partial from either engine: echo gate, instant quick ops, barge-in. */
    private fun handlePartial(t: String) {
                        if (!active) return
                        // Our own TTS heard back: not the user speaking.
                        // No user-said line, no wave, no quick op, no barge-in.
                        if (isOwnEcho(VoiceCallText.correctHeard(t))) { partial = ""; return }
                        partial = VoiceCallText.correctHeard(t)
                        // Instant screen ops fire on the partial, before the
                        // endpoint silence and with no model turn: "往下滑"
                        // moves the moment it is recognised. Echo of our own
                        // TTS and a pending approval card block it; side talk
                        // never matches a whole-utterance quick command.
                        val quickSeq = (if (VoiceCallText.normalize(partial) in
                                setOf("再来一下", "再来一次", "重复一下", "再滑一下")) lastQuickSeq
                            else VoiceCallText.quickSequence(partial))
                            ?.takeIf { quickSeqViable(it, partial = true) }
                        if (quickSeq == null && quickLatchText.isNotEmpty() &&
                            !VoiceCallText.normalize(partial).startsWith(quickLatchText) &&
                            !quickLatchText.startsWith(VoiceCallText.normalize(partial))) {
                            quickLatchText = "" // clearly new speech: re-arm
                        }
                        // Growing command （打开抖音 -> 打开抖音向下滑）: run
                        // only the newly added steps, never replay the head.
                        val grownFromLatch = quickLatchText.isNotEmpty() &&
                            VoiceCallText.normalize(partial).startsWith(quickLatchText)
                        val fireSeq = when {
                            quickSeq == null -> null
                            grownFromLatch && quickSeq.size > quickLatchSteps ->
                                quickSeq.drop(quickLatchSteps)
                            grownFromLatch -> null
                            else -> quickSeq
                        }
                        // Interrupting/irreversible steps （停止/挂断/关闭/
                        // 回桌面/返回…) never fire on a partial fragment:
                        // video speech produces exactly those fragments.
                        // They run on the final whole utterance instead.
                        val partialSafe = fireSeq?.none {
                            VoiceCallText.needsFinalConfirmation(it.kind) } == true
                        if (fireSeq != null && partialSafe && !isOwnEcho(partial) &&
                            callLive?.hasPendingRequest != true) {
                            quickLatchText = VoiceCallText.normalize(partial)
                            quickLatchSteps = quickSeq!!.size
                            fastPartialAt = System.currentTimeMillis()
                            // A new basic op cancels whatever the model was
                            // still doing (e.g. hunting how to close Douyin).
                            if (callLive?.running == true) { cancelGen++; suppressNextReply = true; vm?.stop() }
                            if (speaking) speaker?.stop()
                            lastHeard = partial; lastAcceptedAt = System.currentTimeMillis(); unheardStreak = 0
                            latency("partial-to-dispatch", fastPartialAt)
                            lastQuickSeq = quickSeq
                            runSequence(fireSeq)
                        }
                        // 停 heard mid-sentence silences the reply at once;
                        // cancelling the task itself waits for the final
                        // whole utterance (video lines say 等等/算了 too).
                        if (VoiceCallText.isStopCommand(VoiceCallText.correctHeard(t))) {
                            if (speaking) speaker?.stop()
                        }
                        // Any real speech over the reply stops the reply NOW, not at
                        // the endpoint: asking the next question must not compete
                        // with the previous answer still being read.
                        else if (speaking && VoiceCallText.isBargeInPartial(t, echoTexts())) {
                            speaker?.stop()
                        }
    }

    /** Typed send in this conversation while the call is up: stop reading the old reply at once. */
    fun onTypedSend(id: String?) {
        if (active && id != null && id == sessionId) speaker?.stop()
    }

    fun end() {
        if (!active) return
        flushQuickRecord()
        active = false; preparing = null; partial = ""; level = 0f
        stopListening()
        cancelGen++ // no queued quick gesture may land after hangup
        quickJobs.forEach { it.cancel() }; quickJobs.clear()
        jobs.forEach { it.cancel() }; jobs.clear()
        speaker?.shutdown(); speaker = null
        abandonFocus()
        VoiceCallService.onHangup = null
        // Hangup removes the call island with the service; clear the gate first so a still-running
        // turn immediately gets its own running / needs-auth island back.
        val endedSession = sessionId
        CallIslandGate.sessionId = null
        VoiceCallService.stop(appContext)
        if (endedSession != null) vm?.refreshLiveIsland(endedSession)
        vm = null; sessionId = null; callLive = null
    }

    /**
     * Keeps the call island current: re-posts the foreground-service notification only when the
     * chip text / body / progress actually change. While the user speaks that is a wave frame
     * every tick (~3.5 posts/s, the most a promoted ongoing notification can animate); silent
     * states post once and then stay put. Needs-auth outranks the wave (VoiceCallText.islandShort).
     */
    private fun islandLoop(vm: ConversationController) {
        jobs += scope.launch {
            var frame = 0
            var posted = ""
            while (active) {
                val live = callLive ?: vm.live.value
                val now = System.currentTimeMillis()
                // One phase, minimum dwell (stablePhase): the chip and the
                // phase line read this, never the raw speaking/running
                // flags that flap per chunk / per echo turn.
                if (speaking) { lastSpeakingAt = now; lastEchoTexts = echoTexts() }
                val addressedNow = partial.isNotBlank()
                val candidate = VoiceCallText.phaseCandidate(
                    preparing != null, live.hasPendingRequest, speaking, live.running,
                    userSpeaking = addressedNow && level >= VoiceCallText.LOUD_LEVEL)
                if (candidate == phaseCandidate) phaseCandidateTicks++
                else { phaseCandidate = candidate; phaseCandidateTicks = 1 }
                val next = VoiceCallText.stablePhase(
                    phase, candidate, phaseSince, now, phaseCandidateTicks)
                if (next != phase) { phase = next; phaseSince = now }
                // Transient notes clear themselves instead of sticking on
                // screen as a fake permanent state.
                if (note != null && note == shownNote && now - shownNoteSince > 4_000 &&
                    transientNote(note!!)) note = null
                if (note != shownNote) { shownNote = note; shownNoteSince = now }
                // Side conversation stays silent on the island too: only a
                // partial that reads as addressed lights the wave / 你说 line.
                val addressedPartial = partial
                val userSpeaking = VoiceCallText.isUserSpeaking(
                    addressedPartial, VoiceCallText.isEchoOfAny(addressedPartial, echoTexts()),
                    speaking, level, if (lastLoudAt == 0L) Long.MAX_VALUE else now - lastLoudAt)
                if (userSpeaking) frame++
                val wave = VoiceCallText.wave(level, frame)
                val short = VoiceCallText.islandShort(preparing != null, live.hasPendingRequest,
                    userSpeaking, wave,
                    phase == VoiceCallText.CallPhase.SPEAKING,
                    phase == VoiceCallText.CallPhase.THINKING)
                val text = when {
                    live.hasPendingRequest -> "需要你确认，请看屏幕点一下"
                    preparing != null -> preparing!!
                    userSpeaking && addressedPartial.isNotBlank() -> "你说：" + addressedPartial.take(40)
                    userSpeaking -> "正在听你说话…"
                    note != null -> note!!
                    else -> voiceCallPhase(this@VoiceCallController, live)
                }
                val progress = VoiceCallText.islandProgress(level, userSpeaking)
                val sig = "$short|$text|$progress"
                if (sig != posted) {
                    posted = sig
                    Notifications.postCallIsland(appContext, sessionId, text, short,
                        callStartedAt, progress, VoiceCallService.hangupIntent(appContext))
                }
                delay(ISLAND_TICK_MS)
            }
        }
    }

    /** Speak replies as they land; announce approvals. Bound to the call's
     * own session: navigating home / switching conversation / returning
     * from another app must NOT hang up (the old live.sessionId check did). */
    private fun observeLive(vm: ConversationController) {
        val callSession = sessionId ?: return
        jobs += scope.launch {
            vm.liveFor(callSession).collect { live ->
                if (!active) return@collect
                callLive = live
                for (e in live.events) {
                    // Local app/error events carry negative seq; the
                    // positive baseline must not swallow them.
                    if (e.seq < 0) { if (!seenLocalSeq.add(e.seq)) continue }
                    else {
                        if (e.seq <= baselineSeq) continue
                        baselineSeq = maxOf(baselineSeq, e.seq)
                    }
                    when (e.type) {
                        // A new user turn -- typed in the composer or spoken -- ends
                        // whatever the previous reply was still saying. This is the
                        // typed-path half of the sync fix; voice barges in on partial.
                        "user/message" -> { speaker?.stop(); speaker?.prewarm() }
                        "assistant/message" -> {
                            val text = textOf(e.data.o("message")?.get("content"))
                            if (suppressNextReply) {
                                // Cancelled turn's late reply: generation
                                // invalidated by 不用了, never spoken.
                                suppressNextReply = false
                            } else if (text.isNotBlank()) { lastReply = text; lastReplyAt = System.currentTimeMillis(); speaker?.speakReply(text) }
                        }
                        "app/error" -> speaker?.announce("出错了，请看屏幕。")
                    }
                }
                val pendingKey = live.approval?.requestKey ?: live.permission?.requestKey ?: live.takeover?.requestKey
                if (pendingKey != null && pendingKey != announcedApproval) {
                    announcedApproval = pendingKey
                    speaker?.announce(if (live.question != null) "有问题要你回答，请看屏幕点一下。" else "需要你确认，请看屏幕点一下。")
                }
                if (pendingKey == null) announcedApproval = null
            }
        }
    }

    private fun onUtterance(raw: String) {
        if (!active) return
        val text = VoiceCallText.correctHeard(raw.trim())
        partial = ""
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        if (text == lastUtterance && now - lastUtteranceAt < 1500) return // recogniser double-fire
        lastUtterance = text; lastUtteranceAt = now
        if (VoiceCallText.isNoiseUtterance(text)) return // filler / hallucination, not a command
        val vm = vm ?: return
        val live = callLive ?: vm.live.value
        // Hearing our own TTS (incl. its tail after playback ended) is not
        // an utterance at all -- checked before stop/quick/model so an
        // echoed reply can never re-trigger anything. Short stop words
        // shouted by the user are exempt (isOwnEcho).
        if (isOwnEcho(text)) return
        if (VoiceCallText.isHangupCommand(text)) {
            recordQuickMerged("已挂断"); flushQuickRecord(); end(); return
        }
        if (VoiceCallText.isStopCommand(text)) {
            if (now - lastStopAt < 1_200) return // partial+final double-fire latch
            lastStopAt = now
            unheardStreak = 0
            lastHeard = text
            cancelGen++
            quickJobs.forEach { it.cancel() }; quickJobs.clear()
            speaker?.stop()
            if (live.running) { suppressNextReply = true; vm.stop() }
            note = "已停。继续说下一件事就行"
            return
        }
        // Recognised text goes straight to the model: no unclear/address scoring gate.
        if (speaking) speaker?.stop()
        if (VoiceCallText.looksSensitive(text)) {
            note = "密码/验证码不要语音输入，请在屏幕上自己填"
            speaker?.announce("密码和验证码请自己在屏幕上填。")
            return
        }
        if (live.hasPendingRequest) {
            note = "先在屏幕上确认那张卡片，确认完再说话"
            return
        }
        // Already fired from the partial: this final is the same spoken
        // command (equal, or merged with its continuation). Consume it
        // and re-arm, so saying the command again works at once.
        val normFinal = VoiceCallText.normalize(text)
        if (quickLatchText.isNotEmpty() &&
            (normFinal == quickLatchText || normFinal.startsWith(quickLatchText))) {
            quickLatchText = ""; return
        }
        quickLatchText = ""
        // Instant screen ops that arrived as a final (partial missed):
        // run locally, no model turn, stay in the current app.
        val finalSeq = (if (VoiceCallText.normalize(text) in
                setOf("再来一下", "再来一次", "重复一下", "再滑一下")) lastQuickSeq
            else VoiceCallText.quickSequence(text))?.takeIf { quickSeqViable(it, partial = false) }
        finalSeq?.let { seq ->
            if (live.running) { cancelGen++; suppressNextReply = true; vm.stop() }
            if (runSequence(seq)) {
                lastQuickSeq = seq
                lastHeard = text; lastAcceptedAt = now; unheardStreak = 0
                return
            }
        }
        // Ambient long sentence (video line / room talk) while a video
        // app is in front and Evan has not just given a command: drop
        // silently instead of starting a model turn that can wander
        // back to DSH. Narrow by construction (see isAmbientLongSentence):
        // short speech and anything with a verb/question marker passes.
        val fgPkg = DshAccessibilityService.foregroundPackage.value
        if (fgPkg in setOf("com.ss.android.ugc.aweme", "tv.danmaku.bili", "com.xingin.xhs") &&
            (lastAcceptedAt == 0L || now - lastAcceptedAt > 8_000) &&
            VoiceCallText.isAmbientLongSentence(text)) {
            Log.i("VoiceLatency", "ambient-drop len=" + VoiceCallText.normalize(text).length)
            return
        }
        lastHeard = text
        note = null
        lastAcceptedAt = now
        unheardStreak = 0
        // Voice instruction: full text once per call/session, then
        // only the marker (VoicePrompt) -- not the whole prompt per sentence.
        val target = sessionId ?: vm.id
        val suffix = if (instructedSessions.add(target)) VoicePrompt.FULL else VoicePrompt.SHORT
        // Receipt before acting; the reply itself confirms only what matters.
        flushQuickRecord()
        speaker?.announce("好。")
        vm.sendTo(target, text + suffix, now = live.running)
    }


    /** Speech was heard but nothing recognised: brief 没听清, no typing bounce. */
    private fun onUnheard() {
        if (!active || speaking) return
        val now = System.currentTimeMillis()
        val engaged = now - callStartedAt < ENGAGED_MS ||
            (lastAcceptedAt > 0 && now - lastAcceptedAt < ENGAGED_MS) ||
            (lastReplyAt > 0 && now - lastReplyAt < ENGAGED_MS)
        if (!engaged || callLive?.running == true) return
        announceUnheard()
    }

    /**
     * Local deterministic router: run a basic-op sequence step by step
     * (streaming actions), quietly after one receipt. A cancel
     * (generation bump) stops remaining steps at once.
     */
    private fun runSequence(seq: List<VoiceCallText.QuickCommand>): Boolean {
        val gen = cancelGen
        // Receipt only: one 好, then silent execution. No process narration;
        // completion is spoken only where it confirms something (app opened,
        // final step of a combined command). Failure speaks at once.
        speaker?.announce("好。")
        quickJobs += scope.launch {
            for ((i, step) in seq.withIndex()) {
                if (gen != cancelGen || !active) return@launch
                val t0 = System.currentTimeMillis()
                var ok = true
                repeat(step.repeat.coerceIn(1, 5)) { idx ->
                    if (idx > 0) delay(450)
                    if (!runQuick(step)) ok = false
                }
                if (!ok) {
                    recordQuickMerged(step.label + "（没找到入口）")
                    note = "没找到入口，你再说一次"
                    speaker?.announce("没找到入口，你再说一次。")
                    return@launch
                }
                recordQuickMerged(step.label)
                latency("step-" + step.kind, t0)
                if (step.kind == VoiceCallText.Quick.OPEN_APP) {
                    val pkg = resolveInstalledApp(step.appName)
                    var waited = 0L
                    while (pkg != null && DshAccessibilityService.foregroundPackage.value != pkg &&
                        waited < 2_500 && gen == cancelGen && active) {
                        delay(50); waited += 50
                    }
                    if (pkg != null && DshAccessibilityService.foregroundPackage.value != pkg) {
                        note = "${step.appName}没打开，你再说一次"
                        speaker?.announce("${step.appName}没打开，你再说一次。")
                        return@launch
                    }
                    delay(120)
                    if (seq.size == 1 && gen == cancelGen) speaker?.announce("已打开。")
                } else if (i == seq.lastIndex && seq.size > 1) {
                    delay(120)
                    if (gen == cancelGen) speaker?.announce(step.label + "。")
                }
            }
        }
        return true
    }

    /**
     * Run a quick screen op locally, fastest accurate route first:
     * system global actions / media keys, then the real node's
     * ACTION_CLICK, then a gesture on that node's centre, then plain
     * gestures for ops that are gestures by definition (swipe, double-tap
     * like, fast-forward). Element-targeted ops never tap hard-coded
     * screen fractions -- layouts shift and 评论 landed on 收藏 that way.
     * Node lookup uses the cached quick snapshot (app windows only) when
     * the layout has not changed, so repeat ops skip the tree walk; a
     * missing node reports fast instead of guessing a coordinate.
     * Benign navigation only -- send/delete/pay never take this path, and
     * a pending approval card blocks it in the caller.
     */
    private suspend fun runQuick(quick: VoiceCallText.QuickCommand): Boolean {
        val svc = DshAccessibilityService.instance
        val dm = appContext.resources.displayMetrics
        val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
        fun clearCache() {
            cachedSnapshot = null; cachedPkg = null; cachedAt = 0L
            cachedLayoutVersion = -1L; cachedW = 0; cachedH = 0
        }
        suspend fun tapNode(kind: VoiceCallText.Quick, appName: String = ""): Boolean {
            val service = svc ?: return false
            val t0 = System.currentTimeMillis()
            val gen = cancelGen
            val done = withTimeoutOrNull(900) {
                for (attempt in 0..1) {
                    if (gen != cancelGen) return@withTimeoutOrNull false
                    val fgNow = DshAccessibilityService.foregroundPackage.value
                    val cacheAge = System.currentTimeMillis() - cachedAt
                    val cacheHit = attempt == 0 && cachedSnapshot != null &&
                        cachedPkg == fgNow && cachedW == w.toInt() && cachedH == h.toInt() &&
                        cachedLayoutVersion == DshAccessibilityService.layoutVersion &&
                        cacheAge < 3_000
                    val snap = if (cacheHit) cachedSnapshot!! else {
                        val fresh = withContext(Dispatchers.IO) {
                            runCatching { service.quickSnapshot() }.getOrNull()
                        } ?: return@withTimeoutOrNull false
                        cachedSnapshot = fresh; cachedPkg = fgNow
                        cachedAt = System.currentTimeMillis()
                        cachedLayoutVersion = DshAccessibilityService.layoutVersion
                        cachedW = w.toInt(); cachedH = h.toInt()
                        fresh
                    }
                    val idx = VoiceCallText.quickNodeIndex(
                        snap.elements, kind, appName, w.toInt(), h.toInt())
                    if (idx == null) {
                        // A very fresh cached snapshot with no node means the
                        // control really is absent: report at once. Otherwise
                        // one short retry covers a page still loading.
                        if (cacheHit && cacheAge < 800) return@withTimeoutOrNull false
                        if (attempt == 0 && System.currentTimeMillis() - t0 < 450) {
                            delay(150); clearCache(); continue
                        }
                        Log.i("VoiceLatency", "node-" + kind + " route=notfound cache=" +
                            (if (cacheHit) "hit" else "miss") + " elements=" + snap.elements.size +
                            " " + (System.currentTimeMillis() - t0) + "ms")
                        return@withTimeoutOrNull false
                    }
                    val element = snap.elements[idx]
                    val node = snap.nodes.getOrNull(idx)
                    // Fastest accurate route: the node's own ACTION_CLICK
                    // (or a reasonably-sized clickable ancestor's).
                    var clickTarget: AccessibilityNodeInfo? = null
                    var cur: AccessibilityNodeInfo? = node
                    var hops = 0
                    while (cur != null && hops <= 3) {
                        if (cur.isClickable && cur.isEnabled) {
                            val r = Rect().also(cur::getBoundsInScreen)
                            if (hops == 0 || (r.width() <= w * 0.55f && r.height() <= h * 0.32f)) {
                                clickTarget = cur
                            }
                            break
                        }
                        cur = runCatching { cur.parent }.getOrNull(); hops++
                    }
                    val target = clickTarget
                    if (target != null) {
                        val clicked = withContext(Dispatchers.IO) {
                            runCatching {
                                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            }.getOrDefault(false)
                        }
                        if (clicked) {
                            Log.i("VoiceLatency", "node-" + kind + " route=action-click cache=" +
                                (if (cacheHit) "hit" else "miss") + " elements=" + snap.elements.size +
                                " " + (System.currentTimeMillis() - t0) + "ms")
                            clearCache()
                            return@withTimeoutOrNull true
                        }
                        if (cacheHit && attempt == 0) { clearCache(); continue }
                    }
                    // Node exists but does not take ACTION_CLICK: gesture on
                    // its real centre (never a remembered fraction).
                    val tapped = service.tap(element.x.toFloat(), element.y.toFloat(), 40)
                    Log.i("VoiceLatency", "node-" + kind + " route=centre cache=" +
                        (if (cacheHit) "hit" else "miss") + " elements=" + snap.elements.size +
                        " " + (System.currentTimeMillis() - t0) + "ms")
                    clearCache()
                    return@withTimeoutOrNull tapped
                }
                false
            }
            return done == true
        }
        // Node scroll action when a valid cached snapshot already knows a
        // big scrollable container; never scan just to scroll (the gesture
        // starts sooner). Video apps keep the swipe: ACTION_SCROLL can hit
        // an inner list instead of switching the video.
        suspend fun cachedScroll(forward: Boolean, times: Int = 1): Boolean {
            if (svc == null) return false
            val snap = cachedSnapshot ?: return false
            if (cachedPkg != DshAccessibilityService.foregroundPackage.value ||
                cachedLayoutVersion != DshAccessibilityService.layoutVersion ||
                System.currentTimeMillis() - cachedAt >= 3_000) return false
            val idx = snap.elements.indices
                .filter { i ->
                    val e = snap.elements[i]
                    !e.system && "scroll" in e.flags &&
                        e.width > w * 0.5f && e.height > h * 0.35f
                }
                .maxByOrNull { snap.elements[it].width.toLong() * snap.elements[it].height }
                ?: return false
            val node = snap.nodes.getOrNull(idx) ?: return false
            if (!node.isScrollable) return false
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            var done = false
            for (i in 0 until times) {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { node.performAction(action) }.getOrDefault(false)
                }
                if (ok) done = true else break
            }
            if (done) clearCache()
            return done
        }
        val fg = DshAccessibilityService.foregroundPackage.value
        val videoApp = fg in setOf("com.ss.android.ugc.aweme", "tv.danmaku.bili", "com.xingin.xhs")
        val done = when (quick.kind) {
            VoiceCallText.Quick.OPEN_APP -> {
                val pkg = resolveInstalledApp(quick.appName)
                val intent = pkg?.let { appContext.packageManager.getLaunchIntentForPackage(it) }
                if (intent == null) false else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { appContext.startActivity(intent) }.isSuccess
                }
            }
            VoiceCallText.Quick.CLOSE_APP -> {
                // Home at once + kill background process: no model hunt for
                // how to close, no recents swipe dance.
                val pkg = if (quick.appName.isEmpty()) fg else resolveInstalledApp(quick.appName)
                val homed = svc?.performGlobalAction(
                    android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) == true
                if (pkg != null) runCatching {
                    appContext.getSystemService(android.app.ActivityManager::class.java)
                        ?.killBackgroundProcesses(pkg)
                }
                homed || pkg != null
            }
            VoiceCallText.Quick.VOLUME_UP, VoiceCallText.Quick.VOLUME_DOWN -> {
                val am = appContext.getSystemService(AudioManager::class.java)
                if (am == null) false else {
                    am.adjustStreamVolume(AudioManager.STREAM_VOICE_CALL,
                        if (quick.kind == VoiceCallText.Quick.VOLUME_UP) AudioManager.ADJUST_RAISE
                        else AudioManager.ADJUST_LOWER, 0)
                    true
                }
            }
            VoiceCallText.Quick.HANGUP -> { scope.launch { end() }; true }
            VoiceCallText.Quick.INPUT_TEXT ->
                svc?.commitViaA11yInput(quick.appName, replace = false) == true
            VoiceCallText.Quick.BACKSPACE -> svc?.deleteBackward() == true
            VoiceCallText.Quick.FLASHLIGHT -> {
                val cm = appContext.getSystemService(android.hardware.camera2.CameraManager::class.java)
                val camId = cm?.cameraIdList?.firstOrNull { id ->
                    cm.getCameraCharacteristics(id)
                        .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
                if (cm == null || camId == null) false else runCatching {
                    flashOn = !flashOn; cm.setTorchMode(camId, flashOn); true
                }.getOrDefault(false)
            }
            VoiceCallText.Quick.MUTE, VoiceCallText.Quick.UNMUTE -> {
                val am = appContext.getSystemService(AudioManager::class.java)
                if (am == null) false else {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        if (quick.kind == VoiceCallText.Quick.MUTE) AudioManager.ADJUST_MUTE
                        else AudioManager.ADJUST_UNMUTE, 0); true
                }
            }
            VoiceCallText.Quick.BRIGHTNESS_UP, VoiceCallText.Quick.BRIGHTNESS_DOWN -> {
                if (!Settings.System.canWrite(appContext)) {
                    runCatching { appContext.startActivity(
                        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                            android.net.Uri.parse("package:" + appContext.packageName))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    false
                } else runCatching {
                    val cur = Settings.System.getInt(appContext.contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS, 128)
                    val next = (cur + if (quick.kind == VoiceCallText.Quick.BRIGHTNESS_UP) 40 else -40)
                        .coerceIn(10, 255)
                    Settings.System.putInt(appContext.contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(appContext.contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS, next)
                }.isSuccess
            }
            VoiceCallText.Quick.NEXT_TRACK, VoiceCallText.Quick.PREV_TRACK -> {
                val am = appContext.getSystemService(AudioManager::class.java)
                if (am == null) false else {
                    val code = if (quick.kind == VoiceCallText.Quick.NEXT_TRACK)
                        android.view.KeyEvent.KEYCODE_MEDIA_NEXT else android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
                    true
                }
            }
            VoiceCallText.Quick.WIFI_SETTINGS, VoiceCallText.Quick.BLUETOOTH_SETTINGS ->
                runCatching { appContext.startActivity(Intent(
                    if (quick.kind == VoiceCallText.Quick.WIFI_SETTINGS) Settings.ACTION_WIFI_SETTINGS
                    else Settings.ACTION_BLUETOOTH_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }.getOrDefault(false)
            else -> {
                if (svc == null) false else when (quick.kind) {
                    // "往下滑" = next video: finger swipes up. 220 ms, centre column.
                    VoiceCallText.Quick.SWIPE_NEXT ->
                        if (!videoApp && cachedScroll(forward = true)) true
                        else { quickJobs += scope.launch(Dispatchers.IO) { svc.swipe(w * 0.5f, h * 0.75f, w * 0.5f, h * 0.25f, 160) }; true }
                    VoiceCallText.Quick.SWIPE_PREV ->
                        if (!videoApp && cachedScroll(forward = false)) true
                        else { quickJobs += scope.launch(Dispatchers.IO) { svc.swipe(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.75f, 160) }; true }
                    VoiceCallText.Quick.SWIPE_LEFT -> { quickJobs += scope.launch(Dispatchers.IO) { svc.swipe(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f, 160) }; true }
                    VoiceCallText.Quick.SWIPE_RIGHT -> { quickJobs += scope.launch(Dispatchers.IO) { svc.swipe(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f, 160) }; true }
                    VoiceCallText.Quick.BACK, VoiceCallText.Quick.CLOSE_COMMENTS ->
                        svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    VoiceCallText.Quick.HOME ->
                        svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                    VoiceCallText.Quick.RECENTS ->
                        svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS)
                    VoiceCallText.Quick.SCREENSHOT ->
                        svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
                    VoiceCallText.Quick.LIKE -> if (videoApp) {
                        // Instant double-tap; no snapshot scan first.
                        scope.launch(Dispatchers.IO) {
                            svc.tap(w * 0.5f, h * 0.45f, 40); kotlinx.coroutines.delay(80); svc.tap(w * 0.5f, h * 0.45f, 40)
                        }; true
                    } else tapNode(VoiceCallText.Quick.LIKE)
                    VoiceCallText.Quick.COMMENTS -> tapNode(VoiceCallText.Quick.COMMENTS)
                    VoiceCallText.Quick.REPLY -> tapNode(VoiceCallText.Quick.REPLY)
                    VoiceCallText.Quick.FOLLOW -> tapNode(VoiceCallText.Quick.FOLLOW)
                    VoiceCallText.Quick.FAVORITE -> tapNode(VoiceCallText.Quick.FAVORITE)
                    VoiceCallText.Quick.SHARE -> tapNode(VoiceCallText.Quick.SHARE)
                    VoiceCallText.Quick.REFRESH -> {
                        quickJobs += scope.launch(Dispatchers.IO) { svc.swipe(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.62f, 180) }; true
                    }
                    VoiceCallText.Quick.TAP_CENTER -> {
                        quickJobs += scope.launch(Dispatchers.IO) { svc.tap(w * 0.5f, h * 0.45f, 40) }; true
                    }
                    VoiceCallText.Quick.SEARCH -> tapNode(VoiceCallText.Quick.SEARCH)
                    VoiceCallText.Quick.PLAY_PAUSE -> if (videoApp) {
                        quickJobs += scope.launch(Dispatchers.IO) { svc.tap(w * 0.5f, h * 0.45f, 40) }; true
                    } else false
                    VoiceCallText.Quick.TAB -> tapNode(VoiceCallText.Quick.TAB, quick.appName)
                    // 主页/第一页 by context: on the launcher it is the
                    // first home screen (HOME); inside an app it is that
                    // app's 首页 tab; no tab node -> BACK, never HOME.
                    VoiceCallText.Quick.MAIN_PAGE ->
                        if (fg == null || fg == launcherPackage()) {
                            svc.performGlobalAction(
                                android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
                        } else if (tapNode(VoiceCallText.Quick.TAB, "首页")) true
                        else svc.performGlobalAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
                    VoiceCallText.Quick.LOCK ->
                        svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                    VoiceCallText.Quick.NOTIFICATIONS ->
                        svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                    VoiceCallText.Quick.QUICK_SETTINGS ->
                        svc.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                    VoiceCallText.Quick.FAST_FORWARD -> {
                        quickJobs += scope.launch(Dispatchers.IO) {
                            svc.tap(w * 0.82f, h * 0.45f, 40); delay(80); svc.tap(w * 0.82f, h * 0.45f, 40)
                        }; true
                    }
                    VoiceCallText.Quick.REWIND -> {
                        quickJobs += scope.launch(Dispatchers.IO) {
                            svc.tap(w * 0.18f, h * 0.45f, 40); delay(80); svc.tap(w * 0.18f, h * 0.45f, 40)
                        }; true
                    }
                    VoiceCallText.Quick.LONG_PRESS -> {
                        quickJobs += scope.launch(Dispatchers.IO) { svc.tap(w * 0.5f, h * 0.45f, 600) }; true
                    }
                    VoiceCallText.Quick.DOUBLE_TAP -> {
                        quickJobs += scope.launch(Dispatchers.IO) {
                            svc.tap(w * 0.5f, h * 0.45f, 40); delay(80); svc.tap(w * 0.5f, h * 0.45f, 40)
                        }; true
                    }
                    VoiceCallText.Quick.SCROLL_TOP ->
                        if (!videoApp && cachedScroll(forward = false, times = 3)) true
                        else {
                            quickJobs += scope.launch(Dispatchers.IO) {
                                repeat(3) { svc.swipe(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.80f, 140); delay(120) }
                            }; true
                        }
                    else -> false
                }
            }
        }
        if (done) note = quick.label
        return done
    }

    private fun requestFocus() {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return
        // Communication mode + speakerphone: the platform AEC/NS attached
        // to the VOICE_COMMUNICATION mic only gets a usable reference when
        // playback is in the same communication path (was MEDIA, so the
        // mic heard the TTS almost uncancelled).
        runCatching {
            savedAudioMode = am.mode
            savedVoiceVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            // Speaker via the modern communication-device API (isSpeakerphoneOn
            // is deprecated and intermittently no-ops on Android 12+); wired/BT
            // headset already routed wins -- never force speaker over it.
            var routed = "legacy"
            if (Build.VERSION.SDK_INT >= 31) {
                val devices = am.availableCommunicationDevices
                val headset = devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET }
                val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                val target = headset ?: speaker
                if (target != null && am.setCommunicationDevice(target)) routed = target.type.toString()
            }
            if (routed == "legacy") {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
            // TTS rides the voice-call stream whose cap is low: align to at
            // least 70% of max (only raise), restored on hangup.
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
            val want = maxOf(savedVoiceVol, (maxVol * 0.7f).toInt().coerceAtLeast(1))
            am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, want, 0)
            Log.i("VoiceAudio", "mode=" + am.mode + " device=" + routed +
                " vol=" + am.getStreamVolume(AudioManager.STREAM_VOICE_CALL) + "/" + maxVol)
        }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { change ->
                scope.launch {
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                            speaker?.stop(); if (active) note = "音频被占用（来电等），朗读已暂停"
                        }
                        AudioManager.AUDIOFOCUS_GAIN -> if (active) note = null
                    }
                }
            }.build()
        focusRequest = req
        runCatching { am.requestAudioFocus(req) }
    }

    private fun abandonFocus() {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return
        focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        focusRequest = null
        runCatching {
            if (Build.VERSION.SDK_INT >= 31) am.clearCommunicationDevice()
            @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = false
            if (savedVoiceVol >= 0) am.setStreamVolume(
                AudioManager.STREAM_VOICE_CALL, savedVoiceVol, 0)
            savedVoiceVol = -1
            am.mode = savedAudioMode
        }
    }

    companion object {
        /** Island refresh cadence: wave frames while speaking, near-free signature checks otherwise. */
        private const val ISLAND_TICK_MS = 280L
        /** After call start / an accepted command / a reply, follow-ups count as addressed. */
        private const val ENGAGED_MS = 45_000L
        /** After TTS ends, hearings this soon are treated as its tail. */
        private const val ECHO_TAIL_MS = 2_000L
        @Volatile private var instance: VoiceCallController? = null
        fun get(context: Context): VoiceCallController =
            instance ?: synchronized(this) {
                instance ?: VoiceCallController(context.applicationContext).also { instance = it }
            }
    }
}

/** Phase line for the call UI: the controller's hysteresis phase, never raw flags. */
fun voiceCallPhase(call: VoiceCallController, live: SessionLive): String = when (call.phase) {
    VoiceCallText.CallPhase.PREPARING -> call.preparing ?: "准备中…"
    VoiceCallText.CallPhase.NEEDS_AUTH -> "等你确认（看屏幕）"
    VoiceCallText.CallPhase.SPEAKING -> "朗读中（说话可打断）"
    VoiceCallText.CallPhase.THINKING -> "思考/操控中（说话可插话，说停可停）"
    VoiceCallText.CallPhase.USER_SPEAKING -> "听你说…"
    VoiceCallText.CallPhase.LISTENING -> "听着呢，直接说"
}

/** Full-screen call page; shrinks to a top banner when minimized or an approval card needs the screen. */
@Composable
fun VoiceCallOverlay(call: VoiceCallController, live: SessionLive) {
    if (!call.active) return
    val c = Dsh.colors
    val context = LocalContext.current
    val banner = call.minimized || live.hasPendingRequest
    // Full-screen call page is exclusive: drop the composer keyboard and
    // focus so no keyboard/menu layer can sit over or through it.
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    LaunchedEffect(call.active, banner) {
        if (call.active && !banner) { keyboard?.hide(); focusManager.clearFocus() }
    }
    if (banner) {
        Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp, vertical = 4.dp)
            .clip(Radius.md).background(c.bgLayer2).pressable({ call.minimized = false }, Radius.md)
            .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(c.info))
            Text("语音通话 · " + voiceCallPhase(call, live), Modifier.weight(1f),
                style = DshType.xs13m, color = c.labelPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("挂断", Modifier.clip(Radius.sm).pressable({ call.end() }, Radius.sm).padding(horizontal = 8.dp, vertical = 2.dp),
                style = DshType.xs13m, color = c.warnLabel)
        }
        return
    }
    val level by animateFloatAsState(call.level.coerceIn(0f, 0.6f), tween(90), label = "call")
    // Own window above the chat page (and its popup menus): the call page
    // cannot be clicked through to the composer, keyboard or menus.
    Dialog(onDismissRequest = { call.minimized = true },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
    Column(Modifier.fillMaxSize().background(c.bgBase)
        .clickable(remember { MutableInteractionSource() }, indication = null) {}
        .statusBarsPadding().navigationBarsPadding()
        .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("语音通话", style = DshType.s14m, color = c.labelPrimary)
            Spacer(Modifier.weight(1f))
            Text("收起", Modifier.clip(Radius.sm).pressable({ call.minimized = true }, Radius.sm)
                .padding(horizontal = 8.dp, vertical = 4.dp), style = DshType.xs13m, color = c.labelSecondary)
        }
        Spacer(Modifier.height(48.dp))
        Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(96.dp).scale(0.85f + level).clip(CircleShape).background(c.businessTertiary))
            Box(Modifier.size(72.dp).clip(CircleShape).background(c.info), contentAlignment = Alignment.Center) {
                DIcon(R.drawable.dsw_microphone_outline, size = 30.dp, tint = Color.White)
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(voiceCallPhase(call, live), style = DshType.base16m, color = c.labelPrimary, textAlign = TextAlign.Center)
        Spacer(Modifier.height(12.dp))
        val shown = call.partial.ifBlank { call.lastHeard }
        if (shown.isNotBlank()) Text("你说：$shown", style = DshType.s14, color = c.labelSecondary,
            textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (call.lastReply.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(call.lastReply, style = DshType.xs13, color = c.labelTertiary,
                textAlign = TextAlign.Center, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        call.note?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = DshType.xs13, color = c.warnLabel, textAlign = TextAlign.Center)
        }
        if (call.ttsChineseMissing) {
            Spacer(Modifier.height(8.dp))
            Text("系统没有中文朗读语音包，回复可能读不出来（文字照常显示）。",
                style = DshType.xxs12, color = c.warnLabel, textAlign = TextAlign.Center)
        }
        if (!call.accessibilityOn()) {
            Spacer(Modifier.height(8.dp))
            Text("无障碍未开启：现在只能聊天，不能替你操控屏幕。", style = DshType.xxs12,
                color = c.warnLabel, textAlign = TextAlign.Center)
            Spacer(Modifier.height(4.dp))
            DButton("去开启无障碍", {
                runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }, variant = BtnVariant.Outline)
        }
        Spacer(Modifier.weight(1f))
        Text("说“停”或“等一下”立即打断 · 发送/删除/支付仍要你在屏幕上确认",
            style = DshType.xxs12, color = c.labelDimmed, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Box(Modifier.size(64.dp).clip(CircleShape).background(c.warnLabel)
            .pressable({ call.end() }, CircleShape)
            .semantics { contentDescription = "挂断语音通话" }, contentAlignment = Alignment.Center) {
            DIcon(R.drawable.dsw_phone_outline, size = 26.dp, tint = Color.White)
        }
        Spacer(Modifier.height(8.dp))
        Text("挂断", style = DshType.xs13m, color = c.labelSecondary)
    }
}
    }
