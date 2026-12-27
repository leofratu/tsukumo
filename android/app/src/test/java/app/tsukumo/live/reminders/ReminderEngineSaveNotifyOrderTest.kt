package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Test

/** Cada operación que cambia las alertas visibles guarda antes de sonar y avisar. */
class ReminderEngineSaveNotifyOrderTest {
    private class Recorder {
        val events = mutableListOf<String>()
        val clock = TestClock(TEST_BASE_NOW)
        private val elapsed = TestElapsed(0L).also { clock.linkedElapsed = it }
        var talking = false
        private var saved = ReminderState()
        private val store = object : ReminderStore {
            override fun load(): ReminderState = saved
            override fun save(state: ReminderState): Boolean {
                saved = state
                events += "guardar"
                return true
            }
        }
        private val player = object : ReminderPlayer {
            override fun play(alert: ActiveAlert) { events += "sonar" }
            override fun setQuiet(quiet: Boolean) { events += "subir" }
            override fun stop() { events += "callar" }
        }
        val engine = ReminderEngine(
            store = store,
            clock = { clock.now },
            elapsedClock = { elapsed.now },
            alarms = TestAlarms(),
            player = player,
            conversationActive = { talking },
            onAlertsChanged = { events += "avisar" },
        )

        fun poll(vararg reminders: RemoteReminder) {
            engine.applyPoll(
                engine.beginPoll(),
                RemindersFetch.Ok(ReminderSnapshot(TEST_BASE_SERVER, reminders.toList())),
            )
        }

        fun record(operation: () -> Unit): List<String> {
            events.clear()
            operation()
            return events.toList()
        }
    }

    private fun sounding(oc: String = "a") =
        testRemote(oc, vencimiento = TEST_BASE_SERVER - 1, estado = ReminderStatus.SONANDO)

    private fun ringing() = Recorder().also { it.poll(sounding()) }

    private val expired = listOf("guardar", "callar", "avisar")

    @Test
    fun `a poll saves before playing and notifying`() {
        val r = Recorder()
        assertEquals(listOf("guardar", "sonar", "avisar"), r.record { r.poll(sounding()) })
    }

    @Test
    fun `a local alarm for a scheduled entry saves before playing and notifying`() {
        val r = Recorder()
        val remote = testRemote()
        r.poll(remote)
        r.clock.advance(60_000)
        assertEquals(
            listOf("guardar", "sonar", "avisar"),
            r.record { r.engine.onLocalAlarm(remote.key) },
        )
    }

    @Test
    fun `a local alarm for a queued entry saves before playing and notifying`() {
        val r = Recorder()
        val second = sounding("b")
        r.poll(sounding(), second)
        r.clock.advance(ReminderEngine.MAX_ALERT_MS)
        assertEquals(
            listOf("guardar", "callar", "sonar", "avisar"),
            r.record { r.engine.onLocalAlarm(second.key) },
        )
    }

    @Test
    fun `a user action saves before stopping and notifying`() {
        val r = ringing()
        assertEquals(expired, r.record {
            r.engine.userAction(sounding().key, ReminderActionType.VISTO)
        })
    }

    @Test
    fun `a wake word saves before stopping and notifying`() {
        val r = ringing()
        assertEquals(expired, r.record { r.engine.onWakeWordDetected() })
    }

    @Test
    fun `an idle conversation saves before raising the volume and notifying`() {
        val r = Recorder()
        r.talking = true
        r.poll(sounding())
        r.talking = false
        assertEquals(
            listOf("guardar", "subir", "avisar"),
            r.record { r.engine.onConversationIdle() },
        )
    }

    @Test
    fun `a tick saves before stopping and notifying`() {
        val r = ringing()
        r.clock.advance(ReminderEngine.MAX_ALERT_MS)
        assertEquals(expired, r.record { r.engine.tick() })
    }

    @Test
    fun `a rearm saves before stopping and notifying`() {
        val r = ringing()
        r.clock.advance(ReminderEngine.MAX_ALERT_MS)
        assertEquals(expired, r.record { r.engine.rearm() })
    }

    @Test
    fun `an action outcome saves before stopping and notifying`() {
        val r = ringing()
        r.clock.advance(ReminderEngine.MAX_ALERT_MS)
        val unknown = action(oc = "z")
        assertEquals(expired, r.record {
            r.engine.onActionOutcome(unknown, ReminderActionOutcome.Retry)
        })
    }
}
