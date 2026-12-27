package app.tsukumo.live.webrtc

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito
import org.webrtc.DataChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val WAIT_MS = 10_000L
private const val DRAIN_WAIT_MS = 10_000L
private const val HOLD_SAFETY_MS = 30_000L

/**
 * El hilo de señalización no espera nunca al candado del canal: un envío en
 * curso no puede bloquear el `interaction.cancel` de `close()`.
 */
class DataChannelGuardTest {
    private val lateTimeouts = CopyOnWriteArrayList<String>()

    @After
    fun doublesDidNotExpireTheirSafetyDeadline() {
        assertTrue(
            "un doble de prueba vencio su plazo de seguridad: ${lateTimeouts.joinToString("; ")}",
            lateTimeouts.isEmpty(),
        )
    }

    private inner class FakeChannel(
        private val sendEntered: CountDownLatch? = null,
        private val holdSend: CountDownLatch? = null,
        private val onSend: (String) -> Unit = {},
        private val onState: (() -> Unit)? = null,
        @Volatile var currentState: State = State.OPEN,
        @Volatile var sendResult: Boolean = true,
        @Volatile var stateError: Throwable? = null,
        @Volatile var sendError: Throwable? = null,
        @Volatile var unregisterError: Throwable? = null,
        @Volatile var disposeError: Throwable? = null,
    ) : DataChannel(0L) {
        val sent = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<String>()
        val sending = AtomicBoolean(false)
        val disposed = AtomicBoolean(false)
        val disposedWhileSending = AtomicBoolean(false)
        val disposeCount = AtomicInteger(0)

        override fun state(): State {
            onState?.invoke()
            stateError?.let { throw it }
            return currentState
        }

        override fun send(buffer: DataChannel.Buffer): Boolean {
            val bytes = ByteArray(buffer.data.remaining())
            buffer.data.get(bytes)
            val text = String(bytes, Charsets.UTF_8)
            sending.set(true)
            try {
                sendEntered?.countDown()
                holdSend?.let { waitHeld(it, "envio retenido") }
                sent.add(text)
                events.add("send:$text")
                onSend(text)
                sendError?.let { throw it }
                return sendResult
            } finally {
                sending.set(false)
            }
        }

        override fun unregisterObserver() {
            events.add("unregister")
            unregisterError?.let { throw it }
        }

        override fun dispose() {
            if (sending.get()) disposedWhileSending.set(true)
            disposeCount.incrementAndGet()
            events.add("dispose")
            disposed.set(true)
            disposeError?.let { throw it }
        }
    }

    @Test(timeout = 60_000)
    fun signalingCloseDoesNotWaitForAnInFlightSend() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val channel = FakeChannel(sendEntered = entered, holdSend = release)
        val guard = DataChannelGuard()
        guard.attach(channel)
        val inFlight = Thread({ guard.send("""{"event_type":"function_result"}""") }, "send-in-flight")
        inFlight.start()
        try {
            assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val signalingDone = CountDownLatch(1)
            val signaling = Thread(
                {
                    guard.send(interactionCancelEvent())
                    signalingDone.countDown()
                },
                "signaling-close",
            )
            signaling.start()
            assertTrue("close() espero al envio en curso", signalingDone.await(WAIT_MS, TimeUnit.MILLISECONDS))
            signaling.join(WAIT_MS)
            assertFalse(signaling.isAlive)
        } finally {
            release.countDown()
            inFlight.join(WAIT_MS)
            guard.retire {}
        }
    }

    @Test(timeout = 60_000)
    fun localCloseDeliversTheCancel() {
        val cancelArrived = CountDownLatch(1)
        val channel = FakeChannel(onSend = {
            if (it == interactionCancelEvent()) cancelArrived.countDown()
        })
        val guard = DataChannelGuard()
        guard.attach(channel)
        guard.send(interactionCancelEvent())
        assertTrue("el cancel no llego al otro extremo", cancelArrived.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertEquals(listOf(interactionCancelEvent()), channel.sent.toList())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun retireDefersDisposeUntilTheInFlightSendEnds() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val channel = FakeChannel(sendEntered = entered, holdSend = release)
        val guard = DataChannelGuard()
        guard.attach(channel)
        val inFlight = Thread({ guard.send("""{"event_type":"function_result"}""") }, "send-in-flight")
        inFlight.start()
        try {
            assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val retired = CountDownLatch(1)
            val retireThread = Thread(
                {
                    guard.retire {}
                    retired.countDown()
                },
                "retire",
            )
            retireThread.start()
            assertTrue("retire no termino dentro del limite", retired.await(DRAIN_WAIT_MS, TimeUnit.MILLISECONDS))
            assertFalse("dispose coincidio con el envio en curso", channel.disposed.get())
            guard.send(interactionCancelEvent())
            release.countDown()
            inFlight.join(WAIT_MS)
            retireThread.join(WAIT_MS)
            waitUntil { channel.disposed.get() }
            assertTrue("dispose diferido no corrio", channel.disposed.get())
            assertFalse(channel.disposedWhileSending.get())
            assertEquals(listOf("""{"event_type":"function_result"}"""), channel.sent.toList())
        } finally {
            release.countDown()
            inFlight.join(WAIT_MS)
            guard.retire {}
        }
    }

    @Test(timeout = 60_000)
    fun queuedCancelIsDeliveredBeforeDisposeDuringTheDrain() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val channel = FakeChannel(sendEntered = entered, holdSend = release)
        val drain = DrainControl()
        val executors = gatedExecutors(drain)
        val guard = DataChannelGuard()
        guard.attach(channel)
        val inFlight = Thread({ guard.send("""{"event_type":"function_result"}""") }, "send-in-flight")
        inFlight.start()
        try {
            assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            guard.send(interactionCancelEvent())
            val retired = CountDownLatch(1)
            val retireThread = Thread(
                {
                    guard.retire {}
                    retired.countDown()
                },
                "retire",
            )
            retireThread.start()
            // Se espera a que retire deje de aceptar y quede esperando el
            // drenaje, para soltar el primer envio dentro del plazo sin
            // depender de que gane una carrera.
            assertTrue("retire no llego al drenaje", drain.awaitEntered())
            release.countDown()
            drain.allowDrain()
            assertTrue("retire no termino dentro del limite", retired.await(WAIT_MS, TimeUnit.MILLISECONDS))
            inFlight.join(WAIT_MS)
            retireThread.join(WAIT_MS)
            assertTrue("retire no pidio un plazo de drenaje", drain.awaitTimeoutMs() > 0)
            assertEquals("retire no apago el ejecutor de envio", 1, drain.shutdowns())
            assertTrue("retire no apago el ejecutor antes de esperar el drenaje", drain.shutdownBeforeAwait())
            assertEquals(
                listOf("""{"event_type":"function_result"}""", interactionCancelEvent()),
                channel.sent.toList(),
            )
            val cancelIndex = channel.events.indexOf("send:${interactionCancelEvent()}")
            val disposeIndex = channel.events.indexOf("dispose")
            assertTrue(
                "el cancel no llego antes del dispose: ${channel.events}",
                cancelIndex >= 0 && disposeIndex > cancelIndex,
            )
        } finally {
            drain.allowDrain()
            release.countDown()
            inFlight.join(WAIT_MS)
            guard.retire {}
            executors.close()
        }
    }

    @Test(timeout = 60_000)
    fun aSendStartedDuringTheDrainIsRejectedWithoutReachingTheChannel() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val channel = FakeChannel(sendEntered = entered, holdSend = release)
        val drain = DrainControl()
        val executors = gatedExecutors(drain)
        val guard = DataChannelGuard()
        guard.attach(channel)
        val inFlight = Thread({ guard.send("""{"event_type":"function_result"}""") }, "send-in-flight")
        inFlight.start()
        try {
            assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val retired = CountDownLatch(1)
            val retireThread = Thread(
                {
                    guard.retire {}
                    retired.countDown()
                },
                "retire",
            )
            retireThread.start()
            assertTrue("retire no llego al drenaje", drain.awaitEntered())
            val lateResult = CountDownLatch(1)
            val lateOk = AtomicBoolean(true)
            guard.send(interactionCancelEvent()) { value ->
                lateOk.set(value)
                lateResult.countDown()
            }
            release.countDown()
            drain.allowDrain()
            assertTrue("retire no termino dentro del limite", retired.await(WAIT_MS, TimeUnit.MILLISECONDS))
            assertTrue(
                "el envio posterior al inicio de retire no respondio",
                lateResult.await(WAIT_MS, TimeUnit.MILLISECONDS),
            )
            inFlight.join(WAIT_MS)
            retireThread.join(WAIT_MS)
            assertFalse("un envio aceptado durante el drenaje se reporto como enviado", lateOk.get())
            assertEquals(listOf("""{"event_type":"function_result"}"""), channel.sent.toList())
        } finally {
            drain.allowDrain()
            release.countDown()
            inFlight.join(WAIT_MS)
            guard.retire {}
            executors.close()
        }
    }

    @Test(timeout = 60_000)
    fun retirePastTheDeadlineSkipsTheQueuedCancelAndDisposesOnce() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val channel = FakeChannel(sendEntered = entered, holdSend = release)
        val guard = DataChannelGuard()
        guard.attach(channel)
        val inFlight = Thread({ guard.send("""{"event_type":"function_result"}""") }, "send-in-flight")
        inFlight.start()
        try {
            assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            guard.send(interactionCancelEvent())
            val retired = CountDownLatch(1)
            val retireThread = Thread(
                {
                    guard.retire {}
                    retired.countDown()
                },
                "retire",
            )
            retireThread.start()
            // Se deja vencer el plazo de drenaje sin soltar el primer envio.
            assertTrue("retire no termino dentro del limite", retired.await(DRAIN_WAIT_MS, TimeUnit.MILLISECONDS))
            assertFalse("dispose coincidio con el envio en curso", channel.disposed.get())
            release.countDown()
            inFlight.join(WAIT_MS)
            retireThread.join(WAIT_MS)
            waitUntil { channel.disposed.get() }
            assertTrue("dispose diferido no corrio", channel.disposed.get())
            assertFalse(channel.disposedWhileSending.get())
            assertEquals(listOf("""{"event_type":"function_result"}"""), channel.sent.toList())
            assertEquals("dispose corrio mas de una vez", 1, channel.disposeCount.get())
        } finally {
            release.countDown()
            inFlight.join(WAIT_MS)
            guard.retire {}
        }
    }

    @Test(timeout = 60_000)
    fun sendAfterRetireDoesNotReachTheChannel() {
        val channel = FakeChannel()
        val guard = DataChannelGuard()
        guard.attach(channel)
        guard.retire {}
        val rejected = CountDownLatch(1)
        val ok = AtomicBoolean(true)
        guard.send(interactionCancelEvent()) { value ->
            ok.set(value)
            rejected.countDown()
        }
        assertTrue("el callback no llego", rejected.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse(ok.get())
        assertTrue("un send posterior a retire llego al canal: ${channel.sent}", channel.sent.isEmpty())
        assertEquals(1, channel.disposeCount.get())
    }

    @Test(timeout = 60_000)
    fun sendResultCallbackThrowingDoesNotBreakLaterSends() {
        val channel = FakeChannel()
        val guard = DataChannelGuard()
        guard.attach(channel)
        val callbackRan = AtomicBoolean(false)
        guard.send(interactionCancelEvent()) {
            callbackRan.set(true)
            throw IllegalStateException("callback")
        }
        waitUntil { callbackRan.get() }
        val next = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        guard.send(interactionCancelEvent()) { value ->
            ok.set(value)
            next.countDown()
        }
        assertTrue("el guard dejo de enviar tras un callback roto", next.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertTrue(ok.get())
        assertEquals(2, channel.sent.size)
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun retireDuringAStateReadDisposesOnceWhenTheSendSeesClosed() {
        val stateEntered = CountDownLatch(1)
        val releaseState = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val channel = FakeChannel(
            onState = {
                if (armed.get()) {
                    stateEntered.countDown()
                    waitHeld(releaseState, "lectura de estado retenida")
                }
            },
            currentState = DataChannel.State.CLOSING,
            disposeError = IllegalStateException("dispose"),
        )
        val guard = DataChannelGuard()
        guard.attach(channel)
        val result = CountDownLatch(1)
        val ok = AtomicBoolean(true)
        val sender = Thread(
            {
                guard.send(interactionCancelEvent()) { value ->
                    ok.set(value)
                    result.countDown()
                }
            },
            "send",
        )
        armed.set(true)
        sender.start()
        try {
            assertTrue("el envio no llego a consultar el estado", stateEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val retireDone = CountDownLatch(1)
            val retire = Thread(
                {
                    guard.retire {}
                    retireDone.countDown()
                },
                "retire",
            )
            retire.start()
            assertTrue("retire no termino", retireDone.await(WAIT_MS, TimeUnit.MILLISECONDS))
            assertFalse("dispose corrio mientras state() seguia en curso", channel.disposed.get())
            releaseState.countDown()
            assertTrue("el envio no termino", result.await(WAIT_MS, TimeUnit.MILLISECONDS))
            sender.join(WAIT_MS)
            retire.join(WAIT_MS)
            assertFalse(ok.get())
            assertTrue("dispose diferido no corrio al ver el canal cerrado", channel.disposed.get())
            assertEquals(1, channel.disposeCount.get())
            assertTrue(channel.sent.isEmpty())
        } finally {
            releaseState.countDown()
            sender.join(WAIT_MS)
            guard.retire {}
        }
    }

    @Test(timeout = 60_000)
    fun functionResultsLeaveByTheOpenServerChannel() {
        val client = FakeChannel()
        val server = FakeChannel()
        val guard = DataChannelGuard()
        guard.attach(client)
        guard.attach(DataChannelGuard.Role.SERVER, server)
        guard.send("""{"event_type":"function_result","call_id":"c1"}""")
        waitUntil { server.sent.size == 1 }
        assertEquals(listOf("""{"event_type":"function_result","call_id":"c1"}"""), server.sent.toList())
        assertTrue("el canal del cliente tambien recibio: ${client.sent}", client.sent.isEmpty())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun withoutAnOpenServerChannelTheClientChannelStillCarriesTheEvent() {
        val client = FakeChannel()
        val server = FakeChannel(currentState = DataChannel.State.CLOSED)
        val guard = DataChannelGuard()
        guard.attach(client)
        guard.attach(DataChannelGuard.Role.SERVER, server)
        guard.noteOpen(DataChannelGuard.Role.SERVER, open = false)
        guard.send(interactionCancelEvent())
        waitUntil { client.sent.size == 1 }
        assertEquals(listOf(interactionCancelEvent()), client.sent.toList())
        assertTrue(server.sent.isEmpty())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun theSessionOnlyEndsWhenNoChannelIsOpen() {
        val guard = DataChannelGuard()
        guard.attach(FakeChannel())
        guard.attach(DataChannelGuard.Role.SERVER, FakeChannel())
        guard.noteOpen(DataChannelGuard.Role.CLIENT, open = false)
        guard.noteOpen(DataChannelGuard.Role.SERVER, open = true)
        assertTrue(guard.otherChannelOpen(DataChannelGuard.Role.CLIENT))
        assertFalse(guard.otherChannelOpen(DataChannelGuard.Role.SERVER))
        guard.noteOpen(DataChannelGuard.Role.SERVER, open = false)
        assertFalse(guard.otherChannelOpen(DataChannelGuard.Role.CLIENT))
        assertFalse(guard.otherChannelOpen(DataChannelGuard.Role.SERVER))
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun retireDisposesBothChannelsOnce() {
        val client = FakeChannel()
        val server = FakeChannel()
        val guard = DataChannelGuard()
        guard.attach(client)
        guard.attach(DataChannelGuard.Role.SERVER, server)
        var shutdowns = 0
        guard.retire { shutdowns += 1 }
        assertTrue("el canal cliente no se desregistro", client.events.contains("unregister"))
        assertTrue("el canal servidor no se desregistro", server.events.contains("unregister"))
        assertEquals(1, client.disposeCount.get())
        assertEquals(1, server.disposeCount.get())
        assertEquals(1, shutdowns)
    }

    @Test(timeout = 60_000)
    fun retireUnregistersAndStopsTheExecutorBeforeDispose() {
        val channel = FakeChannel()
        val guard = DataChannelGuard()
        guard.attach(channel)
        guard.retire { channel.events.add("shutdown") }
        assertEquals(listOf("unregister", "shutdown", "dispose"), channel.events.toList())
    }

    @Test(timeout = 60_000)
    fun aSecondServerChannelIsRefusedAndTheFirstIsKept() {
        val guard = DataChannelGuard()
        val client = FakeChannel()
        val first = FakeChannel()
        val second = FakeChannel()
        guard.attach(client)
        assertTrue(guard.attach(DataChannelGuard.Role.SERVER, first))
        assertFalse(guard.attach(DataChannelGuard.Role.SERVER, second))
        guard.send(interactionCancelEvent())
        waitUntil { first.sent.size == 1 }
        assertTrue(second.sent.isEmpty())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun aChannelThatIsNotOpenAtAttachDoesNotCountAsOpen() {
        val guard = DataChannelGuard()
        val client = FakeChannel()
        val connecting = FakeChannel(currentState = DataChannel.State.CONNECTING)
        guard.attach(client)
        assertTrue(guard.attach(DataChannelGuard.Role.SERVER, connecting))
        assertFalse("CONNECTING no es OPEN", guard.otherChannelOpen(DataChannelGuard.Role.CLIENT))
        guard.send(interactionCancelEvent())
        waitUntil { client.sent.size == 1 }
        assertTrue(connecting.sent.isEmpty())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun deliverFallsBackToTheOtherChannelWhenTheChosenOneIsNoLongerOpen() {
        val guard = DataChannelGuard()
        val client = FakeChannel()
        val server = FakeChannel()
        guard.attach(client)
        assertTrue(guard.attach(DataChannelGuard.Role.SERVER, server))
        server.currentState = DataChannel.State.CLOSING
        guard.send(interactionCancelEvent())
        waitUntil { client.sent.size == 1 }
        assertTrue(server.sent.isEmpty())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun theSendCallbackReceivesTheRealResultOfSend() {
        val guard = DataChannelGuard()
        guard.attach(FakeChannel(sendResult = true))
        val delivered = CountDownLatch(1)
        var deliveredOk = false
        guard.send(interactionCancelEvent()) { ok ->
            deliveredOk = ok
            delivered.countDown()
        }
        assertTrue(delivered.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertTrue(deliveredOk)
        val rejected = CountDownLatch(1)
        val guard2 = DataChannelGuard()
        guard2.attach(FakeChannel(sendResult = false))
        guard2.send(interactionCancelEvent()) { ok ->
            deliveredOk = ok
            rejected.countDown()
        }
        assertTrue(rejected.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse(deliveredOk)
        guard.retire {}
        guard2.retire {}
    }

    @Test(timeout = 60_000)
    fun aSendAfterRetireReportsFailureWithoutReachingTheChannel() {
        val channel = FakeChannel()
        val guard = DataChannelGuard()
        guard.attach(channel)
        guard.retire {}
        val result = CountDownLatch(1)
        val ok = AtomicBoolean(true)
        guard.send(interactionCancelEvent()) { value ->
            ok.set(value)
            result.countDown()
        }
        assertTrue("el callback no llego", result.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse("un envio sin guard se reporto como enviado", ok.get())
        assertTrue("un send posterior a retire llego al canal: ${channel.sent}", channel.sent.isEmpty())
    }

    @Test(timeout = 60_000)
    fun aSendWithoutAnOpenChannelReportsFailure() {
        val guard = DataChannelGuard()
        val result = CountDownLatch(1)
        val ok = AtomicBoolean(true)
        guard.send(interactionCancelEvent()) { value ->
            ok.set(value)
            result.countDown()
        }
        assertTrue("el callback no llego", result.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse("un envio sin canal abierto se reporto como enviado", ok.get())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun deliverReadsTheChannelStateWithoutHoldingTheLock() {
        val stateEntered = CountDownLatch(1)
        val releaseState = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        val channel = FakeChannel(onState = {
            if (armed.get()) {
                stateEntered.countDown()
                released.set(waitHeld(releaseState, "lectura de estado retenida"))
            }
        })
        val guard = DataChannelGuard()
        guard.attach(channel)
        armed.set(true)
        val sendDone = CountDownLatch(1)
        val sender = Thread({ guard.send(interactionCancelEvent()) { sendDone.countDown() } }, "send")
        sender.start()
        try {
            assertTrue("el envio no llego a consultar el estado", stateEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val noteDone = CountDownLatch(1)
            val noteOpen = Thread(
                {
                    guard.noteOpen(DataChannelGuard.Role.CLIENT, true)
                    noteDone.countDown()
                },
                "note-open",
            )
            noteOpen.start()
            assertTrue(
                "noteOpen se quedo esperando el candado del envio",
                noteDone.await(WAIT_MS, TimeUnit.MILLISECONDS),
            )
            releaseState.countDown()
            assertTrue("el envio no termino", sendDone.await(WAIT_MS, TimeUnit.MILLISECONDS))
            assertTrue(
                "state() no pudo esperar: noteOpen se quedo con el candado del envio",
                released.get(),
            )
            noteOpen.join(WAIT_MS)
            sender.join(WAIT_MS)
        } finally {
            releaseState.countDown()
            sender.join(WAIT_MS)
            guard.retire {}
        }
    }

    @Test(timeout = 60_000)
    fun aClientNoteDuringAttachDoesNotEraseTheOpenServerChannel() {
        val guard = DataChannelGuard()
        val client = FakeChannel(currentState = DataChannel.State.OPEN)
        assertTrue(guard.attach(DataChannelGuard.Role.CLIENT, client))
        val noted = AtomicBoolean(false)
        val server = FakeChannel(onState = {
            // El aviso del otro canal llega mientras attach consulta el
            // estado: no puede descartar el OPEN que este attach leyo.
            if (noted.compareAndSet(false, true)) {
                guard.noteOpen(DataChannelGuard.Role.CLIENT, open = true)
            }
        })
        assertTrue(guard.attach(DataChannelGuard.Role.SERVER, server))
        assertTrue(
            "un noteOpen del cliente descarto el OPEN del servidor",
            guard.otherChannelOpen(DataChannelGuard.Role.CLIENT),
        )
        guard.send(interactionCancelEvent())
        waitUntil { server.sent.size == 1 }
        assertEquals(listOf(interactionCancelEvent()), server.sent.toList())
        assertTrue("el canal del cliente recibio el evento: ${client.sent}", client.sent.isEmpty())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun attachReadsTheChannelStateWithoutHoldingTheLock() {
        val stateEntered = CountDownLatch(1)
        val releaseState = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val channel = FakeChannel(onState = {
            if (armed.get()) {
                stateEntered.countDown()
                waitHeld(releaseState, "lectura de estado retenida")
            }
        })
        val guard = DataChannelGuard()
        armed.set(true)
        val attached = AtomicBoolean(false)
        val attacher = Thread(
            { attached.set(guard.attach(DataChannelGuard.Role.SERVER, channel)) },
            "attach",
        )
        attacher.start()
        try {
            assertTrue("attach no llego a consultar el estado", stateEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val noteDone = CountDownLatch(1)
            val noteOpen = Thread(
                {
                    guard.noteOpen(DataChannelGuard.Role.SERVER, false)
                    noteDone.countDown()
                },
                "note-open",
            )
            noteOpen.start()
            assertTrue(
                "noteOpen se quedo esperando el candado de attach",
                noteDone.await(WAIT_MS, TimeUnit.MILLISECONDS),
            )
            releaseState.countDown()
            attacher.join(WAIT_MS)
            assertTrue("attach no adopto el canal", attached.get())
            assertFalse(
                "attach pisó un noteOpen mas nuevo con un estado viejo",
                guard.otherChannelOpen(DataChannelGuard.Role.CLIENT),
            )
        } finally {
            releaseState.countDown()
            attacher.join(WAIT_MS)
            guard.retire {}
        }
    }

    @Test(timeout = 60_000)
    fun attachingAServerChannelWhileRetiringIsRefusedWithoutThrowing() {
        val guard = DataChannelGuard()
        guard.attach(FakeChannel())
        guard.retire {}
        val late = FakeChannel()
        assertFalse(guard.attach(DataChannelGuard.Role.SERVER, late))
        assertTrue("el canal tardio recibio un envio: ${late.sent}", late.sent.isEmpty())
        assertFalse("el canal tardio quedo adoptado", guard.otherChannelOpen(DataChannelGuard.Role.CLIENT))
    }

    @Test(timeout = 60_000)
    fun retireWaitsForTheInFlightSendOnTheServerChannel() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val client = FakeChannel()
        val server = FakeChannel(sendEntered = entered, holdSend = release)
        val drain = DrainControl()
        val executors = gatedExecutors(drain)
        val guard = DataChannelGuard()
        guard.attach(client)
        guard.attach(DataChannelGuard.Role.SERVER, server)
        val inFlight = Thread({ guard.send("""{"event_type":"function_result"}""") }, "send-in-flight")
        inFlight.start()
        try {
            assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val retireThread = Thread({ guard.retire {} }, "retire")
            retireThread.start()
            assertTrue("retire no llego al drenaje", drain.awaitEntered())
            release.countDown()
            drain.allowDrain()
            retireThread.join(WAIT_MS)
            inFlight.join(WAIT_MS)
            assertTrue("retire no pidio un plazo de drenaje", drain.awaitTimeoutMs() > 0)
            assertEquals("retire no apago el ejecutor de envio", 1, drain.shutdowns())
            assertTrue("retire no apago el ejecutor antes de esperar el drenaje", drain.shutdownBeforeAwait())
            assertTrue(server.disposed.get())
            assertFalse(server.disposedWhileSending.get())
            assertEquals(1, server.disposeCount.get())
            assertEquals(1, client.disposeCount.get())
        } finally {
            drain.allowDrain()
            release.countDown()
            inFlight.join(WAIT_MS)
            guard.retire {}
            executors.close()
        }
    }

    @Test(timeout = 60_000)
    fun attachTreatsAThrowingStateAsNotOpen() {
        val guard = DataChannelGuard()
        val channel = FakeChannel(stateError = IllegalStateException("liberado"))
        assertTrue(guard.attach(channel))
        assertFalse("el canal cliente no debe quedar abierto", guard.otherChannelOpen(DataChannelGuard.Role.SERVER))
        val result = CountDownLatch(1)
        val ok = AtomicBoolean(true)
        guard.send(interactionCancelEvent()) { value ->
            ok.set(value)
            result.countDown()
        }
        assertTrue("el callback no llego", result.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse("un canal sin estado abierto no debe recibir el envio", ok.get())
        assertTrue("un envio llego al canal: ${channel.sent}", channel.sent.isEmpty())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun aSecondConcurrentAttachForTheSameRoleIsRefused() {
        val stateEntered = CountDownLatch(1)
        val releaseState = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val slow = FakeChannel(onState = {
            if (armed.get()) {
                stateEntered.countDown()
                waitHeld(releaseState, "lectura de estado retenida")
            }
        })
        val guard = DataChannelGuard()
        val firstResult = AtomicBoolean(true)
        val first = Thread(
            { firstResult.set(guard.attach(DataChannelGuard.Role.SERVER, slow)) },
            "attach-first",
        )
        armed.set(true)
        first.start()
        try {
            assertTrue(stateEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val second = FakeChannel(currentState = DataChannel.State.OPEN)
            assertTrue(guard.attach(DataChannelGuard.Role.SERVER, second))
            releaseState.countDown()
            first.join(WAIT_MS)
            assertFalse("el segundo attach del mismo rol no se rechazo", firstResult.get())
        } finally {
            releaseState.countDown()
            first.join(WAIT_MS)
            guard.retire {}
        }
    }

    @Test(timeout = 60_000)
    fun deliverReportsFailureWhenSendThrows() {
        val guard = DataChannelGuard()
        guard.attach(FakeChannel(sendError = IllegalStateException("jni")))
        val result = CountDownLatch(1)
        val ok = AtomicBoolean(true)
        guard.send(interactionCancelEvent()) { value ->
            ok.set(value)
            result.countDown()
        }
        assertTrue(result.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse(ok.get())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun deliverFallsBackWhenStateThrows() {
        val guard = DataChannelGuard()
        val client = FakeChannel()
        val server = FakeChannel(stateError = IllegalStateException("jni"))
        guard.attach(client)
        assertTrue(guard.attach(DataChannelGuard.Role.SERVER, server))
        guard.noteOpen(DataChannelGuard.Role.SERVER, open = true)
        guard.send(interactionCancelEvent())
        waitUntil { client.sent.size == 1 }
        assertEquals(listOf(interactionCancelEvent()), client.sent.toList())
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun aThrowingSendCallbackIsContainedWhileDeliveringAndAfterRetire() {
        val received = CountDownLatch(1)
        val channel = FakeChannel(onSend = { received.countDown() })
        val guard = DataChannelGuard()
        guard.attach(channel)
        guard.send(interactionCancelEvent()) { throw IllegalStateException("callback") }
        assertTrue("el envio no llego antes de fallar el callback", received.await(WAIT_MS, TimeUnit.MILLISECONDS))
        guard.retire {}
        val retired = CountDownLatch(1)
        guard.send(interactionCancelEvent()) { throw IllegalStateException("callback") }
        val ok = AtomicBoolean(true)
        guard.send(interactionCancelEvent()) { value ->
            ok.set(value)
            retired.countDown()
        }
        assertTrue("el callback posterior a retire no llego", retired.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertFalse(ok.get())
        assertTrue(channel.sent.size == 1)
    }

    @Test(timeout = 60_000)
    fun retireContainsShutdownFailureAndStillDisposesBothChannels() {
        val client = FakeChannel()
        val server = FakeChannel()
        val guard = DataChannelGuard()
        guard.attach(client)
        guard.attach(DataChannelGuard.Role.SERVER, server)
        guard.retire { throw IllegalStateException("shutdown") }
        assertEquals(1, client.disposeCount.get())
        assertEquals(1, server.disposeCount.get())
        assertTrue(client.disposed.get())
        assertTrue(server.disposed.get())
    }

    @Test(timeout = 60_000)
    fun aThrowingResultCallbackWithoutChannelsIsContainedAndLaterSendsWork() {
        val guard = DataChannelGuard()
        val failed = CountDownLatch(1)
        guard.send(interactionCancelEvent()) {
            failed.countDown()
            throw IllegalStateException("callback")
        }
        assertTrue("el primer callback no llego", failed.await(WAIT_MS, TimeUnit.MILLISECONDS))
        val channel = FakeChannel()
        assertTrue(guard.attach(channel))
        val result = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        guard.send(interactionCancelEvent()) { value ->
            ok.set(value)
            result.countDown()
        }
        assertTrue("el guard no sobrevivio al callback roto", result.await(WAIT_MS, TimeUnit.MILLISECONDS))
        assertTrue(ok.get())
        assertEquals(1, channel.sent.size)
        guard.retire {}
    }

    @Test(timeout = 60_000)
    fun retireSurvivesUnregisterAndDisposeFailures() {
        val guard = DataChannelGuard()
        val channel = FakeChannel(
            unregisterError = IllegalStateException("unregister"),
            disposeError = IllegalStateException("dispose"),
        )
        guard.attach(channel)
        var shutdowns = 0
        guard.retire { shutdowns += 1 }
        assertTrue("el desregistro debio intentarse antes de fallar", channel.events.contains("unregister"))
        assertFalse(guard.otherChannelOpen(DataChannelGuard.Role.SERVER))
        assertEquals("un disposer del canal fallo y no se ejecuto", 1, channel.disposeCount.get())
        assertTrue(channel.disposed.get())
        assertEquals(1, shutdowns)
    }

    @Test(timeout = 60_000)
    fun aSecondRetireDoesNothingAndNoOpenChannelReportsFalse() {
        val guard = DataChannelGuard()
        val channel = FakeChannel()
        guard.attach(channel)
        var shutdowns = 0
        guard.retire { shutdowns += 1 }
        guard.retire { shutdowns += 1 }
        assertEquals("un segundo retire no puede volver a liberar", 1, shutdowns)
        assertEquals("un segundo retire no puede disponer otra vez", 1, channel.disposeCount.get())
        assertFalse(guard.otherChannelOpen(DataChannelGuard.Role.CLIENT))
        assertFalse(guard.otherChannelOpen(DataChannelGuard.Role.SERVER))
    }

    @Test(timeout = 60_000)
    fun attachDuringRetireAfterStateReadIsRefused() {
        val stateEntered = CountDownLatch(1)
        val releaseState = CountDownLatch(1)
        val armed = AtomicBoolean(false)
        val channel = FakeChannel(onState = {
            if (armed.get()) {
                stateEntered.countDown()
                waitHeld(releaseState, "lectura de estado retenida")
            }
        })
        val guard = DataChannelGuard()
        val result = AtomicBoolean(true)
        val attacher = Thread(
            { result.set(guard.attach(DataChannelGuard.Role.SERVER, channel)) },
            "attach",
        )
        armed.set(true)
        attacher.start()
        try {
            assertTrue(stateEntered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            guard.retire {}
            releaseState.countDown()
            attacher.join(WAIT_MS)
            assertFalse("attach gano despues de retire", result.get())
        } finally {
            releaseState.countDown()
            attacher.join(WAIT_MS)
            guard.retire {}
        }
    }

    @Test(timeout = 60_000)
    fun interruptedRetireKeepsTheFlagAndStillDisposes() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val channel = FakeChannel(sendEntered = entered, holdSend = release)
        val drain = DrainControl()
        val executors = gatedExecutors(drain)
        val guard = DataChannelGuard()
        guard.attach(channel)
        val inFlight = Thread({ guard.send("""{"event_type":"function_result"}""") }, "send-in-flight")
        inFlight.start()
        try {
            assertTrue(entered.await(WAIT_MS, TimeUnit.MILLISECONDS))
            val interrupted = AtomicBoolean(false)
            val retireDone = CountDownLatch(1)
            val retireThread = Thread({
                guard.retire {}
                interrupted.set(Thread.currentThread().isInterrupted)
                retireDone.countDown()
            }, "retire")
            retireThread.start()
            assertTrue("retire no llego al drenaje", drain.awaitEntered())
            retireThread.interrupt()
            release.countDown()
            assertTrue(retireDone.await(WAIT_MS, TimeUnit.MILLISECONDS))
            retireThread.join(WAIT_MS)
            inFlight.join(WAIT_MS)
            assertTrue("retire no conservo la marca de interrupcion", interrupted.get())
            waitUntil { channel.disposed.get() }
            assertEquals(1, channel.disposeCount.get())
        } finally {
            drain.allowDrain()
            release.countDown()
            inFlight.join(WAIT_MS)
            guard.retire {}
            executors.close()
        }
    }

    private fun waitHeld(latch: CountDownLatch, what: String): Boolean {
        if (latch.await(HOLD_SAFETY_MS, TimeUnit.MILLISECONDS)) return true
        val message = "$what: la prueba no solto el doble en ${HOLD_SAFETY_MS / 1000} s"
        lateTimeouts.add(message)
        throw AssertionError(message)
    }

    private fun waitUntil(timeoutMs: Long = WAIT_MS, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("condicion no cumplida", condition())
    }

    private class DrainControl {
        private val entered = CountDownLatch(1)
        private val allowed = CountDownLatch(1)
        private val shutdowns = AtomicInteger(0)
        private val awaitTimeoutMs = AtomicLong(-1L)
        private val shutdownBeforeAwait = AtomicBoolean(false)

        fun markEntered() = entered.countDown()
        fun awaitEntered(): Boolean = entered.await(WAIT_MS, TimeUnit.MILLISECONDS)
        fun allowDrain() = allowed.countDown()
        fun awaitAllowed(): Boolean = allowed.await(HOLD_SAFETY_MS, TimeUnit.MILLISECONDS)
        fun recordShutdown() = shutdowns.incrementAndGet()
        fun shutdowns(): Int = shutdowns.get()
        fun recordAwaitTimeout(milliseconds: Long) = awaitTimeoutMs.set(milliseconds)
        fun awaitTimeoutMs(): Long = awaitTimeoutMs.get()
        fun recordShutdownOrder(shutdownBefore: Boolean) = shutdownBeforeAwait.set(shutdownBefore)
        fun shutdownBeforeAwait(): Boolean = shutdownBeforeAwait.get()
    }

    private class GatedExecutor(
        private val delegate: ExecutorService,
        private val control: DrainControl,
        private val onTimeout: (String) -> Unit,
    ) : ExecutorService by delegate {
        // El doble retrasa el cierre real del ejecutor hasta que la prueba
        // libera el drenaje: asi se comprueba que es el propio guard, con
        // `accepting = false`, el que deja de aceptar envios al retirarse y no
        // depende de que el ejecutor ya este apagado.
        override fun shutdown() {
            control.recordShutdown()
        }

        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean {
            // El plazo pedido por retire se registra, pero la espera real del
            // doble usa WAIT_MS: estas pruebas no miden el plazo de produccion.
            control.recordAwaitTimeout(unit.toMillis(timeout))
            control.recordShutdownOrder(control.shutdowns() > 0)
            control.markEntered()
            try {
                if (!control.awaitAllowed()) {
                    onTimeout("el drenaje de retire no fue liberado por la prueba en ${HOLD_SAFETY_MS / 1000} s")
                    delegate.shutdown()
                    return false
                }
            } catch (exception: InterruptedException) {
                delegate.shutdown()
                throw exception
            }
            delegate.shutdown()
            return delegate.awaitTermination(WAIT_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun gatedExecutors(control: DrainControl): MockedStatic<Executors> {
        val executors = Mockito.mockStatic(Executors::class.java, Mockito.CALLS_REAL_METHODS)
        executors.`when`<Any>(verification {
            Executors.newSingleThreadExecutor(Mockito.any<ThreadFactory>())
        }).thenAnswer { invocation ->
            val factory = invocation.getArgument<ThreadFactory>(0)
            val delegate = ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                LinkedBlockingQueue<Runnable>(),
                factory,
            )
            GatedExecutor(delegate, control) { message -> lateTimeouts.add(message) }
        }
        return executors
    }

    private fun verification(block: () -> Unit) = object : MockedStatic.Verification {
        override fun apply() = block()
    }
}
