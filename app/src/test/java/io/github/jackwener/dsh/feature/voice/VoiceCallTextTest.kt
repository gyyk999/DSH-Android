package io.github.jackwener.dsh.feature.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import io.github.jackwener.dsh.core.capability.UiElement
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
        assertFalse(clean.contains("code()")); assertFalse(clean.contains("代码在屏幕上"))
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

    @Test fun spokenReplyReadsOriginalWhole() {
        // No oral version, no summary: wording stays as written.
        assertEquals("好的，已经打开微信了。", VoiceCallText.spokenReply("好的，已经打开微信了。"))
        assertEquals("电量还剩 82%。", VoiceCallText.spokenReply("电量还剩 82%。"))
        val long = (1..20).joinToString("") { "这是第${it}句比较长的说明文字用来凑长度。" }
        assertEquals(long, VoiceCallText.spokenReply(long))
        // Lists are read whole, every item, no top-three summary.
        val list = VoiceCallText.spokenReply("今天有这些安排：\n- 开会\n- 写报告\n- 健身\n- 买菜\n- 看书")
        for (item in listOf("开会", "写报告", "健身", "买菜", "看书")) assertTrue(list.contains(item))
        assertFalse(list.contains("一共五项"))
        // Code blocks are simply not spoken; nothing is announced instead.
        assertEquals("", VoiceCallText.spokenReply("```\ncode()\n```"))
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
        assertTrue(VoiceCallText.isBargeInPartial("你吃饭了吗", queued))
        assertTrue(VoiceCallText.isBargeInPartial("我跟你说个事", queued))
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

    @Test fun spokenReplyKeepsOriginalWording() {
        // Formal wording is NOT colloquialised any more.
        assertEquals(
            "好的，我已经为您打开了网易云音乐。您可以随时告诉我是否需要切换下一首。",
            VoiceCallText.spokenReply(
                "好的，我已经为您打开了网易云音乐。" +
                    "您可以随时告诉我是否需要切换下一首。"))
        // Meta-lead stays: it is part of the original.
        assertTrue(VoiceCallText.spokenReply(
            "以下是处理结果：\n\n歌已经停了。").startsWith("以下是处理结果"))
        // Parenthetical aside is still not spoken.
        assertEquals(
            "已经调好了。",
            VoiceCallText.spokenReply("已经调好了（这个设置会影响所有应用的默认播放行为，请注意）。"))
        assertTrue(VoiceCallText.spokenReply("已经打开了，正在播放。").contains("，"))
    }

    @Test fun emojiNeverSpoken() {
        assertEquals("弄好了。", VoiceCallText.spokenReply("弄好了 😊🎉"))
        assertFalse(VoiceCallText.normalizeForSpeech("好呀 (^_^) ❤️").contains("^"))
    }

    @Test fun parenthesesNotSpokenRepeatsKept() {
        assertEquals("弄好了。弄好了。", VoiceCallText.spokenReply("弄好了（这个设置会影响所有应用）。弄好了。"))
        assertTrue(VoiceCallText.spokenReply("已经打开了，已经打开了。").contains("已经打开了，已经打开了"))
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
        // Original English is read as written, DSH/AI stay as letters.
        val gated = VoiceCallText.normalizeForSpeech("好的 this is a long English sentence 我是 DSH 和 AI")
        assertTrue(gated.contains("English"))
        assertTrue(gated.contains("D S H"))
        assertTrue(VoiceCallText.normalizeForSpeech("由 Tencent Hunyuan 驱动").contains("腾讯混元"))
        // Unclear addressed speech vs clear side talk.
        // Fuzzy/contextual extraction: filler and word order vary in speech.
        assertEquals(2, VoiceCallText.quickSequence("那个打开一下抖音的评论区啊")!!.size)
        assertEquals(VoiceCallText.Quick.COMMENTS,
            VoiceCallText.quickSequence("抖音评论区打开一下")!!.last().kind)
        assertEquals(VoiceCallText.Quick.SWIPE_NEXT,
            VoiceCallText.quickSequence("往下面滑")!![0].kind)
        assertEquals(VoiceCallText.Quick.LIKE,
            VoiceCallText.quickSequence("给我点个赞吧")!![0].kind)
        assertEquals(null, VoiceCallText.quickSequence("查一下抖音评论区热榜"))
        // Merged definite fragments stay local, never a repeated model turn.
        assertEquals(3, VoiceCallText.quickSequence("打开抖音。向下滑。打开消息。")!!.size)
        assertEquals(null, VoiceCallText.quickSequence("打开抖音。查一下热榜。"))
        // No brief tier: every sentence is read.
        assertEquals("已打开抖音。抖音已在屏幕上成功启动。若遇到登录提示可处理。", VoiceCallText.spokenReply(
            "已打开抖音。抖音已在屏幕上成功启动。若遇到登录提示可处理。"))
        // Full-duplex: two-char control word inside own narration is echo,
        // the same word over unrelated narration is the user.
        assertTrue(VoiceCallText.isEcho("评论", "已打开，正在进评论区。"))
        assertFalse(VoiceCallText.isEcho("下滑", "已打开。"))
        // Gain: quiet capture boosted, silence never pumped.
        assertTrue(VoiceCallText.gainForRms(0.01f) > 4f)
        assertEquals(1f, VoiceCallText.gainForRms(0.001f))
        // Endpoint tiers: command fast, long speech patient.
        assertEquals(180L, VoiceCallText.endpointQuietMs("往下滑"))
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

    @Test fun quickExpansion() {
        fun q(t: String) = VoiceCallText.quickCommand(t)
        assertEquals(VoiceCallText.Quick.REPLY, q("打开消息页")?.kind)
        assertEquals(VoiceCallText.Quick.TAB, q("首页")?.kind)
        assertTrue(VoiceCallText.isHangupCommand("OK，挂了吧"))
        assertEquals("拼多多", q("打开拼多多")?.appName)
        assertEquals(3, q("下滑三次")?.repeat)
        assertEquals(VoiceCallText.Quick.LOCK, q("锁屏")?.kind)
        assertEquals(VoiceCallText.Quick.INPUT_TEXT, q("输入你好")?.kind)
        assertEquals(null, q("输入密码1234"))
        // Compound known-app op must not be hijacked by dynamic-app matching.
        assertEquals(2, VoiceCallText.quickSequence("打开抖音评论区")!!.size)
    }

    @Test fun negationNeverQuick() {
        assertEquals(null, VoiceCallText.quickCommand("不要下滑"))
        assertEquals(null, VoiceCallText.quickCommand("我不想看评论"))
        assertEquals(null, VoiceCallText.quickSequence("别打开抖音"))
    }

    @Test fun turnMergeWaitSemantic() {
        // Complete short command: dispatch almost at once.
        assertTrue(VoiceCallText.turnMergeWaitMs("打开抖音") <= 300L)
        // Mid-thought endings wait for the continuation (long speech).
        assertTrue(VoiceCallText.turnMergeWaitMs("我想打开那个") >= 1_400L)
        assertTrue(VoiceCallText.turnMergeWaitMs("先打开抖音然后") >= 1_400L)
        assertTrue(VoiceCallText.turnMergeWaitMs("打开") >= 1_400L)
        // Complete long sentence: moderate wait, not the old fixed 900+2000.
        assertTrue(VoiceCallText.turnMergeWaitMs("帮我查一下最近微波辐射对心脏的影响") in 300L..900L)
    }

    @Test fun quickNodePicksRealControlNotTitleOrNeighbour() {
        fun el(desc: String?, x: Int, y: Int, text: String? = null) = UiElement(
            "Button", text, desc, null, x, y, width = 180, height = 180,
            flags = listOf("click"))
        val els = listOf(
            el(null, 500, 2000, text = "这条视频的评论区吵翻了"), // title containing 评论
            el("收藏1563，按钮", 1326, 2408),
            el("评论142，按钮", 1326, 2120),
            el("分享2327，按钮", 1326, 2664),
            el("搜索", 1341, 250),
            el(null, 1007, 3108, text = "消息"),
            el(null, 143, 3108, text = "首页"),
            el(null, 1295, 3108, text = "我"),
        )
        val w = 1440; val h = 3200
        assertEquals(2, VoiceCallText.quickNodeIndex(els, VoiceCallText.Quick.COMMENTS, "", w, h))
        assertEquals(1, VoiceCallText.quickNodeIndex(els, VoiceCallText.Quick.FAVORITE, "", w, h))
        assertEquals(3, VoiceCallText.quickNodeIndex(els, VoiceCallText.Quick.SHARE, "", w, h))
        assertEquals(4, VoiceCallText.quickNodeIndex(els, VoiceCallText.Quick.SEARCH, "", w, h))
        assertEquals(5, VoiceCallText.quickNodeIndex(els, VoiceCallText.Quick.REPLY, "", w, h))
        assertEquals(6, VoiceCallText.quickNodeIndex(els, VoiceCallText.Quick.TAB, "首页", w, h))
        assertEquals(7, VoiceCallText.quickNodeIndex(els, VoiceCallText.Quick.TAB, "我", w, h))
        // No follow control on this page: null, never a guessed coordinate.
        assertEquals(null, VoiceCallText.quickNodeIndex(els, VoiceCallText.Quick.FOLLOW, "", w, h))
    }

    @Test fun verbTargetNaturalPhrasings() {
        fun q(t: String) = VoiceCallText.quickCommand(t)?.kind
        fun seq(t: String) = VoiceCallText.quickSequence(t)
        // Previously model-bound natural phrasings now hit locally.
        assertEquals(VoiceCallText.Quick.REPLY, q("打开消息"))
        assertEquals(VoiceCallText.Quick.BACK, q("回上一页"))
        assertEquals(VoiceCallText.Quick.BACK, q("上一页"))
        assertEquals(VoiceCallText.Quick.BACK, q("回到上一级"))
        assertEquals(VoiceCallText.Quick.BACK, q("退回去"))
        assertEquals(VoiceCallText.Quick.MAIN_PAGE, q("回到主页"))
        assertEquals(VoiceCallText.Quick.MAIN_PAGE, q("回到第一页"))
        assertEquals(VoiceCallText.Quick.MAIN_PAGE, q("第一页"))
        assertEquals(VoiceCallText.Quick.MAIN_PAGE, q("回主页"))
        assertEquals(VoiceCallText.Quick.HOME, q("回桌面"))
        assertEquals(VoiceCallText.Quick.FAVORITE, q("点一下收藏"))
        assertEquals(VoiceCallText.Quick.FAVORITE, q("把这个收藏了"))
        assertEquals(VoiceCallText.Quick.SHARE, q("点一下分享"))
        assertEquals(VoiceCallText.Quick.COMMENTS, q("看看评论"))
        assertEquals(VoiceCallText.Quick.CLOSE_COMMENTS, q("退出评论"))
        assertEquals(VoiceCallText.Quick.VOLUME_UP, q("音量大点"))
        assertEquals(VoiceCallText.Quick.VOLUME_DOWN, q("声音小点"))
        assertEquals(VoiceCallText.Quick.TAB, q("个人中心"))
        assertEquals("我", VoiceCallText.quickCommand("打开个人中心")?.appName)
        // 打开抖音消息页 runs both steps.
        val two = seq("打开抖音消息页")!!
        assertEquals(2, two.size)
        assertEquals(VoiceCallText.Quick.OPEN_APP, two[0].kind)
        assertEquals(VoiceCallText.Quick.REPLY, two[1].kind)
        // Adjacent verb+target inside a longer glued sentence.
        assertEquals(VoiceCallText.Quick.REPLY,
            seq("这个视频太好笑了打开消息看看")!!.last().kind)
        assertEquals(VoiceCallText.Quick.FAVORITE,
            seq("嗯那个点一下收藏吧")!!.last().kind)
        // Scattered words never assemble; questions stay with the model.
        assertEquals(null, seq("我想看评论里大家怎么说"))
        assertEquals(null, q("这个视频的评论区吵翻了"))
        // Negation only blocks initial/pre-verb, not stray 别.
        assertEquals(null, q("别打开抖音"))
        assertEquals(null, q("不要下滑"))
        assertEquals(null, seq("这个别收藏"))
    }

    @Test fun partialDestructiveWaitsForFinal() {
        val t = VoiceCallText
        assertTrue(t.needsFinalConfirmation(t.Quick.HANGUP))
        assertTrue(t.needsFinalConfirmation(t.Quick.CLOSE_APP))
        assertTrue(t.needsFinalConfirmation(t.Quick.HOME))
        assertTrue(t.needsFinalConfirmation(t.Quick.BACK))
        assertFalse(t.needsFinalConfirmation(t.Quick.SWIPE_NEXT))
        assertFalse(t.needsFinalConfirmation(t.Quick.COMMENTS))
        assertFalse(t.needsFinalConfirmation(t.Quick.FAVORITE))
        assertFalse(t.needsFinalConfirmation(t.Quick.OPEN_APP))
    }

    @Test fun ambientLongSentenceFilterNarrow() {
        val t = VoiceCallText
        // Long video line, no verb/question marker: ambient.
        assertTrue(t.isAmbientLongSentence("那一年他站在山顶上望着远方的云海心里想着故乡的模样久久不能平静"))
        // Short speech never dropped, incl. greetings.
        assertFalse(t.isAmbientLongSentence("你好"))
        assertFalse(t.isAmbientLongSentence("这个视频真好看啊"))
        // Any request verb / question structure passes.
        assertFalse(t.isAmbientLongSentence("帮我查一下最近微波辐射对心脏影响的文献有哪些"))
        assertFalse(t.isAmbientLongSentence("你觉得这个视频里讲的那个方法到底靠不靠谱呢"))
        assertFalse(t.isAmbientLongSentence("我想把刚才那个视频收藏起来等会儿再慢慢看一遍"))
    }
}
