package io.github.jackwener.dsh.core.session

/**
 * Marker + voice-call instruction appended to voice utterances.
 * The reply is shown on screen and read aloud as written (Evan,
 * 2026-12-20): no oral version, no spoken summary.
 * Full instruction once per call/session; later only [MARKER].
 * Everything user-facing (bubble, title, copy, queue, draft,
 * classification) strips from the marker on.
 */
object VoicePrompt {
    const val MARKER = "\n[voice]"
    const val FULL = MARKER +
        " Voice call: answer normally in Chinese. Your reply is shown on" +
        " screen and read aloud exactly as written; there is no separate" +
        " oral version. The user already heard a receipt; never narrate" +
        " process. Confirm only important results (sent/done/failed);" +
        " visible navigation needs no report."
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
