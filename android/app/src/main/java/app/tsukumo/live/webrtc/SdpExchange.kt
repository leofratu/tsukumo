package app.tsukumo.live.webrtc

import android.util.Log
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Oferta y respuesta SDP, bloqueantes y en el hilo que las llama. [track]
 * registra cada espera para que el cierre de la sesion la corte, y
 * [sessionEnded] crea la excepcion de ese cierre.
 */
internal class SdpExchange(
    private val config: LiveWebRtcSession.Config,
    private val closed: AtomicBoolean,
    private val track: (CountDownLatch) -> CountDownLatch,
    private val sessionEnded: () -> Exception,
) {
    fun createOfferWithSingleRetry(
        pc: PeerConnection,
        gatherGate: IceGatherGate,
        gatheredCandidates: CopyOnWriteArrayList<IceCandidate>,
    ): Pair<String, SdpOfferValidator.OfferInspection> {
        var lastSdp = ""
        var lastInspection = SdpOfferValidator.inspect("")
        for (attempt in 0..1) {
            if (closed.get()) return lastSdp to lastInspection
            val latch = gatherGate.beginAttempt(gatheredCandidates)
            val constraints = MediaConstraints().apply {
                if (attempt == 1) {
                    mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
                }
            }
            val offer = createOfferBlocking(pc, constraints)
            setLocalDescriptionBlocking(pc, offer)
            // COMPLETE no incluye a=candidate en la tablet. Se espera el
            // gathering, luego un silencio corto por si llegan más, siempre
            // dentro de iceGatherTimeoutMs. close() corta la espera.
            lastSdp = LocalSdpAssembler.awaitGatheredOffer(
                peerConnection = pc,
                offer = offer,
                gatheringComplete = latch,
                timeoutMs = config.iceGatherTimeoutMs,
                candidates = { gatheredCandidates.toList() },
                isCancelled = { closed.get() },
            )
            lastInspection = SdpOfferValidator.inspect(lastSdp)
            if (closed.get()) return lastSdp to lastInspection
            if (lastInspection.meetsRequirements(config.includeVideoTransceiver)) {
                return lastSdp to lastInspection
            }
            Log.w(
                LiveWebRtcSession.TAG,
                "Oferta incompleta en intento ${attempt + 1}: " +
                    lastInspection.requirementGaps(config.includeVideoTransceiver),
            )
        }
        return lastSdp to lastInspection
    }

    private fun createOfferBlocking(
        pc: PeerConnection,
        constraints: MediaConstraints,
    ): SessionDescription {
        val latch = track(CountDownLatch(1))
        val sdpRef = AtomicReference<SessionDescription?>()
        val errRef = AtomicReference<String?>()
        pc.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    sdpRef.set(sdp)
                    latch.countDown()
                }

                override fun onSetSuccess() = Unit
                override fun onCreateFailure(error: String?) {
                    errRef.set(error ?: "createOffer fallo")
                    latch.countDown()
                }

                override fun onSetFailure(error: String?) = Unit
            },
            constraints,
        )
        awaitSdp(latch, errRef, "Timeout en createOffer", "createOffer")
        return requireNotNull(sdpRef.get())
    }

    private fun setLocalDescriptionBlocking(pc: PeerConnection, sdp: SessionDescription) {
        val latch = track(CountDownLatch(1))
        val errRef = AtomicReference<String?>()
        pc.setLocalDescription(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) = Unit
                override fun onSetSuccess() {
                    latch.countDown()
                }

                override fun onCreateFailure(error: String?) = Unit
                override fun onSetFailure(error: String?) {
                    errRef.set(error ?: "setLocalDescription fallo")
                    latch.countDown()
                }
            },
            sdp,
        )
        awaitSdp(latch, errRef, "Timeout en setLocalDescription", "setLocalDescription")
    }

    fun setRemoteDescriptionBlocking(pc: PeerConnection, sdp: SessionDescription) {
        val latch = track(CountDownLatch(1))
        val errRef = AtomicReference<String?>()
        pc.setRemoteDescription(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) = Unit
                override fun onSetSuccess() {
                    latch.countDown()
                }

                override fun onCreateFailure(error: String?) = Unit
                override fun onSetFailure(error: String?) {
                    errRef.set(error ?: "setRemoteDescription fallo")
                    latch.countDown()
                }
            },
            sdp,
        )
        awaitSdp(latch, errRef, "Timeout en setRemoteDescription", "setRemoteDescription")
    }

    private fun awaitSdp(
        latch: CountDownLatch,
        errRef: AtomicReference<String?>,
        timeoutMessage: String,
        failurePrefix: String,
    ) {
        val arrived = latch.await(10, TimeUnit.SECONDS)
        errRef.get()?.let { error("$failurePrefix: $it") }
        if (closed.get()) throw sessionEnded()
        check(arrived) { timeoutMessage }
    }
}
