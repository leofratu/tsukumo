package app.tsukumo.live.core

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection

class CoreUnauthorized : Exception()

data class CoreHttpResult(val code: Int, val body: String)

interface LineSource : java.io.Closeable {
    fun readLine(): String?
}

/**
 * Headers for `GET /v1/live/events`. No `Last-Event-ID`: the contract does
 * not replay this channel.
 */
fun liveEventHeaders(token: String): Map<String, String> {
    require(DeviceToken.normalize(token) == token)
    return linkedMapOf(
        "Authorization" to "Bearer $token",
        "Accept" to "text/event-stream",
        "Cache-Control" to "no-cache",
    )
}

/**
 * Headers of the JSON routes. A token that is not a device token goes trimmed,
 * so that Core is the one that rejects it.
 */
internal fun coreJsonHeaders(rawToken: String, sendsBody: Boolean): Map<String, String> {
    val normalized = DeviceToken.normalize(rawToken) ?: rawToken.trim()
    val headers = linkedMapOf("Authorization" to "Bearer $normalized")
    if (sendsBody) headers["Content-Type"] = "application/json; charset=utf-8"
    headers["Accept"] = "application/json"
    return headers
}

class CoreHttpClient(
    private val connectTimeoutMs: Int = 10_000,
    private val healthReadTimeoutMs: Int = 10_000,
    private val sseReadTimeoutMs: Int = SSE_READ_TIMEOUT_MS,
) {
    private val inflight = AtomicReference<HttpsURLConnection?>(null)

    @Volatile
    private var cancelled = false

    /** Drops a connection that has not finished [openEvents] yet. */
    fun cancel() {
        cancelled = true
        inflight.get()?.disconnect()
    }

    fun get(
        url: URL,
        pin: String,
        headers: Map<String, String>,
        readTimeoutMs: Int,
        deadlineMs: Int = 0,
    ): CoreHttpResult = exchange("GET", url, pin, headers, null, readTimeoutMs, deadlineMs)

    fun post(
        url: URL,
        pin: String,
        headers: Map<String, String>,
        body: ByteArray,
        readTimeoutMs: Int,
        deadlineMs: Int = 0,
    ): CoreHttpResult = exchange("POST", url, pin, headers, body, readTimeoutMs, deadlineMs)

    /** One request and its bounded answer. A null [body] sends nothing. */
    private fun exchange(
        method: String,
        url: URL,
        pin: String,
        headers: Map<String, String>,
        body: ByteArray?,
        readTimeoutMs: Int,
        deadlineMs: Int,
    ): CoreHttpResult {
        val started = System.currentTimeMillis()
        val connection = open(url, pin, headers, readTimeoutMs, method, started, deadlineMs)
        if (body != null) connection.doOutput = true
        val deadlineAt = deadlineAt(started, deadlineMs)
        val watchdog = watchDeadline(connection, deadlineAt)
        return try {
            applyRemaining(connection, started, readTimeoutMs, deadlineMs)
            connection.connect()
            applyRemaining(connection, started, readTimeoutMs, deadlineMs)
            if (body != null) {
                connection.outputStream.use { stream -> stream.write(body) }
                applyRemaining(connection, started, readTimeoutMs, deadlineMs)
            }
            val code = connection.responseCode
            applyRemaining(connection, started, readTimeoutMs, deadlineMs)
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use {
                readBoundedBody(it, MAX_BODY_CHARS, deadlineAt)
            }.orEmpty()
            CoreHttpResult(code, text)
        } finally {
            watchdog?.cancel(false)
            connection.disconnect()
        }
    }

    private fun deadlineAt(started: Long, deadlineMs: Int): Long =
        if (deadlineMs > 0) started + deadlineMs else 0L

    private fun watchDeadline(connection: HttpsURLConnection, deadlineAt: Long): ScheduledFuture<*>? {
        if (deadlineAt <= 0L) return null
        val delay = (deadlineAt - System.currentTimeMillis()).coerceAtLeast(0L)
        return DEADLINES.schedule(
            { runCatching { connection.disconnect() } },
            delay,
            TimeUnit.MILLISECONDS,
        )
    }

    fun checkHealth(base: URL, pin: String) {
        val connection = open(CoreUrl.endpoint(base, "/v1/health"), pin, emptyMap(), healthReadTimeoutMs, "GET")
        try {
            val code = connection.responseCode
            if (code != 200) throw IOException("health $code")
        } finally {
            connection.disconnect()
        }
    }

    fun probeEvents(base: URL, pin: String, token: String): Int {
        val connection = open(
            CoreUrl.endpoint(base, "/v1/live/events"),
            pin,
            liveEventHeaders(token),
            healthReadTimeoutMs,
            "GET",
        )
        try {
            return connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    fun openEvents(base: URL, pin: String, token: String): LineSource {
        if (cancelled) throw IOException("cancelled")
        val connection = open(
            CoreUrl.endpoint(base, "/v1/live/events"),
            pin,
            liveEventHeaders(token),
            sseReadTimeoutMs,
            "GET",
        )
        inflight.set(connection)
        if (cancelled) {
            connection.disconnect()
            inflight.compareAndSet(connection, null)
            throw IOException("cancelled")
        }
        try {
            val code = connection.responseCode
            if (code == 401) throw CoreUnauthorized()
            if (code != 200) throw IOException("events $code")
            return HttpLineSource(connection, connection.inputStream)
        } catch (error: Exception) {
            connection.disconnect()
            throw error
        } finally {
            inflight.compareAndSet(connection, null)
        }
    }

    private fun applyRemaining(
        connection: HttpsURLConnection,
        started: Long,
        readTimeoutMs: Int,
        deadlineMs: Int,
    ) {
        if (deadlineMs <= 0) return
        val remaining = (deadlineMs - (System.currentTimeMillis() - started)).toInt()
        if (remaining <= 0) throw IOException("plazo agotado")
        connection.connectTimeout = minOf(connectTimeoutMs, remaining)
        connection.readTimeout = minOf(readTimeoutMs, remaining)
    }

    private fun open(
        url: URL,
        pin: String,
        headers: Map<String, String>,
        readTimeoutMs: Int,
        method: String,
        started: Long = System.currentTimeMillis(),
        deadlineMs: Int = 0,
    ): HttpsURLConnection {
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw IllegalArgumentException("solo https")
        }
        val connection = url.openConnection() as HttpsURLConnection
        connection.sslSocketFactory = PinnedTls.socketFactory(pin)
        connection.connectTimeout = if (deadlineMs > 0) {
            val remaining = (deadlineMs - (System.currentTimeMillis() - started)).toInt()
            minOf(connectTimeoutMs, remaining.coerceAtLeast(1))
        } else {
            connectTimeoutMs
        }
        connection.readTimeout = readTimeoutMs
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.requestMethod = method
        for ((name, value) in headers) {
            connection.setRequestProperty(name, value)
        }
        return connection
    }

    companion object {
        /** Three missed 15 s heartbeats, then the stream is treated as dead. */
        const val SSE_READ_TIMEOUT_MS = 45_000
        const val MAX_BODY_CHARS = 512 * 1024
        private val DEADLINES: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "http-deadline").apply { isDaemon = true }
            }
    }
}

internal fun readBoundedBody(
    reader: Reader,
    maxChars: Int,
    deadlineAtMs: Long = 0L,
): String {
    val out = StringBuilder()
    val buffer = CharArray(8_192)
    while (true) {
        if (deadlineAtMs > 0L && System.currentTimeMillis() >= deadlineAtMs) {
            throw IOException("plazo agotado")
        }
        val read = reader.read(buffer)
        if (read < 0) return out.toString()
        if (out.length + read > maxChars) throw IOException("respuesta demasiado grande")
        out.append(buffer, 0, read)
    }
}

internal class HttpLineSource(
    private val connection: HttpURLConnection,
    private val stream: InputStream,
) : LineSource {
    private val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
    private val owner = AtomicReference<Thread?>(null)

    /** The previous line ended on a bare CR. Drop one LF if it comes next. */
    private var skipNextLf = false

    override fun readLine(): String? {
        owner.compareAndSet(null, Thread.currentThread())
        return readBounded(reader, SseParser.MAX_LINE_CHARS)
    }

    /**
     * Unblocks a read on another thread by closing the socket, not the
     * [BufferedReader]. [BufferedReader.readLine] holds its lock while it
     * waits, so closing the reader from here deadlocks until the read timeout.
     * The reader thread closes the reader once it has left the read.
     */
    override fun close() {
        runCatching { connection.disconnect() }
        runCatching { stream.close() }
        val readerThread = owner.get()
        if (readerThread == null || readerThread === Thread.currentThread()) {
            runCatching { reader.close() }
        }
    }

    private fun readBounded(source: BufferedReader, maxChars: Int): String? {
        val line = StringBuilder()
        while (true) {
            val value = takeChar(source)
            if (value < 0) return if (line.isEmpty()) null else line.toString()
            if (value == '\n'.code) return line.toString()
            if (value == '\r'.code) {
                skipNextLf = true
                return line.toString()
            }
            appendBounded(line, value.toChar(), maxChars)
        }
    }

    private fun takeChar(source: BufferedReader): Int {
        if (!skipNextLf) return source.read()
        skipNextLf = false
        val value = source.read()
        if (value == '\n'.code) return source.read()
        return value
    }

    private fun appendBounded(line: StringBuilder, char: Char, maxChars: Int) {
        if (line.length >= maxChars) throw IOException("sse line")
        line.append(char)
    }
}
