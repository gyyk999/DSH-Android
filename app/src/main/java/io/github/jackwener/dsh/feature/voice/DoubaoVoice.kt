package io.github.jackwener.dsh.feature.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.concurrent.thread
import kotlin.math.sqrt

/**
 * Doubao streaming ASR 2.0 (volc.seedasr.sauc.duration) over WebSocket:
 * binary v1 framing, gzip JSON full-client request with hotwords, then
 * 200 ms PCM16/16k audio frames. API key comes from settings (never
 * hard-coded, never logged). Any failure -> onFatal, caller falls back
 * to the local offline model. Local quick commands/barge-in stay in the
 * call controller: partials feed the same handlePartial path.
 */
class DoubaoVoice(private val context: Context, private val apiKey: String,
    private val extraHotwords: List<String> = emptyList()) {
    interface Callbacks {
        fun onReady()
        fun onLevel(level: Float)
        fun onPartial(text: String)
        fun onFinal(text: String)
        fun onUnheard()
        fun onFatal(reason: String)
    }

    private val stopped = AtomicBoolean(false)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var record: AudioRecord? = null
    private var seq = 1
    private var lastPartial = ""
    private var pendingFinal = ""
    @Volatile private var finalGen = 0
    private var heardSpeechAt = 0L
    private var retries = 0
    private var totalReconnects = 0
    private val reconnecting = AtomicBoolean(false)
    // Definite utterances already consumed. The server resends the whole
    // utterances array on every message; without this each resend was
    // re-appended to pendingFinal, so one sentence grew into repeats.
    private val seenDefinite = mutableListOf<String>()
    // Hard dedup by utterance slot (start_time when the server sends it):
    // a definite slot is consumed exactly once, even if the server later
    // rewrites its text/punctuation or resends the whole array.
    private val consumedSlots = mutableSetOf<String>()

    fun stop() {
        stopped.set(true); finalGen++; pendingFinal = ""
        runCatching { ws?.cancel() }; ws = null
        runCatching { record?.stop() }; runCatching { record?.release() }; record = null
    }

    @SuppressLint("MissingPermission")
    fun start(cb: Callbacks) {
        if (apiKey.isBlank()) { cb.onFatal("未填豆包 API Key"); return }
        val request = Request.Builder()
            .url("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async")
            .header("X-Api-Key", apiKey)
            .header("X-Api-Resource-Id", "volc.seedasr.sauc.duration")
            .header("X-Api-Request-Id", UUID.randomUUID().toString())
            .header("X-Api-Connect-Id", UUID.randomUUID().toString())
            .build()
        val client = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS).build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "open code=" + response.code)
                retries = 0; reconnecting.set(false); seq = 1
                webSocket.send(frame(0x1, 0x1, seq++, gzip(fullRequest())))
                cb.onReady()
                startMic(webSocket, cb)
            }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (stopped.get()) return
                runCatching { parse(bytes.toByteArray(), cb) }
                    .onFailure { Log.w(TAG, "parse fail: " + it.message) }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (stopped.get()) return
                val detail = listOfNotNull(response?.code?.let { "HTTP $it" }, t.message).joinToString(" ")
                Log.e(TAG, "failure $detail")
                if (response?.code !in listOf(401, 403) && retries < 2 && totalReconnects < 6) reconnect(cb)
                else { stop(); cb.onFatal("豆包识别连接失败" + if (detail.isBlank()) "" else "（$detail）") }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (stopped.get()) return
                if (retries < 2 && totalReconnects < 6) reconnect(cb)
                else { stop(); cb.onFatal("豆包识别已断开（$code" + (if (reason.isBlank()) "" else " $reason") + "）") }
            }
        })
    }

    private fun reconnect(cb: Callbacks) {
        if (!reconnecting.compareAndSet(false, true)) return // onFailure+onClosed can both fire
        retries++; totalReconnects++
        runCatching { ws?.cancel() }; ws = null
        // Flush a half-finished sentence instead of silently dropping it.
        if (pendingFinal.isNotEmpty()) { val m = pendingFinal; cb.onFinal(m) }
        // New connection = new utterance stream; stale merge state must
        // not leak into it.
        finalGen++; pendingFinal = ""; lastPartial = ""; seenDefinite.clear(); consumedSlots.clear(); consumedSlots.clear()
        runCatching { record?.stop() }; runCatching { record?.release() }; record = null
        thread(name = "doubao-reconnect", isDaemon = true) {
            Thread.sleep(1000L * retries)
            if (!stopped.get()) start(cb)
        }
    }

    private fun fullRequest(): ByteArray {
        val hotwords = JSONArray()
        // Hotwords only for proper names ASR would otherwise mangle.
        // Common command words （返回/暂停/关闭/收藏…) are deliberately
        // absent: boosting them also boosts video lines into commands.
        // The correction table covers their mishearings instead.
        (listOf("抖音", "DSH", "微信", "哔哩哔哩", "小红书", "续火花", "私信") +
            extraHotwords.filter { it.length in 2..12 }).distinct().take(80).forEach {
            hotwords.put(JSONObject().put("word", it))
        }
        val contextJson = JSONObject()
            .put("hotwords", hotwords)
            .put("context_type", "dialog_ctx")
            .toString()
        val json = JSONObject()
            .put("user", JSONObject().put("uid", "dsh-android"))
            .put("audio", JSONObject()
                .put("format", "pcm").put("rate", 16000).put("bits", 16).put("channel", 1)
                .put("language", "zh-CN"))
            .put("request", JSONObject()
                .put("model_name", "bigmodel")
                .put("enable_itn", true).put("enable_punc", true)
                .put("enable_nonstream", true)
                .put("show_utterances", true)
                .put("end_window_size", 800)
                .put("corpus", JSONObject().put("context", contextJson)))
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    /** Binary v1 frame: 4B header + 4B seq + 4B payload size + payload. */
    private fun frame(msgType: Int, flags: Int, sequence: Int, payload: ByteArray): ByteString {
        val buf = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put(0x11.toByte())
        buf.put(((msgType shl 4) or flags).toByte())
        buf.put(0x11.toByte()) // JSON serialization + gzip (audio payload also gzipped)
        buf.put(0)
        buf.putInt(sequence)
        buf.putInt(payload.size)
        buf.put(payload)
        return buf.array().toByteString()
    }

    private fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }
    private fun gunzip(data: ByteArray): ByteArray =
        GZIPInputStream(data.inputStream()).readBytes()

    private fun parse(data: ByteArray, cb: Callbacks) {
        if (data.size < 4) return
        val msgType = (data[1].toInt() ushr 4) and 0xF
        val flags = data[1].toInt() and 0xF
        val compression = data[2].toInt() and 0xF
        var offset = 4
        if (flags and 0x1 != 0 || flags and 0x2 != 0) offset += 4 // sequence
        if (msgType == 0xF) { // error
            if (data.size >= offset + 8) {
                val code = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int
                Log.e(TAG, "server error code=$code")
                if (!stopped.get()) { stop(); cb.onFatal("豆包识别出错（$code）") }
            }
            return
        }
        if (data.size < offset + 4) return
        val size = ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int
        offset += 4
        if (size < 0 || offset + size > data.size) return
        var payload = data.copyOfRange(offset, offset + size)
        if (compression == 1) payload = runCatching { gunzip(payload) }.getOrElse { return }
        val json = JSONObject(String(payload, Charsets.UTF_8))
        val result = json.optJSONObject("result") ?: return
        val utterances = result.optJSONArray("utterances")
        if (utterances != null && utterances.length() > 0) {
            val definite = mutableListOf<String>()
            val definiteSlots = mutableListOf<String>()
            var partialText = ""
            val textCounts = mutableMapOf<String, Int>()
            for (i in 0 until utterances.length()) {
                val u = utterances.optJSONObject(i) ?: continue
                val text = u.optString("text").trim()
                if (text.isEmpty()) continue
                if (u.optBoolean("definite")) {
                    definite += text
                    val start = u.optLong("start_time", -1L)
                    val occ = textCounts.getOrDefault(text, 0); textCounts[text] = occ + 1
                    definiteSlots += if (start >= 0) "t$start" else "x$text#$occ"
                } else partialText = text
            }
            // Consume each definite slot exactly once. Cumulative resends,
            // punctuation rewrites and array resets all map to slots
            // already consumed, so one spoken sentence can never replay.
            val fresh = definite.filterIndexed { idx, _ -> consumedSlots.add(definiteSlots[idx]) }
            seenDefinite.clear(); seenDefinite += definite
            for (text in fresh) {
                lastPartial = ""
                // Merge definite fragments of one long sentence and wait
                // briefly for continuation before dispatch. A fragment
                // that already contains the pending text replaces it
                // instead of being appended again.
                pendingFinal = when {
                    pendingFinal.isEmpty() || text.startsWith(pendingFinal) -> text
                    pendingFinal.endsWith(text) -> pendingFinal
                    else -> pendingFinal + text
                }
                cb.onPartial(pendingFinal) // realtime display, not fragmented dispatch
                val gen = ++finalGen
                thread(name = "doubao-final-merge", isDaemon = true) {
                    Thread.sleep(VoiceCallText.turnMergeWaitMs(pendingFinal))
                    if (!stopped.get() && gen == finalGen && pendingFinal.isNotEmpty()) {
                        val merged = pendingFinal; pendingFinal = ""
                        Log.i(TAG, "final merged len=" + merged.length)
                        cb.onFinal(merged)
                    }
                }
            }
            if (fresh.isEmpty() && partialText.isNotEmpty() && partialText != lastPartial) {
                lastPartial = partialText
                // User is still speaking: hold pending final, flush later
                // if no further definite fragment arrives.
                val gen = ++finalGen
                if (pendingFinal.isNotEmpty()) thread(name = "doubao-final-merge", isDaemon = true) {
                    Thread.sleep(maxOf(900L, VoiceCallText.turnMergeWaitMs(pendingFinal)))
                    if (!stopped.get() && gen == finalGen && pendingFinal.isNotEmpty()) {
                        val merged = pendingFinal; pendingFinal = ""; cb.onFinal(merged)
                    }
                }
                cb.onPartial(when {
                    pendingFinal.isEmpty() || partialText.startsWith(pendingFinal) -> partialText
                    pendingFinal.endsWith(partialText) -> pendingFinal
                    else -> pendingFinal + partialText
                })
            }
        } else {
            val text = result.optString("text").trim()
            if (text.isNotEmpty() && text != lastPartial) { lastPartial = text; cb.onPartial(text) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMic(webSocket: WebSocket, cb: Callbacks) {
        thread(name = "doubao-mic", isDaemon = true) {
            val minBuf = AudioRecord.getMinBufferSize(16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 6400))
            record = rec
            val aecOn = runCatching {
                if (AcousticEchoCanceler.isAvailable())
                    AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }?.enabled == true
                else false
            }.getOrDefault(false)
            val nsOn = runCatching {
                if (NoiseSuppressor.isAvailable())
                    NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }?.enabled == true
                else false
            }.getOrDefault(false)
            Log.i(TAG, "aec=$aecOn ns=$nsOn")
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { rec.release() }
                if (!stopped.get()) { stop(); cb.onFatal("豆包识别麦克风启动失败") }
                return@thread
            }
            runCatching { rec.startRecording() }.onFailure {
                runCatching { rec.release() }
                if (!stopped.get()) { stop(); cb.onFatal("豆包识别麦克风启动失败") }
                return@thread
            }
            val conditioner = VoiceCallText.MicConditioner()
            val buf = ByteArray(3200) // 100 ms: partials land sooner
            var levelTick = 0L
            var frames = 0
            var noiseFloor = 0.004
            var lastSpeechFrameAt = 0L
            while (!stopped.get()) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) { if (n < 0) { if (!stopped.get()) { stop(); cb.onFatal("豆包识别麦克风读取失败") }; break } else continue }
                var sum = 0.0
                var i = 0
                while (i + 1 < n) {
                    val v = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
                    sum += v.toDouble() * v; i += 2
                }
                // Same conditioning as the local ear: slow gain, no gate,
                // so quiet speech is not starved before it reaches Doubao.
                val shorts = ShortArray(n / 2) {
                    ((buf[it * 2 + 1].toInt() shl 8) or (buf[it * 2].toInt() and 0xFF)).toShort()
                }
                val conditioned = conditioner.process(FloatArray(shorts.size) { shorts[it] / 32768f })
                for (i in conditioned.indices) {
                    val v = (conditioned[i] * 32767f).toInt().coerceIn(-32768, 32767)
                    buf[i * 2] = (v and 0xFF).toByte(); buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                }
                val rms = sqrt(sum / (n / 2)) / 32768.0
                val now = System.currentTimeMillis()
                frames++
                if (frames <= 3) continue // mic-open click frames (Rhasspy)
                // Adaptive soft gate: track the room floor on quiet frames;
                // sustained below-floor audio is attenuated (not zeroed, so
                // the server VAD still sees silence timing) instead of being
                // gain-pumped into the ASR as phantom speech. 400 ms hangover
                // protects weak tail syllables.
                if (rms < noiseFloor * 1.5) noiseFloor = noiseFloor * 0.95 + rms * 0.05
                if (rms > maxOf(0.012, noiseFloor * 3)) lastSpeechFrameAt = now
                if (now - lastSpeechFrameAt > 400 && rms < maxOf(0.006, noiseFloor * 2)) {
                    var j = 0
                    while (j + 1 < n) {
                        val v = (((buf[j + 1].toInt() shl 8) or (buf[j].toInt() and 0xFF)).toShort().toInt() / 8)
                        buf[j] = (v and 0xFF).toByte(); buf[j + 1] = ((v shr 8) and 0xFF).toByte(); j += 2
                    }
                }
                if (rms > 0.02) heardSpeechAt = now
                if (now - levelTick > 100) { levelTick = now; cb.onLevel(rms.toFloat()) }
                val ok = webSocket.send(frame(0x2, 0x1, seq++, gzip(buf.copyOf(n))))
                if (!ok) { if (!stopped.get()) { stop(); cb.onFatal("豆包识别连接已断开") }; break }
            }
            runCatching { rec.stop() }; runCatching { rec.release() }
        }
    }

    companion object {
        private const val TAG = "VoiceDoubaoAsr"

        /**
         * Settings-page key check: open the same WebSocket with the same
         * headers and full-client request, send a short silence frame,
         * and report success only if the server accepts it without an
         * error frame within the window. Never logs the key.
         */
        fun testConnection(context: Context, apiKey: String, onResult: (Boolean, String) -> Unit) {
            if (apiKey.isBlank()) { onResult(false, "还没填 API Key"); return }
            val probe = DoubaoVoice(context, apiKey)
            val done = AtomicBoolean(false)
            fun finish(ok: Boolean, msg: String) {
                if (done.compareAndSet(false, true)) {
                    runCatching { probe.ws?.cancel() }
                    onResult(ok, msg)
                }
            }
            val request = Request.Builder()
                .url("wss://openspeech.bytedance.com/api/v3/sauc/bigmodel_async")
                .header("X-Api-Key", apiKey)
                .header("X-Api-Resource-Id", "volc.seedasr.sauc.duration")
                .header("X-Api-Request-Id", UUID.randomUUID().toString())
                .header("X-Api-Connect-Id", UUID.randomUUID().toString())
                .build()
            val client = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
            probe.ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    webSocket.send(probe.frame(0x1, 0x1, probe.seq++, probe.gzip(probe.fullRequest())))
                    webSocket.send(probe.frame(0x2, 0x1, probe.seq++, probe.gzip(ByteArray(3200))))
                    thread(isDaemon = true) {
                        Thread.sleep(1800)
                        finish(true, "连接成功，API Key 能用")
                    }
                }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val data = bytes.toByteArray()
                    if (data.size >= 2 && ((data[1].toInt() ushr 4) and 0xF) == 0xF) {
                        var offset = 4
                        val flags = data[1].toInt() and 0xF
                        if (flags and 0x1 != 0 || flags and 0x2 != 0) offset += 4
                        val code = if (data.size >= offset + 4)
                            ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int else -1
                        finish(false, "豆包拒绝连接（错误 $code），检查开通和 API Key")
                    }
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    finish(false, "连接失败" + (response?.code?.let { "（HTTP $it）" } ?: "") +
                        "，检查网络、开通和 API Key")
                }
            })
            thread(isDaemon = true) {
                Thread.sleep(10_000)
                finish(false, "连接超时，检查网络后重试")
            }
        }
    }
}
