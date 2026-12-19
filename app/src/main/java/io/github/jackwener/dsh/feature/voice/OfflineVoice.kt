package io.github.jackwener.dsh.feature.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Fully offline in-app speech recognition (2026-12-18): sherpa-onnx streaming
 * zipformer bilingual zh-en + Silero VAD, AudioRecord 16 kHz mono. Xiaomi does
 * not expose a RecognitionService to third-party apps, so the system path
 * cannot work here; this never uploads audio and never shows system UI.
 * Model files (~199 MB int8) download once into filesDir/voice-model-bilingual, so the
 * APK does not grow. Recognition runs on the Android layer; text goes to the
 * composer (and from there to the engine as a normal message).
 */
object OfflineVoice {
    // Bilingual zh-en int8 (~199 MB total, encoder alone 182 MB): chosen for
    // accuracy over the zh-14M small model. Files mirrored on our own GitHub
    // release; gh-proxy (China-reachable, Range-capable) first, then GitHub
    // direct, HuggingFace original, another proxy -- whichever is fastest.
    private const val GH = "https://github.com/gyyk999/DSH-Android/releases/download/voice-model-bilingual-v1/"
    private const val GH_X = "https://github.com/gyyk999/DSH-Android/releases/download/voice-model-xasr480-v1/"
    private const val HF = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/"
    private data class ModelFile(val name: String, val size: Long, val sha256: String, val urls: List<String>)
    private fun mf(name: String, size: Long, sha: String) = ModelFile(name, size, sha,
        listOf("https://gh-proxy.com/" + GH + name, GH + name, HF + name, "https://ghproxy.net/" + GH + name))
    private fun xf(name: String, size: Long, sha: String) = ModelFile(name, size, sha,
        listOf("https://gh-proxy.com/" + GH_X + name, GH_X + name, "https://ghproxy.net/" + GH_X + name))
    // X-ASR zh-en 480ms int8 (~169 MB): primary since 2026-12-19. The old
    // bilingual model stays on disk untouched as rollback if X-ASR fails
    // to load or download.
    private val FILES_X = listOf(
        xf("encoder.int8.onnx", 155278641, "908596dcc137a73b95be908ca55e88caa1b3dbbe8027c171615f4b0609c5eb1e"),
        xf("decoder.onnx", 11309084, "a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257"),
        xf("joiner.int8.onnx", 2581422, "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3"),
        xf("tokens.txt", 58806, "b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c"),
        xf("silero_vad.onnx", 643854, "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"),
    )
    private val FILES = listOf(
        mf("encoder-epoch-99-avg-1.int8.onnx", 181895032, "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b"),
        mf("decoder-epoch-99-avg-1.onnx", 13876452, "2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d"),
        mf("joiner-epoch-99-avg-1.int8.onnx", 3228404, "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0"),
        mf("tokens.txt", 56317, "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3"),
        ModelFile("silero_vad.onnx", 643854, "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
            listOf("https://gh-proxy.com/" + GH + "silero_vad.onnx", GH + "silero_vad.onnx",
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
                "https://ghproxy.net/" + GH + "silero_vad.onnx")),
    )
    private val TOTAL = FILES_X.sumOf { it.size }
    // Own dir: never mix with the zh-14M small model or old partial files.
    fun dir(c: Context) = File(c.filesDir, "voice-model-xasr480").apply { mkdirs() }
    fun oldDir(c: Context) = File(c.filesDir, "voice-model-bilingual").apply { mkdirs() }
    fun xReady(c: Context) = FILES_X.all { File(dir(c), it.name).length() == it.size }
    fun oldReady(c: Context) = FILES.all { File(oldDir(c), it.name).length() == it.size }
    fun ready(c: Context) = xReady(c) // X-ASR is primary; download() falls back to bilingual on failure

    /**
     * Blocking multi-source download with byte progress 0..1; call off the
     * main thread. .part files resume via Range across sources and across
     * retries (tap mic again). Throws with a user-readable reason.
     */
    fun download(c: Context, onProgress: (Float) -> Unit) {
        if (xReady(c)) { onProgress(1f); return }
        try { downloadFiles(dir(c), FILES_X, onProgress) }
        catch (e: Exception) {
            if (oldReady(c)) { android.util.Log.w("VoiceAudio", "xasr download failed, rollback bilingual: " + e.message); onProgress(1f); return }
            throw e
        }
    }
    private fun downloadFiles(d: File, files: List<ModelFile>, onProgress: (Float) -> Unit) {
        val total = files.sumOf { it.size }
        fun onDisk() = files.sumOf { f ->
            val out = File(d, f.name); val part = File(d, f.name + ".part")
            when { out.length() == f.size -> f.size; part.length() in 1 until f.size -> part.length(); else -> 0L }
        }
        onProgress(onDisk().toFloat() / total)
        for (f in files) {
            val out = File(d, f.name)
            if (out.length() == f.size) continue
            if (out.exists()) out.delete()
            val part = File(d, f.name + ".part")
            if (part.length() >= f.size) part.delete()
            val errors = mutableListOf<String>()
            for (url in f.urls) {
                if (part.length() == f.size) break
                runCatching { fetch(url, part, f.size) { onProgress(onDisk().toFloat() / total) } }
                    .onFailure { errors += hostOf(url) + ": " + (it.message ?: it.javaClass.simpleName) }
            }
            check(part.length() == f.size) {
                "模型下载失败（${f.name} 已下 ${part.length() / 1024}KB/${f.size / 1024}KB）：${errors.joinToString("；")}。已下载部分保留，点此重试续传"
            }
            check(sha256(part) == f.sha256) { part.delete(); "模型文件校验失败（${f.name}），已删除坏文件，点此重新下载" }
            check(part.renameTo(out)) { "模型文件保存失败（${f.name}），点此重试" }
            onProgress(onDisk().toFloat() / total)
        }
    }

    /** One source attempt; resumes [part] with Range when the server allows. Returns bytes now in part. */
    private fun fetch(url: String, part: File, size: Long, onBytes: (Long) -> Unit) {
        var have = if (part.exists()) part.length() else 0L
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = true; conn.connectTimeout = 15_000; conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "DSH-Android")
        if (have > 0) conn.setRequestProperty("Range", "bytes=$have-")
        val code = conn.responseCode
        when {
            code == 206 -> Unit // resuming
            code == 200 -> { have = 0; part.delete() } // server ignored Range: restart this file
            code == 416 && have == size -> return
            else -> error("HTTP $code")
        }
        conn.inputStream.use { input ->
            java.io.FileOutputStream(part, have > 0).use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    output.write(buf, 0, n); have += n
                    if (have > size) { part.delete(); error("文件大小异常") }
                    onBytes(have)
                }
            }
        }
        if (have < size) error("连接中断（${have / 1024}KB/${size / 1024}KB）")
    }

    private fun hostOf(url: String) = runCatching { URL(url).host }.getOrDefault(url)
    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input -> val buf = ByteArray(64 * 1024); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    class Session internal constructor(
        private val recognizer: OnlineRecognizer, private val vad: Vad,
    ) {
        @Volatile var stopped = false
        private var record: AudioRecord? = null

        /** Blocking capture loop; callbacks on this thread. Ends on endpoint, stop(), or error. */
        @SuppressLint("MissingPermission")
        fun run(onReady: () -> Unit, onLevel: (Float) -> Unit, onPartial: (String) -> Unit, onFinal: (String) -> Unit) {
            val stream = recognizer.createStream()
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 16000))
            record = rec
            check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord init failed" }
            rec.startRecording(); onReady()
            val buf = ShortArray(480) // 30 ms: partials (and quick commands on them) land sooner
            var lastText = ""
            try {
                while (!stopped) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val samples = FloatArray(n) { buf[it] / 32768f }
                    onLevel(sqrt(samples.map { it * it }.average()).toFloat().coerceIn(0f, 1f))
                    vad.acceptWaveform(samples)
                    stream.acceptWaveform(samples, 16000)
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    val text = recognizer.getResult(stream).text.trim()
                    if (text.isNotEmpty() && text != lastText) { lastText = text; onPartial(text) }
                    if (recognizer.isEndpoint(stream)) break
                }
            } finally {
                runCatching { rec.stop() }; rec.release(); record = null
                stream.acceptWaveform(FloatArray(12800), 16000) // 0.8s tail padding flushes last tokens
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                val text = recognizer.getResult(stream).text.trim().ifEmpty { lastText }
                stream.release()
                onFinal(text)
            }
        }

        /**
         * Continuous capture for the voice call: endpoint -> [onUtterance] with
         * the finished sentence, then a fresh stream keeps listening until
         * [stop]. VOICE_COMMUNICATION + AEC/NS so TTS playback does not feed
         * straight back into recognition (barge-in stays possible).
         */
        @SuppressLint("MissingPermission")
        fun runContinuous(onReady: () -> Unit, onLevel: (Float) -> Unit,
                          onPartial: (String) -> Unit, onUtterance: (String) -> Unit,
                          onUnheard: () -> Unit = {}) {
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 16000))
            record = rec
            check(rec.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord init failed" }
            val aec = runCatching {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } else null
            }.getOrNull()
            // NS deliberately OFF: VOICE_COMMUNICATION already applies vendor
            // processing; stacking NoiseSuppressor ate weak tail syllables.
            android.util.Log.i("VoiceAudio", "aec=" + (aec?.enabled ?: false) +
                " ns=off rate=" + rec.sampleRate)
            rec.startRecording(); onReady()
            // Capture thread only reads into a ring queue; decode runs here.
            // Same-thread decode stalls used to overflow AudioRecord silently.
            val queue = ArrayBlockingQueue<FloatArray>(64) // ~1.9 s
            val droppedFrames = java.util.concurrent.atomic.AtomicInteger(0)
            val producer = Thread {
                val buf = ShortArray(480)
                while (!stopped) {
                    val n = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
                    if (n <= 0) { if (stopped) break else continue }
                    val frame = FloatArray(n) { buf[it] / 32768f }
                    if (!queue.offer(frame)) { queue.poll(); droppedFrames.incrementAndGet(); queue.offer(frame) }
                }
            }.apply { isDaemon = true; name = "voice-capture"; start() }
            val conditioner = VoiceCallText.MicConditioner()
            var stream = recognizer.createStream()
            var lastText = ""
            var speechFrames = 0 // Silero VAD frames that heard real speech in this utterance
            var partialChangedAt = 0L // semantic endpoint: complete short command + brief quiet = done
            var peakLevel = 0f
            try {
                var lastLevelAt = 0L; var lastLogAt = 0L
                while (!stopped) {
                    val raw = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val preRms = sqrt(raw.map { it * it }.average()).toFloat()
                    val samples = conditioner.process(raw)
                    val level = sqrt(samples.map { it * it }.average()).toFloat().coerceIn(0f, 1f)
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastLevelAt >= 100) { lastLevelAt = nowMs; onLevel(level) }
                    if (level > peakLevel) peakLevel = level
                    if (nowMs - lastLogAt >= 1000) { lastLogAt = nowMs
                        android.util.Log.i("VoiceAudio", "preRms=" + preRms + " postRms=" + level +
                            " gain=" + conditioner.gain + " vadFrames=" + speechFrames +
                            " dropped=" + droppedFrames.get() + " partial=" + lastText) }
                    vad.acceptWaveform(samples)
                    if (runCatching { vad.isSpeechDetected() }.getOrDefault(false)) speechFrames++
                    stream.acceptWaveform(samples, 16000)
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    val text = recognizer.getResult(stream).text.trim()
                    if (text.isNotEmpty() && text != lastText) {
                        lastText = text; partialChangedAt = System.currentTimeMillis(); onPartial(text)
                    }
                    // Semantic eager endpoint: a complete basic command or
                    // stop word, unchanged for 220 ms in quiet, is finished
                    // -- do not wait out the acoustic trailing silence.
                    // Long/query speech keeps the normal endpoint.
                    val eager = lastText.isNotEmpty() && level < 0.02f &&
                        System.currentTimeMillis() - partialChangedAt >
                            VoiceCallText.endpointQuietMs(lastText) &&
                        (VoiceCallText.quickSequence(lastText) != null ||
                            VoiceCallText.isStopCommand(lastText))
                    val endpoint = recognizer.isEndpoint(stream)
                    // Incomplete verb phrase (打开/打开DS): keep feeding real
                    // audio up to 1.2 s of quiet so the object (抖音/H) lands;
                    // never finalise or say 没听清 on the fragment.
                    val waitMore = endpoint && !eager &&
                        VoiceCallText.isIncompleteCommand(lastText) &&
                        System.currentTimeMillis() - partialChangedAt < 1200
                    if ((eager || endpoint) && !waitMore) {
                        android.util.Log.i("VoiceAudio", "endpoint eager=" + eager + " final-candidate=" + lastText)
                        stream.acceptWaveform(FloatArray(12800), 16000) // 0.8s tail flush
                        while (recognizer.isReady(stream)) recognizer.decode(stream)
                        val final = recognizer.getResult(stream).text.trim().ifEmpty { lastText }
                        stream.release(); stream = recognizer.createStream(); lastText = ""
                        // Mis-trigger guard: the recogniser alone hallucinates on noise/TV.
                        // Only an utterance the VAD also heard as speech (or a clearly loud one)
                        // may become a command; segments are drained so they cannot pile up.
                        val heardSpeech = speechFrames >= 1 || peakLevel >= 0.05f
                        val strongSpeech = speechFrames >= 8 || peakLevel >= 0.08f
                        speechFrames = 0; peakLevel = 0f
                        runCatching { vad.clear() }
                        if (final.isNotEmpty() && heardSpeech) onUtterance(final)
                        else if (final.isEmpty() && strongSpeech) onUnheard()
                    }
                }
            } finally {
                stopped = true; runCatching { rec.stop() }; rec.release(); record = null
                runCatching { stream.release() }
                runCatching { aec?.release() }
            }
        }

        fun stop() { stopped = true; runCatching { record?.stop() } }
        // Recognizer/VAD stay resident in the cache below; only capture stops.
        fun release() { stop() }
    }

    // Resident model: creating OnlineRecognizer loads ~199 MB of ONNX graphs
    // (~1 s on device), so it must not be rebuilt/released per mic tap.
    @Volatile private var cached: Pair<OnlineRecognizer, Vad>? = null

    fun isLoaded() = cached != null

    /** Warm the resident model in the background when files are already on disk. */
    fun preload(c: Context) {
        if (cached != null || !ready(c)) return
        Thread { runCatching { create(c) } }.apply { isDaemon = true }.start()
    }

    @Synchronized
    fun create(c: Context): Session {
        cached?.let { return Session(it.first, it.second) }
        // Drop the zh-14M small model and old partial leftovers; never loaded again.
        runCatching { File(c.filesDir, "voice-model-zh14m").deleteRecursively() }
        runCatching { File(c.filesDir, "voice-model").deleteRecursively() }
        // NOTE: no acoustic hotwords / modified_beam_search (native abort
        // on device 2026-12-19). Greedy search only.
        fun recognizerFor(d: File, enc: String, dec: String, join: String) = OnlineRecognizer(null, OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(d, enc).path, decoder = File(d, dec).path, joiner = File(d, join).path),
                tokens = File(d, "tokens.txt").path, numThreads = 4, provider = "cpu"),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 0.7f, 0f), rule2 = EndpointRule(true, 0.8f, 0f), rule3 = EndpointRule(false, 0f, 20f)), // rule2 0.8s: 0.28s cut 打开抖音->打开, 打开DSH->打开DS
            enableEndpoint = true, decodingMethod = "greedy_search"))
        val useX = xReady(c)
        val recognizer = try {
            if (useX) recognizerFor(dir(c), "encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx")
            else recognizerFor(oldDir(c), "encoder-epoch-99-avg-1.int8.onnx", "decoder-epoch-99-avg-1.onnx", "joiner-epoch-99-avg-1.int8.onnx")
        } catch (e: Exception) {
            if (!useX || !oldReady(c)) throw e
            android.util.Log.w("VoiceAudio", "xasr load failed, rollback bilingual: " + e.message)
            recognizerFor(oldDir(c), "encoder-epoch-99-avg-1.int8.onnx", "decoder-epoch-99-avg-1.onnx", "joiner-epoch-99-avg-1.int8.onnx")
        }
        val vadDir = if (useX) dir(c) else oldDir(c)
        val vad = Vad(null, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = File(vadDir, "silero_vad.onnx").path, threshold = 0.4f),
            sampleRate = 16000, numThreads = 1, provider = "cpu"))
        android.util.Log.i("VoiceAudio", "model=" + if (useX) "x-asr-480ms" else "bilingual-rollback")
        cached = recognizer to vad
        return Session(recognizer, vad)
    }
}
