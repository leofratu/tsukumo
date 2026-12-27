package app.tsukumo.live.webrtc

import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import java.util.concurrent.CountDownLatch

/**
 * Un latch por intento de oferta. Un COMPLETE tardío del intento anterior
 * no abre el latch nuevo: solo cuenta un COMPLETE que llega después de
 * haber visto GATHERING en este intento. [beginAttempt] vacía los
 * candidatos para que un IceRestart no reutilice los del intento previo.
 */
internal class IceGatherGate {
    private val lock = Any()
    private var latch = CountDownLatch(1)
    private var seenGathering = false
    private var candidates: MutableList<IceCandidate>? = null

    fun beginAttempt(candidates: MutableList<IceCandidate>): CountDownLatch = synchronized(lock) {
        this.candidates = candidates
        candidates.clear()
        seenGathering = false
        latch = CountDownLatch(1)
        latch
    }

    fun onGatheringState(state: PeerConnection.IceGatheringState?) = synchronized(lock) {
        when (state) {
            PeerConnection.IceGatheringState.GATHERING -> {
                if (!seenGathering) {
                    candidates?.clear()
                    seenGathering = true
                }
            }
            PeerConnection.IceGatheringState.COMPLETE -> {
                if (seenGathering) latch.countDown()
            }
            else -> Unit
        }
    }

    fun onCandidate(candidate: IceCandidate, candidates: MutableList<IceCandidate>) = synchronized(lock) {
        candidates.add(candidate)
    }
}
