package io.github.jackwener.dsh.feature.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.provider.Settings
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
import io.github.jackwener.dsh.core.session.o
import io.github.jackwener.dsh.core.session.textOf
import io.github.jackwener.dsh.feature.conversation.ConversationController
import io.github.jackwener.dsh.feature.settings.PermissionCatalog
import io.github.jackwener.dsh.service.VoiceCallService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Edge Xiaoxiao neural TTS first (the voice Evan picked), streamed in
 * breath-sized chunks with explicit pauses; the tuned system voice is the
 * fallback when Edge cannot be reached. One short spoken reply at a time:
 * a new reply replaces queued speech, a new user turn flushes it at once.
 * Edge failure before any sound falls back; failure after speech started
 * does not repeat the reply in the other voice.
 */
private class Speaker(context: Context, private val scope: CoroutineScope) {
    var speaking by mutableStateOf(false)
        private set
    /** Chunk actually playing now, for echo checks. */
    var currentText: String = ""
        private set
    /** Only true once Edge has failed AND the fallback has no Chinese voice. */
    var chineseMissing by mutableStateOf(false)
        private set
    private var systemReady = false
    private var systemChineseMissing = false
    /** System-fallback chunks waiting their turn. */
    private val pending = ArrayDeque<String>()
    /** Everything queued or playing, oldest first; echo checks run against all of it. */
    private var queuedTextsState: List<String> = emptyList()
    val queuedTexts: List<String> get() = queuedTextsState
    private var seq = 0
    private var generation = 0
    private var currentId: String? = null
    private var pauseJob: Job? = null
    private var edgeJob: Job? = null
    private var edgeSession: EdgeTtsSession? = null
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        scope.launch {
            if (status != TextToSpeech.SUCCESS) {
                systemChineseMissing = true
                if (pending.isNotEmpty()) { pending.clear(); finishSpeech() }
                return@launch
            }
            val r = tts.setLanguage(Locale.SIMPLIFIED_CHINESE)
            systemChineseMissing = r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED
            if (systemChineseMissing) tts.language = Locale.getDefault()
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
                tts.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            }
            systemReady = true
            speakNextSystem(generation)
        }
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { scope.launch {
                if (id == currentId) speaking = true
            } }
            override fun onDone(id: String?) { scope.launch { onChunkDone(id) } }
            @Deprecated("deprecated") override fun onError(id: String?) { scope.launch { onChunkDone(id) } }
            override fun onError(id: String?, code: Int) { scope.launch { onChunkDone(id) } }
        })
    }

    /** Speak one assistant reply, short spoken form; stale speech is dropped first. */
    fun speakReply(text: String) {
        val spoken = VoiceCallText.spokenReply(text)
        if (spoken.isBlank()) return
        speakChunks(VoiceCallText.speechChunks(spoken))
    }

    /** Short announcement (approval, error): replaces queued speech, never queues behind it. */
    fun announce(text: String) {
        speakChunks(VoiceCallText.speechChunks(text))
    }

    private fun speakChunks(chunks: List<String>) {
        if (chunks.isEmpty()) return
        stop()
        val gen = generation
        queuedTextsState = chunks
        currentText = chunks.first()
        speaking = true
        // One chunk per line: EdgeTtsProtocol turns lines into breath pauses,
        // and audio streams back while later chunks are still synthesising.
        val session = EdgeTtsSession(chunks.joinToString("\n"))
        edgeSession = session
        edgeJob = scope.launch {
            try {
                session.run { if (gen == generation) chineseMissing = false }
                if (gen == generation) finishSpeech()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: EdgeTtsException) {
                if (gen != generation) return@launch
                if (e.playedAudio) finishSpeech() else fallbackToSystem(chunks, gen)
            } catch (t: Throwable) {
                if (gen == generation) fallbackToSystem(chunks, gen)
            } finally {
                if (gen == generation) {
                    edgeSession = null
                    edgeJob = null
                }
            }
        }
    }

    private fun fallbackToSystem(chunks: List<String>, gen: Int) {
        if (gen != generation) return
        chineseMissing = systemChineseMissing
        edgeSession = null
        edgeJob = null
        pending.addAll(chunks)
        speaking = true
        speakNextSystem(gen)
        // If the system voice never becomes ready, do not leave the call
        // stuck in 朗读中 forever.
        scope.launch {
            delay(SYSTEM_READY_TIMEOUT_MS)
            if (gen == generation && !systemReady && pending.isNotEmpty()) {
                pending.clear()
                finishSpeech()
            }
        }
    }

    private fun finishSpeech() {
        speaking = false
        currentText = ""
        queuedTextsState = emptyList()
        edgeSession = null
        edgeJob = null
    }

    private fun speakNextSystem(gen: Int) {
        if (gen != generation || !systemReady || currentId != null) return
        val chunk = pending.removeFirstOrNull() ?: run {
            if (edgeJob?.isActive != true) finishSpeech()
            return
        }
        val prosody = VoiceCallText.prosodyFor(chunk)
        tts.setSpeechRate(prosody.rate)
        tts.setPitch(prosody.pitch)
        val id = "vc${seq++}"
        currentId = id
        currentText = chunk
        speaking = true
        val params = android.os.Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        if (tts.speak(chunk, TextToSpeech.QUEUE_FLUSH, params, id) == TextToSpeech.ERROR) {
            currentId = null
            currentText = ""
            speakNextSystem(gen)
        }
    }

    private fun onChunkDone(id: String?) {
        if (id == null || id != currentId) return
        val finished = currentText
        currentId = null
        currentText = ""
        if (pending.isEmpty()) {
            if (edgeJob?.isActive != true) finishSpeech()
            return
        }
        val gen = generation
        val pause = VoiceCallText.prosodyFor(finished).pauseAfterMs
        pauseJob = scope.launch {
            delay(pause)
            speakNextSystem(gen)
        }
    }

    fun stop() {
        generation++
        edgeSession?.stop(); edgeSession = null
        edgeJob?.cancel(); edgeJob = null
        pauseJob?.cancel(); pauseJob = null
        pending.clear(); currentId = null; currentText = ""
        queuedTextsState = emptyList(); speaking = false
        runCatching { tts.stop() }
    }

    fun shutdown() { stop(); runCatching { tts.shutdown() } }

    private companion object {
        const val SYSTEM_READY_TIMEOUT_MS = 3_000L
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

    private var session: OfflineVoice.Session? = null
    private var jobs = mutableListOf<Job>()
    private var baselineSeq = Long.MAX_VALUE
    private var announcedApproval: String? = null
    private var lastUtteranceAt = 0L
    private var lastUtterance = ""
    private var callStartedAt = 0L
    private var lastLoudAt = 0L
    private var focusRequest: AudioFocusRequest? = null

    fun micGranted() = ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED
    fun accessibilityOn() = PermissionCatalog.byId("accessibility")?.check?.invoke(appContext) == true

    /** Starts the call on [vm]'s current conversation. Caller ensures mic permission. */
    fun start(vm: ConversationController) {
        if (active) { minimized = false; return }
        this.vm = vm
        sessionId = vm.id
        active = true; minimized = false; note = null; partial = ""; lastHeard = ""; lastReply = ""
        announcedApproval = null
        callStartedAt = System.currentTimeMillis(); lastLoudAt = 0L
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
        jobs += scope.launch(Dispatchers.IO) {
            runCatching {
                if (!OfflineVoice.ready(appContext)) {
                    preparing = "首次使用：下载离线语音模型（约199MB）…"
                    OfflineVoice.download(appContext) { f -> preparing = "下载离线语音模型 ${(f * 100).toInt()}%" }
                }
                if (!active) return@launch // hung up while downloading: never open the mic
                if (!OfflineVoice.isLoaded()) preparing = "加载离线语音模型…"
                val s = OfflineVoice.create(appContext)
                if (!active) return@launch
                session = s
                preparing = null
                s.runContinuous(
                    onReady = { scope.launch { note = null } },
                    onLevel = { v -> scope.launch {
                        level = v
                        if (v >= VoiceCallText.LOUD_LEVEL) lastLoudAt = System.currentTimeMillis()
                    } },
                    onPartial = { t -> scope.launch {
                        if (!active) return@launch
                        partial = t
                        // 停 heard mid-sentence interrupts at once, without
                        // waiting for the endpoint silence.
                        if (VoiceCallText.isStopCommand(t) && speaking) onUtterance(t)
                        // Any real speech over the reply stops the reply NOW, not at
                        // the endpoint: asking the next question must not compete
                        // with the previous answer still being read.
                        else if (speaking && VoiceCallText.isBargeInPartial(t, speaker?.queuedTexts.orEmpty()))
                            speaker?.stop()
                    } },
                    onUtterance = { t -> scope.launch { onUtterance(t) } })
            }.onFailure { e ->
                scope.launch {
                    if (active) { note = (e.message ?: "语音识别启动失败") + "（挂断后重新点通话重试）"; preparing = null }
                }
            }
        }
    }

    /** Typed send in this conversation while the call is up: stop reading the old reply at once. */
    fun onTypedSend(id: String?) {
        if (active && id != null && id == sessionId) speaker?.stop()
    }

    fun end() {
        if (!active) return
        active = false; preparing = null; partial = ""; level = 0f
        session?.stop(); session = null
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
        vm = null; sessionId = null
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
                val live = vm.live.value
                val now = System.currentTimeMillis()
                val userSpeaking = VoiceCallText.isUserSpeaking(
                    partial, VoiceCallText.isEchoOfAny(partial, speaker?.queuedTexts.orEmpty()),
                    speaking, level, if (lastLoudAt == 0L) Long.MAX_VALUE else now - lastLoudAt)
                if (userSpeaking) frame++
                val wave = VoiceCallText.wave(level, frame)
                val short = VoiceCallText.islandShort(preparing != null, live.hasPendingRequest,
                    userSpeaking, wave, speaking, live.running)
                val text = when {
                    live.hasPendingRequest -> "需要你确认，请看屏幕点一下"
                    preparing != null -> preparing!!
                    userSpeaking && partial.isNotBlank() -> "你说：" + partial.take(40)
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

    /** Speak replies as they land; announce approvals; end if the user switches conversation. */
    private fun observeLive(vm: ConversationController) {
        jobs += scope.launch {
            vm.live.collect { live ->
                if (!active) return@collect
                if (live.sessionId != sessionId) { end(); return@collect }
                for (e in live.events) {
                    if (e.seq <= baselineSeq) continue
                    baselineSeq = maxOf(baselineSeq, e.seq)
                    when (e.type) {
                        // A new user turn -- typed in the composer or spoken -- ends
                        // whatever the previous reply was still saying. This is the
                        // typed-path half of the sync fix; voice barges in on partial.
                        "user/message" -> speaker?.stop()
                        "assistant/message" -> {
                            val text = textOf(e.data.o("message")?.get("content"))
                            if (text.isNotBlank()) { lastReply = text; speaker?.speakReply(text) }
                        }
                        "app/error" -> speaker?.announce("出错了，请看屏幕。")
                    }
                }
                val pendingKey = live.approval?.requestKey ?: live.permission?.requestKey ?: live.takeover?.requestKey
                if (pendingKey != null && pendingKey != announcedApproval) {
                    announcedApproval = pendingKey
                    speaker?.announce("需要你确认，请看屏幕点一下。")
                }
                if (pendingKey == null) announcedApproval = null
            }
        }
    }

    private fun onUtterance(raw: String) {
        if (!active) return
        val text = raw.trim()
        partial = ""
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        if (text == lastUtterance && now - lastUtteranceAt < 1500) return // recogniser double-fire
        lastUtterance = text; lastUtteranceAt = now
        if (VoiceCallText.isNoiseUtterance(text)) return // filler / hallucination, not a command
        val vm = vm ?: return
        val live = vm.live.value
        // 停/等一下: stop speech, the run and any queued action, whatever the state.
        if (VoiceCallText.isStopCommand(text)) {
            lastHeard = text
            speaker?.stop()
            if (live.running) vm.stop()
            note = "已停。继续说下一件事就行"
            return
        }
        if (speaking) {
            // Hearing our own TTS is not barge-in; anything else is.
            if (VoiceCallText.isEchoOfAny(text, speaker?.queuedTexts.orEmpty())) return
            speaker?.stop()
        }
        if (VoiceCallText.looksSensitive(text)) {
            note = "密码/验证码不要语音输入，请在屏幕上自己填"
            speaker?.announce("密码和验证码请自己在屏幕上填。")
            return
        }
        if (live.hasPendingRequest) {
            note = "先在屏幕上确认那张卡片，确认完再说话"
            return
        }
        lastHeard = text
        note = null
        // Running: steer into the turn (插话改方向). Idle: a new turn.
        vm.send(text, now = live.running)
    }

    private fun requestFocus() {
        val am = appContext.getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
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
    }

    companion object {
        /** Island refresh cadence: wave frames while speaking, near-free signature checks otherwise. */
        private const val ISLAND_TICK_MS = 280L
        @Volatile private var instance: VoiceCallController? = null
        fun get(context: Context): VoiceCallController =
            instance ?: synchronized(this) {
                instance ?: VoiceCallController(context.applicationContext).also { instance = it }
            }
    }
}

/** Phase line for the call UI, derived from call + session state. */
fun voiceCallPhase(call: VoiceCallController, live: SessionLive): String = when {
    call.preparing != null -> call.preparing!!
    live.hasPendingRequest -> "等你确认（看屏幕）"
    call.speaking -> "朗读中（说话可打断）"
    live.running -> "思考/操控中（说话可插话，说“停”可停）"
    else -> "听着呢，直接说"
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
            Text("Edge 语音没连上，系统也没有中文朗读语音包，回复可能读不出来（文字照常显示）。",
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
