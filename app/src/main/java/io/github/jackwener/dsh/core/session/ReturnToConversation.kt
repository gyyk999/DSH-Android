package io.github.jackwener.dsh.core.session

/**
 * Whether a finished turn should pull the user back to this conversation.
 *
 * Premise: only screen-control turns are candidates. Work that never touched
 * the screen (code, PPT, research) keeps the old behaviour and never yanks
 * the user back. Within screen control:
 * - opened an app for the user to use (打开抖音/微信、放首歌): stay there;
 * - navigation / ride / payment still in progress: stay, don't interrupt;
 * - failed, or waiting on the user's confirmation: must come back;
 * - otherwise the screen work is done and has something to report: come back.
 */
internal object ReturnToConversation {
    val SCREEN_CONTROL_TOOLS = setOf(
        "screen_tap", "screen_type", "screen_swipe", "screen_scroll",
        "screen_key", "screen_set_wheel", "app_launch", "app_open_link",
    )
    private val OPEN_ONLY_TOOLS = setOf("app_launch", "app_open_link")
    // Verbs that make it a job to report on, not just "open it for me".
    private val TASK_WORDS = listOf(
        "查", "搜", "找", "看", "发", "续", "买", "订", "点", "回", "删", "改",
        "热榜", "热搜", "消息", "火花", "多少钱", "多少", "排行", "榜单",
    )
    private val OPEN_WORDS = listOf("打开", "开启", "启动", "播放", "放首", "放一首", "听歌", "open")
    private val IN_PROGRESS_WORDS = listOf(
        "导航", "打车", "叫车", "支付", "付款", "结账", "扫码", "司机", "路线",
    )
    private val IN_PROGRESS_MARKERS = listOf(
        "进行中", "等待", "正在", "已开始", "开始导航", "接单", "赶来", "输密码",
        "确认支付", "待支付", "请确认", "在路上", "预计到达",
    )
    private val NEED_USER_WORDS = listOf(
        "失败", "没成功", "卡住", "需要你确认", "请你确认", "要你确认", "等你确认",
        "需要确认", "验证码", "登录", "授权", "无法", "出错", "异常",
    )

    fun shouldReturn(userText: String, replyText: String, toolNames: List<String>, failed: Boolean): Boolean {
        val screenTools = toolNames.filter { it in SCREEN_CONTROL_TOOLS }
        if (screenTools.isEmpty()) return false
        if (failed) return true
        val reply = replyText
        if (NEED_USER_WORDS.any { it in reply }) return true
        val user = userText.lowercase()
        // Navigation / ride / payment still running: stay on that page.
        if ((IN_PROGRESS_WORDS.any { it in user } || IN_PROGRESS_WORDS.any { it in reply }) &&
            IN_PROGRESS_MARKERS.any { it in reply }) return false
        // Just opened something for the user to use: stay there, call or not.
        val openIntent = OPEN_WORDS.any { it in user }
        val taskIntent = TASK_WORDS.any { it in user.removePrefix("打开").removePrefix("开启") }
        if (openIntent && !taskIntent && screenTools.all { it in OPEN_ONLY_TOOLS }) return false
        if (openIntent && !taskIntent && reply.length <= 30) return false
        return true
    }
}
