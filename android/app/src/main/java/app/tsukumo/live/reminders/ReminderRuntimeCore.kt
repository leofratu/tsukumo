package app.tsukumo.live.reminders

/**
 * Publicación de avisos del runtime: retira solo los que ya no están, publica
 * cada aviso con su id y decide si el servicio sigue en primer plano o se
 * oculta. En JVM se prueba con dobles de notificaciones y servicio.
 */
class ReminderAlertPublisher(
    private val postAlert: (ActiveAlert) -> Unit,
    private val cancelAlert: (ReminderKey) -> Unit,
    private val showService: (ActiveAlert) -> Unit,
    private val hideService: () -> Unit,
    private val broadcastAlert: (ActiveAlert?) -> Unit,
) {
    private var postedKeys: List<ReminderKey> = emptyList()

    fun apply(alerts: List<ActiveAlert>) {
        val newKeys = alerts.map { it.key }
        val removed = postedKeys.filterNot { it in newKeys }
        for (key in removed) cancelAlert(key)
        for (alert in alerts) postAlert(alert)
        postedKeys = newKeys
        if (alerts.isEmpty()) {
            hideService()
            broadcastAlert(null)
        } else {
            val primary = alerts.last()
            showService(primary)
            broadcastAlert(primary)
        }
    }

    /** Retira un aviso aunque lo haya publicado un proceso anterior. */
    fun dismiss(key: ReminderKey) {
        cancelAlert(key)
    }

    fun broadcastOnly(alert: ActiveAlert?) {
        broadcastAlert(alert)
    }
}

/**
 * Entrega de una alarma local: si la escucha está detenida primero hace una
 * consulta corta a Core, y en todos los casos entrega la alarma al motor.
 */
class ReminderAlarmDelivery(
    private val quickCheck: (ReminderKey) -> Unit,
    private val deliver: (ReminderKey, (List<ActiveAlert>) -> Unit) -> Unit,
) {
    fun onLocalAlarm(
        isListening: Boolean,
        key: ReminderKey,
        onResult: (List<ActiveAlert>) -> Unit,
    ) {
        if (!isListening) {
            runCatching { quickCheck(key) }
        }
        deliver(key, onResult)
    }
}

/**
 * Acciones del runtime que se pueden probar en JVM con el motor real y el
 * sincronizador de Core, lejos de Handler, Context y Executors.
 */
class ReminderRuntimeCore(
    private val ensureEngine: () -> ReminderEngine,
    private val getSync: () -> ReminderSync?,
    private val publisher: ReminderAlertPublisher,
    private val scheduleTick: () -> Unit,
    private val requestDrain: () -> Unit,
    private val dispatch: (() -> Unit) -> Unit,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
    @Volatile
    var visibleSnapshot: List<ActiveAlert> = emptyList()

    fun visibleAlerts(): List<ActiveAlert> = visibleSnapshot

    fun deliverLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
        var alerts = emptyList<ActiveAlert>()
        try {
            val engine = ensureEngine()
            engine.onLocalAlarm(key)
            alerts = engine.visibleAlerts()
            scheduleTick()
            requestDrain()
        } catch (e: Throwable) {
            onError("fallo al entregar la alarma local", e)
            runCatching { alerts = ensureEngine().visibleAlerts() }
        }
        onResult(alerts)
    }

    fun userAction(
        key: ReminderKey,
        type: ReminderActionType,
        minutos: Int = 10,
        onDone: () -> Unit = {},
    ) {
        try {
            ensureEngine().userAction(key, type, minutos)
            // El motor solo avisa cambios de lo que tiene a la vista, y la pulsación
            // puede venir de un aviso publicado antes de que muriera el proceso.
            if (visibleSnapshot.none { it.key == key }) {
                dispatch { publisher.dismiss(key) }
            }
            scheduleTick()
            requestDrain()
        } finally {
            // Al final de la cola: cuando corre, el aviso ya se retiró.
            dispatch(onDone)
        }
    }

    /** Core dio por terminado un aviso que pudo publicar un proceso anterior. */
    fun onEngineAlertRetired(key: ReminderKey) {
        dispatch { publisher.dismiss(key) }
    }

    fun onTimeChanged() {
        ensureEngine().reanchorAfterClockChange()
        scheduleTick()
    }

    fun onWakeWordDetected() {
        ensureEngine().onWakeWordDetected()
        scheduleTick()
        requestDrain()
    }

    fun onConversationIdle() {
        ensureEngine().onConversationIdle()
        scheduleTick()
    }

    fun tick() {
        ensureEngine().tick()
        scheduleTick()
        requestDrain()
    }

    fun poll() {
        ensureEngine()
        getSync()?.safePoll()
        scheduleTick()
    }

    fun drainActions() {
        ensureEngine()
        getSync()?.safeDrainActions()
        scheduleTick()
    }

    fun onEngineAlertsChanged(alerts: List<ActiveAlert>) {
        visibleSnapshot = alerts
        dispatch { publisher.apply(alerts) }
    }

    fun requestState() {
        val alerts = ensureEngine().visibleAlerts()
        visibleSnapshot = alerts
        val primary = alerts.lastOrNull()
        dispatch { publisher.broadcastOnly(primary) }
    }
}
