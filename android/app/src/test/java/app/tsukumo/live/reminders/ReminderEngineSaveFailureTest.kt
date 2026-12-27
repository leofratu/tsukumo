package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Test

class ReminderEngineSaveFailureTest {
    private class SwitchStore(initial: ReminderState) : ReminderStore {
        private var state = initial
        var failure: (() -> Boolean)? = null
        override fun load(): ReminderState = state
        override fun save(state: ReminderState): Boolean {
            failure?.let { return it() }
            this.state = state
            return true
        }
    }

    private fun check(failure: () -> Boolean, expected: String?) {
        val store = SwitchStore(stateOf(entry()))
        val clock = TestClock(TEST_BASE_NOW)
        val elapsed = TestElapsed(0L)
        clock.linkedElapsed = elapsed
        val reports = mutableListOf<Pair<Boolean, String?>>()
        val engine = ReminderEngine(
            store = store,
            clock = { clock.now },
            alarms = TestAlarms(),
            player = TestPlayer(),
            elapsedClock = { elapsed.now },
            onStoreHealth = { saved, error -> reports += saved to error?.javaClass?.simpleName },
        )
        val key = ReminderKey("a", S0 + 60)
        reports.clear()

        store.failure = failure
        engine.userAction(key, ReminderActionType.VISTO)
        clock.advance(1_000)
        engine.rearm()
        engine.userAction(key, ReminderActionType.POSPONER, 5)
        assertEquals(listOf(false to expected), reports)

        store.failure = null
        clock.advance(10_000)
        engine.rearm()
        engine.userAction(key, ReminderActionType.VISTO)
        assertEquals(listOf(false to expected, true to null), reports)
    }

    @Test
    fun `a store that returns false is reported once and again when it recovers`() {
        check({ false }, null)
    }

    @Test
    fun `a store that throws is reported once with its class and again when it recovers`() {
        check({ throw IllegalStateException("disco") }, "IllegalStateException")
    }
}
