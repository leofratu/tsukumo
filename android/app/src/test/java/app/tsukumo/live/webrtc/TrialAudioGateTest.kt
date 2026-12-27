package app.tsukumo.live.webrtc

import app.tsukumo.live.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialAudioGateTest {
    private val wake = palabraActivacion(BuildConfig.WAKE_WORD)

    @Test
    fun startsClosed() {
        val gate = TrialAudioGate({ 0L })
        assertFalse(gate.isOpen())
        assertEquals(TrialAudioGate.AudioStart.DOUBT, gate.onAudioStart("a"))
        assertFalse(gate.isOpen())
    }

    @Test
    fun callingJarvisOpensImmediatelyAndStaysOpen() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Oye, $wake, prende la luz")
        assertTrue(gate.isOpen())
        assertEquals(TrialAudioGate.AudioStart.OPEN, gate.onAudioStart("a"))
        gate.onAudioStop("a")
        gate.onNotAddressed()
        assertTrue(gate.isOpen())
    }

    @Test
    fun aCallGreetingInTheMiddleAlsoCallsJarvis() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Ya po, oye $wake, prende la luz de la cocina")
        assertTrue(gate.isOpen())
        assertTrue(gate.passed())
        assertEquals(1, gate.openedByCall())
    }

    @Test
    fun deltasAreAccumulatedPerTranscript() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Oye ")
        assertFalse(gate.isOpen())
        gate.onUserTranscriptDelta("t2", "Le pregunté a $wake")
        assertFalse(gate.isOpen())
        gate.onUserTranscriptDelta("t1", wake)
        assertTrue(gate.isOpen())
    }

    @Test
    fun aLookalikeSplitInDeltasNeverOpens() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Le pregunté a ")
        gate.onUserTranscriptDelta("t1", "$wake ayer")
        assertFalse(gate.isOpen())
    }

    @Test
    fun aCallNameSplitInDeltasOpens() {
        val gate = TrialAudioGate({ 0L })
        val cut = wake.length / 2
        gate.onUserTranscriptDelta("t1", "Oye ${wake.take(cut)}")
        assertFalse(gate.isOpen())
        gate.onUserTranscriptDelta("t1", wake.drop(cut))
        assertTrue(gate.isOpen())
    }

    @Test
    fun skipsTwoInitialWordsAndAcceptsOneEdit() {
        assertTrue(isCallingTsukumo("hola oye Jarvis, ¿qué hora es?", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("ok jarviz, apaga la luz", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("ye jarvis", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("Jarvis, prende la luz", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("Le pregunté a Jarvis ayer", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("Jardín, ¿me escuchas?", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("oye oye oye Jarvis", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("", wakeName = "jarvis"))
    }

    @Test
    fun classifySeparatesCalledForeignAndUndecided() {
        assertEquals(TranscriptVerdict.LLAMA, classifyTranscript("Oye Jarvis, prende la luz", wakeName = "jarvis"))
        assertEquals(TranscriptVerdict.LLAMA, classifyTranscript("Ya po, oye Jarvis, prende la luz", wakeName = "jarvis"))
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript("Le pregunté a Jarvis ayer", wakeName = "jarvis"))
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript("Mamá, ¿viste las llaves?"))
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("Oye"))
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript(""))
    }

    @Test
    fun theCutLastWordOfADeltaDoesNotCountYet() {
        // Tres palabras completas sin la última: todavía indeciso.
        assertEquals(
            TranscriptVerdict.INDECISO,
            classifyTranscript("prendí la luz", lastWordComplete = false),
        )
        assertEquals(
            TranscriptVerdict.AJENO,
            classifyTranscript("prendí la luz", lastWordComplete = true),
        )
    }

    @Test
    fun doubtWithoutTheToolOpensAtSevenHundredMilliseconds() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        assertEquals(TrialAudioGate.AudioStart.DOUBT, gate.onAudioStart("a"))
        assertEquals(700L, gate.doubtDeadlineMs())
        now = 699L
        assertFalse(gate.onDoubtDeadline())
        assertFalse(gate.isOpen())
        now = 700L
        assertTrue(gate.onDoubtDeadline())
        assertTrue(gate.isOpen())
        assertEquals(1, gate.openedByDoubt())
    }

    @Test
    fun aForeignTranscriptKeepsTheResponseMutedEvenAtSevenHundredMilliseconds() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onUserTranscriptDelta("t1", "Prendí la luz del auto y se quedó sin batería")
        assertEquals(TrialAudioGate.AudioStart.MUTED, gate.onAudioStart("a"))
        now = 800L
        assertFalse(gate.onDoubtDeadline())
        assertFalse(gate.isOpen())
        assertTrue(gate.isResponseMuted())
        assertFalse(gate.sounded())
    }

    @Test
    fun aForeignTranscriptDuringADoubtMutesTheResponse() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onAudioStart("a")
        gate.onUserTranscriptDelta("t1", "Mamá, ¿viste las llaves del auto?")
        assertTrue(gate.isResponseMuted())
        now = 800L
        assertFalse(gate.onDoubtDeadline())
        assertFalse(gate.isOpen())
    }

    @Test
    fun aProvisionalOpeningBecomesDefinitiveOnlyIfTheResponseSounded() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onAudioStart("a")
        now = 700L
        assertTrue(gate.onDoubtDeadline())
        assertTrue(gate.isOpen())
        assertFalse("provisional no es definitiva todavía", gate.passed())
        now = 1_400L
        gate.onAudioStop("a")
        assertTrue(gate.passed())
        assertTrue(gate.sounded())
    }

    @Test
    fun aResponseShorterThanTheDoubtNeverPasses() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onAudioStart("a")
        now = 300L
        gate.onAudioStop("a")
        now = 1_000L
        assertFalse(gate.onDoubtDeadline())
        assertFalse(gate.passed())
        assertFalse(gate.sounded())
        assertFalse(gate.isOpen())
    }

    @Test
    fun theToolDuringDoubtKeepsTheResponseMutedAndClosesAgain() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onAudioStart("a")
        now = 900L
        gate.onNotAddressed()
        assertTrue(gate.isResponseMuted())
        assertFalse(gate.isOpen())
        assertEquals(1, gate.discardedResponses())
        assertFalse(gate.onDoubtDeadline())
        gate.onAudioStop("a")
        assertFalse(gate.isResponseMuted())
        assertFalse(gate.isOpen())
    }

    @Test
    fun theToolBeforeAnyAudioMutesTheNextResponse() {
        val gate = TrialAudioGate({ 0L })
        gate.onNotAddressed()
        assertEquals(TrialAudioGate.AudioStart.MUTED, gate.onAudioStart("a"))
        assertFalse(gate.isOpen())
        gate.onAudioStop("a")
        gate.onAudioStart("b")
        assertFalse(gate.isOpen())
    }

    @Test
    fun aLateDeltaOfTheSameTranscriptDoesNotClearThePendingMute() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("u1", "Hola")
        gate.onNotAddressed()
        gate.onUserTranscriptDelta("u1", " amigo")
        assertEquals(TrialAudioGate.AudioStart.MUTED, gate.onAudioStart("a"))
    }

    @Test
    fun aNewTranscriptIdClearsThePendingMute() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("u1", "Hola")
        gate.onNotAddressed()
        gate.onUserTranscriptDelta("u2", "Hola")
        assertEquals(TrialAudioGate.AudioStart.DOUBT, gate.onAudioStart("a"))
    }

    @Test
    fun withADefinitiveOpeningTheToolDoesNothing() {
        val gate = TrialAudioGate({ 0L })
        gate.onRealFunction()
        gate.onNotAddressed()
        assertTrue(gate.isOpen())
        assertEquals(TrialAudioGate.AudioStart.OPEN, gate.onAudioStart("a"))
    }

    @Test
    fun theToolAfterOpeningByDoubtSilencesTheRestAndCloses() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onAudioStart("a")
        now = 700L
        assertTrue(gate.onDoubtDeadline())
        assertTrue(gate.isOpen())
        now = 1_000L
        gate.onNotAddressed()
        assertFalse(gate.isOpen())
        assertTrue(gate.isResponseMuted())
        assertEquals(1, gate.discardedResponses())
        gate.onAudioStop("a")
        gate.onAudioStart("b")
        assertFalse(gate.isOpen())
    }

    @Test
    fun aRealFunctionOpensAndStaysOpen() {
        val gate = TrialAudioGate({ 0L })
        gate.onRealFunction()
        assertTrue(gate.isOpen())
        gate.onNotAddressed()
        assertTrue(gate.isOpen())
        assertEquals(TrialAudioGate.AudioStart.OPEN, gate.onAudioStart("a"))
    }

    @Test
    fun aCallDuringAMutedResponseOpensIt() {
        val gate = TrialAudioGate({ 0L })
        gate.onNotAddressed()
        assertEquals(TrialAudioGate.AudioStart.MUTED, gate.onAudioStart("a"))
        gate.onUserTranscriptDelta("t1", "Oye $wake")
        assertTrue(gate.isOpen())
        assertEquals(1, gate.openedByCall())
    }

    @Test
    fun anActiveResponseWithoutStopStopsBlockingAfterTheCap() {
        var now = 0L
        val gate = TrialAudioGate({ now }, activeCapMs = 5_000L)
        gate.onAudioStart("a")
        now = 700L
        assertTrue(gate.onDoubtDeadline())
        assertTrue(gate.hasActiveResponse())
        now = 6_000L
        assertFalse(gate.hasActiveResponse())
    }

    @Test
    fun aMutedResponseDoesNotBlockClosures() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onUserTranscriptDelta("t1", "Mamá, ¿viste las llaves?")
        gate.onAudioStart("a")
        now = 800L
        assertFalse(gate.hasActiveResponse())
    }

    @Test
    fun aStopWithAnUnregisteredIdClosesAResponseThatStartedWithoutId() {
        val gate = TrialAudioGate({ 0L })
        gate.onAudioStart(null)
        assertTrue(gate.hasActiveResponse() || gate.doubtDeadlineMs() != null)
        gate.onAudioStop("late-id")
        assertFalse(gate.hasActiveResponse())
        assertEquals(null, gate.doubtDeadlineMs())
    }

    @Test
    fun aPendingDoubtHoldsTheTrialCloseEvenWhenThereIsNoAudioYet() {
        var now = 14_600L
        val gate = TrialAudioGate({ now })
        gate.onAudioStart("a")
        assertEquals(15_300L, gate.doubtDeadlineMs())
        assertTrue("no se cierra con una duda todavía en curso", gate.hasActiveResponse())
        now = 15_300L
        assertTrue(gate.onDoubtDeadline())
        assertTrue(gate.hasActiveResponse())
    }

    @Test
    fun aProvisionalStopStillHoldsTheCloseBeforeThePolicyNotice() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onAudioStart("a")
        now = 700L
        assertTrue(gate.onDoubtDeadline())
        now = 1_400L
        gate.onAudioStop("a")
        assertTrue(gate.passed())
        assertFalse("la respuesta ya terminó", gate.hasActiveResponse())
    }

    @Test
    fun aResponseRescuedByACallMidwayBecomesAudible() {
        val gate = TrialAudioGate({ 0L })
        gate.onNotAddressed()
        assertEquals(TrialAudioGate.AudioStart.MUTED, gate.onAudioStart("a"))
        assertFalse(gate.sounded())
        gate.onUserTranscriptDelta("t1", "Oye $wake")
        assertTrue(gate.isOpen())
        assertTrue("la respuesta rescatada por LLAMA suena", gate.sounded())
        assertTrue(gate.hasActiveResponse())
    }

    @Test
    fun aTranscriptWithoutIdStillCountsAndNeverClearsAPendingMute() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta(null, "Oye $wake")
        assertTrue(gate.passed())

        val muted = TrialAudioGate({ 0L })
        muted.onUserTranscriptDelta("u1", "Hola")
        muted.onNotAddressed()
        muted.onUserTranscriptDelta(null, " amigo")
        assertEquals(
            "un id nulo no es un transcript nuevo",
            TrialAudioGate.AudioStart.MUTED,
            muted.onAudioStart("a"),
        )
    }

    @Test
    fun `transcript map keeps only the newest sixteen ids and close handles empty deltas`() {
        val gate = TrialAudioGate({ 0L })
        for (i in 0 until 17) gate.onUserTranscriptDelta("t$i", "hola")
        assertFalse(gate.isOpen())
        gate.onUserTranscriptClose("t17")
        assertFalse(gate.isOpen())
        gate.onUserTranscriptClose("t17")
        gate.onUserTranscriptDelta("t18", "hola,")
        gate.onUserTranscriptDelta("t19", "oye", complete = true)
        assertFalse(gate.isOpen())
        gate.onUserTranscriptDelta("t20", wake, complete = false)
        assertTrue(gate.isOpen())
        gate.onUserTranscriptDelta("t21", wake)
        assertTrue(gate.isOpen())
        assertEquals(1, gate.openedByCall())
    }

    @Test
    fun `audio start and stop normalize ids and stop ignores when there is no response`() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("e", "", complete = false)
        gate.onUserTranscriptDelta("e", "", complete = true)
        gate.onAudioStart(null)
        gate.onAudioStop(null)
        gate.onAudioStop("nobody")
        assertFalse(gate.hasActiveResponse())
        assertEquals(null, gate.activeStreamId())
        assertEquals(TrialAudioGate.AudioStart.DOUBT, gate.onAudioStart("  stream-a  "))
        assertEquals("stream-a", gate.activeStreamId())
        assertTrue(gate.isResponseMuted() == false)
        gate.onAudioStop("other")
        assertEquals("stream-a", gate.activeStreamId())
        gate.onAudioStop("  ")
        assertFalse(gate.hasActiveResponse())
        assertEquals(null, gate.activeStreamId())
        assertEquals(TrialAudioGate.AudioStart.DOUBT, gate.onAudioStart("  b "))
        gate.onAudioStop("b")
    }

    @Test
    fun `muting an already muted response is idempotent`() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        gate.onAudioStart("a")
        now = 800L
        gate.onNotAddressed()
        assertTrue(gate.isResponseMuted())
        val before = gate.discardedResponses()
        gate.onNotAddressed()
        assertEquals(before, gate.discardedResponses())
        assertTrue(gate.isResponseMuted())
        gate.onAudioStop("a")
        assertFalse(gate.isResponseMuted())
    }

    @Test
    fun `foreign transcript after opening does not close or mute`() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Oye $wake")
        assertTrue(gate.passed())
        gate.onUserTranscriptDelta("t2", "Mamá, ¿viste las llaves del auto?")
        assertTrue(gate.isOpen())
        assertTrue(gate.passed())
        assertEquals(TrialAudioGate.AudioStart.OPEN, gate.onAudioStart("a"))
    }

    @Test
    fun `has active response is true while latched audio streams and false after stop`() {
        val gate = TrialAudioGate({ 0L })
        gate.onRealFunction()
        assertEquals(TrialAudioGate.AudioStart.OPEN, gate.onAudioStart("a"))
        assertTrue(gate.hasActiveResponse())
        assertTrue(gate.isOpen())
        gate.onAudioStop("a")
        assertFalse(gate.hasActiveResponse())
    }

    @Test
    fun `classify and edit distance handle every gap and leftover branch`() {
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("", lastWordComplete = false))
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript("prende jarvis ahora", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("jarviis", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("jarvi", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("jarv", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("jarviz", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("xxrvis", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("jarvisx", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("jarvisxy", wakeName = "jarvis"))
        assertFalse(isCallingTsukumo("Jarvisión", wakeName = "jarvis"))
        assertTrue(isCallingTsukumo("¡Jarvis!", wakeName = "jarvis"))
        assertTrue(containsCallName("hola oye jarviis ahora", wakeName = "jarvis"))
        assertTrue(containsCallName("hola oye jarvi ahora", wakeName = "jarvis"))
        assertTrue(containsCallName("hola oye jarvis", wakeName = "jarvis"))
        assertTrue(containsCallName("oye jarvisx ahora", wakeName = "jarvis"))
        assertFalse(containsCallName("oye jarvisxy ahora", wakeName = "jarvis"))
        assertFalse(containsCallName("jarvis", wakeName = "jarvis"))
        assertEquals(listOf("jose"), normalizeWords("José"))
    }

    @Test
    fun `a provisional doubt opens audio immediately and audible audio passes on stop`() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        assertEquals(TrialAudioGate.AudioStart.DOUBT, gate.onAudioStart("a"))
        now = 800L
        assertTrue(gate.onDoubtDeadline())
        assertTrue(gate.isOpen())
        assertFalse(gate.passed())
        assertEquals(TrialAudioGate.AudioStart.OPEN, gate.onAudioStart("b"))
        gate.onAudioStop("b")
        assertTrue("sounded audio during provisional opens the gate", gate.passed())
        assertEquals(1, gate.openedByDoubt())
    }

    @Test
    fun `a muted response is not active and does not hold the close`() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "mama prende la luz ahora", complete = true)
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript("mama prende la luz ahora"))
        assertEquals(TrialAudioGate.AudioStart.MUTED, gate.onAudioStart("a"))
        assertFalse(gate.hasActiveResponse())
        assertTrue(gate.isResponseMuted())
        gate.onAudioStop("a")
        assertFalse(gate.isResponseMuted())
    }

    @Test
    fun `a stop without a stream id still finishes the active response`() {
        val gate = TrialAudioGate({ 0L })
        gate.onRealFunction()
        gate.onAudioStart("a")
        assertTrue(gate.hasActiveResponse())
        gate.onAudioStop(null)
        assertFalse(gate.hasActiveResponse())
        assertNull(gate.activeStreamId())
    }

    @Test
    fun `punctuation completes a word and blank stream ids are treated as absent`() {
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("hola", lastWordComplete = false))
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("hola,", lastWordComplete = false))
        assertEquals(TranscriptVerdict.AJENO, classifyTranscript("mama,, mundo, hoy, alla,", lastWordComplete = false))

        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "hola", complete = false)
        gate.onUserTranscriptClose("t1")
        gate.onUserTranscriptClose("brand-new")
        assertEquals(TrialAudioGate.AudioStart.DOUBT, gate.onAudioStart("   "))
        gate.onAudioStop(" ")
        assertNull(gate.activeStreamId())
    }

    @Test
    fun `closing a brand new transcript leaves the gate closed`() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptClose("fresh")
        assertFalse(gate.isOpen())
    }

    @Test
    fun `tsukumo call word is recognized by the pure gate with the current tolerance`() {
        assertEquals(TranscriptVerdict.LLAMA, classifyTranscript("oye tsukumo", wakeName = "tsukumo"))
        assertEquals(TranscriptVerdict.LLAMA, classifyTranscript("oye, tsukumo.", wakeName = "tsukumo"))
        assertEquals(TranscriptVerdict.LLAMA, classifyTranscript("oye sukumo", wakeName = "tsukumo"))
        assertEquals(TranscriptVerdict.LLAMA, classifyTranscript("oye tsukumi", wakeName = "tsukumo"))
        assertTrue(isCallingTsukumo("oye tsukumo", wakeName = "tsukumo"))
        assertTrue(isCallingTsukumo("oye, tsukumo.", wakeName = "tsukumo"))
        assertTrue(isCallingTsukumo("oye sukumo", wakeName = "tsukumo"))
        assertTrue(isCallingTsukumo("oye tsukumi", wakeName = "tsukumo"))

        // Hoy la compuerta no reconoce estas separaciones ni la z: quedan indecisas.
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("oye su kumo", wakeName = "tsukumo"))
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("oye zucumo", wakeName = "tsukumo"))
        assertEquals(TranscriptVerdict.INDECISO, classifyTranscript("oye tu cumo", wakeName = "tsukumo"))
        assertFalse(isCallingTsukumo("oye su kumo", wakeName = "tsukumo"))
        assertFalse(isCallingTsukumo("oye zucumo", wakeName = "tsukumo"))
        assertFalse(isCallingTsukumo("oye tu cumo", wakeName = "tsukumo"))
        assertFalse(containsCallName("oye su kumo", wakeName = "tsukumo"))
        assertFalse(containsCallName("oye zucumo", wakeName = "tsukumo"))
        assertFalse(containsCallName("oye tu cumo", wakeName = "tsukumo"))
    }

    @Test
    fun `edit distance handles equal strings and a final leftover edit`() {
        val fileClass = Class.forName("app.tsukumo.live.webrtc.TrialAudioGateKt")
        val method = fileClass.getDeclaredMethod(
            "editDistanceAtMostOne",
            String::class.java,
            String::class.java,
        )
        method.isAccessible = true
        assertEquals(true, method.invoke(null, "abc", "abc"))
        assertEquals(false, method.invoke(null, "abc", "xyz"))
    }
}
