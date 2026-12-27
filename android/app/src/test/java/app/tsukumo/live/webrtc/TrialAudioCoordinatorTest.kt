package app.tsukumo.live.webrtc

import app.tsukumo.live.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialAudioCoordinatorTest {
    private val wake = palabraActivacion(BuildConfig.WAKE_WORD)

    private class Recorder {
        val starts = mutableListOf<String>()
        val stops = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        var addressed = 0
        var playout = 0

        fun coordinator(gate: TrialAudioGate) = TrialAudioCoordinator(
            gate = gate,
            onIdleStart = { starts.add(it) },
            onIdleStop = { stops.add(it) },
            onDiscard = { discarded.add(it) },
            onAddressedAudio = { addressed++ },
            onPlayoutChanged = { playout++ },
        )
    }

    @Test
    fun aCallOpeningDuringADoubtRegistersTheResponseExactlyOnce() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onAudioStart("s1")
        assertTrue(rec.starts.isEmpty())
        coordinator.onUserTranscript("t1", "Oye ")
        coordinator.onUserTranscript("t1", "$wake, prende la luz")
        assertEquals(listOf("s1"), rec.starts)
        coordinator.onRealFunction()
        assertEquals("solo se registra una vez", listOf("s1"), rec.starts)
        assertEquals(1, rec.addressed)

        coordinator.onAudioStop("s1")
        assertEquals(listOf("s1"), rec.stops)
    }

    @Test
    fun aRealFunctionOpeningDuringADoubtRegistersTheResponse() {
        val gate = TrialAudioGate({ 0L })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onAudioStart("s1")
        coordinator.onRealFunction()
        assertEquals(listOf("s1"), rec.starts)
        coordinator.onAudioStop("s1")
        assertEquals(listOf("s1"), rec.stops)
    }

    @Test
    fun theDoubtDeadlineRegistersTheResponseButOnlyStopConfirmsIt() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onAudioStart("s1")
        assertFalse(coordinator.onDoubtDeadline())
        now = 700L
        assertTrue(coordinator.onDoubtDeadline())
        assertEquals("la respuesta provisional entra en la política de silencio", listOf("s1"), rec.starts)
        assertEquals("provisional todavía no supera la prueba", 0, rec.addressed)
        now = 1_400L
        coordinator.onAudioStop("s1")
        assertEquals(1, rec.addressed)
        assertEquals(listOf("s1"), rec.stops)
    }

    @Test
    fun aResponseWithNullIdsStillRegistersAndCloses() {
        val gate = TrialAudioGate({ 0L })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onUserTranscript("t1", "Oye $wake")
        coordinator.onAudioStart(null)
        assertEquals(1, rec.starts.size)
        assertTrue(gate.hasActiveResponse())
        coordinator.onAudioStop(null)
        assertEquals(rec.starts, rec.stops)
        assertFalse("el id nulo no deja la respuesta activa", gate.hasActiveResponse())
    }

    @Test
    fun aNullStopClosesTheStreamThatStartedWithAnId() {
        val gate = TrialAudioGate({ 0L })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onUserTranscript("t1", "Oye $wake")
        coordinator.onAudioStart("s1")
        coordinator.onAudioStop(null)
        assertEquals(listOf("s1"), rec.stops)
        assertFalse(gate.hasActiveResponse())
    }

    @Test
    fun anEarlyOpenRegistersTheStreamOnlyWhenItStarts() {
        val gate = TrialAudioGate({ 0L })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onUserTranscript("t1", "Oye $wake")
        assertTrue(rec.starts.isEmpty())
        coordinator.onAudioStart("s1")
        assertEquals(listOf("s1"), rec.starts)
    }

    @Test
    fun aMutedResponseIsDiscardedFromTheIdlePolicy() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onAudioStart("s1")
        now = 700L
        assertTrue(coordinator.onDoubtDeadline())
        assertEquals(listOf("s1"), rec.starts)
        coordinator.onNotAddressed()
        assertEquals(listOf("s1"), rec.discarded)
        assertTrue(rec.stops.isEmpty())
    }

    @Test
    fun aBlockingCallbackDoesNotHoldOtherThreadsUnderTheLock() {
        val gate = TrialAudioGate({ 0L })
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        val coordinator = TrialAudioCoordinator(
            gate = gate,
            onIdleStart = {},
            onPlayoutChanged = {
                if (first.compareAndSet(true, false)) {
                    entered.countDown()
                    release.await(2, java.util.concurrent.TimeUnit.SECONDS)
                }
            },
        )
        val firstThread = Thread { coordinator.onUserTranscript("t1", "Oye $wake") }
        firstThread.start()
        assertTrue("el callback falso llegó a bloquearse", entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val done = java.util.concurrent.CountDownLatch(1)
        val secondThread = Thread {
            coordinator.onAudioStart("s1")
            done.countDown()
        }
        secondThread.start()
        assertTrue(
            "otra ruta no puede quedar esperando el candado del callback",
            done.await(2, java.util.concurrent.TimeUnit.SECONDS),
        )
        release.countDown()
        firstThread.join(2_000)
        secondThread.join(2_000)
    }

    @Test
    fun anActionThatThrowsDoesNotSkipTheFollowingActions() {
        val gate = TrialAudioGate({ 0L })
        val playout = java.util.concurrent.atomic.AtomicInteger(0)
        val starts = java.util.concurrent.atomic.AtomicInteger(0)
        val coordinator = TrialAudioCoordinator(
            gate = gate,
            onIdleStart = {
                if (starts.incrementAndGet() == 1) throw IllegalStateException("falla del callback")
            },
            onPlayoutChanged = { playout.incrementAndGet() },
        )
        coordinator.onUserTranscript("t1", "Oye $wake, prende la luz")
        val before = playout.get()
        try {
            coordinator.onAudioStart("s1")
            org.junit.Assert.fail("la primera falla se relanza")
        } catch (expected: IllegalStateException) {
            // La acción que lanza se relanza, pero las siguientes ya corrieron.
        }
        assertEquals("el aviso de playout no se pierde", before + 1, playout.get())
        coordinator.onUserTranscript("t2", "Oye $wake")
        coordinator.onAudioStart("s2")
        assertEquals("el drenador sigue funcionando", before + 3, playout.get())
    }

    @Test
    fun aRepeatedStartWithTheSameIdAlwaysNotifiesThePolicy() {
        val gate = TrialAudioGate({ 0L })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onRealFunction()
        coordinator.onAudioStart("s1")
        coordinator.onAudioStart("s1")
        coordinator.onAudioStart("s1")
        assertEquals("cada start renueva la marca de 120 s", listOf("s1", "s1", "s1"), rec.starts)
    }

    @Test
    fun aMutedResponseThatEndedFreesItsKeyBeforeACallOpensTheGate() {
        val gate = TrialAudioGate({ 0L })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onAudioStart("a1")
        assertFalse(gate.isOpen())
        coordinator.onAudioStop("a1")
        coordinator.onUserTranscript("t1", "Oye $wake")
        assertTrue(gate.isOpen())
        assertTrue("la respuesta muda ya cerrada no puede abrirse después", rec.starts.isEmpty())
    }

    @Test
    fun aLateStopOfAnEarlierResponseDoesNotEndTheNewOneWithoutId() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onRealFunction()
        coordinator.onAudioStart("m1")
        coordinator.onAudioStart(null)
        assertTrue(gate.hasActiveResponse())
        // El stop de «m1» llega tarde: «m1» ya no es la respuesta actual.
        coordinator.onAudioStop("m1")
        assertEquals(listOf("m1"), rec.stops)
        assertTrue("el stop tardío no termina la respuesta nueva", gate.hasActiveResponse())
        // La respuesta nueva sigue y se cierra con su propio stop.
        coordinator.onAudioStop(null)
        assertFalse(gate.hasActiveResponse())
    }

    @Test
    fun aProvisionalResponseThatBecomesForeignIsDiscardedFromTheIdlePolicy() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onAudioStart("s1")
        now = 700L
        assertTrue(coordinator.onDoubtDeadline())
        assertEquals(listOf("s1"), rec.starts)
        coordinator.onUserTranscript("t1", "Mamá, ¿viste las llaves del auto?")
        assertEquals("la respuesta muda no debe esperar 120 s por su stop", listOf("s1"), rec.discarded)
    }

    @Test
    fun aStartWithoutIdClosedByAnUnregisteredStopFreesTheResponse() {
        val gate = TrialAudioGate({ 0L })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)

        coordinator.onRealFunction()
        coordinator.onAudioStart(null)
        assertEquals(1, rec.starts.size)
        coordinator.onAudioStop("id-que-no-existe")
        assertEquals(rec.starts, rec.stops)
        assertFalse(gate.hasActiveResponse())
    }

    @Test
    fun defaultCallbacksAndTranscriptCloseStreamIdEdgesAreSafe() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val starts = mutableListOf<String>()
        val coordinator = TrialAudioCoordinator(gate, onIdleStart = { starts.add(it) })
        coordinator.onAudioStart("  ")
        coordinator.onUserTranscript("t1", "Oye ")
        coordinator.onUserTranscript("t1", wake)
        assertEquals(1, starts.size)
        coordinator.onUserTranscriptClose(null)
        coordinator.onAudioStop("  ")
        coordinator.onNotAddressed()

        val gate2 = TrialAudioGate({ 0L })
        val rec = Recorder()
        val c2 = rec.coordinator(gate2)
        c2.onAudioStart(" id ")
        c2.onRealFunction()
        assertEquals(listOf("id"), rec.starts)
        c2.onAudioStop(" id ")
        assertEquals(listOf("id"), rec.stops)

        val c3 = rec.coordinator(gate2)
        c3.onAudioStart(" ")
        c3.onRealFunction()
        c3.onAudioStop("unknown-late")
        assertTrue(gate2.passed())
    }

    @Test
    fun aStopForAnUnknownStreamWithNoNullKeyIsIgnored() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Oye $wake")
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)
        coordinator.onAudioStart("s1")
        coordinator.onAudioStop("other")
        assertTrue(rec.stops.isEmpty())
        coordinator.onAudioStop("s1")
        assertEquals(listOf("s1"), rec.stops)
    }

    @Test
    fun aReentrantCallbackIsQueuedBehindTheDrain() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Oye $wake")
        assertTrue(gate.passed())
        val rec = Recorder()
        lateinit var coordinator: TrialAudioCoordinator
        coordinator = TrialAudioCoordinator(
            gate = gate,
            onIdleStart = {
                rec.starts.add(it)
                coordinator.onAudioStop(it)
            },
            onIdleStop = { rec.stops.add(it) },
        )
        coordinator.onAudioStart("s1")
        assertEquals(listOf("s1"), rec.starts)
        assertEquals(listOf("s1"), rec.stops)
    }

    @Test
    fun theFirstThrownCallbackIsRethrownAfterTheRestRun() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Oye $wake")
        val seen = mutableListOf<String>()
        val coordinator = TrialAudioCoordinator(
            gate = gate,
            onIdleStart = {
                seen += "start"
                throw IllegalStateException("first")
            },
            onPlayoutChanged = {
                seen += "playout"
                throw IllegalStateException("second")
            },
        )
        val error = runCatching { coordinator.onAudioStart("s1") }.exceptionOrNull()
        assertEquals("first", error?.message)
        assertEquals(listOf("start", "playout"), seen)
    }

    @Test
    fun aStopWithNoCurrentResponseAndAnUnregisteredNullKeyAreCovered() {
        val gate = TrialAudioGate({ 0L })
        val rec = Recorder()
        val coordinator = rec.coordinator(gate)
        coordinator.onAudioStop("unknown")
        assertTrue(rec.stops.isEmpty())

        val doubtGate = TrialAudioGate({ 0L })
        val doubt = Recorder()
        val doubtCoordinator = doubt.coordinator(doubtGate)
        doubtCoordinator.onAudioStart(null)
        doubtCoordinator.onAudioStop(null)
        assertTrue(doubt.stops.isEmpty())
    }

    @Test
    fun aDiscardCallbackDefaultAndNullStreamIdsAreCovered() {
        val gate = TrialAudioGate({ 0L })
        gate.onUserTranscriptDelta("t1", "Oye $wake")
        val starts = mutableListOf<String>()
        val coordinator = TrialAudioCoordinator(
            gate = gate,
            onIdleStart = { starts += it },
        )
        coordinator.onAudioStart(null)
        coordinator.onNotAddressed()
        assertEquals(1, starts.size)

        val nullGate = TrialAudioGate({ 0L })
        nullGate.onUserTranscriptDelta("t1", "Oye $wake")
        val rec = Recorder()
        val nulls = rec.coordinator(nullGate)
        nulls.onDoubtDeadline()
        nulls.onAudioStart(null)
        nulls.onAudioStop(null)
        nulls.onAudioStop(null)
        assertTrue(rec.stops.isNotEmpty())
    }
}
