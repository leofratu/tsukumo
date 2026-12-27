package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.webrtc.DataChannel
import org.webrtc.PeerConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Con el cierre decidido ninguna herramienta nueva llega a Core. Cada caso
 * retiene a propósito un lado de la carrera entre cerrar y recibir la llamada.
 */
class LiveClosingToolCallTest {
    private val harness = LiveWebRtcSessionJvmTest()

    /** Retiene la limpieza para que el relay y el canal sigan vivos. */
    private val cleanup = CountDownLatch(1)
    private val signaling = LiveWebRtcSessionJvmTest.FakeSignaling(
        usesCore = true,
        complete = { _, _ ->
            cleanup.await(5, TimeUnit.SECONDS)
            null
        },
    )
    private val rig = harness.Rig(
        config = harness.baseConfig().copy(liveDurationMs = null),
        signaling = signaling,
    )

    @Test(timeout = 12_000)
    fun `llamada recibida antes del cierre pero atendida despues no va a Core`() = session {
        val received = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val delivery = thread {
            // Detiene la entrega después de decodificar y antes de decidir.
            Mockito.mockStatic(android.util.Log::class.java) { call ->
                if ((call.arguments.getOrNull(1) as? String)?.endsWith("type=function_call") == true) {
                    received.countDown()
                    resume.await(5, TimeUnit.SECONDS)
                }
                0
            }.use { call("c1") }
        }
        assertTrue(received.await(3, TimeUnit.SECONDS))
        rig.session!!.close("cierre manual")
        resume.countDown()
        delivery.join(3_000)

        assertRejected("c1")
    }

    @Test(timeout = 12_000)
    fun `con el cierre a medias la llamada no va a Core`() {
        val closing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        // `close()` pasa a CLOSING al terminar el audio, antes de dar la sesión por terminada.
        rig.onTransition = {
            if (it.to == LiveSessionStateMachine.State.CLOSING && Thread.currentThread().name == "closer") {
                closing.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
        }
        session {
            val closer = thread(name = "closer") { rig.session!!.close("cierre manual") }
            assertTrue(closing.await(3, TimeUnit.SECONDS))

            call("c1")

            assertRejected("c1")
            resume.countDown()
            closer.join(3_000)
        }
    }

    @Test(timeout = 12_000)
    fun `la llamada rechazada durante el cierre y repetida se contesta una sola vez`() = session {
        rig.session!!.close("cierre manual")

        call("c1")
        call("c1")

        assertRejected("c1")
        awaitLaterCall()
        assertEquals(results("c1").toString(), 1, results("c1").size)
    }

    @Test(timeout = 12_000)
    fun `la llamada aceptada antes del cierre termina y queda registrada`() {
        val inCore = CountDownLatch(1)
        val answer = CountDownLatch(1)
        signaling.tool = {
            inCore.countDown()
            answer.await(5, TimeUnit.SECONDS)
            LiveToolOutcome(isError = false, result = "listo", httpStatus = 200)
        }
        session {
            call("c1")
            assertTrue(inCore.await(3, TimeUnit.SECONDS))
            rig.session!!.close("cierre manual")
            // Repetida durante el cierre: no puede contestar error por la que sigue en Core.
            call("c1")
            answer.countDown()
            waitUntil { results("c1").isNotEmpty() }
            awaitLaterCall()

            assertEquals(1, signaling.tools.size)
            assertEquals(1, results("c1").size)
            assertTrue(results("c1").single(), results("c1").single().contains("\"is_error\":false"))
        }
    }

    @Test(timeout = 12_000)
    fun `con la conexion caida y la sesion terminando la llamada no va a Core`() {
        val failed = CountDownLatch(1)
        val resume = CountDownLatch(1)
        rig.onTransition = {
            if (it.to == LiveSessionStateMachine.State.FAILED) {
                failed.countDown()
                resume.await(5, TimeUnit.SECONDS)
            }
        }
        session {
            rig.observerRef.get()!!.onConnectionChange(PeerConnection.PeerConnectionState.FAILED)
            assertTrue(failed.await(3, TimeUnit.SECONDS))

            call("c1")

            assertRejected("c1")
            resume.countDown()
        }
    }

    private fun session(block: () -> Unit) {
        rig.setup()
        try {
            rig.start()
            rig.completeWithOneFrame()
            waitUntil { LiveSessionStateMachine.State.LIVE in rig.states }
            rig.clientChannel.signalState(DataChannel.State.OPEN)
            block()
        } finally {
            cleanup.countDown()
            rig.close()
        }
    }

    private fun call(id: String) = rig.clientChannel.deliver(
        """{"type":"function_call","call_id":"$id","name":"luz","arguments":{}}""",
    )

    private fun results(id: String) = rig.clientChannel.sent.filter { "\"call_id\":\"$id\"" in it }

    /** El emisor es FIFO: con la respuesta de `c2` ya salieron las anteriores. */
    private fun awaitLaterCall() {
        call("c2")
        waitUntil { results("c2").isNotEmpty() }
    }

    private fun assertRejected(id: String) {
        waitUntil { results(id).isNotEmpty() }
        assertEquals("llegó a Core", emptyList<String>(), signaling.tools.toList())
        assertTrue(results(id).single(), results(id).single().contains("\"is_error\":true"))
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition()) {
            assertTrue("no ocurrió a tiempo: ${rig.states} ${rig.clientChannel.sent}", System.nanoTime() < deadline)
            Thread.yield()
        }
    }
}
