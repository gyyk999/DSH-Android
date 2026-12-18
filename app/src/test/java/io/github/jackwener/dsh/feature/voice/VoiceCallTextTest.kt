package io.github.jackwener.dsh.feature.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallTextTest {
    @Test fun stopWords() {
        assertTrue(VoiceCallText.isStopCommand("停"))
        assertTrue(VoiceCallText.isStopCommand("等一下！"))
        assertTrue(VoiceCallText.isStopCommand("别说了"))
        assertTrue(VoiceCallText.isStopCommand("停一下停一下"))
        assertFalse(VoiceCallText.isStopCommand("停在设置页面别动了然后点返回"))
        assertFalse(VoiceCallText.isStopCommand("打开微信"))
        assertFalse(VoiceCallText.isStopCommand(""))
    }

    @Test fun sensitiveGuard() {
        assertTrue(VoiceCallText.looksSensitive("我的密码是123456"))
        assertTrue(VoiceCallText.looksSensitive("验证码 884210"))
        assertFalse(VoiceCallText.looksSensitive("帮我改一下密码"))
        assertFalse(VoiceCallText.looksSensitive("打开12306"))
    }

    @Test fun cleanAndSplit() {
        val md = "## 结果\n已经**打开**了微信。\n- 第一步完成！\n```\ncode()\n```\n详情看 https://example.com/a"
        val clean = VoiceCallText.cleanForSpeech(md)
        assertFalse(clean.contains("#")); assertFalse(clean.contains("*"))
        assertFalse(clean.contains("code()")); assertTrue(clean.contains("代码在屏幕上"))
        val parts = VoiceCallText.sentences("第一句。第二句！第三句没有标点")
        assertEquals(listOf("第一句。", "第二句！", "第三句没有标点"), parts)
        assertEquals(emptyList<String>(), VoiceCallText.sentences(""))
    }

    @Test fun islandWave() {
        val quiet = VoiceCallText.wave(0.02f, 0)
        val loud = VoiceCallText.wave(0.3f, 0)
        assertEquals(7, quiet.length); assertEquals(7, loud.length)
        assertTrue(quiet.all { it in "▁▂▃▄▅▆▇█" })
        // Louder voice, taller peak; the peak travels as frames advance.
        assertTrue(loud.max() > quiet.max())
        assertTrue(VoiceCallText.wave(0.2f, 0) != VoiceCallText.wave(0.2f, 1))
        assertEquals(VoiceCallText.wave(0.2f, 0), VoiceCallText.wave(0.2f, 7))
    }

    @Test fun islandUserSpeaking() {
        // Partial text that is not echo = speaking, even over the TTS (barge-in).
        assertTrue(VoiceCallText.isUserSpeaking("打开微信", false, true, 0f, Long.MAX_VALUE))
        // Echo of our own TTS is not the user; raw level during playback is not either.
        assertFalse(VoiceCallText.isUserSpeaking("已经打开了", true, true, 0.2f, 0))
        assertFalse(VoiceCallText.isUserSpeaking("", false, true, 0.2f, 0))
        // TTS silent: loud level counts, and holds briefly between syllables.
        assertTrue(VoiceCallText.isUserSpeaking("", false, false, 0.1f, Long.MAX_VALUE))
        assertTrue(VoiceCallText.isUserSpeaking("", false, false, 0.001f, 300))
        assertFalse(VoiceCallText.isUserSpeaking("", false, false, 0.001f, 5_000))
    }

    @Test fun islandShortPriority() {
        val wave = VoiceCallText.wave(0.2f, 0)
        // Needs-auth beats everything, including the wave: approval is never bypassed or hidden.
        assertEquals("需要授权", VoiceCallText.islandShort(true, true, true, wave, true, true))
        assertEquals("准备中", VoiceCallText.islandShort(true, false, true, wave, false, false))
        assertEquals(wave, VoiceCallText.islandShort(false, false, true, wave, true, true))
        assertEquals("朗读中", VoiceCallText.islandShort(false, false, false, wave, true, true))
        assertEquals("思考中", VoiceCallText.islandShort(false, false, false, wave, false, true))
        assertEquals("通话中", VoiceCallText.islandShort(false, false, false, wave, false, false))
        assertEquals(null, VoiceCallText.islandProgress(0.2f, false))
        assertTrue(VoiceCallText.islandProgress(0.2f, true)!! in 10..100)
        assertEquals(100, VoiceCallText.islandProgress(1f, true))
    }

    @Test fun spokenReplyShort() {
        // Filler opener dropped, point first.
        assertEquals("已经打开微信了。", VoiceCallText.spokenReply("好的，已经打开微信了。"))
        // Percent read as words, not symbols.
        assertTrue(VoiceCallText.spokenReply("电量还剩 82%。").contains("百分之82"))
        // Long essay -> first sentences + screen pointer, never the whole thing.
        val long = (1..12).joinToString("") { "这是第${it}句比较长的说明文字用来凑长度。" }
        val spoken = VoiceCallText.spokenReply(long)
        assertTrue(spoken.length <= VoiceCallText.SPOKEN_MAX + 20)
        assertTrue(spoken.endsWith("剩下的看屏幕。"))
        assertTrue(VoiceCallText.spokenReply("```\ncode()\n```").contains("代码在屏幕上"))
    }

    @Test fun noiseAndBargeIn() {
        assertTrue(VoiceCallText.isNoiseUtterance("嗯"))
        assertTrue(VoiceCallText.isNoiseUtterance("嗯嗯嗯"))
        assertTrue(VoiceCallText.isNoiseUtterance("谢谢观看"))
        assertFalse(VoiceCallText.isNoiseUtterance("打开微信"))
        val queued = listOf("已经打开微信了。", "正在播放第一首歌。")
        // User asking the next thing over the reply: barge in at partial time.
        assertTrue(VoiceCallText.isBargeInPartial("把歌停了", queued))
        // Our own voice coming back is not barge-in, whichever queued sentence it matches.
        assertFalse(VoiceCallText.isBargeInPartial("正在播放", queued))
        assertFalse(VoiceCallText.isBargeInPartial("嗯", queued))
        assertTrue(VoiceCallText.isEchoOfAny("播放第一首", queued))
    }

    @Test fun echo() {
        assertTrue(VoiceCallText.isEcho("已经打开了微信", "已经打开了微信。"))
        assertTrue(VoiceCallText.isEcho("打开了", "已经打开了微信"))
        assertFalse(VoiceCallText.isEcho("停", "已经打开了微信"))
        assertFalse(VoiceCallText.isEcho("打开抖音", "已经打开了微信"))
    }

    @Test fun voiceScorePrefersQualityThenOffline() {
        // Very-high network voice beats high offline; equal quality stays offline.
        val networkVeryHigh = VoiceCallText.voiceScore("zh-cn-x-network", "zh-CN", 500, 300, true, false)
        val offlineHigh = VoiceCallText.voiceScore("zh-cn-x-local", "zh-CN", 400, 100, false, false)
        assertTrue(networkVeryHigh > offlineHigh)
        val offlineVeryHigh = VoiceCallText.voiceScore("zh-cn-x-local", "zh-CN", 500, 100, false, false)
        assertTrue(offlineVeryHigh > networkVeryHigh)
        val notInstalled = VoiceCallText.voiceScore("zh-cn-x-neural", "zh-CN", 500, 100, false, true)
        assertTrue(notInstalled < offlineHigh)
    }

    @Test fun speechChunksNormalizeAndBreathe() {
        assertEquals("DSH 已经打开 WiFi 了。", VoiceCallText.normalizeForSpeech("DSH已经打开Wi-Fi了。")
            .replace("D S H", "DSH"))
        val chunks = VoiceCallText.speechChunks("已经打开网易云了，正在播放第一首歌，声音也调好了。你还要听别的吗？")
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.length <= VoiceCallText.CHUNK_MAX + 8 })
        assertTrue(chunks.last().endsWith("？"))
        assertEquals(listOf("出错了，请看屏幕。"), VoiceCallText.speechChunks("出错了，请看屏幕。"))
    }

    @Test fun prosodyFollowsPunctuation() {
        val question = VoiceCallText.prosodyFor("还要继续吗？")
        val statement = VoiceCallText.prosodyFor("已经打开了，正在播放第一首歌，声音也调好了。")
        val comma = VoiceCallText.prosodyFor("已经打开了，")
        assertTrue(question.pitch > statement.pitch)
        assertTrue(question.pauseAfterMs > comma.pauseAfterMs)
        assertTrue(statement.rate < 1.0f)
        assertTrue(VoiceCallText.prosodyFor("好了。").rate > statement.rate)
    }

    @Test fun spokenReplySoundsLikeSpeechNotDocument() {
        // Formal scaffolding and 您 go; the result and the question stay.
        assertEquals(
            "已经打开网易云音乐了，正在播放你喜欢的歌曲。要切下一首吗？",
            VoiceCallText.spokenReply(
                "好的，我已经为您打开了网易云音乐，正在播放您喜欢的歌曲。" +
                    "您可以随时告诉我是否需要切换下一首。"))
        // Meta-lead announcing the list below is not spoken.
        assertEquals(
            "歌已经停了。",
            VoiceCallText.spokenReply("以下是处理结果：\n\n歌已经停了。\n\n- 已暂停播放\n- 已关闭悬浮窗"))
        // Long aside in brackets is for reading.
        assertEquals(
            "已经调好了。",
            VoiceCallText.spokenReply("已经调好了（这个设置会影响所有应用的默认播放行为，请注意）。"))
        // No screen pointer after a question, and none for a short reply.
        assertFalse(VoiceCallText.spokenReply("已经打开了。要继续吗？").contains("屏幕"))
        // Fullwidth commas survive emoji stripping: they are the breath pauses.
        assertTrue(VoiceCallText.spokenReply("已经打开了，正在播放。").contains("，"))
    }

    @Test fun sentencesKeepDecimalsAndClosers() {
        assertEquals(
            listOf("电量还剩3.5格。", "他说“好了。”", "下一句"),
            VoiceCallText.sentences("电量还剩3.5格。他说“好了。”下一句"))
        assertEquals(
            listOf("第一项", "第二项", "第三项。"),
            VoiceCallText.sentences("第一项\n第二项\n第三项。"))
    }

    @Test fun speechChunksBreakRunOnsNaturally() {
        // No punctuation at all: cut before a breath-starter, never mid-number.
        val chunks = VoiceCallText.speechChunks(
            "已经把音量调到百分之八十然后打开了网易云正在播放你喜欢的那首歌声音也调好了还把歌词也打开了")
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= VoiceCallText.CHUNK_MAX + 8 })
        assertEquals(
            "已经把音量调到百分之八十然后打开了网易云正在播放你喜欢的那首歌声音也调好了还把歌词也打开了",
            chunks.joinToString(""))
        // Clause punctuation is the first choice of cut.
        val clause = VoiceCallText.speechChunks("已经打开网易云了，正在播放第一首歌，声音也调好了。你还要听别的吗？")
        assertTrue(clause.first().endsWith("，"))
        assertTrue(clause.last().endsWith("？"))
    }
}
