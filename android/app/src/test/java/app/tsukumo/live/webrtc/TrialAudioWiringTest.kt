package app.tsukumo.live.webrtc

import app.tsukumo.live.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrialAudioWiringTest {
    private val wake = palabraActivacion(BuildConfig.WAKE_WORD)

    private class FakeScheduler {
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()

        fun schedule(delayMs: Long, task: () -> Unit) {
            tasks.add(delayMs to task)
        }

        fun runNext() {
            val (_, task) = tasks.removeAt(0)
            task()
        }
    }

    @Test
    fun theSevenHundredMillisecondDeadlineOpensProvisionally() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val scheduler = FakeScheduler()
        val playout = TrialAudioPlayout { gate.isOpen() }
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = playout,
            schedule = scheduler::schedule,
            clockMs = { now },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        assertEquals(700L, scheduler.tasks.single().first)
        assertFalse(gate.isOpen())
        now = 700L
        scheduler.runNext()
        assertTrue(gate.isOpen())
        assertFalse(gate.passed())
    }

    @Test
    fun theWatchdogResolvesAMissedDeadline() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val scheduler = FakeScheduler()
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = TrialAudioPlayout { gate.isOpen() },
            schedule = scheduler::schedule,
            clockMs = { now },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        now = 800L
        wiring.watchdog()
        assertTrue(gate.isOpen())
    }

    @Test
    fun openingTheGateReappliesThePlayout() {
        val gate = TrialAudioGate({ 0L })
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val playout = TrialAudioPlayout { gate.isOpen() }
        playout.setTarget { applied.add(it) }
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = playout,
            schedule = { _, _ -> },
            clockMs = { 0L },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        playout.setWanted(true)
        awaitApplied(applied, false)
        wiring.onUserTranscript("t1", "Oye $wake, prende la luz")
        awaitApplied(applied, true)
        playout.close()
    }

    private fun awaitApplied(applied: MutableList<Boolean>, expected: Boolean, timeoutMs: Long = 2_000L) {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline && (applied.isEmpty() || applied.last() != expected)) {
            Thread.sleep(2)
        }
        assertEquals(expected, applied.last())
    }

    @Test
    fun theToolRouteReachesTheGate() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = TrialAudioPlayout { gate.isOpen() },
            schedule = { _, _ -> },
            clockMs = { now },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        now = 200L
        wiring.onNotAddressed()
        assertTrue(gate.isResponseMuted())
        assertFalse(gate.isOpen())
    }

    @Test
    fun theWatchdogSurvivesAThrowingActionAndStillRefreshesThePlayout() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val applied = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val playout = TrialAudioPlayout { gate.isOpen() }
        playout.setTarget { applied.add(it) }
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = playout,
            schedule = { _, _ -> },
            clockMs = { now },
            isClosed = { false },
            onIdleStart = { throw IllegalStateException("falla de la política") },
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        try {
            wiring.onAudioStart("s1")
            playout.setWanted(true)
            now = 700L
            wiring.watchdog()
        } catch (error: Throwable) {
            org.junit.Assert.fail("el vigilante no puede propagar una excepción: $error")
        }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline &&
            (applied.isEmpty() || applied.last() != true)
        ) {
            Thread.sleep(2)
        }
        assertTrue("el aviso de playout sobrevive a la excepción", applied.last())
        playout.close()
    }

    @Test
    fun theStopThatPassesTheTrialHoldsTheCloseBeforeThePolicyNotice() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = TrialAudioPlayout { gate.isOpen() },
            schedule = { _, _ -> },
            clockMs = { now },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        now = 700L
        wiring.onDoubtDeadline()
        now = 1_400L
        wiring.onAudioStop("a")
        assertTrue("la prueba ya quedó superada", gate.passed())
        assertFalse("la respuesta ya terminó", gate.hasActiveResponse())
        assertTrue(
            "el sondeo no puede cerrar entre el stop y el aviso a la política",
            wiring.mustHoldTrialClose(),
        )
    }

    @Test
    fun aClosedSessionDoesNotRunTheDeadlineTask() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val scheduler = FakeScheduler()
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = TrialAudioPlayout { gate.isOpen() },
            schedule = scheduler::schedule,
            clockMs = { now },
            isClosed = { true },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        now = 900L
        scheduler.runNext()
        assertFalse(gate.isOpen())
    }

    @Test
    fun transcriptCloseAndRealFunctionReachTheGate() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val playout = TrialAudioPlayout { gate.isOpen() }
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = playout,
            schedule = { _, _ -> },
            clockMs = { now },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onUserTranscript("t1", "Oye ")
        wiring.onUserTranscriptClose("t1")
        assertFalse(gate.passed())
        wiring.onUserTranscript("t1", wake)
        assertTrue(gate.passed())
        wiring.onRealFunction()
        assertTrue(gate.passed())
        assertTrue(wiring.mustHoldTrialClose())
        playout.close()
    }

    @Test
    fun unexpiredDeadlineReschedulesItselfFromTheScheduledTask() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val scheduler = FakeScheduler()
        val playout = TrialAudioPlayout { gate.isOpen() }
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = playout,
            schedule = scheduler::schedule,
            clockMs = { now },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        assertEquals(1, scheduler.tasks.size)
        val firstDelay = scheduler.tasks.removeAt(0).first
        assertEquals(700L, firstDelay)
        // Run the armed task before the deadline: it reschedules with the remaining delay.
        now = 200L
        scheduler.schedule(500L) { wiring.onDoubtDeadline() }
        // Directly invoke the armed task logic by running a newly started deadline.
        val scheduler2 = FakeScheduler()
        val wiring2 = TrialAudioWiring(
            gate = TrialAudioGate({ now }),
            playout = TrialAudioPlayout { false },
            schedule = scheduler2::schedule,
            clockMs = { now },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring2.onAudioStart("b")
        val first = scheduler2.tasks.removeAt(0)
        assertEquals(700L, first.first)
        now = 100L
        first.second()
        assertEquals("rearms while the deadline is still in the future", 1, scheduler2.tasks.size)
        assertEquals("rearDistancia completa desde la nueva comprobación", 800L, scheduler2.tasks.single().first)
        playout.close()
    }

    @Test
    fun aPassedGateHoldsTheCloseWithoutAnActiveResponse() {
        val gate = TrialAudioGate({ 0L })
        val playout = TrialAudioPlayout { gate.isOpen() }
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = playout,
            schedule = { _, _ -> },
            clockMs = { 0L },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        assertFalse(wiring.mustHoldTrialClose())
        wiring.onUserTranscript("t1", "Oye $wake, prende la luz")
        assertTrue(gate.passed())
        assertFalse(gate.hasActiveResponse())
        assertTrue(wiring.mustHoldTrialClose())
        playout.close()
    }

    @Test
    fun anActiveResponseHoldsTheCloseWithoutTheGatePassing() {
        val gate = TrialAudioGate({ 0L })
        val playout = TrialAudioPlayout { gate.isOpen() }
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = playout,
            schedule = { _, _ -> },
            clockMs = { 0L },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        assertTrue(gate.hasActiveResponse())
        assertFalse(gate.passed())
        assertTrue(wiring.mustHoldTrialClose())
        playout.close()
    }

    @Test
    fun aClearedDoubtDoesNotRearmTheDeadline() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val scheduler = FakeScheduler()
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = TrialAudioPlayout { gate.isOpen() },
            schedule = scheduler::schedule,
            clockMs = { now },
            isClosed = { false },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        wiring.onNotAddressed()
        assertEquals(1, scheduler.tasks.size)
        now = 700L
        scheduler.runNext()
        assertEquals(0, scheduler.tasks.size)
    }

    @Test
    fun theDeadlineTaskDoesNothingWhenTheSessionIsClosed() {
        var now = 0L
        val gate = TrialAudioGate({ now })
        val scheduler = FakeScheduler()
        var closed = false
        val wiring = TrialAudioWiring(
            gate = gate,
            playout = TrialAudioPlayout { gate.isOpen() },
            schedule = scheduler::schedule,
            clockMs = { now },
            isClosed = { closed },
            onIdleStart = {},
            onIdleStop = {},
            onDiscard = {},
            onAddressedAudio = {},
        )
        wiring.onAudioStart("a")
        closed = true
        now = 700L
        scheduler.runNext()
        assertFalse(gate.isOpen())
        assertEquals(0, scheduler.tasks.size)
    }
}
