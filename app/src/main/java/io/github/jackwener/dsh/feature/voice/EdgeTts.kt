package io.github.jackwener.dsh.feature.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Microsoft Edge Read Aloud neural TTS (the free service behind edge-tts):
 * one short reply per WebSocket, MP3 frames decoded and played as they arrive
 * so speech starts on the first chunk instead of after the whole download.
 * Failures are reported to the caller with their reason. The caller must
 * not silently substitute the system voice: the mouth is an explicit
 * Settings choice (system voice or Edge Xiaoxiao).
 */
internal class EdgeTtsException(message: String, val playedAudio: Boolean, cause: Throwable? = null) :
    IOException(message, cause)

internal object EdgeTtsProtocol {
    // Edge mouth: Xiaoxiao at the previous natural settings (-5% rate,
    // neutral pitch). Do not retune.
    const val VOICE = "zh-CN-XiaoxiaoNeural"
    const val DEFAULT_RATE = "-5%"
    const val DEFAULT_PITCH = "+0Hz"
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    private const val CHROMIUM_MAJOR_VERSION = "143"
    const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36" +
            " (KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 Safari/537.36" +
            " Edg/$CHROMIUM_MAJOR_VERSION.0.0.0"
    private const val WIN_EPOCH_SECONDS = 11_644_473_600L
    // The v2 token hashes this fixed 57-byte prefix ahead of the tick data.
    private val TOKEN_PREFIX = "Copyright (C) Microsoft Corporation. All rights reserved."
        .toByteArray(Charsets.US_ASCII)
    private val CS64_COEFFICIENTS = arrayOf(
        intArrayOf(0xE82E91B1.toInt(), 0xB32700D0.toInt()),
        intArrayOf(0x44DE24C6, 0x88DFF51D.toInt()),
        intArrayOf(0x3BEB65BC, 0x29514038),
        intArrayOf(0xC89C5933.toInt(), 0xB328CBDF.toInt()),
        intArrayOf(0x8D1EC211.toInt(), 0xD405B4D5.toInt()),
        intArrayOf(0x314EF5D5, 0x26E55F3C),
        intArrayOf(0xE92491B1.toInt(), 0x607801C6),
        intArrayOf(0xF0A5B9D5.toInt(), 0x82B2C1FB.toInt()),
        intArrayOf(0x06064CF3, 0xFA51A3DA.toInt()),
        intArrayOf(0xDA79FA60.toInt(), 0x207CC464),
        intArrayOf(0xBED20560.toInt(), 0x3C3C74F3),
        intArrayOf(0x89F9C9F8.toInt(), 0xD2D14B61.toInt()),
        intArrayOf(0x35FA38C6, 0xBB04A2C1.toInt()),
        intArrayOf(0xCB49E3C6.toInt(), 0xC5626167.toInt()),
    )

    /** Sec-MS-GEC v2 token: CS64-SHA256 of the 5-minute-rounded Windows file time + client token. */
    fun secMsGec(unixSeconds: Long): String {
        var epochSeconds = unixSeconds + WIN_EPOCH_SECONDS
        epochSeconds -= epochSeconds % 300L
        val ticks = epochSeconds * 10_000_000L
        val data = "$ticks$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
        val digest = MessageDigest.getInstance("SHA-256").apply {
            update(TOKEN_PREFIX); update(data)
        }.digest()
        val cs64 = cs64Digest(data, digest)
        val cs64Hex = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cs64.first).putInt(cs64.second).array().toHex()
        return "$cs64Hex-${digest.toHex()}"
    }

    private fun rol16(value: Int): Int = (value shl 16) or (value ushr 16)

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Int, Int> {
        val words = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = words.getInt(0) or 1
        val keyB = words.getInt(4) or 1
        val factors = intArrayOf(keyA * 0x82893933.toInt(), keyB * 0x82893933.toInt())
        val terms = ArrayList<Int>()
        val offsets = ArrayList<Int>()
        CS64_COEFFICIENTS.forEachIndexed { index, pair ->
            terms += pair[0] * factors[index % 2]
            offsets += pair[1]
        }
        // Little-endian words of (0x00 || data), zero-padded to an even word count.
        val padded = ByteArray(((data.size + 1 + 3) / 4) * 4)
        data.copyInto(padded, 1)
        val wordBuffer = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        var wordCount = padded.size / 4
        if (wordCount % 2 == 1) wordCount++
        for (index in 0 until wordCount) {
            val word = if (index * 4 < padded.size) wordBuffer.getInt(index * 4) else 0
            var term = word * if (index % 2 == 0) keyA else keyB
            var offset = rol16(word) * if (index % 2 == 0) 0xEF0569FB.toInt() else 0xC31713DB.toInt()
            if (index == 0) {
                term += 0xF2F90B1A.toInt() * factors[0]
                offset += 0x0B1A0000
            }
            terms += term
            offsets += offset
        }
        var swapAcc = 0
        var swapLast = 0
        var state = 0
        var acc = 0
        var index = 0
        while (index < terms.size) {
            val x = terms[index]
            val y = terms[index + 1]
            var q = rol16(offsets[index] + x) * 0x76F50F34
            swapAcc += rol16(q) * 0xC3EFEA97.toInt() + q
            q = rol16(offsets[index + 1] + y) * 0x1881CE3C
            swapLast = rol16(q) * 0x35BD1EC9 + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111.toInt()
            state = rol16(state) * 0x87085B9F.toInt()
            state = rol16(state) * 0x12CEB96D
            state = rol16(state) * 0x257E1D83
            acc += state
            var t = state * keyB + y
            t = rol16(t) * 0xA27416F5.toInt()
            t = rol16(t) * 0xD38396FF.toInt()
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
            acc += state
            index += 2
        }
        return (swapLast xor state) to (swapAcc xor acc)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }

    fun connectionId(): String = UUID.randomUUID().toString().replace("-", "")

    fun muid(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.toHex()
    }

    /** JavaScript-style UTC date the service expects in X-Timestamp. */
    fun timestamp(nowMillis: Long = System.currentTimeMillis()): String {
        val format = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(nowMillis))
    }

    fun configMessage(timestamp: String): String =
        "X-Timestamp:$timestamp\r\n" +
            "Content-Type:application/json; charset=utf-8\r\n" +
            "Path:speech.config\r\n\r\n" +
            "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{" +
            "\"sentenceBoundaryEnabled\":\"true\",\"wordBoundaryEnabled\":\"false\"}," +
            "\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n"

    /**
     * SSML for one reply, byte-for-byte the shape edge-tts sends
     * (mkssml): xml:lang='en-US' even for Chinese voices, plain escaped
     * text, no <break> elements. The previous zh-CN + break-tag variant
     * diverged from every working client; Edge audio never arrived,
     * which the caller then masked by falling back to the system voice.
     */
    fun ssmlMessage(requestId: String, timestamp: String, text: String,
        voice: String = VOICE, rate: String = DEFAULT_RATE, pitch: String = DEFAULT_PITCH): String {
        fun escape(chunk: String) = chunk.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("'", "&apos;")
        val body = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString("") { escape(it) }
        val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
            "<voice name='$voice'><prosody pitch='$pitch' rate='$rate' volume='+0%'>$body</prosody></voice></speak>"
        return "X-RequestId:$requestId\r\n" +
            "Content-Type:application/ssml+xml\r\n" +
            "X-Timestamp:${timestamp}Z\r\n" +
            "Path:ssml\r\n\r\n$ssml"
    }

    fun websocketUrl(connectionId: String, unixSeconds: Long): String =
        "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN&ConnectionId=$connectionId" +
            "&Sec-MS-GEC=${secMsGec(unixSeconds)}&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION"

    /** Path header of a text frame, e.g. turn.end; null when absent. */
    fun textPath(message: String): String? =
        message.substringBefore("\r\n\r\n").lineSequence()
            .firstOrNull { it.startsWith("Path:") }?.substringAfter(':')?.trim()

    /**
     * Audio payload of a binary frame: 2-byte big-endian header length, header
     * lines, then MP3 bytes. Returns null for non-audio or empty terminator frames.
     */
    fun binaryAudio(message: ByteArray): ByteArray? {
        if (message.size < 2) throw EdgeTtsException("Edge 语音帧太短", playedAudio = false)
        val headerLength = ((message[0].toInt() and 0xFF) shl 8) or (message[1].toInt() and 0xFF)
        if (headerLength > message.size - 2) throw EdgeTtsException("Edge 语音帧头损坏", playedAudio = false)
        val headers = String(message, 2, headerLength, Charsets.UTF_8)
        val fields = headers.lineSequence().mapNotNull { line ->
            val split = line.indexOf(':')
            if (split <= 0) null else line.substring(0, split).trim() to line.substring(split + 1).trim()
        }.toMap()
        if (fields["Path"] != "audio") throw EdgeTtsException("Edge 语音返回了非音频帧", playedAudio = false)
        val dataStart = 2 + headerLength
        val data = message.copyOfRange(dataStart, message.size)
        val contentType = fields["Content-Type"]
        if (contentType == null) {
            if (data.isEmpty()) return null
            throw EdgeTtsException("Edge 语音帧缺少类型", playedAudio = false)
        }
        if (contentType != "audio/mpeg") throw EdgeTtsException("Edge 语音格式不支持：$contentType", playedAudio = false)
        if (data.isEmpty()) throw EdgeTtsException("Edge 语音帧为空", playedAudio = false)
        return data
    }
}

internal data class Mp3Frame(val bytes: ByteArray, val sampleRate: Int, val channels: Int, val samples: Int)

/** Incremental MP3 frame splitter: chunks may split or bundle frames arbitrarily. */
internal class Mp3FrameParser {
    private var buffer = ByteArray(0)
    private var id3Checked = false

    fun append(chunk: ByteArray): List<Mp3Frame> {
        if (chunk.isEmpty()) return emptyList()
        buffer += chunk
        if (!id3Checked) {
            if (buffer.size < 10 && "ID3".startsWith(String(buffer, Charsets.US_ASCII))) return emptyList()
            id3Checked = true
            if (buffer.size >= 10 && buffer[0] == 'I'.code.toByte() &&
                buffer[1] == 'D'.code.toByte() && buffer[2] == '3'.code.toByte()) {
                val size = ((buffer[6].toInt() and 0x7F) shl 21) or ((buffer[7].toInt() and 0x7F) shl 14) or
                    ((buffer[8].toInt() and 0x7F) shl 7) or (buffer[9].toInt() and 0x7F)
                val tagLength = 10 + size + if (buffer[5].toInt() and 0x10 != 0) 10 else 0
                if (buffer.size < tagLength) { id3Checked = false; return emptyList() }
                buffer = buffer.copyOfRange(tagLength, buffer.size)
            }
        }
        val frames = mutableListOf<Mp3Frame>()
        while (true) {
            val start = findSync(buffer)
            if (start < 0) {
                // Keep a possible trailing sync byte for the next chunk.
                buffer = if (buffer.isNotEmpty() && buffer.last() == 0xFF.toByte()) byteArrayOf(buffer.last()) else ByteArray(0)
                break
            }
            if (start > 0) buffer = buffer.copyOfRange(start, buffer.size)
            if (buffer.size < 4) break
            val header = parseHeader(buffer) ?: run {
                buffer = buffer.copyOfRange(1, buffer.size)
                continue
            }
            if (buffer.size < header.length) break
            frames += Mp3Frame(buffer.copyOfRange(0, header.length), header.sampleRate, header.channels, header.samples)
            buffer = buffer.copyOfRange(header.length, buffer.size)
        }
        return frames
    }

    private data class Header(val length: Int, val sampleRate: Int, val channels: Int, val samples: Int)

    private fun findSync(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 1) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1].toInt() and 0xE0 == 0xE0) return i
        }
        return -1
    }

    private fun parseHeader(bytes: ByteArray): Header? {
        val h = ByteBuffer.wrap(bytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
        if (h ushr 21 != 0x7FF) return null
        val version = (h ushr 19) and 0x3
        val layer = (h ushr 17) and 0x3
        val bitrateIndex = (h ushr 12) and 0xF
        val sampleRateIndex = (h ushr 10) and 0x3
        val padding = (h ushr 9) and 0x1
        val channelMode = (h ushr 6) and 0x3
        if (version == 1 || layer != 1 || bitrateIndex == 0 || bitrateIndex == 15 || sampleRateIndex == 3) return null
        val bitrates = if (version == 3) MPEG1_BITRATES else MPEG2_BITRATES
        val bitrate = bitrates[bitrateIndex] * 1000
        val sampleRate = when (version) {
            3 -> intArrayOf(44_100, 48_000, 32_000)[sampleRateIndex]
            2 -> intArrayOf(22_050, 24_000, 16_000)[sampleRateIndex]
            else -> intArrayOf(11_025, 12_000, 8_000)[sampleRateIndex]
        }
        val coefficient = if (version == 3) 144 else 72
        val length = coefficient * bitrate / sampleRate + padding
        if (length < 4) return null
        return Header(length, sampleRate, if (channelMode == 3) 1 else 2, if (version == 3) 1152 else 576)
    }

    private companion object {
        val MPEG1_BITRATES = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
        val MPEG2_BITRATES = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    }
}

/**
 * Decodes MP3 chunks to PCM and plays them while later chunks still download.
 * Runs on its own thread; stop() unblocks it immediately for barge-in.
 */
internal class Mp3StreamPlayer(private val onFirstAudio: () -> Unit) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val stopped = AtomicBoolean(false)
    @Volatile var playedAudio = false
        private set
    @Volatile private var failure: Throwable? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var writtenPcmBytes = 0L
    @Volatile private var trackChannels = 1
    private var worker: Thread? = null

    fun start() {
        worker = thread(name = "edge-tts-player", isDaemon = true) {
            try {
                decodeLoop()
            } catch (t: Throwable) {
                if (!stopped.get()) failure = t
            }
        }
    }

    fun offer(chunk: ByteArray) {
        if (!stopped.get()) queue.offer(chunk)
    }

    /** No more chunks; returns after buffered audio has played out. */
    fun finishAndAwait(timeoutMs: Long): Boolean {
        markFinished()
        worker?.join(timeoutMs)
        return worker?.isAlive != true
    }

    fun failure(): Throwable? = failure

    fun stop() {
        stopped.set(true)
        queue.offer(ByteArray(0))
        runCatching { track?.pause(); track?.flush(); track?.stop() }
        worker?.interrupt()
    }

    private fun decodeLoop() {
        val parser = Mp3FrameParser()
        var codec: MediaCodec? = null
        var inputDone = false
        var outputDone = false
        var pendingFrames = ArrayDeque<Mp3Frame>()
        var ptsUs = 0L
        var sampleRate = 24_000
        var channels = 1
        try {
            while (!outputDone && !stopped.get()) {
                if (!inputDone && pendingFrames.isEmpty()) {
                    val chunk = queue.poll(20, TimeUnit.MILLISECONDS)
                    if (chunk == null) {
                        if (queue.isEmpty() && finished) inputDone = true
                    } else {
                        pendingFrames.addAll(parser.append(chunk))
                    }
                }
                if (codec == null && pendingFrames.isNotEmpty()) {
                    val first = pendingFrames.first()
                    sampleRate = first.sampleRate
                    channels = first.channels
                    codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_MPEG).apply {
                        configure(
                            MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_MPEG, sampleRate, channels),
                            null, null, 0,
                        )
                        start()
                    }
                }
                val activeCodec = codec
                if (activeCodec == null) {
                    if (inputDone) break
                    continue
                }
                if (pendingFrames.isNotEmpty() || inputDone) {
                    val inputIndex = activeCodec.dequeueInputBuffer(10_000)
                    if (inputIndex >= 0) {
                        val input = activeCodec.getInputBuffer(inputIndex)
                        if (inputDone && pendingFrames.isEmpty()) {
                            activeCodec.queueInputBuffer(
                                inputIndex, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                        } else {
                            val frame = pendingFrames.removeFirst()
                            input?.clear()
                            input?.put(frame.bytes)
                            activeCodec.queueInputBuffer(inputIndex, 0, frame.bytes.size, ptsUs, 0)
                            ptsUs += frame.samples * 1_000_000L / frame.sampleRate
                        }
                    }
                }
                val info = MediaCodec.BufferInfo()
                var outputIndex = activeCodec.dequeueOutputBuffer(info, 10_000)
                while (outputIndex >= 0 || outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val format = activeCodec.outputFormat
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        ensureTrack(sampleRate, channels)
                    } else {
                        val output = activeCodec.getOutputBuffer(outputIndex)
                        if (output != null && info.size > 0 && !stopped.get()) {
                            val pcm = ByteArray(info.size)
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            output.get(pcm)
                            val audioTrack = ensureTrack(sampleRate, channels)
                            var written = 0
                            while (written < pcm.size && !stopped.get()) {
                                val result = audioTrack.write(pcm, written, pcm.size - written)
                                if (result < 0) throw IOException("AudioTrack 写入失败：$result")
                                if (result == 0) Thread.sleep(2)
                                written += result
                                writtenPcmBytes += result
                                if (!playedAudio) {
                                    playedAudio = true
                                    onFirstAudio()
                                }
                            }
                        }
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        activeCodec.releaseOutputBuffer(outputIndex, false)
                        if (eos) {
                            outputDone = true
                            break
                        }
                    }
                    outputIndex = activeCodec.dequeueOutputBuffer(info, 0)
                }
            }
            // AudioTrack.write only queues PCM; wait for the play head to reach
            // the last frame so releasing the track cannot clip the tail.
            if (!stopped.get()) {
                val expectedFrames = writtenPcmBytes / (trackChannels * 2L)
                val deadline = System.currentTimeMillis() + 20_000L
                while (!stopped.get() && System.currentTimeMillis() < deadline) {
                    val playedFrames = runCatching { track?.playbackHeadPosition?.toLong() ?: expectedFrames }
                        .getOrDefault(expectedFrames)
                    if (playedFrames >= expectedFrames) break
                    Thread.sleep(20)
                }
                runCatching { track?.stop() }
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { track?.release() }
            track = null
        }
    }

    @Volatile private var finished = false

    fun markFinished() {
        finished = true
        queue.offer(ByteArray(0))
    }

    private fun ensureTrack(sampleRate: Int, channels: Int): AudioTrack {
        if (stopped.get()) throw IOException("Edge 语音已停止")
        track?.let { return it }
        val channelMask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuffer = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val created = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuffer, 8_192))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (created.state != AudioTrack.STATE_INITIALIZED) {
            created.release()
            throw IOException("AudioTrack 初始化失败")
        }
        created.play()
        trackChannels = channels
        track = created
        return created
    }
}

/** One Edge synthesis + streaming playback; stop() cuts network and audio at once. */
internal class EdgeTtsSession(private val text: String,
    private val voice: String = EdgeTtsProtocol.VOICE,
    private val rate: String = EdgeTtsProtocol.DEFAULT_RATE,
    private val pitch: String = EdgeTtsProtocol.DEFAULT_PITCH,
    /** Pipeline mode: chunks go to the sink in order; caller owns playback. */
    private val sink: ((ByteArray) -> Unit)? = null) {
    private val stopped = AtomicBoolean(false)
    private val socket = AtomicReference<WebSocket?>(null)
    private val player = AtomicReference<Mp3StreamPlayer?>(null)
    @Volatile private var clockSkewSeconds = 0L

    fun stop() {
        stopped.set(true)
        runCatching { socket.get()?.cancel() }
        player.get()?.stop()
    }

    suspend fun run(onFirstAudio: () -> Unit) {
        try {
            attempt(onFirstAudio)
        } catch (e: EdgeTtsException) {
            // A 403 usually means the phone clock is outside the token's
            // 5-minute window; attempt() stored the server-derived skew.
            if (!e.playedAudio && e.message == HTTP_403 && clockSkewSeconds != 0L && !stopped.get()) {
                attempt(onFirstAudio)
            } else if (e.message == HTTP_403) {
                throw EdgeTtsException(
                    "Edge 语音连接被拒绝（403），可能是手机时间不准或网络被拦",
                    e.playedAudio, e)
            } else {
                throw e
            }
        }
    }

    private suspend fun attempt(onFirstAudio: () -> Unit) = withContext(Dispatchers.IO) {
        val streamPlayer = Mp3StreamPlayer(onFirstAudio)
        if (sink == null) { player.set(streamPlayer); streamPlayer.start() }
        val done = CompletableDeferred<Unit>()
        val failure = AtomicReference<Throwable?>(null)
        val audioReceived = AtomicBoolean(false)
        val request = Request.Builder()
            .url(
                EdgeTtsProtocol.websocketUrl(
                    EdgeTtsProtocol.connectionId(),
                    System.currentTimeMillis() / 1000 + clockSkewSeconds,
                ),
            )
            .header("User-Agent", EdgeTtsProtocol.USER_AGENT)
            .header("Accept-Encoding", "gzip, deflate, br, zstd")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Cookie", "muid=${EdgeTtsProtocol.muid()};")
            .build()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val timestamp = EdgeTtsProtocol.timestamp()
                webSocket.send(EdgeTtsProtocol.configMessage(timestamp))
                webSocket.send(
                    EdgeTtsProtocol.ssmlMessage(EdgeTtsProtocol.connectionId(), timestamp, text, voice, rate, pitch),
                )
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                when (EdgeTtsProtocol.textPath(text)) {
                    "turn.end" -> done.complete(Unit)
                    "response", "turn.start", "audio.metadata" -> Unit
                    else -> failure.compareAndSet(null, IOException("Edge 语音未知响应"))
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                try {
                    val audio = EdgeTtsProtocol.binaryAudio(bytes.toByteArray())
                    if (audio != null) {
                        val first = !audioReceived.getAndSet(true)
                        if (sink != null) { sink.invoke(audio); if (first) onFirstAudio() }
                        else streamPlayer.offer(audio)
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                    webSocket.cancel()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 403) {
                    response.header("Date")?.let { date ->
                        parseHttpDate(date)?.let { serverMillis ->
                            clockSkewSeconds = serverMillis / 1000 - System.currentTimeMillis() / 1000
                        }
                    }
                    failure.compareAndSet(null, IOException(HTTP_403, t))
                } else if (response != null) {
                    failure.compareAndSet(null, IOException(
                        "Edge 语音连接失败（HTTP ${response.code}）", t))
                } else {
                    failure.compareAndSet(null, IOException(
                        "Edge 语音连不上：${t.message ?: t.javaClass.simpleName}", t))
                }
                done.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!done.isCompleted) {
                    failure.compareAndSet(null, IOException("Edge 语音连接提前关闭：$code $reason"))
                    done.complete(Unit)
                }
            }
        }
        val webSocket = CLIENT.newWebSocket(request, listener)
        socket.set(webSocket)
        if (stopped.get()) webSocket.cancel()
        try {
            // Cap the wait so a hung socket cannot stall the call; the
            // failure reason is reported, never masked by another voice.
            val startedAt = System.currentTimeMillis()
            while (!done.isCompleted) {
                currentCoroutineContext().ensureActive()
                val elapsed = System.currentTimeMillis() - startedAt
                if (!audioReceived.get() && elapsed > FIRST_AUDIO_TIMEOUT_MS) {
                    throw IOException("Edge 语音首音频超时")
                }
                if (elapsed > TURN_TIMEOUT_MS) throw IOException("Edge 语音超时")
                kotlinx.coroutines.delay(50)
            }
            currentCoroutineContext().ensureActive()
            failure.get()?.let { throw it }
            if (!audioReceived.get()) throw IOException("Edge 语音没有返回音频")
            if (sink == null) {
                streamPlayer.markFinished()
                if (!streamPlayer.finishAndAwait(PLAYBACK_DRAIN_TIMEOUT_MS)) {
                    throw IOException("Edge 语音播放超时")
                }
                streamPlayer.failure()?.let { throw it }
                if (!streamPlayer.playedAudio) throw IOException("Edge 语音没有播出声音")
            }
        } catch (e: CancellationException) {
            webSocket.cancel()
            streamPlayer.stop()
            throw e
        } catch (t: Throwable) {
            webSocket.cancel()
            if (sink != null) {
                // pipeline caller decides; playedAudio means chunks reached it
            } else if (!streamPlayer.playedAudio) {
                streamPlayer.stop()
            } else {
                // Speech already started: let buffered audio finish, then report
                // playedAudio so the caller does not repeat the reply.
                streamPlayer.markFinished()
                streamPlayer.finishAndAwait(PLAYBACK_DRAIN_TIMEOUT_MS)
            }
            if (t is EdgeTtsException) throw t
            throw EdgeTtsException(t.message ?: "Edge 语音失败", streamPlayer.playedAudio || (sink != null && audioReceived.get()), t)
        } finally {
            runCatching { webSocket.cancel() }
            socket.compareAndSet(webSocket, null)
            player.compareAndSet(streamPlayer, null)
        }
    }

    private fun parseHttpDate(value: String): Long? = runCatching {
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT")
        format.parse(value)?.time
    }.getOrNull()

    companion object {
        fun client(): OkHttpClient = CLIENT
        const val HTTP_403 = "HTTP_403"
        const val FIRST_AUDIO_TIMEOUT_MS = 10_000L
        const val TURN_TIMEOUT_MS = 45_000L
        const val PLAYBACK_DRAIN_TIMEOUT_MS = 35_000L
        val CLIENT: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}

/** Warm DNS/TLS/connection pool while the model is still thinking, so the
 *  first Edge audio does not pay full connection setup after text lands. */
internal fun prewarmEdgeConnection() {
    runCatching {
        val req = Request.Builder().url("https://speech.platform.bing.com/")
            .header("User-Agent", EdgeTtsProtocol.USER_AGENT).build()
        EdgeTtsSession.client().newCall(req).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: IOException) {}
            override fun onResponse(call: okhttp3.Call, response: Response) { response.close() }
        })
    }
}
