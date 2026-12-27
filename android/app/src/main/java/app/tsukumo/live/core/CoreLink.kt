package app.tsukumo.live.core

import app.tsukumo.live.ajustes.Settings
import android.content.Context
import android.util.Log
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * One SSE connection per process. The activity and the microphone service
 * each hold a reference; the stream stays up while either is alive.
 * A 401 marks the enrollment revoked and does not reconnect.
 */
object CoreLink {
    @Volatile
    var phase: CorePhase = CorePhase.IDLE
        private set

    private val listeners = CopyOnWriteArrayList<(CorePhase) -> Unit>()
    private val liveListeners = CopyOnWriteArrayList<(SseEvent) -> Unit>()
    private val initLock = Any()
    private val operations = AtomicInteger()

    /** Hay un registro o un desenrolado en curso, lo haya lanzado la pantalla que sea. */
    val busy: Boolean get() = operations.get() > 0

    @Volatile
    private var machine: CoreCoordinator? = null

    @Volatile
    private var reader: EnrollmentReader? = null

    @Volatile
    private var appContext: Context? = null

    fun addListener(listener: (CorePhase) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (CorePhase) -> Unit) {
        listeners.remove(listener)
    }

    fun addLiveEventListener(listener: (SseEvent) -> Unit) {
        liveListeners.add(listener)
    }

    fun removeLiveEventListener(listener: (SseEvent) -> Unit) {
        liveListeners.remove(listener)
    }

    fun activeEnrollment(context: Context): StoredEnrollment? = try {
        machine(context).activeEnrollment()
    } catch (error: Exception) {
        Log.w(TAG, "enrollment unreadable", error)
        null
    }

    fun acquire(context: Context) {
        machine(context).acquire()
    }

    fun release() {
        machine?.release()
    }

    /**
     * Un 401 solo borra el registro si [rejectedToken] sigue siendo el guardado.
     * Así un stream o una sesión con el token viejo no borra uno nuevo.
     */
    fun markRevoked(context: Context, rejectedToken: String) {
        try {
            machine(context).markRevoked(rejectedToken)
        } catch (error: Exception) {
            Log.w(TAG, "markRevoked failed", error)
        }
    }

    /** Un evento `revoked` del servidor no trae token: revoca el vigente. */
    fun revokeCurrent(context: Context) {
        try {
            machine(context).revokeCurrent()
        } catch (error: Exception) {
            Log.w(TAG, "revokeCurrent failed", error)
        }
    }

    /**
     * Stops the stream, deletes the enrollment file and drops the keystore key.
     * Returns false when the file or the key is still there.
     */
    fun unenroll(context: Context): Boolean = tracked {
        try {
            machine(context).unenroll()
        } catch (error: Exception) {
            Log.w(TAG, "unenroll failed", error)
            publish(CorePhase.FAILED)
            false
        }
    }

    fun enrollmentState(context: Context): CoreEnrollmentState =
        enrollmentSnapshot(context).state

    /**
     * Estado y registro de una sola lectura, para que la ruta Core nunca se
     * decida con un estado enrolado y un registro nulo.
     */
    fun enrollmentSnapshot(context: Context): EnrollmentSnapshot =
        try {
            reader(context).snapshot()
        } catch (error: Exception) {
            Log.w(TAG, "enrollment unreadable", error)
            EnrollmentSnapshot.unreadable()
        }

    /** Relee en el hilo que llama; ver [EnrollmentReader.refresh]. */
    fun refreshEnrollmentSnapshot(context: Context): EnrollmentSnapshot =
        try {
            reader(context).refresh()
        } catch (error: Exception) {
            Log.w(TAG, "enrollment unreadable", error)
            EnrollmentSnapshot.unreadable()
        }

    private fun readSnapshot(context: Context): EnrollmentSnapshot = try {
        machine(context).enrollmentSnapshot()
    } catch (error: Exception) {
        Log.w(TAG, "enrollment unreadable", error)
        EnrollmentSnapshot.unreadable()
    }

    fun savedEndpoint(context: Context): EnrollmentPeek? = try {
        machine(context).peek()
    } catch (error: Exception) {
        Log.w(TAG, "enrollment unreadable", error)
        null
    }

    fun enroll(context: Context, rawUrl: String, rawPin: String, rawToken: String): EnrollResult = tracked {
        try {
            machine(context).enroll(rawUrl, rawPin, rawToken)
        } catch (error: Exception) {
            Log.w(TAG, "enroll failed", error)
            EnrollResult.Rejected(EnrollProblem.UNREACHABLE)
        }
    }

    /** Marca [busy] mientras corre [operation] y avisa cuando ya no lo está. */
    private inline fun <T> tracked(operation: () -> T): T {
        operations.incrementAndGet()
        try {
            return operation()
        } finally {
            operations.decrementAndGet()
            notifyRefreshed()
        }
    }

    private fun machine(context: Context): CoreCoordinator {
        machine?.let { return it }
        synchronized(initLock) {
            machine?.let { return it }
            val app = context.applicationContext
            val protected = deviceProtected(app)
            val cipher = AndroidTokenCipher(protected)
            val store = EnrollmentStore(protected.filesDir, cipher)
            return buildCoordinator(
                store = store,
                // Primero la clave: si falla, queda el archivo y se puede reintentar.
                erase = {
                    cipher.deleteKey()
                    store.delete()
                },
                openClient = { loaded, listener ->
                    val http = CoreHttpClient()
                    LiveEventsClient(
                        connect = { http.openEvents(loaded.baseUrl, loaded.pin, loaded.token) },
                        cancel = { http.cancel() },
                        listener = listener,
                    )
                },
                checkHealth = { url, pin -> CoreHttpClient().checkHealth(url, pin) },
                probeEvents = { url, pin, token -> CoreHttpClient().probeEvents(url, pin, token) },
                onInfo = { message -> Log.i(TAG, message) },
                onError = { message, error -> Log.w(TAG, message, error) },
                onVoice = { Settings.setCoreVoice(app, it) },
            ).also { coordinator ->
                machine = coordinator
                appContext = app
                reader = newReader { coordinator.enrollmentSnapshot() }
            }
        }
    }

    /**
     * Cableado único del coordinador para producción y pruebas: el aviso de
     * cambio invalida la caché antes de releer y la lectura buena solo la
     * refresca. Si se cambia aquí, las pruebas de la caché tienen que fallar.
     */
    private fun buildCoordinator(
        store: EnrollmentStore,
        erase: () -> Unit,
        openClient: (StoredEnrollment, LiveEventsClient.Listener) -> LiveEventsClient,
        checkHealth: (URL, String) -> Unit,
        probeEvents: (URL, String, String) -> Int,
        onInfo: (String) -> Unit = {},
        onError: (String, Exception) -> Unit = { _, _ -> },
        onVoice: (CoreVoice) -> Unit = {},
    ): CoreCoordinator = CoreCoordinator(
        store = store,
        erase = erase,
        openClient = openClient,
        checkHealth = checkHealth,
        probeEvents = probeEvents,
        onPhase = ::publish,
        onInfo = onInfo,
        onError = onError,
        onVoice = onVoice,
        onLiveEvent = ::publishLive,
        onEnrollmentChanged = ::enrollmentChanged,
        onEnrollmentRead = ::enrollmentRead,
    )

    private fun reader(context: Context): EnrollmentReader {
        reader?.let { return it }
        machine(context)
        // El camino rápido de machine() puede ver machine asignado antes que
        // reader; en ese hueco se lee directo del coordinador ya creado en vez
        // de devolver nulo.
        return reader ?: newReader { readSnapshot(context) }
    }

    private fun newReader(read: () -> EnrollmentSnapshot): EnrollmentReader = EnrollmentReader(
        read = read,
        onRefreshed = ::notifyRefreshed,
        canRefreshInBackground = { appContext != null },
    )

    /** Avisa aunque la fase no cambie: hay un registro recién leído. */
    private fun notifyRefreshed() {
        val current = phase
        for (listener in listeners) {
            runCatching { listener(current) }
        }
    }

    private fun enrollmentChanged() {
        reader?.changed()
    }

    private fun enrollmentRead() {
        reader?.readSucceeded()
    }

    private fun deviceProtected(context: Context): Context =
        if (context.isDeviceProtectedStorage) context else context.createDeviceProtectedStorageContext()

    private fun publish(next: CorePhase) {
        if (phase == next) return
        phase = next
        for (listener in listeners) {
            runCatching { listener(next) }
        }
    }

    private fun publishLive(event: SseEvent) {
        for (listener in liveListeners) {
            runCatching { listener(event) }
        }
    }

    /**
     * Enlaza un coordinador con el mismo cableado que producción para probar
     * la caché sin Context ni Keystore reales. Solo para pruebas JVM.
     */
    internal fun installForTest(
        store: EnrollmentStore,
        erase: () -> Unit = { store.delete() },
        openClient: (StoredEnrollment, LiveEventsClient.Listener) -> LiveEventsClient =
            { _, _ -> throw IllegalStateException("no stream") },
        checkHealth: (URL, String) -> Unit = { _, _ -> },
        probeEvents: (URL, String, String) -> Int = { _, _, _ -> 200 },
    ): CoreCoordinator = synchronized(initLock) {
        val coordinator = buildCoordinator(
            store = store,
            erase = erase,
            openClient = openClient,
            checkHealth = checkHealth,
            probeEvents = probeEvents,
        )
        machine = coordinator
        appContext = null
        reader = newReader { coordinator.enrollmentSnapshot() }
        phase = CorePhase.IDLE
        coordinator
    }

    internal fun resetForTest() {
        synchronized(initLock) {
            machine = null
            appContext = null
            reader = null
            phase = CorePhase.IDLE
            listeners.clear()
            liveListeners.clear()
        }
    }

    internal fun enrollmentChangedForTest() {
        enrollmentChanged()
    }

    internal fun clearCacheForTest() {
        reader = null
    }

    private const val TAG = "CoreLink"
}
