package app.tsukumo.live.reminders

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * Mantiene el proceso en primer plano mientras hay un aviso visible. La
 * decisión (notificaciones, primer plano, wake lock y plazos) vive en
 * [ReminderAlertServiceLogic], probada en JVM con dobles; este servicio solo
 * llama a Android.
 */
class ReminderAlertService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val host = object : ReminderAlertServiceHost {
        override fun acquireWake(timeoutMs: Long) {
            this@ReminderAlertService.acquireWake(timeoutMs)
        }

        override fun releaseWake() {
            this@ReminderAlertService.releaseWake()
        }

        override fun startForegroundAlert(alert: ActiveAlert): Boolean {
            val id = ReminderNotifications.notificationId(alert.key)
            return ReminderForegroundStart.promote(
                build = {
                    ReminderNotifications.buildAlert(this@ReminderAlertService, alert, channelId())
                },
                buildFallback = { minimalNotification() },
                start = { notification -> startForegroundOrSimulateDenial(id, notification) },
                onFallback = {
                    runCatching {
                        ReminderNotifications.postAlert(
                            this@ReminderAlertService,
                            alert,
                            channelId(),
                        )
                    }.onFailure {
                        logReminderFailure("no se pudo publicar el aviso tras el primer plano mínimo", it)
                    }
                },
                onError = { e ->
                    Log.e(TAG, "no se pudo promover el aviso a primer plano", e)
                },
            )
        }

        override fun startForegroundDiscreet() {
            ReminderForegroundStart.promote(
                build = {
                    ReminderNotifications.buildDiscreet(this@ReminderAlertService, channelId())
                },
                buildFallback = { minimalNotification() },
                start = { notification ->
                    startForegroundOrSimulateDenial(
                        ReminderAlertServiceLogic.DISCREET_NOTIFICATION_ID,
                        notification,
                    )
                },
                onError = { e ->
                    Log.e(TAG, "no se pudo publicar la notificación discreta", e)
                },
            )
        }

        override fun postAlert(alert: ActiveAlert) {
            runCatching {
                ReminderNotifications.postAlert(this@ReminderAlertService, alert, channelId())
            }.onFailure { logReminderFailure("no se pudo publicar el aviso desde el servicio", it) }
        }

        override fun cancelAlert(key: ReminderKey) {
            runCatching { ReminderNotifications.cancelAlert(this@ReminderAlertService, key) }
                .onFailure { logReminderFailure("no se pudo cancelar el aviso desde el servicio", it) }
        }

        override fun isNotificationActive(alert: ActiveAlert): Boolean =
            isNotificationActive(ReminderNotifications.notificationId(alert.key))

        override fun stopForeground() {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }

        override fun stopSelfResult(startId: Int) {
            this@ReminderAlertService.stopSelfResult(startId)
            runCatching { testOnStopSelf?.invoke() }
        }

        override fun scheduleTimeout(delayMs: Long, action: () -> Unit): () -> Unit {
            val runnable = Runnable { action() }
            mainHandler.postDelayed(runnable, delayMs)
            return { mainHandler.removeCallbacks(runnable) }
        }

        override fun postToMain(action: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                action()
            } else {
                mainHandler.post(action)
            }
        }

        override fun visibleAlerts(): List<ActiveAlert> =
            runCatching { runtime().visibleAlerts() }.getOrDefault(emptyList())
    }

    private val logic = ReminderAlertServiceLogic(host)

    private fun channelId(): String = testChannelIdOverride ?: ReminderNotifications.CHANNEL_ID

    private fun runtime(): ReminderAlarmRuntime =
        testRuntimeOverride ?: ReminderRuntime.get(this)

    override fun onCreate() {
        super.onCreate()
        // Si falla la creación del canal no se puede abandonar el arranque sin
        // llamar a startForeground: el sistema mataría el proceso por plazo.
        runCatching { ReminderNotifications.ensureChannel(this, channelId()) }
    }

    private fun minimalNotification(): Notification =
        ReminderNotifications.buildMinimal(this, channelId())

    private fun startForegroundOrSimulateDenial(id: Int, notification: Notification) {
        startForeground(
            id,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        if (testFailStartForeground) {
            // El sistema ya recibió un startForeground válido (así limpia
            // fgRequired en la negativa real) y aquí se simula la negativa.
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            throw IllegalStateException("primer plano denegado por prueba")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ReminderStartDispatch.dispatch(
            startId = startId,
            readAction = { intent?.action },
            readAlert = { ReminderNotifications.alertFromIntent(intent) },
            readKey = { ReminderNotifications.keyFromIntent(intent) },
            runtime = { runtime() },
            logic = logic,
        )
        return START_NOT_STICKY
    }

    private fun isNotificationActive(id: Int): Boolean = runCatching {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.activeNotifications.any { it.id == id }
    }.getOrDefault(false)

    private fun acquireWake(timeoutMs: Long) {
        runCatching {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            val existing = wakeLock
            if (existing != null && existing.isHeld) {
                existing.release()
            }
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        }
    }

    private fun releaseWake() {
        wakeLock?.let { lock ->
            runCatching { if (lock.isHeld) lock.release() }
        }
        wakeLock = null
    }

    override fun onDestroy() {
        logic.onDestroy()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "Reminders"
        private const val WAKE_LOCK_TAG = "reminders:alert"
        const val DISCREET_NOTIFICATION_ID = ReminderAlertServiceLogic.DISCREET_NOTIFICATION_ID
        const val ALARM_RESULT_TIMEOUT_MS = ReminderAlertServiceLogic.ALARM_RESULT_TIMEOUT_MS
        const val PRE_SOUND_WAKE_LOCK_TIMEOUT_MS =
            ReminderAlertServiceLogic.PRE_SOUND_WAKE_LOCK_TIMEOUT_MS

        /** Sustitutos de pruebas instrumentadas; en la app son siempre null. */
        @Volatile
        var testRuntimeOverride: ReminderAlarmRuntime? = null

        @Volatile
        var testChannelIdOverride: String? = null

        @Volatile
        var testOnStopSelf: (() -> Unit)? = null

        @Volatile
        var testFailStartForeground: Boolean = false

        fun resetTestOverrides() {
            testRuntimeOverride = null
            testChannelIdOverride = null
            testOnStopSelf = null
            testFailStartForeground = false
        }

        // Android 15 (API 35+) niega arrancar un primer plano mediaPlayback
        // desde BOOT_COMPLETED a apps con targetSdk 35 o mayor; aquí también
        // se captura cualquier negativa del sistema y el aviso con botones
        // se publica igual como notificación.
        fun show(context: Context, alert: ActiveAlert) {
            val app = context.applicationContext ?: context
            val intent = ReminderNotifications.fillAlertIntent(
                Intent(app, ReminderAlertService::class.java)
                    .setAction(ReminderNotifications.ACTION_SHOW),
                alert,
            )
            try {
                app.startForegroundService(intent)
            } catch (e: RuntimeException) {
                Log.e(TAG, "no se pudo mostrar el aviso en primer plano", e)
                runCatching { ReminderNotifications.postAlert(app, alert) }
                    .onFailure { logReminderFailure("no se pudo publicar el aviso de respaldo", it) }
            }
        }

        fun hide(context: Context) {
            val app = context.applicationContext ?: context
            try {
                app.startService(
                    Intent(app, ReminderAlertService::class.java)
                        .setAction(ReminderNotifications.ACTION_HIDE),
                )
            } catch (e: RuntimeException) {
                Log.e(TAG, "no se pudo ocultar el aviso", e)
            }
        }

        fun startAlarm(context: Context, key: ReminderKey) {
            val app = context.applicationContext ?: context
            val intent = Intent(app, ReminderAlertService::class.java)
                .setAction(ReminderNotifications.ACTION_ALARM)
                .putExtra(ReminderNotifications.EXTRA_OCURRENCIA, key.ocurrencia)
                .putExtra(ReminderNotifications.EXTRA_VENCIMIENTO, key.vencimiento)
            try {
                app.startForegroundService(intent)
            } catch (e: RuntimeException) {
                Log.e(TAG, "no se pudo arrancar el servicio de alarma", e)
                runCatching { ReminderRuntime.get(app).onLocalAlarm(key) {} }
            }
        }
    }
}
