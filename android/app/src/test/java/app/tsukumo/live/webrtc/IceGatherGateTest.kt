package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.IceCandidate
import org.webrtc.PeerConnection

class IceGatherGateTest {
    @Test
    fun beginAttemptClearsCandidatesFromThePreviousAttempt() {
        val gate = IceGatherGate()
        val candidates = mutableListOf(
            IceCandidate("0", 0, "candidate:1 1 udp 1 192.168.1.9 9 typ host ufrag old1"),
        )
        gate.beginAttempt(candidates)
        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `null new and repeated gathering states are harmless`() {
        val gate = IceGatherGate()
        gate.onGatheringState(null)
        gate.onGatheringState(PeerConnection.IceGatheringState.NEW)
        gate.onGatheringState(PeerConnection.IceGatheringState.GATHERING)
        gate.onGatheringState(PeerConnection.IceGatheringState.COMPLETE)
        assertEquals(1L, gate.beginAttempt(mutableListOf()).count)

        val repeated = IceGatherGate()
        val candidates = mutableListOf<IceCandidate>()
        val latch = repeated.beginAttempt(candidates)
        repeated.onGatheringState(PeerConnection.IceGatheringState.GATHERING)
        repeated.onGatheringState(PeerConnection.IceGatheringState.GATHERING)
        repeated.onGatheringState(PeerConnection.IceGatheringState.COMPLETE)
        assertEquals(0L, latch.count)
    }

    @Test
    fun lateCompleteFromThePreviousAttemptDoesNotOpenTheNewLatch() {
        val gate = IceGatherGate()
        val candidates = mutableListOf<IceCandidate>()
        val first = gate.beginAttempt(candidates)
        gate.onGatheringState(PeerConnection.IceGatheringState.GATHERING)
        gate.onGatheringState(PeerConnection.IceGatheringState.COMPLETE)
        assertEquals(0L, first.count)

        val second = gate.beginAttempt(candidates)
        gate.onGatheringState(PeerConnection.IceGatheringState.COMPLETE)
        assertEquals(1L, second.count)

        gate.onGatheringState(PeerConnection.IceGatheringState.GATHERING)
        gate.onCandidate(
            IceCandidate("0", 0, "candidate:2 1 udp 1 192.168.1.20 9 typ host"),
            candidates,
        )
        gate.onGatheringState(PeerConnection.IceGatheringState.COMPLETE)
        assertEquals(0L, second.count)
        assertEquals(1, candidates.size)
    }
}
