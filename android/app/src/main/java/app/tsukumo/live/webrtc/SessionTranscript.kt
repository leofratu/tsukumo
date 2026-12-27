package app.tsukumo.live.webrtc

import app.tsukumo.live.core.JsonMini
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Transcripción de depuración de una sesión, en JSONL y solo en builds de
 * depuración: una línea por evento con `t_ms` desde el disparo, el tipo y los
 * campos que existan.
 *
 * Se escribe en el almacenamiento privado de la app
 * (`files/transcripts/<started_at_ms>.jsonl`, hora de pared solo para el
 * nombre) y nada de este texto va a
 * logcat, a Core ni al reporte de la sesión. Con [dir] nulo queda apagada por
 * completo: ni siquiera se crea la carpeta.
 *
 * Todas las escrituras van a un solo hilo propio; el callback del canal solo
 * encola y nunca espera al disco. Un fallo de disco apaga la transcripción y
 * no escapa a la sesión. Se conservan los últimos [MAX_FILES] archivos.
 */
internal class SessionTranscript(
    private val dir: File?,
    private val startedAtMs: Long,
    private val clock: () -> Long,
    maxFiles: Int = MAX_FILES,
    private val maxLineBytes: Int = MAX_LINE_BYTES,
) {
    // [startedAtMs] es hora de pared solo para nombrar el archivo; los tiempos
    // de los eventos salen del reloj monotónico tomado al crear el objeto.
    private val originMs = clock()
    private val enabled = dir != null
    private val maxFiles = maxFiles
    private val executor: ExecutorService? = if (enabled) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "transcript").apply { isDaemon = true }
        }
    } else {
        null
    }
    private val closed = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val pruned = AtomicBoolean(false)

    fun event(type: String, source: String?, streamId: String?, raw: String?) {
        if (type.isBlank()) return
        val fields = linkedMapOf("type" to type)
        if (!source.isNullOrBlank()) fields["source"] = source
        if (!streamId.isNullOrBlank()) fields["stream_id"] = streamId
        if (raw != null) fields["event"] = raw
        submit(fields)
    }

    fun functionCall(name: String, arguments: String) {
        submit(
            linkedMapOf(
                "type" to "function_call",
                "name" to name,
                "arguments" to arguments,
            ),
        )
    }

    fun functionResult(name: String, isError: Boolean, result: String) {
        submit(
            linkedMapOf(
                "type" to "function_result",
                "name" to name,
                "is_error" to isError,
                "result" to result,
            ),
        )
    }

    /** Última línea y apagado del escritor; espera un plazo corto. */
    fun close(reason: String) {
        if (!enabled) return
        if (closed.getAndSet(true)) return
        enqueue(linkedMapOf("type" to "close", "reason" to reason))
        val writer = executor ?: return
        writer.shutdown()
        runCatching { writer.awaitTermination(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS) }
    }

    private fun submit(fields: Map<String, Any>) {
        if (closed.get() || failed.get()) return
        enqueue(fields)
    }

    /** Encola sin mirar [closed]: el cierre tambien debe escribir su linea. */
    private fun enqueue(fields: Map<String, Any>) {
        val writer = executor ?: return
        // El instante se toma al llegar el evento, no cuando el disco escribe.
        val tMs = (clock() - originMs).coerceAtLeast(0L)
        try {
            writer.execute { writeLine(fields, tMs) }
        } catch (_: RejectedExecutionException) {
            // Cerrada o sin hilo: el evento se pierde, la sesión sigue.
        } catch (_: Throwable) {
            failed.set(true)
        }
    }

    private fun writeLine(fields: Map<String, Any>, tMs: Long) {
        if (failed.get()) return
        val directory = dir ?: return
        try {
            if (!directory.isDirectory && !directory.mkdirs()) {
                failed.set(true)
                return
            }
            val line = buildLine(fields, tMs)
            FileOutputStream(File(directory, "$startedAtMs.jsonl"), true).use { out ->
                out.write(line.toByteArray(StandardCharsets.UTF_8))
            }
            if (pruned.compareAndSet(false, true)) prune(directory)
        } catch (_: Throwable) {
            // Disco lleno, sin permiso o ruta ocupada: se apaga sin tumbar la sesión.
            failed.set(true)
        }
    }

    private fun buildLine(fields: Map<String, Any>, tMs: Long): String {
        val values = fields.toMutableMap()
        repeat(MAX_SHRINK_STEPS) {
            val line = render(tMs, values) + "\n"
            if (line.toByteArray(StandardCharsets.UTF_8).size <= maxLineBytes) return line
            val longestKey = values.entries
                .filter { entry -> entry.value is String }
                .maxByOrNull { entry -> (entry.value as String).length }
                ?.key
                ?: return@repeat
            val value = values.getValue(longestKey) as String
            values[longestKey] = value.substring(0, value.length / 2)
        }
        return render(tMs, mapOf("type" to (values["type"] ?: "event"))) + "\n"
    }

    private fun render(tMs: Long, fields: Map<String, Any>): String {
        val out = StringBuilder("{\"t_ms\":").append(tMs)
        for ((key, value) in fields) {
            out.append(',').append(JsonMini.string(key)).append(':')
            if (value is Boolean) {
                out.append(if (value) "true" else "false")
            } else {
                out.append(JsonMini.string(value.toString()))
            }
        }
        return out.append('}').toString()
    }

    private fun prune(directory: File) {
        val files = directory.listFiles { file ->
            file.isFile && file.name.endsWith(".jsonl")
        } ?: return
        val newestFirst = files.sortedByDescending { file ->
            file.nameWithoutExtension.toLongOrNull() ?: 0L
        }
        for (old in newestFirst.drop(maxFiles)) {
            runCatching { old.delete() }
        }
    }

    companion object {
        const val MAX_FILES = 30
        const val MAX_LINE_BYTES = 4 * 1024
        private const val CLOSE_WAIT_MS = 1_000L
        private const val MAX_SHRINK_STEPS = 12
    }
}
