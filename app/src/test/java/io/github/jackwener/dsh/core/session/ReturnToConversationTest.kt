package io.github.jackwener.dsh.core.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReturnToConversationTest {
    private fun tool(name: String, screen: String? = "main", error: Boolean = false, result: String? = null) =
        ReturnToConversation.ToolUse(name, screen, error, result)

    @Test fun nonScreenWorkNeverReturns() {
        assertFalse(ReturnToConversation.shouldReturn("写个PPT", "做好了", listOf(tool("bash"), tool("write")), false))
        // Agent-screen operation is background work too.
        assertFalse(ReturnToConversation.shouldReturn(
            "查一下热榜", "今日热榜前三条是……",
            listOf(tool("app_launch", "agent"), tool("screen_read", "agent")), false))
        assertFalse(ReturnToConversation.shouldReturn(
            "查一下热榜", "今日热榜前三条是……",
            listOf(tool("app_launch", null, result = "Launched 抖音 on the agent screen (the user's screen is not affected): ok")), false))
    }

    @Test fun openAppForUserStays() {
        assertFalse(ReturnToConversation.shouldReturn("打开抖音", "已打开抖音。", listOf(tool("app_launch")), false))
        assertFalse(ReturnToConversation.shouldReturn("打开微信", "已打开。", listOf(tool("app_launch")), false))
        assertFalse(ReturnToConversation.shouldReturn("开抖音", "已打开抖音。", listOf(tool("app_launch")), false))
        assertFalse(ReturnToConversation.shouldReturn("进微信", "已打开微信。", listOf(tool("app_launch")), false))
        assertFalse(ReturnToConversation.shouldReturn("帮我开一下抖音", "已打开抖音。", listOf(tool("app_launch")), false))
        assertFalse(ReturnToConversation.shouldReturn("打开抖音给我看", "已打开抖音。", listOf(tool("app_launch")), false))
        // Music needs a tap on play; still open-for-me, no reply-length cap.
        assertFalse(ReturnToConversation.shouldReturn(
            "放首歌", "已打开音乐并开始播放你最近听的那首歌，播放页就在你屏幕上，想切歌直接点下一首就行。",
            listOf(tool("app_launch"), tool("screen_tap")), false))
    }

    @Test fun videoExampleStays() {
        // Real failure: voice suffix polluted the user text with task words and
        // the reply's passing 登录提示 was read as "needs the user".
        val legacy = "打开抖音\n（语音通话中，双通道回复：第一段是口头版，只写要念出来的话；" +
            "查人说清是谁；热榜热搜类念前三条标题；只有简单操作才一句，如“续上了。”）"
        val reply = "已打开抖音。抖音（com.ss.android.ugc.aweme）已在用户屏幕上成功启动，" +
            "若遇到开屏广告或登录提示，可按需处理。"
        assertFalse(ReturnToConversation.shouldReturn(legacy, reply, listOf(tool("app_launch")), false))
        assertFalse(ReturnToConversation.shouldReturn(
            "打开抖音" + VoicePrompt.FULL, reply, listOf(tool("app_launch")), false))
        assertFalse(ReturnToConversation.shouldReturn(
            "打开抖音" + VoicePrompt.SHORT, reply, listOf(tool("app_launch")), false))
    }

    @Test fun screenWorkWithReportReturns() {
        assertTrue(ReturnToConversation.shouldReturn("打开抖音看热榜", "今日热榜前三条是……", listOf(tool("app_launch"), tool("screen_tap")), false))
        assertTrue(ReturnToConversation.shouldReturn("帮我续火花", "续上了。", listOf(tool("app_launch"), tool("screen_tap")), false))
        // Already in the app: a read-only turn still reports back.
        assertTrue(ReturnToConversation.shouldReturn(
            "查热榜", "今日热榜前三条是……", listOf(tool("screen_read")), false))
        assertTrue(ReturnToConversation.shouldReturn(
            "把这个分享到微信", "已分享。", listOf(tool("share_to_app", null)), false))
        assertTrue(ReturnToConversation.shouldReturn(
            "打开微信发消息给张三", "发好了。", listOf(tool("app_launch"), tool("screen_tap")), false))
    }

    @Test fun inProgressStays() {
        assertFalse(ReturnToConversation.shouldReturn("导航去机场", "已开始导航，预计到达一小时。", listOf(tool("app_launch"), tool("screen_tap")), false))
        assertFalse(ReturnToConversation.shouldReturn("帮我打车", "司机正在赶来。", listOf(tool("app_launch"), tool("screen_tap")), false))
        assertFalse(ReturnToConversation.shouldReturn(
            "导航去机场", "路线规划好了。", listOf(tool("app_launch"), tool("screen_tap")), false))
        // Payment page asks on the page itself: stay there (DSH's own card pops back instead).
        assertFalse(ReturnToConversation.shouldReturn(
            "帮我付款", "请在微信里输密码。", listOf(tool("screen_tap")), false))
        assertFalse(ReturnToConversation.shouldReturn(
            "帮我付款", "需要你确认支付。", listOf(tool("screen_tap")), false))
    }

    @Test fun failureAndExplicitAskReturn() {
        assertTrue(ReturnToConversation.shouldReturn("打开抖音", "", listOf(tool("app_launch")), true))
        // Tool-level failure, even though the reply has no need-user keyword.
        assertTrue(ReturnToConversation.shouldReturn(
            "打开抖音", "没找到抖音。", listOf(tool("app_launch", error = true)), false))
        assertTrue(ReturnToConversation.shouldReturn(
            "打开抖音", "打开失败了。", listOf(tool("app_launch", error = true)), false))
        // Recovered mid-turn error + open-for-me success: stay.
        assertFalse(ReturnToConversation.shouldReturn(
            "打开抖音", "已打开抖音。",
            listOf(tool("screen_tap", error = true), tool("app_launch")), false))
        assertTrue(ReturnToConversation.shouldReturn(
            "帮我续火花", "需要你确认一下这个账号。", listOf(tool("screen_tap")), false))
        assertTrue(ReturnToConversation.shouldReturn(
            "帮我登录淘宝", "请输入验证码。", listOf(tool("screen_tap")), false))
    }

    @Test fun voiceCallOperationStays() {
        fun v(text: String) = text + VoicePrompt.SHORT
        // Continuous directing: every step stays in the app.
        assertFalse(ReturnToConversation.shouldReturn(v("打开抖音"), "已打开抖音。", listOf(tool("app_launch")), false))
        assertFalse(ReturnToConversation.shouldReturn(v("往下滑"), "已下滑。", listOf(tool("screen_swipe")), false))
        assertFalse(ReturnToConversation.shouldReturn(v("打开评论"), "评论区已打开。", listOf(tool("screen_tap")), false))
        assertFalse(ReturnToConversation.shouldReturn(v("点个赞"), "已点赞。", listOf(tool("screen_tap")), false))
        assertFalse(ReturnToConversation.shouldReturn(v("查一下热榜"), "今日热榜前三条是……", listOf(tool("screen_read")), false))
        assertFalse(ReturnToConversation.shouldReturn(v("帮我续火花"), "续上了。", listOf(tool("screen_tap")), false))
        // 滑回来 is an operation, not the come-back command.
        assertFalse(ReturnToConversation.shouldReturn(v("往上滑回来"), "已滑回。", listOf(tool("screen_swipe")), false))
        // Typed equivalents keep the old rules.
        assertTrue(ReturnToConversation.shouldReturn("往下滑", "已下滑。", listOf(tool("screen_swipe")), false))
        assertTrue(ReturnToConversation.shouldReturn("查一下热榜", "今日热榜前三条是……", listOf(tool("screen_read")), false))
    }

    @Test fun voiceCallReturnsOnlyWhenToldOrStuck() {
        fun v(text: String) = text + VoicePrompt.SHORT
        assertTrue(ReturnToConversation.shouldReturn(v("回来"), "好的。", emptyList(), false))
        assertTrue(ReturnToConversation.shouldReturn(v("回对话"), "好的。", listOf(tool("screen_tap")), false))
        assertTrue(ReturnToConversation.shouldReturn(v("你先回来吧"), "好的。", listOf(tool("screen_tap")), false))
        // Failure / stuck / authorization ask still return in a call.
        assertTrue(ReturnToConversation.shouldReturn(v("往下滑"), "", listOf(tool("screen_swipe")), true))
        assertTrue(ReturnToConversation.shouldReturn(v("打开评论"), "没找到评论按钮。", listOf(tool("screen_tap", error = true)), false))
        assertTrue(ReturnToConversation.shouldReturn(v("帮我登录"), "请授权后继续。", listOf(tool("screen_tap")), false))
        assertTrue(ReturnToConversation.shouldReturn(v("往下滑"), "卡住了，需要你处理。", listOf(tool("screen_swipe")), false))
    }

    @Test fun voicePromptStrip() {
        assertEquals("打开抖音", VoicePrompt.strip("打开抖音" + VoicePrompt.FULL))
        assertEquals("打开抖音", VoicePrompt.strip("打开抖音" + VoicePrompt.SHORT))
        assertEquals("打开抖音", VoicePrompt.strip("打开抖音\n（语音通话中，双通道回复：……）"))
        assertEquals("打开抖音", VoicePrompt.strip("打开抖音"))
    }
}
