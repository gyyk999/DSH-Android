package io.github.jackwener.dsh.feature.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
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
import kotlin.math.sqrt

/**
 * Fully offline in-app speech recognition (2026-12-18): sherpa-onnx streaming
 * zipformer zh-14M + Silero VAD, AudioRecord 16 kHz mono. Xiaomi does
 * not expose a RecognitionService to third-party apps, so the system path
 * cannot work here; this never uploads audio and never shows system UI.
 * Model files (~26 MB int8) download once into filesDir/voice-model-zh14m, so the
 * APK does not grow. Recognition runs on the Android layer; text goes to the
 * composer (and from there to the engine as a normal message).
 */
object OfflineVoice {
    // zh-14M int8 (~26 MB total). The bilingual model used before was ~199 MB
    // (encoder int8 alone 182 MB) from huggingface.co, unreachable/slow from
    // mainland China, so first-use download died. Files are mirrored on our
    // own GitHub release; gh-proxy (China-reachable, Range-capable) first,
    // then GitHub direct, another proxy, then the HF original.
    private const val GH = "https://github.com/gyyk999/DSH-Android/releases/download/voice-model-zh14m-v1/"
    private const val HF = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23/resolve/main/"
    private data class ModelFile(val name: String, val size: Long, val sha256: String, val urls: List<String>)
    private fun mf(name: String, size: Long, sha: String) = ModelFile(name, size, sha,
        listOf("https://gh-proxy.com/" + GH + name, GH + name, "https://ghproxy.net/" + GH + name, HF + name))
    private val FILES = listOf(
        mf("encoder-epoch-99-avg-1.int8.onnx", 21621684, "1c556ea57cec304e55ec4b72e52c1cc098bb01476ed7d90f3de939fe126487b1"),
        mf("decoder-epoch-99-avg-1.int8.onnx", 1888682, "22f123bb8cba9b38974b3df18a3f45e7081f4985ebb2e075d9f21f618c468bbf"),
        mf("joiner-epoch-99-avg-1.int8.onnx", 1795562, "a7cf9d82757bdcf786059454495a9ca95e4bd7347f72473fc08d794475c36169"),
        mf("tokens.txt", 48697, "8b294db9045d6e5f94647f4c1eec1af4da143a75053c399611444b378ff966ac"),
        ModelFile("silero_vad.onnx", 643854, "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6",
            listOf("https://gh-proxy.com/" + GH + "silero_vad.onnx", GH + "silero_vad.onnx",
                "https://ghproxy.net/" + GH + "silero_vad.onnx",
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx")),
    )
    private val TOTAL = FILES.sumOf { it.size }
    // New dir: the old voice-model/ may hold partial bilingual-model files
    // with colliding names; never mix them into this model.
    fun dir(c: Context) = File(c.filesDir, "voice-model-zh14m").apply { mkdirs() }
    fun ready(c: Context) = FILES.all { File(dir(c), it.name).length() == it.size }

    /**
     * Blocking multi-source download with byte progress 0..1; call off the
     * main thread. .part files resume via Range across sources and across
     * retries (tap mic again). Throws with a user-readable reason.
     */
    fun download(c: Context, onProgress: (Float) -> Unit) {
        val d = dir(c)
        fun onDisk() = FILES.sumOf { f ->
            val out = File(d, f.name); val part = File(d, f.name + ".part")
            when { out.length() == f.size -> f.size; part.length() in 1 until f.size -> part.length(); else -> 0L }
        }
        onProgress(onDisk().toFloat() / TOTAL)
        for (f in FILES) {
            val out = File(d, f.name)
            if (out.length() == f.size) continue
            if (out.exists()) out.delete()
            val part = File(d, f.name + ".part")
            if (part.length() >= f.size) part.delete()
            val errors = mutableListOf<String>()
            for (url in f.urls) {
                if (part.length() == f.size) break
                runCatching { fetch(url, part, f.size) { onProgress(onDisk().toFloat() / TOTAL) } }
                    .onFailure { errors += hostOf(url) + ": " + (it.message ?: it.javaClass.simpleName) }
            }
            check(part.length() == f.size) {
                "模型下载失败（${f.name} 已下 ${part.length() / 1024}KB/${f.size / 1024}KB）：${errors.joinToString("；")}。已下载部分保留，点此重试续传"
            }
            check(sha256(part) == f.sha256) { part.delete(); "模型文件校验失败（${f.name}），已删除坏文件，点此重新下载" }
            check(part.renameTo(out)) { "模型文件保存失败（${f.name}），点此重试" }
            onProgress(onDisk().toFloat() / TOTAL)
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
            val buf = ShortArray(1600) // 100 ms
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
                stream.acceptWaveform(FloatArray(4800), 16000) // tail padding flushes last tokens
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                val text = recognizer.getResult(stream).text.trim().ifEmpty { lastText }
                stream.release()
                onFinal(text)
            }
        }

        fun stop() { stopped = true; runCatching { record?.stop() } }
        // Recognizer/VAD stay resident in the cache below; only capture stops.
        fun release() { stop() }
    }

    // Resident model: creating OnlineRecognizer loads ~26 MB of ONNX graphs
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
        // Drop the old ~199 MB bilingual model's leftovers; never loaded again.
        runCatching { File(c.filesDir, "voice-model").deleteRecursively() }
        val d = dir(c)
        val recognizer = OnlineRecognizer(null, OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(d, "encoder-epoch-99-avg-1.int8.onnx").path,
                    decoder = File(d, "decoder-epoch-99-avg-1.int8.onnx").path,
                    joiner = File(d, "joiner-epoch-99-avg-1.int8.onnx").path),
                tokens = File(d, "tokens.txt").path, numThreads = 2, provider = "cpu"),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0f), rule2 = EndpointRule(true, 1.2f, 0f), rule3 = EndpointRule(false, 0f, 20f)),
            enableEndpoint = true, decodingMethod = "greedy_search"))
        val vad = Vad(null, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = File(d, "silero_vad.onnx").path, threshold = 0.5f),
            sampleRate = 16000, numThreads = 1, provider = "cpu"))
        cached = recognizer to vad
        return Session(recognizer, vad)
    }
}
