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
        " Voice call: reply with ONE short spoken answer only, no second screen version," +
        " no headings, bullets or field labels. Tiers: action = 1 brief sentence" +
        " (say the process briefly, e.g. opening, then done); greeting/simple = 1-2 sentences;" +
        " person/topic lookup = 3-5 sentences; list = key points only" +
        " (rankings top 3, short lists complete, steps = total+first+last)." +
        " Result first, one idea per sentence, like a person talking, no service-desk phrases," +
        " identity/purpose merged into one brief paragraph." +
        " Reply in Chinese only, no English sentences; Tencent Hunyuan read as Chinese," +
        " DSH and AI as letters; numbers in spoken Chinese."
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
