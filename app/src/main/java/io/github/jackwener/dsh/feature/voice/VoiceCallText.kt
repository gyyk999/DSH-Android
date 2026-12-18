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
            } else if (cur.length >= 90 && ch in "，,、") {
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
