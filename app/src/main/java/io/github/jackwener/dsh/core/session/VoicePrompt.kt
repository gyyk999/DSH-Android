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
        " Dual-channel reply: spoken part, blank line, then screen part." +
        " Greeting/casual/simple question: spoken = 1-2 short colloquial sentences, like a person" +
        " talking, no service-desk phrases (e.g. greeting -> hello, I am DSH, an assistant running" +
        " on your phone, just say what you need); screen = same natural prose, slightly fuller." +
        " Identity/purpose: one brief summary paragraph in each version, never labelled bullets" +
        " (no identity/location/purpose split). Lists only when asked or content is a list." +
        " Substantive answer: spoken 3-5 sentences, result first, formal but natural;" +
        " person = identity/work/why known, topic = conclusion/cause/impact;" +
        " rankings top 3, short lists complete, steps = total+first+last;" +
        " trivial action = 1 sentence; numbers in spoken Chinese."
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
