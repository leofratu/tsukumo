package app.tsukumo.live.core

import android.content.Context
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.reminders.CoreRemindersClient
import app.tsukumo.live.wakeword.FakePrefs
import app.tsukumo.live.webrtc.CoreSignalingClient
import app.tsukumo.live.webrtc.CoreSignalingException
import app.tsukumo.live.webrtc.OfferMetadata
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URL
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Ejercita [CoreHttpClient.post] contra un TLS local. El transporte falso
 * de [CoreSignalingClientTest] no pasa por aquí.
 */
class CoreHttpPostTest {
    @Test
    fun `post rejects a cleartext url before any request`() {
        val hits = AtomicInteger()
        val server = ServerSocket()
        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        val running = AtomicBoolean(true)
        val accept = Thread {
            server.soTimeout = 200
            while (running.get()) {
                try {
                    server.accept().close()
                    hits.incrementAndGet()
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    break
                }
            }
        }
        accept.isDaemon = true
        accept.start()
        try {
            val url = URL("http://127.0.0.1:${server.localPort}/v1/live/session")
            assertThrows(IllegalArgumentException::class.java) {
                CoreHttpClient().post(url, OTHER_PIN, emptyMap(), ByteArray(0), 1_000)
            }
            Thread.sleep(300)
            assertEquals(0, hits.get())
        } finally {
            running.set(false)
            server.close()
            accept.join(1_000)
        }
    }

    @Test
    fun `post rejects a server whose public key does not match the pin`() {
        val core = listen { Reply(201, sessionBody("live_1")) }
        try {
            val error = assertThrows(Exception::class.java) {
                CoreHttpClient().post(
                    URL(core.base, "/v1/live/session"),
                    OTHER_PIN,
                    emptyMap(),
                    ByteArray(0),
                    3_000,
                )
            }
            assertTrue(error.toString(), PinFailure.isPinMismatch(error))
        } finally {
            core.close()
        }
    }

    @Test
    fun `get uses the pin and reads the response body`() {
        val core = listen { Reply(200, """{"servidor":1,"recordatorios":[]}""") }
        try {
            val result = CoreHttpClient().get(
                URL(core.base, "/v1/recordatorios"),
                material().pin,
                mapOf("Authorization" to "Bearer " + TOKEN),
                3_000,
            )
            assertEquals(200, result.code)
            assertEquals("""{"servidor":1,"recordatorios":[]}""", result.body)
        } finally {
            core.close()
        }
    }

    @Test
    fun `get rejects a mismatched pin and does not follow a redirect`() {
        val core = listen { Reply(200, "secreto") }
        try {
            val error = assertThrows(Exception::class.java) {
                CoreHttpClient().get(
                    URL(core.base, "/v1/recordatorios"),
                    OTHER_PIN,
                    emptyMap(),
                    3_000,
                )
            }
            assertTrue(error.toString(), PinFailure.isPinMismatch(error))
        } finally {
            core.close()
        }
        val followed = AtomicInteger()
        val next = listen {
            followed.incrementAndGet()
            Reply(200, "seguido")
        }
        val first = listen {
            Reply(302, "quieto", location = next.base.toString() + "/v1/recordatorios")
        }
        try {
            val result = CoreHttpClient().get(
                URL(first.base, "/v1/recordatorios"),
                material().pin,
                emptyMap(),
                3_000,
            )
            assertEquals(302, result.code)
            assertEquals(0, followed.get())
        } finally {
            first.close()
            next.close()
        }
    }

    @Test
    fun `post does not follow a redirect`() {
        val followed = AtomicInteger()
        val next = listen {
            followed.incrementAndGet()
            Reply(200, "seguido")
        }
        val first = listen {
            Reply(302, "quieto", location = next.base.toString() + "/v1/live/session")
        }
        try {
            val result = CoreHttpClient().post(
                URL(first.base, "/v1/live/session"),
                material().pin,
                emptyMap(),
                "{}".toByteArray(),
                3_000,
            )
            assertEquals(302, result.code)
            assertFalse(result.body.contains("seguido"))
            assertEquals(0, followed.get())
        } finally {
            first.close()
            next.close()
        }
    }

    @Test
    fun `a 502 an incomplete 201 and an invalid session id come back through post`() {
        val calls = AtomicInteger()
        val core = listen { request ->
            calls.incrementAndGet()
            when {
                request.path.endsWith("/502") -> Reply(502, """{"error":"upstream"}""")
                request.path.endsWith("/incomplete") -> Reply(201, """{"session_id":"live_1"}""")
                request.path.endsWith("/invalid") -> Reply(
                    201,
                    """{"session_id":"no vale","answer_sdp":"v=0\r\n","max_seconds":15}""",
                )
                else -> Reply(404, "")
            }
        }
        try {
            val pin = material().pin
            val upstream = assertThrows(CoreSignalingException::class.java) {
                posting(core.base, pin, "/v1/live/502").exchangeOffer(OFFER, OfferMetadata())
            }
            assertEquals(502, upstream.httpStatus)

            val incomplete = assertThrows(CoreSignalingException::class.java) {
                posting(core.base, pin, "/v1/live/incomplete").exchangeOffer(OFFER, OfferMetadata())
            }
            assertEquals(201, incomplete.httpStatus)
            assertTrue(incomplete.message!!.contains("max_seconds"))

            val invalid = assertThrows(CoreSignalingException::class.java) {
                posting(core.base, pin, "/v1/live/invalid").exchangeOffer(OFFER, OfferMetadata())
            }
            assertTrue(invalid.message!!, invalid.message!!.contains("session_id"))
            assertTrue(calls.get() >= 3)
        } finally {
            core.close()
        }
    }

    @Test
    fun `a 401 from post invokes the revocation hook once`() {
        val core = listen { Reply(401, "unauthorized") }
        try {
            var revoked = 0
            val client = CoreSignalingClient(
                base = core.base,
                pin = material().pin,
                token = TOKEN,
                clientVersion = "0.1.0",
                onUnauthorized = { revoked += 1 },
                idioma = IDIOMA_VOZ_ES,
                quotaText = { "provider_quota" },
            )
            val error = assertThrows(CoreSignalingException::class.java) {
                client.exchangeOffer(OFFER, OfferMetadata())
            }
            assertEquals(401, error.httpStatus)
            assertEquals(1, revoked)
        } finally {
            core.close()
        }
    }

    @Test
    fun `close gives up within three seconds when core does not answer`() {
        val core = listen { request ->
            if (request.path.endsWith("/close")) {
                val deadline = System.nanoTime() + 8_000_000_000L
                while (System.nanoTime() < deadline && !request.cancelled()) {
                    Thread.sleep(100)
                }
                Reply(202, "")
            } else {
                Reply(201, sessionBody("live_1"))
            }
        }
        try {
            val client = CoreSignalingClient(
                base = core.base,
                pin = material().pin,
                token = TOKEN,
                clientVersion = "0.1.0",
                idioma = IDIOMA_VOZ_ES,
                quotaText = { "provider_quota" },
            )
            val opened = client.exchangeOffer(OFFER, OfferMetadata())
            val started = System.nanoTime()
            assertThrows(CoreSignalingException::class.java) {
                client.closeLiveSession(opened.sessionId)
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("el cierre tardo ${elapsedMs}ms", elapsedMs < 4_000)
        } finally {
            core.close()
        }
    }

    @Test
    fun `live event headers reject a token that is not normalized`() {
        assertThrows(IllegalArgumentException::class.java) { liveEventHeaders("not-a-token") }
        assertThrows(IllegalArgumentException::class.java) { liveEventHeaders("AB".repeat(32)) }
    }

    @Test
    fun `check health accepts 200 and throws the status otherwise`() {
        val ok = listen { Reply(200, "") }
        val bad = listen { Reply(503, "") }
        try {
            val pin = material().pin
            CoreHttpClient().checkHealth(ok.base, pin)
            val error = assertThrows(java.io.IOException::class.java) {
                CoreHttpClient().checkHealth(bad.base, pin)
            }
            assertEquals("health 503", error.message)
        } finally {
            ok.close()
            bad.close()
        }
    }

    @Test
    fun `probe events returns the response code without reading a stream`() {
        val core = listen { Reply(204, "") }
        try {
            assertEquals(204, CoreHttpClient().probeEvents(core.base, material().pin, TOKEN))
        } finally {
            core.close()
        }
    }

    @Test
    fun `open events maps 401 and other errors to their exceptions`() {
        val unauthorized = listen { Reply(401, "") }
        val broken = listen { Reply(502, "") }
        try {
            val pin = material().pin
            assertThrows(CoreUnauthorized::class.java) {
                CoreHttpClient().openEvents(unauthorized.base, pin, TOKEN)
            }
            val error = assertThrows(java.io.IOException::class.java) {
                CoreHttpClient().openEvents(broken.base, pin, TOKEN)
            }
            assertEquals("events 502", error.message)
        } finally {
            unauthorized.close()
            broken.close()
        }
    }

    @Test
    fun `open events reads crlf lf and bare cr lines and respects the line limit`() {
        val core = listen { Reply(200, "a\r\nb\rc\r\n\n") }
        val long = listen { Reply(200, "x".repeat(SseParser.MAX_LINE_CHARS + 1)) }
        try {
            val pin = material().pin
            val source = CoreHttpClient().openEvents(core.base, pin, TOKEN)
            assertEquals("a", source.readLine())
            assertEquals("b", source.readLine())
            assertEquals("c", source.readLine())
            assertEquals("", source.readLine())
            assertNull(source.readLine())
            source.close()

            val tooLong = CoreHttpClient().openEvents(long.base, pin, TOKEN)
            assertThrows(java.io.IOException::class.java) { tooLong.readLine() }
            tooLong.close()
        } finally {
            core.close()
            long.close()
        }
    }

    @Test
    fun `a cancelled client refuses new streams and disconnects an inflight one`() {
        val before = CoreHttpClient().apply { cancel() }
        assertThrows(java.io.IOException::class.java) {
            before.openEvents(URL("https://127.0.0.1:1"), material().pin, TOKEN)
        }

        val reached = java.util.concurrent.CountDownLatch(1)
        val core = listen { request ->
            reached.countDown()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (System.nanoTime() < deadline && !request.cancelled()) Thread.sleep(50)
            Reply(200, "")
        }
        try {
            val client = CoreHttpClient(connectTimeoutMs = 5_000, sseReadTimeoutMs = 5_000)
            val error = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val caller = Thread {
                try {
                    client.openEvents(core.base, material().pin, TOKEN)
                } catch (t: Throwable) {
                    error.set(t)
                }
            }
            caller.start()
            assertTrue(reached.await(3, java.util.concurrent.TimeUnit.SECONDS))
            client.cancel()
            caller.join(3_000)
            assertFalse(caller.isAlive)
            assertTrue(error.get() != null)
        } finally {
            core.close()
        }
    }

    @Test(timeout = 20_000)
    fun `the link keeps the voice Core says on each connection and asks nothing else`() {
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val connections = AtomicInteger()
        // Core reiniciado con otro proveedor entre la primera conexión y la reconexión.
        val core = listen { request ->
            paths += request.path
            val provider = if (connections.incrementAndGet() == 1) "openai" else "acme"
            val data = """{"type":"voice","provider":"$provider","dialect":"openai"}"""
            Reply(200, "event: voice\ndata: $data\n\n")
        }
        val prefs = FakePrefs(mapOf(Settings.KEY_DEVICE_PROTECTED_MIGRATED to true))
        val files = tempDir()
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.isDeviceProtectedStorage).thenReturn(true)
        Mockito.`when`(context.filesDir).thenReturn(files)
        Mockito.`when`(context.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE)).thenReturn(prefs)
        val stored = java.util.concurrent.LinkedBlockingQueue<CoreVoice>()
        prefs.onChanged = { stored.add(Settings.coreVoice(context)) }
        val plain = object : TokenCipher {
            override fun encrypt(plaintext: ByteArray) = plaintext
            override fun decrypt(payload: ByteArray) = payload
        }
        EnrollmentStore(files, plain).save(core.base, material().pin, TOKEN)
        val seen = LinkedHashSet<CoreVoice>()
        CoreLink.resetForTest()
        try {
            // El coordinador es el de producción; solo el Keystore es de mentira.
            Mockito.mockConstructionWithAnswer(AndroidTokenCipher::class.java, { it.arguments[0] }).use {
                CoreLink.acquire(context)
                while (CoreVoice("acme", "openai") !in seen) {
                    seen += stored.poll(10, java.util.concurrent.TimeUnit.SECONDS)
                        ?: throw AssertionError("quedó $seen tras pedir $paths")
                }
            }
        } finally {
            CoreLink.release()
            CoreLink.resetForTest()
            core.close()
        }
        assertEquals(listOf(CoreVoice("openai", "openai"), CoreVoice("acme", "openai")), seen.toList())
        assertEquals(setOf("/v1/live/events"), paths.toSet())
    }

    @Test
    fun `health and the event stream send exactly these headers`() {
        val seen = mutableListOf<Request>()
        val core = listen { request ->
            seen += request
            Reply(200, "")
        }
        try {
            val pin = material().pin
            CoreHttpClient().checkHealth(core.base, pin)
            CoreHttpClient().probeEvents(core.base, pin, TOKEN)
            CoreHttpClient().openEvents(core.base, pin, TOKEN).close()
        } finally {
            core.close()
        }
        val events = mapOf(
            "Authorization" to "Bearer $TOKEN",
            "Accept" to "text/event-stream",
            "Cache-Control" to "no-cache",
        )
        assertSent(seen[0], "GET /v1/health", emptyMap(), "", jvmAccept = true)
        assertSent(seen[1], "GET /v1/live/events", events, "")
        assertSent(seen[2], "GET /v1/live/events", events, "")
        assertEquals(3, seen.size)
    }

    @Test
    fun `reminder routes send exactly these headers and bodies`() {
        val seen = mutableListOf<Request>()
        val core = listen { request ->
            seen += request
            Reply(200, "")
        }
        try {
            val client = CoreRemindersClient()
            val stored = StoredEnrollment(core.base, material().pin, TOKEN, false)
            client.fetch(stored)
            client.visto(stored, "x:1 a")
            client.posponer(stored, "x", 10)
            client.posponer(stored, "x", 10, vencimiento = 5, hasta = 7)
        } finally {
            core.close()
        }
        val get = mapOf("Authorization" to "Bearer $TOKEN", "Accept" to "application/json")
        assertSent(seen[0], "GET /v1/recordatorios", get, "")
        assertSent(seen[1], "POST /v1/recordatorios/x%3A1%20a/visto", JSON_HEADERS, "")
        assertSent(seen[2], "POST /v1/recordatorios/x/posponer", JSON_HEADERS, """{"minutos":10}""")
        assertSent(
            seen[3],
            "POST /v1/recordatorios/x/posponer",
            JSON_HEADERS,
            """{"minutos":10,"vencimiento":5,"hasta":7}""",
        )
        assertEquals(4, seen.size)
    }

    @Test
    fun `live session routes send exactly these headers and bodies`() {
        val seen = mutableListOf<Request>()
        val core = listen { request ->
            seen += request
            when {
                request.path.endsWith("/session") -> Reply(201, sessionBody("s1"))
                request.path.endsWith("/close") -> Reply(202, "")
                else -> Reply(200, "")
            }
        }
        try {
            val client = CoreSignalingClient(core.base, material().pin, TOKEN, "0.1.0", idioma = IDIOMA_VOZ_ES, quotaText = { "provider_quota" })
            client.exchangeOffer("v=0", OfferMetadata(mode = "station"))
            client.submitTool("s1", "c1", "luz", """{"a":1}""")
            client.renewSession("s1")
            client.closeLiveSession("s1")
        } finally {
            core.close()
        }
        assertSent(
            seen[0],
            "POST /v1/live/session",
            JSON_HEADERS,
            """{"mode":"station","offer_sdp":"v=0","client_version":"0.1.0"}""",
        )
        assertSent(
            seen[1],
            "POST /v1/live/session/s1/tool",
            JSON_HEADERS,
            """{"call_id":"c1","name":"luz","arguments":{"a":1}}""",
        )
        assertSent(seen[2], "POST /v1/live/session/s1/renew", JSON_HEADERS, "{}")
        assertSent(seen[3], "POST /v1/live/session/s1/close", JSON_HEADERS, "")
        assertEquals(4, seen.size)
    }

    private fun assertSent(
        request: Request,
        line: String,
        headers: Map<String, String>,
        body: String,
        jvmAccept: Boolean = false,
    ) {
        val lines = request.header.trim().split("\r\n")
        assertEquals("$line HTTP/1.1", lines.first())
        val sent = lines.drop(1).map { it.substringBefore(": ") to it.substringAfter(": ") }
        val skipped = setOf("Host", "User-Agent", "Connection", "Content-Length") +
            if (jvmAccept) setOf("Accept") else emptySet()
        val own = sent.filterNot { it.first in skipped }
        // Las dos de caché las añade la plataforma por `useCaches = false`.
        val expected = mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache") + headers
        assertEquals(own.toString(), expected.size, own.size)
        assertEquals(expected, own.toMap())
        assertEquals(body, request.body)
    }

    private fun posting(base: URL, pin: String, path: String) = CoreSignalingClient(
        base = base,
        pin = pin,
        token = TOKEN,
        clientVersion = "0.1.0",
        transport = { _, requestPin, headers, body, _ ->
            CoreHttpClient().post(URL(base, path), requestPin, headers, body.toByteArray(), 3_000)
        },
        idioma = IDIOMA_VOZ_ES,
        quotaText = { "provider_quota" },
    )

    private fun sessionBody(id: String) =
        """{"session_id":"$id","answer_sdp":"v=0\r\n","max_seconds":15,"budget_remaining_usd":1}"""

    private data class Reply(val code: Int, val body: String, val location: String? = null)

    private class Request(
        val path: String,
        val header: String,
        val body: String,
        val cancelled: () -> Boolean,
    )

    private fun listen(handler: (Request) -> Reply): LocalHttps {
        val tls = material()
        val open = AtomicBoolean(true)
        val server = tls.ssl.serverSocketFactory.createServerSocket() as SSLServerSocket
        server.useClientMode = false
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        val accept = Thread {
            while (open.get()) {
                val socket = try {
                    server.accept() as SSLSocket
                } catch (_: Exception) {
                    break
                }
                val worker = Thread {
                    runCatching { serve(socket, open, handler) }
                }
                worker.isDaemon = true
                worker.start()
            }
        }
        accept.isDaemon = true
        accept.start()
        return LocalHttps(server, open, URL("https://127.0.0.1:${server.localPort}"))
    }

    private fun serve(socket: SSLSocket, open: AtomicBoolean, handler: (Request) -> Reply) {
        socket.use { client ->
            client.startHandshake()
            val input = client.inputStream
            val header = readHeaders(input)
            val length = contentLength(header)
            val body = readExact(input, length)
            val reply = handler(Request(requestPath(header), header, body) { !open.get() })
            val payload = reply.body.toByteArray(Charsets.UTF_8)
            val location = reply.location?.let { "Location: $it\r\n" }.orEmpty()
            val status = "HTTP/1.1 ${reply.code} ${reason(reply.code)}\r\n" +
                "Content-Type: application/json\r\n" +
                location +
                "Content-Length: ${payload.size}\r\n" +
                "Connection: close\r\n\r\n"
            val output = client.outputStream
            output.write(status.toByteArray(Charsets.ISO_8859_1))
            output.write(payload)
            output.flush()
        }
    }

    private fun readHeaders(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var matched = 0
        val marker = byteArrayOf(13, 10, 13, 10)
        while (matched < 4 && out.size() < 8_192) {
            val value = input.read()
            if (value < 0) break
            out.write(value)
            matched = when {
                value.toByte() == marker[matched] -> matched + 1
                value.toByte() == marker[0] -> 1
                else -> 0
            }
        }
        return out.toString(Charsets.ISO_8859_1.name())
    }

    private fun readExact(input: InputStream, count: Int): String {
        val out = ByteArrayOutputStream()
        var left = count
        val buffer = ByteArray(1024)
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, left))
            if (n < 0) break
            out.write(buffer, 0, n)
            left -= n
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun requestPath(header: String): String {
        val line = header.lineSequence().firstOrNull().orEmpty()
        return line.split(' ').getOrNull(1) ?: "/"
    }

    private fun contentLength(header: String): Int {
        val line = header.lineSequence().firstOrNull {
            it.startsWith("Content-Length:", ignoreCase = true)
        } ?: return 0
        return line.substringAfter(':').trim().toIntOrNull() ?: 0
    }

    private fun reason(code: Int) = when (code) {
        200 -> "OK"
        201 -> "Created"
        202 -> "Accepted"
        302 -> "Found"
        401 -> "Unauthorized"
        502 -> "Bad Gateway"
        else -> "Result"
    }

    private class LocalHttps(
        private val server: SSLServerSocket,
        private val open: AtomicBoolean,
        val base: URL,
    ) {
        fun close() {
            open.set(false)
            runCatching { server.close() }
        }
    }

    private data class Material(val pin: String, val ssl: SSLContext)

    private fun material(): Material {
        cached?.let { return it }
        synchronized(this::class.java) {
            cached?.let { return it }
            val dir = java.nio.file.Files.createTempDirectory("core-post").toFile()
            val store = File(dir, "core.p12")
            val password = "changeit"
            val keytool = keytool()
            val process = ProcessBuilder(
                keytool.absolutePath,
                "-genkeypair",
                "-alias", "core",
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-validity", "2",
                "-storetype", "PKCS12",
                "-keystore", store.absolutePath,
                "-storepass", password,
                "-keypass", password,
                "-dname", "CN=127.0.0.1",
                "-ext", "SAN=IP:127.0.0.1",
                "-noprompt",
            ).redirectErrorStream(true).start()
            val log = process.inputStream.readBytes().toString(Charsets.UTF_8)
            val code = process.waitFor()
            check(code == 0) { "keytool $code $log" }
            val keyStore = KeyStore.getInstance("PKCS12")
            store.inputStream().use { keyStore.load(it, password.toCharArray()) }
            val cert = keyStore.getCertificate("core") as X509Certificate
            val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            factory.init(keyStore, password.toCharArray())
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(factory.keyManagers, null, SecureRandom())
            return Material(CertificatePin.ofPublicKey(cert.publicKey), ssl).also { cached = it }
        }
    }

    private fun keytool(): File {
        val home = System.getProperty("java.home")
        val candidates = listOf(File(home, "bin/keytool"), File(home, "../bin/keytool"))
        return candidates.firstOrNull { it.isFile } ?: error("sin keytool en $home")
    }

    @Test
    fun `post handles a status that carries no error stream`() {
        val core = listen { Reply(304, "") }
        try {
            val result = CoreHttpClient().post(
                java.net.URL(core.base, "/v1/probe"),
                material().pin,
                emptyMap(),
                ByteArray(0),
                1_000,
            )
            assertEquals(304, result.code)
            assertEquals("", result.body)
        } finally {
            core.close()
        }
    }

    @Test
    fun `post handles an empty success body`() {
        val core = listen { Reply(204, "") }
        try {
            val result = CoreHttpClient().post(
                java.net.URL(core.base, "/v1/probe"),
                material().pin,
                emptyMap(),
                ByteArray(0),
                1_000,
            )
            assertEquals(204, result.code)
            assertEquals("", result.body)
        } finally {
            core.close()
        }
    }

    @Test
    fun `open events returns the last line when the body has no newline`() {
        val core = listen { Reply(200, "abc") }
        try {
            val source = CoreHttpClient().openEvents(core.base, material().pin, TOKEN)
            assertEquals("abc", source.readLine())
            assertNull(source.readLine())
            source.close()
        } finally {
            core.close()
        }
    }

    private companion object {
        val TOKEN = "ab".repeat(32)
        const val OTHER_PIN = "sha256/+e2OKSlu4OBoS0vYa8fmrbvujZp572XiAx/1mKfH8Wo="
        const val OFFER = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        val JSON_HEADERS = mapOf(
            "Authorization" to "Bearer $TOKEN",
            "Content-Type" to "application/json; charset=utf-8",
            "Accept" to "application/json",
        )
        var cached: Material? = null
    }
}
