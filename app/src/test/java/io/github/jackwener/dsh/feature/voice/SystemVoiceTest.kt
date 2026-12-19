package io.github.jackwener.dsh.feature.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class SystemVoiceTest {
    @Test fun errorNames() {
        assertEquals("NO_MATCH", SystemVoice.errorName(7))
        assertEquals("RECOGNIZER_BUSY", SystemVoice.errorName(8))
        assertEquals("INSUFFICIENT_PERMISSIONS", SystemVoice.errorName(9))
        assertEquals("UNKNOWN", SystemVoice.errorName(999))
    }

    @Test fun xiaomiComponent() {
        assertEquals("com.xiaomi.mibrain.speech", SystemVoice.XIAOMI.packageName)
        assertEquals("com.xiaomi.mibrain.speech.asr.AsrService", SystemVoice.XIAOMI.className)
    }
}
