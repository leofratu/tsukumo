package app.tsukumo.live.webrtc

import app.tsukumo.live.core.CoreHttpResult
import app.tsukumo.live.core.CoreVoice
import app.tsukumo.live.core.JsonMini
import app.tsukumo.live.core.PinFailure
import app.tsukumo.live.core.PinnedTls
import app.tsukumo.live.core.base
import app.tsukumo.live.core.keyPair
import app.tsukumo.live.core.pin
import app.tsukumo.live.core.token
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger

class CoreSignalingClientTest {
    @Test
    fun `the session post sends the offer the bearer and no device id`() {
        val seen = mutableListOf<Posted>()
        val client = client { url, pin, headers, body, _ ->
            seen += Posted(url, pin, headers, body)
            created(maxSeconds = 37)
        }

        val result = client.exchangeOffer(OFFER, OfferMetadata(mode = "station"))

        assertEquals(1, seen.size)
        val post = seen.single()
        assertEquals("https://127.0.0.1:8443/v1/live/session", post.url.toString())
        assertEquals(PIN, post.pin)
        assertEquals("Bearer $token", post.headers["Authorization"])
        assertEquals("application/json; charset=utf-8", post.headers["Content-Type"])
        assertTrue(post.headers.keys.none { it.equals("Last-Event-ID", ignoreCase = true) })
        assertEquals(
            """{"mode":"station","offer_sdp":"v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",""" +
                """"client_version":"0.1.0","provider":"gemini"}""",
            post.body,
        )
        assertEquals("gemini", JsonMini.stringField(post.body, "provider"))
        assertEquals("station", JsonMini.stringField(post.body, "mode"))
        assertEquals(OFFER, JsonMini.stringField(post.body, "offer_sdp"))
        assertEquals("0.1.0", JsonMini.stringField(post.body, "client_version"))
        assertFalse(post.body.contains("device_id"))
        assertEquals("live_37", result.sessionId)
        assertEquals(ANSWER, result.answerSdp)
        assertEquals(37, result.maxSeconds)
    }

    @Test
    fun `budget conflict rate limit and a rejected token fail once`() {
        for (status in listOf(401, 402, 409, 429)) {
            val calls = AtomicInteger(0)
            val client = client { _, _, _, _, _ ->
                calls.incrementAndGet()
                CoreHttpResult(status, "no")
            }
            val error = assertThrows(CoreSignalingException::class.java) {
                client.exchangeOffer(OFFER, OfferMetadata())
            }
            assertEquals(status, error.httpStatus)
            assertTrue(error.message!!.contains(status.toString()))
            assertEquals(1, calls.get())
        }
    }

    @Test
    fun `a provider quota rejection is shown as an exhausted gemini quota`() {
        val client = client { _, _, _, _, _ ->
            CoreHttpResult(429, """{"error":"provider_quota"}""")
        }
        val error = assertThrows(CoreSignalingException::class.java) {
            client.exchangeOffer(OFFER, OfferMetadata())
        }
        assertEquals(429, error.httpStatus)
        assertEquals("Se acabó el cupo del proveedor de voz", error.message)
        assertFalse(error.message!!.contains("HTTP"))
    }

    @Test
    fun `a 401 invokes the same revocation hook as the event stream`() {
        var revoked = 0
        val client = CoreSignalingClient(
            base = URL("https://127.0.0.1:8443"),
            pin = PIN,
            token = token,
            clientVersion = "0.1.0",
            onUnauthorized = { revoked += 1 },
            idioma = IDIOMA_VOZ_ES,
            quotaText = { "provider_quota" },
        ) { _, _, _, _, _ ->
            CoreHttpResult(401, "unauthorized")
        }
        val error = assertThrows(CoreSignalingException::class.java) {
            client.exchangeOffer(OFFER, OfferMetadata())
        }
        assertEquals(401, error.httpStatus)
        assertEquals(1, revoked)
    }

    @Test
    fun `a network error is not retried`() {
        val calls = AtomicInteger(0)
        val client = client { _, _, _, _, _ ->
            calls.incrementAndGet()
            throw java.io.IOException("caida")
        }
        val error = assertThrows(CoreSignalingException::class.java) {
            client.exchangeOffer(OFFER, OfferMetadata())
        }
        assertEquals(null, error.httpStatus)
        assertEquals(1, calls.get())
    }

    @Test
    fun `a wrong pin fails inside the trust manager and the offer is not accepted`() {
        val calls = AtomicInteger(0)
        val leaf = leaf(keyPair().public)
        val client = client(pin = OTHER_PIN) { _, pin, _, _, _ ->
            calls.incrementAndGet()
            PinnedTls.trustManager(pin).checkServerTrusted(arrayOf(leaf), "RSA")
            created(maxSeconds = 37)
        }
        val error = assertThrows(CertificateException::class.java) {
            client.exchangeOffer(OFFER, OfferMetadata())
        }
        assertEquals(PinFailure.MESSAGE, error.message)
        assertEquals(1, calls.get())
    }

    @Test
    fun `close posts once to the session path and a missing route is not an error`() {
        val seen = mutableListOf<Posted>()
        val client = client { url, pin, headers, body, _ ->
            seen += Posted(url, pin, headers, body)
            val path = url.path
            if (path.endsWith("/close")) CoreHttpResult(404, "") else created(maxSeconds = 15)
        }
        val opened = client.exchangeOffer(OFFER, OfferMetadata())
        client.closeLiveSession(opened.sessionId)
        client.closeLiveSession(opened.sessionId)
        val close = seen.last()
        assertEquals("https://127.0.0.1:8443/v1/live/session/live_15/close", close.url.toString())
        assertEquals("Bearer $token", close.headers["Authorization"])
        assertEquals("", close.body)
        assertEquals(2, seen.size)
    }

    @Test
    fun `a successful close is a single empty post`() {
        val seen = mutableListOf<String>()
        val client = client { url, _, headers, body, _ ->
            seen += url.path + " " + headers["Authorization"] + " body=" + body
            if (url.path.endsWith("/close")) CoreHttpResult(202, "") else created(maxSeconds = 15)
        }
        client.closeLiveSession("live_15")
        assertEquals(
            listOf("/v1/live/session/live_15/close Bearer $token body="),
            seen,
        )
    }

    @Test
    fun `the session keeps a provider and a missing one stays empty`() {
        val withProvider = client { _, _, _, _, _ ->
            CoreHttpResult(
                201,
                """{"session_id":"int_gemini_1","answer_sdp":${JsonMini.string(ANSWER)},"max_seconds":120,"provider":"gemini"}""",
            )
        }
        assertEquals("gemini", withProvider.exchangeOffer(OFFER, OfferMetadata()).provider)
        val missing = client { _, _, _, _, _ -> created(maxSeconds = 12) }
        assertEquals(null, missing.exchangeOffer(OFFER, OfferMetadata()).provider)
    }

    @Test
    fun `the tool post sends the call and a failure becomes an error result`() {
        val seen = mutableListOf<Posted>()
        val opened = client { url, pin, headers, body, _ ->
            seen += Posted(url, pin, headers, body)
            if (url.path.endsWith("/tool")) {
                CoreHttpResult(200, """{"result":"Listo, apagué la luz del living.","is_error":false}""")
            } else {
                created(maxSeconds = 120)
            }
        }
        val outcome = opened.submitTool(
            sessionId = "int_gemini_1",
            callId = "call_1",
            name = "luz",
            argumentsJson = """{"area":"living","estado":"off"}""",
        )
        val post = seen.single()
        assertEquals("https://127.0.0.1:8443/v1/live/session/int_gemini_1/tool", post.url.toString())
        assertEquals(PIN, post.pin)
        assertEquals("Bearer $token", post.headers["Authorization"])
        assertEquals("call_1", JsonMini.stringField(post.body, "call_id"))
        assertEquals("luz", JsonMini.stringField(post.body, "name"))
        assertTrue(post.body.contains("\"area\":\"living\""))
        assertFalse(outcome.isError)

        val injection = """{},"call_id":"call_2","name":"luz","arguments":{"area":"living","estado":"off"}"""
        var injected: String? = null
        val guarded = client { _, _, _, body, _ ->
            injected = body
            CoreHttpResult(200, """{"result":"x","is_error":false}""")
        }
        guarded.submitTool("int_gemini_1", "call_1", "otra", injection)
        assertFalse(injected.orEmpty().contains("\"call_id\":\"call_2\""))
        assertEquals("Listo, apagué la luz del living.", outcome.result)

        val down = client { _, _, _, _, _ -> throw java.io.IOException("sin red") }
        val failed = down.submitTool("int_gemini_1", "call_2", "luz", """{"area":"living","estado":"on"}""")
        assertTrue(failed.isError)
        assertEquals(null, failed.httpStatus)

        val rejected = client { _, _, _, _, _ -> CoreHttpResult(500, "no") }
        val bad = rejected.submitTool("int_gemini_1", "call_3", "luz", """{"area":"living","estado":"on"}""")
        assertTrue(bad.isError)
        assertEquals(500, bad.httpStatus)
    }

    @Test
    fun `the tool post timeout is fifty seconds for dispositivo and thirteen for the rest`() {
        val timeouts = mutableListOf<Int>()
        val client = client { _, _, _, _, timeoutMs ->
            timeouts += timeoutMs
            CoreHttpResult(200, """{"result":"ok","is_error":false}""")
        }
        client.submitTool("int_gemini_1", "call_1", "dispositivo", "{}")
        client.submitTool("int_gemini_1", "call_2", "luz", "{}")
        assertEquals(listOf(50_000, 13_000), timeouts)
    }

    @Test
    fun `offer omits an empty provider and rejects malformed session fields`() {
        for (provider in listOf(null, "", "   ")) {
            var body = ""
            val client = client(liveProvider = provider) { _, _, _, payload, _ ->
                body = payload
                created(maxSeconds = 10)
            }
            client.exchangeOffer(OFFER, OfferMetadata())
            assertFalse(body.contains("provider"))
        }

        val unsafe = client { _, _, _, _, _ ->
            CoreHttpResult(
                201,
                """{"session_id":"a..b","answer_sdp":${JsonMini.string(ANSWER)},"max_seconds":10}""",
            )
        }
        assertEquals(
            "session_id invalido",
            assertThrows(CoreSignalingException::class.java) {
                unsafe.exchangeOffer(OFFER, OfferMetadata())
            }.message,
        )

        val cases = listOf(
            """{"answer_sdp":${JsonMini.string(ANSWER)},"max_seconds":10}""",
            """{"session_id":"live_1","answer_sdp":"   ","max_seconds":10}""",
            """{"session_id":"live_1","answer_sdp":${JsonMini.string(ANSWER)}}""",
        )
        for (body in cases) {
            val bad = client { _, _, _, _, _ -> CoreHttpResult(201, body) }
            assertThrows(CoreSignalingException::class.java) {
                bad.exchangeOffer(OFFER, OfferMetadata())
            }
        }
    }

    @Test
    fun `a transport core signaling exception is rethrown and a 500 close is rejected`() {
        val original = CoreSignalingException(503, "boom")
        val rethrow = client { _, _, _, _, _ -> throw original }
        val thrown = assertThrows(CoreSignalingException::class.java) {
            rethrow.exchangeOffer(OFFER, OfferMetadata())
        }
        assertTrue(thrown === original)

        val close = client { _, _, _, _, _ -> CoreHttpResult(500, "no") }
        val error = assertThrows(CoreSignalingException::class.java) {
            close.closeLiveSession("live_1")
        }
        assertEquals(500, error.httpStatus)
        val ok = client { _, _, _, _, _ -> CoreHttpResult(200, "") }
        ok.closeLiveSession("live_1")
        for (id in listOf("bad..id", "..", ".", "", "bad id")) {
            val fresh = client { _, _, _, _, _ -> error("must not post") }
            assertThrows(IllegalArgumentException::class.java) { fresh.closeLiveSession(id) }
        }
    }

    @Test
    fun `submit tool rejects unsafe or empty inputs and defaults missing result fields`() {
        val calls = AtomicInteger()
        val client = client { _, _, _, _, _ ->
            calls.incrementAndGet()
            CoreHttpResult(200, "{}")
        }
        for (id in listOf(".", "..", "a..b", "has/slash", "", "a b")) {
            assertTrue(client.submitTool(id, "call", "name", "{}").isError)
        }
        assertTrue(client.submitTool("live_1", "", "name", "{}").isError)
        assertTrue(client.submitTool("live_1", "call", "", "{}").isError)
        assertTrue(client.submitTool("live_1", "call", "name", "[]").isError)
        assertTrue(client.submitTool("live_1", "call", "name", "not json").isError)
        assertEquals(0, calls.get())

        val outcome = client.submitTool(" live_1 ", "call", "name", "{}")
        assertTrue(outcome.isError)
        assertEquals("No pude usar la herramienta.", outcome.result)
        assertEquals(200, outcome.httpStatus)
        assertEquals(1, calls.get())

        val unauthorized = client { _, _, _, _, _ -> CoreHttpResult(401, "") }
        val denied = unauthorized.submitTool("live_1", "call", "name", "{}")
        assertTrue(denied.isError)
        assertEquals(401, denied.httpStatus)
    }

    @Test
    fun `renew success failure and throw mapping`() {
        assertEquals(
            app.tsukumo.live.webrtc.RenewOutcome.Extended(120),
            client { _, _, _, _, _ -> CoreHttpResult(200, """{"max_seconds":120}""") }.renewSession("live_1"),
        )
        for (body in listOf("""{"max_seconds":0}""", """{"max_seconds":-1}""", "{}")) {
            assertEquals(
                app.tsukumo.live.webrtc.RenewOutcome.Network,
                client { _, _, _, _, _ -> CoreHttpResult(200, body) }.renewSession("live_1"),
            )
        }
        assertEquals(
            app.tsukumo.live.webrtc.RenewOutcome.Budget,
            client { _, _, _, _, _ -> CoreHttpResult(402, "") }.renewSession("live_1"),
        )
        for (code in listOf(401, 404, 409, 418)) {
            assertEquals(
                app.tsukumo.live.webrtc.RenewOutcome.NotFound,
                client { _, _, _, _, _ -> CoreHttpResult(code, "") }.renewSession("live_1"),
            )
        }
        for (code in listOf(429, 500, 599)) {
            assertEquals(
                app.tsukumo.live.webrtc.RenewOutcome.Network,
                client { _, _, _, _, _ -> CoreHttpResult(code, "") }.renewSession("live_1"),
            )
        }
        assertEquals(
            app.tsukumo.live.webrtc.RenewOutcome.Budget,
            client { _, _, _, _, _ -> throw CoreSignalingException(402, "no") }.renewSession("live_1"),
        )
        for (code in listOf(401, 404, 409, 418)) {
            assertEquals(
                app.tsukumo.live.webrtc.RenewOutcome.NotFound,
                client { _, _, _, _, _ -> throw CoreSignalingException(code, "no") }.renewSession("live_1"),
            )
        }
        for (code in listOf(429, 500)) {
            assertEquals(
                app.tsukumo.live.webrtc.RenewOutcome.Network,
                client { _, _, _, _, _ -> throw CoreSignalingException(code, "no") }.renewSession("live_1"),
            )
        }
        assertEquals(
            app.tsukumo.live.webrtc.RenewOutcome.Network,
            client { _, _, _, _, _ -> throw CoreSignalingException(null, "no") }.renewSession("live_1"),
        )
        assertEquals(
            app.tsukumo.live.webrtc.RenewOutcome.NotFound,
            client { _, _, _, _, _ -> throw CertificateException("no") }.renewSession("live_1"),
        )
        assertEquals(
            app.tsukumo.live.webrtc.RenewOutcome.Network,
            client { _, _, _, _, _ -> throw java.io.IOException("no") }.renewSession("live_1"),
        )
        for (id in listOf("", ".", "..", "a..b", "bad id")) {
            assertEquals(
                app.tsukumo.live.webrtc.RenewOutcome.NotFound,
                client { _, _, _, _, _ -> error("must not post") }.renewSession(id),
            )
        }
    }

    @Test
    fun `a provider conflict tells who serves the voice now`() {
        val voices = mutableListOf<CoreVoice>()
        val client = client(onVoice = { voices += it }) { _, _, _, _, _ ->
            CoreHttpResult(409, """{"error":"provider_mismatch","provider":"openai","dialect":"openai"}""")
        }
        val error = assertThrows(CoreSignalingException::class.java) {
            client.exchangeOffer(OFFER, OfferMetadata())
        }
        assertEquals(409, error.httpStatus)
        assertEquals(listOf(CoreVoice("openai", "openai")), voices)
    }

    @Test
    fun `a provider conflict keeps the language Core names`() {
        val voices = mutableListOf<CoreVoice>()
        val client = client(onVoice = { voices += it }) { _, _, _, _, _ ->
            CoreHttpResult(409, """{"error":"provider_mismatch","provider":"openai","dialect":"openai","idioma":"zz"}""")
        }
        assertThrows(CoreSignalingException::class.java) { client.exchangeOffer(OFFER, OfferMetadata()) }
        assertEquals(listOf(CoreVoice("openai", "openai", "zz")), voices)
    }

    @Test
    fun `a busy conflict or no network leaves the stored voice alone`() {
        val voices = mutableListOf<CoreVoice>()
        val busy = client(onVoice = { voices += it }) { _, _, _, _, _ ->
            CoreHttpResult(409, """{"error":"busy","provider":"openai"}""")
        }
        val offline = client(onVoice = { voices += it }) { _, _, _, _, _ -> throw java.io.IOException("sin red") }
        for (each in listOf(busy, offline)) {
            assertThrows(CoreSignalingException::class.java) { each.exchangeOffer(OFFER, OfferMetadata()) }
        }
        assertEquals(emptyList<CoreVoice>(), voices)
    }

    @Test
    fun `a created session reports the voice Core used`() {
        val voices = mutableListOf<CoreVoice>()
        val client = client(onVoice = { voices += it }) { _, _, _, _, _ ->
            CoreHttpResult(
                201,
                """{"session_id":"live_1","answer_sdp":${JsonMini.string(ANSWER)},"max_seconds":30,""" +
                    """"provider":"acme","dialect":"openai"}""",
            )
        }
        val result = client.exchangeOffer(OFFER, OfferMetadata())
        assertEquals("openai", result.dialect)
        assertEquals(listOf(CoreVoice("acme", "openai")), voices)
    }

    private fun client(
        pin: String = PIN,
        liveProvider: String? = "gemini",
        onVoice: (CoreVoice) -> Unit = {},
        transport: (URL, String, Map<String, String>, String, Int) -> CoreHttpResult,
    ) = CoreSignalingClient(
        base = URL("https://127.0.0.1:8443"),
        pin = pin,
        token = token,
        clientVersion = "0.1.0",
        liveProvider = liveProvider,
        onVoice = onVoice,
        quotaText = { quotaMessage() },
        transport = transport,
        idioma = IDIOMA_VOZ_ES,
    )

    private fun created(maxSeconds: Int) = CoreHttpResult(
        201,
        """{"session_id":"live_$maxSeconds","answer_sdp":${JsonMini.string(ANSWER)},"max_seconds":$maxSeconds,"budget_remaining_usd":1.5}""",
    )

    private fun keyPair() = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun leaf(key: PublicKey) = object : X509Certificate() {
        override fun getPublicKey(): PublicKey = key
        override fun checkValidity() = Unit
        override fun checkValidity(date: Date?) = Unit
        override fun getVersion(): Int = 3
        override fun getSerialNumber() = java.math.BigInteger.ONE
        override fun getIssuerDN() = javax.security.auth.x500.X500Principal("CN=test")
        override fun getSubjectDN() = javax.security.auth.x500.X500Principal("CN=test")
        override fun getNotBefore(): Date = Date(0)
        override fun getNotAfter(): Date = Date(Long.MAX_VALUE)
        override fun getTBSCertificate(): ByteArray = ByteArray(0)
        override fun getSignature(): ByteArray = ByteArray(0)
        override fun getSigAlgName(): String = "SHA256withRSA"
        override fun getSigAlgOID(): String = "1.2.840.113549.1.1.11"
        override fun getSigAlgParams(): ByteArray? = null
        override fun getIssuerUniqueID(): BooleanArray? = null
        override fun getSubjectUniqueID(): BooleanArray? = null
        override fun getKeyUsage(): BooleanArray? = null
        override fun getBasicConstraints(): Int = -1
        override fun getCriticalExtensionOIDs(): Set<String> = emptySet()
        override fun getNonCriticalExtensionOIDs(): Set<String> = emptySet()
        override fun getExtensionValue(oid: String?): ByteArray? = null
        override fun hasUnsupportedCriticalExtension(): Boolean = false
        override fun getEncoded(): ByteArray = key.encoded
        override fun verify(key: PublicKey?) = Unit
        override fun verify(key: PublicKey?, sigProvider: String?) = Unit
        override fun toString(): String = "leaf"
    }

    private data class Posted(
        val url: URL,
        val pin: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private val token = "ab".repeat(32)

    private companion object {
        const val PIN = "sha256/Q5RCa0rGwsiT7MVcle3LbV/si+sP7Ks8Hf5pxVSiwlA="
        const val OTHER_PIN = "sha256/+e2OKSlu4OBoS0vYa8fmrbvujZp572XiAx/1mKfH8Wo="
        const val OFFER = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        const val ANSWER = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
    }
}
