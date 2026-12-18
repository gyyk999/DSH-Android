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
    fun cleanForSpeech(md: String): String {
        var s = md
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
        s = s.replace(Regex("[*_~#]"), "")
        s = s.replace(Regex("\\s+"), " ")
        s = s.replace(Regex("([。！？!?；;])\\1+"), "$1")
        s = s.replace(Regex("。([，。！？!?；;])"), "$1")
        return s.trim().trimStart('。', '，', ' ')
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
    fun isEcho(heard: String, speaking: String): Boolean {
        val h = normalize(heard); val s = normalize(speaking)
        if (h.isEmpty() || s.isEmpty()) return false
        if (s.contains(h) || h.contains(s)) return true
        val shared = h.count { it in s }
        return shared.toFloat() / h.length >= 0.8f
    }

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
            .replace("还有什么可以帮你的吗", "还要弄别的吗")
            .replace("还有什么需要帮助的吗", "还要弄别的吗")
            .replace(Regex("^第[一二三四五六七八九十\\d]+[，,、]\\s*"), "")
            .replace(Regex("\\s+"), " ").trim()
        return s
    }

    /**
     * What the call actually says for one assistant message, Skydive-style:
     * the action/screen is the reply, voice only confirms the result and asks
     * the next thing if there is one. One or two short spoken sentences in
     * plain words; the full written reply stays on screen. Meta-leads
     * ("以下是…"), formal scaffolding ("已为您…", "您") and long asides are
     * dropped or reworded instead of read aloud like a document.
     */
    fun spokenReply(md: String): String {
        var clean = cleanForSpeech(md)
        if (clean.isBlank()) return ""
        // Paired surrogates only: the unpaired class also matched fullwidth
        // commas, which silently ate every breath pause in the reply.
        clean = clean.replace(Regex("[\\uD83C-\\uDBFF][\\uDC00-\\uDFFF]|[\\u2600-\\u27BF\\uFE0F]"), "")
            .replace("→", "到").replace("~", "到").replace("％", "百分之")
            .replace(Regex("(\\d+(?:\\.\\d+)?)%"), "百分之$1")
            // Long parenthetical asides are for reading, not listening.
            .replace(Regex("[（(][^）)]{13,}[）)]"), "")
            .replace(Regex("\\s+"), " ").trim()
        val parts = sentences(clean)
            .filterNot { part -> META_LEADS.any { part.startsWith(it) } }
            .map { colloquial(it) }
            .filter { it.any { c -> c.isLetterOrDigit() } }
            .filterNot { it.contains("希望这能帮到你") || it.contains("希望对你有帮助") }
        if (parts.isEmpty()) return ""
        val kept = mutableListOf(parts[0])
        // A short second sentence earns its place when it is the question or
        // the result; a second explanation sentence does not.
        if (parts.size > 1) {
            val second = parts[1]
            val secondIsPoint = second.endsWith("？") || second.endsWith("?") ||
                (parts.size == 2 && second.length <= 24)
            if (secondIsPoint && kept[0].length + second.length <= SPOKEN_MAX) kept += second
        }
        var spoken = kept.joinToString("")
        val dropped = parts.size > kept.size
        if (spoken.length > SPOKEN_MAX) {
            val head = spoken.take(SPOKEN_MAX)
            val cut = head.lastIndexOfAny(charArrayOf('，', '、', '；', ';', '。'))
            spoken = (if (cut >= 24) head.substring(0, cut) else head).trimEnd('，', '、', '；', ';') + "。"
            return spoken + "剩下的看屏幕。"
        }
        if (!spoken.endsWith("。") && !spoken.endsWith("！") && !spoken.endsWith("？") &&
            !spoken.endsWith("!") && !spoken.endsWith("?")) spoken += "。"
        // Only point at the screen when real content was left behind, and
        // never after a question the user is meant to answer.
        if (dropped && clean.length > 110 && !spoken.endsWith("？") && !spoken.endsWith("?")) {
            spoken += "剩下的看屏幕。"
        }
        return spoken
    }

    /** Two short spoken sentences at most; past that the user has stopped listening. */
    const val SPOKEN_MAX = 72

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
        if (n.length < 2 || isNoiseUtterance(partial)) return false
        return speakingTexts.none { isEcho(partial, it) }
    }

    /** Echo against everything queued to be read, not just the sentence playing now. */
    fun isEchoOfAny(heard: String, speakingTexts: List<String>): Boolean =
        speakingTexts.any { isEcho(heard, it) }


    // ---- System-voice tuning: pick the least robotic installed voice and
    // shape rate/pitch/pauses per chunk instead of one flat read-out ----

    data class SpeechProsody(val rate: Float, val pitch: Float, val pauseAfterMs: Long)

    /**
     * Score an installed Chinese voice. Quality dominates, so a very-high
     * network voice beats a merely high offline one; at equal quality the
     * offline voice wins (no mid-call stall). Not-installed voices are
     * effectively excluded.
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
        if (networkRequired) score -= 150
        if (notInstalled) score -= 10_000
        score -= (latency / 10).coerceIn(0, 100)
        return score
    }

    /** Text shaped for a TTS engine: symbols become words or pauses. */
    fun normalizeForSpeech(text: String): String {
        var s = text
        s = s.replace("Wi-Fi", "WiFi", ignoreCase = true)
            .replace("DSH", "D S H")
            .replace(Regex("(?<![A-Za-z])AI(?![A-Za-z])"), "A I")
            .replace(Regex("(?<![A-Za-z])OK(?![A-Za-z])", RegexOption.IGNORE_CASE), "O K")
            .replace("...", "。").replace("…", "。")
            .replace(Regex("(\\d):(\\d)"), "$1点$2")
            .replace(Regex("[：:]"), "，")
            .replace(Regex("[（(\\[【]"), "，")
            .replace(Regex("[）)\\]】]"), "，")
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
        "可以", "需要", "还要", "接着", "另外", "把", "让",
    )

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
                val window = rest.take(CHUNK_MAX + 1)
                var cut = window.lastIndexOfAny(charArrayOf('，', '、', '；', ';', ' '))
                if (cut < 10) {
                    // No clause mark in reach: cut before a breath-starter word
                    // nearest the middle, else hard-cut without splitting a
                    // number or an English word.
                    var best = -1
                    for (word in BREATH_STARTERS) {
                        var at = rest.indexOf(word, 10)
                        while (at in 10..CHUNK_MAX) {
                            if (best < 0 || kotlin.math.abs(at - 18) < kotlin.math.abs(best - 18)) best = at
                            at = rest.indexOf(word, at + 1)
                        }
                    }
                    cut = if (best > 0) best - 1 else {
                        var hard = CHUNK_MAX
                        while (hard > 12 && rest[hard - 1].isLetterOrDigit() && rest[hard].isLetterOrDigit() &&
                            (rest[hard - 1].code < 128 || rest[hard].code < 128)) hard--
                        hard - 1
                    }
                }
                raw += rest.substring(0, cut + 1).trim()
                rest = rest.substring(cut + 1).trim()
            }
            if (rest.isNotBlank()) raw += rest
        }
        val out = mutableListOf<String>()
        for (chunk in raw) {
            val prev = out.lastOrNull()
            if (prev != null && chunk.length < 6 && prev.length + chunk.length <= CHUNK_MAX + 8 &&
                !prev.endsWith("。") && !prev.endsWith("？") && !prev.endsWith("！")) {
                out[out.lastIndex] = prev + chunk
            } else {
                out += chunk
            }
        }
        // A tiny opener merges forward rather than being read alone.
        if (out.size > 1 && out[0].length < 6 && out[0].length + out[1].length <= CHUNK_MAX + 8) {
            out[1] = out[0] + out[1]
            out.removeAt(0)
        }
        return out
    }

    /** One breath: long enough to sound like speech, short enough to stream. */
    const val CHUNK_MAX = 24

    /** Slightly slower and warmer than the engine default, lifted for questions. */
    fun prosodyFor(chunk: String): SpeechProsody {
        val trimmed = chunk.trim()
        val pause = when {
            trimmed.endsWith("？") || trimmed.endsWith("?") -> 220L
            trimmed.endsWith("！") || trimmed.endsWith("!") -> 200L
            trimmed.endsWith("。") -> 180L
            trimmed.endsWith("；") || trimmed.endsWith(";") -> 140L
            trimmed.endsWith("，") || trimmed.endsWith(",") || trimmed.endsWith("、") -> 90L
            else -> 120L
        }
        return when {
            trimmed.endsWith("？") || trimmed.endsWith("?") -> SpeechProsody(0.95f, 1.04f, pause)
            trimmed.endsWith("！") || trimmed.endsWith("!") -> SpeechProsody(0.97f, 1.02f, pause)
            trimmed.length <= 8 -> SpeechProsody(0.98f, 1.0f, pause)
            trimmed.length >= 28 -> SpeechProsody(0.92f, 0.98f, pause)
            else -> SpeechProsody(0.94f, 0.98f, pause)
        }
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

    private const val WAVE_BARS = "▁▂▃▄▅▆▇█"

    /**
     * One frame of the speaking wave for the island chip: 7 block bars, a peak travelling across
     * them as [frame] advances, taller with [level]. The chip's short text is all a promoted
     * ongoing notification can animate, so the wave is text re-posted a few times a second.
     */
    fun wave(level: Float, frame: Int): String {
        val amp = (level * 3.2f).coerceIn(0.18f, 1f)
        return buildString {
            for (i in 0 until 7) {
                val phase = ((i + frame) % 7) / 6f
                val shape = 1f - kotlin.math.abs(phase * 2f - 1f)
                val h = (0.15f + 0.85f * shape * amp).coerceIn(0f, 1f)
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
