package app.tsukumo.live

/**
 * Texto de la notificación permanente de escucha. El aviso de registro perdido
 * gana a cualquier otro texto: sin registro Tsukumo no responde.
 */
internal fun listeningNotificationText(
    coreWarning: String?,
    extraText: String?,
    defaultText: String,
): String = coreWarning ?: extraText ?: defaultText

/**
 * Un refresco de la notificación solo vale si el servicio sigue en su hueco de
 * primer plano y no fue destruido.
 */
internal fun shouldRefreshListeningNotification(
    serviceDestroyed: Boolean,
    foregroundListening: Boolean,
): Boolean = !serviceDestroyed && foregroundListening
