package app.tsukumo.live.webrtc

/**
 * Qué suena al detectar, según el disparo WebRTC.
 *
 * Con el disparo local el acuse solo va con la escucha local. Cuando la sesión
 * WebRTC arranca, el acuse suena por el altavoz y pide foco en el mismo
 * instante en que el anillo sigue abierto, así que puede colarse en el
 * micrófono. Solo las builds de depuración lo encienden ([startedAck]): el
 * dueño necesita oír que Tsukumo lo escuchó mientras se depura la conexión, que
 * tarda varios segundos sin ninguna señal. En release sigue en silencio.
 *
 * Un ajuste rechazado conserva el pitido de error; no es el acuse. Lo mismo
 * una detección sin registro de Core: antes sonaba el acuse y parecía que
 * Tsukumo había escuchado, cuando en realidad no había ninguna sesión.
 */
internal enum class DetectionSound {
    ACK,
    NACK,
    SILENT,
}

internal fun detectionSound(
    outcome: WakeWordLiveTrigger.Outcome,
    startedAck: Boolean = false,
): DetectionSound = when (outcome) {
    WakeWordLiveTrigger.Outcome.MissingEnrollment -> DetectionSound.NACK
    WakeWordLiveTrigger.Outcome.IgnoredAlreadyActive -> DetectionSound.SILENT
    is WakeWordLiveTrigger.Outcome.RejectedConfig -> DetectionSound.NACK
    is WakeWordLiveTrigger.Outcome.Started -> if (startedAck) DetectionSound.ACK else DetectionSound.SILENT
}
