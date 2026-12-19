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
        " Dual-channel reply: spoken part, blank line, then screen part. Keep the two separate." +
        " Spoken tiers: action done = 1 sentence; greeting/casual/simple = 1-2 short colloquial" +
        " sentences; person/topic lookup = 3-5 sentences; list = key points only." +
        " Result first, one idea per sentence, whole sentences, natural pauses, like a person talking," +
        " no service-desk phrases, no labelled bullets or field labels in either part" +
        " (identity/purpose merged into one brief paragraph; lists only when asked or content is a list)." +
        " Person = identity/work/why known, topic = conclusion/cause/impact;" +
        " rankings top 3, short lists complete, steps = total+first+last." +
        " Screen part: same content in natural prose, fuller detail after the spoken part." +
        " Read Tencent Hunyuan as Chinese, DSH and AI as letters; numbers in spoken Chinese."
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
