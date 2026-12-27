package app.tsukumo.live.webrtc

/**
 * Decisiones al terminar la sesión WebRTC, separadas del servicio Android para
 * poder probarlas en la JVM.
 *
 * Un cierre ordenado (por ejemplo `not_addressed`) llega con `ok = true`: no
 * suena el tono de error. Y la escucha local se restaura siempre que el
 * detector se haya entregado a WebRTC, sin mirar el motivo del cierre.
 */
internal object LiveSessionFinish {
    fun playsErrorTone(ok: Boolean, serviceDestroyed: Boolean): Boolean =
        !ok && !serviceDestroyed

    fun restoresDetector(
        detectorStopped: Boolean,
        stoppedForHandover: Boolean,
        listeningRequested: Boolean,
        serviceDestroyed: Boolean,
    ): Boolean =
        !serviceDestroyed && listeningRequested && (detectorStopped || stoppedForHandover)
}
