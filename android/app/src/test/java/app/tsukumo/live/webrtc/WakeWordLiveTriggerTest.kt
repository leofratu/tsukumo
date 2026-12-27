package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer
import app.tsukumo.live.ajustes.Settings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class WakeWordLiveTriggerTest {
    @Test
    fun disabledByDefaultNeverCreatesPeerConnection() {
        val sm = LiveSessionStateMachine()
        val trigger = WakeWordLiveTrigger(sm)
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        var launches = 0

        val outcome = trigger.onWakeWordDetected(
            config = WakeWordLiveTrigger.TriggerConfig(
                enabled = false,
                stubUrl = "http://127.0.0.1:8765",
            ),
            ring = ring,
            score = 0.995f,
        ) { _, _ -> launches++ }

        assertEquals(WakeWordLiveTrigger.Outcome.MissingEnrollment, outcome)
        assertEquals(0, launches)
        assertEquals(LiveSessionStateMachine.State.IDLE, sm.state)
    }

    @Test
    fun releaseBuildNeverEnablesDevStubTrigger() {
        assertFalse(Settings.resolveWebrtcStubEnabled(isDebugBuild = false, storedEnabled = true))
        assertFalse(Settings.resolveWebrtcStubEnabled(isDebugBuild = true, storedEnabled = false))
        assertTrue(Settings.resolveWebrtcStubEnabled(isDebugBuild = true, storedEnabled = true))
    }

    @Test
    fun rejectsPublicStubUrlWithoutCreatingPeerConnection() {
        val sm = LiveSessionStateMachine()
        val trigger = WakeWordLiveTrigger(sm)
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        var launches = 0

        val outcome = trigger.onWakeWordDetected(
            config = WakeWordLiveTrigger.TriggerConfig(
                enabled = true,
                stubUrl = "https://example.com:8765",
            ),
            ring = ring,
            score = 0.99f,
        ) { _, _ -> launches++ }

        assertTrue(outcome is WakeWordLiveTrigger.Outcome.RejectedConfig)
        assertEquals(0, launches)
        assertEquals(LiveSessionStateMachine.State.IDLE, sm.state)
    }

    @Test
    fun createsSessionAtWakeInstantWithFullPreRollAndBlocksConcurrentDuplicate() {
        val sm = LiveSessionStateMachine()
        val trigger = WakeWordLiveTrigger(sm, preRollBytes = PcmRingBuffer.WAKE_PRE_ROLL_BYTES)
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))

        // 1 s de ruido antiguo y el pre-roll completo antes del disparo.
        ring.append(ByteArray(32_000) { 0x01 }, 0, 32_000)
        val preRoll = ByteArray(PcmRingBuffer.WAKE_PRE_ROLL_BYTES) { 0x42 }
        ring.append(preRoll, 0, preRoll.size)

        var launches = 0
        var capturedSource: PcmRingFrameSource? = null
        var capturedUrl: String? = null

        // Al arrancar no se ha creado nada.
        assertEquals(LiveSessionStateMachine.State.IDLE, sm.state)
        assertEquals(0, launches)

        val first = trigger.onWakeWordDetected(
            config = WakeWordLiveTrigger.TriggerConfig(
                enabled = true,
                stubUrl = "http://192.168.1.50:8765/",
            ),
            ring = ring,
            score = 0.992f,
        ) { url, source ->
            launches++
            capturedUrl = url
            capturedSource = source
        }

        assertTrue(first is WakeWordLiveTrigger.Outcome.Started)
        assertEquals(1, launches)
        assertEquals("http://192.168.1.50:8765", capturedUrl)
        assertEquals(LiveSessionStateMachine.State.CREATING_OFFER, sm.state)

        // Una segunda deteccion mientras la sesion esta activa no crea otro PeerConnection.
        val duplicate = trigger.onWakeWordDetected(
            config = WakeWordLiveTrigger.TriggerConfig(
                enabled = true,
                stubUrl = "http://192.168.1.50:8765",
            ),
            ring = ring,
            score = 0.995f,
        ) { _, _ -> launches++ }
        assertEquals(WakeWordLiveTrigger.Outcome.IgnoredAlreadyActive, duplicate)
        assertEquals(1, launches)

        // Audio hablado despues del disparo queda capturado por el mismo cursor.
        val command = ByteArray(640) { 0x77 }
        ring.append(command, 0, command.size)
        val source = capturedSource!!
        assertEquals(preRoll.size + command.size, source.bufferedBytes())

        val drained = ByteArray(preRoll.size + command.size)
        assertTrue(source.poll(drained))
        assertArrayEquals(preRoll + command, drained)

        // Al cerrar y volver a IDLE, un disparo nuevo crea una sesion nueva.
        sm.beginClosing("fin")
        sm.resetToIdle("cerrado")
        val second = trigger.onWakeWordDetected(
            config = WakeWordLiveTrigger.TriggerConfig(
                enabled = true,
                stubUrl = "http://192.168.1.50:8765",
            ),
            ring = ring,
            score = 0.991f,
        ) { _, _ -> launches++ }
        assertTrue(second is WakeWordLiveTrigger.Outcome.Started)
        assertEquals(2, launches)
    }

    @Test
    fun failedSessionBeforeHandoverReleasesTheRingForTheNextWake() {
        val sm = LiveSessionStateMachine()
        val trigger = WakeWordLiveTrigger(sm)
        val cap = PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS)
        val ring = PcmRingBuffer(cap)
        val config = WakeWordLiveTrigger.TriggerConfig(
            enabled = true,
            stubUrl = "http://192.168.1.50:8765",
        )
        ring.append(ByteArray(cap) { 0x01 }, 0, cap)

        var firstSource: PcmRingFrameSource? = null
        val first = trigger.onWakeWordDetected(config, ring, 0.992f) { _, src ->
            firstSource = src
        }
        assertTrue(first is WakeWordLiveTrigger.Outcome.Started)
        val oldOrder = ByteArray(320 * 200) { 0x0A }
        ring.append(oldOrder, 0, oldOrder.size)

        // La sesion falla antes del traspaso: WakeWordService llama a esto en
        // el finally del hilo de la sesion.
        trigger.onSessionFinished(firstSource!!)

        // 40 s mas de escucha con el mismo anillo: el escritor vuelve a correr.
        ring.append(ByteArray(320 * 4_000) { 0x02 }, 0, 320 * 4_000)

        sm.beginClosing("fin")
        sm.resetToIdle("cerrado")
        var secondSource: PcmRingFrameSource? = null
        val second = trigger.onWakeWordDetected(config, ring, 0.991f) { _, src ->
            secondSource = src
        }
        assertTrue(second is WakeWordLiveTrigger.Outcome.Started)

        val newOrder = ByteArray(320 * 200) { 0x0B }
        ring.append(newOrder, 0, newOrder.size)

        val source = secondSource!!
        val out = ByteArray(source.bufferedBytes())
        assertTrue(source.poll(out))
        assertArrayEquals(
            "la orden nueva sale completa",
            newOrder,
            out.copyOfRange(out.size - newOrder.size, out.size),
        )
        assertFalse("no debe salir la orden vieja", contains(out, oldOrder))
    }

    @Test
    fun aThrowingLaunchSessionReleasesTheRing() {
        val sm = LiveSessionStateMachine()
        val trigger = WakeWordLiveTrigger(sm)
        val cap = PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS)
        val ring = PcmRingBuffer(cap)
        ring.append(ByteArray(cap) { 0x01 }, 0, cap)
        val config = WakeWordLiveTrigger.TriggerConfig(
            enabled = true,
            stubUrl = "http://192.168.1.50:8765",
        )

        var thrown = false
        try {
            trigger.onWakeWordDetected(config, ring, 0.992f) { _, _ ->
                throw IllegalStateException("sin sesion")
            }
        } catch (e: IllegalStateException) {
            thrown = true
        }
        assertTrue(thrown)
        assertEquals(LiveSessionStateMachine.State.IDLE, sm.state)

        // Liberado: vuelve a sobrescribir y copyTailPcm ve lo mas reciente.
        ring.append(ByteArray(cap) { 0x44 }, 0, cap)
        assertArrayEquals(ByteArray(cap) { 0x44 }, ring.copyTailPcm(cap))
        assertEquals(0L, ring.writerDroppedBytes)
    }

    @Test
    fun coreRouteStartsWithoutStubUrlAndRejectsConcurrentOrThrowingLaunch() {
        val sm = LiveSessionStateMachine()
        val trigger = WakeWordLiveTrigger(sm)
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val config = WakeWordLiveTrigger.TriggerConfig(
            enabled = true,
            stubUrl = "https://example.com",
            route = LiveSignalingRoute.CORE,
        )
        var launches = 0
        val started = trigger.onWakeWordDetected(config, ring, 0.9f) { url, _ ->
            launches++
            assertEquals("", url)
        }
        assertTrue(started is WakeWordLiveTrigger.Outcome.Started)
        assertEquals("", (started as WakeWordLiveTrigger.Outcome.Started).stubUrl)
        assertEquals(1, launches)
        val duplicate = trigger.onWakeWordDetected(config, ring, 0.9f) { _, _ -> launches++ }
        assertEquals(WakeWordLiveTrigger.Outcome.IgnoredAlreadyActive, duplicate)
        assertEquals(1, launches)

        val failing = LiveSessionStateMachine()
        val failingTrigger = WakeWordLiveTrigger(failing)
        var thrown = false
        try {
            failingTrigger.onWakeWordDetected(config, ring, 0.9f) { _, _ ->
                throw IllegalStateException("core down")
            }
        } catch (e: IllegalStateException) {
            thrown = true
            assertEquals("core down", e.message)
        }
        assertTrue(thrown)
        assertEquals(LiveSessionStateMachine.State.IDLE, failing.state)
    }

    @Test
    fun coreRouteKeepsThePreRollAndReleasesTheRingWhenTheLaunchThrows() {
        val cap = PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS)
        val ring = PcmRingBuffer(cap)
        ring.append(ByteArray(cap) { 0x01 }, 0, cap)
        val config = WakeWordLiveTrigger.TriggerConfig(
            enabled = false,
            stubUrl = "x",
            route = LiveSignalingRoute.CORE,
        )
        var buffered = -1

        var thrown = false
        try {
            WakeWordLiveTrigger(LiveSessionStateMachine())
                .onWakeWordDetected(config, ring, 0.9f) { _, source ->
                    buffered = source.bufferedBytes()
                    throw IllegalStateException("core down")
                }
        } catch (e: IllegalStateException) {
            thrown = true
        }
        assertTrue(thrown)
        assertEquals(PcmRingBuffer.WAKE_PRE_ROLL_BYTES, buffered)

        ring.append(ByteArray(cap) { 0x44 }, 0, cap)
        assertArrayEquals(ByteArray(cap) { 0x44 }, ring.copyTailPcm(cap))
        assertEquals(0L, ring.writerDroppedBytes)
    }

    @Test
    fun aFailedLaunchReleasesTheRingProtectionExactlyOnce() {
        assertEquals(1, statesAtReleaseWhenTheLaunchThrows().size)
    }

    @Test
    fun aFailedLaunchReleasesTheRingProtectionBeforeGoingBackToIdle() {
        assertEquals(
            LiveSessionStateMachine.State.CREATING_OFFER,
            statesAtReleaseWhenTheLaunchThrows().first(),
        )
    }

    /** Session state seen by each release of the ring protection. */
    private fun statesAtReleaseWhenTheLaunchThrows(): List<LiveSessionStateMachine.State> {
        val sm = LiveSessionStateMachine()
        val states = mutableListOf<LiveSessionStateMachine.State>()
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(PcmRingBuffer.LIVE_BUFFER_SECONDS))
        val config = WakeWordLiveTrigger.TriggerConfig(
            enabled = false,
            stubUrl = "x",
            route = LiveSignalingRoute.CORE,
        )
        var thrown = false
        Mockito.mockConstruction(PcmRingFrameSource::class.java) { source, _ ->
            Mockito.doAnswer { states.add(sm.state) }.`when`(source).releaseProtection()
        }.use {
            try {
                WakeWordLiveTrigger(sm).onWakeWordDetected(config, ring, 0.9f) { _, _ ->
                    throw IllegalStateException("core down")
                }
            } catch (e: IllegalStateException) {
                thrown = true
            }
        }
        assertTrue(thrown)
        return states
    }

    @Test
    fun defaultTriggerConfigChoosesRouteByEnabledFlag() {
        assertEquals(
            LiveSignalingRoute.LOCAL,
            WakeWordLiveTrigger.TriggerConfig(enabled = false, stubUrl = "x").route,
        )
        assertEquals(
            LiveSignalingRoute.STUB,
            WakeWordLiveTrigger.TriggerConfig(enabled = true, stubUrl = "x").route,
        )
        assertEquals(
            LiveSignalingRoute.CORE,
            WakeWordLiveTrigger.TriggerConfig(
                enabled = true,
                stubUrl = "x",
                route = LiveSignalingRoute.CORE,
            ).copy(enabled = false).let { WakeWordLiveTrigger.TriggerConfig(false, "x", LiveSignalingRoute.CORE) }.route,
        )
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        for (start in 0..haystack.size - needle.size) {
            var matches = true
            for (i in needle.indices) {
                if (haystack[start + i] != needle[i]) {
                    matches = false
                    break
                }
            }
            if (matches) return true
        }
        return false
    }

    @Test
    fun aDetectionWithoutEnrollmentPlaysTheErrorTone() {
        assertEquals(
            DetectionSound.NACK,
            detectionSound(WakeWordLiveTrigger.Outcome.MissingEnrollment, startedAck = false),
        )
    }

    @Test
    fun startedWebRtcSessionStaysSilentUnlessTheDebugAckIsEnabled() {
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(1))
        val started = WakeWordLiveTrigger.Outcome.Started(
            stubUrl = "http://127.0.0.1:9",
            frameSource = PcmRingFrameSource.fromTail(ring, 0),
        )
        assertEquals(DetectionSound.SILENT, detectionSound(started, startedAck = false))
        assertEquals(DetectionSound.ACK, detectionSound(started, startedAck = true))
        val produced = listOf(
            WakeWordLiveTrigger.Outcome.MissingEnrollment,
            WakeWordLiveTrigger.Outcome.IgnoredAlreadyActive,
            WakeWordLiveTrigger.Outcome.RejectedConfig("x"),
            started,
        ).map { detectionSound(it, startedAck = true) }.toSet()
        assertEquals(DetectionSound.entries.toSet(), produced)
    }

    @Test
    fun rejectedConfigKeepsTheErrorBeepAndAnActiveSessionStaysSilent() {
        assertEquals(
            DetectionSound.NACK,
            detectionSound(WakeWordLiveTrigger.Outcome.RejectedConfig("stub_url invalida")),
        )
        assertEquals(
            DetectionSound.SILENT,
            detectionSound(WakeWordLiveTrigger.Outcome.IgnoredAlreadyActive),
        )
    }

    @Test
    fun onlyStartedOrAlreadyActiveKeepsConversationOpen() {
        assertFalse(WakeWordLiveTrigger.Outcome.MissingEnrollment.keepsConversationOpen())
        assertFalse(WakeWordLiveTrigger.Outcome.RejectedConfig("x").keepsConversationOpen())
        assertTrue(WakeWordLiveTrigger.Outcome.IgnoredAlreadyActive.keepsConversationOpen())
        val ring = PcmRingBuffer(PcmRingBuffer.capacityFor(1))
        assertTrue(
            WakeWordLiveTrigger.Outcome.Started(
                stubUrl = "http://127.0.0.1:9",
                frameSource = PcmRingFrameSource.fromTail(ring, 0),
            ).keepsConversationOpen(),
        )
    }
}
