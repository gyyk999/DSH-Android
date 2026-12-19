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
import android.provider.Settings
import android.util.Log
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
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
import java.util.Locale

/**
 * System-voice speaker, tuned: best installed Chinese voice (offline
 * preferred), breath chunks queued with QUEUE_ADD plus silent pause
 * utterances -- never QUEUE_FLUSH per chunk, whose restarts clicked and
 * broke the breath (the static Evan heard). Volume 0.92 avoids clipping.
 * One reply at a time: a new reply or user turn replaces queued speech.
 */
private class Speaker(private val context: Context, private val scope: CoroutineScope) {
    private val prefs = context.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
    /** "system" or an Edge voice id; persisted, switchable mid-call. */
    var ttsVoice: String
        get() = prefs.getString("tts_voice", EdgeTtsProtocol.VOICE) ?: EdgeTtsProtocol.VOICE
        set(v) { prefs.edit().putString("tts_voice", v).apply() }
    var ttsRate: String
        get() = prefs.getString("tts_rate", EdgeTtsProtocol.DEFAULT_RATE) ?: EdgeTtsProtocol.DEFAULT_RATE
        set(v) { prefs.edit().putString("tts_rate", v).apply() }
    private var edgeJob: Job? = null
    private var edgeSession: EdgeTtsSession? = null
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
    /**
     * Everything spoken recently, with time. Echo of our own TTS reaches
     * the recogniser AFTER playback ends (room tail + ASR endpoint lag);
     * the old check only looked at the live queue, which stop()/finish
     * had already cleared, so the tail was heard as a fresh utterance,
     * sent to the model, and its reply echoed again -- the self-trigger
     * loop Evan filmed. Recent speech stays on record for echo checks.
     */
    private val recent = mutableListOf<Pair<String, Long>>()
    /** When audio actually stopped (natural finish or cut). */
    var lastEndedAt = 0L
        private set
    fun echoTexts(): List<String> {
        val cutoff = System.currentTimeMillis() - ECHO_MEMORY_MS
        recent.removeAll { it.second < cutoff }
        return queuedTextsState + recent.map { it.first }
    }
    fun msSinceSpeechEnd(): Long = when {
        speaking -> 0L
        lastEndedAt == 0L -> Long.MAX_VALUE // never spoke: no echo tail
        else -> System.currentTimeMillis() - lastEndedAt
    }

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
        // Echo memory runs from playback END, not enqueue: a long reply
        // must not expire from the record while it is still being heard.
        val endNow = System.currentTimeMillis()
        for (i in recent.indices) recent[i] = recent[i].first to endNow
        // Natural end: hold the speaking state briefly instead of flapping
        // between chunks/announcements, and keep the echo window open
        // while the room tail is still arriving at the mic.
        lastEndedAt = System.currentTimeMillis()
        val gen = generation
        scope.launch {
            delay(SPEAKING_HOLD_MS)
            if (gen == generation && queued.isEmpty() && waiting.isEmpty()) {
                speaking = false; currentText = ""; queuedTextsState = emptyList()
            }
        }
    }

    /** Speak one assistant reply in layered spoken form; returns what was skipped (resumable). */
    fun speakReply(text: String, detailScale: Float = 1f): List<String> {
        val plan = VoiceCallText.spokenPlan(text, detailScale)
        if (plan.spoken.isBlank()) return emptyList()
        speakChunks(VoiceCallText.speechChunks(plan.spoken))
        return plan.remaining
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
        val now = System.currentTimeMillis()
        chunks.forEach { recent += it to now }
        if (chunks.size > 1) recent += chunks.joinToString("") to now
        queuedTextsState = chunks
        currentText = chunks.first()
        speaking = true
        if (ttsVoice != "system") {
            val gen = generation
            val session = EdgeTtsSession(chunks.joinToString("\n"), ttsVoice, ttsRate)
            edgeSession = session
            edgeJob = scope.launch {
                try {
                    session.run { if (gen == generation) chineseMissing = false }
                    if (gen == generation) finishSpeech()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: EdgeTtsException) {
                    // Failure before any sound: fall back to system voice;
                    // after speech started, never repeat the reply.
                    if (gen == generation) {
                        if (e.playedAudio) finishSpeech() else enqueueOrWait(chunks)
                    }
                } catch (t: Throwable) {
                    if (gen == generation) enqueueOrWait(chunks)
                } finally {
                    if (gen == generation) { edgeSession = null; edgeJob = null }
                }
            }
            return
        }
        enqueueOrWait(chunks)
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
        chunks.forEachIndexed { index, chunk ->
            val prosody = VoiceCallText.prosodyFor(chunk)
            val id = "vc${seq++}"
            queued[id] = chunk
            val params = android.os.Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            if (tts.speak(chunk, TextToSpeech.QUEUE_ADD, params, id) == TextToSpeech.ERROR) {
                queued.remove(id)
            }
            if (index < chunks.lastIndex && prosody.pauseAfterMs > 0) {
                val pauseId = "vc${seq++}"
                queued[pauseId] = ""
                if (tts.playSilentUtterance(prosody.pauseAfterMs, TextToSpeech.QUEUE_ADD, pauseId) == TextToSpeech.ERROR) {
                    queued.remove(pauseId)
                }
            }
        }
        if (queued.isEmpty()) finishSpeech()
    }

    fun stop() {
        generation++
        if (speaking) {
            lastEndedAt = System.currentTimeMillis()
            for (i in recent.indices) recent[i] = recent[i].first to lastEndedAt
        }
        edgeSession?.stop(); edgeSession = null
        edgeJob?.cancel(); edgeJob = null
        waiting = emptyList(); queued.clear()
        queuedTextsState = emptyList(); currentText = ""; speaking = false
        runCatching { tts.stop() }
    }

    fun shutdown() { stop(); runCatching { tts.shutdown() } }

    private companion object {
        const val READY_TIMEOUT_MS = 3_000L
        const val ECHO_MEMORY_MS = 10_000L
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
    init {
        // One-time migration to the bright Xiaoxiao sample Evan picked
        // (+0% rate; +6Hz pitch is EdgeTtsProtocol.DEFAULT_PITCH). Existing
        // installs may have the old -5% rate persisted, which would shadow
        // the new default. Later manual voice/rate switches are untouched.
        val prefs = appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("tts_bright_xiaoxiao_v1", false)) {
            prefs.edit()
                .putString("tts_voice", EdgeTtsProtocol.VOICE)
                .putString("tts_rate", EdgeTtsProtocol.DEFAULT_RATE)
                .putBoolean("tts_bright_xiaoxiao_v1", true)
                .apply()
        }
    }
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

    private var session: OfflineVoice.Session? = null
    private var systemSession: SystemVoice? = null
    private var doubaoSession: DoubaoVoice? = null
    private var listenGen = 0
    /** Recognition engine for the call: "system" (Xiaomi system engine,
     *  diagnostic default) or "offline" (sherpa). Persisted, switchable
     *  mid-call from the call page. */
    var engine by mutableStateOf(
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .getString("call_engine", "doubao") ?: "doubao")
        private set
    val engineLabel: String get() = when (engine) {
        "doubao" -> "豆包云端识别"; "system" -> "小米系统引擎"; else -> "离线本地引擎"
    }
    var doubaoKeyTick by mutableStateOf(0)
        private set
    val hasDoubaoKey: Boolean get() {
        doubaoKeyTick
        return !appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .getString("doubao_api_key", "").isNullOrBlank()
    }
    fun setDoubaoKey(key: String) {
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .edit().putString("doubao_api_key", key.trim()).apply()
        doubaoKeyTick++
        note = if (key.isBlank()) "豆包 API Key 已清除" else "豆包 API Key 已保存"
        if (active && engine == "doubao") { stopListening(); startListening() }
    }
    private var jobs = mutableListOf<Job>()
    private var baselineSeq = Long.MAX_VALUE
    private var announcedApproval: String? = null
    private val instructedSessions = mutableSetOf<String>()
    /** Reply parts not read aloud yet; "继续" resumes them. */
    private var spokenRemaining: List<String> = emptyList()
    private var lastUtteranceAt = 0L
    private var lastUtterance = ""
    private var callStartedAt = 0L
    private var lastLoudAt = 0L
    /** Last utterance the intent gate accepted / last reply heard: the engaged window. */
    private var lastAcceptedAt = 0L
    /** Quick command already fired from a partial; its final must not fire again. */
    private var fastPartialText = ""
    private var fastPartialAt = 0L
    private var fastFinalSkipText = ""
    private var fastFinalSkipAt = 0L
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
    /** Speaking now, or the room/ASR tail of our own voice is still arriving. */
    private fun inEchoTail(): Boolean =
        speaking || (speaker?.msSinceSpeechEnd() ?: Long.MAX_VALUE) < ECHO_TAIL_MS
    /** True when [text] is our own TTS heard back. A short stop word the
     *  user shouts over the reply is never treated as echo. */
    private fun isOwnEcho(text: String): Boolean =
        VoiceCallText.isEchoOfAny(text, echoTexts()) &&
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
    private var quickJobs = mutableListOf<Job>()
    /** Screen cache (P1): last accessibility snapshot + package + time,
     *  so 评论/点赞 do not full-scan the tree on every command. */
    private var cachedSnapshot: io.github.jackwener.dsh.service.ScreenSnapshot? = null
    private var cachedPkg: String? = null
    private var cachedAt = 0L
    private fun latency(stage: String, sinceMs: Long) {
        Log.i("VoiceLatency", stage + " " + (System.currentTimeMillis() - sinceMs) + "ms")
    }
    private var focusRequest: AudioFocusRequest? = null
    private var shownNote: String? = null
    private var shownNoteSince = 0L
    private fun transientNote(n: String): Boolean =
        n.startsWith("已停") || n.startsWith("没找到") || n.contains("没打开")
    /** Adaptive spoken detail (barge-in shortens, 继续 lengthens), persisted. */
    private var detailScale: Float = appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
        .getFloat("detail_scale", 1.15f).coerceAtLeast(0.85f)
    private fun adapt(signal: Int) {
        detailScale = VoiceCallText.adaptDetail(detailScale, signal)
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .edit().putFloat("detail_scale", detailScale).apply()
    }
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
        announcedApproval = null
        instructedSessions.clear()
        callStartedAt = System.currentTimeMillis(); lastLoudAt = 0L; lastAcceptedAt = 0L; lastReplyAt = 0L
        unheardStreak = 0; phase = VoiceCallText.CallPhase.LISTENING
        phaseSince = callStartedAt; phaseCandidate = null; phaseCandidateTicks = 0
        baselineSeq = vm.live.value.events.maxOfOrNull { it.seq } ?: 0L
        speaker = Speaker(appContext, scope)
        VoiceCallService.onHangup = { scope.launch { end() } }
        // The call owns this conversation's island from here (CallIslandGate): drop any running /
        // completed island already up, and SessionStore suppresses new ones until hangup.
        CallIslandGate.sessionId = sessionId
        sessionId?.let { Notifications.cancelLive(appContext, it) }
        VoiceCallService.start(appContext, sessionId, callStartedAt)
        requestFocus()
        observeLive(vm)
        islandLoop(vm)
        // Diagnostic build: the old permanent system_failed ban is cleared,
        // never re-armed. System engine failure falls back for this call only.
        appContext.getSharedPreferences("voice", Context.MODE_PRIVATE)
            .edit().remove("system_failed").apply()
        startListening()
    }

    /** Switch recognition engine mid-call (system <-> offline), persisted. */
    fun switchEngine() {
        if (!active) return
        engine = when (engine) { "doubao" -> "system"; "system" -> "offline"; else -> "doubao" }
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .edit().putString("call_engine", engine).apply()
        Log.i("VoiceSystemAsr", "switchEngine -> $engine")
        note = "已切换到$engineLabel"
        stopListening()
        partial = ""
        startListening()
    }

    /** Read-aloud voice label: Edge voices cycle, then system, persisted. */
    var ttsTick by mutableStateOf(0)
        private set
    val ttsLabel: String get() {
        ttsTick // recompose on switch
        val v = speaker?.ttsVoice ?: appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .getString("tts_voice", EdgeTtsProtocol.VOICE)
        val name = EdgeTtsProtocol.VOICES.firstOrNull { it.second == v }?.first
        return if (name != null) "Edge·$name" else "系统语音"
    }
    val ttsRateLabel: String get() {
        ttsTick
        val r = speaker?.ttsRate ?: appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .getString("tts_rate", EdgeTtsProtocol.DEFAULT_RATE)
        return EdgeTtsProtocol.RATE_PRESETS.firstOrNull { it.first == r }?.second ?: "正常"
    }
    fun switchTtsVoice() {
        val order = EdgeTtsProtocol.VOICES.map { it.second } + "system"
        val cur = speaker?.ttsVoice ?: order[0]
        val next = order[(order.indexOf(cur) + 1).mod(order.size)]
        speaker?.ttsVoice = next
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .edit().putString("tts_voice", next).apply()
        ttsTick++
        note = "朗读已切换：$ttsLabel"
        speaker?.announce("你好，我是这个声音，听着顺耳吗？")
    }
    fun switchTtsRate() {
        val order = EdgeTtsProtocol.RATE_PRESETS.map { it.first }
        val cur = speaker?.ttsRate ?: EdgeTtsProtocol.DEFAULT_RATE
        val next = order[(order.indexOf(cur) + 1).mod(order.size)]
        speaker?.ttsRate = next
        appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .edit().putString("tts_rate", next).apply()
        ttsTick++
        note = "语速：$ttsRateLabel"
        speaker?.announce("语速调好了，听着顺耳吗？")
    }

    private fun stopListening() {
        listenGen++
        systemSession?.stop(); systemSession = null
        doubaoSession?.stop(); doubaoSession = null
        session?.stop(); session = null
    }

    private fun startListening() {
        when (engine) {
            "doubao" -> startDoubaoListening()
            "system" -> startSystemListening()
            else -> startOfflineListening()
        }
    }

    private fun startDoubaoListening() {
        val key = appContext.getSharedPreferences("voice_call", Context.MODE_PRIVATE)
            .getString("doubao_api_key", "") ?: ""
        if (key.isBlank()) {
            note = "先点下面填豆包 API Key，已切离线本地识别"
            engine = "offline"
            startOfflineListening()
            return
        }
        preparing = "连接豆包云端识别…"
        val dv = DoubaoVoice(appContext, key)
        doubaoSession = dv
        dv.start(object : DoubaoVoice.Callbacks {
            override fun onReady() {
                if (!active || doubaoSession !== dv) return
                preparing = null; note = "豆包云端识别已连接"
            }
            override fun onLevel(level: Float) {
                if (!active || doubaoSession !== dv) return
                this@VoiceCallController.level = level
                if (level >= VoiceCallText.LOUD_LEVEL) lastLoudAt = System.currentTimeMillis()
            }
            override fun onPartial(text: String) {
                if (active && doubaoSession === dv) handlePartial(text)
            }
            override fun onFinal(text: String) {
                if (active && doubaoSession === dv) onUtterance(text)
            }
            override fun onUnheard() {
                if (active && doubaoSession === dv) this@VoiceCallController.onUnheard()
            }
            override fun onFatal(reason: String) {
                if (!active || doubaoSession !== dv) return
                doubaoSession = null
                engine = "offline"
                note = reason + "，已切离线本地识别"
                speaker?.announce("豆包识别没接上，已切离线识别。")
                startOfflineListening()
            }
        })
    }

    private fun startSystemListening() {
        preparing = "连接小米系统语音引擎…"
        val sys = SystemVoice(appContext)
        systemSession = sys
        var readyOnce = false
        sys.start(object : SystemVoice.Callbacks {
            override fun onReady(component: android.content.ComponentName) {
                if (!active || systemSession !== sys) return
                preparing = null
                if (!readyOnce) {
                    readyOnce = true
                    note = "小米系统引擎已连接（${component.packageName}）"
                }
            }
            override fun onLevel(level: Float) {
                if (!active || systemSession !== sys) return
                this@VoiceCallController.level = level
                if (level >= VoiceCallText.LOUD_LEVEL) lastLoudAt = System.currentTimeMillis()
            }
            override fun onPartial(text: String) {
                if (active && systemSession === sys) handlePartial(text)
            }
            override fun onFinal(text: String) {
                if (active && systemSession === sys) onUtterance(text)
            }
            override fun onUnheard() {
                if (active && systemSession === sys) this@VoiceCallController.onUnheard()
            }
            override fun onFatal(component: android.content.ComponentName?, error: Int) {
                if (!active || systemSession !== sys) return
                Log.e("VoiceSystemAsr", "fatal fallback offline component=" +
                    component?.flattenToShortString() + " error=$error " + SystemVoice.errorName(error))
                systemSession = null
                engine = "offline"
                note = "小米系统引擎拒绝（错误 $error ${SystemVoice.errorName(error)}），已切离线本地引擎"
                speaker?.announce("小米系统引擎没接上，已切离线识别。")
                startOfflineListening()
            }
        })
    }

    private fun startOfflineListening() {
        val gen = listenGen
        jobs += scope.launch(Dispatchers.IO) {
            runCatching {
                if (!OfflineVoice.ready(appContext)) {
                    preparing = "首次使用：下载离线语音模型（约199MB）…"
                    OfflineVoice.download(appContext) { f -> preparing = "下载离线语音模型 ${(f * 100).toInt()}%" }
                }
                if (!active || gen != listenGen) return@launch // hung up / switched engine
                if (!OfflineVoice.isLoaded()) preparing = "加载离线语音模型…"
                val s = OfflineVoice.create(appContext)
                if (!active || gen != listenGen) return@launch
                session = s
                preparing = null
                s.runContinuous(
                    onReady = { scope.launch { note = null } },
                    onLevel = { v -> scope.launch {
                        level = v
                        if (v >= VoiceCallText.LOUD_LEVEL) lastLoudAt = System.currentTimeMillis()
                    } },
                    onPartial = { t -> scope.launch { handlePartial(t) } },
                    onUtterance = { t -> scope.launch { onUtterance(t) } },
                    onUnheard = { scope.launch { onUnheard() } })
            }.onFailure { e ->
                scope.launch {
                    if (active) { note = (e.message ?: "语音识别启动失败") + "（挂断后重新点通话重试）"; preparing = null }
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
                        val quickSeq = if (VoiceCallText.normalize(partial) in
                                setOf("再来一下", "再来一次", "重复一下", "再滑一下")) lastQuickSeq
                            else VoiceCallText.quickSequence(partial)
                        if (quickSeq != null && (VoiceCallText.normalize(partial) != fastPartialText ||
                                System.currentTimeMillis() - fastPartialAt > 900) &&
                            !isOwnEcho(partial) &&
                            callLive?.hasPendingRequest != true) {
                            fastPartialText = VoiceCallText.normalize(partial)
                            fastPartialAt = System.currentTimeMillis()
                            // A new basic op cancels whatever the model was
                            // still doing (e.g. hunting how to close Douyin).
                            if (callLive?.running == true) { cancelGen++; suppressNextReply = true; vm?.stop() }
                            fastFinalSkipText = fastPartialText
                            fastFinalSkipAt = System.currentTimeMillis()
                            if (speaking) speaker?.stop()
                            lastHeard = partial; lastAcceptedAt = System.currentTimeMillis(); unheardStreak = 0
                            latency("partial-to-dispatch", fastPartialAt)
                            lastQuickSeq = quickSeq
                            runSequence(quickSeq)
                        }
                        // 停 heard mid-sentence interrupts at once, without
                        // waiting for the endpoint silence.
                        if (VoiceCallText.isStopCommand(VoiceCallText.correctHeard(t))) onUtterance(t)
                        // Any real speech over the reply stops the reply NOW, not at
                        // the endpoint: asking the next question must not compete
                        // with the previous answer still being read.
                        else if (speaking && VoiceCallText.isBargeInPartial(t, echoTexts())) {
                            adapt(-1); speaker?.stop()
                        }
    }

    /** Typed send in this conversation while the call is up: stop reading the old reply at once. */
    fun onTypedSend(id: String?) {
        if (active && id != null && id == sessionId) { speaker?.stop(); spokenRemaining = emptyList() }
    }

    fun end() {
        if (!active) return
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
                val addressedNow = partial.isNotBlank() &&
                    VoiceCallText.isAddressedOpening(VoiceCallText.normalize(partial))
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
                val addressedPartial = if (partial.isNotBlank() &&
                    VoiceCallText.isAddressedOpening(VoiceCallText.normalize(partial))) partial else ""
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
                    if (e.seq <= baselineSeq) continue
                    baselineSeq = maxOf(baselineSeq, e.seq)
                    when (e.type) {
                        // A new user turn -- typed in the composer or spoken -- ends
                        // whatever the previous reply was still saying. This is the
                        // typed-path half of the sync fix; voice barges in on partial.
                        "user/message" -> { speaker?.stop(); spokenRemaining = emptyList() }
                        "assistant/message" -> {
                            val text = textOf(e.data.o("message")?.get("content"))
                            if (suppressNextReply) {
                                // Cancelled turn's late reply: generation
                                // invalidated by 不用了, never spoken.
                                suppressNextReply = false
                            } else if (text.isNotBlank()) { lastReply = text; lastReplyAt = System.currentTimeMillis(); spokenRemaining = speaker?.speakReply(text, detailScale).orEmpty() }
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
        fastPartialText = ""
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
        // Addressed-speech gate: not addressed to DSH = silent. No history
        // entry, no TTS interruption, no note, no confirmation prompt; a
        // running task keeps executing undisturbed. Unclear is silent too.
        val engaged = now - callStartedAt < ENGAGED_MS ||
            (lastAcceptedAt > 0 && now - lastAcceptedAt < ENGAGED_MS) ||
            (lastReplyAt > 0 && now - lastReplyAt < ENGAGED_MS) ||
            spokenRemaining.isNotEmpty()
        if (engaged && !live.running && !speaking && VoiceCallText.isUnclearHeard(text)) {
            announceUnheard()
            return
        }
        if (VoiceCallText.intentGate(text, busy = live.running || speaking, engaged = engaged) ==
            VoiceCallText.Gate.IGNORE) {
            // Addressed but not understood: say so once, never bounce to
            // typing. Clear side talk (isUnclearHeard false) stays silent.
            if (engaged && !live.running && !speaking && VoiceCallText.isUnclearHeard(text)) {
                announceUnheard()
            }
            return
        }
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
        // "继续/展开/念全文" resumes the skipped part of the last reply
        // instead of becoming a new model turn.
        if (spokenRemaining.isNotEmpty() && VoiceCallText.isContinueCommand(text) && !live.running) {
            adapt(1)
            lastHeard = text; note = null; lastAcceptedAt = now
            val batch = VoiceCallText.continuationBatch(spokenRemaining, VoiceCallText.wantsFullRead(text))
            spokenRemaining = batch.remaining
            speaker?.speakText(batch.spoken)
            return
        }
        // Already fired from the partial: the final is the same command.
        if (VoiceCallText.normalize(text) == fastFinalSkipText &&
            now - fastFinalSkipAt < 4_000) { fastFinalSkipText = ""; return }
        // Instant screen ops that arrived as a final (partial missed):
        // run locally, no model turn, stay in the current app.
        val finalSeq = if (VoiceCallText.normalize(text) in
                setOf("再来一下", "再来一次", "重复一下", "再滑一下")) lastQuickSeq
            else VoiceCallText.quickSequence(text)
        finalSeq?.let { seq ->
            if (live.running) { cancelGen++; suppressNextReply = true; vm.stop() }
            if (runSequence(seq)) {
                lastQuickSeq = seq
                lastHeard = text; lastAcceptedAt = now; spokenRemaining = emptyList(); unheardStreak = 0
                return
            }
        }
        lastHeard = text
        note = null
        lastAcceptedAt = now
        unheardStreak = 0
        spokenRemaining = emptyList()
        // Dual-channel instruction: full text once per call/session, then
        // only the marker (VoicePrompt) -- not the whole prompt per sentence.
        val target = sessionId ?: vm.id
        val suffix = if (instructedSessions.add(target)) VoicePrompt.FULL else VoicePrompt.SHORT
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
     * (streaming actions), narrating the process briefly. A cancel
     * (generation bump) stops remaining steps at once.
     */
    private fun runSequence(seq: List<VoiceCallText.QuickCommand>): Boolean {
        val gen = cancelGen
        quickJobs += scope.launch {
            for ((i, step) in seq.withIndex()) {
                if (gen != cancelGen || !active) return@launch
                if (step.kind == VoiceCallText.Quick.OPEN_APP)
                    speaker?.announce("好，正在打开${step.appName}。")
                else if (i > 0 && step.kind == VoiceCallText.Quick.COMMENTS)
                    speaker?.announce("已打开，正在进评论区。")
                else if (i > 0 && step.kind == VoiceCallText.Quick.REPLY)
                    speaker?.announce("已打开，正在进消息。")
                else if (i > 0 && step.kind == VoiceCallText.Quick.SEARCH)
                    speaker?.announce("已打开，正在进搜索。")
                val t0 = System.currentTimeMillis()
                if (!runQuick(step)) {
                    note = "没找到入口，你再说一次"
                    speaker?.announce("没找到入口，你再说一次。")
                    return@launch
                }
                latency("step-" + step.kind, t0)
                if (step.kind == VoiceCallText.Quick.OPEN_APP) {
                    val pkg = VoiceCallText.QUICK_APPS[step.appName]
                    var waited = 0L
                    while (pkg != null && DshAccessibilityService.foregroundPackage.value != pkg &&
                        waited < 2_500 && gen == cancelGen && active) {
                        delay(100); waited += 100
                    }
                    if (pkg != null && DshAccessibilityService.foregroundPackage.value != pkg) {
                        note = "${step.appName}没打开，你再说一次"
                        speaker?.announce("${step.appName}没打开，你再说一次。")
                        return@launch
                    }
                    delay(250)
                    if (seq.size == 1 && gen == cancelGen) speaker?.announce("已打开。")
                } else if (i == seq.lastIndex && seq.size > 1) {
                    delay(250)
                    if (gen == cancelGen) speaker?.announce(step.label + "。")
                }
            }
        }
        return true
    }

    /**
     * Run a quick screen op straight through accessibility. True when it
     * was dispatched; false falls through to the model (no accessibility,
     * like/comment button not found outside known video apps, app missing).
     * Benign navigation only -- send/delete/pay never take this path, and
     * a pending approval card blocks it in the caller.
     */
    private fun runQuick(quick: VoiceCallText.QuickCommand): Boolean {
        val svc = DshAccessibilityService.instance
        val dm = appContext.resources.displayMetrics
        val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
        // Node search runs off-main (a full snapshot on the main thread was
        // the visible lag on 评论/点赞); known video-app rail positions are
        // the instant fallback when no labelled node is found.
        fun tapNode(fallback: Pair<Float, Float>?, rightSideOnly: Boolean = true, vararg words: String): Boolean {
            if (svc == null && fallback == null) return false
            if (fallback != null && svc != null) {
                scope.launch(Dispatchers.IO) { svc.tap(w * fallback.first, h * fallback.second, 40) }
                return true
            }
            val gen = cancelGen
            quickJobs += scope.launch(Dispatchers.IO) {
                if (gen != cancelGen) return@launch
                val fgNow = DshAccessibilityService.foregroundPackage.value
                val snap = if (cachedSnapshot != null && cachedPkg == fgNow &&
                    System.currentTimeMillis() - cachedAt < 3_000) cachedSnapshot
                else svc?.let { runCatching { it.snapshot() }.getOrNull() }
                    .also { cachedSnapshot = it; cachedPkg = fgNow; cachedAt = System.currentTimeMillis() }
                if (gen != cancelGen) return@launch
                val hit = snap?.elements
                    ?.firstOrNull { e ->
                        val label = listOfNotNull(e.text, e.desc).joinToString(" ")
                        words.any { it in label } && (!rightSideOnly || e.x > w * 0.55f)
                    }
                when {
                    hit != null && svc != null -> svc.tap(hit.x.toFloat(), hit.y.toFloat())
                    fallback != null && svc != null -> svc.tap(w * fallback.first, h * fallback.second, 40)
                    else -> scope.launch { note = "没找到入口，你再说一次" }
                }
            }
            return true
        }
        fun tapAt(x: Float, y: Float): Boolean {
            if (svc == null) return false
            scope.launch(Dispatchers.IO) { svc.tap(w * x, h * y, 40) }; return true
        }
        val fg = DshAccessibilityService.foregroundPackage.value
        val videoApp = fg in setOf("com.ss.android.ugc.aweme", "tv.danmaku.bili", "com.xingin.xhs")
        val done = when (quick.kind) {
            VoiceCallText.Quick.OPEN_APP -> {
                val pkg = VoiceCallText.QUICK_APPS[quick.appName]
                val intent = pkg?.let { appContext.packageManager.getLaunchIntentForPackage(it) }
                if (intent == null) false else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { appContext.startActivity(intent) }.isSuccess
                }
            }
            VoiceCallText.Quick.CLOSE_APP -> {
                // Home at once + kill background process: no model hunt for
                // how to close, no recents swipe dance.
                val pkg = VoiceCallText.QUICK_APPS[quick.appName] ?: fg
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
            else -> {
                if (svc == null) false else when (quick.kind) {
                    // "往下滑" = next video: finger swipes up. 220 ms, centre column.
                    VoiceCallText.Quick.SWIPE_NEXT -> { scope.launch(Dispatchers.IO) { svc.swipe(w * 0.5f, h * 0.75f, w * 0.5f, h * 0.25f, 160) }; true }
                    VoiceCallText.Quick.SWIPE_PREV -> { scope.launch(Dispatchers.IO) { svc.swipe(w * 0.5f, h * 0.25f, w * 0.5f, h * 0.75f, 160) }; true }
                    VoiceCallText.Quick.SWIPE_LEFT -> { scope.launch(Dispatchers.IO) { svc.swipe(w * 0.82f, h * 0.5f, w * 0.18f, h * 0.5f, 160) }; true }
                    VoiceCallText.Quick.SWIPE_RIGHT -> { scope.launch(Dispatchers.IO) { svc.swipe(w * 0.18f, h * 0.5f, w * 0.82f, h * 0.5f, 160) }; true }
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
                    } else tapNode(null, true, "点赞", "赞")
                    VoiceCallText.Quick.COMMENTS ->
                        tapNode(if (fg == "com.ss.android.ugc.aweme") 0.92f to 0.68f else null, true, "评论")
                    VoiceCallText.Quick.REPLY ->
                        tapNode(if (fg == "com.ss.android.ugc.aweme") 0.72f to 0.965f else null, false, "消息", "回复")
                    VoiceCallText.Quick.FOLLOW ->
                        tapNode(if (fg == "com.ss.android.ugc.aweme") 0.92f to 0.535f else null, true, "关注")
                    VoiceCallText.Quick.FAVORITE ->
                        tapNode(if (fg == "com.ss.android.ugc.aweme") 0.92f to 0.775f else null, true, "收藏")
                    VoiceCallText.Quick.SHARE ->
                        tapNode(if (fg == "com.ss.android.ugc.aweme") 0.92f to 0.865f else null, true, "分享")
                    VoiceCallText.Quick.REFRESH -> {
                        scope.launch(Dispatchers.IO) { svc.swipe(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.62f, 180) }; true
                    }
                    VoiceCallText.Quick.TAP_CENTER -> tapAt(0.5f, 0.45f)
                    VoiceCallText.Quick.SEARCH ->
                        tapNode(if (fg == "com.ss.android.ugc.aweme") 0.92f to 0.055f else null, false, "搜索")
                    VoiceCallText.Quick.PLAY_PAUSE -> if (videoApp) {
                        scope.launch(Dispatchers.IO) { svc.tap(w * 0.5f, h * 0.45f, 40) }; true
                    } else false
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
                @Suppress("DEPRECATION") am.isSpeakerphoneOn = true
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
            @Suppress("DEPRECATION") am.isSpeakerphoneOn = false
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
        private const val ECHO_TAIL_MS = 1_500L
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
    Column(Modifier.fillMaxSize().background(c.bgBase).statusBarsPadding().navigationBarsPadding()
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
        Spacer(Modifier.height(8.dp))
        Text("识别：" + call.engineLabel + "（点按切换）",
            Modifier.clip(Radius.sm).background(c.bgLayer2)
                .pressable({ call.switchEngine() }, Radius.sm)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            style = DshType.xs13m, color = c.labelSecondary)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("朗读：" + call.ttsLabel + "（点按切换）",
                Modifier.clip(Radius.sm).background(c.bgLayer2)
                    .pressable({ call.switchTtsVoice() }, Radius.sm)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                style = DshType.xs13m, color = c.labelSecondary)
            Text("语速：" + call.ttsRateLabel,
                Modifier.clip(Radius.sm).background(c.bgLayer2)
                    .pressable({ call.switchTtsRate() }, Radius.sm)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                style = DshType.xs13m, color = c.labelSecondary)
        }
        Spacer(Modifier.height(8.dp))
        var showKeyDialog by remember { mutableStateOf(false) }
        Text(if (call.hasDoubaoKey) "豆包 API Key：已填写（点按修改）" else "豆包 API Key：未填写（点按填写）",
            Modifier.clip(Radius.sm).background(c.bgLayer2)
                .pressable({ showKeyDialog = true }, Radius.sm)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            style = DshType.xs13m, color = c.labelSecondary)
        if (showKeyDialog) {
            var keyText by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { showKeyDialog = false },
                title = { Text("豆包 API Key") },
                text = {
                    Column {
                        Text("在火山引擎语音技术控制台开通豆包流式语音识别 2.0 后，复制 API Key 粘贴到这里。只存在本机，不进聊天记录。",
                            style = DshType.xs13, color = c.labelSecondary)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(keyText, { keyText = it }, singleLine = true,
                            placeholder = { Text("粘贴 API Key") })
                    }
                },
                confirmButton = {
                    TextButton(onClick = { call.setDoubaoKey(keyText); showKeyDialog = false }) { Text("保存") }
                },
                dismissButton = {
                    TextButton(onClick = { showKeyDialog = false }) { Text("取消") }
                })
        }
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
