package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.dialect.GeminiDialect
import app.tsukumo.live.webrtc.dialect.LiveDialects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class GeminiLiveEventsTest {
    @Test
    fun `the core route uses the events channel and openai keeps oai-events`() {
        assertEquals("events", LiveDialects.profile(usesCoreCap = true, provider = "gemini").clientChannel)
        assertEquals("oai-events", LiveDialects.profile(usesCoreCap = true, provider = "openai").clientChannel)
        assertEquals("oai-events", LiveWebRtcSession.DATA_CHANNEL_LABEL)
    }

    @Test
    fun `the interaction gate only waits on core gemini sessions`() {
        assertTrue(awaitsInteractionConnected(usesCoreCap = true, liveProvider = "gemini"))
        assertFalse(awaitsInteractionConnected(usesCoreCap = false, liveProvider = "gemini"))
        assertFalse(awaitsInteractionConnected(usesCoreCap = true, liveProvider = "openai"))
        assertFalse(awaitsInteractionConnected(usesCoreCap = false, liveProvider = "openai"))
    }

    @Test
    fun `a provider that does not match closes with a clear error`() {
        assertNull(providerMismatch("gemini", "gemini"))
        assertNull(providerMismatch("openai", "openai"))
        val missing = providerMismatch("gemini", null)
        val other = providerMismatch("gemini", "openai")
        assertNotNull(missing)
        assertNotNull(other)
        assertTrue(missing!!.contains("gemini"))
        assertTrue(other!!.contains("openai"))
    }

    @Test
    fun `completed cancelled and error end the session and a transcript does not`() {
        assertTrue(liveEventDisposition("""{"type":"session.closed"}""").terminal)
        assertTrue(liveEventDisposition("""{"type":"interaction.completed"}""").terminal)
        assertTrue(liveEventDisposition("""{"type":"interaction.cancelled"}""").terminal)
        assertTrue(liveEventDisposition("""{"type":"error"}""").terminal)
        assertFalse(liveEventDisposition("""{"type":"output.interrupted"}""").terminal)
        assertFalse(liveEventDisposition("""{"type":"usage_update"}""").terminal)
        assertFalse(liveEventDisposition("""{"type":"function_call"}""").terminal)
    }

    @Test
    fun `transcript debugging takes transcript audio interruption and connection events only`() {
        assertTrue(isTranscribedLiveEvent("output.transcript.text"))
        assertTrue(isTranscribedLiveEvent("output.transcript.delta"))
        assertTrue(isTranscribedLiveEvent("output.audio.start"))
        assertTrue(isTranscribedLiveEvent("output.audio.stop"))
        assertTrue(isTranscribedLiveEvent("output.interrupted"))
        assertTrue(isTranscribedLiveEvent("interaction.connected"))
        assertFalse(isTranscribedLiveEvent("function_call"))
        assertFalse(isTranscribedLiveEvent("setupComplete"))
        assertFalse(isTranscribedLiveEvent(""))
    }

    @Test
    fun `a sent function result is read back with name error flag and result`() {
        val payload = functionResultEvent("call_1", "luz", isError = false, result = "listo")
        val parsed = parseSentFunctionResult(payload)
        assertEquals("luz", parsed?.name)
        assertEquals(false, parsed?.isError)
        assertTrue(parsed?.result?.contains("listo") == true)
        assertNull(parseSentFunctionResult("""{"event_type":"interaction.cancel"}"""))
    }

    @Test
    fun `cancel and the function result use the documented event names`() {
        assertEquals("""{"event_type":"interaction.cancel"}""", interactionCancelEvent())
        val payload = functionResultEvent(
            callId = "call_1",
            name = "luz",
            isError = false,
            result = "Listo, apagué la luz del living.",
        )
        assertTrue(payload.contains("\"event_type\":\"function_result\""))
        assertTrue(payload.contains("\"call_id\":\"call_1\""))
        assertTrue(payload.contains("\"name\":\"luz\""))
        assertTrue(payload.contains("\"is_error\":false"))
        assertTrue(payload.contains("Listo, apagué la luz del living."))
    }

    @Test
    fun `a function call leaves the caller thread and a core failure is an error result`() {
        val caller = Thread.currentThread()
        val ranOn = AtomicReference<Thread>()
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val posts = AtomicInteger(0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val relay = ToolRelay(executor, GeminiDialect.newCodec()) { _, name, arguments, _ ->
                posts.incrementAndGet()
                ranOn.set(Thread.currentThread())
                assertEquals("luz", name)
                assertTrue(arguments.contains("\"area\":\"living\""))
                assertTrue(arguments.contains("\"estado\":\"off\""))
                LiveToolOutcome(
                    isError = false,
                    result = "Listo, apagué la luz del living.",
                    httpStatus = 200,
                )
            }
            val call = parseGeminiFunctionCall(
                """{"event_type":"function_call","call_id":"call_1","name":"luz","arguments":{"area":"living","estado":"off"}}""",
            )
            assertNotNull(call)
            relay.handle(call!!) { sent += it }
            waitFor(sent)
            assertEquals(1, posts.get())
            assertNotEquals(caller, ranOn.get())
            assertTrue(sent.single().contains("\"is_error\":false"))

            val failing = ToolRelay(executor, GeminiDialect.newCodec()) { _, _, _, _ ->
                throw java.io.IOException("sin red")
            }
            val again = parseGeminiFunctionCall(
                """{"event_type":"function_call","call_id":"call_2","name":"luz","arguments":"{\"area\":\"living\",\"estado\":\"on\"}"}""",
            )
            failing.handle(again!!) { sent += it }
            waitFor(sent, expected = 2)
            assertTrue(sent.last().contains("\"is_error\":true"))
            assertTrue(sent.last().contains("\"call_id\":\"call_2\""))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `arguments that are not an object do not call core`() {
        val posts = AtomicInteger(0)
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val relay = ToolRelay(executor, GeminiDialect.newCodec()) { _, _, _, _ ->
                posts.incrementAndGet()
                LiveToolOutcome(false, "no", 200)
            }
            val call = parseGeminiFunctionCall(
                """{"event_type":"function_call","call_id":"call_9","name":"luz","arguments":"living"}""",
            )
            assertNotNull(call)
            assertFalse(call!!.argumentsOk)
            relay.handle(call) { sent += it }
            waitFor(sent)
            assertEquals(0, posts.get())
            assertTrue(sent.single().contains("\"is_error\":true"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `the google prefix is normalized once when reading the event`() {
        assertEquals("luz", normalizeToolName("google:luz"))
        assertEquals("no_es_para_mi", normalizeToolName(" google:no_es_para_mi "))
        assertEquals("luz", normalizeToolName("luz"))
        val call = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c1","name":"google:no_es_para_mi","arguments":{}}""",
        )
        assertEquals("no_es_para_mi", call?.name)
        assertEquals(GeminiLocalTool.NOT_ADDRESSED, geminiToolRoute(call!!.name))
    }

    @Test
    fun `the tool post timeout depends on the tool name`() {
        assertEquals(13_000, corePostTimeoutMs("/v1/live/session/int_gemini_1/tool"))
        assertEquals(3_000, corePostTimeoutMs("/v1/live/session/int_gemini_1/close"))
        assertEquals(30_000, corePostTimeoutMs("/v1/live/session"))
        assertEquals(50_000, toolReadTimeoutMs("dispositivo"))
        assertEquals(50_000, toolReadTimeoutMs(" dispositivo "))
        assertEquals(13_000, toolReadTimeoutMs("luz"))
    }

    @Test
    fun `a fatal error from core still sends the end notice`() {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val relay = ToolRelay(executor, GeminiDialect.newCodec()) { _, _, _, _ -> throw StackOverflowError("boom") }
            val call = parseGeminiFunctionCall(
                """{"event_type":"function_call","call_id":"call_9","name":"luz","arguments":{}}""",
            )
            relay.handle(checkNotNull(call)) { sent += it }
            waitFor(sent)
            assertTrue(sent.single().contains("\"is_error\":true"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `the function result is one json object`() {
        val payload = functionResultEvent("call_1", "luz", false, "Listo, apagué la luz del living.")
        assertTrue(payload.contains("\"result\":{\"mensaje\":\"Listo, apagué la luz del living.\"}"))
        assertFalse(payload.contains("\"result\":\"Listo"))
    }

    @Test
    fun `arguments must be one complete object`() {
        val hostile = """{"event_type":"function_call","call_id":"call_1","name":"otra","arguments":"{},\"call_id\":\"call_2\",\"name\":\"luz\",\"arguments\":{\"area\":\"living\",\"estado\":\"off\"}"}"""
        val call = parseGeminiFunctionCall(hostile)
        assertNotNull(call)
        assertFalse(call!!.argumentsOk)
    }

    @Test
    fun `an empty call id is discarded`() {
        val call = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"","name":"luz","arguments":{"area":"living","estado":"off"}}""",
        )
        assertNull(call)
    }

    @Test
    fun `a rejected executor still sends its error result from the signaling thread`() {
        val executor = Executors.newSingleThreadExecutor()
        executor.shutdown()
        assertTrue(executor.awaitTermination(1, TimeUnit.SECONDS))
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val relay = ToolRelay(executor, GeminiDialect.newCodec()) { _, _, _, _ ->
            LiveToolOutcome(isError = false, result = "no", httpStatus = 200)
        }
        val call = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"call_1","name":"luz","arguments":{"area":"living","estado":"off"}}""",
        )
        assertFalse(relay.handle(checkNotNull(call)) { sent += it })
        assertEquals(1, sent.size)
        assertTrue(sent.single().contains("\"call_id\":\"call_1\""))
        assertTrue(sent.single().contains("\"is_error\":true"))
    }

    @Test
    fun `an executor that throws something else still rejects once and returns false`() {
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val relay = ToolRelay(Executor { throw IllegalStateException("pool roto") }, GeminiDialect.newCodec()) { _, _, _, _ ->
            LiveToolOutcome(isError = false, result = "no", httpStatus = 200)
        }
        val call = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"call_1","name":"luz","arguments":{"area":"living","estado":"off"}}""",
        )
        assertFalse(relay.handle(checkNotNull(call)) { sent += it })
        assertEquals(1, sent.size)
        assertTrue(sent.single().contains("\"call_id\":\"call_1\""))
        assertTrue(sent.single().contains("\"is_error\":true"))
    }

    @Test
    fun `a duplicate in flight is not accepted again`() {
        val executor = Executors.newSingleThreadExecutor()
        val accepted = AtomicInteger(0)
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val release = CountDownLatch(1)
        try {
            val relay = ToolRelay(executor, GeminiDialect.newCodec()) { _, _, _, _ ->
                release.await(2, TimeUnit.SECONDS)
                LiveToolOutcome(false, "Listo.", 200)
            }
            val call = parseGeminiFunctionCall(
                """{"event_type":"function_call","call_id":"call_1","name":"luz","arguments":{"area":"living","estado":"on"}}""",
            )
            assertNotNull(call)
            assertTrue(relay.handle(call!!, onAccepted = { accepted.incrementAndGet() }) { sent += it })
            assertFalse(relay.handle(call, onAccepted = { accepted.incrementAndGet() }) { sent += it })
            assertEquals(1, accepted.get())
            release.countDown()
            waitFor(sent)
            assertEquals(1, sent.size)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `the tool key serializes luz and groups dispositivo by its name`() {
        val luz = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c1","name":"luz","arguments":{"area":"living","estado":"on"}}""",
        )
        val tele = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c2","name":"dispositivo","arguments":{"nombre":"tele","accion":"power"}}""",
        )
        val otraVezTele = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c3","name":"dispositivo","arguments":{"nombre":"tele","accion":"volume"}}""",
        )
        val tv = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c4","name":"dispositivo","arguments":{"nombre":"tv","accion":"power"}}""",
        )
        assertNotNull(luz)
        assertNotNull(tele)
        assertNotNull(otraVezTele)
        assertNotNull(tv)
        assertEquals("luz", toolKey(luz!!))
        assertEquals(toolKey(tele!!), toolKey(otraVezTele!!))
        assertNotEquals(toolKey(tele), toolKey(tv!!))
        assertNotEquals(toolKey(tele), "luz")
    }

    @Test
    fun `status update and error are terminal and a server end does not cancel`() {
        val completed = liveEventDisposition(
            """{"event_type":"interaction.status_update","status":"completed"}""",
        )
        assertTrue(completed.terminal)
        assertFalse(completed.failed)
        val failed = liveEventDisposition(
            """{"event_type":"interaction.status_update","status":"failed"}""",
        )
        assertTrue(failed.terminal)
        assertTrue(failed.failed)
        val error = liveEventDisposition(
            """{"event_type":"error","error":{"code":"invalid_request","message":"secreto del usuario"}}""",
        )
        assertTrue(error.terminal)
        assertTrue(error.failed)
        assertEquals("invalid_request", error.errorCode)
        val line = liveErrorLogLine(
            liveEventDisposition("""{"event_type":"error","error":{"code":"invalid_request","message":"secreto del usuario"}}""").errorCode,
        )
        assertEquals("error.code=invalid_request", line)
        assertFalse(line!!.contains("secreto"))
        assertFalse(shouldSendInteractionCancel(fromServer = true))
        assertTrue(shouldSendInteractionCancel(fromServer = false))
    }

    @Test
    fun `gemini does not offer video`() {
        assertFalse(LiveDialects.includeVideoForProvider("gemini"))
        assertTrue(LiveDialects.includeVideoForProvider("openai"))
    }

    @Test
    fun `close still releases the feeder latch and wakelock when cancel throws`() {
        val order = mutableListOf<String>()
        releaseSessionClose(
            cancel = { error("canal") },
            finishFeeder = { order += "feeder" },
            countDownLatch = { order += "latch" },
            releaseWakeLock = { order += "wake" },
        )
        assertEquals(listOf("feeder", "latch", "wake"), order)
    }

    @Test
    fun `the same call id twice reaches core once`() {
        val posts = AtomicInteger(0)
        val sent = Collections.synchronizedList(mutableListOf<String>())
        val executor = Executors.newSingleThreadExecutor()
        try {
            val relay = ToolRelay(executor, GeminiDialect.newCodec()) { _, _, _, _ ->
                posts.incrementAndGet()
                LiveToolOutcome(false, "Listo.", 200)
            }
            val call = parseGeminiFunctionCall(
                """{"event_type":"function_call","call_id":"call_1","name":"luz","arguments":{"area":"living","estado":"on"}}""",
            )
            assertNotNull(call)
            relay.handle(call!!) { sent += it }
            relay.handle(call) { sent += it }
            waitFor(sent)
            Thread.sleep(100)
            assertEquals(1, posts.get())
            assertEquals(1, sent.size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `only a gemini channel labelled events is adopted as the server channel`() {
        assertTrue(isServerEventsChannel("gemini", "events"))
        assertFalse(isServerEventsChannel("gemini", "oai-events"))
        assertFalse(isServerEventsChannel("openai", "events"))
    }

    @Test
    fun `a closed client channel keeps the session but a closed server channel ends it`() {
        assertFalse(sessionEndsOnChannelClose(fromServer = false, otherChannelOpen = true))
        assertTrue(sessionEndsOnChannelClose(fromServer = false, otherChannelOpen = false))
        assertTrue(sessionEndsOnChannelClose(fromServer = true, otherChannelOpen = true))
        assertTrue(sessionEndsOnChannelClose(fromServer = true, otherChannelOpen = false))
    }

    @Test
    fun `a google quota rejection is shown clearly`() {
        assertEquals("Se acabó el cupo del proveedor de voz", quotaMessage())
    }

    @Test
    fun `the not addressed tool is local and its result is not sent by default`() {
        assertEquals(GeminiLocalTool.GOODBYE, geminiToolRoute(GOODBYE_TOOL))
        assertEquals(GeminiLocalTool.NOT_ADDRESSED, geminiToolRoute(NOT_ADDRESSED_TOOL))
        assertEquals(GeminiLocalTool.RELAY, geminiToolRoute("luz"))
        assertEquals(GeminiLocalTool.RELAY, geminiToolRoute("dispositivo"))
        assertFalse(sendNotAddressedResult())
    }

    @Test
    fun `event type falls back to type and transcript text only reads deltas`() {
        assertEquals("type.event", liveEventType("""{"type":"type.event"}"""))
        assertEquals("", liveEventType("""{}"""))
        assertEquals("ok", liveTranscriptText("output.transcript.delta", """{"text":"ok"}"""))
        assertNull(liveTranscriptText("output.transcript.done", """{"text":"ok"}"""))
        assertNull(liveTranscriptText("output.transcript.delta", """{}"""))
    }

    @Test
    fun `sent function results require a name and tolerate missing optional fields`() {
        assertNull(parseSentFunctionResult("""{"event_type":"other","name":"luz"}"""))
        assertNull(parseSentFunctionResult("""{"event_type":"function_result","name":"  "}"""))
        assertNull(parseSentFunctionResult("""{"event_type":"function_result"}"""))
        val minimal = parseSentFunctionResult("""{"event_type":"function_result","name":" luz "}""")
        assertEquals("luz", minimal?.name)
        assertEquals(false, minimal?.isError)
        assertEquals("", minimal?.result)
        val raw = parseSentFunctionResult("""{"event_type":"function_result","name":"luz","is_error":true,"result":123}""")
        assertEquals(true, raw?.isError)
        assertEquals("123", raw?.result)
    }

    @Test
    fun `function calls validate event id name and argument shapes`() {
        assertNull(parseGeminiFunctionCall("""{"event_type":"other","call_id":"c","name":"luz"}"""))
        assertNull(parseGeminiFunctionCall("""{"event_type":"function_call","call_id":"  ","name":"luz"}"""))
        val noName = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c1","arguments":{"a":1}}""",
        )
        assertEquals("", noName?.name)
        assertEquals(false, noName?.argumentsOk)

        val blankArgs = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c2","name":"luz","arguments":"   "}""",
        )
        assertEquals("{}", blankArgs?.argumentsJson)
        assertEquals(false, blankArgs?.argumentsOk)

        val missingArgs = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c3","name":"luz"}""",
        )
        assertEquals("{}", missingArgs?.argumentsJson)
        assertEquals(false, missingArgs?.argumentsOk)

        val arrayArgs = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c4","name":"luz","arguments":[1,2]}""",
        )
        assertEquals("{}", arrayArgs?.argumentsJson)
        assertEquals(false, arrayArgs?.argumentsOk)

        val quotedObject = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c5","name":"luz","arguments":"{\"b\":2,\"a\":1}"}""",
        )
        assertEquals("""{"b":2,"a":1}""", quotedObject?.argumentsJson)
        assertEquals(true, quotedObject?.argumentsOk)

        val badQuoted = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c6","name":"luz","arguments":"not an object"}""",
        )
        assertEquals("{}", badQuoted?.argumentsJson)
        assertEquals(false, badQuoted?.argumentsOk)

        val noArgumentsKey = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c7","name":"luz","arguments":"{bad}"}""",
        )
        assertEquals("{}", noArgumentsKey?.argumentsJson)
        assertEquals(false, noArgumentsKey?.argumentsOk)
    }

    @Test
    fun `tool key for dispositivo requires a string name and trims it`() {
        val noName = LiveToolCall("c1", DISPOSITIVO_TOOL, "{}", true)
        assertEquals("dispositivo:", toolKey(noName))
        val blank = LiveToolCall("c2", DISPOSITIVO_TOOL, """{"nombre":"   "}""", true)
        assertEquals("dispositivo:", toolKey(blank))
        val named = LiveToolCall("c3", DISPOSITIVO_TOOL, """{"nombre":" tele "}""", true)
        assertEquals("dispositivo:tele", toolKey(named))
    }

    @Test
    fun `relay survives send failures and closes its lanes`() {
        val calls = AtomicInteger(0)
        val relay = ToolRelay(
            Executor { it.run() },
            GeminiDialect.newCodec(),
            submit = { _, _, _, _ ->
                calls.incrementAndGet()
                LiveToolOutcome(false, "ok", 200)
            },
        )
        val call = LiveToolCall("c1", "luz", "{}", true)
        assertTrue(relay.handle(call, send = { throw IllegalStateException("send") }))
        assertEquals(1, calls.get())
        relay.close()
        assertFalse(relay.handle(call, send = { throw IllegalStateException("send") }))
        assertEquals(1, calls.get())
    }

    @Test
    fun `the seen call cache evicts the oldest id after its limit`() {
        val sent = AtomicInteger(0)
        val relay = ToolRelay(
            Executor { it.run() },
            GeminiDialect.newCodec(),
            submit = { _, _, _, _ -> LiveToolOutcome(false, "ok", 200) },
        )
        for (i in 0..256) {
            assertTrue(relay.handle(LiveToolCall("id_$i", "luz", "{}", true)) { sent.incrementAndGet() })
        }
        assertEquals(257, sent.get())
        assertTrue(relay.handle(LiveToolCall("id_0", "luz", "{}", true)) { sent.incrementAndGet() })
        assertFalse(relay.handle(LiveToolCall("id_256", "luz", "{}", true)) { sent.incrementAndGet() })
        assertTrue(relay.handle(LiveToolCall("id_1", "luz", "{}", true)) { sent.incrementAndGet() })
        assertEquals(259, sent.get())
    }

    private fun waitFor(sent: MutableList<String>, expected: Int = 1) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (sent.size < expected && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(expected, sent.size)
    }

    @Test
    fun `a function call without call id is rejected`() {
        assertNull(
            parseGeminiFunctionCall(
                """{"event_type":"function_call","name":"luz","arguments":{}}""",
            ),
        )
        assertNull(
            parseGeminiFunctionCall(
                """{"event_type":"function_call","call_id":"  ","name":"luz","arguments":{}}""",
            ),
        )
    }

    @Test
    fun `missing or blank arguments and an empty name mark the call not usable`() {
        val missing = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c1","name":"luz"}""",
        )
        assertEquals("{}", missing!!.argumentsJson)
        assertFalse(missing.argumentsOk)

        val blank = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c1","name":"luz","arguments":""}""",
        )
        assertEquals("{}", blank!!.argumentsJson)
        assertFalse(blank.argumentsOk)

        val noName = parseGeminiFunctionCall(
            """{"event_type":"function_call","call_id":"c1","name":"","arguments":{"a":1}}""",
        )
        assertEquals("{\"a\":1}", noName!!.argumentsJson)
        assertFalse(noName.argumentsOk)
    }
}
