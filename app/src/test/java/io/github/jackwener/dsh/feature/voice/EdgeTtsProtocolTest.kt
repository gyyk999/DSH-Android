package io.github.jackwener.dsh.feature.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeTtsProtocolTest {
    @Test
    fun secMsGecMatchesEdgeTtsVector() {
        // Vector generated with edge-tts 7.4.2 generate_sec_ms_gec_v2.
        assertEquals(
            "28BF60079190F253-B9BD82089E4F8AD5CCA2EB3B9315A4CA5B17D660D6421A2380FD9ADDA9AE28FF",
            EdgeTtsProtocol.secMsGec(1797700000L),
        )
    }

    @Test
    fun ssmlMatchesEdgeTtsShape() {
        val msg = EdgeTtsProtocol.ssmlMessage("abc", "Wed Dec 20 2026 00:00:00 GMT+0000 (Coordinated Universal Time)", "你好。\n我是晓晓。")
        assertTrue(msg.contains("xml:lang='en-US'"))
        assertTrue(msg.contains("zh-CN-XiaoxiaoNeural"))
        assertTrue(msg.contains("rate='-5%'"))
        assertFalse(msg.contains("<break"))
        assertTrue(msg.contains("你好。我是晓晓。"))
    }

    @Test
    fun configEnablesSentenceBoundary() {
        assertTrue(EdgeTtsProtocol.configMessage("t").contains("\"sentenceBoundaryEnabled\":\"true\""))
    }
}
