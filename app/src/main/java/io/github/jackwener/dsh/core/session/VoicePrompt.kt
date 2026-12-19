package io.github.jackwener.dsh.core.session

/**
 * Marker + dual-channel instruction appended to voice utterances.
 * The full instruction is sent once per call/session; later utterances carry
 * only [MARKER] (the instruction stays in context), so a call does not pay
 * the full prompt on every sentence. Everything user-facing (bubble, title,
 * copy, queue, draft, classification) strips from the marker on.
 */
object VoicePrompt {
    const val MARKER = "\n[voice]"
    const val FULL = MARKER +
        " Dual-channel reply: spoken summary, blank line, then full screen detail." +
        " Spoken: 3-5 sentences, result first, formal but natural; person = identity/work/why known," +
        " topic = conclusion/cause/impact; rankings top 3, short lists complete, steps = total+first+last;" +
        " trivial action = 1 sentence; numbers in spoken Chinese."
    const val SHORT = MARKER

    private val LEGACY = "\n（语音通话中，双通道回复："

    /** Whether [text] is a voice-call utterance (carries the marker/legacy suffix). */
    fun isVoice(text: String): Boolean = MARKER in text || LEGACY in text

    /** The user's own words, without the voice instruction (new or legacy long form). */
    fun strip(text: String): String {
        val cut = listOf(text.indexOf(MARKER), text.indexOf(LEGACY))
            .filter { it >= 0 }.minOrNull() ?: return text
        return text.substring(0, cut).trimEnd()
    }
}
