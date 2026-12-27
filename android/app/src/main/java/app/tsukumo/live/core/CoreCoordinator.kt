package app.tsukumo.live.core

import java.io.IOException
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Programa un reintento fuera del hilo principal y devuelve cómo cancelarlo.
 * Inyectable para probar la espera sin dormir de verdad.
 */
internal fun interface RetryTimer {
    fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit
}

/**
 * Espera creciente con tope, sin límite de intentos: mientras alguien sostenga
 * el enlace se sigue reintentando, y el tope evita esperar más de un minuto.
 * `null` solo para un intento negativo.
 */
internal fun startupRetryDelayMs(attempt: Int): Long? {
    if (attempt < 0) return null
    val shift = attempt.coerceAtMost(MAX_BACKOFF_SHIFT)
    return (STARTUP_RETRY_BASE_MS shl shift).coerceAtMost(STARTUP_RETRY_MAX_MS)
}

private const val MAX_BACKOFF_SHIFT = 16
private const val STARTUP_RETRY_BASE_MS = 250L
private const val STARTUP_RETRY_MAX_MS = 45_000L

internal object ThreadRetryTimer : RetryTimer {
    override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
        val cancelled = AtomicBoolean(false)
        val thread = Thread({
            try {
                Thread.sleep(delayMillis)
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (!cancelled.get()) action()
        }, "core-retry").apply {
            isDaemon = true
            start()
        }
        return {
            cancelled.set(true)
            thread.interrupt()
        }
    }
}

/**
 * One enrollment file and one SSE client. [unenroll] holds [gate] across the
 * delete, and bumps [epoch] so an [enroll] that is still on the network
 * cannot write the file back or start the stream.
 */
internal class CoreCoordinator(
    private val store: EnrollmentStore,
    private val erase: () -> Unit,
    private val openClient: (StoredEnrollment, LiveEventsClient.Listener) -> LiveEventsClient,
    private val checkHealth: (URL, String) -> Unit,
    private val probeEvents: (URL, String, String) -> Int,
    private val onPhase: (CorePhase) -> Unit,
    private val onInfo: (String) -> Unit = {},
    private val onError: (String, Exception) -> Unit = { _, _ -> },
    private val onLiveEvent: (SseEvent) -> Unit = {},
    /** Quién sirve la voz, según el canal de eventos vigente. */
    private val onVoice: (CoreVoice) -> Unit = {},
    private val retryTimer: RetryTimer = ThreadRetryTimer,
    private val onEnrollmentChanged: () -> Unit = {},
    /** La lectura del registro salió bien al arrancar: refresca, no invalida. */
    private val onEnrollmentRead: () -> Unit = onEnrollmentChanged,
) {
    private val gate = Any()
    private var epoch = 0L
    private var holders = 0
    private var client: LiveEventsClient? = null
    private var thread: Thread? = null
    private var startupRetry: (() -> Unit)? = null
    private var startupRetryGeneration = 0L
    private var startupAttempt = 0
    private val pendingRevocations = LinkedHashSet<PendingRevocation>()
    private var revocationRetry: (() -> Unit)? = null
    private var revocationRetryGeneration = 0L
    private var revocationAttempt = 0

    /**
     * Token cuya revocación no se pudo escribir en disco. Mientras siga siendo
     * el guardado, [enrollmentState] y [enrollmentSnapshot] lo tratan como
     * REVOKED aunque el archivo todavía diga ENROLLED: la notificación y la
     * pantalla no pueden seguir mostrando un registro que ya no sirve.
     */
    @Volatile
    private var revokedTokenInMemory: String? = null

    /**
     * Un 401 trae [token]. Un evento de revocación trae [fingerprint], la
     * identidad cifrada leída antes de que el Keystore fallara, para no borrar
     * después un registro nuevo.
     */
    private data class PendingRevocation(val token: String?, val fingerprint: String? = null)

    @Volatile
    var phase: CorePhase = CorePhase.IDLE
        private set

    fun acquire() {
        synchronized(gate) {
            holders += 1
            if (holders == 1) {
                startLocked()
                // Alguien vuelve a usar el enlace: se retoman las revocaciones
                // que quedaron pendientes mientras no había nadie.
                if (pendingRevocations.isNotEmpty()) ensureRevocationRetryLocked()
            }
        }
    }

    fun release() {
        synchronized(gate) {
            holders = (holders - 1).coerceAtLeast(0)
            if (holders > 0) return
            // Sin nadie usando el enlace no se reintenta la revocación; los
            // pendientes se conservan y se retoman en el siguiente acquire.
            cancelRevocationRetryLocked()
            detachLocked()
        }
    }

    /** @return false when the file or the key could not be removed. */
    fun unenroll(): Boolean {
        synchronized(gate) {
            epoch += 1
            detachLocked()
            pendingRevocations.clear()
            cancelRevocationRetryLocked()
            val origin = try {
                store.peek()?.baseUrl
            } catch (_: Exception) {
                null
            }
            val cleared = try {
                erase()
                true
            } catch (error: Exception) {
                onError("unenroll failed", error)
                false
            }
            if (cleared) {
                // Si el borrado falla, la marca en memoria es lo único que
                // impide volver a usar un token revocado.
                revokedTokenInMemory = null
                onInfo("enrolamiento borrado origen=${origin ?: "sin registro"}")
            }
            setPhase(if (cleared) CorePhase.IDLE else CorePhase.FAILED)
            onEnrollmentChanged()
            return cleared
        }
    }

    fun peek(): EnrollmentPeek? = store.peek()

    fun enrollmentState(): CoreEnrollmentState = enrollmentSnapshot().state

    fun enrollmentSnapshot(): EnrollmentSnapshot {
        val stored = store.snapshot()
        val revoked = revokedTokenInMemory
        if (revoked != null &&
            stored.state == CoreEnrollmentState.ENROLLED &&
            stored.enrollment?.token == revoked
        ) {
            return EnrollmentSnapshot(CoreEnrollmentState.REVOKED, null)
        }
        return stored
    }

    /**
     * Un 401 llega con el token que lo provocó. Solo revoca si ese token sigue
     * siendo el guardado bajo [gate]: un stream o una sesión abiertos con el
     * token viejo no pueden borrar un registro recién guardado.
     */
    fun markRevoked(rejectedToken: String) {
        synchronized(gate) {
            revokeIfCurrentLocked(rejectedToken)
        }
    }

    /**
     * Revoca el registro vigente sin conocer su token (un evento `revoked` del
     * servidor). Bajo [gate] la lectura y el borrado son atómicos.
     */
    fun revokeCurrent() {
        synchronized(gate) {
            val stored = try {
                store.load()
            } catch (error: Exception) {
                onError("enrollment unreadable", error)
                enqueueRevocationLocked(PendingRevocation(token = null, fingerprint = fingerprintOrNull()))
                return
            }
            if (stored == null || stored.revoked || stored.token.isEmpty()) return
            revokeEnrollmentLocked(stored.token)
        }
    }

    fun activeEnrollment(): StoredEnrollment? {
        val loaded = try {
            store.load()
        } catch (error: Exception) {
            onError("enrollment unreadable", error)
            return null
        } ?: return null
        if (loaded.revoked || loaded.token.isEmpty() || loaded.token == revokedTokenInMemory) return null
        return loaded
    }

    fun enroll(rawUrl: String, rawPin: String, rawToken: String): EnrollResult {
        val generation = synchronized(gate) { epoch }
        return try {
            EnrollmentSession(
                checkHealth = checkHealth,
                probeEvents = probeEvents,
                store = store,
                commit = { url, pin, token ->
                    synchronized(gate) {
                        if (epoch != generation) return@synchronized false
                        store.save(url, pin, token)
                        // Un registro nuevo manda: las revocaciones pendientes
                        // eran contra el registro anterior y lo borrarían en el
                        // siguiente reintento.
                        pendingRevocations.clear()
                        cancelRevocationRetryLocked()
                        revokedTokenInMemory = null
                        onInfo("enrolamiento guardado origen=${CoreUrl.format(url)}")
                        detachLocked()
                        if (holders > 0) startLocked()
                        onEnrollmentChanged()
                        true
                    }
                },
            ).enroll(rawUrl, rawPin, rawToken)
        } catch (error: TokenKeyUnusable) {
            onError("enroll key unusable", error)
            EnrollResult.Rejected(EnrollProblem.KEY_UNUSABLE)
        } catch (error: TokenEncryptFailed) {
            onError("enroll storage failed", error)
            EnrollResult.Rejected(EnrollProblem.STORAGE)
        } catch (error: IOException) {
            // La red ya se traduce dentro de [EnrollmentSession]: aquí solo falla la escritura.
            onError("enroll failed", error)
            EnrollResult.Rejected(EnrollProblem.STORAGE)
        } catch (error: Exception) {
            onError("enroll failed", error)
            EnrollResult.Rejected(EnrollProblem.UNREACHABLE)
        }
    }

    private fun startLocked() {
        startupRetry = null
        val loaded = try {
            store.load()
        } catch (error: Exception) {
            onError("enrollment unreadable", error)
            scheduleStartupRetryLocked()
            return
        }
        startupAttempt = 0
        // La lectura salió bien: se refresca la caché que ven la pantalla y la
        // detección, y se avisa aunque la fase no cambie. Si la actividad leyó
        // antes y falló, el servicio que entra después no hereda ese UNREADABLE.
        onEnrollmentRead()
        when {
            loaded == null -> setPhase(CorePhase.IDLE)
            loaded.revoked || loaded.token == revokedTokenInMemory -> setPhase(CorePhase.REVOKED)
            else -> startThreadLocked(loaded)
        }
    }

    /** El aviso de FAILED se queda visible y se reintenta; al leer bien se republica la fase. */
    private fun scheduleStartupRetryLocked() {
        val delay = startupRetryDelayMs(startupAttempt) ?: run {
            setPhase(CorePhase.FAILED)
            return
        }
        startupAttempt += 1
        setPhase(CorePhase.FAILED)
        val generation = ++startupRetryGeneration
        startupRetry = retryTimer.schedule(delay) {
            synchronized(gate) {
                if (generation != startupRetryGeneration) return@synchronized
                startupRetry = null
                if (holders > 0) startLocked()
            }
        }
    }

    private fun cancelStartupRetryLocked() {
        startupRetryGeneration += 1
        startupRetry?.invoke()
        startupRetry = null
        startupAttempt = 0
    }

    private fun startThreadLocked(loaded: StoredEnrollment) {
        lateinit var events: LiveEventsClient
        events = openClient(loaded, object : LiveEventsClient.Listener {
            override fun onConnected() = ifActive(events) {
                setPhase(CorePhase.CONNECTED)
            }

            override fun onReconnecting(delayMs: Long) = ifActive(events) {
                onInfo("sse reconnect in ${delayMs}ms")
                setPhase(CorePhase.RECONNECTING)
            }

            override fun onRevoked() = ifActive(events) {
                revokeIfCurrentLocked(loaded.token)
            }

            override fun onEvent(event: SseEvent) = ifActive(events) {
                onInfo("sse event ${event.name}")
                if (event.name == LiveEvent.VOICE) {
                    // Si guardar falla, el canal sigue y queda lo anterior.
                    CoreVoice.from(event.data)?.let { runCatching { onVoice(it) } }
                }
                onLiveEvent(event)
            }
        })
        client = events
        setPhase(CorePhase.RECONNECTING)
        thread = Thread({
            try {
                events.run()
            } catch (error: Exception) {
                ifActive(events) {
                    onError("sse stopped", error)
                    setPhase(CorePhase.FAILED)
                }
            }
        }, "core-events").also {
            it.isDaemon = true
            it.start()
        }
    }

    /**
     * El llamador ya tiene [gate]. Revoca solo si el token rechazado sigue
     * siendo el guardado. Si la lectura falla, el 401 queda pendiente: no se
     * pierde, y al leer bien se compara con el registro de ese momento.
     */
    private fun revokeIfCurrentLocked(rejectedToken: String) {
        val stored = try {
            store.load()
        } catch (error: Exception) {
            onError("enrollment unreadable", error)
            enqueueRevocationLocked(PendingRevocation(token = rejectedToken))
            return
        } ?: return
        if (stored.revoked || stored.token.isEmpty()) return
        if (stored.token != rejectedToken) {
            // El 401 es de un token viejo: no se revoca el vigente, pero la
            // lectura salió bien y la caché no puede quedarse con el token
            // anterior. Se refresca y se avisa.
            onEnrollmentChanged()
            return
        }
        revokeEnrollmentLocked(stored.token)
    }

    /** El llamador ya tiene [gate]. Borra el token, corta el SSE y publica REVOKED. */
    private fun revokeEnrollmentLocked(token: String) {
        revokedTokenInMemory = token
        try {
            store.markRevoked()
        } catch (error: Exception) {
            // El aviso de REVOKED es lo que ve el dueño; un disco lleno no
            // puede ocultarlo. Se recuerda el token en memoria y se reintenta
            // la escritura.
            onError("revocation write failed", error)
            enqueueRevocationLocked(PendingRevocation(token = token))
        }
        detachLocked()
        setPhase(CorePhase.REVOKED)
        onEnrollmentChanged()
    }

    private fun fingerprintOrNull(): String? = runCatching { store.tokenFingerprint() }.getOrNull()

    private fun enqueueRevocationLocked(pending: PendingRevocation) {
        pendingRevocations.remove(pending)
        pendingRevocations.add(pending)
        ensureRevocationRetryLocked()
    }

    private fun ensureRevocationRetryLocked() {
        // Sin nadie sosteniendo el enlace no se programa: [acquire] retoma los
        // pendientes. Si no, un 401 que llega en ese hueco reintentaría igual.
        if (holders == 0) return
        if (revocationRetry != null || pendingRevocations.isEmpty()) return
        val delay = startupRetryDelayMs(revocationAttempt) ?: return
        revocationAttempt += 1
        val generation = ++revocationRetryGeneration
        revocationRetry = retryTimer.schedule(delay) {
            synchronized(gate) {
                if (generation != revocationRetryGeneration) return@synchronized
                revocationRetry = null
                retryPendingRevocationsLocked()
            }
        }
    }

    private fun cancelRevocationRetryLocked() {
        revocationRetryGeneration += 1
        revocationRetry?.invoke()
        revocationRetry = null
        revocationAttempt = 0
    }

    /** El llamador ya tiene [gate]. Reintenta las revocaciones pendientes. */
    private fun retryPendingRevocationsLocked() {
        for (pending in pendingRevocations.toList()) {
            if (pending.token != null) {
                val stored = try {
                    store.load()
                } catch (error: Exception) {
                    onError("enrollment unreadable", error)
                    continue
                }
                pendingRevocations.remove(pending)
                if (stored == null || stored.revoked || stored.token.isEmpty()) continue
                if (stored.token == pending.token) revokeEnrollmentLocked(stored.token)
                continue
            }
            // Sin huella no se puede identificar el registro contra el que iba
            // el evento. Lo más seguro es no borrar nada: el evento no prueba
            // que el registro actual sea el mismo.
            if (pending.fingerprint == null) {
                pendingRevocations.remove(pending)
                continue
            }
            val fingerprint = try {
                store.tokenFingerprint()
            } catch (error: Exception) {
                onError("enrollment unreadable", error)
                continue
            }
            if (fingerprint == null) {
                pendingRevocations.remove(pending)
                continue
            }
            if (pending.fingerprint != fingerprint) {
                // Otro registro, quizá nuevo, ocupó el lugar: el evento viejo
                // no puede borrarlo.
                pendingRevocations.remove(pending)
                continue
            }
            val stored = try {
                store.load()
            } catch (error: Exception) {
                onError("enrollment unreadable", error)
                continue
            }
            pendingRevocations.remove(pending)
            if (stored == null || stored.revoked) continue
            revokeEnrollmentLocked(stored.token)
        }
        if (pendingRevocations.isEmpty()) {
            cancelRevocationRetryLocked()
        } else {
            ensureRevocationRetryLocked()
        }
    }

    /**
     * [stop] closes the socket. [CoreLink.release] runs on the main thread,
     * and closing the stream there can throw [android.os.NetworkOnMainThreadException].
     * The flag is set here; the close runs on a daemon.
     */
    private fun detachLocked() {
        cancelStartupRetryLocked()
        val stopping = client
        val running = thread
        client = null
        thread = null
        stopping?.requestStop()
        running?.interrupt()
        if (stopping == null) return
        Thread({
            stopping.stop()
        }, "core-stop").apply {
            isDaemon = true
            start()
        }
    }

    private fun ifActive(events: LiveEventsClient, block: () -> Unit) {
        synchronized(gate) {
            if (client !== events) return
            block()
        }
    }

    private fun setPhase(next: CorePhase) {
        // Republicar la misma fase cada reintento hacía que la notificación
        // volviera a leer el Keystore en el hilo principal sin cambiar nada.
        if (phase == next) return
        phase = next
        onPhase(next)
    }
}
