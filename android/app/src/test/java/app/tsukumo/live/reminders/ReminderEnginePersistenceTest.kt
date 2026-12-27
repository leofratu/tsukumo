package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderEnginePersistenceTest {
    @Test
    fun `nothing is written to disk when the state did not change`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        val afterFirst = f.store.saves
        f.engine.tick()
        f.apply(TEST_BASE_SERVER, r)
        f.engine.tick()
        assertEquals(afterFirst, f.store.saves)
    }

    @Test
    fun `state exposes one entry per occurrence with its current vencimiento`() {
        val f = EngineFixture()
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        f.apply(TEST_BASE_SERVER, r)
        val postponed = testRemote("r", ReminderType.ALARMA, "despertar",
            vencimiento = TEST_BASE_SERVER + 120, pospuesto = true)
        f.apply(TEST_BASE_SERVER + 1, postponed)
        assertEquals(1, f.store.state.entries.size)
        assertEquals(TEST_BASE_SERVER + 120, f.store.state.entries.single().vencimiento)
    }

    @Test
    fun `a failed save is retried on the next tick and keeps the state dirty`() {
        val initial = ReminderState()
        var fail = true
        var saves = 0
        var persisted = initial
        val store = object : ReminderStore {
            override fun load(): ReminderState = persisted
            override fun save(state: ReminderState): Boolean {
                saves++
                if (fail) return false
                persisted = state
                return true
            }
        }
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed()
        val engine = ReminderEngine(
            store = store,
            clock = { clock.now },
            elapsedClock = { elapsed.now },
            alarms = TestAlarms(),
            player = TestPlayer(),
        )
        val r = testRemote("r", ReminderType.ALARMA, "despertar", vencimiento = TEST_BASE_SERVER + 60)
        engine.applyPoll(
            engine.beginPoll(),
            RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER, listOf(r))),
        )
        val afterApply = saves
        assertTrue("se intentó guardar", afterApply >= 1)
        assertEquals(ReminderState(), persisted)

        engine.tick()
        assertTrue("el tick siguiente reintenta el guardado", saves > afterApply)
        assertEquals(ReminderState(), persisted)

        fail = false
        val nextSaves = saves
        engine.tick()
        assertTrue(saves > nextSaves)
        assertEquals(ReminderKey("r", r.vencimiento), persisted.entries.single().key)
    }
}
