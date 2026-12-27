package app.tsukumo.live.core

import app.tsukumo.live.webrtc.CoreSignalingClient
import app.tsukumo.live.webrtc.CoreSignalingException
import app.tsukumo.live.webrtc.OfferMetadata
import app.tsukumo.live.webrtc.RenewOutcome
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicInteger

class CoreSessionRenewTest {
    private val token = "tok_0123456789abcdef0123456789abcdef"
    private val pin = "A".repeat(64)

    @Test
    fun `a renewable session is reported and renew sends an empty post with the bearer`() {
        val seen = mutableListOf<String>()
        val client = client { url, _, headers, body, _ ->
            seen += "${url.path} ${headers["Authorization"]} body=$body"
            when {
                url.path.endsWith("/renew") ->
                    CoreHttpResult(200, """{"max_seconds":240}""")
                else -> CoreHttpResult(
                    201,
                    """{"session_id":"int_gemini_1","answer_sdp":"v=0","max_seconds":120,"provider":"gemini","renewable":true}""",
                )
            }
        }
        val opened = client.exchangeOffer("v=0", OfferMetadata())
        assertTrue(opened.renewable)
        assertEquals(RenewOutcome.Extended(240), client.renewSession(opened.sessionId))
        assertEquals(
            listOf(
                "/v1/live/session Bearer $token body={\"mode\":\"station\",\"offer_sdp\":\"v=0\",\"client_version\":\"0.1.0\",\"provider\":\"gemini\"}",
                "/v1/live/session/int_gemini_1/renew Bearer $token body={}",
            ),
            seen,
        )
    }

    @Test
    fun `a session without renewable is not renewed`() {
        val client = client { _, _, _, _, _ ->
            CoreHttpResult(201, """{"session_id":"int_gemini_1","answer_sdp":"v=0","max_seconds":120}""")
        }
        val opened = client.exchangeOffer("v=0", OfferMetadata())
        assertFalse(opened.renewable)
    }

    @Test
    fun `budget not found and expired are reported without retrying`() {
        assertEquals(RenewOutcome.Budget, renewOnce { CoreHttpResult(402, """{"error":"budget"}""") })
        assertEquals(RenewOutcome.NotFound, renewOnce { CoreHttpResult(404, """{"error":"not_found"}""") })
        assertEquals(RenewOutcome.NotFound, renewOnce { CoreHttpResult(409, """{"error":"expired"}""") })
    }

    @Test
    fun `a 402 surfaced as an exception is still budget`() {
        val client = client { _, _, _, _, _ ->
            throw CoreSignalingException(402, "budget")
        }
        assertEquals(RenewOutcome.Budget, client.renewSession("int_gemini_1"))
    }

    @Test
    fun `a network failure and a server error are retryable`() {
        assertEquals(RenewOutcome.Network, renewOnce { throw java.io.IOException("caida") })
        assertEquals(RenewOutcome.Network, renewOnce { CoreHttpResult(500, "boom") })
    }

    @Test
    fun `a 429 on renew is retried like a network failure`() {
        assertEquals(RenewOutcome.Network, renewOnce { CoreHttpResult(429, "slow down") })
        assertEquals(RenewOutcome.Network, renewOnce { throw CoreSignalingException(429, "slow down") })
    }

    @Test
    fun `a certificate failure or a rejected token stops the renewal`() {
        assertEquals(
            RenewOutcome.NotFound,
            renewOnce { throw CertificateException("pin") },
        )
        assertEquals(RenewOutcome.NotFound, renewOnce { CoreHttpResult(401, "no") })
    }

    @Test
    fun `a bogus session id never opens a request`() {
        val calls = AtomicInteger(0)
        val client = client { _, _, _, _, _ ->
            calls.incrementAndGet()
            CoreHttpResult(200, """{"max_seconds":240}""")
        }
        assertEquals(RenewOutcome.NotFound, client.renewSession("../etc"))
        assertEquals(0, calls.get())
    }

    private fun renewOnce(response: () -> CoreHttpResult): RenewOutcome {
        val client = client { _, _, _, _, _ -> response() }
        return client.renewSession("int_gemini_1")
    }

    private fun client(
        transport: (URL, String, Map<String, String>, String, Int) -> CoreHttpResult,
    ) = CoreSignalingClient(
        base = URL("https://127.0.0.1:8443"),
        pin = pin,
        token = token,
        clientVersion = "0.1.0",
        liveProvider = "gemini",
        transport = transport,
        idioma = IDIOMA_VOZ_ES,
        quotaText = { "provider_quota" },
    )
}
