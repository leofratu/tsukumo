package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionStateMachineTest {
    @Test
    fun happyPathWalksThroughAllStatesAndReturnsToIdle() {
        val states = mutableListOf<LiveSessionStateMachine.State>()
        val sm = LiveSessionStateMachine { states.add(it.to) }

        assertEquals(LiveSessionStateMachine.State.IDLE, sm.state)
        assertFalse(sm.isActive)

        assertTrue(sm.tryBeginTrigger("score=0.99"))
        assertTrue(sm.isActive)
        // No permite crear un segundo PeerConnection mientras haya uno activo.
        assertFalse(sm.tryBeginTrigger("score=0.99"))

        assertTrue(sm.onOfferCreated())
        assertTrue(sm.onAnswerReceived("stub_123"))
        assertEquals("stub_123", sm.activeSessionId)
        assertTrue(sm.onConnected())
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.HANDOVER_PENDING))
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.LIVE))
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.COMPLETED))
        assertTrue(sm.resetToIdle("limpieza"))

        assertEquals(
            listOf(
                LiveSessionStateMachine.State.CREATING_OFFER,
                LiveSessionStateMachine.State.EXCHANGING_SDP,
                LiveSessionStateMachine.State.CONNECTING,
                LiveSessionStateMachine.State.DRAINING_RING,
                LiveSessionStateMachine.State.HANDOVER,
                LiveSessionStateMachine.State.LIVE,
                LiveSessionStateMachine.State.CLOSING,
                LiveSessionStateMachine.State.IDLE,
            ),
            states,
        )
        assertFalse(sm.isActive)
        assertNull(sm.activeSessionId)
    }

    @Test
    fun everyTransitionCarriesANewerSequenceNumber() {
        val sequences = mutableListOf<Long>()
        val sm = LiveSessionStateMachine { sequences.add(it.sequence) }

        assertTrue(sm.tryBeginTrigger())
        assertTrue(sm.onOfferCreated())
        assertTrue(sm.onAnswerReceived("stub_123"))
        assertTrue(sm.onConnected())
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.HANDOVER_PENDING))
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.LIVE))
        assertTrue(sm.beginClosing())
        assertTrue(sm.resetToIdle())
        assertTrue(sm.tryBeginTrigger())
        assertTrue(sm.fail("fallo"))
        assertTrue(sm.resetToIdle())

        assertEquals(11, sequences.size)
        assertTrue(sequences.toString(), sequences.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun rejectsOutOfOrderTransitions() {
        val sm = LiveSessionStateMachine()
        assertFalse(sm.onOfferCreated())
        assertFalse(sm.onAnswerReceived("x"))
        assertFalse(sm.onConnected())
        assertFalse(sm.fail("fallo en idle"))

        assertTrue(sm.tryBeginTrigger())
        assertFalse(sm.onConnected())
        assertFalse(sm.onAnswerReceived("antes-de-oferta"))
        assertEquals(LiveSessionStateMachine.State.CREATING_OFFER, sm.state)
    }

    @Test
    fun failureRecordsErrorAndAllowsNextTriggerAfterReset() {
        val sm = LiveSessionStateMachine()
        assertTrue(sm.tryBeginTrigger())
        assertTrue(sm.onOfferCreated())
        assertTrue(sm.fail("HTTP 502"))
        assertEquals(LiveSessionStateMachine.State.FAILED, sm.state)
        assertEquals("HTTP 502", sm.lastError)
        // No dispara nueva sesion hasta que finally limpie y vuelva a IDLE.
        assertFalse(sm.tryBeginTrigger())

        assertTrue(sm.resetToIdle("limpieza tras fallo"))
        assertEquals(LiveSessionStateMachine.State.IDLE, sm.state)
        assertTrue(sm.tryBeginTrigger("nuevo disparo"))
        assertNull(sm.lastError)
    }

    @Test
    fun feederPhasesDriveTheHandoverStatesAndIgnoreNonAdvancingPhases() {
        val transitions = mutableListOf<LiveSessionStateMachine.Transition>()
        val sm = LiveSessionStateMachine { transitions.add(it) }
        assertTrue(sm.tryBeginTrigger())
        assertTrue(sm.onOfferCreated())
        assertTrue(sm.onAnswerReceived("s"))
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.DRAINING_RING))
        assertEquals(LiveSessionStateMachine.State.DRAINING_RING, sm.state)
        assertFalse(sm.onFeederPhase(HandoverFeeder.Phase.DRAINING_RING))
        assertFalse(sm.onFeederPhase(HandoverFeeder.Phase.FAILED))
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.HANDOVER_PENDING))
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.LIVE))
        assertTrue(sm.onFeederPhase(HandoverFeeder.Phase.COMPLETED))
        assertEquals(LiveSessionStateMachine.State.CLOSING, sm.state)
        assertEquals("vaciado y vivo completados", transitions.last().detail)
        assertFalse(sm.fail("tarde"))
        assertFalse(sm.beginClosing("otra vez"))
        assertTrue(sm.resetToIdle())
        assertFalse(sm.resetToIdle())
    }

    @Test
    fun closingFromEarlyStatesAndFailingFromConnectingWork() {
        val sm = LiveSessionStateMachine()
        assertFalse(sm.beginClosing())
        assertTrue(sm.tryBeginTrigger())
        assertTrue(sm.beginClosing("cancelado"))
        assertFalse(sm.beginClosing("duplicado"))
        assertTrue(sm.resetToIdle())
        assertTrue(sm.tryBeginTrigger())
        assertTrue(sm.onOfferCreated())
        assertTrue(sm.onAnswerReceived("id"))
        assertFalse(sm.onFeederPhase(HandoverFeeder.Phase.HANDOVER_PENDING))
        assertTrue(sm.fail("fallo conectando"))
        assertFalse(sm.fail("segundo"))
        assertEquals("fallo conectando", sm.lastError)
        assertTrue(sm.resetToIdle())
    }
}
