package app.tsukumo.live.webrtc

import app.tsukumo.live.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialAudioGateEdgeTest {
    private val wake = palabraActivacion(BuildConfig.WAKE_WORD)

    @Test
    fun `empty and punctuated transcript closes complete words and covers verdict paths`() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("", "", complete = false)
        gate.onUserTranscriptDelta(null, "", complete = true)
        assertNull(gate.doubtDeadlineMs())
        assertFalse(gate.isOpen())

        gate.onUserTranscriptDelta("t1", "hola!", complete = false)
        gate.onUserTranscriptDelta("t1", " amigo", complete = false)
        gate.onUserTranscriptDelta("t1", " ¿viste?", complete = false)
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript("mama! amigo ¿viste?"))
    }

    @Test
    fun `a muted active response is not audible and does not block closures`() {
        val gate = TrialAudioGate({ 0L })
        gate.onAudioStart("a")
        gate.onNotAddressed()
        assertTrue(gate.isResponseMuted())
        assertFalse(gate.hasActiveResponse())
        assertFalse(gate.isOpen())
        gate.onAudioStop("a")
        assertFalse(gate.isResponseMuted())
    }

    @Test
    fun `calling jarvis again after it is latched keeps the gates open`() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Oye $wake")
        gate.onUserTranscriptDelta("t1", " otra vez $wake")
        gate.onRealFunction()
        gate.onRealFunction()
        assertTrue(gate.isOpen())
        assertTrue(gate.passed())
        assertEquals(1, gate.openedByCall())
    }

    @Test
    fun `a second audio start after a doubt opens without extra discarded responses`() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        assertEquals(TrialAudioGate.AudioStart.DOUBT, gate.onAudioStart("a"))
        now = 700L
        assertTrue(gate.onDoubtDeadline())
        assertTrue(gate.isOpen())
        assertEquals(TrialAudioGate.AudioStart.OPEN, gate.onAudioStart("b"))
        assertEquals(1, gate.openedByDoubt())
        gate.onAudioStop("b")
        assertTrue(gate.passed())
    }

    @Test
    fun `normalization strips combining marks and keeps higher codepoints`() {
        assertEquals(listOf("mama", "auto"), normalizeWords("Mamá, auto"))
        assertEquals(listOf("a", "b"), normalizeWords("a\u0483b"))
        assertEquals(listOf("jarvis"), normalizeWords("JÁRVÍS"))
    }

    @Test
    fun `edit distance rejects two edits early and accepts one edit candidates`() {
        assertFalse(isCallingTsukumo("jarbisx que hora", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("jaxxvis que hora", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("jarvs que hora", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("jarviis que hora", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("jar", wakeName = "jarvis"))
    }

    @Test
    fun `transcript verdicts cover the closing punctuation branch`() {
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("hola", lastWordComplete = false))
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("hola!", lastWordComplete = false))
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript("prende amigo vecino"))
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("oye"))
    }
}
