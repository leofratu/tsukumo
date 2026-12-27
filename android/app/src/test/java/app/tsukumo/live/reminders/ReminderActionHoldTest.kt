package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El receptor de «Listo» y «Posponer» sigue abierto hasta que la pulsación
 * queda guardada, y se cierra una sola vez aunque el guardado falle o se cuelgue.
 */
class ReminderActionHoldTest {
    private var finished = 0
    private val timers = mutableListOf<Pair<Long, () -> Unit>>()
    private val main = ArrayDeque<() -> Unit>()

    private fun hold(action: (done: () -> Unit) -> Unit) {
        ReminderBroadcastHold.run(
            finish = { finished++ },
            postDelayed = { ms, block -> timers += ms to block },
            action = action,
        )
    }

    private fun core(
        engine: () -> ReminderEngine,
        cancelled: MutableList<ReminderKey> = mutableListOf(),
    ) = ReminderRuntimeCore(
        ensureEngine = engine,
        getSync = { null },
        publisher = ReminderAlertPublisher({}, { cancelled += it }, {}, {}, {}),
        scheduleTick = {},
        requestDrain = {},
        dispatch = { main.addLast(it) },
    )

    private fun runMain() {
        while (main.isNotEmpty()) main.removeFirst().invoke()
    }

    private val key = ReminderKey("r", TEST_BASE_SERVER - 1)

    @Test
    fun `the broadcast stays open until the action reports it is done`() {
        var done: () -> Unit = {}
        hold { done = it }
        assertEquals(0, finished)

        done()
        done()

        assertEquals(1, finished)
    }

    @Test
    fun `the time limit closes a write that hangs, only once`() {
        var done: () -> Unit = {}
        hold { done = it }
        val (delay, expire) = timers.single()
        assertTrue(delay in 1 until 10_000)

        expire()
        assertEquals(1, finished)
        done()

        assertEquals(1, finished)
    }

    @Test
    fun `an action that throws closes the broadcast`() {
        assertThrows(IllegalStateException::class.java) { hold { error("sin motor") } }

        assertEquals(1, finished)
    }

    @Test
    fun `done arrives after the action is on disk and the notification removed`() {
        val f = EngineFixture()
        val cancelled = mutableListOf<ReminderKey>()
        val runtime = core({ f.engine }, cancelled)
        var seen: Pair<List<ReminderKey>, List<ReminderKey>>? = null

        hold { done ->
            runtime.userAction(key, ReminderActionType.VISTO) {
                seen = f.store.state.pendingActions.map { it.key } to cancelled.toList()
                done()
            }
        }
        assertEquals(0, finished)
        runMain()

        assertEquals(listOf(key) to listOf(key), seen)
        assertEquals(1, finished)
    }

    @Test
    fun `done arrives when the engine cannot take the action`() {
        val runtime = core({ error("sin motor") })

        hold { done ->
            assertThrows(IllegalStateException::class.java) {
                runtime.userAction(key, ReminderActionType.VISTO, onDone = done)
            }
        }
        runMain()

        assertEquals(1, finished)
    }
}
