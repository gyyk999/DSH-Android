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

    /** Strip markdown/code/URLs so TTS reads prose, not symbols. */
    fun cleanForSpeech(md: String): String {
        var s = md
        s = s.replace(Regex("```[\\s\\S]*?```"), "。代码略过，请看屏幕。")
        s = s.replace(Regex("`[^`]*`"), " ")
        s = s.replace(Regex("!\\[[^]]*]\\([^)]*\\)"), " ")
        s = s.replace(Regex("\\[([^]]*)]\\([^)]*\\)"), "$1")
        s = s.replace(Regex("https?://\\S+"), "链接")
        s = s.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        s = s.replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
        s = s.replace(Regex("(?m)^\\s*\\d+[.、)]\\s*"), "")
        s = s.replace(Regex("[*_~>|#]"), "")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }

    /** Split cleaned prose into speakable sentences (keeps the punctuation). */
    fun sentences(text: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (ch in text) {
            cur.append(ch)
            if (ch in "。！？!?；;\n" || (ch == '.' && cur.length > 12)) {
                cur.toString().trim().takeIf { it.isNotEmpty() }?.let(out::add)
                cur.clear()
            } else if (cur.length >= 48 && ch in "，,、") { // breath-sized chunks read more naturally
                cur.toString().trim().takeIf { it.isNotEmpty() }?.let(out::add)
                cur.clear()
            }
        }
        cur.toString().trim().takeIf { it.isNotEmpty() }?.let(out::add)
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
        "好的，", "好的。", "好，", "当然，", "当然可以，", "没问题，", "没问题。", "可以的，",
        "我来帮你", "让我来", "接下来，", "首先，", "总的来说，", "综上所述，",
    )

    /**
     * What the call actually says for one assistant message. A voice agent confirms and
     * reports in one or two short spoken sentences; the full text stays on screen. Long
     * replies are cut to the first two sentences (~90 chars) plus a pointer to the screen,
     * instead of reading an essay while the user is already asking the next thing.
     * Skydive-style agents barely talk: the action/screen is the reply, voice only
     * adds what the screen cannot show.
     */
    fun spokenReply(md: String): String {
        var clean = cleanForSpeech(md)
        if (clean.isBlank()) return ""
        for (f in FILLER_OPENERS) if (clean.startsWith(f)) { clean = clean.removePrefix(f).trimStart(); break }
        clean = clean.replace(Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF\\u2600-\\u27BF\\uFE0F]"), "")
            .replace("→", "到").replace("~", "到").replace("％", "百分之")
            .replace(Regex("(\\d+(?:\\.\\d+)?)%"), "百分之$1")
            .replace(Regex("\\s+"), " ").trim()
        if (clean.length <= SPOKEN_MAX) return clean
        val kept = StringBuilder()
        for (s in sentences(clean).take(2)) {
            if (kept.isNotEmpty() && kept.length + s.length > SPOKEN_MAX) break
            kept.append(s)
            if (kept.length >= SPOKEN_MAX) break
        }
        val head = kept.toString().trim().ifEmpty { clean.take(SPOKEN_MAX) }
        return head + "细节在屏幕上。"
    }

    /** ~20 seconds at most, usually far less; past that the user has stopped listening. */
    const val SPOKEN_MAX = 90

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

    /** Text shaped for a system TTS engine: symbols become words or pauses. */
    fun normalizeForSpeech(text: String): String {
        var s = text
        s = s.replace("Wi-Fi", "WiFi", ignoreCase = true)
            .replace("DSH", "D S H")
            .replace(Regex("(?<![A-Za-z])AI(?![A-Za-z])"), "A I")
            .replace(Regex("(?<![A-Za-z])OK(?![A-Za-z])", RegexOption.IGNORE_CASE), "O K")
            .replace("...", "。").replace("…", "。")
            .replace(Regex("[：:]"), "，")
            .replace(Regex("[（(\\[【]"), "，")
            .replace(Regex("[）)\\]】]"), "，")
            .replace("/", "，")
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

    /** Breath-sized chunks: long sentences split at commas before the engine rushes them. */
    fun speechChunks(text: String): List<String> {
        val out = mutableListOf<String>()
        for (sentence in sentences(normalizeForSpeech(text))) {
            var rest = sentence
            while (rest.length > 32) {
                val cut = rest.take(33).lastIndexOfAny(charArrayOf('，', '、', '；', ';', ' '))
                if (cut < 12) break
                out += rest.substring(0, cut + 1).trim()
                rest = rest.substring(cut + 1).trim()
            }
            if (rest.isNotBlank()) out += rest
        }
        return out
    }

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
