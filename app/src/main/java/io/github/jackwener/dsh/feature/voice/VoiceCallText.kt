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
}
