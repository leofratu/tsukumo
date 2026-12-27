package app.tsukumo.live.core

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

fun interface EventConnect {
    fun open(): LineSource
}

/**
 * Keeps `GET /v1/live/events` open. A network drop waits with
 * [ReconnectBackoff] and connects again. HTTP 401 stops for good:
 * the token was revoked and a paid session must not be opened.
 */
class LiveEventsClient(
    private val connect: EventConnect,
    private val listener: Listener = object : Listener {},
    private val backoff: ReconnectBackoff = ReconnectBackoff(),
    private val sleep: (Long) -> Unit = { delay -> Thread.sleep(delay) },
    private val cancel: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val minStableMs: Long = MIN_STABLE_MS,
) {
    interface Listener {
        fun onConnected() {}
        fun onHeartbeat() {}
        fun onEvent(event: SseEvent) {}
        fun onReconnecting(delayMs: Long) {}
        fun onRevoked() {}
    }

    private val stopped = AtomicBoolean(false)
    private val handoff = Any()

    @Volatile
    private var current: LineSource? = null

    /** Marks the loop finished without touching the socket. */
    internal fun requestStop() {
        stopped.set(true)
    }

    fun stop() {
        val source = synchronized(handoff) {
            stopped.set(true)
            current
        }
        runCatching { cancel() }
        runCatching { source?.close() }
    }

    fun run() {
        while (!stopped.get()) {
            val source = try {
                connect.open()
            } catch (_: CoreUnauthorized) {
                if (stopped.get()) return
                listener.onRevoked()
                return
            } catch (_: IOException) {
                if (stopped.get()) return
                pause()
                continue
            }
            val active = synchronized(handoff) {
                current = source
                !stopped.get()
            }
            if (!active || stopped.get()) {
                runCatching { source.close() }
                synchronized(handoff) { if (current === source) current = null }
                return
            }
            listener.onConnected()
            val parser = SseParser()
            val startedAt = clock()
            try {
                while (!stopped.get()) {
                    val line = source.readLine() ?: break
                    if (stopped.get()) break
                    when (val item = parser.push(line)) {
                        SseItem.Heartbeat -> {
                            backoff.reset()
                            if (stopped.get()) break
                            listener.onHeartbeat()
                        }
                        is SseItem.Event -> {
                            backoff.reset()
                            if (stopped.get()) break
                            listener.onEvent(item.event)
                        }
                        null -> Unit
                    }
                }
            } catch (_: IOException) {
                if (stopped.get()) return
            } finally {
                runCatching { source.close() }
                synchronized(handoff) { if (current === source) current = null }
            }
            if (stopped.get()) return
            if (clock() - startedAt >= minStableMs) backoff.reset()
            pause()
        }
    }

    private fun pause() {
        if (stopped.get()) return
        val delay = backoff.nextDelayMs()
        listener.onReconnecting(delay)
        try {
            sleep(delay)
        } catch (_: InterruptedException) {
            stopped.set(true)
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        /** One missed heartbeat is enough to treat the socket as a real session. */
        const val MIN_STABLE_MS = 15_000L
    }
}
