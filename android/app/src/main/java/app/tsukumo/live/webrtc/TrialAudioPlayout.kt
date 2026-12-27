package app.tsukumo.live.webrtc

import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Punto único para habilitar la pista remota.
 *
 * Solo guarda estado bajo [lock] y pide una pasada a [executor], un hilo
 * propio de un solo carril. La pasada relee [isOpen] y el valor pedido y
 * aplica fuera del candado, así que ningún llamador se queda esperando al hilo
 * de señalización de WebRTC y nadie llama a `setEnabled` con nuestro candado
 * tomado. Las peticiones se juntan y siempre hay una pasada posterior al
 * último cambio.
 *
 * [applyToNewTarget] es la ruta de `onAddTrack`: ya corre en el hilo de
 * señalización, así que aplica el valor vigente ahí mismo, sin candado y antes
 * de volver; después pide una pasada por si algo cambió entretanto.
 */
internal class TrialAudioPlayout(
    private val executor: ExecutorService = newExecutor(),
    private val isOpen: () -> Boolean,
) {
    private val lock = Any()
    private var wanted = false
    private var target: ((Boolean) -> Unit)? = null
    private var appliedTarget: ((Boolean) -> Unit)? = null
    private var appliedValue: Boolean? = null
    private var passScheduled = false
    @Volatile
    private var closed = false

    /** Lo pide el feeder cuando corresponde reproducir la respuesta. */
    fun setWanted(value: Boolean) {
        val schedule = synchronized(lock) {
            wanted = value
            requestPassLocked()
        }
        if (schedule) submitPass()
    }

    /** La pista remota cambió (o se soltó): se reaplica el estado vigente. */
    fun setTarget(setter: ((Boolean) -> Unit)?) {
        val schedule = synchronized(lock) {
            target = setter
            appliedTarget = null
            appliedValue = null
            requestPassLocked()
        }
        if (schedule) submitPass()
    }

    /**
     * Ruta de `onAddTrack`: la pista nueva recibe el valor vigente en el hilo
     * de señalización, sin candado, antes de volver. Luego se pide una pasada
     * por si el pedido o la compuerta cambiaron mientras tanto.
     */
    fun applyToNewTarget(setter: (Boolean) -> Unit) {
        val value = synchronized(lock) {
            if (closed) return
            target = setter
            appliedTarget = null
            appliedValue = null
            wanted && isOpen()
        }
        if (closed) return
        var applied = false
        try {
            setter(value)
            applied = true
        } finally {
            val schedule = synchronized(lock) {
                if (applied) {
                    appliedTarget = setter
                    appliedValue = value
                }
                requestPassLocked()
            }
            if (schedule) submitPass()
        }
    }

    /** La compuerta cambió: se reaplica releyendo el estado. */
    fun refresh() {
        val schedule = synchronized(lock) { requestPassLocked() }
        if (schedule) submitPass()
    }

    fun isEffective(): Boolean = synchronized(lock) { wanted && isOpen() }

    /**
     * Silencia la pista, suelta el target y termina el ejecutor. La pista se
     * silencia como última tarea del carril para que no quede ningún
     * `setEnabled` en vuelo por delante. Si [timeoutMs] vence con una
     * aplicación atascada, se interrumpe el carril y se sigue con el cierre:
     * esa llamada podría llegar a una pista ya liberada, pero el cierre no se
     * cuelga.
     */
    fun close(timeoutMs: Long = CLOSE_TIMEOUT_MS) {
        val track: ((Boolean) -> Unit)?
        synchronized(lock) {
            if (closed) return
            closed = true
            track = target
            target = null
            wanted = false
            appliedTarget = null
            appliedValue = null
        }
        if (track != null) {
            runCatching {
                executor.execute {
                    runCatching { track.invoke(false) }
                }
            }
        }
        executor.shutdown()
        val finished = runCatching {
            executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!finished) {
            runCatching { executor.shutdownNow() }
        }
    }

    private fun requestPassLocked(): Boolean {
        if (closed || passScheduled) return false
        passScheduled = true
        return true
    }

    private fun submitPass() {
        val rejected = runCatching { executor.execute { runPass() } }.isFailure
        if (rejected) {
            synchronized(lock) { passScheduled = false }
        }
    }

    private fun runPass() {
        while (true) {
            val step = synchronized(lock) {
                // El cierre suelta el target: una pasada ya encolada no aplica
                // nada sobre la pista vieja.
                val current = target
                if (current == null) {
                    passScheduled = false
                    return
                }
                val value = wanted && isOpen()
                if (current === appliedTarget && appliedValue == value) {
                    passScheduled = false
                    return
                }
                // Un cambio mientras se aplica pedirá otra pasada; esta
                // libera la marca para que esa petición no se pierda.
                passScheduled = false
                Step(current, value)
            }
            try {
                step.setter.invoke(step.value)
            } catch (error: Throwable) {
                // Un fallo al aplicar no puede tumbar el carril ni repetirse en
                // bucle: se anota sin datos de la persona y se da por aplicado
                // para que solo un cambio posterior lo vuelva a intentar.
                Log.e(TAG, "fallo al aplicar el playout: ${error.javaClass.simpleName}")
            }
            synchronized(lock) {
                if (step.setter === target) {
                    appliedTarget = step.setter
                    appliedValue = step.value
                }
            }
        }
    }

    private class Step(
        val setter: (Boolean) -> Unit,
        val value: Boolean,
    )

    companion object {
        const val CLOSE_TIMEOUT_MS = 500L
        private const val TAG = "TrialAudioPlayout"

        private fun newExecutor(): ExecutorService =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "trial-playout").apply { isDaemon = true }
            }
    }
}
