package app.tsukumo.live.wakeword

import app.tsukumo.live.webrtc.classifyCloseReason
import app.tsukumo.live.ListenGate
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.core.CoreEnrollmentState
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.SseEvent
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.LiveSessionStateMachine
import net.bytebuddy.ByteBuddy
import net.bytebuddy.asm.Advice
import net.bytebuddy.dynamic.ClassFileLocator
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy
import net.bytebuddy.matcher.ElementMatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WakeWordServiceLiveSessionTest : WakeWordServiceTestBase() {
    @Test
    fun `handover stops the detector, keeps the foreground and starts listening again`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("handover completa y pide restaurar") {
                h.liveSessions.size == 1 &&
                    h.recordControls[0].releaseCalls.get() == 1 &&
                    h.handlerPosted.isNotEmpty() &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            val old = h.recordControls.single()
            assertEquals(2, old.stopCalls.get())
            assertEquals(1, h.engineControls.single().closeCalls.get())
            assertEquals(1, h.toneControls.single().releaseCalls.get())
            assertEquals(1, h.wakeLockReleases.single().get())
            assertTrue(h.stopForegroundCalls.isEmpty())
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .none { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
            h.runPostedUntil("detector restaurado") {
                h.recordControls.size == 2 && h.recordControls[1].startCalls.get() == 1 &&
                    ListeningStatus.isRunning
            }
            assertTrue(ListeningStatus.isRunning)
            assertEquals(2, h.engineControls.size)
        }
    }

    @Test
    fun `handover with an error result still restores the detector`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                liveResult(ok = false, detectorStopped = true, error = "fallo")
            }
            h.create()
            h.start()
            awaitUntil("sesion con error termina") {
                h.liveSessions.size == 1 &&
                    h.recordControls[0].releaseCalls.get() == 1 &&
                    h.handlerPosted.isNotEmpty() &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            h.runPostedUntil("detector restaurado tras error") {
                h.recordControls.size == 2 && h.recordControls[1].startCalls.get() == 1 &&
                    ListeningStatus.isRunning
            }
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `live session suppresses the detector and restores it with an engine reset when no handover`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                assertTrue("la prueba debe soltar la sesion", release.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                h.liveSessions.size == 1 && entered.count == 0L
            }
            val record = h.recordControls.single()
            val engine = h.engineControls.single()
            record.feed.pushPcm(2560)
            awaitUntil("lectura suprimida") { record.feed.processed(2) }
            assertEquals(1, engine.processCalls.get())
            assertEquals(1, engine.inferenceCounter.get())
            release.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
            record.feed.pushPcm(2560)
            awaitUntil("motor reiniciado y detector de vuelta") {
                engine.resetCalls.get() == 1 && engine.processCalls.get() == 2
            }
            assertEquals(0, record.releaseCalls.get())
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `destroying the service mid-session closes the session and does not restart the detector`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                assertTrue("la prueba debe soltar la sesion", release.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(ok = false, detectorStopped = true, error = "servicio destruido")
            }
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                h.liveSessions.size == 1 && entered.count == 0L
            }
            h.destroy()
            awaitUntil("cierre de sesion solicitado") {
                h.liveSessions.single().closeReasons.contains("servicio destruido")
            }
            release.countDown()
            awaitUntil("todo termina tras destruir") {
                !ListeningStatus.isRunning &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && (it.name == "webrtc-session" || it.name == "webrtc-close")
                    }
            }
            assertEquals(1, h.liveSessions.size)
            assertEquals(1, h.recordControls.size)
            assertEquals(1, h.recordControls.single().releaseCalls.get())
            assertFalse(ListeningStatus.isLiveSessionActive)
        }
    }

    @Test
    fun `session finish with listening removed quiesces without restarting`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                entered.countDown()
                assertTrue("la prueba debe soltar la sesion", release.await(8, TimeUnit.SECONDS))
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("detector detenido") {
                h.liveSessions.size == 1 && entered.count == 0L &&
                    h.recordControls[0].releaseCalls.get() == 1
            }
            Settings.setListeningRequested(h.service, false)
            release.countDown()
            awaitUntil("fin de sesion avisa detenido") {
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .any { it.extras[WakeWordService.EXTRA_RUNNING] == false }
            }
            assertEquals(1, h.recordControls.size)
            assertFalse(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `close live action closes the active session off main and returns sticky`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa") { h.liveSessions.size == 1 && entered.count == 0L }
            val command = h.command(h.intent(WakeWordService.ACTION_CLOSE_LIVE))
            assertEquals(android.app.Service.START_STICKY, command)
            awaitUntil("cierre manual") {
                h.liveSessions.single().closeReasons.contains("cierre manual")
            }
            assertEquals(1, h.liveSessions.size)
            release.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
        }
    }

    @Test
    fun `stop action closes the active live session off main`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa") { h.liveSessions.size == 1 && entered.count == 0L }
            val command = h.command(h.intent(WakeWordService.ACTION_STOP))
            assertEquals(android.app.Service.START_NOT_STICKY, command)
            awaitUntil("cierre por stop") {
                h.liveSessions.single().closeReasons.contains("servicio detenido")
            }
            release.countDown()
            awaitUntil("todo termina") {
                !ListeningStatus.isRunning && Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
        }
    }

    @Test
    fun `sse close event closes the active session`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            val firstRecord = java.util.concurrent.atomic.AtomicBoolean(false)
            val firstEngine = java.util.concurrent.atomic.AtomicBoolean(false)
            h.recordSetup = { if (firstRecord.compareAndSet(false, true)) it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                if (firstEngine.compareAndSet(false, true)) {
                    var reads = 0
                    control.process = { _, _ ->
                        reads++
                        if (reads == 1) {
                            control.inferenceCounter.incrementAndGet()
                            0.9f
                        } else {
                            null
                        }
                    }
                }
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa con listener sse") {
                h.liveSessions.size == 1 && entered.count == 0L &&
                    h.coreClients.listeners.isNotEmpty()
            }
            h.coreClients.listeners.single().onEvent(SseEvent("close", "{}"))
            awaitUntil("sse cierra sesion") {
                h.liveSessions.single().closeReasons.contains("sse close")
            }
            assertEquals(listOf("sse close"), h.liveSessions.single().closeReasons)
            release.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
        }
    }

    @Test
    fun `sse event name never reaches the close reason`() {
        // El tipo puede venir en los datos, con cualquier nombre de evento.
        val reasons = sseCloseReasons(SseEvent("aviso-402", """{"type":"close"}"""))
        assertEquals(listOf("other"), reasons.map(::classifyCloseReason))
    }

    @Test
    fun `sse budget revocation still closes as budget`() {
        val reasons = sseCloseReasons(SseEvent("budget.revoked", "{}"))
        assertEquals(listOf("budget"), reasons.map(::classifyCloseReason))
    }

    private fun sseCloseReasons(event: SseEvent): List<String> {
        var closeReasons = emptyList<String>()
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            val firstRecord = java.util.concurrent.atomic.AtomicBoolean(false)
            val firstEngine = java.util.concurrent.atomic.AtomicBoolean(false)
            h.recordSetup = { if (firstRecord.compareAndSet(false, true)) it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                if (firstEngine.compareAndSet(false, true)) {
                    var reads = 0
                    control.process = { _, _ ->
                        reads++
                        if (reads == 1) {
                            control.inferenceCounter.incrementAndGet()
                            0.9f
                        } else {
                            null
                        }
                    }
                }
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa con listener sse") {
                h.liveSessions.size == 1 && entered.count == 0L &&
                    h.coreClients.listeners.isNotEmpty()
            }
            h.coreClients.listeners.single().onEvent(event)
            awaitUntil("sse cierra sesion") {
                h.liveSessions.single().closeReasons.isNotEmpty()
            }
            closeReasons = h.liveSessions.single().closeReasons.toList()
            release.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
        }
        return closeReasons
    }

    @Test
    fun `sse close event with a session id notes it while the session still has no id`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            val firstRecord = java.util.concurrent.atomic.AtomicBoolean(false)
            val firstEngine = java.util.concurrent.atomic.AtomicBoolean(false)
            h.recordSetup = { if (firstRecord.compareAndSet(false, true)) it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                if (firstEngine.compareAndSet(false, true)) {
                    var reads = 0
                    control.process = { _, _ ->
                        reads++
                        if (reads == 1) {
                            control.inferenceCounter.incrementAndGet()
                            0.9f
                        } else {
                            null
                        }
                    }
                }
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                h.liveSessions.size == 1 && entered.count == 0L &&
                    h.coreClients.listeners.isNotEmpty()
            }
            h.liveSessions.single().sessionId = null
            h.coreClients.listeners.single().onEvent(
                SseEvent("close", """{"session_id":"futura"}"""),
            )
            awaitUntil("cierre pendiente anotado") {
                h.liveSessions.single().pendingCloseIds.contains("futura")
            }
            assertTrue(h.liveSessions.single().closeReasons.isEmpty())
            release.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
        }
    }

    @Test
    fun `sse revoked event revokes the enrollment with no active session`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            h.create()
            awaitUntil("listener sse instalado") { h.coreClients.listeners.isNotEmpty() }
            h.coreClients.listeners.single().onEvent(SseEvent("revoked", "{}"))
            awaitUntil("registro revocado") {
                CoreLink.enrollmentSnapshot(h.service).state == CoreEnrollmentState.REVOKED
            }
            assertEquals(CoreEnrollmentState.REVOKED, CoreLink.enrollmentSnapshot(h.service).state)
            assertTrue(h.liveSessions.isEmpty())
        }
    }

    @Test
    fun `deferred start resumes the detector when the live session reaches idle`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { liveResult(detectorStopped = false) }
            h.create()
            h.start()
            awaitUntil("sesion sin resetear estado") {
                h.liveSessions.size == 1 &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("detector detenido") {
                h.recordControls[0].releaseCalls.get() == 1 && h.recordControls[0].stopCalls.get() == 2
            }
            assertTrue(ListeningStatus.isLiveSessionActive)
            val command = h.start()
            assertEquals(android.app.Service.START_STICKY, command)
            assertEquals(1, h.recordControls.size)
            assertTrue(Settings.listeningRequested(h.service))
            val record = h.liveSessions.single()
            record.stateMachine.resetToIdle("fin de prueba")
            awaitUntil("reanudacion diferida encolada") { h.handlerPosted.isNotEmpty() }
            h.runPosted()
            awaitUntil("detector reanudado") {
                h.recordControls.size == 2 && h.recordControls[1].startCalls.get() == 1
            }
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `deferred start stops the service when listening was cancelled before idle`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { liveResult(detectorStopped = false) }
            h.create()
            h.start()
            awaitUntil("sesion sin resetear estado") {
                h.liveSessions.size == 1 &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("detector detenido") {
                h.recordControls[0].releaseCalls.get() == 1 && h.recordControls[0].stopCalls.get() == 2
            }
            h.start()
            assertEquals(1, h.recordControls.size)
            Settings.setListeningRequested(h.service, false)
            h.liveSessions.single().stateMachine.resetToIdle("fin de prueba")
            awaitUntil("reanudacion diferida encolada") { h.handlerPosted.isNotEmpty() }
            h.runPosted()
            awaitUntil("servicio detenido al cancelar") {
                h.stopSelfCalls.get() == 2 && h.stopForegroundCalls == listOf(1)
            }
            assertEquals(1, h.recordControls.size)
            assertFalse(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `a start is deferred when the live session reaches idle while it is being decided`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { liveResult(detectorStopped = false) }
            h.create()
            h.start()
            awaitUntil("sesion sin resetear estado") {
                h.liveSessions.size == 1 &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("detector detenido") {
                h.recordControls[0].releaseCalls.get() == 1 && h.recordControls[0].stopCalls.get() == 2
            }
            assertTrue(ListeningStatus.isLiveSessionActive)
            val record = h.liveSessions.single()
            afterNextMicrophoneCheck({ record.stateMachine.resetToIdle("fin de prueba") }) {
                h.start()
            }
            assertFalse(ListeningStatus.isLiveSessionActive)
            assertTrue(Settings.listeningRequested(h.service))
            h.runPostedUntil("detector reanudado") {
                h.recordControls.size == 2 && h.recordControls[1].startCalls.get() == 1
            }
        }
    }

    /**
     * Runs [action] once, right after the next answer of [ListenGate]: the only
     * way to land a state change between that answer and what the caller does
     * with it, without a race.
     */
    private fun afterNextMicrophoneCheck(action: () -> Unit, block: () -> Unit) {
        val type = ListenGate::class.java
        val reloading = ClassReloadingStrategy.fromInstalledAgent()
        // The loaded bytes, not the file: coverage instrumentation adds members,
        // and a redefinition may not remove them.
        val loaded = ClassFileLocator.ForInstrumentation.fromInstalledAgent(type.classLoader)
            .locate(type.name)
            .resolve()
        val original = ClassFileLocator.Simple.of(type.name, loaded)
        ByteBuddy()
            .redefine<ListenGate>(type, original)
            .visit(
                Advice.to(AfterMicrophoneCheck::class.java)
                    .on(ElementMatchers.named("canOpenMicrophone")),
            )
            .make()
            .load(type.classLoader, reloading)
        try {
            AfterMicrophoneCheck.pending = Runnable { action() }
            block()
            assertTrue(AfterMicrophoneCheck.pending == null)
        } finally {
            AfterMicrophoneCheck.pending = null
            reloading.reset(original, type)
        }
    }

    @Test
    fun `live idle listener failure is isolated by the broadcast loop`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { liveResult(detectorStopped = false) }
            h.create()
            h.start()
            awaitUntil("sesion sin resetear estado") {
                h.liveSessions.size == 1 &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            h.handlerPostError = RuntimeException("handler roto")
            h.liveSessions.single().stateMachine.resetToIdle("fin de prueba")
            assertFalse(ListeningStatus.isLiveSessionActive)
        }
    }


    @Test
    fun `delivery owner blocks restart and startListening cancels the deferred marker`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                liveResult(detectorStopped = true)
            }
            h.create()
            h.command(null)
            val delayed = h.handlerDelayed.first { it.first == 1_000L }.second
            h.start()
            awaitUntil("entrega activa sin detector") {
                h.liveSessions.size == 1 && entered.count == 0L &&
                    h.recordControls[0].releaseCalls.get() == 1
            }
            Settings.setListeningRequested(h.service, true)
            delayed.run()
            assertEquals(0, h.stopSelfCalls.get())
            val restart = h.command(null)
            assertEquals(android.app.Service.START_NOT_STICKY, restart)
            assertEquals(2, h.startForegroundCalls.size)
            val start = h.start()
            assertEquals(android.app.Service.START_NOT_STICKY, start)
            assertEquals(3, h.startForegroundCalls.size)
            assertEquals(1, h.recordControls.size)
            release.countDown()
            h.runPostedUntil("detector restaurado") {
                h.recordControls.size == 2 && h.recordControls[1].startCalls.get() == 1
            }
        }
    }

    @Test
    fun `stopIfListeningNoLongerApplies returns when delivery is active`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                liveResult(detectorStopped = true)
            }
            h.create()
            h.command(null)
            val delayed = h.handlerDelayed.first { it.first == 1_000L }.second
            h.start()
            awaitUntil("entrega activa") {
                h.liveSessions.size == 1 && entered.count == 0L &&
                    h.recordControls[0].releaseCalls.get() == 1
            }
            Settings.setListeningRequested(h.service, false)
            delayed.run()
            assertEquals(0, h.stopSelfCalls.get())
            release.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
        }
    }

    @Test
    fun `stopIfListeningNoLongerApplies returns when live state is active`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_LISTENING_REQUESTED to true,
                Settings.KEY_RESTART_ATTEMPT to 1,
            ),
        ).use { h ->
            h.configureCoreDetection()
            h.liveRun = { liveResult(detectorStopped = false) }
            h.create()
            h.command(null)
            val delayed = h.handlerDelayed.first { it.first == 1_000L }.second
            h.start()
            awaitUntil("sesion sin resetear estado") {
                h.liveSessions.size == 1 &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("detector detenido") {
                h.recordControls[0].releaseCalls.get() == 1
            }
            Settings.setListeningRequested(h.service, false)
            delayed.run()
            assertEquals(1, h.stopSelfCalls.get())
            assertTrue(ListeningStatus.isRunning)
            h.liveSessions.single().stateMachine.resetToIdle("fin")
        }
    }

    @Test
    fun `handover keeps tearing down when the detector thread is still alive after join`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.skipThreadJoin = true
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.recordSetup = { record ->
                record.unblockOnStop = false
                record.feed.pushPcm(2560)
            }
            h.liveRun = { rec ->
                awaitUntil("detector bloqueado en lectura") {
                    h.recordControls.singleOrNull()?.feed?.blocked?.get() == true
                }
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("handover espera al detector") {
                h.liveSessions.size == 1 && entered.count == 0L
            }
            release.countDown()
            awaitUntil("sesion webrtc termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
            val record = h.recordControls.single()
            record.feed.stop()
            awaitUntil("detector termina tras handover") {
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "wake-word"
                } && record.releaseCalls.get() == 1
            }
            assertEquals(2, record.stopCalls.get())
            assertFalse(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `finish with listening removed while detector stays active does not broadcast stopped`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa") {
                h.liveSessions.size == 1 && entered.count == 0L
            }
            Settings.setListeningRequested(h.service, false)
            release.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_STATE)
                    .none { it.extras[WakeWordService.EXTRA_RUNNING] == false },
            )
            assertTrue(ListeningStatus.isRunning)
            assertEquals(0, h.recordControls.single().releaseCalls.get())
        }
    }

    @Test
    fun `handover restore runnable skips start when listening was removed`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("handover pide restaurar") {
                h.liveSessions.size == 1 && h.handlerPosted.isNotEmpty() &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            Settings.setListeningRequested(h.service, false)
            h.runPosted()
            assertEquals(1, h.recordControls.size)
            assertFalse(ListeningStatus.isRunning)
            assertEquals(1, h.startForegroundCalls.size)
            assertEquals(0, h.stopSelfCalls.get())
        }
    }

    @Test
    fun `handover restore runnable skips start when the service was destroyed`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("handover pide restaurar") {
                h.liveSessions.size == 1 && h.handlerPosted.isNotEmpty() &&
                    h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            val pending = h.handlerPosted.toList()
            h.handlerPosted.clear()
            h.destroy()
            pending.forEach { it.run() }
            assertEquals(1, h.recordControls.size)
            assertFalse(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `idle resume waits while another detector owns the microphone`() {
        WakeWordServiceHarness().use { h ->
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
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("detector detenido") {
                h.recordControls[0].releaseCalls.get() == 1
            }
            h.start()
            assertEquals(1, h.recordControls.size)
            val session = h.liveSessions.single()
            session.stateMachine.resetToIdle("fin")
            h.start()
            awaitUntil("detector nuevo activo") {
                h.recordControls.size == 2 && h.recordControls[1].startCalls.get() == 1
            }
            h.runPosted()
            assertEquals(2, h.recordControls.size)
            assertEquals("fin", ListeningStatus.lastLiveDetail)
        }
    }

    @Test
    fun `a late live notice is neither broadcast nor ends the newer conversation`() {
        val late = mutableListOf<LiveSessionStateMachine.Transition>()
        LiveSessionStateMachine { late.add(it) }.apply {
            tryBeginTrigger()
            resetToIdle("tarde")
        }
        WakeWordServiceHarness().use { h ->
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
            val broadcasts = h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE).size

            h.service.onLiveStateChanged(late.last())

            assertEquals("CREATING_OFFER", ListeningStatus.lastLiveState)
            assertTrue(ListeningStatus.isLiveSessionActive)
            assertEquals(broadcasts, h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE).size)
            h.liveSessions.single().stateMachine.resetToIdle(null)
        }
    }

    @Test
    fun `idle resume waits while live state owns the microphone`() {
        WakeWordServiceHarness().use { h ->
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
            h.start(WakeWordService.ACTION_STOP)
            awaitUntil("detector detenido") {
                h.recordControls[0].releaseCalls.get() == 1
            }
            h.start()
            val session = h.liveSessions.single()
            session.stateMachine.resetToIdle("fin")
            session.stateMachine.tryBeginTrigger("manual")
            h.runPosted()
            assertEquals(1, h.recordControls.size)
            assertEquals("manual", ListeningStatus.lastLiveDetail)
            session.stateMachine.resetToIdle("fin manual")
        }
    }

    @Test
    fun `sse close event arriving while the session is cleared does not close twice`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    if (calls == 1) {
                        control.score = 0.9f
                        control.inferenceCounter.incrementAndGet()
                        0.9f
                    } else {
                        null
                    }
                }
            }
            val runEntered = CountDownLatch(1)
            val runRelease = CountDownLatch(1)
            val idEntered = CountDownLatch(1)
            val idRelease = CountDownLatch(1)
            h.liveRun = { rec ->
                runEntered.countDown()
                assertTrue(runRelease.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa con listener") {
                h.liveSessions.size == 1 && runEntered.count == 0L &&
                    h.coreClients.listeners.isNotEmpty()
            }
            val session = h.liveSessions.single()
            Mockito.`when`(session.mock.sessionId()).thenAnswer {
                idEntered.countDown()
                assertTrue(idRelease.await(8, TimeUnit.SECONDS))
                "live-session"
            }
            val eventThread = h.startTestThread("event-thread") {
                h.coreClients.listeners.single().onEvent(SseEvent("close", "{}"))
            }
            awaitUntil("lectura de id en curso") { idEntered.count == 0L }
            runRelease.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
            idRelease.countDown()
            eventThread.join(8_000)
            assertTrue(session.closeReasons.isEmpty())
        }
    }

    @Test
    fun `sse pending close arriving while the session clears does not note an id`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() }, captureEvents = true)
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = { control ->
                var calls = 0
                control.process = { _, _ ->
                    calls++
                    if (calls == 1) {
                        control.score = 0.9f
                        control.inferenceCounter.incrementAndGet()
                        0.9f
                    } else {
                        null
                    }
                }
            }
            val runEntered = CountDownLatch(1)
            val runRelease = CountDownLatch(1)
            val idEntered = CountDownLatch(1)
            val idRelease = CountDownLatch(1)
            h.liveRun = { rec ->
                runEntered.countDown()
                assertTrue(runRelease.await(8, TimeUnit.SECONDS))
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.create()
            h.start()
            awaitUntil("sesion activa con listener") {
                h.liveSessions.size == 1 && runEntered.count == 0L &&
                    h.coreClients.listeners.isNotEmpty()
            }
            val session = h.liveSessions.single()
            Mockito.`when`(session.mock.sessionId()).thenAnswer {
                idEntered.countDown()
                assertTrue(idRelease.await(8, TimeUnit.SECONDS))
                null
            }
            val eventThread = h.startTestThread("event-thread") {
                h.coreClients.listeners.single().onEvent(
                    SseEvent("close", """{"session_id":"futura"}"""),
                )
            }
            awaitUntil("lectura de id en curso") { idEntered.count == 0L }
            runRelease.countDown()
            awaitUntil("sesion termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
            }
            idRelease.countDown()
            eventThread.join(8_000)
            assertTrue(session.pendingCloseIds.isEmpty())
        }
    }

    @Test
    fun `resume after live idle does not open a second microphone while the session is still handing over`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("idle encolado con sesion aun activa") {
                h.liveSessions.size == 1 && entered.count == 0L && h.handlerPosted.isNotEmpty()
            }
            val recordsBefore = h.recordControls.size
            val foregroundBefore = h.startForegroundCalls.size
            h.runPosted()
            assertEquals(1, h.liveSessions.size)
            assertEquals(recordsBefore, h.recordControls.size)
            assertEquals(foregroundBefore, h.startForegroundCalls.size)
            assertFalse(ListeningStatus.isRunning)
            release.countDown()
            awaitUntil("sesion webrtc termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
            assertEquals(1, h.recordControls.size)
        }
    }
    @Test
    fun `a start during a delivery is not remembered as a deferred start`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            h.liveRun = { rec ->
                rec.onStopDetector()
                rec.stateMachine.resetToIdle("fin")
                entered.countDown()
                assertTrue(release.await(8, TimeUnit.SECONDS))
                liveResult(detectorStopped = true)
            }
            h.create()
            h.start()
            awaitUntil("entrega activa sin detector") {
                h.liveSessions.size == 1 && entered.count == 0L &&
                    h.recordControls[0].releaseCalls.get() == 1
            }
            Settings.setListeningRequested(h.service, false)
            h.start()
            assertFalse(Settings.listeningRequested(h.service))
            release.countDown()
            awaitUntil("sesion webrtc termina") {
                h.liveRunFinished.get() == h.liveSessions.size &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && it.name == "webrtc-session"
                    }
            }
        }
    }

    @Test
    fun `a start stays sticky when the live session reaches idle while it is being decided`() {
        WakeWordServiceHarness().use { h ->
            h.leaveLiveStateWithoutDetector()
            val record = h.liveSessions.single()
            var command = 0
            afterNextMicrophoneCheck({ record.stateMachine.resetToIdle("fin de prueba") }) {
                command = h.start()
            }
            assertFalse(ListeningStatus.isRunning)
            assertEquals(android.app.Service.START_STICKY, command)
            h.runPostedUntil("detector reanudado") {
                h.recordControls.size == 2 && h.recordControls[1].startCalls.get() == 1
            }
        }
    }

    @Test
    fun `stop drops a pending deferred start`() {
        WakeWordServiceHarness().use { h ->
            h.leaveLiveStateWithoutDetector()
            assertEquals(android.app.Service.START_STICKY, h.start())
            assertEquals(
                android.app.Service.START_NOT_STICKY,
                h.start(WakeWordService.ACTION_STOP),
            )
            h.liveSessions.single().stateMachine.resetToIdle("fin de prueba")
            assertEquals(
                android.app.Service.START_NOT_STICKY,
                h.start(WakeWordService.ACTION_CLOSE_LIVE),
            )
            h.runPosted()
            assertEquals(1, h.recordControls.size)
            assertFalse(Settings.listeningRequested(h.service))
        }
    }

    /** Leaves the live state active with no detector and no delivery. */
    private fun WakeWordServiceHarness.leaveLiveStateWithoutDetector() {
        configureCoreDetection()
        liveRun = { liveResult(detectorStopped = false) }
        create()
        start()
        awaitUntil("sesion sin resetear estado") {
            liveSessions.size == 1 &&
                liveRunFinished.get() == liveSessions.size &&
                Thread.getAllStackTraces().keys.none {
                    it.isAlive && it.name == "webrtc-session"
                }
        }
        start(WakeWordService.ACTION_STOP)
        awaitUntil("detector detenido") {
            recordControls[0].releaseCalls.get() == 1 && recordControls[0].stopCalls.get() == 2
        }
        assertTrue(ListeningStatus.isLiveSessionActive)
    }

}

/** Public because its body is copied into [ListenGate] while the hook is installed. */
object AfterMicrophoneCheck {
    @Volatile @JvmStatic
    var pending: Runnable? = null

    @JvmStatic
    @Advice.OnMethodExit
    fun exit() {
        // Only public calls here: the field is private to this object.
        fire()
    }

    @JvmStatic
    fun fire() {
        val action = pending ?: return
        pending = null
        action.run()
    }
}
