package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEngineSoundDurationTest {
    private val S = TEST_BASE_SERVER

    private fun EngineFixture.run(
        seconds: Int,
        items: List<RemoteReminder>,
        phase: Int = 0,
        seen: Set<String> = emptySet(),
    ) {
        repeat(seconds) {
            clock.advance(1_000); fire()
            val now = sec()
            if ((now - S) % 30 == phase.toLong()) {
                apply(
                    now,
                    *items.filter { it.ocurrencia !in seen && now < it.vencimiento + 600 }
                        .map {
                            it.copy(
                                estado = if (now >= it.vencimiento) ReminderStatus.SONANDO
                                else ReminderStatus.PENDIENTE,
                            )
                        }.toTypedArray(),
                )
            }
        }
    }

    private fun dur(f: EngineFixture, oc: String): Long =
        f.store.state.entries.first { it.ocurrencia == oc }.let {
            assertEquals("sigue viva", EntryPhase.DONE, it.phase)
            (it.endedAtMillis - it.startedAtMillis) / 1000
        }

    @Test
    fun `two alarms at the same time both sound ten minutes without being attended`() {
        val f = EngineFixture()
        val l = listOf(
            testRemote("a", vencimiento = S + 60),
            testRemote("b", vencimiento = S + 60),
        )
        f.apply(S, *l.toTypedArray())
        f.run(1400, l, phase = 20)
        println("R6 A dur a=${dur(f, "a")} b=${dur(f, "b")}")
        assertTrue("la segunda sono ${dur(f, "b")} s", dur(f, "b") >= 590)
    }

    @Test
    fun `the second alarm still sounds ten minutes after the first is attended at five minutes`() {
        val f = EngineFixture()
        val l = listOf(
            testRemote("a", vencimiento = S + 60),
            testRemote("b", vencimiento = S + 60),
        )
        f.apply(S, *l.toTypedArray())
        f.run(360, l, phase = 20)
        f.engine.userAction(f.engine.activeAlert()!!.key, ReminderActionType.VISTO)
        f.engine.takeRunnableActions().forEach {
            f.engine.onActionOutcome(it, ReminderActionOutcome.Done(null))
        }
        f.run(1100, l, phase = 20, seen = setOf("a"))
        println("R6 B dur b=${dur(f, "b")}")
        assertTrue("la segunda sono ${dur(f, "b")} s", dur(f, "b") >= 590)
    }

    @Test
    fun `an alarm resumed after restart eight minutes late sounds its ten minutes`() {
        val s0 = EngineFixture()
        val a = testRemote("a", vencimiento = S + 60)
        s0.apply(S, a)
        val f = EngineFixture(
            state = s0.store.state,
            clock = TestClock(TEST_BASE_NOW + 540_000),
            elapsed = TestElapsed(5_000),
        )
        f.engine.rearm(); f.fire()
        assertEquals(1, f.player.played.size)
        f.run(800, listOf(a), phase = 20)
        println("R6 C dur=${dur(f, "a")}")
        assertTrue("sono ${dur(f, "a")} s", dur(f, "a") >= 590)
    }

    @Test
    fun `an alarm and a timer two minutes later both sound their ten minutes`() {
        val f = EngineFixture()
        val l = listOf(
            testRemote("a", vencimiento = S + 60),
            testRemote("t", ReminderType.TEMPORIZADOR, vencimiento = S + 180),
        )
        f.apply(S, *l.toTypedArray())
        f.run(1500, l, phase = 20)
        println("R6 D dur t=${dur(f, "t")}")
        assertTrue("sono ${dur(f, "t")} s", dur(f, "t") >= 590)
    }
}
