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
        assertFalse(clean.contains("code()")); assertTrue(clean.contains("代码略过"))
        val parts = VoiceCallText.sentences("第一句。第二句！第三句没有标点")
        assertEquals(listOf("第一句。", "第二句！", "第三句没有标点"), parts)
        assertEquals(emptyList<String>(), VoiceCallText.sentences(""))
    }

    @Test fun echo() {
        assertTrue(VoiceCallText.isEcho("已经打开了微信", "已经打开了微信。"))
        assertTrue(VoiceCallText.isEcho("打开了", "已经打开了微信"))
        assertFalse(VoiceCallText.isEcho("停", "已经打开了微信"))
        assertFalse(VoiceCallText.isEcho("打开抖音", "已经打开了微信"))
    }
}
