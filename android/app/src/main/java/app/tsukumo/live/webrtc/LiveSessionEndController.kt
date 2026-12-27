package app.tsukumo.live.webrtc

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Distingue un DISCONNECTED transitorio de un cierre FAILED o CLOSED.
 *
 * DISCONNECTED, una vez que la peer connection llego a conectar, espera
 * [graceMs] por si ICE se recupera. FAILED y CLOSED terminan enseguida.
 * Si el audio no llego a COMPLETED y el usuario no pidio el cierre,
 * [truncationReason] explica el corte.
 */
internal class LiveSessionEndController(
    private val graceMs: Long,
    private val scheduler: ScheduledExecutorService,
    private val isAudioCompleted: () -> Boolean,
    private val isUserClosed: () -> Boolean,
    private val onSessionEnd: () -> Unit,
) {
    private val truncation = AtomicReference<String?>(null)
    private val generation = AtomicInteger(0)
    private val sawConnected = AtomicBoolean(false)
    private val graceArmed = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)

    fun hasConnected(): Boolean = sawConnected.get()

    fun onConnected() {
        sawConnected.set(true)
        generation.incrementAndGet()
        graceArmed.set(false)
    }

    fun onDisconnected(source: String) {
        if (!sawConnected.get() || isUserClosed() || isAudioCompleted() || ended.get()) return
        if (!graceArmed.compareAndSet(false, true)) return
        val gen = generation.get()
        try {
            scheduler.schedule({
                graceArmed.set(false)
                if (generation.get() != gen || isUserClosed() || ended.get()) return@schedule
                if (!isAudioCompleted()) {
                    truncation.compareAndSet(
                        null,
                        "sesion truncada: $source DISCONNECTED sin recuperar en ${graceMs} ms",
                    )
                }
                end()
            }, graceMs, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            graceArmed.set(false)
        }
    }

    fun onFailed(source: String) {
        truncation.compareAndSet(null, source)
        end()
    }

    /** CLOSED terminal. No es un blip de red: corta la sesion al momento. */
    fun onClosed(source: String) {
        if (isUserClosed()) return
        if (!isAudioCompleted()) {
            truncation.compareAndSet(null, "sesion truncada: $source CLOSED")
        }
        end()
    }

    fun truncationReason(): String? = truncation.get()

    fun cancelPending() {
        generation.incrementAndGet()
        graceArmed.set(false)
    }

    private fun end() {
        if (ended.compareAndSet(false, true)) {
            onSessionEnd()
        }
    }
}
