package app.tsukumo.live.webrtc

import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** Servidor HTTP falso local para probar el cliente del stub sin red real. */
internal class LocalHttpStub(ssl: SSLContext? = null) : Closeable {
    data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    data class Response(
        val status: Int,
        val body: String,
        val contentType: String = "application/json",
    )

    private val server: ServerSocket = if (ssl == null) {
        ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    } else {
        (ssl.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
            useClientMode = false
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        }
    }
    private val secure = ssl != null
    val port: Int get() = server.localPort
    val url: String get() = (if (secure) "https" else "http") + "://127.0.0.1:$port"
    val requests = CopyOnWriteArrayList<Request>()

    @Volatile
    var handler: (Request) -> Response = { Response(200, "{}") }

    private val closed = CountDownLatch(1)
    private val thread = Thread({
        while (!server.isClosed) {
            try {
                val socket = server.accept()
                socket.use { handle(it) }
            } catch (_: Exception) {
                if (!server.isClosed) Thread.sleep(10)
            }
        }
        closed.countDown()
    }, "local-http-stub").apply {
        isDaemon = true
        start()
    }

    private fun handle(socket: Socket) {
        if (socket is SSLSocket) socket.startHandshake()
        val input = socket.getInputStream()
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        val method = parts.getOrElse(0) { "" }
        val path = parts.getOrElse(1) { "" }
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] =
                    line.substring(colon + 1).trim()
            }
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(bodyBytes, read, length - read)
            if (n < 0) break
            read += n
        }
        val request = Request(
            method = method,
            path = path,
            headers = headers,
            body = String(bodyBytes, 0, read, StandardCharsets.UTF_8),
        )
        requests.add(request)
        val response = runCatching { handler(request) }
            .getOrElse { Response(500, "handler error: ${it.message}") }
        val body = response.body.toByteArray(StandardCharsets.UTF_8)
        val reason = when (response.status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "Status"
        }
        val head = buildString {
            append("HTTP/1.1 ${response.status} $reason\r\n")
            append("Content-Type: ${response.contentType}\r\n")
            if (body.isNotEmpty()) append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        socket.getOutputStream().apply {
            write(head.toByteArray(StandardCharsets.US_ASCII))
            write(body)
            flush()
        }
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ArrayList<Byte>()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (bytes.isEmpty()) null else String(bytes.toByteArray(), StandardCharsets.US_ASCII)
            }
            if (b == '\n'.code) {
                if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.removeAt(bytes.size - 1)
                return String(bytes.toByteArray(), StandardCharsets.US_ASCII)
            }
            bytes.add(b.toByte())
        }
    }

    override fun close() {
        runCatching { server.close() }
        closed.await(2, TimeUnit.SECONDS)
    }
}
