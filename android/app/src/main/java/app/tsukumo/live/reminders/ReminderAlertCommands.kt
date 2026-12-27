package app.tsukumo.live.reminders

/** Lo que el servicio necesita del runtime; en pruebas se sustituye por un doble. */
interface ReminderAlarmRuntime {
    fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit = {})
    fun visibleAlerts(): List<ActiveAlert> = emptyList()
}

/**
 * Cableado puro del servicio de aviso: al recibir una alarma local se la
 * entrega al motor y muestra el aviso resultante. Si no hay aviso visible o el
 * motor falla, avisa para publicar la notificación discreta y retirar el
 * servicio; nunca se queda sin llamar a primer plano.
 */
class ReminderAlertCommands(
    private val requestAlarm: (ReminderKey, (List<ActiveAlert>) -> Unit) -> Unit,
    private val showAlert: (ActiveAlert) -> Unit,
    private val noAlert: () -> Unit,
) {
    constructor(
        runtime: ReminderAlarmRuntime,
        showAlert: (ActiveAlert) -> Unit,
        noAlert: () -> Unit,
    ) : this(
        requestAlarm = { key, onResult -> runtime.onLocalAlarm(key, onResult) },
        showAlert = showAlert,
        noAlert = noAlert,
    )

    fun onAlarm(key: ReminderKey) {
        try {
            requestAlarm(key) { alerts ->
                val alert = alerts.firstOrNull { it.key == key } ?: alerts.lastOrNull()
                if (alert == null) noAlert() else showAlert(alert)
            }
        } catch (_: Throwable) {
            noAlert()
        }
    }
}
