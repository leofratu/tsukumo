package app.tsukumo.live.webrtc

internal enum class GoodbyeDecision { WAIT, CLOSE }

/**
 * Decisión pura de la despedida local. Tras enviar el `function_result` de
 * `terminar_conversacion` se espera un poco a que empiece el audio de Tsukumo;
 * si empieza, se espera a que termine, siempre con un tope total.
 *
 * [startWaitMs] es lo máximo que se espera a que arranque el audio y
 * [totalWaitMs] el tope de toda la despedida, contados desde `startedAtMs`.
 */
internal class GoodbyeAudioGate(
    private val startWaitMs: Long = DEFAULT_START_WAIT_MS,
    private val totalWaitMs: Long = DEFAULT_TOTAL_WAIT_MS,
) {
    private var audioStarted = false

    fun decide(nowMs: Long, startedAtMs: Long, audioStreaming: Boolean): GoodbyeDecision {
        val elapsedMs = nowMs - startedAtMs
        if (audioStreaming) audioStarted = true
        if (elapsedMs >= totalWaitMs) return GoodbyeDecision.CLOSE
        if (audioStarted) {
            return if (audioStreaming) GoodbyeDecision.WAIT else GoodbyeDecision.CLOSE
        }
        return if (elapsedMs >= startWaitMs) GoodbyeDecision.CLOSE else GoodbyeDecision.WAIT
    }

    internal companion object {
        const val DEFAULT_START_WAIT_MS = 3_000L
        const val DEFAULT_TOTAL_WAIT_MS = 8_000L
    }
}
