package app.tsukumo.live.webrtc

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class StubSignalingClientDeviceTest {
    @Test
    fun `exchangeOffer sends the offer payload and parses the answer`() {
        val stub = LocalHttpStub()
        try {
            stub.handler = { request ->
                when (request.path) {
                    "/offer" -> LocalHttpStub.Response(
                        200,
                        """{"session_id":"live_stub","sdp":"v=0\r\nc=IN IP4 127.0.0.1\r\n","max_seconds":42}""",
                    )
                    "/complete" -> LocalHttpStub.Response(200, """{"ok":true,"phase":"COMPLETED"}""")
                    else -> LocalHttpStub.Response(404, "{}")
                }
            }
            val client = StubSignalingClient(stub.url + "/")
            assertEquals(stub.url, client.baseUrl)
            val result = client.exchangeOffer(
                "v=0\r\n",
                OfferMetadata(
                    mode = "station",
                    codec = "opus",
                    sampleRate = 16_000,
                    includeVideo = true,
                    preRollMs = 1500,
                    maxRingDelayMs = 200,
                    liveDurationMs = 3000,
                ),
            )
            assertEquals("live_stub", result.sessionId)
            assertEquals(42, result.maxSeconds)
            assertTrue(result.answerSdp.contains("c=IN IP4 127.0.0.1"))
            val offer = stub.requests.first()
            assertEquals("POST", offer.method)
            assertEquals("/offer", offer.path)
            assertEquals("application/json; charset=utf-8", offer.headers["content-type"])
            val sent = JSONObject(offer.body)
            assertEquals("offer", sent.getString("type"))
            assertEquals("v=0\r\n", sent.getString("sdp"))
            assertEquals("station", sent.getString("mode"))
            assertEquals("opus", sent.getString("codec"))
            assertEquals(16_000, sent.getInt("sample_rate"))
            assertEquals("RING", sent.getString("drain_mode"))
            assertFalse(sent.getBoolean("clip_sent"))
            assertTrue(sent.getBoolean("include_video"))
            assertEquals(1500, sent.getInt("pre_roll_ms"))
            assertEquals(200, sent.getInt("max_ring_delay_ms"))
            assertEquals(3000, sent.getInt("live_duration_ms"))

            val summary = client.completeSession("live_stub", JSONObject().put("frames", 7))
            assertEquals(true, summary!!.getBoolean("ok"))
            val complete = stub.requests.last()
            assertEquals("/complete", complete.path)
            val completeBody = JSONObject(complete.body)
            assertEquals("live_stub", completeBody.getString("session_id"))
            assertEquals(7, completeBody.getJSONObject("feeder").getInt("frames"))
        } finally {
            stub.close()
        }
    }

    @Test
    fun `optional response fields and missing feeder stats are omitted`() {
        val stub = LocalHttpStub()
        try {
            stub.handler = {
                LocalHttpStub.Response(200, """{"session_id":"s","sdp":"v=0\r\nc=IN IP4 10.1.2.3\r\n"}""")
            }
            val client = StubSignalingClient(stub.url)
            val result = client.exchangeOffer("v=0\r\n", OfferMetadata(liveDurationMs = null))
            assertEquals("s", result.sessionId)
            assertNull(result.maxSeconds)
            assertFalse(JSONObject(stub.requests.first().body).has("live_duration_ms"))
            val summary = client.completeSession("s", null)
            assertTrue(summary != null)
            assertFalse(JSONObject(stub.requests.last().body).has("feeder"))
        } finally {
            stub.close()
        }
    }

    @Test
    fun `invalid or unsafe stub responses are rejected`() {
        val stub = LocalHttpStub()
        try {
            val client = StubSignalingClient(stub.url)
            stub.handler = { LocalHttpStub.Response(200, """{"sdp":"v=0\r\n"}""") }
            val noSession = assertThrows(IllegalStateException::class.java) {
                client.exchangeOffer("v=0\r\n", OfferMetadata())
            }
            assertTrue(noSession.message!!.contains("session_id"))

            stub.handler = { LocalHttpStub.Response(200, """{"session_id":"s","sdp":"  "}""") }
            val noSdp = assertThrows(IllegalStateException::class.java) {
                client.exchangeOffer("v=0\r\n", OfferMetadata())
            }
            assertTrue(noSdp.message!!.contains("answer"))

            stub.handler = {
                LocalHttpStub.Response(200, """{"session_id":"s","sdp":"v=0\r\nc=IN IP4 8.8.8.8\r\n"}""")
            }
            val publicAnswer = assertThrows(IllegalArgumentException::class.java) {
                client.exchangeOffer("v=0\r\n", OfferMetadata())
            }
            assertTrue(publicAnswer.message!!.contains("fuera de loopback"))
        } finally {
            stub.close()
        }
    }

    @Test
    fun `explicit null max seconds is treated as absent`() {
        val stub = LocalHttpStub()
        try {
            stub.handler = {
                LocalHttpStub.Response(
                    200,
                    """{"session_id":"s","sdp":"v=0\r\nc=IN IP4 127.0.0.1\r\n","max_seconds":null}""",
                )
            }
            val result = StubSignalingClient(stub.url).exchangeOffer("v=0\r\n", OfferMetadata())
            assertNull(result.maxSeconds)
        } finally {
            stub.close()
        }
    }

    @Test
    fun `http errors explain status and body`() {
        val stub = LocalHttpStub()
        try {
            stub.handler = { LocalHttpStub.Response(500, "stub caido") }
            val client = StubSignalingClient(stub.url)
            val error = assertThrows(IllegalStateException::class.java) {
                client.exchangeOffer("v=0\r\n", OfferMetadata())
            }
            assertTrue(error.message!!.contains("HTTP 500"))
            assertTrue(error.message!!.contains("stub caido"))
            val completeError = assertThrows(IllegalStateException::class.java) {
                client.completeSession("s", null)
            }
            assertTrue(completeError.message!!.contains("HTTP 500"))

            stub.handler = { LocalHttpStub.Response(500, "") }
            val emptyBody = assertThrows(IllegalStateException::class.java) {
                client.completeSession("s", null)
            }
            assertTrue(emptyBody.message!!.contains("HTTP 500"))

            stub.handler = { LocalHttpStub.Response(199, "informativa") }
            val below200 = assertThrows(IllegalStateException::class.java) {
                client.completeSession("s", null)
            }
            assertTrue(below200.message!!, below200.message!!.contains("HTTP 199"))
        } finally {
            stub.close()
        }
    }

    @Test
    fun `interface defaults keep stub and core behavior apart`() {
        val signaling = object : SdpSignalingClient {
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata) =
                OfferExchangeResult("s", offerSdp)
        }
        assertFalse(signaling.usesCoreCap)
        signaling.closeLiveSession("s")
        assertEquals(RenewOutcome.Unsupported, signaling.renewSession("s"))
        val tool = signaling.submitTool("s", "c", "luz", "{}")
        assertTrue(tool.isError)
        assertTrue(tool.result.isNotBlank())
        assertNull(tool.httpStatus)
        assertNull(signaling.completeSession("s", null))
    }
}
