package app.tsukumo.live.webrtc

/**
 * Cableado de la compuerta dentro de una sesión: rutas de eventos, plazo de
 * 700 ms, aplicación del playout y vigilante.
 *
 * Vive fuera de [LiveWebRtcSession] para probarse en JVM. El reloj y el
 * planificador se inyectan; el vigilante reintenta resolver una duda vencida y
 * reaplica el playout por si un callback se perdió.
 */
internal class TrialAudioWiring(
    private val gate: TrialAudioGate,
    private val playout: TrialAudioPlayout,
    private val schedule: (delayMs: Long, task: () -> Unit) -> Unit,
    private val clockMs: () -> Long,
    private val isClosed: () -> Boolean,
    onIdleStart: (String) -> Unit,
    onIdleStop: (String) -> Unit,
    onDiscard: (String) -> Unit,
    onAddressedAudio: () -> Unit,
) {
    private val coordinator = TrialAudioCoordinator(
        gate = gate,
        onIdleStart = onIdleStart,
        onIdleStop = onIdleStop,
        onDiscard = onDiscard,
        onAddressedAudio = onAddressedAudio,
        onPlayoutChanged = { playout.refresh() },
    )

    fun onAudioStart(streamId: String?) {
        coordinator.onAudioStart(streamId)
        armDeadline()
    }

    fun onAudioStop(streamId: String?) {
        coordinator.onAudioStop(streamId)
    }

    fun onUserTranscript(transcriptId: String?, text: String) {
        coordinator.onUserTranscript(transcriptId, text)
    }

    fun onUserTranscriptClose(transcriptId: String?) {
        coordinator.onUserTranscriptClose(transcriptId)
    }

    fun onNotAddressed() {
        coordinator.onNotAddressed()
    }

    fun onRealFunction() {
        coordinator.onRealFunction()
    }

    fun onDoubtDeadline(): Boolean = coordinator.onDoubtDeadline()

    /**
     * Vigilante periódico: resuelve dudas vencidas y reaplica el playout.
     * Cada paso va protegido: una excepción no cancela la tarea periódica ni
     * impide el aviso de playout.
     */
    fun watchdog() {
        runCatching { coordinator.onDoubtDeadline() }
        runCatching { playout.refresh() }
        runCatching { armDeadline() }
    }

    /**
     * El sondeo de la prueba no puede cerrar ni con una respuesta audible o en
     * duda ni en la ventana entre el stop que la dejó superada y el aviso a la
     * política de silencio.
     */
    fun mustHoldTrialClose(): Boolean = gate.hasActiveResponse() || gate.passed()

    private fun armDeadline() {
        val deadline = gate.doubtDeadlineMs() ?: return
        val delayMs = (deadline - clockMs()).coerceAtLeast(1L)
        schedule(delayMs) {
            if (isClosed()) return@schedule
            val opened = coordinator.onDoubtDeadline()
            if (!opened && gate.doubtDeadlineMs() != null) armDeadline()
        }
    }
}
