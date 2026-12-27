package app.tsukumo.live.webrtc

import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * Ejecuta tareas en un [delegate] múltiple respetando el orden por clave: dos
 * tareas de la misma clave nunca se solapan y salen en el orden en que
 * llegaron, mientras las de claves distintas corren a la vez.
 *
 * La cola de cada clave es acotada: una tarea que no cabe se rechaza con
 * [RejectedExecutionException], igual que cualquier tarea tras [close], para
 * que quien la encoló pueda contestar su error.
 */
internal class KeyedSerialExecutor(
    private val delegate: Executor,
    private val maxQueuedPerKey: Int = DEFAULT_MAX_QUEUED_PER_KEY,
) {
    private class Pending(
        val task: Runnable,
        val onRejected: () -> Unit,
    )

    private class Lane {
        val pending = ArrayDeque<Pending>()
        var running = false
    }

    private val lock = Any()
    private val lanes = HashMap<String, Lane>()
    @Volatile
    private var closed = false

    fun execute(key: String, task: Runnable) = execute(key, task) {}

    fun execute(key: String, task: Runnable, onRejected: () -> Unit) {
        synchronized(lock) {
            if (closed) throw RejectedExecutionException("ejecutor cerrado")
            val lane = lanes.getOrPut(key) { Lane() }
            if (lane.running) {
                if (lane.pending.size >= maxQueuedPerKey) {
                    throw RejectedExecutionException("cola llena para $key")
                }
                lane.pending.addLast(Pending(task, onRejected))
                return
            }
            lane.running = true
        }
        dispatch(key, task)
    }

    fun close() {
        synchronized(lock) {
            closed = true
            lanes.clear()
        }
    }

    private fun dispatch(key: String, task: Runnable) {
        try {
            delegate.execute { runNext(key, task) }
        } catch (error: Throwable) {
            // El pool no aceptó la tarea: las que ya esperaban en el carril
            // tampoco van a correr, así que se rechazan igual que la primera.
            rejectQueued(key)
            throw error
        }
    }

    /** Saca el carril y avisa a lo encolado fuera del candado. */
    private fun rejectQueued(key: String) {
        val callbacks = synchronized(lock) {
            lanes.remove(key)?.pending?.map { it.onRejected }.orEmpty()
        }
        callbacks.forEach { runCatching { it() } }
    }

    private fun runNext(key: String, task: Runnable) {
        if (closed) {
            synchronized(lock) { lanes.remove(key) }
            return
        }
        try {
            task.run()
        } finally {
            val next = synchronized(lock) {
                val lane = lanes[key]
                if (lane == null) {
                    null
                } else {
                    val queued = lane.pending.removeFirstOrNull()
                    if (queued == null) {
                        lane.running = false
                        lanes.remove(key)
                        null
                    } else {
                        queued
                    }
                }
            }
            if (next != null) {
                try {
                    dispatch(key, next.task)
                } catch (_: Throwable) {
                    // dispatch ya rechazó al resto del carril; a esta le toca aquí.
                    runCatching { next.onRejected() }
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_MAX_QUEUED_PER_KEY = 16
    }
}
