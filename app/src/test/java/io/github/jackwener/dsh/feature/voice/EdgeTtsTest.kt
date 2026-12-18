package io.github.jackwener.dsh.feature.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeTtsTest {
    @Test fun secMsGecV2MatchesUpstreamVector() {
        // Vector generated with edge-tts 7.4.2 generate_sec_ms_gec_v2(1797600000).
        assertEquals(
            "99494379677BD293-FA8C52F9F7A4E16948565031B119C111E219BDA0DB61576D221543BC4FB744C5",
            EdgeTtsProtocol.secMsGec(1_797_600_000L),
        )
        // Same 5-minute window, same token.
        assertEquals(EdgeTtsProtocol.secMsGec(1_797_600_000L), EdgeTtsProtocol.secMsGec(1_797_600_299L))
    }

    @Test fun ssmlEscapesText() {
        val message = EdgeTtsProtocol.ssmlMessage("abc", "date", "a<b>&\"c\"")
        assertTrue(message.contains("a&lt;b&gt;&amp;&quot;c&quot;"))
        assertTrue(message.contains("zh-CN-XiaoxiaoNeural"))
        assertTrue(message.startsWith("X-RequestId:abc\r\n"))
    }

    @Test fun binaryAudioFrame() {
        val header = "Path:audio\r\nContent-Type:audio/mpeg\r\n".toByteArray()
        val audio = byteArrayOf(1, 2, 3, 4)
        val frame = byteArrayOf((header.size ushr 8).toByte(), header.size.toByte()) + header + audio
        assertArrayEquals(audio, EdgeTtsProtocol.binaryAudio(frame))
        val emptyHeader = "Path:audio\r\n".toByteArray()
        val terminator = byteArrayOf(0, emptyHeader.size.toByte()) + emptyHeader
        assertNull(EdgeTtsProtocol.binaryAudio(terminator))
        assertEquals("turn.end", EdgeTtsProtocol.textPath("Path:turn.end\r\n\r\n{}"))
    }

    @Test fun mp3ParserHandlesSplitAndBundledFrames() {
        // MPEG2 Layer III, 48 kbps, 24 kHz, mono -> 144-byte frames, 576 samples.
        val frame = ByteArray(144)
        frame[0] = 0xFF.toByte(); frame[1] = 0xF3.toByte(); frame[2] = 0x64; frame[3] = 0xC0.toByte()
        val parser = Mp3FrameParser()
        assertTrue(parser.append(frame.copyOfRange(0, 50)).isEmpty())
        val completed = parser.append(frame.copyOfRange(50, frame.size) + frame)
        assertEquals(2, completed.size)
        assertEquals(24_000, completed[0].sampleRate)
        assertEquals(1, completed[0].channels)
        assertEquals(576, completed[0].samples)
        assertEquals(144, completed[0].bytes.size)
    }

    @Test fun mp3ParserSkipsId3AndGarbage() {
        val frame = ByteArray(144)
        frame[0] = 0xFF.toByte(); frame[1] = 0xF3.toByte(); frame[2] = 0x64; frame[3] = 0xC0.toByte()
        val id3 = byteArrayOf(
            'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 5,
            1, 2, 3, 4, 5,
        )
        val parser = Mp3FrameParser()
        val frames = parser.append(id3 + byteArrayOf(9, 9, 9) + frame)
        assertEquals(1, frames.size)
        assertEquals(144, frames[0].bytes.size)
    }

    @Test fun ssmlChunksBecomeBreathPauses() {
        val message = EdgeTtsProtocol.ssmlMessage("abc", "date", "歌停了。\n已经打开网易云，\n正在播放。")
        assertTrue(message.contains("zh-CN-XiaoxiaoNeural"))
        assertTrue(message.contains("rate='+5%'"))
        assertTrue(message.contains("歌停了。<break time='260ms'/>"))
        assertTrue(message.contains("已经打开网易云，<break time='140ms'/>"))
        assertTrue(message.contains("正在播放。</prosody>"))
    }
}
