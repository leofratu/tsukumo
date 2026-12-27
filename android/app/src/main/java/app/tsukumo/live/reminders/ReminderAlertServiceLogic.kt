package app.tsukumo.live.reminders

/**
 * Lo que el servicio de primer plano necesita de Android: notificaciones,
 * wake lock, plazo de respuesta y parada. En JVM se prueba con dobles.
 */
interface ReminderAlertServiceHost {
    fun acquireWake(timeoutMs: Long)
    fun releaseWake()
    fun startForegroundAlert(alert: ActiveAlert): Boolean
    fun startForegroundDiscreet()
    fun postAlert(alert: ActiveAlert)
    fun cancelAlert(key: ReminderKey)
    fun isNotificationActive(alert: ActiveAlert): Boolean
    fun stopForeground()
    fun stopSelfResult(startId: Int)
    fun scheduleTimeout(delayMs: Long, action: () -> Unit): () -> Unit
    fun postToMain(action: () -> Unit)
    fun visibleAlerts(): List<ActiveAlert>
}

/**
 * Decisión del servicio de aviso: publicar en primer plano, conservar los
 * botones de otro aviso activo, pasar el primer plano al vigente cuando el
 * anterior fue atendido y no soltar el wake lock antes de sonar o decidir que
 * no hay nada que sonar (con tope).
 */
class ReminderAlertServiceLogic(private val host: ReminderAlertServiceHost) {
    private class PendingAlarm(val startId: Int) {
        var closed = false
        var cancelTimeout: (() -> Unit)? = null
    }

    private var foregroundAlert: ActiveAlert? = null
    private var lastStartId = 0
    private var currentAlarm: PendingAlarm? = null
    private var keepPreSoundWake = false

    @Synchronized
    fun onShow(startId: Int, alert: ActiveAlert?) {
        lastStartId = startId
        if (alert == null) {
            handleMissingAlert(startId)
            return
        }
        keepPreSoundWake = false
        host.acquireWake(PRE_SOUND_WAKE_LOCK_TIMEOUT_MS)
        showAlert(alert)
    }

    @Synchronized
    fun onAlarm(startId: Int, key: ReminderKey?, runtime: ReminderAlarmRuntime) {
        lastStartId = startId
        if (key == null) {
            handleMissingAlert(startId)
            return
        }
        keepPreSoundWake = false
        host.acquireWake(PRE_SOUND_WAKE_LOCK_TIMEOUT_MS)
        closePendingAlarm()
        val pending = PendingAlarm(startId)
        currentAlarm = pending
        pending.cancelTimeout = host.scheduleTimeout(ALARM_RESULT_TIMEOUT_MS) {
            val fire = synchronized(this) {
                if (pending.closed) {
                    false
                } else {
                    pending.closed = true
                    if (currentAlarm === pending) currentAlarm = null
                    pending.cancelTimeout = null
                    true
                }
            }
            if (fire) showDiscreetAndStop(lastStartId, keepWake = true)
        }
        ReminderAlertCommands(
            runtime = runtime,
            showAlert = { alert ->
                host.postToMain { completeAlarm(pending, alert) }
            },
            noAlert = {
                host.postToMain { completeNoAlert(pending) }
            },
        ).onAlarm(key)
    }

    @Synchronized
    private fun completeAlarm(pending: PendingAlarm, alert: ActiveAlert) {
        if (pending.closed) return
        pending.closed = true
        if (currentAlarm === pending) currentAlarm = null
        pending.cancelTimeout?.invoke()
        pending.cancelTimeout = null
        showAlert(alert)
    }

    @Synchronized
    private fun completeNoAlert(pending: PendingAlarm) {
        if (pending.closed) return
        pending.closed = true
        if (currentAlarm === pending) currentAlarm = null
        pending.cancelTimeout?.invoke()
        pending.cancelTimeout = null
        showDiscreetAndStop(lastStartId, keepWake = false)
    }

    @Synchronized
    fun onHide(startId: Int) {
        lastStartId = startId
        if (currentAlarm != null) {
            // Hay una alarma esperando al motor: se oculta el aviso actual sin
            // cerrar ese arranque, soltar el wake lock ni abandonar el primer plano.
            foregroundAlert = null
            host.startForegroundDiscreet()
            return
        }
        keepPreSoundWake = false
        foregroundAlert = null
        host.releaseWake()
        host.stopForeground()
        host.stopSelfResult(startId)
    }

    @Synchronized
    fun onUnknown(startId: Int) {
        lastStartId = startId
        handleMissingAlert(startId)
    }

    private fun handleMissingAlert(startId: Int) {
        val active = foregroundAlert
        if (active != null &&
            host.isNotificationActive(active) &&
            host.visibleAlerts().any { it.key == active.key }
        ) {
            host.startForegroundAlert(active)
            return
        }
        if (currentAlarm != null) {
            host.startForegroundDiscreet()
            return
        }
        keepPreSoundWake = false
        host.acquireWake(PRE_SOUND_WAKE_LOCK_TIMEOUT_MS)
        showDiscreetAndStop(startId, keepWake = false)
    }

    @Synchronized
    fun onDestroy() {
        closePendingAlarm()
        if (!keepPreSoundWake) host.releaseWake()
        foregroundAlert = null
    }

    private fun closePendingAlarm() {
        val pending = currentAlarm ?: return
        currentAlarm = null
        pending.closed = true
        pending.cancelTimeout?.invoke()
        pending.cancelTimeout = null
    }

    private fun showAlert(alert: ActiveAlert) {
        host.acquireWake(WAKE_LOCK_TIMEOUT_MS)
        keepPreSoundWake = false
        val current = foregroundAlert
        val visible = host.visibleAlerts()
        val currentStillVisible = current != null && visible.any { it.key == current.key }
        if (current != null && current.key != alert.key &&
            currentStillVisible && host.isNotificationActive(current)
        ) {
            // El aviso anterior sigue vigente: conserva sus botones como
            // primer plano y el nuevo se publica con su propio id.
            host.startForegroundAlert(current)
            host.postAlert(alert)
            return
        }
        val promoted = host.startForegroundAlert(alert)
        if (!promoted) {
            host.postAlert(alert)
            showDiscreetAndStop(lastStartId, keepWake = true)
            return
        }
        foregroundAlert = alert
        if (current != null && current.key != alert.key) {
            host.cancelAlert(current.key)
        }
    }

    private fun showDiscreetAndStop(startId: Int, keepWake: Boolean) {
        val active = foregroundAlert
        if (active != null && host.isNotificationActive(active) &&
            host.visibleAlerts().any { it.key == active.key }
        ) {
            // Nunca se reemplaza la notificación del aviso activo.
            host.startForegroundAlert(active)
            return
        }
        host.startForegroundDiscreet()
        host.stopForeground()
        if (keepWake) {
            keepPreSoundWake = true
        } else {
            keepPreSoundWake = false
            host.releaseWake()
        }
        host.stopSelfResult(startId)
    }

    companion object {
        const val DISCREET_NOTIFICATION_ID = 44
        const val WAKE_LOCK_TIMEOUT_MS = 11L * 60L * 1000L
        const val PRE_SOUND_WAKE_LOCK_TIMEOUT_MS = 15_000L
        const val ALARM_RESULT_TIMEOUT_MS = 4_000L
    }
}

object ReminderStartDispatch {
    fun dispatch(
        startId: Int,
        readAction: () -> String?,
        readAlert: () -> ActiveAlert?,
        readKey: () -> ReminderKey?,
        runtime: () -> ReminderAlarmRuntime,
        logic: ReminderAlertServiceLogic,
    ) {
        val action = runCatching { readAction() }.getOrNull()
        try {
            when (action) {
                ReminderNotifications.ACTION_SHOW -> logic.onShow(
                    startId,
                    runCatching { readAlert() }.getOrNull(),
                )
                ReminderNotifications.ACTION_HIDE -> logic.onHide(startId)
                ReminderNotifications.ACTION_ALARM -> {
                    val alarmRuntime = runCatching { runtime() }.getOrNull()
                    if (alarmRuntime == null) {
                        logic.onUnknown(startId)
                    } else {
                        logic.onAlarm(
                            startId,
                            runCatching { readKey() }.getOrNull(),
                            alarmRuntime,
                        )
                    }
                }
                else -> logic.onUnknown(startId)
            }
        } catch (_: Throwable) {
            runCatching { logic.onUnknown(startId) }
        }
    }
}

/**
 * Promoción a primer plano a prueba de fallos de construcción: si la
 * notificación rica no se puede construir, se llama igualmente a
 * `startForeground` con una notificación simple para que el sistema limpie
 * `fgRequired`, y después se intenta publicar el aviso con sus botones.
 * Devuelve true si el sistema recibió la llamada y false si la negó.
 */
object ReminderForegroundStart {
    fun <N> promote(
        build: () -> N,
        buildFallback: () -> N,
        start: (N) -> Unit,
        onFallback: () -> Unit = {},
        onError: (Throwable) -> Unit = {},
    ): Boolean {
        val notice = try {
            build()
        } catch (t: Throwable) {
            onError(t)
            val fallback = try {
                buildFallback()
            } catch (t2: Throwable) {
                onError(t2)
                return false
            }
            return try {
                start(fallback)
                runCatching { onFallback() }
                true
            } catch (t3: Throwable) {
                onError(t3)
                false
            }
        }
        return try {
            start(notice)
            true
        } catch (t: Throwable) {
            onError(t)
            false
        }
    }
}
