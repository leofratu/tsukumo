package app.tsukumo.live.wakeword

import app.tsukumo.live.core.CoreVoice
import android.content.Context
import app.tsukumo.live.BuildConfig
import app.tsukumo.live.R
import app.tsukumo.live.ajustes.Settings
import app.tsukumo.live.WakeWordService
import app.tsukumo.live.core.CoreEnrollmentState
import app.tsukumo.live.core.CoreLink
import app.tsukumo.live.core.coreVoice
import app.tsukumo.live.core.setCoreVoice
import app.tsukumo.live.escucha.ListeningStatus
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class WakeWordServiceDetectionTest : WakeWordServiceTestBase() {
    @Test
    fun `missing enrollment broadcasts detection, warns, plays nack and keeps listening`() {
        WakeWordServiceHarness().use { h ->
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("deteccion y estado fallido") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty() &&
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
            }
            val detected = h.broadcastsOf(WakeWordService.ACTION_DETECTED).single()
            assertEquals("app.tsukumo.live", detected.packageName)
            assertEquals(0.9f, detected.extras[WakeWordService.EXTRA_SCORE] as Float, 0.0001f)
            assertEquals(1, detected.extras[WakeWordService.EXTRA_COUNT])
            assertEquals(1, Settings.count(h.service))

            val failed = h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                .firstOrNull { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
            assertTrue(failed != null)
            assertEquals(
                h.resourceText(R.string.core_missing_notice),
                failed!!.extras[WakeWordService.EXTRA_LIVE_DETAIL],
            )
            assertEquals(0, h.toneControls.single().playCalls.get())
            assertTrue(h.notifications.any { it.text == h.resourceText(R.string.core_missing_notice) })
            assertTrue(ListeningStatus.isRunning)
            assertTrue(h.liveSessions.isEmpty())
        }
    }

    @Test
    fun `a keystore failure surfaces as unreadable enrollment and the detector stays up`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { throw java.security.GeneralSecurityException("keystore") })
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("deteccion con registro ilegible") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty() &&
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
            }
            val failed = h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                .firstOrNull { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
            assertTrue(failed != null)
            assertEquals(
                h.resourceText(R.string.core_missing_notice),
                failed!!.extras[WakeWordService.EXTRA_LIVE_DETAIL],
            )
            assertTrue("el detector debe seguir leyendo", ListeningStatus.isRunning)
            assertEquals(0, h.recordControls.single().releaseCalls.get())
        }
    }

    private fun configureCoreInitFailure(h: WakeWordServiceHarness) {
        val protectedContext = Mockito.mock(Context::class.java)
        Mockito.`when`(h.appContext.isDeviceProtectedStorage).thenReturn(false)
        Mockito.`when`(h.appContext.createDeviceProtectedStorageContext()).thenReturn(protectedContext)
        Mockito.`when`(protectedContext.isDeviceProtectedStorage).thenReturn(false)
        Mockito.`when`(protectedContext.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
            .thenReturn(h.prefs)
        CoreLink.resetForTest()
    }

    @Test
    fun `a CoreLink initialization failure keeps listening, warns once and a later detection opens the session`() {
        WakeWordServiceHarness().use { h ->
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
            awaitUntil("audio loop arranca") { h.recordControls.singleOrNull()?.startCalls?.get() == 1 }
            configureCoreInitFailure(h)
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("fallo de deteccion atendido sin apagar el servicio") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 1 &&
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" } &&
                    h.nackTones() == 1
            }
            assertTrue("el servicio debe seguir escuchando", ListeningStatus.isRunning)
            val record = h.recordControls.single()
            assertEquals(1, record.startCalls.get())
            assertEquals(0, record.releaseCalls.get())
            assertEquals(0, h.engineControls.single().closeCalls.get())
            assertEquals(0, h.toneControls.single().releaseCalls.get())
            assertEquals(
                1,
                h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                    .count { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" },
            )
            assertEquals(1, h.nackTones())

            h.installCoreLink(loader = { enrolled() })
            record.feed.pushPcm(2560)
            awaitUntil("segunda deteccion abre la sesion") {
                h.liveSessions.size == 1 &&
                    h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 2 &&
                    record.feed.processed(2)
            }
            assertEquals(1, h.liveSessions.size)
            assertEquals(1, h.nackTones())
            assertEquals(1, record.startCalls.get())
            assertEquals(0, record.releaseCalls.get())
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `a failed launch rolls back suppression and engine so the next detection opens the session`() {
        WakeWordServiceHarness().use { h ->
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
            awaitUntil("audio loop arranca") { h.recordControls.singleOrNull()?.startCalls?.get() == 1 }
            h.threadStartFailure = RuntimeException("no arranca el hilo WebRTC")
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("lanzamiento fallido atendido") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 1 &&
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" } &&
                    h.nackTones() == 1
            }
            assertTrue(ListeningStatus.isRunning)
            assertEquals(
                1,
                h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                    .count { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" },
            )
            assertEquals(0, h.liveRunFinished.get())
            val record = h.recordControls.single()
            assertEquals(0, record.releaseCalls.get())
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("segunda deteccion atiende el lanzamiento") {
                h.liveRunFinished.get() == 1 &&
                    h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 2 &&
                    h.recordControls.single().feed.processed(2)
            }
            assertEquals(1, h.engineControls.single().resetCalls.get())
            assertEquals(1, h.nackTones())
            assertEquals(1, h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                .count { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" })
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `a detection failure after the session started keeps the session and does not notify`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() })
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            h.liveRun = { rec ->
                entered.countDown()
                release.await(8, java.util.concurrent.TimeUnit.SECONDS)
                rec.stateMachine.resetToIdle("fin")
                liveResult(detectorStopped = false)
            }
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("audio loop arranca") { h.recordControls.singleOrNull()?.startCalls?.get() == 1 }
            h.notificationNotifyError = IllegalStateException("notify roto")
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("sesion abierta") { h.liveSessions.size == 1 && entered.count == 0L }
            val record = h.recordControls.single()
            record.feed.pushPcm(2560)
            awaitUntil("el bucle sigue leyendo tras el fallo") { record.feed.processed(2) }
            assertTrue(ListeningStatus.isRunning)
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
            record.feed.pushPcm(2560)
            awaitUntil("el motor se reinicia y el detector vuelve") {
                h.engineControls.single().resetCalls.get() == 1
            }
            assertEquals(0, record.releaseCalls.get())
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `a broadcast failure on the creating offer transition does not leave the state machine stuck`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() })
            h.sendBroadcastFailure = { intent ->
                val data = h.intents.of(intent)
                if (data.action == WakeWordService.ACTION_LIVE_STATE &&
                    data.extras[WakeWordService.EXTRA_LIVE_STATE] == "CREATING_OFFER"
                ) {
                    IllegalStateException("difusion CREATING_OFFER rota")
                } else {
                    null
                }
            }
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("audio loop arranca") { h.recordControls.singleOrNull()?.startCalls?.get() == 1 }
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("la deteccion abre sesion pese al fallo de difusion") {
                h.liveSessions.size == 1 && h.liveRunFinished.get() == 1
            }
            assertTrue(ListeningStatus.isRunning)
            assertEquals(1, h.liveSessions.size)
        }
    }

    @Test
    fun `a broadcast failure on FAILED during a failed launch returns to idle and the next detection opens a session`() {
        WakeWordServiceHarness().use { h ->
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
            h.sendBroadcastFailure = { intent ->
                val data = h.intents.of(intent)
                if (data.action == WakeWordService.ACTION_LIVE_STATE &&
                    data.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED"
                ) {
                    IllegalStateException("difusion FAILED rota")
                } else {
                    null
                }
            }
            h.create()
            h.start()
            awaitUntil("audio loop arranca") { h.recordControls.singleOrNull()?.startCalls?.get() == 1 }
            h.threadStartFailure = RuntimeException("no arranca el hilo WebRTC")
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("lanzamiento fallido atendido") {
                h.nackTones() == 1 &&
                    h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 1
            }
            assertTrue(ListeningStatus.isRunning)
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("la siguiente deteccion abre la sesion") {
                h.liveRunFinished.get() == 1 &&
                    h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 2 &&
                    h.recordControls.single().feed.processed(2)
            }
            assertEquals(1, h.nackTones())
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `a detection failure after listening stopped does not notify or stop the service again`() {
        WakeWordServiceHarness().use { h ->
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("audio loop arranca") { h.recordControls.singleOrNull()?.startCalls?.get() == 1 }
            val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
            Mockito.doAnswer {
                if (stopped.compareAndSet(false, true)) {
                    h.start(WakeWordService.ACTION_STOP)
                    throw RuntimeException("fallo tras parada")
                }
                "app.tsukumo.live"
            }.`when`(h.service).packageName
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("servicio detenido y hilos terminados") {
                !ListeningStatus.isRunning &&
                    h.recordControls.single().releaseCalls.get() == 1 &&
                    Thread.getAllStackTraces().keys.none {
                        it.isAlive && (it.name == "wake-word" || it.name == "nack")
                    }
            }
            assertEquals(1, h.stopSelfCalls.get())
            assertEquals(0, h.nackTones())
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                    .none { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" },
            )
            assertTrue(
                h.notifications.none { it.text == h.resourceText(R.string.notification_stopped) },
            )
            assertEquals(1, h.recordControls.single().startCalls.get())
        }
    }

    @Test
    fun `stub route starts a session with acknowledgement only in debug builds`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_WEBRTC_STUB_ENABLED to true,
                Settings.KEY_WEBRTC_STUB_URL to "http://127.0.0.1:8765",
            ),
        ).use { h ->
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("deteccion") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty()
            }
            if (BuildConfig.DEBUG) {
                awaitUntil("sesion stub, acuse y notificacion") {
                    h.liveSessions.size == 1 &&
                        h.toneControls.singleOrNull()?.playCalls?.get() == 1 &&
                        h.notifications.any {
                            it.text == h.resourceText(R.string.notification_detections) + ":1"
                        }
                }
                assertEquals(listOf("http://127.0.0.1:8765"), h.coreClients.stubUrls)
                assertTrue(
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "CREATING_OFFER" },
                )
                assertTrue(
                    h.notifications.any {
                        it.text == h.resourceText(R.string.notification_detections) + ":1"
                    },
                )
                assertTrue(
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .none { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" },
                )
            } else {
                awaitUntil("estado fallido") {
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
                }
                assertTrue(h.liveSessions.isEmpty())
                assertEquals(0, h.toneControls.single().playCalls.get())
                val failed = h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                    .first { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
                assertEquals(
                    h.resourceText(R.string.core_missing_notice),
                    failed.extras[WakeWordService.EXTRA_LIVE_DETAIL],
                )
            }
        }
    }

    @Test
    fun `invalid stub url is rejected in debug and falls back to missing enrollment in release`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_WEBRTC_STUB_ENABLED to true,
                Settings.KEY_WEBRTC_STUB_URL to "http://example.com:8765",
            ),
        ).use { h ->
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("deteccion con url rechazada") {
                h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                    .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
            }
            val failed = h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                .first { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
            val detail = failed.extras[WakeWordService.EXTRA_LIVE_DETAIL] as String
            if (BuildConfig.DEBUG) {
                assertTrue(detail.startsWith(h.resourceText(R.string.session_error_stub_url_host)))
            } else {
                assertEquals(h.resourceText(R.string.core_missing_notice), detail)
            }
            assertTrue(h.liveSessions.isEmpty())
            assertEquals(0, h.toneControls.single().playCalls.get())
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `core route starts against the stored enrollment and restores the detector afterwards`() {
        WakeWordServiceHarness().use { h ->
            val enrollment = enrolled(token = "cd".repeat(32))
            h.installCoreLink(loader = { enrollment })
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("deteccion core") {
                h.liveSessions.size == 1 &&
                    h.recordControls.single().startCalls.get() == 1 &&
                    h.liveSessions.single().stateMachine.state ==
                    app.tsukumo.live.webrtc.LiveSessionStateMachine.State.IDLE &&
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "IDLE" }
            }
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                    .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "CREATING_OFFER" },
            )
            assertTrue(
                h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                    .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "IDLE" },
            )
            val args = h.coreClients.coreArgs.single()
            assertEquals(enrollment.baseUrl, args[0])
            assertEquals(enrollment.pin, args[1])
            assertEquals(enrollment.token, args[2])
            assertEquals(BuildConfig.VERSION_NAME, args[3])
            assertEquals("gemini", args[4])
            assertEquals(if (BuildConfig.DEBUG) 1 else 0, h.toneControls.single().playCalls.get())
            awaitUntil("hilo webrtc termina") {
                Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "webrtc-session" }
            }
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("motor reiniciado") {
                h.engineControls.single().resetCalls.get() == 1
            }
            assertEquals(1, h.liveSessions.size)
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `a detection while a session is active is ignored with no second session or sound`() {
        WakeWordServiceHarness().use { h ->
            h.installCoreLink(loader = { enrolled() })
            h.liveRun = { rec ->
                // Deja la maquina en CREATING_OFFER para que el siguiente disparo se ignore.
                app.tsukumo.live.webrtc.LiveWebRtcSession.SessionResult(
                    ok = true,
                    sessionId = rec.sessionId,
                    detectorStopped = false,
                    error = null,
                    report = JSONObject(),
                )
            }
            h.recordSetup = { it.feed.pushPcm(2560) }
            h.engineSetup = detectionOnFirstRead()
            h.create()
            h.start()
            awaitUntil("primera sesion iniciada y terminada") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 1 &&
                    h.liveSessions.size == 1 &&
                    h.liveRunFinished.get() == 1 &&
                    Thread.getAllStackTraces().keys.none { it.isAlive && it.name == "webrtc-session" }
            }
            awaitUntil("primer acuse procesado") {
                h.toneControls.single().playCalls.get() == if (BuildConfig.DEBUG) 1 else 0
            }
            val second = h.engineControls.single()
            var calls = 1
            second.process = { _, _ ->
                calls++
                if (calls == 2) {
                    second.score = 0.95f
                    second.inferenceCounter.incrementAndGet()
                    0.95f
                } else {
                    null
                }
            }
            h.recordControls.single().feed.pushPcm(2560)
            awaitUntil("segunda deteccion ignorada") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).size == 2 &&
                    h.recordControls.single().feed.processed(2)
            }
            assertEquals(1, h.liveSessions.size)
            assertEquals(if (BuildConfig.DEBUG) 1 else 0, h.toneControls.single().playCalls.get())
            assertEquals(2, Settings.count(h.service))
            val record = h.liveSessions.single()
            record.stateMachine.resetToIdle("fin de prueba")
            assertFalse(ListeningStatus.isLiveSessionActive)
        }
    }


    @Test
    fun `detection with missing tone and stub route does not fail in debug`() {
        WakeWordServiceHarness(
            initialPrefs = mapOf(
                Settings.KEY_WEBRTC_STUB_ENABLED to true,
                Settings.KEY_WEBRTC_STUB_URL to "http://127.0.0.1:8765",
            ),
        ).use { h ->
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
            h.wakeAckConstructionError = RuntimeException("sin acuse")
            h.create()
            h.start()
            awaitUntil("deteccion") {
                h.broadcastsOf(WakeWordService.ACTION_DETECTED).isNotEmpty()
            }
            assertTrue(h.toneControls.isEmpty())
            if (BuildConfig.DEBUG) {
                awaitUntil("sesion stub sin acuse") { h.liveSessions.size == 1 }
            } else {
                awaitUntil("estado fallido") {
                    h.broadcastsOf(WakeWordService.ACTION_LIVE_STATE)
                        .any { it.extras[WakeWordService.EXTRA_LIVE_STATE] == "FAILED" }
                }
            }
            assertTrue(ListeningStatus.isRunning)
        }
    }

    @Test
    fun `la sesion usa el proveedor y el dialecto de Core y guarda lo que Core conteste`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.create()
            Settings.setCoreVoice(h.service, CoreVoice("acme", "openai"))
            h.start()
            awaitUntil("sesion core iniciada") { h.liveSessions.size == 1 && h.coreClients.coreArgs.isNotEmpty() }
            val args = h.coreClients.coreArgs.single()
            assertEquals("acme", args[4])
            val config = h.liveSessions.single().config
            assertEquals("acme", config.liveProvider)
            assertEquals("openai", config.liveDialect)
            assertTrue(config.includeVideoTransceiver)
            @Suppress("UNCHECKED_CAST")
            val onVoice = args.filterIsInstance<Function1<*, *>>()[1] as (CoreVoice) -> Unit
            onVoice(CoreVoice("gemini", "gemini"))
            assertEquals(CoreVoice("gemini", "gemini"), Settings.coreVoice(h.service))
        }
    }

    @Test
    fun `el idioma de Core llega a la senalizacion y a la sesion y el cupo sale de los recursos`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.create()
            Settings.setCoreVoice(h.service, CoreVoice("gemini", "gemini", "es"))
            h.start()
            awaitUntil("sesion core iniciada") { h.liveSessions.size == 1 && h.coreClients.coreArgs.isNotEmpty() }
            val args = h.coreClients.coreArgs.single()
            assertTrue(args.contains(IDIOMA_VOZ_ES))
            assertEquals(IDIOMA_VOZ_ES, h.liveSessions.single().config.idioma)
            @Suppress("UNCHECKED_CAST")
            val quotaText = args.filterIsInstance<Function0<*>>().single() as () -> String
            assertEquals(h.service.getString(R.string.session_error_quota), quotaText())
        }
    }

    @Test
    fun `core callbacks onStatus and unauthorized are wired`() {
        WakeWordServiceHarness().use { h ->
            h.configureCoreDetection()
            h.create()
            h.start()
            awaitUntil("sesion core iniciada") { h.liveSessions.size == 1 && h.coreClients.coreArgs.isNotEmpty() }
            h.liveSessions.single().onStatus("hola")
            val callback = h.coreClients.coreArgs.single()
                .filterIsInstance<Function1<*, *>>()
                .first() as (String) -> Unit
            callback(enrolled().token)
            awaitUntil("registro revocado por 401") {
                CoreLink.enrollmentSnapshot(h.service).state == CoreEnrollmentState.REVOKED
            }
            assertEquals(CoreEnrollmentState.REVOKED, CoreLink.enrollmentSnapshot(h.service).state)
        }
    }
}
