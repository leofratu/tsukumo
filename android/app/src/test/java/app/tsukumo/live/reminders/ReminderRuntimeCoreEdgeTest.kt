package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.verifyNoMoreInteractions
import org.mockito.Mockito.`when`

class ReminderRuntimeCoreEdgeTest {
    private val key = ReminderKey("a", 1)
    private val alert = ActiveAlert(key, ReminderType.ALARMA, "a", quiet = false, startedAtMillis = 0)

    private fun publisher(events: MutableList<String>) = ReminderAlertPublisher(
        postAlert = { events += "post:${it.key.ocurrencia}" },
        cancelAlert = {},
        showService = { events += "show:${it.key.ocurrencia}" },
        hideService = { events += "hide" },
        broadcastAlert = { events += "bc:${it?.key?.ocurrencia}" },
    )

    @Test
    fun `runtime core forwards every command to its collaborators`() {
        val engine = mock(ReminderEngine::class.java)
        val sync = mock(ReminderSync::class.java)
        val events = mutableListOf<String>()
        var ticks = 0
        var drains = 0
        `when`(engine.visibleAlerts()).thenReturn(listOf(alert))
        `when`(sync.safePoll()).thenReturn(true)
        `when`(sync.safeDrainActions()).thenReturn(true)
        val core = ReminderRuntimeCore(
            ensureEngine = { engine },
            getSync = { sync },
            publisher = publisher(events),
            scheduleTick = { ticks++ },
            requestDrain = { drains++ },
            dispatch = { it() },
        )

        val result = mutableListOf<List<ActiveAlert>>()
        core.deliverLocalAlarm(key) { result += it }
        assertEquals(listOf(listOf(alert)), result)
        verify(engine).onLocalAlarm(key)
        verify(engine, times(1)).visibleAlerts()
        assertEquals(1, ticks)
        assertEquals(1, drains)

        core.userAction(key, ReminderActionType.VISTO, 7)
        verify(engine).userAction(key, ReminderActionType.VISTO, 7)
        assertEquals(2, ticks)
        assertEquals(2, drains)

        core.onTimeChanged()
        verify(engine).reanchorAfterClockChange()
        assertEquals(3, ticks)
        assertEquals(2, drains)

        core.onWakeWordDetected()
        verify(engine).onWakeWordDetected()
        assertEquals(4, ticks)
        assertEquals(3, drains)

        core.onConversationIdle()
        verify(engine).onConversationIdle()
        assertEquals(5, ticks)
        assertEquals(3, drains)

        core.tick()
        verify(engine).tick()
        assertEquals(6, ticks)
        assertEquals(4, drains)

        core.poll()
        verify(sync).safePoll()
        assertEquals(7, ticks)
        assertEquals(4, drains)

        core.drainActions()
        verify(sync).safeDrainActions()
        assertEquals(8, ticks)
        assertEquals(4, drains)

        core.onEngineAlertsChanged(listOf(alert))
        assertEquals(listOf(alert), core.visibleAlerts())
        assertTrue(events.contains("show:a"))
        assertTrue(events.contains("bc:a"))

        core.requestState()
        verify(engine, times(2)).visibleAlerts()
        assertEquals(listOf(alert), core.visibleSnapshot)
        verifyNoMoreInteractions(engine)
        verifyNoMoreInteractions(sync)
    }

    @Test
    fun `runtime core reports local alarm failures and falls back to visible alerts`() {
        val engine = mock(ReminderEngine::class.java)
        `when`(engine.visibleAlerts()).thenReturn(listOf(alert))
        Mockito.doThrow(IllegalStateException("boom")).`when`(engine).onLocalAlarm(key)
        val errors = mutableListOf<Pair<String, Throwable>>()
        val events = mutableListOf<String>()
        val core = ReminderRuntimeCore(
            ensureEngine = { engine },
            getSync = { null },
            publisher = publisher(events),
            scheduleTick = {},
            requestDrain = {},
            dispatch = { it() },
            onError = { message, error -> errors += message to error },
        )

        val result = mutableListOf<List<ActiveAlert>>()
        core.deliverLocalAlarm(key) { result += it }

        assertEquals(listOf(listOf(alert)), result)
        assertEquals("fallo al entregar la alarma local", errors.single().first)
        assertEquals("boom", errors.single().second.message)
        verify(engine).onLocalAlarm(key)
        verify(engine, times(1)).visibleAlerts()
        verifyNoMoreInteractions(engine)
    }

    @Test
    fun `runtime core tolerates a missing synchronizer`() {
        val engine = mock(ReminderEngine::class.java)
        val sync = mock(ReminderSync::class.java)
        var ticks = 0
        var drains = 0
        val core = ReminderRuntimeCore(
            ensureEngine = { engine },
            getSync = { null },
            publisher = publisher(mutableListOf()),
            scheduleTick = { ticks++ },
            requestDrain = { drains++ },
            dispatch = { it() },
        )

        core.poll()
        core.drainActions()

        assertEquals(2, ticks)
        assertEquals(0, drains)
        verifyNoInteractions(engine)
        verifyNoInteractions(sync)
    }
}
