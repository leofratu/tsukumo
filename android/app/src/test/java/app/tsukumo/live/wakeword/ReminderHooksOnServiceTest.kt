package app.tsukumo.live.wakeword

import app.tsukumo.live.WakeWordService
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.reminders.ActiveAlert
import app.tsukumo.live.reminders.ReminderKey
import app.tsukumo.live.reminders.ReminderRuntime
import app.tsukumo.live.reminders.ReminderRuntimeTestSupport
import app.tsukumo.live.reminders.ReminderType
import app.tsukumo.live.reminders.enrolledSnapshot
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import org.junit.After
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

private sealed interface HostCommand
private class Work(val block: () -> Unit) : HostCommand
private object Stop : HostCommand

private class HarnessHost(
    initialPrefs: Map<String, Any?> = emptyMap(),
) : AutoCloseable {
    private val queue = LinkedBlockingQueue<HostCommand>()
    private val ready = CountDownLatch(1)
    @Volatile private var startupError: Throwable? = null
    private var harness: WakeWordServiceHarness? = null
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    private val thread = Thread({
        try {
            harness = WakeWordServiceHarness(initialPrefs)
        } catch (error: Throwable) {
            startupError = error
        }
        ready.countDown()
        if (startupError == null) {
            try {
                while (true) {
                    when (val command = queue.take()) {
                        Stop -> break
                        is Work -> command.block()
                    }
                }
            } catch (_: InterruptedException) {
                Unit
            }
        }
    }, "reminder-hooks-host").apply {
        isDaemon = true
        start()
    }

    init {
        assertTrue("no arranco el host", ready.await(120, TimeUnit.SECONDS))
        startupError?.let { throw AssertionError("no se pudo crear el harness", it) }
    }

    fun <T> call(block: (WakeWordServiceHarness) -> T): T {
        val result = AtomicReference<Result<T>?>()
        val latch = CountDownLatch(1)
        queue.put(Work {
            try {
                result.set(Result.success(block(harness!!)))
            } catch (error: Throwable) {
                result.set(Result.failure(error))
            } finally {
                latch.countDown()
            }
        })
        assertTrue("comando del host sin respuesta", latch.await(20, TimeUnit.SECONDS))
        return result.get()!!.getOrThrow()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val failure = AtomicReference<Throwable?>()
        val latch = CountDownLatch(1)
        queue.put(Work {
            try {
                harness?.close()
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                latch.countDown()
            }
        })
        if (!latch.await(20, TimeUnit.SECONDS)) {
            thread.interrupt()
            throw AssertionError("el host no respondio al cierre en 20 s")
        }
        queue.put(Stop)
        thread.join(10_000)
        if (thread.isAlive) {
            thread.interrupt()
            throw AssertionError("el hilo del host no termino tras el cierre")
        }
        failure.get()?.let { throw it }
    }
}

class ReminderHooksOnServiceTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun warmUpHarness() {
            HarnessHost().use { host ->
                host.call { h ->
                    h.create()
                    Unit
                }
            }
        }

    }

    @Before
    fun prepareRuntime() {
        ReminderRuntimeTestSupport.reset()
        ReminderRuntimeTestSupport.setExecutorFailure(false)
        ReminderRuntimeTestSupport.clearServiceEvents()
    }

    @After
    fun restoreGlobals() {
        ReminderRuntimeTestSupport.setExecutorFailure(false)
        ReminderRuntimeTestSupport.reset()
        runCatching { ReminderRuntime.stopPolling() }
        CoreLink.resetForTest()
    }

    @Test
    fun `service creation starts polling on the reminder runtime`() {
        HarnessHost().use { host ->
            host.call { h ->
                h.create()
                Unit
            }
        }
        assertEquals(1, ReminderRuntimeTestSupport.registeredCallbacks())
        assertEquals(1, ReminderRuntimeTestSupport.pollCalls())
        assertEquals(1, ReminderRuntimeTestSupport.drainCalls())
    }

    @Test
    fun `detection wakes the reminder runtime and closes its conversation`() {
        HarnessHost().use { host ->
            host.call { h ->
                h.configureCoreDetection()
                h.create()
                h.start()
                awaitUntil("runtime recibe palabra y fin de conversacion") {
                    val events = ReminderRuntimeTestSupport.serviceEvents()
                    events.count { it == "wake" } == 1 && events.count { it == "idle" } == 1
                }
            }
            assertEquals(
                listOf("wake", "idle"),
                ReminderRuntimeTestSupport.serviceEvents(),
            )
        }
    }

    @Test
    fun `a failed detection clears the reminder conversation mark`() {
        HarnessHost().use { host ->
            host.call { h ->
                h.engineSetup = detectionOnFirstRead()
                h.create()
                h.start()
                awaitUntil("audio loop arranca") {
                    h.recordControls.singleOrNull()?.startCalls?.get() == 1
                }
                val failed = java.util.concurrent.atomic.AtomicBoolean(false)
                Mockito.doAnswer {
                    if (failed.compareAndSet(false, true)) throw RuntimeException("fallo de deteccion")
                    "app.tsukumo.live"
                }.`when`(h.service).packageName
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("fallo de deteccion atendido") {
                    h.nackTones() == 1 &&
                        h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                            .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
                }
                awaitUntil("recordatorios reciben aviso y cierre") {
                    val events = ReminderRuntimeTestSupport.serviceEvents()
                    events.count { it == "wake" } == 1 && events.count { it == "idle" } == 1
                }
                assertEquals(1, h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                    .count { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" })
                assertTrue(ListeningStatus.isRunning)
            }
            assertEquals(
                listOf("wake", "idle"),
                ReminderRuntimeTestSupport.serviceEvents(),
            )
        }
        assertFalse(ReminderRuntimeTestSupport.conversationActive()())
    }

    @Test
    fun `a failure after the live session started keeps the conversation mark and the session`() {
        val conversationActive = ReminderRuntimeTestSupport.conversationActive()
        HarnessHost().use { host ->
            host.call { h ->
                h.installCoreLink(loader = { enrolled() })
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                h.liveRun = { rec ->
                    entered.countDown()
                    release.await(8, TimeUnit.SECONDS)
                    rec.stateMachine.resetToIdle("fin")
                    liveResult(detectorStopped = false)
                }
                h.engineSetup = detectionOnFirstRead()
                h.create()
                h.start()
                awaitUntil("audio loop arranca") {
                    h.recordControls.singleOrNull()?.startCalls?.get() == 1
                }
                h.notificationNotifyError = IllegalStateException("notify roto")
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("sesion abierta") {
                    h.liveSessions.size == 1 && entered.count == 0L
                }
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("el bucle sigue leyendo tras el fallo") {
                    h.recordControls.single().feed.processed(2)
                }
                assertTrue(conversationActive())
                assertTrue(ListeningStatus.isLiveSessionActive)
                assertEquals(0, h.nackTones())
                assertTrue(
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .none { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" },
                )
                release.countDown()
                awaitUntil("la sesion cierra") {
                    h.liveRunFinished.get() == 1 &&
                        Thread.getAllStackTraces().keys.none {
                            it.isAlive && it.name == "webrtc-session"
                        }
                }
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("el motor se reinicia y el detector vuelve") {
                    h.engineControls.single().resetCalls.get() == 1
                }
                awaitUntil("la marca de conversacion se apaga al cerrar") {
                    !conversationActive()
                }
                assertTrue(ListeningStatus.isRunning)
            }
            assertEquals(
                listOf("wake", "idle"),
                ReminderRuntimeTestSupport.serviceEvents(),
            )
        }
    }

    @Test
    fun `persistent broadcast failure during detection keeps listening, warns and clears conversation`() {
        HarnessHost().use { host ->
            host.call { h ->
                h.installCoreLink(loader = { enrolled() })
                var reads = 0
                h.engineSetup = { control ->
                    control.process = { _, _ ->
                        reads++
                        if (reads <= 2) {
                            control.score = 0.9f
                            control.inferenceCounter.incrementAndGet()
                            0.9f
                        } else {
                            null
                        }
                    }
                }
                h.create()
                h.start()
                awaitUntil("audio loop arranca") {
                    h.recordControls.singleOrNull()?.startCalls?.get() == 1
                }
                h.sendBroadcastFailure = { IllegalStateException("broadcast roto") }
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("fallo persistente atendido") {
                    h.nackTones() == 1 &&
                        ReminderRuntimeTestSupport.serviceEvents().count { it == "idle" } == 1
                }
                assertTrue(ListeningStatus.isRunning)
                assertEquals(0, h.stopSelfCalls.get())
                assertEquals(0, h.recordControls.single().releaseCalls.get())
                assertTrue(
                    ReminderRuntimeTestSupport.serviceEvents().count { it == "wake" } == 1,
                )
                h.sendBroadcastFailure = null
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("la siguiente deteccion abre sesion") {
                    h.liveSessions.size == 1 && h.recordControls.single().feed.processed(2)
                }
                assertEquals(1, h.nackTones())
                assertTrue(ListeningStatus.isRunning)
            }
        }
    }

    @Test
    fun `persistent packageName failure during detection keeps listening, warns and clears conversation`() {
        HarnessHost().use { host ->
            host.call { h ->
                h.installCoreLink(loader = { enrolled() })
                var reads = 0
                h.engineSetup = { control ->
                    control.process = { _, _ ->
                        reads++
                        if (reads <= 2) {
                            control.score = 0.9f
                            control.inferenceCounter.incrementAndGet()
                            0.9f
                        } else {
                            null
                        }
                    }
                }
                h.create()
                h.start()
                awaitUntil("audio loop arranca") {
                    h.recordControls.singleOrNull()?.startCalls?.get() == 1
                }
                val broken = java.util.concurrent.atomic.AtomicBoolean(true)
                Mockito.doAnswer {
                    if (broken.get()) throw IllegalStateException("packageName roto")
                    "app.tsukumo.live"
                }.`when`(h.service).packageName
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("fallo persistente de packageName atendido") {
                    h.nackTones() == 1 &&
                        ReminderRuntimeTestSupport.serviceEvents().count { it == "idle" } == 1
                }
                assertTrue(ListeningStatus.isRunning)
                assertEquals(0, h.stopSelfCalls.get())
                assertEquals(0, h.recordControls.single().releaseCalls.get())
                assertTrue(
                    ReminderRuntimeTestSupport.serviceEvents().count { it == "wake" } == 1,
                )
                broken.set(false)
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("la siguiente deteccion abre sesion") {
                    h.liveSessions.size == 1 && h.recordControls.single().feed.processed(2)
                }
                assertEquals(1, h.nackTones())
                assertTrue(ListeningStatus.isRunning)
            }
        }
    }

    @Test
    fun `an early failure with another live session active does not notify or touch the conversation`() {
        HarnessHost().use { host ->
            host.call { h ->
                h.installCoreLink(loader = { enrolled() })
                var reads = 0
                h.engineSetup = { control ->
                    control.process = { _, _ ->
                        reads++
                        if (reads <= 2) {
                            control.score = 0.9f
                            control.inferenceCounter.incrementAndGet()
                            0.9f
                        } else {
                            null
                        }
                    }
                }
                h.liveRun = { liveResult(detectorStopped = false) }
                h.create()
                h.start()
                awaitUntil("audio loop arranca") {
                    h.recordControls.singleOrNull()?.startCalls?.get() == 1
                }
                h.recordControls.single().feed.pushPcm(2560)
                awaitUntil("otra sesion en vivo activa y detector libre") {
                    h.liveSessions.size == 1 &&
                        h.liveRunFinished.get() == 1 &&
                        ListeningStatus.isLiveSessionActive &&
                        Thread.getAllStackTraces().keys.none {
                            it.isAlive && it.name == "webrtc-session"
                        }
                }
                h.sendBroadcastFailure = { intent ->
                    val data = h.intents.of(intent)
                    if (data.action == WakeWordService.ACTION_DETECTED) {
                        IllegalStateException("deteccion rota antes del disparo")
                    } else {
                        null
                    }
                }
                val record = h.recordControls.single()
                record.feed.pushPcm(2560)
                record.feed.pushPcm(2560)
                awaitUntil("el bucle procesa la lectura siguiente al fallo") {
                    record.feed.processed(3)
                }
                assertTrue(ListeningStatus.isRunning)
                assertEquals(0, h.nackTones())
                assertTrue(
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .none { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" },
                )
                assertEquals(
                    0,
                    ReminderRuntimeTestSupport.serviceEvents().count { it == "idle" },
                )
                assertEquals(1, h.liveSessions.size)
            }
        }
    }

    @Test
    fun `a failing reminder runtime does not stop detection or its broadcast`() {
        ReminderRuntimeTestSupport.setExecutorFailure(true)
        val detected = HarnessHost().use { host ->
            host.call { h ->
                h.recordSetup = { it.feed.pushPcm(2560) }
                h.engineSetup = detectionOnFirstRead()
                h.create()
                h.start()
                awaitUntil("deteccion pese al runtime caido") {
                    h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty() &&
                        h.notifications.isNotEmpty()
                }
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).single()
            }
        }
        assertEquals(0.9f, detected.extras[WakeWordService.EXTRA_SCORE] as Float, 0.0001f)
        assertEquals(1, detected.extras[WakeWordService.EXTRA_COUNT])
    }

    @Test
    fun `conversation and listening callbacks follow the live session and service state`() {
        val conversationActive = ReminderRuntimeTestSupport.conversationActive()
        val isListening = ReminderRuntimeTestSupport.syncIsListening()
        val enrollment = ReminderRuntimeTestSupport.syncEnrollment()
        assertFalse(conversationActive())
        assertFalse(isListening())

        val release = AtomicReference<CountDownLatch>()
        HarnessHost().use { host ->
            host.call { h ->
                h.configureCoreDetection()
                val gate = CountDownLatch(1)
                release.set(gate)
                h.liveRun = { record ->
                    gate.await(8, TimeUnit.SECONDS)
                    record.stateMachine.resetToIdle("fin")
                    liveResult(detectorStopped = false)
                }
                h.create()
                h.start()
                awaitUntil("sesion webRTC activa") {
                    h.liveSessions.size == 1 && ListeningStatus.isLiveSessionActive
                }
            }
            assertTrue(conversationActive())
            assertTrue(isListening())

            host.call { h ->
                release.get().countDown()
                awaitUntil("sesion webRTC vuelve a idle") {
                    !ListeningStatus.isLiveSessionActive
                }
            }
            assertFalse(conversationActive())
        }

        CoreLink.installForTest(store = enrolledSnapshot(token = "ef".repeat(32)))
        try {
            assertEquals("ef".repeat(32), enrollment()?.token)
        } finally {
            CoreLink.resetForTest()
        }
    }

    @Test
    fun `a late idle notice runs no idle effects on the newer conversation`() {
        val late = mutableListOf<LiveSessionStateMachine.Transition>()
        LiveSessionStateMachine { late.add(it) }.apply {
            tryBeginTrigger()
            resetToIdle("tarde")
        }
        HarnessHost().use { host ->
            host.call { h ->
                h.configureCoreDetection()
                h.liveRun = { liveResult(detectorStopped = false) }
                h.create()
                h.start()
                awaitUntil("sesion sin reset") {
                    h.liveSessions.size == 1 &&
                        h.liveRunFinished.get() == h.liveSessions.size &&
                        Thread.getAllStackTraces().keys.none {
                            it.isAlive && it.name == "webrtc-session"
                        }
                }
                ReminderRuntimeTestSupport.clearServiceEvents()
                h.handlerPosted.clear()

                h.service.onLiveStateChanged(late.last())

                // notifyLiveIdle encola la reanudacion; onConversationEnded cierra la charla.
                assertTrue(h.handlerPosted.isEmpty())
                assertEquals(emptyList<String>(), ReminderRuntimeTestSupport.serviceEvents())
                h.liveSessions.single().stateMachine.resetToIdle("fin")
                assertEquals(1, h.handlerPosted.size)
                assertEquals(listOf("idle"), ReminderRuntimeTestSupport.serviceEvents())
            }
        }
    }

    @Test
    fun `local alarm while listening goes straight to the engine without quick check`() {
        val key = ReminderKey("a", 10)
        val alert = ActiveAlert(key, ReminderType.ALARMA, "texto", false, 1_000)
        val received = AtomicReference<List<ActiveAlert>>()
        val latch = CountDownLatch(1)
        HarnessHost().use { host ->
            host.call { h ->
                h.create()
                h.start()
                awaitUntil("servicio escuchando") {
                    ListeningStatus.isRunning &&
                        h.recordControls.singleOrNull()?.startCalls?.get() == 1
                }
            }
            val sync = ReminderRuntimeTestSupport.syncMock()
            Mockito.clearInvocations(sync)
            ReminderRuntimeTestSupport.setVisibleAlerts(listOf(alert))
            ReminderRuntimeTestSupport.runtime().onLocalAlarm(key) { alerts ->
                received.set(alerts)
                latch.countDown()
            }
            assertTrue("alarma local entregada", latch.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(alert), received.get())
            Mockito.verify(sync, Mockito.never()).safeQuickCheck(key)
            Mockito.verify(ReminderRuntimeTestSupport.engineMock()).onLocalAlarm(key)
        }
    }
}
