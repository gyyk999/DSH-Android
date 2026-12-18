package io.github.jackwener.dsh.core.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReturnToConversationTest {
    @Test fun nonScreenWorkNeverReturns() {
        assertFalse(ReturnToConversation.shouldReturn("写个PPT", "做好了", listOf("bash", "write"), false))
    }
    @Test fun openAppForUserStays() {
        assertFalse(ReturnToConversation.shouldReturn("打开抖音", "已打开抖音。", listOf("app_launch"), false))
        assertFalse(ReturnToConversation.shouldReturn("打开微信", "已打开。", listOf("app_launch"), false))
    }
    @Test fun screenWorkWithReportReturns() {
        assertTrue(ReturnToConversation.shouldReturn("打开抖音看热榜", "今日热榜前三条是……", listOf("app_launch", "screen_tap"), false))
        assertTrue(ReturnToConversation.shouldReturn("帮我续火花", "续上了。", listOf("app_launch", "screen_tap"), false))
    }
    @Test fun inProgressStays() {
        assertFalse(ReturnToConversation.shouldReturn("导航去机场", "已开始导航，预计到达一小时。", listOf("app_launch", "screen_tap"), false))
        assertFalse(ReturnToConversation.shouldReturn("帮我打车", "司机正在赶来。", listOf("app_launch", "screen_tap"), false))
    }
    @Test fun failureAndConfirmationReturn() {
        assertTrue(ReturnToConversation.shouldReturn("打开抖音", "", listOf("app_launch"), true))
        assertTrue(ReturnToConversation.shouldReturn("帮我付款", "需要你确认支付。", listOf("screen_tap"), false))
    }
}
