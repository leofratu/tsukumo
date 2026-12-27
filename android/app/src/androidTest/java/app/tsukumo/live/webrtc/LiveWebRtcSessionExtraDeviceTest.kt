package app.tsukumo.live.webrtc

import android.content.Context
import android.content.ContextWrapper
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import app.tsukumo.live.R
import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class LiveWebRtcSessionExtraDeviceTest {
    @Test(timeout = 30_000)
    fun `close before run uses default reason and leaves a clean result`() {
        val session = buildSession(
            context = appContext(),
            config = baseConfig(),
            signaling = FakeCorePeer(maxSeconds = 30),
        )
        assertTrue(session.machine.tryBeginTrigger("test"))
        session.session.close()
        assertNull(session.session.sessionId())
        val result = session.session.run()
        assertTrue(result.ok)
        assertNull(result.error)
        assertFalse(result.detectorStopped)
        assertTrue(result.report.optString("ended").contains("cerrada"))
        assertEquals("other", result.report.optString("close_reason"))
    }

    @Test(timeout = 30_000)
    fun `video transceiver is negotiated in the offer and exchange`() {
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
                throw IllegalStateException("sin peer de video")
            }
        }
        val running = start(
            appContext(),
            baseConfig(
                includeVideoTransceiver = true,
                playResponseAudio = true,
            ),
            signaling,
        )
        assertTrue(running.done.await(8, TimeUnit.SECONDS))
        val result = running.result()!!
        assertFalse(result.ok)
        assertTrue(result.error!!, result.error!!.contains("sin peer de video"))
        assertTrue(result.report.getBoolean("include_video_transceiver"))
        assertTrue(result.report.getBoolean("offer_has_video"))
        assertTrue(result.report.getBoolean("offer_video_sendonly"))
    }

    @Test(timeout = 30_000)
    fun `close during wake lock acquisition discards the lock and ends cleanly`() {
        val real = appContext()
        val holder = AtomicReference<LiveWebRtcSession?>()
        val context = object : ContextWrapper(real) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.POWER_SERVICE) {
                    holder.get()?.close("cierre durante wakelock")
                }
                return super.getSystemService(name)
            }
        }
        val session = buildSession(
            context = context,
            config = baseConfig(),
            signaling = FakeCorePeer(maxSeconds = 30),
        )
        holder.set(session.session)
        assertTrue(session.machine.tryBeginTrigger("test"))
        val result = session.session.run()
        assertTrue(result.ok)
        assertNull(result.error)
        assertTrue(result.report.optString("ended").contains("cerrada"))
        assertFalse("el wakelock descartado quedo retenido", wakeLockHeld("webrtc:session"))
    }

    @Test(timeout = 30_000)
    fun `wake lock failure does not abort the session`() {
        val real = appContext()
        val context = object : ContextWrapper(real) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.POWER_SERVICE) throw SecurityException("sin wakelock")
                return super.getSystemService(name)
            }
        }
        val core = FakeCorePeer(maxSeconds = 1)
        val running = start(context, baseConfig(), core)
        assertTrue(running.done.await(8, TimeUnit.SECONDS))
        val result = running.result()!!
        assertTrue(result.error, result.ok)
        assertNull(result.error)
        assertEquals("live_fake", result.sessionId)
    }

    @Test(timeout = 30_000)
    fun `provider mismatch fails before applying the answer and closes Core`() {
        val context = appContext()
        val core = FakeCorePeer(provider = "openai", maxSeconds = 60)
        val running = start(context, baseConfig(liveProvider = "gemini"), core)
        assertTrue(running.done.await(8, TimeUnit.SECONDS))
        val result = running.result()!!
        assertFalse(result.ok)
        val expected = context.getString(
            R.string.session_error_provider_mismatch,
            "gemini",
            "openai",
        )
        assertTrue(result.error!!, result.error!!.contains(expected))
        assertTrue(running.states.contains(LiveSessionStateMachine.State.FAILED))
        assertTrue(awaitInt(core.closeCalls, 1, 3_000))
        assertEquals("other", result.report.optString("close_reason"))
    }

    @Test(timeout = 30_000)
    fun `signaling failure is reported and fails the state machine`() {
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
                throw IllegalStateException("sin senal")
            }
        }
        val running = start(appContext(), baseConfig(), signaling)
        assertTrue(running.done.await(8, TimeUnit.SECONDS))
        val result = running.result()!!
        assertFalse(result.ok)
        assertTrue(result.error!!, result.error!!.contains("sin senal"))
        assertNull(result.sessionId)
        assertTrue(running.states.contains(LiveSessionStateMachine.State.FAILED))
    }

    @Test(timeout = 30_000)
    fun `malformed answer fails while setting the remote description`() {
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata) =
                OfferExchangeResult("live_bad", "esto no es un sdp", 30, "gemini")

            override fun closeLiveSession(sessionId: String) = Unit
        }
        val running = start(appContext(), baseConfig(), signaling)
        assertTrue(running.done.await(8, TimeUnit.SECONDS))
        val result = running.result()!!
        assertFalse(result.ok)
        assertTrue(result.error!!, result.error!!.contains("setRemoteDescription"))
        assertEquals("live_bad", result.sessionId)
        assertTrue(running.states.contains(LiveSessionStateMachine.State.FAILED))
    }

    @Test(timeout = 30_000)
    fun `missing ICE connection ends with a timeout error`() {
        val core = FakeCorePeer(maxSeconds = 60)
        val running = start(
            appContext(),
            baseConfig(connectTimeoutMs = 400, iceGatherTimeoutMs = 2_000),
            core,
        )
        assertTrue(running.done.await(8, TimeUnit.SECONDS))
        val result = running.result()!!
        assertFalse(result.ok)
        val expected = appContext().getString(R.string.session_error_peer_connect_timeout)
        assertTrue(result.error!!, result.error!!.contains(expected))
        assertTrue(running.states.contains(LiveSessionStateMachine.State.FAILED))
        assertTrue(awaitInt(core.closeCalls, 1, 3_000))
    }

    @Test(timeout = 30_000)
    fun `pending close for another id does not abort and session id is observable`() {
        val allowAnswer = CountDownLatch(1)
        val exchangeEntered = CountDownLatch(1)
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
                exchangeEntered.countDown()
                assertTrue(allowAnswer.await(8, TimeUnit.SECONDS))
                return OfferExchangeResult("live_x", answerTo(offerSdp), 60, "gemini")
            }
        }
        val running = start(appContext(), baseConfig(connectTimeoutMs = 30_000), signaling)
        try {
            assertTrue(exchangeEntered.await(12, TimeUnit.SECONDS))
            assertNull(running.session.sessionId())
            running.session.notePendingClose("otro")
            assertNull(running.session.sessionId())
            allowAnswer.countDown()
            assertTrue(awaitSessionId(running.session, "live_x", 8_000))
            assertTrue(
                "la sesion no llego a CONNECTING tras la respuesta: ${running.result()}",
                running.awaitState(LiveSessionStateMachine.State.CONNECTING, 8_000),
            )
            assertEquals("un id ajeno cerro la sesion", 1L, running.done.count)
            assertFalse(running.states.contains(LiveSessionStateMachine.State.FAILED))
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertEquals("live_x", result.sessionId)
            assertEquals("live_x", result.report.optString("session_id"))
            assertEquals("screen", result.report.optString("close_reason"))
        } finally {
            allowAnswer.countDown()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `stub session uses oai channel accepts invalid messages and reports summary`() {
        val remoteChannel = AtomicReference<DataChannel?>()
        val channelOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = null,
            usesCoreCap = false,
            onClientChannelOpen = { dc ->
                remoteChannel.set(dc)
                channelOpen.countDown()
            },
            onComplete = { JSONObject().put("ok", true).put("frames", 3) },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "gemini", liveDurationMs = 30_000, sessionOrigin = SessionOrigin.SCREEN),
            core,
        )
        try {
            assertTrue(channelOpen.await(15, TimeUnit.SECONDS))
            assertTrue(running.awaitState(LiveSessionStateMachine.State.LIVE, 8_000))
            val remote = remoteChannel.get()!!
            assertTrue(sendClientEventually(core, remote, "no es json"))
            assertTrue(sendClientEventually(core, remote, """{"foo":"bar"}"""))
            assertTrue(
                sendClientEventually(
                    core,
                    remote,
                    """{"event_type":"output.audio.start","stream_id":"a"}""",
                ),
            )
            assertTrue(
                sendClientEventually(
                    core,
                    remote,
                    """{"event_type":"output.audio.stop","stream_id":"a"}""",
                ),
            )
            assertTrue(
                sendClientEventually(core, remote, """{"event_type":"interaction.requires_reconnection"}"""),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertTrue(result.report.optBoolean("requires_reconnection"))
            val summary = result.report.optJSONObject("stub")
            assertNotNull("falta resumen de completeSession", summary)
            assertTrue(summary!!.optBoolean("ok"))
            assertEquals(3, summary.optInt("frames"))
            val events = result.report.optJSONObject("events_by_type")!!
            assertEquals(1, events.optInt("output.audio.start"))
            assertEquals(1, events.optInt("output.audio.stop"))
            assertEquals("oai-events", result.report.optString("data_channel"))
            assertEquals(0, core.closeCalls.get())
            assertEquals(0, core.renewCalls.get())
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `stub completeSession failure is reported without failing the session`() {
        val remoteChannel = AtomicReference<DataChannel?>()
        val channelOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = null,
            usesCoreCap = false,
            onClientChannelOpen = { dc ->
                remoteChannel.set(dc)
                channelOpen.countDown()
            },
            onComplete = { throw IllegalStateException("complete fallo") },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "gemini", liveDurationMs = null, sessionOrigin = SessionOrigin.SCREEN),
            core,
        )
        try {
            assertTrue(channelOpen.await(15, TimeUnit.SECONDS))
            assertTrue(running.awaitState(LiveSessionStateMachine.State.LIVE, 8_000))
            assertTrue(
                sendClientEventually(
                    core,
                    remoteChannel.get()!!,
                    """{"event_type":"interaction.completed"}""",
                ),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            val summary = result.report.optJSONObject("stub")
            assertNotNull(summary)
            assertTrue(summary!!.optString("error").contains("complete fallo"))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `stub completeSession failure without message reports generic error`() {
        val remoteChannel = AtomicReference<DataChannel?>()
        val channelOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = null,
            usesCoreCap = false,
            onClientChannelOpen = { dc ->
                remoteChannel.set(dc)
                channelOpen.countDown()
            },
            onComplete = { throw RuntimeException() },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "gemini", liveDurationMs = null, sessionOrigin = SessionOrigin.SCREEN),
            core,
        )
        try {
            assertTrue(channelOpen.await(15, TimeUnit.SECONDS))
            assertTrue(running.awaitState(LiveSessionStateMachine.State.LIVE, 8_000))
            assertTrue(
                sendClientEventually(
                    core,
                    remoteChannel.get()!!,
                    """{"event_type":"interaction.completed"}""",
                ),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            val summary = result.report.optJSONObject("stub")
            assertNotNull(summary)
            assertEquals("error", summary!!.optString("error"))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `openai screen session ignores server channel and handles client events`() {
        val remoteChannel = AtomicReference<DataChannel?>()
        val channelOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            provider = "openai",
            maxSeconds = 30,
            connectPeer = true,
            serverChannelLabel = "events",
            onClientChannelOpen = { dc ->
                remoteChannel.set(dc)
                channelOpen.countDown()
            },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "openai", sessionOrigin = SessionOrigin.SCREEN, enableAec = false),
            core,
        )
        try {
            assertTrue(channelOpen.await(15, TimeUnit.SECONDS))
            assertTrue(running.awaitState(LiveSessionStateMachine.State.LIVE, 8_000))
            assertTrue(
                "el canal del servidor no se cerro para openai",
                core.ignoredChannelClosed.await(8, TimeUnit.SECONDS),
            )
            assertEquals(DataChannel.State.CLOSED, core.ignoredState())
            val remote = remoteChannel.get()!!
            assertTrue(
                sendClientEventually(
                    core,
                    remote,
                    """{"event_type":"output.audio.start","stream_id":"x"}""",
                ),
            )
            assertTrue(
                sendClientEventually(
                    core,
                    remote,
                    """{"event_type":"output.audio.stop","stream_id":"x"}""",
                ),
            )
            assertTrue(
                sendClientEventually(
                    core,
                    remote,
                    """{"event_type":"function_call","call_id":"c1","name":"luz","arguments":{"area":"living"}}""",
                ),
            )
            assertTrue(
                sendClientEventually(core, remote, """{"event_type":"interaction.requires_reconnection"}"""),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertEquals("reconnection", result.report.optString("close_reason"))
            assertEquals("oai-events", result.report.optString("data_channel"))
            assertFalse(result.report.getBoolean("server_data_channel_opened"))
            assertEquals(0, core.toolCalls.get())
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `screen gemini session handles audio transcripts tools invalid and reconnection`() {
        val serverOpen = CountDownLatch(1)
        val hooked = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "gemini", sessionOrigin = SessionOrigin.SCREEN),
            hooked,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(hooked, """{"event_type":"interaction.connected"}"""),
            )
            assertTrue(sendServerEventually(hooked, "no es json"))
            assertTrue(sendServerEventually(hooked, """{"foo":"bar"}"""))
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"output.transcript.start","source":"assistant","transcript_id":"t"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"output.transcript.delta","source":"assistant","transcript_id":"t","text":"hola"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"output.audio.start","stream_id":"s"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"output.audio.stop","stream_id":"s"}""",
                ),
            )
            assertTrue(sendServerEventually(hooked, """{"event_type":"function_call"}"""))
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"function_call","call_id":"x","name":"luz","arguments":"no-json"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"function_call","call_id":"n0","name":"no_es_para_mi","arguments":{}}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"function_call","call_id":"y","name":"luz","arguments":{"area":"living"}}""",
                ),
            )
            assertTrue(
                "la herramienta no llego a Core: ${hooked.serverMessages}",
                awaitInt(hooked.toolCalls, 1, 8_000),
            )
            assertTrue(
                "no se respondio la herramienta: ${hooked.serverMessages}",
                hooked.awaitText(hooked.serverMessages, "\"call_id\":\"y\"", 8_000),
            )
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"interaction.requires_reconnection"}""",
                ),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertTrue(result.report.optBoolean("requires_reconnection"))
            assertEquals("reconnection", result.report.optString("close_reason"))
            val events = result.report.optJSONObject("events_by_type")!!
            assertEquals(1, events.optInt("output.audio.start"))
            assertEquals(1, events.optInt("output.audio.stop"))
        } finally {
            hooked.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `status update failed reports its error code`() {
        val serverOpen = CountDownLatch(1)
        val hooked = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "gemini", sessionOrigin = SessionOrigin.SCREEN),
            hooked,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(
                    hooked,
                    """{"event_type":"interaction.status_update","status":"failed"}""",
                ),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertFalse(result.ok)
            assertEquals("failed", result.error)
            assertEquals("failed", result.report.optString("error"))
            assertFalse(result.report.optBoolean("ok"))
        } finally {
            hooked.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `error event without code closes as generic error`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "gemini", sessionOrigin = SessionOrigin.SCREEN),
            core,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(sendServerEventually(core, """{"event_type":"error","error":{}}"""))
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertFalse(result.ok)
            assertEquals("error", result.error)
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `two error events keep the first error code`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "gemini", sessionOrigin = SessionOrigin.SCREEN),
            core,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"error","error":{"code":"primero"}}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"error","error":{"code":"segundo"}}""",
                ),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertFalse(result.ok)
            assertEquals("primero", result.error)
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `keyword trial handles user transcript audio start stop and relay`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(
                liveProvider = "gemini",
                sessionOrigin = SessionOrigin.WAKE_WORD,
                trialMs = 4_000,
                trialHardCapMs = 6_000,
            ),
            core,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(sendServerEventually(core, """{"event_type":"interaction.connected"}"""))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.transcript.start","source":"user","transcript_id":"t1"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.transcript.delta","source":"user","transcript_id":"t1","text":"oye Jarvis "}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.transcript.delta","source":"user","transcript_id":"t1","text":""}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.transcript.delta","source":"user","transcript_id":"t1"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.transcript.stop","source":"user","transcript_id":"t1"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.transcript.delta","source":"assistant","transcript_id":"t2","text":"hola"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.audio.start","stream_id":"a1"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.audio.stop","stream_id":"a1"}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"c1","name":"luz","arguments":{"area":"living"}}""",
                ),
            )
            assertTrue(
                "la herramienta no llego a Core: ${core.serverMessages}",
                awaitInt(core.toolCalls, 1, 8_000),
            )
            assertTrue(
                "no se respondio la herramienta: ${core.serverMessages}",
                core.awaitText(core.serverMessages, "\"call_id\":\"c1\"", 8_000),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"g1","name":"terminar_conversacion","arguments":{}}""",
                ),
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"g2","name":"terminar_conversacion","arguments":{}}""",
                ),
            )
            assertTrue(
                "no se respondio la despedida: ${core.serverMessages}",
                core.awaitText(core.serverMessages, "\"call_id\":\"g1\"", 8_000),
            )
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            assertFalse(
                "la despedida repetida se respondio: ${core.serverMessages}",
                core.serverMessages.any { it.contains("\"call_id\":\"g2\"") },
            )
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertTrue(result.report.optInt("trial_audio_opened_by_call", 0) >= 1)
            val events = result.report.optJSONObject("events_by_type")!!
            assertEquals(1, events.optInt("output.audio.start"))
            assertEquals(1, events.optInt("output.audio.stop"))
            assertTrue(result.report.optInt("function_result_sent", 0) >= 1)
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `keyword trial doubt opens provisionally then discards muted audio`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(
                liveProvider = "gemini",
                sessionOrigin = SessionOrigin.WAKE_WORD,
                trialMs = 3_000,
                trialHardCapMs = 5_000,
            ),
            core,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(sendServerEventually(core, """{"event_type":"interaction.connected"}"""))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"output.audio.start","stream_id":"d1"}""",
                ),
            )
            // No hay señal observable hasta el reporte: se espera el plazo fijo
            // de duda de la compuerta con margen para el vigilante de 250 ms.
            Thread.sleep(TrialAudioGate.DOUBT_MUTE_MS + 800)
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"n1","name":"no_es_para_mi","arguments":{}}""",
                ),
            )
            // Evento terminal en el mismo canal: por orden, no_es_para_mi ya se proceso.
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"interaction.requires_reconnection"}""",
                ),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertEquals("reconnection", result.report.optString("close_reason"))
            assertTrue(result.report.optInt("trial_audio_opened_by_doubt", 0) >= 1)
            assertTrue(result.report.optInt("trial_audio_discarded", 0) >= 1)
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `closing the client channel while the server channel is open keeps the session`() {
        val remoteClient = AtomicReference<DataChannel?>()
        val clientOpen = CountDownLatch(1)
        val serverOpen = CountDownLatch(1)
        val localClient = AtomicReference<DataChannel?>()
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
            onClientChannelOpen = { dc ->
                remoteClient.set(dc)
                clientOpen.countDown()
            },
        )
        val config = baseConfig(
            liveProvider = "gemini",
            onDataChannel = { dc -> localClient.set(dc) },
        )
        val running = start(appContext(), config, core)
        try {
            assertTrue(clientOpen.await(15, TimeUnit.SECONDS))
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"s0","name":"luz","arguments":{"area":"living"}}""",
                ),
            )
            assertTrue(
                "el canal del servidor no quedo adjunto: ${core.serverMessages}",
                awaitInt(core.toolCalls, 1, 8_000),
            )
            assertTrue(core.awaitText(core.serverMessages, "\"call_id\":\"s0\"", 8_000))
            remoteClient.get()!!.close()
            assertTrue(
                "la app no vio CLOSED en su canal cliente",
                waitUntil(8_000) {
                    runCatching { localClient.get()?.state() }.getOrNull() == DataChannel.State.CLOSED
                },
            )
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"s1","name":"luz","arguments":{"area":"living"}}""",
                ),
            )
            assertTrue(
                "la sesion dejo de procesar eventos tras cerrar el canal cliente: ${core.serverMessages}",
                awaitInt(core.toolCalls, 2, 8_000),
            )
            assertTrue(
                core.awaitText(core.serverMessages, "\"call_id\":\"s1\"", 8_000),
            )
            assertEquals("la sesion se cerro al cerrar solo el canal del cliente", 1L, running.done.count)
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertEquals("el cierre vino del canal cliente", "screen", result.report.optString("close_reason"))
            assertFalse(result.report.has("truncated"))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `duplicate server channel is closed and the session survives`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(appContext(), baseConfig(liveProvider = "gemini"), core)
        var duplicate: DataChannel? = null
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"dup0","name":"luz","arguments":{}}""",
                ),
            )
            assertTrue(awaitInt(core.toolCalls, 1, 8_000))
            assertTrue(core.awaitText(core.serverMessages, "\"call_id\":\"dup0\"", 8_000))
            duplicate = core.openServerChannel("events")
            assertNotNull(duplicate)
            val closed = CountDownLatch(1)
            val channel = duplicate!!
            channel.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() {
                    if (runCatching { channel.state() }.getOrNull() == DataChannel.State.CLOSED) {
                        closed.countDown()
                    }
                }
                override fun onMessage(buffer: DataChannel.Buffer) = Unit
            })
            assertTrue("el canal duplicado no se cerro", closed.await(8, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"dup1","name":"luz","arguments":{}}""",
                ),
            )
            assertTrue(
                "la sesion se cerro por el duplicado: ${core.serverMessages}",
                awaitInt(core.toolCalls, 2, 8_000),
            )
            assertTrue(core.awaitText(core.serverMessages, "\"call_id\":\"dup1\"", 8_000))
            assertEquals("la sesion se cerro por el duplicado", 1L, running.done.count)
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertEquals("screen", result.report.optString("close_reason"))
        } finally {
            runCatching { duplicate?.unregisterObserver() }
            runCatching { duplicate?.dispose() }
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `invalid sample rate fails before creating platform resources and cleans up`() {
        val core = FakeCorePeer(maxSeconds = 30)
        val running = start(
            appContext(),
            baseConfig(sampleRate = 0),
            core,
        )
        assertTrue(running.done.await(8, TimeUnit.SECONDS))
        val result = running.result()!!
        assertFalse(result.ok)
        assertTrue(result.error!!, result.error!!.contains("sampleRate"))
        assertTrue(running.states.contains(LiveSessionStateMachine.State.FAILED))
        assertFalse(result.detectorStopped)
        assertEquals("other", result.report.optString("close_reason"))
    }

    @Test(timeout = 30_000)
    fun `send only fake answer without live peer is released and times out`() {
        val core = FakeCorePeer(
            maxSeconds = 60,
            connectPeer = false,
            answerAudioSendOnly = true,
        )
        val running = start(
            appContext(),
            baseConfig(connectTimeoutMs = 400, iceGatherTimeoutMs = 2_000),
            core,
        )
        assertTrue(running.done.await(8, TimeUnit.SECONDS))
        val result = running.result()!!
        assertFalse(result.ok)
        val expected = appContext().getString(R.string.session_error_peer_connect_timeout)
        assertTrue(result.error!!, result.error!!.contains(expected))
        assertFalse(wakeLockHeld("webrtc:session"))
    }

    @Test(timeout = 30_000)
    fun `late server channel is adopted after connecting through the client channel`() {
        val remoteClient = AtomicReference<DataChannel?>()
        val clientOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = null,
            maxSeconds = 30,
            onClientChannelOpen = { dc ->
                remoteClient.set(dc)
                clientOpen.countDown()
            },
        )
        val running = start(appContext(), baseConfig(liveProvider = "gemini"), core)
        var late: DataChannel? = null
        try {
            assertTrue(clientOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendClientEventually(
                    core,
                    remoteClient.get()!!,
                    """{"event_type":"function_call","call_id":"late0","name":"luz","arguments":{}}""",
                ),
            )
            assertTrue(awaitInt(core.toolCalls, 1, 8_000))
            assertTrue(core.awaitText(core.clientMessages, "\"call_id\":\"late0\"", 8_000))
            late = core.openServerChannel("events")
            assertNotNull(late)
            val lateMessages = CopyOnWriteArrayList<String>()
            late!!.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) = Unit
                override fun onStateChange() = Unit
                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    lateMessages.add(String(bytes, StandardCharsets.UTF_8))
                }
            })
            assertTrue(
                sendChannelEventually(
                    late!!,
                    """{"event_type":"function_call","call_id":"late1","name":"luz","arguments":{}}""",
                ),
            )
            assertTrue(
                "el canal tardio no se adopto: ${lateMessages}",
                awaitInt(core.toolCalls, 2, 8_000),
            )
            assertTrue(core.awaitText(lateMessages, "\"call_id\":\"late1\"", 8_000))
            assertEquals("la sesion no debe cerrarse al adoptar el canal", 1L, running.done.count)
            assertTrue(
                sendChannelEventually(late!!, """{"event_type":"interaction.completed"}"""),
            )
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertTrue(result.report.getBoolean("server_data_channel_opened"))
        } finally {
            runCatching { late?.dispose() }
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `closing the server channel ends the session normally`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(appContext(), baseConfig(liveProvider = "gemini"), core)
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"close0","name":"luz","arguments":{}}""",
                ),
            )
            assertTrue(awaitInt(core.toolCalls, 1, 8_000))
            core.closeServerChannel()
            assertTrue("la sesion no termino al cerrar el canal del servidor", running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertEquals("other", result.report.optString("close_reason"))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `terminal interaction completed closes cleanly without error`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(appContext(), baseConfig(liveProvider = "gemini"), core)
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(sendServerEventually(core, """{"event_type":"interaction.completed"}"""))
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertNull(result.error)
            assertEquals("other", result.report.optString("close_reason"))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `renewable connected session extends and refreshes a missing wake lock`() {
        val real = appContext()
        val powerRequests = AtomicInteger()
        val context = object : ContextWrapper(real) {
            override fun getSystemService(name: String): Any? {
                if (name == Context.POWER_SERVICE) {
                    powerRequests.incrementAndGet()
                    throw SecurityException("sin wakelock")
                }
                return super.getSystemService(name)
            }
        }
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 2,
            renewable = true,
            renewOutcome = { RenewOutcome.Extended(20) },
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            context,
            baseConfig(liveProvider = "gemini", sessionOrigin = SessionOrigin.SCREEN),
            core,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue("Core no recibio la renovacion", awaitInt(core.renewCalls, 1, 8_000))
            assertTrue(
                "renovar no refresco el wakelock: ${powerRequests.get()} pedidos",
                awaitInt(powerRequests, 2, 8_000),
            )
            assertEquals(1L, running.done.count)
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertTrue(result.report.getBoolean("renewable"))
            assertTrue(result.report.optInt("renewal_count", 0) >= 1)
            assertTrue(result.report.optInt("max_seconds", 0) >= 20)
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `remote peer disappearing mid session terminates before twelve seconds`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(appContext(), baseConfig(liveProvider = "gemini"), core)
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"gone0","name":"luz","arguments":{}}""",
                ),
            )
            assertTrue(awaitInt(core.toolCalls, 1, 8_000))
            val startedNs = System.nanoTime()
            core.close()
            assertTrue("la sesion no termino al desaparecer el par", running.done.await(12, TimeUnit.SECONDS))
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
            assertTrue("tardo ${elapsedMs}ms en terminar", elapsedMs < 12_000)
            val result = running.result()
            assertNotNull(result)
            assertTrue(result!!.report.has("close_reason"))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `function call before a session id reports a tool error locally`() {
        val remoteChannel = AtomicReference<DataChannel?>()
        val channelOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = null,
            usesCoreCap = true,
            maxSeconds = 30,
            sessionId = "",
            onClientChannelOpen = { dc ->
                remoteChannel.set(dc)
                channelOpen.countDown()
            },
        )
        val running = start(appContext(), baseConfig(liveProvider = "gemini"), core)
        try {
            assertTrue(channelOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendClientEventually(
                    core,
                    remoteChannel.get()!!,
                    """{"event_type":"function_call","call_id":"z1","name":"luz","arguments":{"a":1}}""",
                ),
            )
            assertTrue(
                "no se respondio la herramienta: ${core.serverMessages} ${core.clientMessages}",
                awaitAnyText(listOf(core.clientMessages, core.serverMessages), "\"call_id\":\"z1\"", 8_000),
            )
            assertTrue(
                "la herramienta no debio ir a Core: ${core.toolCalls.get()}",
                core.toolCalls.get() == 0,
            )
            val reply = (core.clientMessages + core.serverMessages)
                .first { it.contains("\"call_id\":\"z1\"") }
            assertTrue(reply, reply.contains("\"is_error\":true"))
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            assertTrue(running.result()!!.ok)
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `remote audio send-only answer delivers RTP packets to the session`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            answerAudioSendOnly = true,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(appContext(), baseConfig(liveProvider = "gemini"), core)
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            // Sin senal en vivo del contador RTP: se da tiempo a que fluya el
            // audio falso antes de cerrar y leer el reporte.
            Thread.sleep(1_000)
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertTrue(
                "no llegaron paquetes RTP de la pista remota: ${result.report}",
                result.report.optInt("rtp_audio_packets_received", 0) > 0,
            )
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `ring source failure fails the session and stops it`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(liveProvider = "gemini", sessionOrigin = SessionOrigin.SCREEN),
            core,
            FailingRingSource(),
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(sendServerEventually(core, """{"event_type":"interaction.connected"}"""))
            assertTrue(running.done.await(15, TimeUnit.SECONDS))
            val result = running.result()!!
            assertFalse(result.ok)
            val expected = appContext().getString(R.string.session_error_ring_residual)
            assertTrue(result.error!!, result.error!!.contains(expected))
            assertTrue(running.states.contains(LiveSessionStateMachine.State.FAILED))
        } finally {
            core.close()
            running.stop()
        }
    }

    private class FailingRingSource : HandoverFeeder.RingFrameSource {
        override val capacityBytes: Int = 4_800
        override val referencePcm: ByteArray = ByteArray(0)
        override val noiseFloorPcm: ByteArray = ByteArray(0)

        override fun bufferedBytes(): Int = 320
        override fun overrunBytes(): Long = 0L
        override fun dropOldest(bytes: Int): Int = bytes
        override fun poll(dest: ByteArray): Boolean = false
        override fun pollUpTo(dest: ByteArray, maxBytes: Int): Int = 0
    }

    @Test(timeout = 30_000)
    fun `pending close for the active session id closes it`() {
        val core = FakeCorePeer(maxSeconds = 30, sessionId = "live_budget")
        val running = start(appContext(), baseConfig(), core)
        try {
            assertTrue(awaitSessionId(running.session, "live_budget", 8_000))
            running.session.notePendingClose("otro")
            running.session.notePendingClose("live_budget")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertTrue(result.report.has("ended"))
            assertEquals("el id no se clasifica", "other", result.report.optString("close_reason"))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `session without onStatus uses the default callback`() {
        val states = CopyOnWriteArrayList<LiveSessionStateMachine.State>()
        val machine = LiveSessionStateMachine { states.add(it.to) }
        val session = LiveWebRtcSession(
            context = appContext(),
            config = baseConfig(),
            frameSource = PcmRingFrameSource.fromOldest(PcmRingBuffer(3_200)),
            signalingClient = FakeCorePeer(maxSeconds = 30),
            stateMachine = machine,
            onStopDetector = {},
        )
        assertTrue(machine.tryBeginTrigger("test"))
        session.close("cierre manual")
        val result = session.run()
        assertTrue(result.ok)
        assertNull(result.error)
        assertTrue(result.report.optString("ended").contains("cerrada"))
    }

    @Test(timeout = 30_000)
    fun `throwing state transition callback is contained during close and reset`() {
        val states = CopyOnWriteArrayList<LiveSessionStateMachine.State>()
        val thrown = AtomicReference<Throwable?>()
        val machine = LiveSessionStateMachine { transition ->
            states.add(transition.to)
            if (transition.to == LiveSessionStateMachine.State.CLOSING ||
                transition.to == LiveSessionStateMachine.State.IDLE
            ) {
                throw IllegalStateException("transicion ${transition.to}")
            }
        }
        val session = LiveWebRtcSession(
            context = appContext(),
            config = baseConfig(),
            frameSource = PcmRingFrameSource.fromOldest(PcmRingBuffer(3_200)),
            signalingClient = FakeCorePeer(maxSeconds = 30),
            stateMachine = machine,
            onStopDetector = {},
            onStatus = {},
        )
        assertTrue(machine.tryBeginTrigger("test"))
        session.close("cierre manual")
        val done = CountDownLatch(1)
        val thread = Thread({
            try {
                session.run()
            } catch (t: Throwable) {
                thrown.set(t)
            } finally {
                done.countDown()
            }
        }, "extra-session-test")
        thread.start()
        assertTrue(done.await(8, TimeUnit.SECONDS))
        assertEquals(LiveSessionStateMachine.State.IDLE, machine.state)
        assertTrue("se esperaba la excepcion de onTransition: ${thrown.get()}", thrown.get() is IllegalStateException)
    }

    @Test(timeout = 30_000)
    fun `onStatus throwing while reporting an error still releases local resources`() {
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        val machine = LiveSessionStateMachine {}
        val session = LiveWebRtcSession(
            context = appContext(),
            config = baseConfig(
                sampleRate = 0,
                onLocalResourcesReleased = { released.set(true) },
            ),
            frameSource = PcmRingFrameSource.fromOldest(PcmRingBuffer(3_200)),
            signalingClient = FakeCorePeer(maxSeconds = 30),
            stateMachine = machine,
            onStopDetector = {},
            onStatus = { msg ->
                if (msg.startsWith("Error WebRTC")) throw IllegalStateException("status fallo")
            },
        )
        assertTrue(machine.tryBeginTrigger("test"))
        val thrown = runCatching { session.run() }.exceptionOrNull()
        assertTrue(
            "se esperaba la excepcion de onStatus: $thrown",
            thrown is IllegalStateException && thrown.message == "status fallo",
        )
        assertTrue("no corrio la limpieza local", released.get())
    }

    @Test(timeout = 30_000)
    fun `transition retained until an error event closes before the connected check`() {
        var verified: LiveWebRtcSession.SessionResult? = null
        for (attempt in 1..12) {
            val states = CopyOnWriteArrayList<LiveSessionStateMachine.State>()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val audioWon = AtomicBoolean(false)
            val machine = LiveSessionStateMachine { transition ->
                states.add(transition.to)
                if (transition.to == LiveSessionStateMachine.State.DRAINING_RING) {
                    if (Thread.currentThread().name == "extra-session-test") {
                        entered.countDown()
                        release.await(8, TimeUnit.SECONDS)
                    } else {
                        audioWon.set(true)
                    }
                }
            }
            val serverOpen = CountDownLatch(1)
            val core = FakeCorePeer(
                connectPeer = true,
                serverChannelLabel = "events",
                maxSeconds = 30,
                onServerChannelOpen = { serverOpen.countDown() },
            )
            val running = startWithMachine(
                machine,
                states,
                appContext(),
                baseConfig(liveProvider = "gemini"),
                core,
            )
            try {
                val reached = waitUntil(5_000) { entered.count > 0L || audioWon.get() }
                if (reached && !audioWon.get() && entered.count > 0L &&
                    serverOpen.await(15, TimeUnit.SECONDS)
                ) {
                    assertTrue(
                        sendServerEventually(
                            core,
                            """{"event_type":"error","error":{"code":"boom"}}""",
                        ),
                    )
                    assertTrue(running.awaitState(LiveSessionStateMachine.State.CLOSING, 8_000))
                    release.countDown()
                    assertTrue(running.done.await(8, TimeUnit.SECONDS))
                    val result = running.result()!!
                    assertFalse(result.ok)
                    assertEquals("boom", result.error)
                    assertTrue(
                        "reporte=${result.report}",
                        result.report.optString("ended").contains("cerrada"),
                    )
                    verified = result
                }
            } finally {
                release.countDown()
                core.close()
                running.stop()
            }
            if (verified != null) break
        }
        assertNotNull("no se pudo retener la transicion del hilo de la sesion", verified)
    }

    @Test(timeout = 30_000)
    fun `failing local release and Core close do not break a completed session`() {
        val closeAttempted = CountDownLatch(1)
        val core = FakeCorePeer(connectPeer = true, serverChannelLabel = "events", maxSeconds = 30)
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult =
                core.exchangeOffer(offerSdp, metadata)

            override fun closeLiveSession(sessionId: String) {
                closeAttempted.countDown()
                throw IllegalStateException("close fallo")
            }
        }
        val running = start(
            appContext(),
            baseConfig(
                liveProvider = "gemini",
                onLocalResourcesReleased = { throw IllegalStateException("release fallo") },
            ),
            signaling,
        )
        try {
            assertTrue(core.clientChannelOpen.await(15, TimeUnit.SECONDS))
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertEquals("screen", result.report.optString("close_reason"))
            assertTrue("no se intento cerrar Core", closeAttempted.await(3, TimeUnit.SECONDS))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `tool result after close is not counted as sent`() {
        val serverOpen = CountDownLatch(1)
        val submitEntered = CountDownLatch(1)
        val allowSubmit = CountDownLatch(1)
        val released = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 30,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult =
                core.exchangeOffer(offerSdp, metadata)

            override fun closeLiveSession(sessionId: String) = core.closeLiveSession(sessionId)

            override fun submitTool(
                sessionId: String,
                callId: String,
                name: String,
                argumentsJson: String,
                userSpoke: Boolean?,
            ): LiveToolOutcome {
                submitEntered.countDown()
                while (true) {
                    try {
                        if (allowSubmit.await(8, TimeUnit.SECONDS)) break
                    } catch (_: InterruptedException) {
                    }
                }
                return LiveToolOutcome(isError = false, result = "ok", httpStatus = 200)
            }
        }
        val running = start(
            appContext(),
            baseConfig(
                liveProvider = "gemini",
                onLocalResourcesReleased = {
                    allowSubmit.countDown()
                    waitUntil(5_000) {
                        Thread.getAllStackTraces().keys.none {
                            it.name == "gemini-tool" && it.isAlive
                        }
                    }
                    released.countDown()
                },
            ),
            signaling,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue(
                sendServerEventually(
                    core,
                    """{"event_type":"function_call","call_id":"t1","name":"luz","arguments":{}}""",
                ),
            )
            assertTrue(submitEntered.await(8, TimeUnit.SECONDS))
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            assertTrue(released.await(1, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertEquals(0, result.report.optInt("function_result_sent", 0))
        } finally {
            allowSubmit.countDown()
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 30_000)
    fun `close during ice gathering ends cleanly without exchange`() {
        val exchangeCalls = AtomicInteger()
        val dcCreated = CountDownLatch(1)
        val signaling = object : SdpSignalingClient {
            override val usesCoreCap: Boolean = true
            override fun exchangeOffer(offerSdp: String, metadata: OfferMetadata): OfferExchangeResult {
                exchangeCalls.incrementAndGet()
                return OfferExchangeResult("x", answerTo(offerSdp), 30, "gemini")
            }

            override fun closeLiveSession(sessionId: String) = Unit
        }
        val running = start(
            appContext(),
            baseConfig(
                iceGatherTimeoutMs = 5_000,
                onDataChannel = { dcCreated.countDown() },
            ),
            signaling,
        )
        try {
            assertTrue(dcCreated.await(8, TimeUnit.SECONDS))
            assertTrue(
                "la sesion no entro a recolectar candidatos",
                awaitThreadInFrame("extra-session-test", "awaitGatheredOffer", 5_000),
            )
            running.session.close("cierre manual")
            assertTrue(running.done.await(8, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertNull(result.error)
            assertEquals(0, exchangeCalls.get())
        } finally {
            running.stop()
        }
    }

    private data class SessionHandle(
        val session: LiveWebRtcSession,
        val machine: LiveSessionStateMachine,
    )

    @Test(timeout = 60_000)
    fun `configured idle timeout closes a real connected gemini session`() {
        val serverOpen = CountDownLatch(1)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 60,
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(
                liveProvider = "gemini",
                sessionOrigin = SessionOrigin.SCREEN,
                idleMs = 16_000,
            ),
            core,
        )
        try {
            assertTrue(serverOpen.await(20, TimeUnit.SECONDS))
            assertTrue("la sesion no cerro por silencio", running.done.await(28, TimeUnit.SECONDS))
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertNull(result.error)
            assertEquals("live_fake", result.sessionId)
            assertEquals("idle", result.report.optString("close_reason"))
        } finally {
            core.close()
            running.stop()
        }
    }

    @Test(timeout = 45_000)
    fun `a renewal answering after close does not keep the session alive`() {
        val serverOpen = CountDownLatch(1)
        val renewEntered = CountDownLatch(1)
        val renewRelease = CountDownLatch(1)
        val renewReturned = CountDownLatch(1)
        val renewThread = AtomicReference<Thread?>(null)
        val closed = AtomicBoolean(false)
        val answeredAfterClose = AtomicBoolean(false)
        val core = FakeCorePeer(
            connectPeer = true,
            serverChannelLabel = "events",
            maxSeconds = 20,
            renewable = true,
            renewOutcome = {
                renewThread.set(Thread.currentThread())
                renewEntered.countDown()
                awaitUninterruptibly(renewRelease, 5_000)
                answeredAfterClose.set(closed.get())
                renewReturned.countDown()
                RenewOutcome.Extended(30)
            },
            onServerChannelOpen = { serverOpen.countDown() },
        )
        val running = start(
            appContext(),
            baseConfig(
                liveProvider = "gemini",
                sessionOrigin = SessionOrigin.SCREEN,
            ),
            core,
        )
        try {
            assertTrue(serverOpen.await(15, TimeUnit.SECONDS))
            assertTrue("Core no recibio la renovacion", renewEntered.await(20, TimeUnit.SECONDS))
            running.session.close("cierre manual")
            closed.set(true)
            renewRelease.countDown()
            assertTrue("la respuesta tardia no regreso", renewReturned.await(10, TimeUnit.SECONDS))
            assertTrue("la respuesta de renovacion llego antes del cierre", answeredAfterClose.get())
            assertTrue("la sesion no cerro", running.done.await(10, TimeUnit.SECONDS))
            val reapThread = renewThread.get()
            assertTrue(
                "la renovacion no corrio en live-renew",
                reapThread != null && reapThread.name == "live-renew",
            )
            assertTrue(
                "el hilo live-renew no termino tras el cierre",
                reapThread != null && waitUntil(3_000) { !reapThread.isAlive },
            )
            val result = running.result()!!
            assertTrue(result.error, result.ok)
            assertNull(result.error)
            assertEquals("screen", result.report.optString("close_reason"))
            assertEquals(0, result.report.optInt("renewal_count", 0))
            assertEquals(20, result.report.optInt("max_seconds", 0))
            assertTrue("Core no recibio la renovacion", core.renewCalls.get() >= 1)
            assertTrue(awaitInt(core.closeCalls, 1, 3_000))
            assertFalse("el wakelock quedo retenido", wakeLockHeld("webrtc:session"))
        } finally {
            renewRelease.countDown()
            core.close()
            running.stop()
        }
    }

    private fun awaitUninterruptibly(latch: CountDownLatch, timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var interrupted = false
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) return false
                try {
                    return latch.await(remaining, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private class Running(
        val session: LiveWebRtcSession,
        val machine: LiveSessionStateMachine,
        val states: CopyOnWriteArrayList<LiveSessionStateMachine.State>,
        private val thread: Thread,
        val done: CountDownLatch,
        private val result: AtomicReference<LiveWebRtcSession.SessionResult>,
    ) {
        fun result(): LiveWebRtcSession.SessionResult? = result.get()

        fun awaitState(state: LiveSessionStateMachine.State, timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (System.nanoTime() < deadline) {
                if (machine.state == state || states.contains(state)) return true
                if (done.count == 0L) return machine.state == state || states.contains(state)
                Thread.sleep(20)
            }
            return machine.state == state || states.contains(state)
        }

        fun stop() {
            session.close("fin del test")
            thread.join(10_000)
        }
    }

    private fun appContext(): Context =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private fun buildSession(
        context: Context,
        config: LiveWebRtcSession.Config,
        signaling: SdpSignalingClient,
    ): SessionHandle {
        val states = CopyOnWriteArrayList<LiveSessionStateMachine.State>()
        val machine = LiveSessionStateMachine { states.add(it.to) }
        val session = LiveWebRtcSession(
            context = context,
            config = config,
            frameSource = PcmRingFrameSource.fromOldest(PcmRingBuffer(3_200)),
            signalingClient = signaling,
            stateMachine = machine,
            onStopDetector = {},
            onStatus = {},
        )
        return SessionHandle(session, machine)
    }

    private fun start(
        context: Context,
        config: LiveWebRtcSession.Config,
        signaling: SdpSignalingClient,
        frameSource: HandoverFeeder.RingFrameSource = PcmRingFrameSource.fromOldest(PcmRingBuffer(3_200)),
        onStatus: (String) -> Unit = {},
    ): Running {
        val states = CopyOnWriteArrayList<LiveSessionStateMachine.State>()
        val machine = LiveSessionStateMachine { states.add(it.to) }
        return startWithMachine(machine, states, context, config, signaling, frameSource, onStatus)
    }

    private fun startWithMachine(
        machine: LiveSessionStateMachine,
        states: CopyOnWriteArrayList<LiveSessionStateMachine.State>,
        context: Context,
        config: LiveWebRtcSession.Config,
        signaling: SdpSignalingClient,
        frameSource: HandoverFeeder.RingFrameSource = PcmRingFrameSource.fromOldest(PcmRingBuffer(3_200)),
        onStatus: (String) -> Unit = {},
    ): Running {
        val session = LiveWebRtcSession(
            context = context,
            config = config,
            frameSource = frameSource,
            signalingClient = signaling,
            stateMachine = machine,
            onStopDetector = {},
            onStatus = onStatus,
        )
        val done = CountDownLatch(1)
        val result = AtomicReference<LiveWebRtcSession.SessionResult>()
        val thread = Thread({
            try {
                result.set(session.run())
            } finally {
                done.countDown()
            }
        }, "extra-session-test")
        assertTrue(machine.tryBeginTrigger("test"))
        thread.start()
        return Running(session, machine, states, thread, done, result)
    }

    private fun baseConfig(
        liveProvider: String = "gemini",
        sessionOrigin: SessionOrigin = SessionOrigin.SCREEN,
        includeVideoTransceiver: Boolean = false,
        enableAec: Boolean = true,
        playResponseAudio: Boolean = false,
        liveDurationMs: Int? = null,
        connectTimeoutMs: Long = 8_000,
        iceGatherTimeoutMs: Long = 2_000,
        trialMs: Long = 15_000,
        trialHardCapMs: Long = 25_000,
        idleMs: Long = ConversationIdlePolicy.DEFAULT_IDLE_MS,
        sampleRate: Int = HandoverFeeder.DEFAULT_SAMPLE_RATE,
        onDataChannel: ((DataChannel) -> Unit)? = null,
        onLocalResourcesReleased: (() -> Unit)? = null,
    ) = LiveWebRtcSession.Config(
        sampleRate = sampleRate,
        includeVideoTransceiver = includeVideoTransceiver,
        enableAec = enableAec,
        playResponseAudio = playResponseAudio,
        liveProvider = liveProvider,
        liveDurationMs = liveDurationMs,
        maxRingDelayMs = 100,
        iceGatherTimeoutMs = iceGatherTimeoutMs,
        connectTimeoutMs = connectTimeoutMs,
        sessionOrigin = sessionOrigin,
        trialMs = trialMs,
        trialHardCapMs = trialHardCapMs,
        idleMs = idleMs,
        onDataChannel = onDataChannel,
        onLocalResourcesReleased = onLocalResourcesReleased,
        idioma = IDIOMA_VOZ_ES,
    )

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(20)
        }
        return condition()
    }

    private fun sendServerEventually(
        core: FakeCorePeer,
        payload: String,
        timeoutMs: Long = 5_000,
    ): Boolean = waitUntil(timeoutMs) { core.sendOnServerChannel(payload) }

    private fun sendClientEventually(
        core: FakeCorePeer,
        channel: DataChannel,
        payload: String,
        timeoutMs: Long = 5_000,
    ): Boolean = waitUntil(timeoutMs) { core.sendOnClientChannel(channel, payload) }

    private fun awaitThreadInFrame(threadName: String, frameName: String, timeoutMs: Long): Boolean =
        waitUntil(timeoutMs) {
            Thread.getAllStackTraces().entries.any { (thread, frames) ->
                thread.name == threadName && frames.any {
                    it.className.contains(frameName) || it.methodName.contains(frameName)
                }
            }
        }

    private fun sendChannelEventually(
        channel: DataChannel,
        payload: String,
        timeoutMs: Long = 5_000,
    ): Boolean = waitUntil(timeoutMs) {
        runCatching {
            channel.send(
                DataChannel.Buffer(
                    ByteBuffer.wrap(payload.toByteArray(StandardCharsets.UTF_8)),
                    true,
                ),
            )
        }.getOrDefault(false)
    }

    private fun wakeLockHeld(tag: String): Boolean {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("dumpsys power")
        val text = ParcelFileDescriptor.AutoCloseInputStream(pfd).use {
            it.readBytes().toString(StandardCharsets.UTF_8)
        }
        val section = text.substringAfter("Wake Locks:", "").substringBefore("Suspend Blockers:", "")
        return section.lineSequence().any { it.contains(tag) }
    }

    private fun awaitAnyText(
        lists: List<List<String>>,
        needle: String,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (lists.any { list -> list.any { it.contains(needle) } }) return true
            Thread.sleep(20)
        }
        return lists.any { list -> list.any { it.contains(needle) } }
    }

    private fun awaitInt(
        value: java.util.concurrent.atomic.AtomicInteger,
        target: Int,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (value.get() >= target) return true
            Thread.sleep(20)
        }
        return value.get() >= target
    }

    private fun awaitSessionId(
        session: LiveWebRtcSession,
        expected: String,
        timeoutMs: Long,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (session.sessionId() == expected) return true
            Thread.sleep(20)
        }
        return session.sessionId() == expected
    }

    private fun answerTo(offerSdp: String): String {
        val factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
        try {
            val pc = factory.createPeerConnection(rtcConfig(), emptyObserver())
                ?: error("sin peer de respuesta")
            try {
                setRemote(pc, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
                return createAnswer(pc).description
            } finally {
                runCatching { pc.close() }
                runCatching { pc.dispose() }
            }
        } finally {
            factory.dispose()
        }
    }

    private fun rtcConfig() = PeerConnection.RTCConfiguration(emptyList()).apply {
        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
    }

    private fun setRemote(pc: PeerConnection, sdp: SessionDescription) {
        val latch = CountDownLatch(1)
        val failure = AtomicReference<String?>()
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) = Unit
            override fun onSetSuccess() = latch.countDown()
            override fun onCreateFailure(message: String?) = Unit
            override fun onSetFailure(message: String?) {
                failure.set(message ?: "setRemote")
                latch.countDown()
            }
        }, sdp)
        check(latch.await(5, TimeUnit.SECONDS)) { "timeout setRemote" }
        failure.get()?.let { message -> error(message) }
    }

    private fun createAnswer(pc: PeerConnection): SessionDescription {
        val latch = CountDownLatch(1)
        val sdp = AtomicReference<SessionDescription?>()
        val failure = AtomicReference<String?>()
        pc.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                sdp.set(description)
                latch.countDown()
            }
            override fun onSetSuccess() = Unit
            override fun onCreateFailure(message: String?) = Unit
            override fun onSetFailure(message: String?) {
                failure.set(message ?: "createAnswer")
                latch.countDown()
            }
        }, MediaConstraints())
        check(latch.await(5, TimeUnit.SECONDS)) { "timeout createAnswer" }
        failure.get()?.let { message -> error(message) }
        return requireNotNull(sdp.get())
    }

    private fun emptyObserver() = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidate(candidate: IceCandidate?) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
    }
}
