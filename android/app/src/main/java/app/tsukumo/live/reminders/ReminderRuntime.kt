package app.tsukumo.live.reminders

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.CorePhase
import app.tsukumo.live.escucha.ListeningStatus
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Componente propio de recordatorios en Android. Todo el motor, el archivo y
 * las consultas corren en hilos trabajadores: el hilo principal y el de
 * captura solo encolan eventos o pintan avisos. WakeWordService solo lo
 * arranca, lo para y le avisa de «Oye Jarvis» y del fin de una conversación.
 */
class ReminderRuntime private constructor(context: Context) : ReminderAlarmRuntime {
    private val appContext = context.applicationContext ?: context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "reminders-engine").apply { isDaemon = true }
    }
    private val networkExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "reminders-net").apply { isDaemon = true }
    }
    private val store = FileReminderStore(Settings.deviceProtectedFilesDir(appContext))
    private val alarms = AndroidReminderAlarms(appContext)
    private val player = ReminderTonePlayer(appContext)
    private val client = CoreRemindersClient(
        onUnauthorized = { token -> CoreLink.markRevoked(appContext, token) },
    )
    @Volatile
    private var engineRef: ReminderEngine? = null
    @Volatile
    private var syncRef: ReminderSync? = null
    @Volatile
    private var loaded = false
    private val publisher = ReminderAlertPublisher(
        postAlert = { alert ->
            runCatching { ReminderNotifications.postAlert(appContext, alert) }
                .onFailure { logReminderFailure("no se pudo publicar el aviso", it) }
        },
        cancelAlert = { key ->
            runCatching { ReminderNotifications.cancelAlert(appContext, key) }
                .onFailure { logReminderFailure("no se pudo cancelar el aviso", it) }
        },
        showService = { alert -> ReminderAlertService.show(appContext, alert) },
        hideService = { ReminderAlertService.hide(appContext) },
        broadcastAlert = ::broadcastAlert,
    )
    private val core = ReminderRuntimeCore(
        ensureEngine = { ensureEngine() },
        getSync = { syncRef },
        publisher = publisher,
        scheduleTick = { scheduleTickFromWorker() },
        requestDrain = { requestDrainActions() },
        dispatch = { action -> mainHandler.post(action) },
        onError = { message, error -> Log.e(TAG, message, error) },
    )
    private val delivery = ReminderAlarmDelivery(
        quickCheck = { key ->
            callEngine { ensureEngine().let { syncRef } }?.safeQuickCheck(key)
        },
        deliver = { key, onResult ->
            engineExecutor.execute {
                guarded {
                    core.deliverLocalAlarm(key) { alerts ->
                        mainHandler.post { onResult(alerts) }
                    }
                }
            }
        },
    )
    private val tickScheduler = ReminderTickScheduler()
    private val polling = AtomicBoolean(false)
    private val pollAgain = AtomicBoolean(false)
    private val draining = AtomicBoolean(false)
    private val drainAgain = AtomicBoolean(false)
    @Volatile
    private var started = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val corePhaseListener: (CorePhase) -> Unit = { phase ->
        if (phase == CorePhase.CONNECTED) {
            Log.i(TAG, "Core conectado; consultando recordatorios")
            requestPoll()
        }
    }
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            requestPoll()
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }
    private val tickRunnable = Runnable {
        engineExecutor.execute {
            guarded { core.tick() }
        }
    }

    fun start() {
        if (started) return
        started = true
        CoreLink.addListener(corePhaseListener)
        registerNetworkCallback()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        requestPoll()
        engineExecutor.execute {
            guarded {
                ensureEngine()
                scheduleTickFromWorker()
                requestDrainActions()
            }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        mainHandler.removeCallbacks(pollRunnable)
        CoreLink.removeListener(corePhaseListener)
        unregisterNetworkCallback()
    }

    fun rearmNow(onDone: () -> Unit) {
        engineExecutor.execute {
            guarded {
                ensureEngine().rearm()
                scheduleTickFromWorker()
            }
            mainHandler.post { onDone() }
        }
    }

    fun isLoaded(): Boolean = loaded

    override fun visibleAlerts(): List<ActiveAlert> = core.visibleAlerts()

    fun onWakeWordDetected() {
        engineExecutor.execute {
            guarded { core.onWakeWordDetected() }
        }
    }

    fun onConversationIdle() {
        engineExecutor.execute {
            guarded { core.onConversationIdle() }
        }
    }

    override fun onLocalAlarm(key: ReminderKey, onResult: (List<ActiveAlert>) -> Unit) {
        if (!ListeningStatus.isRunning) {
            networkExecutor.execute {
                delivery.onLocalAlarm(isListening = false, key = key, onResult = onResult)
            }
        } else {
            delivery.onLocalAlarm(isListening = true, key = key, onResult = onResult)
        }
    }

    /** [onDone] corre en el hilo principal cuando la acción ya quedó guardada o falló. */
    fun userAction(
        key: ReminderKey,
        type: ReminderActionType,
        minutos: Int = 10,
        onDone: () -> Unit = {},
    ) {
        testUserActionHook?.let {
            it(key, type)
            onDone()
            return
        }
        engineExecutor.execute {
            guarded { core.userAction(key, type, minutos, onDone) }
        }
    }

    fun onTimeChanged() {
        engineExecutor.execute {
            guarded { core.onTimeChanged() }
        }
    }

    fun requestState() {
        engineExecutor.execute {
            guarded { core.requestState() }
        }
    }

    @Synchronized
    private fun ensureEngine(): ReminderEngine {
        engineRef?.let {
            loaded = true
            return it
        }
        val created = ReminderEngine(
            store = store,
            clock = System::currentTimeMillis,
            alarms = alarms,
            player = player,
            conversationActive = { ListeningStatus.isLiveSessionActive },
            onAlertsChanged = ::onEngineAlertsChanged,
            onAlertRetired = { core.onEngineAlertRetired(it) },
            elapsedClock = SystemClock::elapsedRealtime,
            onEffectError = { logReminderFailure("fallo de sonido o aviso", it) },
            onStoreHealth = { saved, error ->
                val place = "no se pudo guardar el estado de recordatorios"
                when {
                    saved -> Log.i(TAG, "estado de recordatorios guardado de nuevo")
                    error != null -> logReminderFailure(place, error)
                    else -> Log.e(TAG, place)
                }
            },
        )
        engineRef = created
        syncRef = ReminderSync(
            engine = created,
            client = client,
            enrollment = { CoreLink.refreshEnrollmentSnapshot(appContext).enrollment },
            isListening = { ListeningStatus.isRunning },
        )
        created.rearm()
        // «Listo» solo después de publicar: antes, la pantalla vería la lista vacía.
        loaded = true
        return created
    }

    private fun <T> callEngine(block: (ReminderEngine) -> T): T? {
        return try {
            val future = engineExecutor.submit(Callable {
                guardedValue { block(ensureEngine()) }
            })
            future.get()
        } catch (_: Throwable) {
            null
        }
    }

    private fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.e(TAG, "fallo en el hilo de recordatorios", e)
        }
    }

    private fun <T> guardedValue(block: () -> T): T? = try {
        block()
    } catch (e: Throwable) {
        Log.e(TAG, "fallo en el hilo de recordatorios", e)
        null
    }

    private fun onEngineAlertsChanged(alerts: List<ActiveAlert>) {
        core.onEngineAlertsChanged(alerts)
    }

    private fun requestPoll() {
        if (!polling.compareAndSet(false, true)) {
            pollAgain.set(true)
            return
        }
        networkExecutor.execute {
            try {
                do {
                    pollAgain.set(false)
                    guarded {
                        callEngine { ensureEngine() } ?: return@guarded
                        core.poll()
                    }
                } while (pollAgain.get() && started)
            } finally {
                polling.set(false)
                if (pollAgain.get() && started) requestPoll()
            }
        }
    }

    private fun requestDrainActions() {
        if (!draining.compareAndSet(false, true)) {
            drainAgain.set(true)
            return
        }
        networkExecutor.execute {
            try {
                do {
                    drainAgain.set(false)
                    guarded {
                        callEngine { ensureEngine() } ?: return@guarded
                        core.drainActions()
                    }
                } while (drainAgain.get() && started)
            } finally {
                draining.set(false)
                if (drainAgain.get() && started) requestDrainActions()
            }
        }
    }

    private fun scheduleTickFromWorker() {
        val delay = runCatching { ensureEngine().nextTickDelayMs() }.getOrNull()
        mainHandler.post {
            mainHandler.removeCallbacks(tickRunnable)
            // Corre aunque la escucha esté detenida: el turno de sonido, la
            // cola y los diferidos vencen con el reloj interno del motor.
            tickScheduler.scheduleTick(delay, ListeningStatus.isRunning) { ms ->
                mainHandler.postDelayed(tickRunnable, ms)
            }
        }
    }

    private fun broadcastAlert(alert: ActiveAlert?) {
        val intent = Intent(ACTION_ALERT_STATE).setPackage(appContext.packageName)
        if (alert == null) {
            intent.putExtra(EXTRA_HAS_ALERT, false)
        } else {
            ReminderNotifications.fillAlertIntent(intent, alert)
            intent.putExtra(EXTRA_HAS_ALERT, true)
        }
        runCatching { appContext.sendBroadcast(intent, alertPermission(appContext)) }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        try {
            val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "red disponible; consultando recordatorios")
                    requestPoll()
                }
            }
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        } catch (e: RuntimeException) {
            Log.w(TAG, "no se pudo observar la red", e)
        }
    }

    private fun unregisterNetworkCallback() {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            val manager = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            manager.unregisterNetworkCallback(callback)
        }
    }

    companion object {
        private const val TAG = "Reminders"
        private const val POLL_INTERVAL_MS = 30_000L
        const val ACTION_ALERT_STATE = "app.tsukumo.live.REMINDER_ALERT_STATE"
        const val EXTRA_HAS_ALERT = "has_alert"

        fun alertPermission(context: Context): String =
            "${context.packageName}.permission.REMINDER_INTERNAL"

        @Volatile
        private var instance: ReminderRuntime? = null

        @Volatile
        var testUserActionHook: ((ReminderKey, ReminderActionType) -> Unit)? = null

        @Volatile
        var testRearmOnBootHook: (() -> Unit)? = null

        @Volatile
        var testOnTimeChangedHook: (() -> Unit)? = null

        fun get(context: Context): ReminderRuntime {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val app = context.applicationContext ?: context
                return ReminderRuntime(app).also { instance = it }
            }
        }

        /** Arranca la consulta periódica desde el servicio de escucha. */
        fun startPolling(context: Context) {
            runCatching { get(context).start() }
                .onFailure { Log.w(TAG, "no se pudo iniciar la consulta", it) }
        }

        fun stopPolling() {
            runCatching { instance?.stop() }
        }

        /** Re-arma lo guardado tras reiniciar, antes del primer desbloqueo. */
        fun rearmOnBoot(context: Context, onDone: () -> Unit = {}) {
            val hook = testRearmOnBootHook
            if (hook != null) {
                runCatching { hook() }
                    .onFailure { Log.w(TAG, "no se pudo re-armar tras reiniciar", it) }
                onDone()
                return
            }
            runCatching { get(context).rearmNow(onDone) }
                .onFailure {
                    Log.w(TAG, "no se pudo re-armar tras reiniciar", it)
                    onDone()
                }
        }

        fun onTimeChanged(context: Context) {
            val hook = testOnTimeChangedHook
            if (hook != null) {
                hook()
                return
            }
            runCatching { get(context).onTimeChanged() }
                .onFailure { Log.w(TAG, "no se pudo reancigar el reloj", it) }
        }
    }
}
