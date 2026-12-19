package io.github.jackwener.dsh.feature.voice

/**
 * Pure text rules for the voice call (Skydive-style hands-free control):
 * stop words, speech cleanup, sentence splitting, echo detection and the
 * never-speak-secrets guard. Kept Android-free so unit tests cover them.
 */
object VoiceCallText {
    /** Utterances that mean "stop everything now" (checked after normalising). */
    private val STOP_WORDS = listOf(
        "停", "停下", "停一下", "停止", "等一下", "等等", "别说了", "别动了", "别动",
        "不要了", "取消", "打住", "住手", "stop", "wait", "cancel",
        "不用了", "不用啦", "算了", "算啦", "算了吧", "别弄了", "别找了", "别关了",
        "不用关了", "不要关", "别关", "先别", "不用管了", "回去不用了", "不用了不用了",
        "停停停", "别做了", "不做了", "先停一下", "取消吧",
    )

    /** Lowercase, drop punctuation/space so "停！" and "等 一下" still match. */
    fun normalize(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }

    /**
     * True when the whole utterance is a stop command. A longer sentence that
     * merely contains 停 (e.g. "停在设置页面") is an instruction, not a stop:
     * only a short utterance (<= 6 normalised chars) starting with a stop word
     * counts, plus exact matches of any length in the list.
     */
    fun isStopCommand(text: String): Boolean {
        val n = normalize(text)
        if (n.isEmpty()) return false
        if (n in STOP_WORDS) return true
        // "回去不用了" / "算了别关了": a cancel phrase anywhere in a short
        // utterance cancels the running task, even after a direction word.
        if (n.length <= 10 && listOf("不用了", "不用啦", "算了", "算啦", "别弄了", "别找了",
                "不用关了", "别关了", "不用管了").any { it in n }) return true
        return n.length <= 6 && STOP_WORDS.any { n.startsWith(it) }
    }

    /** Passwords / verification codes must never be dictated into a session. */
    fun looksSensitive(text: String): Boolean {
        val hasSecretWord = listOf("密码", "验证码", "口令", "password").any { text.contains(it, ignoreCase = true) }
        val hasDigits = text.count { it.isDigit() } >= 4
        return hasSecretWord && hasDigits
    }

    /** Strip markdown/code/URLs so TTS reads prose, not symbols. Paragraph and
     * list boundaries become sentence boundaries instead of one run-on line. */
    /** Emoji / emoticons are for the screen; TTS must never read them out. */
    fun stripEmoji(text: String): String = text
        .replace(Regex("[\\uD83C-\\uDBFF][\\uDC00-\\uDFFF]"), "")
        .replace(Regex("[\\u2600-\\u27BF\\u2B00-\\u2BFF\\uFE0F\\u200D\\u20E3]"), "")
        .replace(Regex("(?<![A-Za-z0-9])(?:[:;=8xX][-~^']?[)\\](\\[dDpP/\\\\|]|<3|\\^[_\\-.]\\^|\\(\\^[^)]*\\^\\)|T_T|QAQ|orz)(?![A-Za-z0-9])"), " ")
        .replace(Regex("\\s+"), " ")

    fun cleanForSpeech(md: String): String {
        var s = stripEmoji(md)
        s = s.replace(Regex("```[\\s\\S]*?```"), "。代码在屏幕上。")
        s = s.replace(Regex("!\\[[^]]*]\\([^)]*\\)"), " ")
        s = s.replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
        s = s.replace(Regex("`([^`]*)`"), "$1")
        s = s.replace(Regex("https?://\\S+"), "链接")
        // Table separator rows carry no speech; cells are clauses.
        s = s.replace(Regex("(?m)^\\s*\\|[\\s:|-]+\\|\\s*$"), "")
        s = s.replace("|", "，")
        s = s.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*(.+?)\\s*$"), "$1。")
        s = s.replace(Regex("(?m)^\\s*>\\s?"), "")
        // A list item is its own breath; a wrapped paragraph line is not.
        s = s.replace(Regex("\\n(?=\\s*(?:[-*+]|\\d+[.、)])\\s)"), "。")
        s = s.replace(Regex("(?m)^\\s*(?:[-*+]|\\d+[.、)])\\s+"), "")
        s = s.replace(Regex("\\n{2,}"), "。")
        s = s.replace("\n", " ")
        // Parenthetical asides are for reading, never spoken.
        repeat(3) { s = s.replace(Regex("[（(\\[【][^（()）\\[\\]【】]*[）)\\]】]"), "") }
        s = s.replace(Regex("[*_~#]"), "")
        s = s.replace(Regex("\\s+"), " ")
        s = s.replace(Regex("([。！？!?；;])\\1+"), "$1")
        s = s.replace(Regex("。([，。！？!?；;])"), "$1")
        s = s.trim().trimStart('。', '，', ' ')
        // Never read the same sentence or clause twice in one reply.
        val seen = mutableSetOf<String>()
        return sentences(s).filter { seen.add(normalize(it)) }
            .joinToString("") { sentence ->
                val seenClause = mutableSetOf<String>()
                sentence.split(Regex("(?<=[，、；;])")).filter { clause ->
                    val key = normalize(clause); key.isEmpty() || seenClause.add(key)
                }.joinToString("")
            }.replace(Regex("([，。！？!?；;])\\1+"), "$1")
    }

    /**
     * Split cleaned prose into speakable sentences (keeps the punctuation).
     * Decimals and dotted names are not sentence ends; closing quotes and
     * brackets stay with the sentence they close.
     */
    fun sentences(text: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var i = 0
        fun flush() {
            val part = cur.toString().trim()
            if (part.any { it.isLetterOrDigit() }) out += part
            cur.clear()
        }
        while (i < text.length) {
            val ch = text[i]
            if (ch == '\n') { flush(); i++; continue }
            cur.append(ch)
            val dotted = ch == '.' && i > 0 && i + 1 < text.length &&
                (text[i - 1].isDigit() && text[i + 1].isDigit() || text[i + 1].isLetter())
            if (!dotted && ch in "。！？!?；;.…") {
                // Swallow repeated terminal marks and closers into this sentence.
                while (i + 1 < text.length && text[i + 1] in "。！？!?；;.…”’」』）)】》") {
                    i++; cur.append(text[i])
                }
                flush()
            }
            i++
        }
        flush()
        return out
    }

    /**
     * Echo check while TTS is speaking: the recogniser hearing our own voice
     * produces text that overlaps the sentence being read. Overlap of the
     * normalised heard text inside the spoken text (or vice versa, or a high
     * shared-character ratio) counts as echo, not barge-in.
     */
    private val ECHO_CONTROL_WORDS = setOf(
        "评论", "下滑", "上滑", "点赞", "收藏", "关注", "分享", "搜索", "消息", "返回", "关闭", "打开")

    fun isEcho(heard: String, speaking: String): Boolean {
        val h = normalize(heard); val s = normalize(speaking)
        if (h.isEmpty() || s.isEmpty()) return false
        // Two-char control words inside our own narration （进评论区 -> 评论）
        // are echo, not commands -- the filmed self-trigger. A user command
        // whose word is not in the narration still passes; stop words are
        // exempted by the caller.
        if (h.length <= 2) return h == s || (h in ECHO_CONTROL_WORDS && s.contains(h))
        if (s.contains(h) || h.contains(s)) return true
        val shared = h.count { it in s }
        if (shared.toFloat() / h.length >= 0.8f) return true
        // Misheard own voice keeps most characters in order
        // （已打开正在进评论区 -> 已经打开进评论区）: LCS ratio catches it
        // where substring/shared-char checks miss, while a fresh command
        // （打开抖音评论区 vs 正在打开抖音， LCS 4/7) stays below the bar.
        if (h.length >= 4 && lcs(h, s).toFloat() / h.length >= 0.62f) return true
        return false
    }

    /** Longest common subsequence length (echo check; inputs are short). */
    private fun lcs(a: String, b: String): Int {
        var prev = IntArray(b.length + 1)
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            for (j in 1..b.length) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1
                    else maxOf(prev[j], cur[j - 1])
            }
            prev = cur
        }
        return prev[b.length]
    }

    // ---- Call phase state machine (anti-flap) ----
    //
    // The phase line used to be derived raw from speaking/running flags,
    // which toggle per TTS chunk and per echo-triggered turn: 朗读中 /
    // 通话中 / 思考中 / 已停止 jumped several times a second on device.
    // One phase at a time, held for a minimum dwell; only 需要授权 and
    // 准备中 preempt instantly. A candidate must also be seen on two
    // consecutive ticks, so a one-tick flag blip never reaches the screen.

    enum class CallPhase { PREPARING, NEEDS_AUTH, SPEAKING, THINKING, USER_SPEAKING, LISTENING }

    fun phaseCandidate(preparing: Boolean, needsAuth: Boolean,
                       speaking: Boolean, running: Boolean,
                       userSpeaking: Boolean = false): CallPhase = when {
        needsAuth -> CallPhase.NEEDS_AUTH
        preparing -> CallPhase.PREPARING
        userSpeaking && !speaking -> CallPhase.USER_SPEAKING
        speaking -> CallPhase.SPEAKING
        running -> CallPhase.THINKING
        else -> CallPhase.LISTENING
    }

    /** Next displayed phase. [candidateTicks]: consecutive ticks the candidate has held. */
    fun stablePhase(current: CallPhase, candidate: CallPhase,
                    currentSinceMs: Long, nowMs: Long, candidateTicks: Int): CallPhase {
        if (candidate == current) return current
        if (candidate == CallPhase.NEEDS_AUTH || candidate == CallPhase.PREPARING) return candidate
        if (current == CallPhase.NEEDS_AUTH || current == CallPhase.PREPARING) return candidate
        if (candidateTicks < 2) return current
        if (nowMs - currentSinceMs < PHASE_DWELL_MS) return current
        return candidate
    }

    const val PHASE_DWELL_MS = 900L

    // ---- Skydive-style spoken replies: short, spoken, never a read-aloud essay ----

    /** Chatty openers that add nothing when spoken; the reply should start with the point. */
    private val FILLER_OPENERS = listOf(
        "好的，", "好的。", "好的！", "好，", "好。", "当然，", "当然。", "当然可以，", "当然可以。",
        "没问题，", "没问题。", "没问题！", "可以的，", "可以的。", "嗯，", "行，", "行。",
        "我来帮你", "让我来", "接下来，", "首先，", "其次，", "最后，", "总的来说，",
        "综上所述，", "总之，", "简单来说，", "也就是说，",
    )

    /** Sentences that only announce the text below them; on screen, not in speech. */
    private val META_LEADS = listOf(
        "以下是", "下面是", "具体如下", "具体情况如下", "详情如下", "内容如下",
    )

    /** Formal written phrasing -> how a person next to you would say it. */
    private fun colloquial(sentence: String): String {
        var s = sentence.trim()
        var changed = true
        while (changed) {
            changed = false
            for (f in FILLER_OPENERS) if (s.startsWith(f)) {
                s = s.removePrefix(f).trimStart(); changed = true; break
            }
        }
        s = s.replace(Regex("^(?:根据|按照)(?:您|你)的要求[，,]?"), "")
            .replace(Regex("^(?:需要注意的是|值得一提的是|需要说明的是)[，,]?"), "")
            .replace("我已经为您", "已经").replace("已经为您", "已经")
            .replace("已为您", "已经").replace("我来为您", "").replace("为您", "")
            .replace("给您", "给你").replace("请您", "请你").replace("您", "你")
            .replace("已成功完成", "弄好了").replace("已经成功完成", "弄好了")
            .replace("操作已完成", "弄好了").replace("已经完成", "完成了")
            .replace("已完成", "完成了").replace("正在为你", "正在")
            .replace("请稍等片刻", "稍等一下").replace("请稍候", "稍等一下")
            .replace("请稍等", "稍等一下")
            .replace(Regex("你(?:可以)?随时告诉我是否需要切换(.+?)[。]?$"), "要切$1吗？")
            .replace(Regex("你(?:可以)?随时告诉我是否需要"), "要不要")
            .replace(Regex("是否需要(.+?)[。]?$"), "要不要$1？")
            .replace(Regex("是否需要"), "要不要").replace("是否", "是不是")
            .replace("请告诉我", "跟我说").replace("随时告诉我", "跟我说")
            .replace("如需", "需要的话").replace("无法", "没法")
            .replace("请检查", "你看一下").replace("建议你", "你可以")
            .replace("很高兴为你服务，", "").replace("很高兴为你服务。", "")
            .replace("有什么我可以帮你的尽管理说", "要弄啥直接说")
            .replace("有什么需要我帮忙的吗", "要弄啥直接说")
            .replace("有什么需要我帮忙的", "要弄啥直接说")
            .replace("一个运行在", "运行在")
            .replace("还有什么可以帮你的吗", "还要弄别的吗")
            .replace("还有什么需要帮助的吗", "还要弄别的吗")
            .replace(Regex("^第[一二三四五六七八九十\\d]+[，,、]\\s*"), "")
            .replace(Regex("\\s+"), " ").trim()
        return s
    }

    /** One spoken batch plus what was left for "继续/展开" to resume. */
    data class SpokenPlan(val spoken: String, val remaining: List<String>)

    /** Utterances that mean "keep reading what you skipped", not a new instruction. */
    private val CONTINUE_WORDS = setOf(
        "继续", "继续说", "接着说", "往下说", "展开", "展开讲", "详细讲", "详细说说",
        "念全文", "继续念", "读全文", "说下去", "然后呢",
    )
    fun isContinueCommand(text: String): Boolean = normalize(text) in CONTINUE_WORDS
    /** "念全文/详细讲" reads everything left; plain "继续" reads the next batch. */
    fun wantsFullRead(text: String): Boolean =
        normalize(text) in setOf("念全文", "读全文", "详细讲", "详细说说", "展开讲")

    private val RISK_WORDS = listOf("出错", "失败", "风险", "需要确认", "请确认", "删除", "支付", "金额", "警告", "注意")

    /**
     * What the call actually says for one assistant message, layered by
     * content instead of a hard two-sentence/90-char cut (which itself
     * sounded robotic): short answers are read whole; lists report the
     * total plus the first items; long reports lead with the conclusion
     * and structure, details stay on screen; errors/risks/approvals are
     * never summarised away. Whatever is skipped stays resumable via
     * [SpokenPlan.remaining] ("继续" reads the next batch).
     */

    /** List items of a markdown reply, cleaned for speech. */
    private fun listItems(md: String): List<String> = md.lines().mapNotNull { line ->
        Regex("^\\s*(?:[-*+]|\\d+[.、)])\\s+(.+)$").find(line)?.groupValues?.get(1)
    }.map { colloquial(cleanForSpeech(it)).trimEnd('。') }
        .filter { it.any { c -> c.isLetterOrDigit() } }

    /**
     * A list summarised by what it IS, not one fixed "first three" rule:
     * rankings/hot lists speak the top three titles; choices and short
     * checklists speak every item (the user has to pick / tick them);
     * step lists speak the count plus first and last step; anything else
     * speaks its key points. Never just the first item. Returns spoken
     * text to remaining items, or null when there is no real list.
     */
    private fun listSummary(md: String, items: List<String>): Pair<String, List<String>>? {
        if (items.size < 3) return null
        // Identity/location/purpose labelled bullets read as one summary
        // paragraph, never item by item.
        if (items.all { Regex("^(身份|位置|用途|功能|介绍)[：:]").containsMatchIn(it) }) {
            val joined = items.joinToString("，") { it.replace(Regex("^(身份|位置|用途|功能|介绍)[：:]\\s*"), "") }
            return (joined.trimEnd('。') + "。") to emptyList()
        }
        fun title(item: String): String {
            var t = item.substringBefore(" —").substringBefore("—").substringBefore(" - ")
            t = t.replace(Regex("[（(](?:[a-zA-Z0-9_./-]{4,})[）)]"), "").trim().trimEnd('，', '、', '：', ':')
            return if (t.length > 60) t.take(60).trimEnd('，', '、') else t
        }
        val ranking = listOf("热榜", "热搜", "榜单", "排行榜", "排名", "热度").any { md.contains(it) }
        val choice = listOf("选哪个", "选一个", "哪个好", "选项", "方案").any { md.contains(it) }
        val steps = listOf("步骤", "流程", "操作如下").any { md.contains(it) }
        return when {
            ranking -> {
                val label = when {
                    md.contains("热榜") -> "今日热榜前三条是"
                    md.contains("热搜") -> "热搜前三条是"
                    else -> "榜单前三条是"
                }
                "$label：" + items.take(3).joinToString("、") { title(it) } + "。" to
                    items.drop(3).map { "${title(it)}。" }
            }
            choice && items.size <= 6 ->
                "一共${chineseNumber(items.size.toLong())}个选项：" +
                    items.joinToString("；") { title(it) } + "。你选哪个？" to emptyList()
            items.sumOf { title(it).length } <= 90 ->
                "一共${chineseNumber(items.size.toLong())}项：" +
                    items.joinToString("、") { title(it) } + "。" to emptyList()
            steps ->
                "一共${chineseNumber(items.size.toLong())}步。第一步，${title(items.first())}。" +
                    "最后一步，${title(items.last())}。要我接着说吗？" to
                    items.drop(1).dropLast(1).map { "$it。" }
            else -> {
                val shown = items.take(4).map { title(it) }
                ("主要包括：" + shown.joinToString("；") + "。" +
                    if (items.size > shown.size) "要我接着说吗？" else "") to
                    items.drop(shown.size).map { "$it。" }
            }
        }
    }

    fun spokenPlan(md: String, detailScale: Float = 1f): SpokenPlan {
        // Dual channel: model writes a short oral lead paragraph, blank line,
        // then the full screen version. Speak the oral lead (it was written
        // for the ear), keep the rest resumable. Risky lines in the body are
        // never left unspoken.
        val paras = md.trim().split(Regex("""\n\s*\n"""), limit = 2)
        if (paras.size == 2) {
            val oralClean = cleanForSpeech(paras[0])
            val oralCap = (230 * detailScale).toInt().coerceIn(150, 340)
            if (oralClean.length in 4..oralCap && !paras[0].contains("```") && META_LEADS.none { oralClean.startsWith(it) }) {
                val oralParts = sentences(oralClean).map { colloquial(it) }
                    .filter { it.any { c -> c.isLetterOrDigit() } }
                val bodyParts = sentences(cleanForSpeech(paras[1])).map { colloquial(it) }
                    .filter { it.any { c -> c.isLetterOrDigit() } }
                if (oralParts.isNotEmpty() && bodyParts.isNotEmpty()) {
                    // A list answer whose oral lead names only the first item
                    // (hot list read as one title) gets a by-content list
                    // summary instead: rankings top three, choices/short
                    // lists whole, steps first+last, else key points.
                    val bodyItems = listItems(paras[1])
                    val mentioned = bodyItems.count { item ->
                        val key = item.substringBefore(" —").take(8)
                        key.length >= 4 && oralClean.contains(key)
                    }
                    val summary = if (mentioned < 2) listSummary(paras[1], bodyItems) else null
                    if (summary != null) {
                        val riskLine = bodyParts.firstOrNull { part -> RISK_WORDS.any { part.contains(it) } }
                        var spoken = summary.first
                        if (riskLine != null && riskLine !in spoken) spoken += riskLine
                        return SpokenPlan(numbersForSpeech(spoken), summary.second)
                    }
                    // Oral lead too thin (model wrote only a name/title for a
                    // substantive answer): top it up with the body's key
                    // sentences so the spoken version is a real 3-5 sentence
                    // summary, not "峰哥通常是指峰哥亡命天涯" and done.
                    // Simple operations (short body) stay one sentence.
                    val topped = oralParts.toMutableList()
                    val bodyLen = bodyParts.sumOf { it.length }
                    if (bodyLen > 120 && (topped.size < 3 || topped.sumOf { it.length } < 60)) {
                        for (part in bodyParts) {
                            if (topped.size >= 4 || topped.sumOf { it.length } >= 130) break
                            if (part in topped || part.length > 90) continue
                            if (META_LEADS.any { part.startsWith(it) }) continue
                            if (part.contains("http") || part.startsWith("来源")) continue
                            topped += part
                        }
                    }
                    val riskLine = bodyParts.firstOrNull { part -> RISK_WORDS.any { part.contains(it) } }
                    val spokenParts = (topped + listOfNotNull(riskLine?.takeIf { it !in topped })).take(5)
                    var spoken = spokenParts.joinToString("")
                    if (!spoken.endsWith("。") && !spoken.endsWith("！") && !spoken.endsWith("？")) spoken += "。"
                    // Single spoken version: nothing held back as a screen part.
                    return SpokenPlan(numbersForSpeech(spoken), emptyList())
                }
            }
        }
        val items = listItems(md)
        var clean = cleanForSpeech(md)
        if (clean.isBlank()) return SpokenPlan("", emptyList())
        // Paired surrogates only: the unpaired class also matched fullwidth
        // commas, which silently ate every breath pause in the reply.
        clean = clean.replace(Regex("[\\uD83C-\\uDBFF][\\uDC00-\\uDFFF]|[\\u2600-\\u27BF\\uFE0F]"), "")
            .replace("→", "到").replace("~", "到")
            .replace(Regex("[（(](?:[a-zA-Z0-9_./-]{4,})[）)]"), "")
            .replace(Regex("\\s+"), " ").trim()
        val parts = sentences(clean)
            .filterNot { part -> META_LEADS.any { part.startsWith(it) } }
            .map { colloquial(it) }
            .filter { it.any { c -> c.isLetterOrDigit() } }
            .filterNot { it.contains("希望这能帮到你") || it.contains("希望对你有帮助") }
        if (parts.isEmpty()) return SpokenPlan("", emptyList())
        val risky = RISK_WORDS.any { clean.contains(it) }
        if (items.size >= 3 && !risky) {
            val summary = listSummary(md, items)
            if (summary != null) {
                val head = parts.firstOrNull { p -> items.none { p.startsWith(it.take(8)) } }
                val spoken = (if (head != null && head.length <= 40 &&
                    listOf("热榜", "热搜", "榜单").none { summary.first.contains(it) }) head else "") + summary.first
                return SpokenPlan(numbersForSpeech(spoken), summary.second)
            }
        }
        // Budget by type: risky content is read nearly whole; a medium
        // answer gets ~30 s; a long report gets conclusion + key points.
        val budget = when {
            risky -> 240
            clean.length <= 110 -> Int.MAX_VALUE
            clean.length <= 260 -> (210 * detailScale).toInt().coerceIn(140, 320)
            else -> (200 * detailScale).toInt().coerceIn(130, 300)
        }
        val kept = mutableListOf<String>()
        var used = 0
        val operationReply = parts.firstOrNull()?.let {
            listOf("已打开", "已关闭", "已下滑", "已上滑", "已点赞", "打开了", "弄好了", "完成了", "续上了")
                .any { p -> it.startsWith(p) }
        } == true
        val sentenceCap = when {
            risky -> 5
            operationReply -> 1
            clean.length <= 110 -> 2
            clean.length <= 260 -> 3
            else -> 5
        }
        for (part in parts) {
            if (kept.size >= sentenceCap) break
            if (kept.isNotEmpty() && used + part.length > budget) break
            kept += part; used += part.length
        }
        // A closing question is the turn hand-back; keep it even past budget.
        val last = parts.last()
        if (!operationReply && (last.endsWith("？") || last.endsWith("?")) && last !in kept && last.length <= 40) kept += last
        val remaining = parts.filter { it !in kept }
        var spoken = kept.joinToString("")
        if (!spoken.endsWith("。") && !spoken.endsWith("！") && !spoken.endsWith("？") &&
            !spoken.endsWith("!") && !spoken.endsWith("?")) spoken += "。"
        if (remaining.isNotEmpty() && !spoken.endsWith("？") && !spoken.endsWith("?")) {
            spoken += "要我接着说吗？"
        }
        return SpokenPlan(numbersForSpeech(spoken), remaining)
    }

    fun spokenReply(md: String): String = spokenPlan(md).spoken

    /** Adaptive detail: barge-in shortens, 继续 lengthens, bounded. */
    fun adaptDetail(scale: Float, signal: Int): Float =
        (scale + signal * 0.12f).coerceIn(0.85f, 1.5f)

    /** Next resumable batch for "继续" (or everything for "念全文"). */
    fun continuationBatch(remaining: List<String>, full: Boolean): SpokenPlan {
        if (remaining.isEmpty()) return SpokenPlan("", emptyList())
        if (full) return SpokenPlan(numbersForSpeech(remaining.joinToString("")), emptyList())
        val kept = mutableListOf<String>(); var used = 0
        for (part in remaining) {
            if (kept.isNotEmpty() && (used + part.length > 150 || kept.size >= 3)) break
            kept += part; used += part.length
        }
        val rest = remaining.drop(kept.size)
        var spoken = kept.joinToString("")
        if (rest.isNotEmpty() && !spoken.endsWith("？")) spoken += "要我接着说吗？"
        return SpokenPlan(numbersForSpeech(spoken), rest)
    }

    /** Fillers / ASR hallucinations that must never become a command. */
    private val NOISE = setOf(
        "嗯", "啊", "哦", "呃", "唔", "嗯嗯", "啊啊", "谢谢观看", "请订阅", "字幕", "拜拜",
        "the", "you", "thankyou", "thanksforwatching",
    )

    /** True for filler-only or hallucinated utterances (ambient noise, TV, a cough). */
    fun isNoiseUtterance(text: String): Boolean {
        val n = normalize(text)
        if (n.isEmpty()) return true
        if (n in NOISE) return true
        // One repeated syllable ("嗯嗯嗯嗯") is not an instruction.
        return n.length >= 3 && n.all { it == n[0] }
    }

    /**
     * True when a partial heard over the TTS is the user barging in, so speech stops at
     * once instead of after the endpoint silence. Two real characters that are not our
     * own echo and not filler; stop words are handled separately and fire even shorter.
     */
    fun isBargeInPartial(partial: String, speakingTexts: List<String>): Boolean {
        val n = normalize(partial)
        // Backchannels （嗯/对/好的/知道了） never cut the reply off.
        if (n in setOf("嗯", "对", "对对", "好", "好的", "知道了", "行", "可以", "哦")) return false
        if (n.length < 2 || isNoiseUtterance(partial)) return false
        if (speakingTexts.any { isEcho(partial, it) }) return false
        // Side conversation over the reply must not cut it off: only speech
        // that already reads as addressed to DSH (command/query opening,
        // explicit address, stop) barges in. The full gate re-judges the
        // finished utterance, so a false start here only costs the tail of
        // one read-out, never a wrong execution.
        return isAddressedOpening(n)
    }

    /** Echo against everything queued to be read, not just the sentence playing now. */
    fun isEchoOfAny(heard: String, speakingTexts: List<String>): Boolean =
        speakingTexts.any { isEcho(heard, it) }


    // ---- System-voice tuning: pick the least robotic installed voice and
    // shape rate/pitch/pauses per chunk instead of one flat read-out ----

    data class SpeechProsody(val rate: Float, val pitch: Float, val pauseAfterMs: Long)

    /**
     * Score an installed Chinese voice. Offline wins unless a network voice
     * is far better: network voices compress, jitter and can stall mid-call,
     * which reads as static. Not-installed voices are effectively excluded.
     */
    fun voiceScore(
        name: String,
        languageTag: String,
        quality: Int,
        latency: Int,
        networkRequired: Boolean,
        notInstalled: Boolean,
    ): Int {
        var score = quality * 10
        val tag = languageTag.lowercase()
        if (tag == "zh-cn" || tag.startsWith("zh-cn-")) score += 500
        else if (tag.startsWith("zh")) score += 200
        val lowerName = name.lowercase()
        if (listOf("neural", "natural", "premium", "high", "enhanced").any { it in lowerName }) score += 300
        if (networkRequired) score -= 1200
        if (notInstalled) score -= 10_000
        score -= (latency / 10).coerceIn(0, 100)
        return score
    }


    // ---- Number reading: deterministic text normalisation before TTS ----
    // System TTS guesses digits badly (7.0级, 2026-12-19), so numbers are
    // rewritten as the words a person would say, structure first.

    private val DIGITS = "零一二三四五六七八九"
    private fun digitByDigit(n: String): String = n.map { DIGITS[it - '0'] }.joinToString("")

    /** Chinese numeral for a non-negative integer (十/百/千/万/亿), e.g. 101 -> 一百零一. */
    fun chineseNumber(value: Long): String {
        if (value == 0L) return "零"
        if (value < 0) return "负" + chineseNumber(-value)
        fun section(sec: Int): String {
            val small = listOf("", "十", "百", "千")
            var out = ""; var zero = false
            for (i in 3 downTo 0) {
                val d = sec / intArrayOf(1, 10, 100, 1000)[i] % 10
                if (d == 0) { zero = true; continue }
                if (zero && out.isNotEmpty()) out += "零"
                zero = false
                // 一十 reads as 十 at the head of a section (十一点, not 一十一点).
                if (!(d == 1 && i == 1 && out.isEmpty())) out += DIGITS[d]
                out += small[i]
            }
            return out
        }
        val units = listOf(100_000_000L to "亿", 10_000L to "万", 1L to "")
        var out = ""
        for ((div, unit) in units) {
            val sec = ((value / div) % 10000).toInt()
            if (sec == 0) continue
            if (out.isNotEmpty() && sec < 1000) out += "零"
            out += section(sec) + unit
        }
        return out
    }

    private fun decimalWords(intPart: String, fracPart: String): String =
        (intPart.toLongOrNull()?.let { chineseNumber(it) } ?: digitByDigit(intPart)) +
            "点" + digitByDigit(fracPart)

    /** Rewrite digits as spoken Chinese: dates, times, decimals, percents, quantities. */
    fun numbersForSpeech(text: String): String {
        // Version-like dotted sequences (v0.3.11) are spelled by the engine,
        // not read as numbers; park them behind placeholders meanwhile.
        val parked = mutableListOf<String>()
        var s = Regex("\\d+(?:\\.\\d+){2,}").replace(text) { m ->
            parked += m.value; "\uE000${'a' + parked.lastIndex}\uE001"
        }
        // Date first, or 2026-12-19 becomes 二千零二十六减十二减十九.
        s = Regex("(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})").replace(s) { m ->
            digitByDigit(m.groupValues[1]) + "年" + chineseNumber(m.groupValues[2].toLong()) +
                "月" + chineseNumber(m.groupValues[3].toLong()) + "日"
        }
        s = Regex("(\\d{1,2})月(\\d{1,2})日").replace(s) { m ->
            chineseNumber(m.groupValues[1].toLong()) + "月" + chineseNumber(m.groupValues[2].toLong()) + "日"
        }
        // Time: 14:30 -> 十四点三十分, 14:05 -> 十四点零五分, 14:00 -> 十四点整.
        s = Regex("(?<!\\d)(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?!\\d)").replace(s) { m ->
            if (m.groupValues[1].toInt() > 23 || m.groupValues[2].toInt() > 59)
                return@replace chineseNumber(m.groupValues[1].toLong()) + "比" +
                    chineseNumber(m.groupValues[2].toLong())
            val h = chineseNumber(m.groupValues[1].toLong()); val min = m.groupValues[2].toInt()
            val base = when {
                min == 0 -> h + "点整"
                min < 10 -> h + "点零" + DIGITS[min] + "分"
                else -> h + "点" + chineseNumber(min.toLong()) + "分"
            }
            if (m.groupValues[3].isEmpty()) base
            else base + chineseNumber(m.groupValues[3].toLong()) + "秒"
        }
        // Fraction: 1/2 -> 二分之一 (not 一，二). Dates already consumed above.
        s = Regex("(?<!\\d)(\\d{1,3})/(\\d{1,3})(?!\\d)").replace(s) { m ->
            chineseNumber(m.groupValues[2].toLong()) + "分之" + chineseNumber(m.groupValues[1].toLong())
        }
        // Negative quantity: -5度 -> 零下五度 handled by sign word, minus not dropped.
        s = Regex("(?<![\\d.])-(\\d+(?:\\.\\d+)?)").replace(s) { m -> "负" + m.groupValues[1] }
        // Percent before plain decimals: 82.5% -> 百分之八十二点五.
        s = Regex("(\\d+)(?:\\.(\\d+))?\\s*[%％]").replace(s) { m ->
            "百分之" + if (m.groupValues[2].isEmpty()) chineseNumber(m.groupValues[1].toLong())
            else decimalWords(m.groupValues[1], m.groupValues[2])
        }
        // Year reads digit by digit: 2026年 -> 二零二六年.
        s = Regex("(?<!\\d)(\\d{4})年").replace(s) { digitByDigit(it.groupValues[1]) + "年" }
        // Decimal, but not versions (v0.3.11 stays for the engine to spell).
        s = Regex("(?<![\\d.])(\\d+)\\.(\\d+)(?!\\.\\d)").replace(s) { m ->
            decimalWords(m.groupValues[1], m.groupValues[2])
        }
        // Ranges: 3-5 -> 三到五 (dates already consumed above).
        s = Regex("(\\d+)\\s*[-~～]\\s*(\\d+)").replace(s) { m ->
            chineseNumber(m.groupValues[1].toLong()) + "到" + chineseNumber(m.groupValues[2].toLong())
        }
        // Long digit strings (phone/order numbers) read digit by digit.
        s = Regex("\\d{7,}").replace(s) { digitByDigit(it.value) }
        // Plain quantities; 二 before a measure word is 两 (两个, 两天).
        s = Regex("\\d+").replace(s) { m ->
            val v = m.value.toLongOrNull() ?: return@replace digitByDigit(m.value)
            val next = s.getOrNull(m.range.last + 1)
            if (v == 2L && next != null && next in "个位次数首条张台部件种天年月日分秒倍人") "两"
            else chineseNumber(v)
        }
        parked.forEachIndexed { i, v -> s = s.replace("\uE000${'a' + i}\uE001", v) }
        return s
    }

    /** Text shaped for a TTS engine: symbols become words or pauses. */
    fun normalizeForSpeech(text: String): String {
        var s = numbersForSpeech(stripEmoji(text))
        // Professional names read as a person would: Tencent Hunyuan is
        // 腾讯混元, while DSH / AI stay as letters (below).
        s = s.replace(Regex("Tencent\\s+Hunyuan", RegexOption.IGNORE_CASE), "腾讯混元")
            .replace(Regex("\\bHunyuan\\b", RegexOption.IGNORE_CASE), "混元")
            .replace(Regex("\\bTencent\\b", RegexOption.IGNORE_CASE), "腾讯")
            .replace(Regex("\\bAndroid\\b", RegexOption.IGNORE_CASE), "安卓")
            .replace(Regex("\\bDeepSeek\\b", RegexOption.IGNORE_CASE), "深度求索")
            .replace("Wi-Fi", "WiFi", ignoreCase = true)
            // English gate: calls answer in Chinese. Unapproved English
            // words (model bursting into English) are dropped, not read;
            // DSH/AI/OK/WiFi/PPT/APP survive as letters below.
            .replace(Regex("(?<![A-Za-z])[A-Za-z]{3,}(?![A-Za-z])")) { m ->
                if (m.value.uppercase() in setOf("DSH", "WIFI", "PPT", "APP", "QQ")) m.value else ""
            }
            .replace("DSH", "D S H")
            .replace(Regex("(?<![A-Za-z])AI(?![A-Za-z])"), "A I")
            .replace(Regex("(?<![A-Za-z])OK(?![A-Za-z])", RegexOption.IGNORE_CASE), "O K")
            .replace("...", "。").replace("…", "。")
            .replace(Regex("[：:]"), "，")
            .replace(Regex("[（(\\[【][^（()）\\[\\]【】]*[）)\\]】]"), "")
            .replace(Regex("[（()）\\[\\]【】]"), "，")
            .replace(Regex("(?<!\\d)/(?!\\d)"), "，")
            .replace("+", "加").replace("=", "等于")
            .replace(Regex("([。！？!?；;，,])\\1+"), "$1")
            .replace(Regex("，([。！？!?；;])"), "$1")
            .replace(Regex("(?<=[\\u4e00-\\u9fff])(?=[A-Za-z0-9])"), " ")
            .replace(Regex("(?<=[A-Za-z0-9])(?=[\\u4e00-\\u9fff])"), " ")
            .replace(Regex("\\s+"), " ")
            .replace(" ，", "，").replace(" 。", "。")
            .trim().trim('，')
        return s
    }

    /** Words a breath can start on when a long clause has no punctuation to cut at. */
    private val BREATH_STARTERS = listOf(
        "然后", "但是", "不过", "所以", "因为", "如果", "已经", "正在", "现在",
        "可以", "需要", "还要", "接着", "另外", "同时", "而且", "于是", "结果",
        "其实", "比如", "特别是", "尤其是", "目前", "之后", "以前", "这样",
    )

    /** A breath must not end on a glue word or start on a measure word. */
    private val NO_BREAK_AFTER = "的了不没把被和与或在是就也都还更最很将让给对从向到为以于之而"
    private val NO_BREAK_BEFORE = "个级元年月日分秒倍次首条张台部件种位人"

    /**
     * Breath-sized chunks for streaming TTS: each chunk is one short phrase
     * (~24 chars), cut at clause punctuation first, then at a word a breath
     * can start on, so synthesis of the next chunk overlaps playback and no
     * chunk is a run-on the engine rushes through. Tiny fragments merge
     * into their neighbour instead of stuttering.
     */
    fun speechChunks(text: String): List<String> {
        val raw = mutableListOf<String>()
        for (sentence in sentences(normalizeForSpeech(text))) {
            var rest = sentence.trim()
            while (rest.length > CHUNK_MAX) {
                // A tail just over one breath splits near the middle instead
                // of leaving a three-character stutter at the end.
                val limit = if (rest.length <= CHUNK_MAX + 12) (rest.length + 1) / 2 + 4 else CHUNK_MAX
                val window = rest.take(limit + 1)
                var cut = window.lastIndexOfAny(charArrayOf('，', '、', '；', ';', ' '))
                if (cut < 10) {
                    // No clause mark in reach: cut before a breath-starter word
                    // nearest the middle, else hard-cut without splitting a
                    // number or an English word.
                    var best = -1
                    for (word in BREATH_STARTERS) {
                        var at = rest.indexOf(word, 10)
                        while (at in 10..limit) {
                            if (best < 0 || kotlin.math.abs(at - limit) < kotlin.math.abs(best - limit)) best = at
                            at = rest.indexOf(word, at + 1)
                        }
                    }
                    cut = if (best > 0) best - 1 else {
                        var hard = limit
                        while (hard > 12 && rest[hard - 1].isLetterOrDigit() && rest[hard].isLetterOrDigit() &&
                            (rest[hard - 1].code < 128 || rest[hard].code < 128)) hard--
                        hard - 1
                    }
                }
                // Never strand a glue word at the end of a breath or a
                // measure word at the start of the next (数字+单位, 的+名词).
                while (cut > 10 && cut + 1 < rest.length &&
                    (rest[cut] in NO_BREAK_AFTER || rest[cut + 1] in NO_BREAK_BEFORE) &&
                    rest[cut] !in "，。、；") cut--
                raw += rest.substring(0, cut + 1).trim()
                rest = rest.substring(cut + 1).trim()
            }
            if (rest.isNotBlank()) raw += rest
        }
        val out = mutableListOf<String>()
        for (chunk in raw) {
            val prev = out.lastOrNull()
            if (prev != null && chunk.length < 10 && prev.length + chunk.length <= CHUNK_MAX + 8 &&
                !prev.endsWith("。") && !prev.endsWith("？") && !prev.endsWith("！")) {
                out[out.lastIndex] = prev + chunk
            } else {
                out += chunk
            }
        }
        // A tiny opener merges forward rather than being read alone.
        if (out.size > 1 && out[0].length < 10 && out[0].length + out[1].length <= CHUNK_MAX + 8) {
            out[1] = out[0] + out[1]
            out.removeAt(0)
        }
        return out
    }

    /** One breath: long enough to sound like speech, short enough to stream. */
    const val CHUNK_MAX = 90

    /** Flat rate/pitch: changing them per queued chunk made the voice
     * hoarse/static-y. Naturalness comes from graded pauses only. */
    fun prosodyFor(chunk: String): SpeechProsody {
        val trimmed = chunk.trim()
        // Punctuation already carries the pause; adding silent gaps
        // between whole sentences sounded robotic on device.
        val pause = 0L
        return SpeechProsody(0.98f, 1.0f, pause)
    }

    /**
     * Mic conditioning for the call: 80 Hz high-pass kills rumble/DC hum,
     * soft limiting stops plosive clipping. No gate and no fast AGC:
     * both ate weak tail syllables; gain adapts slowly per sentence.
     */
    /** Software gain for a speech-frame RMS: VOICE_COMMUNICATION capture can
     *  arrive 20-50x quieter than MIC (near-talk AGC/NS), which reads as
     *  "听不懂" -- the recogniser is starved, not deaf. Target RMS 0.1,
     *  clamped 1..16; silence frames never raise the gain (no noise pumping). */
    fun gainForRms(rms: Float): Float =
        if (rms < 0.004f) 1f else (0.10f / rms).coerceIn(1f, 16f)

    /** Adaptive endpoint quiet time: complete short commands end fast,
     *  long/query speech waits longer so mid-sentence pauses survive. */
    fun endpointQuietMs(text: String): Long {
        val n = normalize(text)
        return when {
            isStopCommand(text) -> 120L
            // A complete app-open partial may still grow (打开抖音 -> 打开抖音评论区):
            // wait a beat longer before firing so the tail is not cut off.
            quickSequence(text)?.firstOrNull()?.kind == Quick.OPEN_APP -> 350L
            quickSequence(text) != null -> 180L
            n.length <= 8 -> 280L
            else -> 550L
        }
    }

    /** Incomplete verb phrase whose object may still be coming
     *  (打开 / 打开D / 打开DS): endpoint must wait, not finalise and
     *  not say 没听清 -- the tail (抖音 / H) was being cut off. */
    fun isIncompleteCommand(text: String): Boolean {
        val n = normalize(text)
        if (n.isEmpty()) return false
        val core = n.removePrefix("帮我").removePrefix("请").removePrefix("给我")
        return core in setOf("打开", "打开d", "打开ds", "打开迪", "打开迪艾", "打开一下", "开一下", "开") ||
            core.endsWith("打开") && core.length <= 6
    }

    class MicConditioner {
        private var prevIn = 0f
        private var prevOut = 0f
        /** Smoothed gain, adapted only on speech-level frames. */
        var gain = 1f
            private set
        fun process(samples: FloatArray): FloatArray {
            // One-pole high-pass, fc=80 Hz at 16 kHz: alpha ~= 0.97.
            val out = FloatArray(samples.size)
            var energy = 0.0
            for (i in samples.indices) {
                val x = samples[i]
                val y = 0.97f * (prevOut + x - prevIn)
                prevIn = x; prevOut = y
                out[i] = y; energy += y * y
            }
            val rms = kotlin.math.sqrt(energy / maxOf(1, samples.size)).toFloat()
            // Adapt toward the frame's needed gain slowly (attack fast when
            // speech is far too quiet, release slow) so level is stable
            // within a sentence instead of pumping between words.
            if (rms >= 0.004f) {
                val want = gainForRms(rms)
                gain += (want - gain) * if (want > gain) 0.12f else 0.02f // slow, sentence-level: no per-syllable pumping
            }
            // No low-level gate: it halved weak tail syllables (抖音/H).
            for (i in out.indices) {
                var v = out[i] * gain
                if (v > 0.9f) v = 0.9f + (v - 0.9f) * 0.2f
                if (v < -0.9f) v = -0.9f + (v + 0.9f) * 0.2f
                out[i] = v.coerceIn(-1f, 1f)
            }
            return out
        }
    }


    // ---- Addressed-speech gate (anti side-talk) ----
    //
    // Evan's rule: speech not addressed to DSH stays silent; speech addressed
    // to it executes; after he gives a command, his next sentence to someone
    // else must not disturb the running task. There is no voiceprint or
    // end-to-end audio model here, so this is a scored text gate over the
    // ASR result plus call context, biased to silence: an unclear utterance
    // is ignored (no history entry, no TTS interruption, no confirmation
    // prompt) and he can simply repeat it as a clear command.
    //
    // While a turn runs or a reply is being read (busy), only explicit
    // commands/queries steer; while idle, a recent exchange (engaged) also
    // lets medium-confidence follow-ups through. Short screen operations
    // (下滑/打开评论/点赞) always pass, so continuous control is not killed
    // by a long pause.

    enum class Gate { EXECUTE, IGNORE }

    /** Imperative openings that read as a command to the phone/assistant. */
    private val COMMAND_STARTS = listOf(
        "打开", "开启", "关闭", "关掉", "往下滑", "往上滑", "向下滑", "向上滑", "下滑", "上滑",
        "左滑", "右滑", "滑动", "翻页", "下一条", "上一条", "下一个", "上一个", "下一首", "上一首",
        "点开", "点击", "点一下", "点个赞", "点赞", "关注", "取消关注", "收藏", "转发", "打开评论",
        "看评论", "评论区", "返回", "回来", "回对话", "回聊天", "回到对话", "查一下", "查查", "查",
        "搜一下", "搜索", "搜", "看一下", "看看", "看热榜", "看热搜", "放一首", "放首", "放歌",
        "播放", "暂停", "继续播放", "发消息", "发送", "续一下", "续火花", "续", "输入", "截图",
        "导航", "打车", "下载", "安装", "卸载", "新建", "创建", "写个", "写一篇", "做个", "做一个",
        "讲讲", "讲一下", "介绍一下", "解释一下", "翻译", "总结", "读一下", "念一下", "换一个",
        "换一首", "切歌", "调大", "调小", "放大", "缩小", "刷新", "重试", "再来一个", "再来一条",
        "停在", "进抖音", "进微信", "去抖音", "去微信", "开抖音", "开微信", "开一下",
        "滑一下", "划一下", "往下翻", "往上翻", "翻一下", "刷一下", "刷抖音", "滚一下",
        "关评论", "关掉评论", "退出", "回桌面", "回到桌面", "音量", "声音调", "截屏", "截图",
        "上一个视频", "下一个视频", "双击", "长按", "快进", "快退", "全屏", "退出全屏",
        "回消息", "回复消息", "看消息", "关闭抖音", "关掉抖音", "退出抖音", "不用了", "算了",
    )

    /** Apps / task objects: with a verb anywhere, the sentence is about the phone. */
    private val TASK_NOUNS = listOf(
        "抖音", "微信", "支付宝", "淘宝", "京东", "美团", "高德", "百度地图", "网易云", "qq音乐",
        "热榜", "热搜", "火花", "评论区", "朋友圈", "小红书", "哔哩哔哩", "b站", "知乎", "微博",
    )
    private val TASK_VERBS = listOf(
        "打开", "关", "查", "搜", "看", "点", "滑", "放", "播", "发", "续", "进", "去", "刷", "听",
    )

    /** Strong question forms, usually aimed at an assistant/search. */
    private val STRONG_QUERY = listOf(
        "谁是", "是谁", "什么是", "是什么", "什么意思", "啥意思", "讲的啥", "说的啥", "讲的是什么",
        "多少钱", "为什么", "怎么回事", "有什么影响", "有什么区别", "区别是什么",
    )
    /** Medium question forms: need context or a topic to count. */
    private val MEDIUM_QUERY = listOf(
        "怎么样", "怎么办", "什么时候", "在哪里", "在哪", "有什么", "多少", "几号", "星期几",
        "天气", "新闻", "怎么弄", "怎么用", "如何", "能不能", "可不可以",
    )

    /** Social / side-conversation markers: talking to a person nearby. */
    private val SIDE_TALK = listOf(
        "吃饭了吗", "吃了吗", "你在哪", "你去哪", "你在干嘛", "你干嘛", "你忙吗", "你好吗",
        "好久不见", "最近怎么样", "你知道吗", "我跟你说", "我告诉你", "你听我说", "你先等",
        "等我一下", "等我一会", "你等我", "我们一会", "我们去", "我们走", "你回来", "你过来",
        "你坐", "别闹", "笑死", "真的假的", "你说呢", "对吧", "你说对不对", "你吃饭", "你喝水",
        "你先去", "你先走", "你慢点", "路上小心", "到家了", "我到家", "你到了吗",
    )

    /** First-person narrative openings: recounting, not instructing. */
    private val NARRATIVE_STARTS = listOf(
        "我昨天", "我刚才", "我今天去", "我觉得", "我认为", "他说", "她说", "他们", "人家",
        "我妈", "我爸", "我朋友", "我室友", "我同学", "刚才那个", "昨天那个", "上次", "其实我",
        "反正我", "哎呀我", "我跟他", "我跟她", "我昨天去", "我上次",
    )

    /** Short continuations that only mean something inside an exchange. */
    private val CONTINUATIONS = setOf(
        "继续", "展开", "往下", "下一个", "就这个", "第二个", "第一个", "第三个", "就这样",
        "不要这个", "换一个", "再来一个", "念全文", "然后呢", "接着说", "详细讲", "展开讲",
    )

    /** Score how addressed-to-DSH a normalised utterance reads. Higher = execute. */
    fun addressScore(text: String, engaged: Boolean): Int {
        val n = normalize(text)
        if (n.isEmpty()) return -10
        var score = 0
        // Explicit address / request framing.
        if ("dsh" in n || "助手" in n) score += 3
        if (n.startsWith("帮我") || n.startsWith("你帮我") || n.startsWith("麻烦你") ||
            n.startsWith("请你") || n.startsWith("给我查") || n.startsWith("给我看") ||
            n.startsWith("给我讲") || n.startsWith("给我放") || n.startsWith("给我打开")) score += 3
        if (n.startsWith("我想听") || n.startsWith("我想看") || n.startsWith("我要听") ||
            n.startsWith("我要看") || n.startsWith("我想查") || n.startsWith("我想搜")) score += 3
        // Imperative opening (after a polite prefix).
        val body = n.removePrefix("帮我").removePrefix("你帮我").removePrefix("麻烦你")
            .removePrefix("请你").removePrefix("请").removePrefix("来")
        if (COMMAND_STARTS.any { body.startsWith(it) }) score += 3
        // 把X停了/关了 style screen operation.
        if (n.startsWith("把") && listOf("停", "关", "打开", "调", "换").any { it in n }) score += 3
        // Task noun + verb anywhere ("抖音热榜查一下" word order varies in speech).
        if (TASK_NOUNS.any { it in n } && TASK_VERBS.any { it in n }) score += 2
        if (STRONG_QUERY.any { it in n }) score += 3
        else if (MEDIUM_QUERY.any { it in n }) score += 2
        if (n in CONTINUATIONS) score += if (engaged) 3 else 1
        // Side-talk / narrative evidence pulls hard the other way.
        if (SIDE_TALK.any { it in n }) score -= 3
        if (NARRATIVE_STARTS.any { n.startsWith(it) }) score -= 3
        if ((n.contains("他") || n.contains("她")) &&
            listOf("说", "觉得", "去", "来").any { it in n } && score < 3) score -= 2
        if (n.startsWith("你") && (n.endsWith("吗") || n.endsWith("呢")) &&
            TASK_NOUNS.none { it in n }) score -= 3
        if (n.startsWith("我") && score == 0) score -= 2
        // Long prose with no command/query signal is conversation, not control.
        if (n.length > 26 && score < 3) score -= 2
        if (n.length > 44 && score < 3) score -= 1
        return score
    }

    /**
     * The gate itself. [busy] = a turn is running or a reply is being read:
     * only explicit commands steer, everything else is silent so side talk
     * cannot disturb the task. [engaged] = call just started or a recent
     * exchange: medium follow-ups pass. Unclear is always IGNORE.
     */
    fun intentGate(text: String, busy: Boolean, engaged: Boolean): Gate {
        if (isStopCommand(text)) return Gate.EXECUTE
        val n = normalize(text)
        // A clear command/query signal always executes, even wrapped in
        // chat framing ("我跟你说打开抖音"): the old scored gate killed
        // real commands whose phrasing/mishearing missed the lists, which
        // read as an insensitive remote. Only clear side talk is silent.
        if (hasCommandSignal(n) || STRONG_QUERY.any { it in n }) return Gate.EXECUTE
        val score = addressScore(text, engaged)
        val clearSideTalk = SIDE_TALK.any { it in n } ||
            NARRATIVE_STARTS.any { n.startsWith(it) } ||
            (n.startsWith("你") && (n.endsWith("吗") || n.endsWith("呢")) && TASK_NOUNS.none { it in n })
        if (clearSideTalk && score < 3) return Gate.IGNORE
        // While a task runs / a reply is read, unclear speech stays silent
        // so talking to someone else never disturbs it; a steer needs a
        // command/query signal (above) or a medium score.
        if (busy) return if (score >= 2) Gate.EXECUTE else Gate.IGNORE
        // Idle: default is addressed-to-DSH. Unclear executes rather than
        // being silently dropped -- sensitivity over silence.
        return Gate.EXECUTE
    }

    /** Command phrasing anywhere in the utterance, not only at the head. */
    fun hasCommandSignal(normalised: String): Boolean {
        val n = normalised
        if (COMMAND_STARTS.any { n.startsWith(it) }) return true
        if (listOf("帮我", "你帮我", "麻烦你", "请你", "dsh", "助手").any { it in n }) return true
        if (TASK_NOUNS.any { it in n } && TASK_VERBS.any { it in n }) return true
        // Verb-object screen ops buried mid-sentence ("把评论打开", "抖音往下滑").
        if (listOf("打开评论", "点个赞", "往下滑", "往上滑", "续火花", "查热榜", "看热榜").any { it in n }) return true
        return false
    }

    /** Partial-time check: does this opening already read as addressed to DSH? */
    fun isAddressedOpening(normalisedPartial: String): Boolean {
        val n = normalisedPartial
        if (n.length < 2) return false
        if (isStopCommand(n)) return true
        if (SIDE_TALK.any { n.startsWith(it) || it.startsWith(n) && n.length >= 3 }) return false
        if (NARRATIVE_STARTS.any { n.startsWith(it) }) return false
        if (listOf("帮我", "你帮我", "dsh", "助手").any { n.startsWith(it) }) return true
        if (COMMAND_STARTS.any { n.startsWith(it) || it.startsWith(n) }) return true
        if (STRONG_QUERY.any { it in n }) return true
        if (n.startsWith("把") && listOf("停", "关", "打开").any { it in n }) return true
        return false
    }

    // ---- ASR correction + instant screen commands ----
    //
    // The cascade (VAD -> ASR -> model -> tool) is slow and the model
    // round-trip dominates. Short screen ops are matched locally and run
    // straight through accessibility, no model turn at all; common
    // mishearings are folded first so "往下华" still swipes.

    private val MISHEARD = listOf(
        "抖阴" to "抖音", "抖印" to "抖音", "斗音" to "抖音", "抖英" to "抖音",
        "微新" to "微信", "威信" to "微信", "围信" to "微信",
        "往下华" to "往下滑", "往上华" to "往上滑", "下华" to "下滑", "上华" to "上滑",
        "往下划" to "往下滑", "往上划" to "往上滑", "下划" to "下滑", "上划" to "上滑",
        "平论" to "评论", "评轮" to "评论", "打开平论" to "打开评论",
        "点个站" to "点个赞", "点站" to "点赞", "点个攒" to "点个赞",
        "续花火" to "续火花", "续火花儿" to "续火花", "虚火花" to "续火花",
        "热帮" to "热榜", "热绑" to "热榜", "热搜榜" to "热搜",
        "反回" to "返回", "饭回" to "返回", "退回" to "返回",
        "下一个是频" to "下一个视频", "上一个是频" to "上一个视频",
        "小红数" to "小红书", "哔哩哔哩" to "哔哩哔哩", "比站" to "b站",
        "高得地图" to "高德地图", "支负宝" to "支付宝", "淘包" to "淘宝",
        "下花" to "下滑", "上花" to "上滑", "往下花" to "往下滑", "往上花" to "往上滑",
        "平伦" to "评论", "评伦" to "评论", "打开评论区" to "打开评论",
        "点个小红心" to "点赞", "小红心" to "点赞", "点攒" to "点赞",
        "回消西" to "回消息", "回信息" to "回消息", "回复信息" to "回消息",
        "关比" to "关闭", "关调" to "关掉", "不用啦" to "不用了", "算啦" to "算了",
        "关住" to "关注", "收仓" to "收藏", "分想" to "分享", "刷星" to "刷新",
        "评论去" to "评论区", "平论区" to "评论区", "点赞区" to "点赞",
        "关掉抖阴" to "关掉抖音", "打开抖阴评论" to "打开抖音评论",
        "没听清" to "没听清", "听不清" to "听不清",
        "下滑一下" to "下滑", "上滑一下" to "上滑",
        "热榜第一" to "热榜第一", "续个火花" to "续火花",
        "抖乐" to "抖音", "斗银" to "抖音", "抖银" to "抖音",
        "评论文" to "评论", "评论曲" to "评论区",
        "往下面滑" to "往下滑", "往下面划" to "往下滑", "向下面滑" to "往下滑",
        "往上面滑" to "往上滑", "向上面滑" to "往上滑",
        "打开一下" to "打开", "点开一下" to "打开", "开启一下" to "打开",
        "回一下消息" to "回消息", "回复一下消息" to "回消息", "看一下消息" to "回消息",
        "关掉一下" to "关掉", "关闭一下" to "关闭", "退出一下" to "退出",
    )

    /** Fold common ASR mishearings of command words/apps; leaves other text untouched. */
    fun correctHeard(text: String): String {
        var s = text
        for ((wrong, right) in MISHEARD) s = s.replace(wrong, right)
        return s
    }

    enum class Quick { SWIPE_NEXT, SWIPE_PREV, SWIPE_LEFT, SWIPE_RIGHT, BACK, HOME,
        RECENTS, LIKE, COMMENTS, CLOSE_COMMENTS, PLAY_PAUSE, VOLUME_UP, VOLUME_DOWN,
        SCREENSHOT, OPEN_APP, CLOSE_APP, REPLY, FOLLOW, FAVORITE, SHARE, REFRESH,
        TAP_CENTER, SEARCH }

    data class QuickCommand(val kind: Quick, val appName: String = "", val label: String)

    /** Apps the fast path can launch directly by name. */
    val QUICK_APPS = mapOf(
        "抖音" to "com.ss.android.ugc.aweme", "微信" to "com.tencent.mm",
        "支付宝" to "com.eg.android.AlipayGphone", "淘宝" to "com.taobao.taobao",
        "京东" to "com.jingdong.app.mall", "美团" to "com.sankuai.meituan",
        "小红书" to "com.xingin.xhs", "哔哩哔哩" to "tv.danmaku.bili", "b站" to "tv.danmaku.bili",
        "知乎" to "com.zhihu.android", "微博" to "com.sina.weibo",
        "高德地图" to "com.autonavi.minimap", "百度地图" to "com.baidu.BaiduMap",
        "网易云音乐" to "com.netease.cloudmusic", "qq音乐" to "com.tencent.qqmusic",
        "相机" to "com.android.camera", "设置" to "com.android.settings",
    )

    /**
     * Match a short screen op that needs no model: swipes, back/home, like,
     * comments, play/pause, volume, screenshot, opening a known app.
     * Only whole-utterance short commands match (plus polite prefixes and
     * repeats like "下滑下滑"), so "下滑到评论区看看热榜" still goes to
     * the model. Null = not a quick command.
     */
    fun quickCommand(text: String): QuickCommand? {
        var n = normalize(correctHeard(text))
        // Filler / framing around a short op must not push it to the model:
        // "嗯那个往下滑一下吧" is still just 下滑. Strip repeatedly.
        var stripped = true
        while (stripped) {
            stripped = false
            for (pre in listOf("帮我", "你帮我", "麻烦你", "请你", "请", "来", "给我", "把",
                    "嗯", "啊", "那个", "就是", "然后", "再", "快", "继续", "你", "抖音里", "抖音")) {
                if (n.length > pre.length && n.startsWith(pre)) { n = n.removePrefix(pre); stripped = true; break }
            }
            for (suf in listOf("一下", "吧", "啊", "呀", "呢", "了", "一下吧")) {
                if (n.length > suf.length && n.endsWith(suf)) { n = n.removeSuffix(suf); stripped = true; break }
            }
        }
        if (n.isEmpty() || n.length > 12) return null
        // Collapse repeats: 下滑下滑 -> 下滑 (one swipe per utterance; say it again to repeat).
        for (w in listOf("往下滑", "往上滑", "下滑", "上滑", "下一个", "上一个")) {
            if (n == w + w || n == w + w + w) { n = w; break }
        }
        return when (n) {
            "往下滑", "下滑", "向下滑", "往下翻", "下翻", "下一个", "下一个视频", "刷下一个",
            "翻页", "往下", "向下", "滑", "划", "刷", "翻", "滑一下", "划一下", "刷一下", "翻一下",
            "下一个吧" -> QuickCommand(Quick.SWIPE_NEXT, label = "已下滑")
            "往上滑", "上滑", "向上滑", "往上翻", "上翻", "上一个", "上一个视频", "往上", "向上" ->
                QuickCommand(Quick.SWIPE_PREV, label = "已上滑")
            "左滑", "往左滑" -> QuickCommand(Quick.SWIPE_LEFT, label = "已左滑")
            "右滑", "往右滑" -> QuickCommand(Quick.SWIPE_RIGHT, label = "已右滑")
            "返回", "退回去", "回去" -> QuickCommand(Quick.BACK, label = "已返回")
            "回桌面", "回到桌面", "回主页", "桌面" -> QuickCommand(Quick.HOME, label = "已回桌面")
            "最近任务", "多任务" -> QuickCommand(Quick.RECENTS, label = "已打开最近任务")
            "点个赞", "点赞", "赞一个", "双击点赞", "赞", "给个赞", "红心" -> QuickCommand(Quick.LIKE, label = "已点赞")
            "打开评论", "看评论", "评论区", "点开评论", "评论", "点评论", "看下评论", "打开评论区" ->
                QuickCommand(Quick.COMMENTS, label = "已打开评论")
            "回消息", "回复消息", "打开消息", "看消息", "消息", "回个消息", "回复" ->
                QuickCommand(Quick.REPLY, label = "已打开消息")
            "关注", "点关注", "关注他", "关注她" -> QuickCommand(Quick.FOLLOW, label = "已关注")
            "收藏", "点收藏" -> QuickCommand(Quick.FAVORITE, label = "已收藏")
            "分享", "点分享" -> QuickCommand(Quick.SHARE, label = "已打开分享")
            "刷新" -> QuickCommand(Quick.REFRESH, label = "已刷新")
            "点一下", "点击", "点屏幕", "点中间" -> QuickCommand(Quick.TAP_CENTER, label = "已点击")
            "搜索", "打开搜索", "点搜索" -> QuickCommand(Quick.SEARCH, label = "已打开搜索")
            "关评论", "关掉评论", "关闭评论" -> QuickCommand(Quick.CLOSE_COMMENTS, label = "已关评论")
            "暂停", "播放", "暂停播放", "继续播放" -> QuickCommand(Quick.PLAY_PAUSE, label = "已切换播放")
            "音量调大", "调大音量", "声音大一点", "大声点" -> QuickCommand(Quick.VOLUME_UP, label = "音量已调大")
            "音量调小", "调小音量", "声音小一点", "小声点" -> QuickCommand(Quick.VOLUME_DOWN, label = "音量已调小")
            "截图", "截屏" -> QuickCommand(Quick.SCREENSHOT, label = "已截图")
            else -> {
                val open = QUICK_APPS.keys.firstOrNull { n == "打开$it" || n == "开启$it" || n == "进$it" || n == "去$it" || n == "开$it" }
                val close = QUICK_APPS.keys.firstOrNull {
                    n == "关闭$it" || n == "关掉$it" || n == "退出$it" || n == "关$it" || n == "把${it}关掉" || n == "把${it}关闭"
                }
                when {
                    open != null -> QuickCommand(Quick.OPEN_APP, open, "已打开$open")
                    close != null -> QuickCommand(Quick.CLOSE_APP, close, "已关闭$close")
                    n == "关闭" || n == "退出" || n == "关掉" -> QuickCommand(Quick.CLOSE_APP, "", "已关闭")
                    else -> null
                }
            }
        }
    }

    /**
     * Compound basic op as a local sequence, no model: "打开抖音评论区" =
     * open Douyin, then comments. Returns the steps, or a single quick
     * command as a one-step list; null = not a basic op (model handles it).
     */
    fun quickSequence(text: String): List<QuickCommand>? {
        quickCommand(text)?.let { return listOf(it) }
        val n = normalize(correctHeard(text))
            .removePrefix("帮我").removePrefix("请你").removePrefix("请")
        for ((app, _) in QUICK_APPS) {
            for (open in listOf("打开$app", "开启$app", "进$app", "去$app", "开$app")) {
                if (!n.startsWith(open) || n.length == open.length) continue
                val rest = n.removePrefix(open).removePrefix("的").removeSuffix("吧")
                val step = when (rest) {
                    "评论区", "评论", "的评论区", "的评论" -> QuickCommand(Quick.COMMENTS, label = "评论区打开了")
                    "消息", "私信" -> QuickCommand(Quick.REPLY, label = "消息打开了")
                    "搜索" -> QuickCommand(Quick.SEARCH, label = "搜索打开了")
                    "下滑", "往下滑" -> QuickCommand(Quick.SWIPE_NEXT, label = "已下滑")
                    "点赞" -> QuickCommand(Quick.LIKE, label = "已点赞")
                    else -> null
                }
                if (step != null) return listOf(
                    QuickCommand(Quick.OPEN_APP, app, "已打开$app"), step)
            }
        }
        // Contextual extraction: ASR rarely returns the exact whole command.
        if (n.length <= 18 && listOf("查", "热榜", "热搜", "为什么", "多少钱", "谁是", "什么是")
                .none { it in n }) {
            val app = QUICK_APPS.keys.firstOrNull { it in n }
            val target = when {
                "评论" in n -> QuickCommand(Quick.COMMENTS, label = "评论区打开了")
                "回消息" in n || "回复消息" in n -> QuickCommand(Quick.REPLY, label = "消息打开了")
                "点赞" in n || "红心" in n -> QuickCommand(Quick.LIKE, label = "已点赞")
                "往下滑" in n || "下滑" in n || "下一个视频" in n ->
                    QuickCommand(Quick.SWIPE_NEXT, label = "已下滑")
                "往上滑" in n || "上滑" in n || "上一个视频" in n ->
                    QuickCommand(Quick.SWIPE_PREV, label = "已上滑")
                else -> null
            }
            if (target != null) {
                val opensApp = app != null && listOf("打开", "开启", "进", "去", "开").any { it in n }
                return if (opensApp) listOf(
                    QuickCommand(Quick.OPEN_APP, app!!, "已打开$app"), target)
                else listOf(target)
            }
            if (app != null && listOf("打开", "开启", "进", "去", "开").any { it in n })
                return listOf(QuickCommand(Quick.OPEN_APP, app, "已打开$app"))
            if (app != null && listOf("关闭", "关掉", "退出", "关").any { it in n })
                return listOf(QuickCommand(Quick.CLOSE_APP, app, "已关闭$app"))
        }
        return null
    }

    /**
     * Spoken lines for a local sequence: receipt 好 first, silent process,
     * completion only where it confirms something. Single visible ops
     * (comments/messages/search/scroll) get the receipt alone.
     */
    fun narrationFor(seq: List<QuickCommand>): List<String> {
        if (seq.isEmpty()) return emptyList()
        if (seq.size == 1)
            return if (seq[0].kind == Quick.OPEN_APP) listOf("好。", "已打开。")
            else listOf("好。")
        return listOf("好。", seq.last().label + "。")
    }

    /**
     * Heard speech that reads as addressed but could not be understood:
     * short, no command/query signal, not clear side talk. The call says
     * 没听清，你再说一下 once -- never bounces back to typing.
     */
    fun isUnclearHeard(text: String): Boolean {
        val n = normalize(text)
        if (n.isEmpty() || isNoiseUtterance(text)) return true
        if (quickSequence(text) != null) return false
        if (STRONG_QUERY.any { it in n }) return false
        if (SIDE_TALK.any { it in n } || NARRATIVE_STARTS.any { n.startsWith(it) }) return false
        return n.length <= 12 && addressScore(text, engaged = true) < 3
    }

    // ---- Call island (灵动岛) ----

    /** Mic RMS at/above this counts as the user talking (speech RMS runs ~0.05–0.3, room noise far below). */
    const val LOUD_LEVEL = 0.03f
    /** Keep the wave up this long after the last loud frame, so it does not flicker between syllables. */
    const val WAVE_HOLD_MS = 700L

    /**
     * True while the *user* is speaking, for the island wave. Recognised partial text that is not
     * our own TTS echo is the strongest signal (it is also how barge-in over the TTS shows up);
     * raw level only counts while the TTS is silent, because during playback the mic mostly
     * hears the phone itself.
     */
    fun isUserSpeaking(partial: String, partialIsEcho: Boolean, ttsSpeaking: Boolean,
                       level: Float, msSinceLoud: Long): Boolean {
        if (partial.isNotBlank() && !partialIsEcho) return true
        if (ttsSpeaking) return false
        return level >= LOUD_LEVEL || msSinceLoud in 0..WAVE_HOLD_MS
    }

    /**
     * Thin centred bars by height: centre dot, broken bar, light bar, heavy
     * bar. Bottom-aligned block glyphs (▁▂▃▄) read as a mosaic on the island;
     * these read as the slim vertical waveform Evan pointed at.
     */
    private const val WAVE_BARS = "·¦│┃"

    /**
     * One frame of the speaking wave for the island chip: 5 slim vertical
     * bars, a peak travelling across them as [frame] advances, taller with
     * [level]. The chip's short text is all a promoted ongoing notification
     * can animate, so the wave is text re-posted a few times a second.
     */
    fun wave(level: Float, frame: Int): String {
        val amp = (level * 3.2f).coerceIn(0.18f, 1f)
        return buildString {
            for (i in 0 until 5) {
                val phase = ((i + frame) % 5) / 4f
                val shape = 1f - kotlin.math.abs(phase * 2f - 1f)
                val h = (0.12f + 0.88f * shape * amp).coerceIn(0f, 1f)
                append(WAVE_BARS[(h * (WAVE_BARS.length - 1)).toInt().coerceIn(0, WAVE_BARS.length - 1)])
            }
        }
    }

    /**
     * The island chip's short text. Priority: 需要授权 above everything (approval is never
     * bypassed, and during a call it shows here instead of on the session island), then
     * preparing, then the speaking wave, then 朗读/思考, else plain 通话中 — always distinct
     * from the running turn's step text.
     */
    fun islandShort(preparing: Boolean, needsAuth: Boolean, userSpeaking: Boolean, wave: String,
                    ttsSpeaking: Boolean, running: Boolean): String = when {
        needsAuth -> "需要授权"
        preparing -> "准备中"
        userSpeaking -> wave
        ttsSpeaking -> "朗读中"
        running -> "思考中"
        else -> "通话中"
    }

    /** Determinate island progress following the voice level while speaking; null = indeterminate. */
    fun islandProgress(level: Float, userSpeaking: Boolean): Int? =
        if (userSpeaking) (level * 260).toInt().coerceIn(10, 100) else null
}
