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
import kotlin.math.sqrt

/**
 * Fully offline in-app speech recognition (2026-12-18): sherpa-onnx streaming
 * zipformer bilingual zh-en + Silero VAD, AudioRecord 16 kHz mono. Xiaomi does
 * not expose a RecognitionService to third-party apps, so the system path
 * cannot work here; this never uploads audio and never shows system UI.
 * Model files (~70 MB int8) download once into filesDir/voice-model, so the
 * APK does not grow. Recognition runs on the Android layer; text goes to the
 * composer (and from there to the engine as a normal message).
 */
object OfflineVoice {
    private const val HF = "https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/main/"
    private val FILES = listOf(
        "encoder-epoch-99-avg-1.int8.onnx" to HF + "encoder-epoch-99-avg-1.int8.onnx",
        "decoder-epoch-99-avg-1.onnx" to HF + "decoder-epoch-99-avg-1.onnx",
        "joiner-epoch-99-avg-1.int8.onnx" to HF + "joiner-epoch-99-avg-1.int8.onnx",
        "tokens.txt" to HF + "tokens.txt",
        "silero_vad.onnx" to "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
    )
    fun dir(c: Context) = File(c.filesDir, "voice-model").apply { mkdirs() }
    fun ready(c: Context) = FILES.all { File(dir(c), it.first).length() > 10_000 }

    /** Blocking download with progress 0..1; call off the main thread. */
    fun download(c: Context, onProgress: (Float) -> Unit) {
        val d = dir(c)
        FILES.forEachIndexed { i, (name, url) ->
            val out = File(d, name)
            if (out.length() > 10_000) { onProgress((i + 1f) / FILES.size); return@forEachIndexed }
            val tmp = File(d, "$name.part")
            var conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = true; conn.connectTimeout = 20_000; conn.readTimeout = 60_000
            conn.inputStream.use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
            check(tmp.length() > 10_000) { "download too small: $name" }
            tmp.renameTo(out)
            onProgress((i + 1f) / FILES.size)
        }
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
        fun release() { stop(); runCatching { recognizer.release() }; runCatching { vad.release() } }
    }

    fun create(c: Context): Session {
        val d = dir(c)
        val recognizer = OnlineRecognizer(null, OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(d, "encoder-epoch-99-avg-1.int8.onnx").path,
                    decoder = File(d, "decoder-epoch-99-avg-1.onnx").path,
                    joiner = File(d, "joiner-epoch-99-avg-1.int8.onnx").path),
                tokens = File(d, "tokens.txt").path, numThreads = 2, provider = "cpu"),
            endpointConfig = EndpointConfig(
                rule1 = EndpointRule(false, 2.4f, 0f), rule2 = EndpointRule(true, 1.2f, 0f), rule3 = EndpointRule(false, 0f, 20f)),
            enableEndpoint = true, decodingMethod = "greedy_search"))
        val vad = Vad(null, VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(model = File(d, "silero_vad.onnx").path, threshold = 0.5f),
            sampleRate = 16000, numThreads = 1, provider = "cpu"))
        return Session(recognizer, vad)
    }
}
