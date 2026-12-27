package app.tsukumo.live.webrtc

import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * Todos los envios salen de un ejecutor de un solo hilo dedicado a enviar:
 * `send` solo encola y nunca espera al hilo de senalizacion ni al de
 * herramientas. Gemini puede abrir su propio canal `events`: los envios salen
 * por ese canal cuando esta abierto y, si no, por el del cliente. Tras
 * [retire], `send` no vuelve a tocar ningun canal: `state()` sobre un
 * DataChannel ya liberado lanza o revienta en JNI.
 */
internal class DataChannelGuard {
    enum class Role { CLIENT, SERVER }

    private class Slot {
        var channel: DataChannel? = null
        var open = false
        var inFlight = false
        var pendingDispose: (() -> Unit)? = null
        var disposed = false
        var noteSeq = 0L
    }

    private val lock = Any()
    private val sender: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "gemini-send").apply { isDaemon = true }
    }
    private val client = Slot()
    private val server = Slot()
    private var accepting = true
    private var retiring = false

    fun attach(dc: DataChannel): Boolean = attach(Role.CLIENT, dc)

    /**
     * Devuelve false si la sesion ya se esta retirando o si ese rol ya tiene
     * canal. Un canal del servidor puede llegar durante el cierre, dentro del
     * callback nativo de senalizacion: ahi no se puede lanzar ni esperar.
     */
    fun attach(role: Role, dc: DataChannel): Boolean {
        // `state()` es JNI y puede esperar a un hilo de WebRTC que a su vez
        // espera este candado: se consulta siempre fuera del candado.
        val known = synchronized(lock) {
            if (retiring || slot(role).channel != null) return false
            // Cada canal lleva su propio contador: el aviso del otro canal no
            // invalida el estado que este attach acaba de leer.
            slot(role).noteSeq
        }
        val open = runCatching { dc.state() == DataChannel.State.OPEN }.getOrDefault(false)
        return synchronized(lock) {
            val s = slot(role)
            if (retiring || s.channel != null) return false
            s.channel = dc
            // Un noteOpen de este mismo canal que llego mientras se consultaba
            // el estado es mas nuevo que el valor leido: se conserva, no se pisa.
            if (s.noteSeq == known) s.open = open
            true
        }
    }

    /** Ultimo estado conocido del canal, informado por su observador. */
    fun noteOpen(role: Role, open: Boolean) {
        synchronized(lock) {
            val s = slot(role)
            s.open = open
            s.noteSeq++
        }
    }

    /** El otro canal sigue abierto. Se consulta al decidir si cerrar la sesion. */
    fun otherChannelOpen(role: Role): Boolean = synchronized(lock) {
        val other = slot(if (role == Role.CLIENT) Role.SERVER else Role.CLIENT)
        !other.disposed && other.channel != null && other.open
    }

    fun send(payload: String, onResult: (Boolean) -> Unit = {}) {
        val executor = synchronized(lock) {
            if (accepting) sender else null
        }
        if (executor == null) {
            // Guard retirado: el envio no sale y el llamante lo sabe.
            runCatching { onResult(false) }
            return
        }
        try {
            executor.execute { deliver(payload, onResult) }
        } catch (_: RejectedExecutionException) {
            // retire() gano entre la comprobacion y el execute: el envio se
            // descarta, pero el llamante recibe el resultado real.
            runCatching { onResult(false) }
        }
    }

    private fun deliver(payload: String, onResult: (Boolean) -> Unit) {
        val preferred = synchronized(lock) { if (server.open) server else client }
        val other = if (preferred === server) client else server
        var delivered = false
        for (candidate in listOf(preferred, other)) {
            val dc = synchronized(lock) {
                val channel = candidate.channel
                if (channel == null || candidate.disposed) {
                    null
                } else {
                    candidate.inFlight = true
                    channel
                }
            } ?: continue
            // `state()` es JNI y puede bloquear esperando un hilo de WebRTC:
            // nunca se llama con el candado tomado.
            val open = runCatching { dc.state() == DataChannel.State.OPEN }.getOrDefault(false)
            if (!open) {
                runCatching { releaseSend(candidate)?.invoke() }
                continue
            }
            try {
                val bytes = payload.toByteArray(StandardCharsets.UTF_8)
                delivered = runCatching {
                    dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
                }.getOrDefault(false)
            } finally {
                runCatching { releaseSend(candidate)?.invoke() }
            }
            runCatching { onResult(delivered) }
            return
        }
        runCatching { onResult(false) }
    }

    /**
     * Suelta la marca de envio en curso y devuelve el `dispose` que `retire`
     * dejo pendiente, para ejecutarlo fuera del candado.
     */
    private fun releaseSend(slot: Slot): (() -> Unit)? = synchronized(lock) {
        slot.inFlight = false
        val pending = slot.pendingDispose
        slot.pendingDispose = null
        pending
    }

    fun retire(shutdown: () -> Unit) {
        val channels = synchronized(lock) {
            if (retiring) return
            retiring = true
            // Primero deja de aceptar envios nuevos; los canales siguen
            // disponibles para lo que ya estaba encolado.
            accepting = false
            listOf(Role.CLIENT to client, Role.SERVER to server)
        }
        sender.shutdown()
        try {
            sender.awaitTermination(RETIRE_DRAIN_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            // Conserva la marca y termina la limpieza.
            Thread.currentThread().interrupt()
        }
        val retired = synchronized(lock) {
            channels.map { (_, slot) ->
                val dc = slot.channel
                slot.disposed = true
                slot.channel = null
                slot.open = false
                dc to slot
            }
        }
        for ((dc, _) in retired) {
            if (dc != null) runCatching { dc.unregisterObserver() }
        }
        runCatching { shutdown() }
        for ((dc, slot) in retired) {
            if (dc == null) continue
            // Si el limite vencio con un envio en curso, `dispose` no corre a la
            // vez: queda pendiente y lo ejecuta el hilo emisor al salir de `send`.
            val deferred = synchronized(lock) {
                if (slot.inFlight) {
                    slot.pendingDispose = { dc.dispose() }
                    true
                } else {
                    false
                }
            }
            if (!deferred) runCatching { dc.dispose() }
        }
    }

    private fun slot(role: Role): Slot = if (role == Role.CLIENT) client else server

    private companion object {
        const val RETIRE_DRAIN_MS = 500L
    }
}
