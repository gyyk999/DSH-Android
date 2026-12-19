package io.github.jackwener.dsh.core.session

/**
 * Marker + single spoken-reply instruction appended to voice utterances.
 * Calls have ONE version only (Evan, 2026-12-19): the reply itself is the
 * spoken answer, shown on screen as-is -- no oral/screen dual channel.
 * Full instruction once per call/session; later only [MARKER].
 * Everything user-facing (bubble, title, copy, queue, draft,
 * classification) strips from the marker on.
 */
object VoicePrompt {
    const val MARKER = "\n[voice]"
    const val FULL = MARKER +
        " Voice call: ONE short spoken answer in Chinese, no second version," +
        " no headings/bullets/labels/links. The user already heard a receipt;" +
        " never narrate process. Confirm only important results (sent/done/" +
        " failed) in one short sentence; visible navigation needs no report." +
        " Answer the question directly in the first sentence, then a brief" +
        " summary with a few examples ending in 等 when listing; never list" +
        " everything, never end by asking whether to continue, never open" +
        " with 主要包括. Simple: 1-2 sentences; lookup: brief summary." +
        " Keep meaning, drop anything not speakable, sound like a person."
    const val SHORT = MARKER

    private val LEGACY = "\n（语音通话中，双通道回复："

    /** Whether [text] is a voice-call utterance (carries the marker/legacy suffix). */
    fun isVoice(text: String): Boolean = MARKER in text || LEGACY in text

    /** The user's own words, without the voice instruction (new or legacy long form). */
    fun strip(text: String): String {
        // Engine-generated titles flatten the newline to a space
        // ("你好 [voice] Dual-channel..."), so cut at the bare marker too.
        val cut = listOf(text.indexOf(MARKER), text.indexOf("[voice]"), text.indexOf(LEGACY),
            text.indexOf("（语音通话中"))
            .filter { it >= 0 }.minOrNull() ?: return text
        return text.substring(0, cut).trimEnd()
    }
}
