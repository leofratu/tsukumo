package app.tsukumo.live.webrtc

import app.tsukumo.live.R
import app.tsukumo.live.anillo.PcmRingBuffer

/**
 * Coordina el disparo de una sesion WebRTC desde la deteccion de la palabra
 * clave (sin depender de Android para poder probarse en la JVM).
 *
 * Garantias:
 * - No crea ningun `RTCPeerConnection` al construirse ni al arrancar la escucha.
 * - Sin enrolamiento y con el ajuste de desarrollo apagado, no dispara red.
 * - Enrolada en Core, dispara aunque el ajuste este apagado y en release.
 * - Si ya hay una sesion activa, ignora detecciones concurrentes.
 * - Al disparar, abre el cursor del anillo real a `-1500 ms` en ese mismo instante
 *   y lanza la creacion de la sesion WebRTC.
 */
class WakeWordLiveTrigger(
    private val stateMachine: LiveSessionStateMachine,
    private val preRollBytes: Int = PcmRingBuffer.WAKE_PRE_ROLL_BYTES,
    private val texto: TextoPantalla = textoSinRecursos,
) {
    data class TriggerConfig(
        val enabled: Boolean,
        val stubUrl: String,
        val route: LiveSignalingRoute = if (enabled) LiveSignalingRoute.STUB else LiveSignalingRoute.LOCAL,
    )

    sealed class Outcome {
        /**
         * La ruta local solo ocurre cuando no hay registro utilizable de Core
         * y el stub de depuración está apagado. No es un modo de uso legítimo:
         * una detección así tiene que avisar (NACK), no fingir un acuse.
         */
        data object MissingEnrollment : Outcome()
        data object IgnoredAlreadyActive : Outcome()
        data class RejectedConfig(val reason: String) : Outcome()
        data class Started(
            val stubUrl: String,
            val frameSource: PcmRingFrameSource,
        ) : Outcome()

        /** La marca de conversación solo se conserva si la sesión abrió o ya estaba. */
        fun keepsConversationOpen(): Boolean =
            this is Started || this is IgnoredAlreadyActive
    }

    fun onWakeWordDetected(
        config: TriggerConfig,
        ring: PcmRingBuffer,
        score: Float,
        launchSession: (stubUrl: String, frameSource: PcmRingFrameSource) -> Unit,
    ): Outcome {
        if (config.route == LiveSignalingRoute.LOCAL) {
            return Outcome.MissingEnrollment
        }
        // Core no usa la URL del stub, así que tampoco la valida.
        val stubUrl = if (config.route == LiveSignalingRoute.CORE) {
            ""
        } else {
            try {
                StubUrlPolicy.normalize(config.stubUrl, texto)
            } catch (e: IllegalArgumentException) {
                return Outcome.RejectedConfig(
                    e.message ?: texto(R.string.session_error_stub_url_invalid, emptyArray()),
                )
            }
        }
        if (!stateMachine.tryBeginTrigger("score=$score")) {
            return Outcome.IgnoredAlreadyActive
        }
        // El cursor se abre en el instante exacto de la deteccion (-1500 ms),
        // antes de crear PeerConnection o intercambiar SDP, para no perder
        // ninguna silaba dicha mientras WebRTC conecta.
        val frameSource = PcmRingFrameSource.fromTail(ring, preRollBytes)
        try {
            launchSession(stubUrl, frameSource)
        } catch (t: Throwable) {
            frameSource.releaseProtection()
            stateMachine.fail("No se pudo lanzar la sesion WebRTC: ${t.message}")
            stateMachine.resetToIdle("error al lanzar")
            throw t
        }
        return Outcome.Started(stubUrl, frameSource)
    }

    /**
     * Cierra la proteccion del anillo al terminar o fallar la sesion, en
     * cualquier camino. La usa el hilo de la sesion en su `finally`. Es
     * idempotente y no toca la proteccion de un cursor mas nuevo.
     */
    fun onSessionFinished(frameSource: PcmRingFrameSource) {
        frameSource.releaseProtection()
    }
}
