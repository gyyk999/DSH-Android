package io.github.jackwener.dsh.feature.voice

import io.github.jackwener.dsh.core.capability.UiElement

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

    /** Whole utterance means end the call locally (never a model turn). */
    fun isHangupCommand(text: String): Boolean {
        var n = normalize(text)
        for (pre in listOf("ok", "好的", "好", "嗯")) if (n.startsWith(pre)) n = n.removePrefix(pre)
        return n in setOf("挂断", "挂了吧", "挂了", "结束通话", "挂电话", "拜拜", "再见")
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
        s = s.replace(Regex("```[\\s\\S]*?```"), " ")
        s = s.replace(Regex("!\\[[^]]*]\\([^)]*\\)"), " ")
        s = s.replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
        s = s.replace(Regex("`([^`]*)`"), "$1")
        s = s.replace(Regex("https?://\\S+"), " ")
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
        return s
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

    // ---- Read the reply as written (Evan, 2026-12-20) ----
    //
    // No oral version and no summary: the screen text is what gets read,
    // whole and in order. cleanForSpeech only removes what cannot be
    // spoken (emoji, parentheticals, markdown/code/URLs); wording,
    // lists and repeats stay exactly as the model wrote them.

    fun spokenReply(md: String): String = cleanForSpeech(md)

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
        // Any real user speech over playback barges in; echo/backchannel
        // checks above are the only guards.
        return true
    }

    /** Echo against everything queued to be read, not just the sentence playing now. */
    fun isEchoOfAny(heard: String, speakingTexts: List<String>): Boolean =
        speakingTexts.any { isEcho(heard, it) }


    // ---- System-voice tuning: pick the least robotic installed voice ----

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
        // Pronunciation only: Tencent Hunyuan is 腾讯混元, DSH / AI stay
        // as letters (below). Wording itself is never rewritten.
        s = s.replace(Regex("Tencent\\s+Hunyuan", RegexOption.IGNORE_CASE), "腾讯混元")
            .replace(Regex("\\bHunyuan\\b", RegexOption.IGNORE_CASE), "混元")
            .replace(Regex("\\bTencent\\b", RegexOption.IGNORE_CASE), "腾讯")
            .replace(Regex("\\bAndroid\\b", RegexOption.IGNORE_CASE), "安卓")
            .replace(Regex("\\bDeepSeek\\b", RegexOption.IGNORE_CASE), "深度求索")
            .replace("Wi-Fi", "WiFi", ignoreCase = true)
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

    /**
     * Mic conditioning for the call: 80 Hz high-pass kills rumble/DC hum,
     * soft limiting stops plosive clipping. No gate and no fast AGC:
     * both ate weak tail syllables; gain adapts slowly per sentence.
     */
    /** Software gain for a speech-frame RMS: VOICE_COMMUNICATION capture can
     *  arrive 20-50x quieter than MIC (near-talk AGC/NS), which reads as
     *  "听不懂" -- the recogniser is starved, not deaf. Target RMS 0.08,
     *  clamped 1..6 (16x pumped room noise into the ASR); silence frames never raise the gain (no noise pumping). */
    fun gainForRms(rms: Float): Float =
        if (rms < 0.004f) 1f else (0.08f / rms).coerceIn(1f, 6f)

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

    /** Weak semantic assist for the Doubao merge: the server VAD (800 ms)
     *  is the sole endpoint judge; this only decides how long to hold a
     *  definite fragment for a possible continuation. A fragment ending
     *  mid-thought （然后/因为/我想/打开那个） waits longer so a thinking
     *  pause does not split one long sentence; a complete fragment goes
     *  almost at once. New partials always reset the wait. */
    fun turnMergeWaitMs(text: String): Long {
        val n = normalize(text)
        if (n.isEmpty()) return 250L
        val incomplete = listOf("然后", "因为", "所以", "但是", "我想", "我要", "帮我",
            "打开那个", "那个", "这个", "就是", "比如", "还有", "另外", "如果", "虽然")
        return when {
            isIncompleteCommand(text) -> 1_600L
            incomplete.any { n.endsWith(it) } -> 1_400L
            quickSequence(text) != null -> 200L
            n.length <= 8 -> 300L
            else -> 600L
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
        "反回" to "返回", "饭回" to "返回",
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
        TAP_CENTER, SEARCH, HANGUP, TAB, LOCK, NOTIFICATIONS, QUICK_SETTINGS,
        FLASHLIGHT, MUTE, UNMUTE, BRIGHTNESS_UP, BRIGHTNESS_DOWN, NEXT_TRACK,
        PREV_TRACK, WIFI_SETTINGS, BLUETOOTH_SETTINGS, FAST_FORWARD, REWIND,
        LONG_PRESS, DOUBLE_TAP, SCROLL_TOP, INPUT_TEXT, BACKSPACE, MAIN_PAGE }

    data class QuickCommand(val kind: Quick, val appName: String = "", val label: String, val repeat: Int = 1)

    /**
     * Index of the real accessibility node a quick op should act on, or null.
     * Element-targeted ops (评论/收藏/分享/关注/搜索/消息/tab/非视频点赞) must
     * never tap a hard-coded screen fraction: app layouts shift (Douyin's
     * rail moves with the video), which is how 评论 landed on 收藏. Matching
     * is strict about label shape -- "评论142，按钮" yes, a video title that
     * merely contains 评论 no -- plus a wide zone constraint (right rail,
     * bottom tab bar, top search row), then scored so the most button-like
     * candidate wins. Pure and allocation-light: runs over the cached
     * snapshot's element list in well under a millisecond.
     */
    fun quickNodeIndex(elements: List<UiElement>, kind: Quick, appName: String,
                       screenW: Int, screenH: Int): Int? {
        if (screenW <= 0 || screenH <= 0) return null
        val words = when (kind) {
            Quick.COMMENTS -> listOf("评论")
            Quick.FAVORITE -> listOf("收藏")
            Quick.SHARE -> listOf("分享", "转发")
            Quick.FOLLOW -> listOf("关注")
            Quick.SEARCH -> listOf("搜索")
            Quick.REPLY -> listOf("消息", "私信", "回复")
            Quick.LIKE -> listOf("点赞", "赞")
            Quick.TAB -> listOf(appName)
            else -> return null
        }
        if (words.any { it.isEmpty() }) return null
        var best = -1
        var bestScore = 0
        for ((i, e) in elements.withIndex()) {
            if (e.system || e.editable || "disabled" in e.flags) continue
            val xf = e.x.toFloat() / screenW
            val yf = e.y.toFloat() / screenH
            // Wide zones only: they reject titles/body text, they do not
            // pin the tap point (the node's own centre is tapped).
            val inZone = when (kind) {
                // Douyin/XHS rail is right-side; Bilibili puts the same
                // controls in a row under the video and a bottom comment
                // bar, so the zone is wide and the label shape does the work.
                Quick.COMMENTS -> (xf >= 0.50f && yf in 0.18f..0.97f) || yf >= 0.84f
                Quick.FAVORITE, Quick.SHARE -> xf >= 0.30f && yf in 0.22f..0.98f
                Quick.FOLLOW -> xf >= 0.30f && yf in 0.10f..0.97f
                Quick.LIKE -> yf in 0.10f..0.98f
                Quick.SEARCH -> (yf <= 0.24f && xf >= 0.35f) || yf >= 0.86f
                Quick.REPLY -> yf >= 0.45f || (yf <= 0.20f && xf >= 0.55f)
                Quick.TAB -> yf >= 0.84f
                else -> false
            }
            if (!inZone) continue
            // Oversized containers (whole cards/pages) are not rail/tab buttons.
            val wf = if (e.width > 0) e.width.toFloat() / screenW else 0f
            val hf = if (e.height > 0) e.height.toFloat() / screenH else 0f
            when (kind) {
                Quick.COMMENTS, Quick.FAVORITE, Quick.SHARE, Quick.FOLLOW, Quick.TAB ->
                    if (wf > 0.42f || hf > 0.24f) continue
                Quick.SEARCH, Quick.REPLY, Quick.LIKE ->
                    if (hf > 0.30f) continue
                else -> Unit
            }
            var labelScore = 0
            for (raw in listOfNotNull(e.text, e.desc)) {
                val label = raw.filter { it.isLetterOrDigit() }
                if (label.isEmpty() || label.length > 24) continue
                for (word in words) {
                    labelScore = maxOf(labelScore, labelShapeScore(kind, word, label))
                }
            }
            if (labelScore == 0) continue
            var score = labelScore
            if ("click" in e.flags) score += 25
            if (e.cls.contains("Button")) score += 12
            if (e.width in 1..(screenW * 0.35f).toInt() &&
                e.height in 1..(screenH * 0.18f).toInt()) score += 10
            score += when (kind) {
                Quick.COMMENTS, Quick.FAVORITE, Quick.SHARE, Quick.FOLLOW ->
                    if (xf >= 0.80f) 18 else 6
                Quick.TAB, Quick.REPLY -> if (yf >= 0.90f) 16 else 4
                Quick.SEARCH -> if (yf <= 0.16f) 16 else 4
                else -> 0
            }
            // Tab order is a tie-breaker only, never a hard position.
            if (kind == Quick.TAB) score += when (appName) {
                "首页" -> if (xf <= 0.35f) 8 else 0
                "发现" -> if (xf in 0.15f..0.65f) 8 else 0
                "我" -> if (xf >= 0.65f) 8 else 0
                else -> 0
            }
            if (score > bestScore) { bestScore = score; best = i }
        }
        return if (best >= 0 && bestScore >= 80) best else null
    }

    /** 0 = not this control; higher = more exactly the control's own label. */
    private fun labelShapeScore(kind: Quick, word: String, label: String): Int {
        // Strip state prefixes/suffixes apps put on the same control.
        var core = label
        for (pre in listOf("已选中", "未选中", "已", "未")) {
            if (core.startsWith(pre) && core.length > pre.length) {
                core = core.removePrefix(pre); break
            }
        }
        if (core == word) return 100
        if (kind == Quick.COMMENTS && core == "评论区") return 90
        if (kind == Quick.SEARCH && core == "搜索框") return 90
        if (core == word + "按钮") return 98
        // 评论142 / 收藏12万 / 消息3 / 评论142按钮: word + count (+按钮).
        val rest = core.removePrefix(word)
        if (rest != core) {
            val count = rest.removeSuffix("按钮")
            if (count.isNotEmpty() && count.all { it.isDigit() || it in ".万千+" }) return 96
            if (rest == "按钮") return 98
        }
        return when (kind) {
            // 未点赞，喜欢1.9万，按钮 (Douyin like rail label).
            Quick.LIKE -> if (label.contains("点赞") && label.endsWith("按钮")) 92 else 0
            // Search bars read 搜索你要的商品 / 搜索内容; titles do not sit in the top row.
            Quick.SEARCH -> if (core.startsWith(word) && core.length <= 12) 78 else 0
            // 消息未读3 / 回复按钮 handled above; keep message labels short.
            Quick.REPLY -> if (core.startsWith(word) && core.length <= word.length + 4) 82 else 0
            else -> 0
        }
    }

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
     * Interrupting / hard-to-undo ops never fire on a partial: a video
     * line's partial fragment （等等/算了/拜拜/关闭…) is exactly the shape
     * that used to trigger 停止/挂断/回桌面 mid-video. They wait for the
     * final whole utterance, which video speech rarely produces as a
     * clean command. Reversible ops （下滑/评论/收藏…) stay instant.
     */
    fun needsFinalConfirmation(kind: Quick): Boolean = kind in setOf(
        Quick.HANGUP, Quick.CLOSE_APP, Quick.HOME, Quick.MAIN_PAGE, Quick.BACK,
        Quick.CLOSE_COMMENTS, Quick.LOCK, Quick.RECENTS, Quick.NOTIFICATIONS,
        Quick.QUICK_SETTINGS, Quick.BACKSPACE, Quick.INPUT_TEXT)

    /**
     * Ambient long-sentence filter (video lines / room talk): a long
     * final with no command verb and no question structure is not
     * addressed to the assistant. Deliberately narrow -- short
     * utterances and anything carrying a verb/question marker always
     * pass, so a real request is never silently dropped (the old
     * address-scoring gate that ate "你好" is not coming back).
     * Caller additionally requires a video app in front and no recent
     * accepted command.
     */
    fun isAmbientLongSentence(text: String): Boolean {
        val n = normalize(correctHeard(text))
        if (n.length < 18) return false
        val markers = listOf(
            // question structure
            "吗", "呢", "为什么", "怎么", "什么", "谁", "哪", "多少", "能不能",
            "可以吗", "是不是", "有没有", "?", "？",
            // request / command verbs and address forms
            "帮我", "请", "给我", "我想", "我要", "打开", "关闭", "关掉", "查",
            "找", "看", "点", "回", "去", "发送", "发给", "写", "读", "翻译",
            "总结", "解释", "告诉", "提醒", "设置", "调", "换", "买", "订",
            "播放", "暂停", "搜索", "下滑", "上滑", "评论", "收藏", "分享",
            "关注", "消息", "续火花", "截图", "音量", "亮度")
        return markers.none { it in n }
    }

    // ---- Verb + target decomposition ----
    //
    // Fixed whole phrases do not survive natural speech ("打开消息" vs
    // "打开抖音消息页" vs "点一下收藏"). A command is a verb plus a
    // target; targets carry synonyms. Long sentences only match when
    // verb and target are adjacent, so scattered words in a video line
    // cannot assemble into a command.

    /** Target synonyms -> command. Longest names first when scanning. */
    private val TARGETS: List<Pair<List<String>, QuickCommand>> = listOf(
        listOf("消息页", "消息界面", "消息面板", "私信页", "私信", "消息") to
            QuickCommand(Quick.REPLY, label = "已打开消息"),
        listOf("评论区", "评论") to QuickCommand(Quick.COMMENTS, label = "已打开评论"),
        listOf("收藏") to QuickCommand(Quick.FAVORITE, label = "已收藏"),
        listOf("分享", "转发") to QuickCommand(Quick.SHARE, label = "已打开分享"),
        listOf("关注") to QuickCommand(Quick.FOLLOW, label = "已关注"),
        listOf("搜索") to QuickCommand(Quick.SEARCH, label = "已打开搜索"),
        listOf("点赞", "红心") to QuickCommand(Quick.LIKE, label = "已点赞"),
        listOf("发现页", "发现") to QuickCommand(Quick.TAB, "发现", "已打开发现"),
        listOf("个人中心", "个人页", "我的") to QuickCommand(Quick.TAB, "我", "已打开我的"),
        listOf("首页") to QuickCommand(Quick.TAB, "首页", "已打开首页"),
        listOf("上一页", "上一级", "上一屏") to QuickCommand(Quick.BACK, label = "已返回"),
        listOf("第一页", "主页") to QuickCommand(Quick.MAIN_PAGE, label = "已回主页"),
        listOf("桌面") to QuickCommand(Quick.HOME, label = "已回桌面"),
        listOf("通知栏") to QuickCommand(Quick.NOTIFICATIONS, label = "已打开通知栏"),
    )

    private val OPEN_VERBS = listOf("打开一下", "点开一下", "看一下", "点一下",
        "打开", "开启", "点开", "看看", "看", "点", "进入", "进", "去", "回到", "回")
    private val CLOSE_VERBS = listOf("关掉", "关闭", "退出", "关")

    /** Bare target （消息/评论区/上一页…), no verb needed. */
    private fun targetCommand(n: String): QuickCommand? {
        for ((names, cmd) in TARGETS) if (n in names) return cmd
        return null
    }

    /**
     * Whole-utterance verb+target: 打开消息 / 点一下收藏 / 回到上一页 /
     * 退出评论 / 把这个收藏了 (demonstrative stripped by caller forms).
     */
    private fun verbTargetCommand(n: String): QuickCommand? {
        // 把这个/这条/那个 + target (+了): "把这个收藏了".
        for (pre in listOf("这个", "这条", "那个", "这")) {
            if (n.startsWith(pre)) targetCommand(n.removePrefix(pre))?.let { return it }
        }
        for (verb in CLOSE_VERBS) {
            if (!n.startsWith(verb)) continue
            val rest = n.removePrefix(verb)
            // Closing comments is BACK; closing other targets is ambiguous
            // （取消收藏？) and stays with the model. App close is handled
            // by the caller.
            if (rest in listOf("评论", "评论区")) return QuickCommand(Quick.CLOSE_COMMENTS, label = "已关评论")
            if (rest in listOf("消息", "消息页", "私信", "搜索")) return QuickCommand(Quick.BACK, label = "已返回")
            // Unknown rest may be an app name （关闭抖音）: caller decides.
        }
        for (verb in OPEN_VERBS) {
            if (!n.startsWith(verb)) continue
            val rest = n.removePrefix(verb).removePrefix("一下").removePrefix("个")
            targetCommand(rest)?.let { return it }
        }
        // 音量大点 / 声音小点 / 亮度大一点: noun + direction, no fixed phrase.
        if (n.length <= 8 && ("音量" in n || "声音" in n || "大声" in n || "小声" in n)) {
            if ("大" in n) return QuickCommand(Quick.VOLUME_UP, label = "音量已调大")
            if ("小" in n) return QuickCommand(Quick.VOLUME_DOWN, label = "音量已调小")
        }
        if (n.length <= 8 && ("亮度" in n || "屏幕" in n)) {
            if ("亮" in n || "大" in n) return QuickCommand(Quick.BRIGHTNESS_UP, label = "亮度已调大")
            if ("暗" in n || "小" in n) return QuickCommand(Quick.BRIGHTNESS_DOWN, label = "亮度已调小")
        }
        return null
    }

    /**
     * Adjacent verb+target inside a longer sentence (ASR glued video
     * speech to the command, or filler around it). Adjacency is the
     * guard: 打开…消息 with words between does not match.
     */
    private fun adjacentVerbTarget(n: String): QuickCommand? {
        if (n.length > 24) return null
        if (listOf("查", "热榜", "热搜", "为什么", "多少钱", "谁是", "什么是",
                "怎么", "吗", "讨论", "分析", "总结").any { it in n }) return null
        var best: Pair<Int, QuickCommand>? = null
        for (verb in OPEN_VERBS + CLOSE_VERBS) {
            var at = n.indexOf(verb)
            while (at >= 0) {
                val rest = n.substring(at + verb.length).removePrefix("一下").removePrefix("个")
                for ((names, cmd) in TARGETS) for (name in names) {
                    if (rest.startsWith(name)) {
                        val resolved = if (verb in CLOSE_VERBS) when (cmd.kind) {
                            Quick.COMMENTS -> QuickCommand(Quick.CLOSE_COMMENTS, label = "已关评论")
                            Quick.REPLY, Quick.SEARCH -> QuickCommand(Quick.BACK, label = "已返回")
                            else -> null
                        } else cmd
                        if (resolved != null && (best == null || at < best.first)) best = at to resolved
                    }
                }
                at = n.indexOf(verb, at + 1)
            }
        }
        // Target-first form: 评论区打开 / 消息打开一下.
        if (best == null) for ((names, cmd) in TARGETS) for (name in names) {
            val at = n.indexOf(name)
            if (at >= 0 && n.substring(at + name.length).startsWith("打开")) return cmd
        }
        return best?.second
    }

    /**
     * Match a short screen op that needs no model: swipes, back/home, like,
     * comments, play/pause, volume, screenshot, opening a known app.
     * Only whole-utterance short commands match (plus polite prefixes and
     * repeats like "下滑下滑"), so "下滑到评论区看看热榜" still goes to
     * the model. Null = not a quick command.
     */
    fun quickCommand(text: String): QuickCommand? {
        // Negation guard: 不要下滑 / 我不想看评论 / 别打开抖音 must never
        // execute, but a stray 别 inside other words （特别/区别） must not
        // kill the whole command -- only initial or pre-verb negation.
        val raw = normalize(correctHeard(text))
        if (Regex("^(不要|不想|不用|不许|没想|别)").containsMatchIn(raw) ||
            Regex("(不要|不想|不用|不许|没想|别)(打开|开启|看|点|关|回|去|进|滑|刷|收藏|分享|关注|搜索|评论|消息|下滑|上滑|播放|暂停|点赞)")
                .containsMatchIn(raw)) return null
        var n = raw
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
        if (n.isEmpty() || n.length > 24) return null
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
            "返回", "退回去", "回去", "退回", "返回去", "上一页", "上一级", "回上一页", "回到上一页",
            "回上一级", "回到上一级", "上一屏" -> QuickCommand(Quick.BACK, label = "已返回")
            "回桌面", "回到桌面", "桌面" -> QuickCommand(Quick.HOME, label = "已回桌面")
            "回主页", "回到主页", "主页", "第一页", "回到第一页", "回第一页", "桌面第一页" ->
                QuickCommand(Quick.MAIN_PAGE, label = "已回主页")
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
            "关评论", "关掉评论", "关闭评论", "退出评论", "退出评论区" -> QuickCommand(Quick.CLOSE_COMMENTS, label = "已关评论")
            "暂停", "播放", "暂停播放", "继续播放" -> QuickCommand(Quick.PLAY_PAUSE, label = "已切换播放")
            "音量调大", "调大音量", "声音大一点", "大声点" -> QuickCommand(Quick.VOLUME_UP, label = "音量已调大")
            "音量调小", "调小音量", "声音小一点", "小声点" -> QuickCommand(Quick.VOLUME_DOWN, label = "音量已调小")
            "截图", "截屏" -> QuickCommand(Quick.SCREENSHOT, label = "已截图")
            "打开消息页", "消息页", "私信", "打开私信", "消息界面", "消息面板" ->
                QuickCommand(Quick.REPLY, label = "已打开消息")
            "首页", "打开首页" -> QuickCommand(Quick.TAB, "首页", "已打开首页")
            "发现页", "打开发现", "发现" -> QuickCommand(Quick.TAB, "发现", "已打开发现")
            "我的", "我", "个人页", "打开我的", "个人中心", "打开个人中心" -> QuickCommand(Quick.TAB, "我", "已打开我的")
            "挂断", "挂了吧", "结束通话", "挂电话" -> QuickCommand(Quick.HANGUP, label = "已挂断")
            "锁屏" -> QuickCommand(Quick.LOCK, label = "已锁屏")
            "通知栏", "打开通知栏", "下拉通知" -> QuickCommand(Quick.NOTIFICATIONS, label = "已打开通知栏")
            "快速设置", "控制中心", "快捷开关" -> QuickCommand(Quick.QUICK_SETTINGS, label = "已打开快速设置")
            "手电筒", "打开手电筒", "关手电筒", "关闭手电筒" -> QuickCommand(Quick.FLASHLIGHT, label = "已切换手电筒")
            "静音" -> QuickCommand(Quick.MUTE, label = "已静音")
            "取消静音", "恢复声音" -> QuickCommand(Quick.UNMUTE, label = "已取消静音")
            "亮度调大", "调大亮度", "屏幕亮一点" -> QuickCommand(Quick.BRIGHTNESS_UP, label = "亮度已调大")
            "亮度调小", "调小亮度", "屏幕暗一点" -> QuickCommand(Quick.BRIGHTNESS_DOWN, label = "亮度已调小")
            "下一首", "切歌" -> QuickCommand(Quick.NEXT_TRACK, label = "已切下一首")
            "上一首" -> QuickCommand(Quick.PREV_TRACK, label = "已切上一首")
            "wifi设置", "无线网设置", "打开wifi" -> QuickCommand(Quick.WIFI_SETTINGS, label = "已打开WiFi设置")
            "蓝牙设置", "打开蓝牙设置" -> QuickCommand(Quick.BLUETOOTH_SETTINGS, label = "已打开蓝牙设置")
            "快进" -> QuickCommand(Quick.FAST_FORWARD, label = "已快进")
            "快退", "后退十秒" -> QuickCommand(Quick.REWIND, label = "已快退")
            "长按", "长按屏幕" -> QuickCommand(Quick.LONG_PRESS, label = "已长按")
            "双击", "双击屏幕" -> QuickCommand(Quick.DOUBLE_TAP, label = "已双击")
            "回到顶部", "回顶部", "到顶部" -> QuickCommand(Quick.SCROLL_TOP, label = "已回顶部")
            "删掉", "退格", "删除一个字" -> QuickCommand(Quick.BACKSPACE, label = "已删一字")
            else -> {
                verbTargetCommand(n)?.let { return it }
                val open = QUICK_APPS.keys.firstOrNull { n == "打开$it" || n == "开启$it" || n == "进$it" || n == "去$it" || n == "开$it" }
                val close = QUICK_APPS.keys.firstOrNull {
                    n == "关闭$it" || n == "关掉$it" || n == "退出$it" || n == "关$it" || n == "把${it}关掉" || n == "把${it}关闭"
                }
                val counts = mapOf("两" to 2, "二" to 2, "三" to 3, "四" to 4, "五" to 5)
                val repeatMatch = Regex("^(下滑|上滑|往下滑|往上滑)([两二三四五])次$").matchEntire(n)
                val inputText = listOf("输入", "打字").firstOrNull { n.startsWith(it) && n.length > it.length }
                    ?.let { n.removePrefix(it) }
                // Dynamic app: any short name after 打开/关闭; VoiceCall resolves it
                // against installed launcher apps and falls back to the model if unknown/ambiguous.
                val dynOpen = listOf("打开", "开启", "进", "去", "开").firstOrNull {
                    n.startsWith(it) && n.length in (it.length + 1)..(it.length + 8)
                }?.let { n.removePrefix(it).removeSuffix("页").removeSuffix("界面").removeSuffix("面板") }
                    ?.takeIf { name -> name.isNotEmpty() && name !in setOf("评论", "消息", "搜索", "通知栏", "手电筒", "首页", "发现", "我的") &&
                        listOf("评论", "消息", "搜索", "下滑", "上滑", "点赞", "私信").none { it in name } &&
                        QUICK_APPS.keys.none { name.startsWith(it) && name.length > it.length } }
                val dynClose = listOf("关闭", "关掉", "退出", "关").firstOrNull {
                    n.startsWith(it) && n.length in (it.length + 1)..(it.length + 8)
                }?.let { n.removePrefix(it) }?.takeIf { it.isNotEmpty() }
                when {
                    open != null -> QuickCommand(Quick.OPEN_APP, open, "已打开$open")
                    close != null -> QuickCommand(Quick.CLOSE_APP, close, "已关闭$close")
                    repeatMatch != null -> {
                        val down = repeatMatch.groupValues[1].contains("下")
                        val c = counts[repeatMatch.groupValues[2]] ?: 2
                        QuickCommand(if (down) Quick.SWIPE_NEXT else Quick.SWIPE_PREV,
                            label = (if (down) "已下滑" else "已上滑") + "×" + c, repeat = c)
                    }
                    n == "连滑" -> QuickCommand(Quick.SWIPE_NEXT, label = "已下滑×3", repeat = 3)
                    inputText != null && listOf("密码", "验证码", "口令").none { it in inputText } ->
                        QuickCommand(Quick.INPUT_TEXT, inputText, "已输入")
                    dynOpen != null -> QuickCommand(Quick.OPEN_APP, dynOpen, "已打开$dynOpen")
                    dynClose != null -> QuickCommand(Quick.CLOSE_APP, dynClose, "已关闭$dynClose")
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
        // Merged definite fragments: "打开抖音。向下滑。打开消息。" is
        // three local ops, not a model turn. Only when every segment is
        // a whole quick command; any other segment goes to the model.
        val segments = text.split(Regex("[。！？；;，,、]+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (segments.size > 1) {
            val seqs = segments.map { quickCommand(it) }
            if (seqs.all { it != null }) return seqs.filterNotNull()
        }
        val n = normalize(correctHeard(text))
            .removePrefix("帮我").removePrefix("请你").removePrefix("请")
        for ((app, _) in QUICK_APPS) {
            for (open in listOf("打开$app", "开启$app", "进$app", "去$app", "开$app")) {
                if (!n.startsWith(open) || n.length == open.length) continue
                val rest = n.removePrefix(open).removePrefix("的").removeSuffix("吧")
                    .removeSuffix("一下")
                // 打开抖音消息页 = open Douyin, then messages: the rest is
                // a bare target or verb+target, same decomposition as a
                // standalone command.
                val step = when (rest) {
                    "下滑", "往下滑" -> QuickCommand(Quick.SWIPE_NEXT, label = "已下滑")
                    "上滑", "往上滑" -> QuickCommand(Quick.SWIPE_PREV, label = "已上滑")
                    else -> targetCommand(rest.removePrefix("的"))
                        ?: verbTargetCommand(rest.removePrefix("的"))
                }
                if (step != null) return listOf(
                    QuickCommand(Quick.OPEN_APP, app, "已打开$app"), step)
            }
        }
        // Contextual extraction: ASR rarely returns the exact whole
        // command (video speech glued on, filler around it). Adjacent
        // verb+target only -- scattered words never assemble a command.
        if (n.length <= 24 && listOf("查", "热榜", "热搜", "为什么", "多少钱", "谁是", "什么是")
                .none { it in n }) {
            val app = QUICK_APPS.keys.firstOrNull { it in n }
            val target = adjacentVerbTarget(n) ?: when {
                "往下滑" in n || "下滑" in n || "下一个视频" in n ->
                    QuickCommand(Quick.SWIPE_NEXT, label = "已下滑")
                "往上滑" in n || "上滑" in n || "上一个视频" in n ->
                    QuickCommand(Quick.SWIPE_PREV, label = "已上滑")
                "点赞" in n || "红心" in n -> QuickCommand(Quick.LIKE, label = "已点赞")
                else -> null
            }
            if (target != null) {
                val opensApp = app != null && listOf("打开", "开启", "进", "去", "开").any { it in n }
                return if (opensApp) listOf(
                    QuickCommand(Quick.OPEN_APP, app, "已打开$app"), target)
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
