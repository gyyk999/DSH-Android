package io.github.jackwener.dsh.core.session

/**
 * Whether a finished turn should pull the user back to this conversation.
 *
 * Premise: only turns that touched the user's own (main) screen are
 * candidates. Background work (code, PPT, agent-screen operation) never
 * yanks the user back; its approvals go to the island/notification.
 * Within main-screen control, in order:
 * - failed (turn or final tool error): come back and say so;
 * - navigation / ride / payment still in progress (incl. the payment page
 *   asking for password/confirmation): stay there, don't interrupt;
 * - opened an app for the user to use (打开抖音/微信、放首歌): stay there;
 * - explicitly waiting on the user: come back;
 * - otherwise the screen work is done and has something to report: come back.
 * DSH's own approval/permission/question/takeover cards are handled by
 * SessionStore, not by reply keywords here.
 *
 * Voice-call turns (Evan 2026-12-19): screen operation never returns on
 * its own -- he stays in the app and keeps directing by voice (打开/下滑/
 * 评论/点赞/查热榜 alike). Only failure/stuck, an explicit need for him
 * (incl. authorization asks in the reply; DSH cards via SessionStore), or
 * his own "回来/回对话" brings him back. Typed turns keep the rules above.
 */
internal object ReturnToConversation {
    val SCREEN_CONTROL_TOOLS = setOf(
        "screen_tap", "screen_type", "screen_swipe", "screen_scroll",
        "screen_key", "screen_set_wheel", "screen_read", "screen_capture",
        "screen_wait", "app_launch", "app_open_link", "app_send_intent",
        "share_to_app", "hand_to_user",
    )

    /** One tool call of the turn; [screen] is its `screen` argument, [result] its result text. */
    data class ToolUse(
        val name: String,
        val screen: String? = null,
        val isError: Boolean = false,
        val result: String? = null,
    )

    /**
     * Whether [tool] operated the user's own screen. An explicit agent-screen
     * argument, or a result saying the agent screen was used (argument omitted
     * while an agent screen existed), does not count.
     */
    fun isMainScreen(tool: ToolUse): Boolean {
        if (tool.name !in SCREEN_CONTROL_TOOLS) return false
        if (tool.screen == "agent") return false
        val r = tool.result ?: return true
        return "on the agent screen" !in r && "· agent screen" !in r &&
            "agent screen (" !in r && "front of the agent screen" !in r
    }

    // Verbs that make it a job to report on, not just "open it for me".
    // Bare 看/回/点 are excluded: 打开抖音给我看 / 点开抖音 are still open-for-me.
    private val TASK_WORDS = listOf(
        "查", "搜", "找", "发", "续", "买", "订", "删", "改", "下载", "安装",
        "点赞", "评论", "关注", "设置", "关闭", "热榜", "热搜", "消息", "火花",
        "多少钱", "多少", "排行", "榜单",
    )
    private val OPEN_PREFIX = Regex(
        "^(帮我|麻烦|请|给我)?(打开|开启|启动|开一下|开|进一下|进|去|播放|放一首|放首|放|听歌|听|open)",
    )
    private val OPEN_FILLER = listOf("给我看", "让我看", "给我用", "一下", "吧", "啊", "呀")
    private val IN_PROGRESS_WORDS = listOf(
        "导航", "打车", "叫车", "支付", "付款", "结账", "扫码", "司机", "路线",
    )
    private val IN_PROGRESS_MARKERS = listOf(
        "进行中", "等待", "正在", "已开始", "开始导航", "导航中", "接单", "赶来",
        "输密码", "输入密码", "确认支付", "待支付", "请确认", "在路上", "预计到达",
        "规划好了", "已规划", "路线已", "已叫车", "已下单", "扫码支付", "请支付",
    )
    // Explicit asks only. A passing mention (登录提示 / 授权说明) is not a need.
    private val NEED_USER_PHRASES = listOf(
        "需要你确认", "请你确认", "要你确认", "等你确认", "需要你处理", "请你处理",
        "需要你输入", "请输入验证码", "需要验证码", "请登录", "需要你登录",
        "请授权", "需要你授权", "需要你选择", "请你选择", "卡住了", "无法继续",
        "需要你接手", "请你接手",
    )
    private val FAILURE_PHRASES = listOf(
        "没找到", "失败", "没打开", "打不开", "无法打开", "没成功", "出错了", "没有找到",
    )

    // His explicit "come back" in a voice call. Bare 回来 only as the
    // command itself (回来/你回来/先回来吧), not 滑回来/拉回来.
    private val RETURN_COMMAND = Regex(
        "(回对话|回到对话|返回对话|回聊天|回到聊天|回界面|回到界面|^(你|先|给我|赶紧)?回来(吧|啊|呀)?$|(你|先|给我)回来)",
    )

    fun shouldReturn(userText: String, replyText: String, tools: List<ToolUse>, failed: Boolean): Boolean {
        val voice = VoicePrompt.isVoice(userText)
        val user = VoicePrompt.strip(userText).trim().lowercase()
        // He said come back: come back, tools or not.
        if (voice && RETURN_COMMAND.containsMatchIn(user)) return true
        val mainTools = tools.filter { isMainScreen(it) }
        if (mainTools.isEmpty()) return false
        val reply = replyText
        // Failure: the turn itself, the final tool erroring, or a tool error
        // the reply reports as failure (a recovered mid-turn error is not one).
        val toolFailed = mainTools.last().isError ||
            (mainTools.any { it.isError } && FAILURE_PHRASES.any { it in reply })
        if (failed || toolFailed) return true
        // Voice call: stay in the app and keep directing; only failure
        // (above), an explicit need/authorization ask, or his 回来 returns.
        if (voice) return NEED_USER_PHRASES.any { it in reply }
        // Navigation / ride / payment still running: stay on that page, even
        // when it asks for password/confirmation there (DSH's own cards pop
        // back through SessionStore instead).
        if ((IN_PROGRESS_WORDS.any { it in user } || IN_PROGRESS_WORDS.any { it in reply }) &&
            IN_PROGRESS_MARKERS.any { it in reply }) return false
        // Just opened something for the user to use: stay there, call or not.
        // No reply-length cap and taps are fine (放歌要点播放); a passing
        // 登录提示 in the reply does not override this.
        val openIntent = OPEN_PREFIX.containsMatchIn(user)
        var rest = user.replace(OPEN_PREFIX, "")
        OPEN_FILLER.forEach { rest = rest.replace(it, "") }
        val taskIntent = TASK_WORDS.any { it in rest }
        if (openIntent && !taskIntent) return false
        if (NEED_USER_PHRASES.any { it in reply }) return true
        return true
    }
}
