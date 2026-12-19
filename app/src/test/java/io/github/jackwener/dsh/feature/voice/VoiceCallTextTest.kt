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
        // Slim centred vertical bars, not bottom-aligned mosaic blocks.
        assertEquals(5, quiet.length); assertEquals(5, loud.length)
        assertTrue(quiet.all { it in "·¦│┃" })
        assertTrue(loud.all { it in "·¦│┃" })
        // Louder voice, taller peak; the peak travels as frames advance.
        assertTrue(loud.max() > quiet.max())
        assertTrue(VoiceCallText.wave(0.2f, 0) != VoiceCallText.wave(0.2f, 1))
        assertEquals(VoiceCallText.wave(0.2f, 0), VoiceCallText.wave(0.2f, 5))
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
        assertTrue(VoiceCallText.spokenReply("电量还剩 82%。").contains("百分之八十二"))
        // Long essay -> conclusion + key points + expand offer, resumable.
        val long = (1..20).joinToString("") { "这是第${it}句比较长的说明文字用来凑长度。" }
        val plan = VoiceCallText.spokenPlan(long)
        assertTrue(plan.spoken.length < long.length)
        assertTrue(plan.spoken.contains("展开"))
        assertTrue(plan.remaining.isNotEmpty())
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
        assertTrue(VoiceCallText.isBargeInPartial("打开评论", queued))
        // Talking to someone nearby over the reply does not cut it off.
        assertFalse(VoiceCallText.isBargeInPartial("你吃饭了吗", queued))
        assertFalse(VoiceCallText.isBargeInPartial("我跟你说个事", queued))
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

    @Test fun echoMisheardOwnVoiceAndShortCommandsSurvive() {
        // Own narration misheard by ASR is still echo (LCS), incl. the
        // unheard-announcement that used to re-trigger itself.
        assertTrue(VoiceCallText.isEcho("已经打开进评论区", "已打开，正在进评论区。"))
        assertTrue(VoiceCallText.isEcho("没听清再说一下", "没听清，你再说一下。"))
        assertTrue(VoiceCallText.isEcho("评论区打开了", "评论区打开了。"))
        // Fresh user commands over/after narration are not echo.
        assertFalse(VoiceCallText.isEcho("打开抖音评论区", "好，正在打开抖音。"))
        assertFalse(VoiceCallText.isEcho("下滑", "已打开。"))
        assertFalse(VoiceCallText.isEcho("停", "已停。继续说下一件事就行"))
        assertFalse(VoiceCallText.isEcho("点赞", "评论区打开了。"))
    }

    @Test fun callPhaseMachineDoesNotFlap() {
        val t = VoiceCallText
        // One-tick candidate blip never reaches the screen.
        assertEquals(t.CallPhase.SPEAKING, t.stablePhase(
            t.CallPhase.SPEAKING, t.CallPhase.LISTENING, 0, 5_000, 1))
        // Minimum dwell: speaking holds even if candidate persists briefly.
        assertEquals(t.CallPhase.SPEAKING, t.stablePhase(
            t.CallPhase.SPEAKING, t.CallPhase.LISTENING, 4_600, 5_000, 3))
        // After dwell + stable candidate, transition happens once.
        assertEquals(t.CallPhase.LISTENING, t.stablePhase(
            t.CallPhase.SPEAKING, t.CallPhase.LISTENING, 0, 5_000, 2))
        // Auth/preparing preempt instantly; leaving them is instant too.
        assertEquals(t.CallPhase.NEEDS_AUTH, t.stablePhase(
            t.CallPhase.SPEAKING, t.CallPhase.NEEDS_AUTH, 4_999, 5_000, 1))
        assertEquals(t.CallPhase.THINKING, t.stablePhase(
            t.CallPhase.NEEDS_AUTH, t.CallPhase.THINKING, 4_999, 5_000, 1))
        assertEquals(t.CallPhase.SPEAKING, t.phaseCandidate(false, false, true, true))
        assertEquals(t.CallPhase.THINKING, t.phaseCandidate(false, false, false, true))
        assertEquals(t.CallPhase.LISTENING, t.phaseCandidate(false, false, false, false))
    }

    @Test fun voiceScorePrefersQualityThenOffline() {
        // Offline wins unless network is far better (network static/stalls).
        val networkVeryHigh = VoiceCallText.voiceScore("zh-cn-x-network", "zh-CN", 500, 300, true, false)
        val offlineHigh = VoiceCallText.voiceScore("zh-cn-x-local", "zh-CN", 400, 100, false, false)
        assertTrue(offlineHigh > networkVeryHigh)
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
        // Flat rate/pitch (per-chunk jumps sounded hoarse); pauses graded.
        assertEquals(question.pitch, statement.pitch)
        assertEquals(question.rate, statement.rate)
        assertEquals(0L, question.pauseAfterMs)
        assertEquals(0L, comma.pauseAfterMs)
        assertTrue(statement.rate < 1.0f)
    }

    @Test fun spokenReplySoundsLikeSpeechNotDocument() {
        // Formal scaffolding and 您 go; the result and the question stay.
        assertEquals(
            "已经打开了网易云音乐，正在播放你喜欢的歌曲。要切下一首吗？",
            VoiceCallText.spokenReply(
                "好的，我已经为您打开了网易云音乐，正在播放您喜欢的歌曲。" +
                    "您可以随时告诉我是否需要切换下一首。"))
        // Meta-lead announcing the list below is not spoken.
        assertTrue(VoiceCallText.spokenReply(
            "以下是处理结果：\n\n歌已经停了。\n\n- 已暂停播放\n- 已关闭悬浮窗").startsWith("歌已经停了。"))
        // Long aside in brackets is for reading.
        assertEquals(
            "已经调好了。",
            VoiceCallText.spokenReply("已经调好了（这个设置会影响所有应用的默认播放行为，请注意）。"))
        // No screen pointer after a question, and none for a short reply.
        assertFalse(VoiceCallText.spokenReply("已经打开了。要继续吗？").contains("屏幕"))
        // Fullwidth commas survive emoji stripping: they are the breath pauses.
        assertTrue(VoiceCallText.spokenReply("已经打开了，正在播放。").contains("，"))
    }

    @Test fun emojiNeverSpoken() {
        assertEquals("弄好了。", VoiceCallText.spokenReply("弄好了 😊🎉"))
        assertFalse(VoiceCallText.normalizeForSpeech("好呀 (^_^) ❤️").contains("^"))
    }

    @Test fun parenthesesAndRepeatsNotSpoken() {
        assertEquals("弄好了。", VoiceCallText.spokenReply("弄好了（这个设置会影响所有应用）。弄好了。"))
        assertFalse(VoiceCallText.spokenReply("已经打开了，已经打开了。").contains("已经打开了，已经打开了"))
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
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.length <= VoiceCallText.CHUNK_MAX + 8 })
        assertEquals(
            "已经把音量调到百分之八十然后打开了网易云正在播放你喜欢的那首歌声音也调好了还把歌词也打开了",
            chunks.joinToString(""))
        // Clause punctuation is the first choice of cut.
        val clause = VoiceCallText.speechChunks("已经打开网易云了，正在播放第一首歌，声音也调好了。你还要听别的吗？")
        assertTrue(clause.first().endsWith("。"))
        assertTrue(clause.last().endsWith("？"))
    }

    @Test fun numbersReadAsSpokenChinese() {
        assertEquals("七点零级地震", VoiceCallText.numbersForSpeech("7.0级地震"))
        assertEquals("二零二六年十二月十九日凌晨", VoiceCallText.numbersForSpeech("2026-12-19凌晨"))
        assertEquals("十四点三十分", VoiceCallText.numbersForSpeech("14:30"))
        assertEquals("十四点零五分", VoiceCallText.numbersForSpeech("14:05"))
        assertEquals("十四点整", VoiceCallText.numbersForSpeech("14:00"))
        assertEquals("百分之八十二", VoiceCallText.numbersForSpeech("82%"))
        assertEquals("百分之八十二点五", VoiceCallText.numbersForSpeech("82.5%"))
        assertTrue(VoiceCallText.normalizeForSpeech("由 Tencent Hunyuan 驱动，DSH 和 AI")
            .contains("腾讯混元"))
        assertTrue(VoiceCallText.normalizeForSpeech("我是 DSH").contains("D S H"))
        assertEquals("二零二六年", VoiceCallText.numbersForSpeech("2026年"))
        assertEquals("三个", VoiceCallText.numbersForSpeech("3个"))
        assertEquals("两个", VoiceCallText.numbersForSpeech("2个"))
        assertEquals("一百元", VoiceCallText.numbersForSpeech("100元"))
        assertEquals("一百零一", VoiceCallText.chineseNumber(101))
        assertEquals("十一", VoiceCallText.chineseNumber(11))
        assertEquals("一万零一", VoiceCallText.chineseNumber(10001))
        assertEquals("三到五天", VoiceCallText.numbersForSpeech("3-5天"))
        // Versions stay spelled, not turned into decimals.
        assertEquals("v0.3.11", VoiceCallText.numbersForSpeech("v0.3.11"))
    }

    @Test fun layeredSpokenReply() {
        // Short answer read whole, no screen pointer.
        val short = VoiceCallText.spokenPlan("已经打开了，正在播放。声音调好了。")
        assertEquals("已经打开了，正在播放。声音调好了。", short.spoken)
        assertTrue(short.remaining.isEmpty())
        // Short checklist: spoken whole, not truncated to three.
        val list = VoiceCallText.spokenPlan("今天有这些安排：\n- 开会\n- 写报告\n- 健身\n- 买菜\n- 看书")
        assertTrue(list.spoken.contains("一共五项"))
        assertTrue(list.spoken.contains("看书"))
        assertTrue(list.remaining.isEmpty())
        // Hot list: top three titles, rest resumable, never only the first.
        val hot = VoiceCallText.spokenPlan(
            "已打开抖音，今日热榜第一条是吴宜泽锁定年终世界第一。\n\n" +
            "抖音热榜（热度：万）：\n1. 吴宜泽锁定年终世界第一 — 1206.9\n2. 冬天的鲜香麻辣都在锅里 — 1168.1\n" +
            "3. 数说2026全国粮食增产 — 1150.0\n4. 智神星一号完成垂直起降技术验证 — 1110.1\n5. 日本政府正式确定新版安保三文件 — 1054.0")
        assertTrue(hot.spoken.contains("今日热榜前三条"))
        assertTrue(hot.spoken.contains("冬天的鲜香麻辣"))
        assertTrue(hot.spoken.contains("粮食增产"))
        assertTrue(hot.remaining.isNotEmpty())
        // Steps: count + first + last, not first three.
        val steps = VoiceCallText.spokenPlan(
            "操作步骤如下：\n1. 打开设置页面找到通用选项\n2. 点开存储空间管理入口\n3. 选择清理缓存按钮确认\n4. 等待清理完成返回桌面")
        assertTrue(steps.spoken.contains("一共四步"))
        assertTrue(steps.spoken.contains("最后一步"))
        // Risk content is not summarised away.
        val risk = VoiceCallText.spokenPlan("删除失败了。文件还在原处，没有动过。需要确认后再重试一次。")
        assertTrue(risk.spoken.contains("删除失败"))
        assertTrue(risk.remaining.isEmpty())
        assertTrue(VoiceCallText.isContinueCommand("继续"))
        assertTrue(VoiceCallText.wantsFullRead("念全文"))
        assertFalse(VoiceCallText.isContinueCommand("打开微信"))
    }

    @Test fun dualChannelOralLeadAndAdaptive() {
        val plan = VoiceCallText.spokenPlan(
            "续上了。\n\n火花已续，连续天数和好友名单都在这里，细节很多很多。删除失败的那一项需要确认。")
        assertTrue(plan.spoken.startsWith("续上了。"))
        assertTrue(plan.spoken.contains("删除失败"))
        // Single spoken version: no screen part held back.
        assertTrue(plan.remaining.isEmpty())
        assertTrue(VoiceCallText.adaptDetail(1f, -1) < 1f)
        assertTrue(VoiceCallText.adaptDetail(1f, 1) > 1f)
        assertEquals(0.85f, VoiceCallText.adaptDetail(0.85f, -1))
        assertEquals(1.5f, VoiceCallText.adaptDetail(1.5f, 1))
        // Thin oral lead on a substantive answer is topped up to a summary.
        val thin = VoiceCallText.spokenPlan(
            "峰哥通常是指峰哥亡命天涯。\n\n" +
            "峰哥通常指自媒体博主峰哥亡命天涯，本名周丽峰，宁夏人。" +
            "他以纪实旅行和拍摄底层人物纪录片为主要内容。" +
            "他因拍摄深圳三和大神系列走红，目前在多个平台拥有超过一百八十万粉丝。" +
            "他的经历还包括早年在巨人网络做 Java 后台开发，后来创业做广告。")
        assertTrue(thin.spoken.contains("周丽峰"))
        assertTrue(thin.spoken.contains("三和大神"))
        assertTrue(thin.spoken.length > 60)
    }

    @Test fun micConditionerKillsRumbleKeepsSpeech() {
        val c = VoiceCallText.MicConditioner()
        // DC offset / rumble decays away.
        var out = FloatArray(0)
        repeat(20) { out = c.process(FloatArray(800) { 0.2f }) }
        assertTrue(out.max() < 0.02f)
        // Speech-level signal passes through.
        val c2 = VoiceCallText.MicConditioner()
        val speech = FloatArray(800) { if (it % 2 == 0) 0.3f else -0.3f }
        val passed = c2.process(speech)
        assertTrue(passed.max() > 0.2f)
        // Weak tail syllables are NOT gated down any more.
        val c3 = VoiceCallText.MicConditioner()
        val quiet = c3.process(FloatArray(800) { if (it % 2 == 0) 0.004f else -0.004f })
        assertTrue(quiet.max() >= 0.004f)
    }

    @Test fun intentGateAddressedExecutesSideTalkSilent() {
        val exec = VoiceCallText.Gate.EXECUTE
        val ignore = VoiceCallText.Gate.IGNORE
        // Addressed commands execute in every context, incl. continuous
        // control after a long pause (not engaged, not busy).
        for (cmd in listOf("打开抖音", "往下滑", "打开评论", "点个赞", "查一下热榜",
            "续火花", "帮我打开微信", "回来", "放首歌", "谁是峰哥", "今天天气怎么样")) {
            assertEquals(cmd, exec, VoiceCallText.intentGate(cmd, busy = false, engaged = false))
            assertEquals(cmd, exec, VoiceCallText.intentGate(cmd, busy = true, engaged = false))
        }
        // Side conversation is silent, busy or idle, engaged or not.
        for (side in listOf("你吃饭了吗", "我跟你说个事", "你先等我一下", "我们一会去吃饭吧",
            "我昨天去学校了", "他刚才跟我说他不来了", "你在哪呢", "最近怎么样")) {
            assertEquals(side, ignore, VoiceCallText.intentGate(side, busy = false, engaged = true))
            assertEquals(side, ignore, VoiceCallText.intentGate(side, busy = true, engaged = true))
        }
        // Evan's scenario: command given, next sentence to someone else while
        // it executes -- silent, task undisturbed. A steer still gets through.
        assertEquals(ignore, VoiceCallText.intentGate("你先吃着我马上就好", busy = true, engaged = true))
        assertEquals(exec, VoiceCallText.intentGate("往下滑", busy = true, engaged = true))
        assertEquals(exec, VoiceCallText.intentGate("停", busy = true, engaged = false))
        assertEquals(exec, VoiceCallText.intentGate("等一下", busy = true, engaged = false))
        // Loosened gate: idle unclear executes (sensitivity), only clear
        // side talk is silent; busy unclear stays silent (no disturbance).
        assertEquals(exec, VoiceCallText.intentGate("这个多少钱", busy = false, engaged = true))
        assertEquals(exec, VoiceCallText.intentGate("那个东西弄好了吗", busy = false, engaged = false))
        assertEquals(exec, VoiceCallText.intentGate("继续", busy = false, engaged = false))
        assertEquals(ignore, VoiceCallText.intentGate("那个东西弄好了吗", busy = true, engaged = false))
        assertEquals(exec, VoiceCallText.intentGate("我跟你说打开抖音", busy = true, engaged = false))
        assertEquals(exec, VoiceCallText.intentGate("上滑抖音", busy = false, engaged = false))
    }

    @Test fun quickCommandsAndCorrection() {
        fun q(t: String) = VoiceCallText.quickCommand(t)?.kind
        assertEquals(VoiceCallText.Quick.SWIPE_NEXT, q("往下滑"))
        assertEquals(VoiceCallText.Quick.SWIPE_NEXT, q("下滑下滑"))
        assertEquals(VoiceCallText.Quick.SWIPE_NEXT, q("往下华"))
        assertEquals(VoiceCallText.Quick.SWIPE_PREV, q("上滑"))
        assertEquals(VoiceCallText.Quick.COMMENTS, q("打开平论"))
        assertEquals(VoiceCallText.Quick.LIKE, q("点个赞"))
        assertEquals(VoiceCallText.Quick.BACK, q("返回"))
        assertEquals(VoiceCallText.Quick.OPEN_APP, q("打开抖阴"))
        assertEquals("抖音", VoiceCallText.quickCommand("打开抖阴")?.appName)
        // Longer / task sentences still go to the model.
        assertEquals(null, q("下滑到评论区看看热榜"))
        assertEquals(null, q("查一下抖音热榜"))
        assertEquals(null, q("你吃饭了吗"))
        assertEquals("打开抖音续火花", VoiceCallText.correctHeard("打开抖阴续花火"))
        // Basic ops all local, filler-tolerant.
        assertEquals(VoiceCallText.Quick.SWIPE_NEXT, q("嗯那个往下滑一下吧"))
        assertEquals(VoiceCallText.Quick.COMMENTS, q("打开评论区"))
        assertEquals(VoiceCallText.Quick.REPLY, q("回消息"))
        assertEquals(VoiceCallText.Quick.CLOSE_APP, q("关闭抖音"))
        assertEquals("抖音", VoiceCallText.quickCommand("关掉抖阴")?.appName)
        assertEquals(VoiceCallText.Quick.FOLLOW, q("关注"))
        assertEquals(VoiceCallText.Quick.FAVORITE, q("收藏"))
        // Cancel phrases stop the running task.
        assertTrue(VoiceCallText.isStopCommand("不用了"))
        assertTrue(VoiceCallText.isStopCommand("回去不用了"))
        assertTrue(VoiceCallText.isStopCommand("算了"))
        assertFalse(VoiceCallText.isStopCommand("打开抖音"))
        // Speech numbers: fraction / negative / ratio / date / decimal.
        assertEquals("二分之一", VoiceCallText.numbersForSpeech("1/2"))
        assertEquals("负五度", VoiceCallText.numbersForSpeech("-5度"))
        assertEquals("三十比二十", VoiceCallText.numbersForSpeech("30:20"))
        assertTrue(VoiceCallText.numbersForSpeech("2026-12-19凌晨").startsWith("二零二六年十二月十九日"))
        assertEquals("七点零级", VoiceCallText.numbersForSpeech("7.0级"))
        assertEquals("百分之八十二点五", VoiceCallText.numbersForSpeech("82.5%"))
        assertTrue(VoiceCallText.normalizeForSpeech("由 Tencent Hunyuan 驱动，DSH 和 AI")
            .contains("腾讯混元"))
        assertTrue(VoiceCallText.normalizeForSpeech("我是 DSH").contains("D S H"))
    }

    @Test fun compoundSequenceNarrationEnglishGateUnclear() {
        val seq = VoiceCallText.quickSequence("打开抖音评论区")!!
        assertEquals(2, seq.size)
        assertEquals(VoiceCallText.Quick.OPEN_APP, seq[0].kind)
        assertEquals(VoiceCallText.Quick.COMMENTS, seq[1].kind)
        assertEquals(listOf("好。", "评论区打开了。"),
            VoiceCallText.narrationFor(seq))
        assertEquals(listOf("好。", "已打开。"),
            VoiceCallText.narrationFor(VoiceCallText.quickSequence("打开抖音")!!))
        // Single basic ops narrate nothing.
        assertEquals(listOf("好。"), VoiceCallText.narrationFor(VoiceCallText.quickSequence("往下滑")!!))
        assertEquals(null, VoiceCallText.quickSequence("查一下抖音热榜"))
        // English gate: bursting into English is dropped, DSH/AI stay.
        val gated = VoiceCallText.normalizeForSpeech("好的 this is a long English sentence 我是 DSH 和 AI")
        assertFalse(gated.contains("English"))
        assertTrue(gated.contains("D S H"))
        assertTrue(VoiceCallText.normalizeForSpeech("由 Tencent Hunyuan 驱动").contains("腾讯混元"))
        // Unclear addressed speech vs clear side talk.
        assertTrue(VoiceCallText.isUnclearHeard("那个啥"))
        assertFalse(VoiceCallText.isUnclearHeard("你吃饭了吗"))
        assertFalse(VoiceCallText.isUnclearHeard("打开抖音"))
        // Fuzzy/contextual extraction: filler and word order vary in speech.
        assertEquals(2, VoiceCallText.quickSequence("那个打开一下抖音的评论区啊")!!.size)
        assertEquals(VoiceCallText.Quick.COMMENTS,
            VoiceCallText.quickSequence("抖音评论区打开一下")!!.last().kind)
        assertEquals(VoiceCallText.Quick.SWIPE_NEXT,
            VoiceCallText.quickSequence("往下面滑")!![0].kind)
        assertEquals(VoiceCallText.Quick.LIKE,
            VoiceCallText.quickSequence("给我点个赞吧")!![0].kind)
        assertEquals(null, VoiceCallText.quickSequence("查一下抖音评论区热榜"))
        // Brief spoken tiers.
        assertEquals("已打开抖音。", VoiceCallText.spokenReply(
            "已打开抖音。抖音已在屏幕上成功启动。若遇到登录提示可处理。"))
        assertTrue(VoiceCallText.isUnclearHeard("那个啥呢"))
        // Full-duplex: two-char control word inside own narration is echo,
        // the same word over unrelated narration is the user.
        assertTrue(VoiceCallText.isEcho("评论", "已打开，正在进评论区。"))
        assertFalse(VoiceCallText.isEcho("下滑", "已打开。"))
        // Gain: quiet capture boosted, silence never pumped.
        assertTrue(VoiceCallText.gainForRms(0.01f) > 4f)
        assertEquals(1f, VoiceCallText.gainForRms(0.001f))
        // Endpoint tiers: command fast, long speech patient.
        assertEquals(160L, VoiceCallText.endpointQuietMs("往下滑"))
        assertTrue(VoiceCallText.endpointQuietMs("帮我查一下最近微波辐射对心脏影响的文献") >= 550L)
        // Backchannel never barges in.
        assertFalse(VoiceCallText.isBargeInPartial("好的", listOf("正在朗读回复")))
    }

    @Test fun incompleteCommandWaitsForObject() {
        assertTrue(VoiceCallText.isIncompleteCommand("打开"))
        assertTrue(VoiceCallText.isIncompleteCommand("打开DS"))
        assertTrue(VoiceCallText.isIncompleteCommand("帮我打开"))
        assertTrue(!VoiceCallText.isIncompleteCommand("打开抖音"))
        assertTrue(!VoiceCallText.isIncompleteCommand("打开DSH"))
        assertTrue(!VoiceCallText.isIncompleteCommand("下滑"))
    }
}
