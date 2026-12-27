package app.tsukumo.live.reminders

import app.tsukumo.live.core.StoredEnrollment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.`when`
import java.net.URL

class ReminderSyncEdgeTest {
    private val key = ReminderKey("a", 1)
    private val enrollment = StoredEnrollment(
        URL("https://127.0.0.1:8443"),
        "sha256/" + "A".repeat(43) + "=",
        "ab".repeat(32),
        false,
    )

    @Test
    fun `poll retries stale revisions and returns the action result`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        `when`(engine.beginPoll()).thenReturn(PollToken(1, 1))
        `when`(client.fetch(enrollment)).thenReturn(RemindersFetch.Unavailable)
        `when`(engine.applyPoll(PollToken(1, 1), RemindersFetch.Unavailable))
            .thenReturn(PollApplyResult.STALE_REVISION)
        `when`(engine.takeRunnableActions()).thenReturn(emptyList())
        var polls = 0
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { enrollment },
            isListening = { true },
            monotonicClock = { polls++ * 1_000L },
        )

        assertTrue(sync.poll())

        verify(engine, times(3)).beginPoll()
        verify(client, times(3)).fetch(enrollment)
        verify(engine, times(3)).applyPoll(PollToken(1, 1), RemindersFetch.Unavailable)
        verify(engine, times(3)).takeRunnableActions()
    }

    @Test
    fun `quick check stops after three stale revisions`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        `when`(engine.beginPoll()).thenReturn(PollToken(1, 1))
        `when`(client.fetch(enrollment, 3_000)).thenReturn(RemindersFetch.Unavailable)
        `when`(engine.applyPoll(PollToken(1, 1), RemindersFetch.Unavailable))
            .thenReturn(PollApplyResult.STALE_REVISION)
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { enrollment },
            isListening = { false },
            monotonicClock = { 0L },
        )

        sync.quickCheck(key)

        verify(engine, times(3)).beginPoll()
        verify(client, times(3)).fetch(enrollment, 3_000)
        verify(engine, times(3)).applyPoll(PollToken(1, 1), RemindersFetch.Unavailable)
    }

    @Test
    fun `quick check with an expired deadline does not poll or fetch`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        var calls = 0
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { enrollment },
            isListening = { false },
            monotonicClock = {
                calls++
                if (calls == 1) 0L else 10_000L
            },
        )

        sync.quickCheck(key)

        verifyNoInteractions(engine)
        verifyNoInteractions(client)
    }

    @Test
    fun `quick check without enrollment never polls or fetches`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { null },
            isListening = { false },
        )

        sync.quickCheck(key)
        sync.safeQuickCheck(key)

        verifyNoInteractions(engine)
        verifyNoInteractions(client)
    }

    @Test
    fun `poll and drain without enrollment return false without touching collaborators`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { null },
        )

        assertFalse(sync.poll())
        assertFalse(sync.drainActions())

        verifyNoInteractions(engine)
        verifyNoInteractions(client)
    }

    @Test
    fun `local alarm without enrollment still reaches the engine but never the client`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { null },
            isListening = { false },
        )

        deliverLocalAlarmLikeRuntime(engine, sync, key)

        verify(engine).onLocalAlarm(key)
        verifyNoInteractions(client)
    }

    @Test
    fun `quick check contains engine failures and does not fetch`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        `when`(engine.beginPoll()).thenThrow(IllegalStateException("engine"))
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { enrollment },
            isListening = { false },
        )

        sync.quickCheck(key)

        verify(engine).beginPoll()
        verifyNoInteractions(client)
    }

    @Test
    fun `safe quick check catches a listening failure`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { enrollment },
            isListening = { throw IllegalStateException("listen") },
        )

        sync.safeQuickCheck(key)

        verifyNoInteractions(engine)
        verifyNoInteractions(client)
    }

    @Test
    fun `safe poll and drain contain engine failures`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        `when`(engine.beginPoll()).thenThrow(IllegalStateException("poll"))
        `when`(engine.takeRunnableActions()).thenThrow(IllegalStateException("drain"))
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { enrollment },
        )

        assertFalse(sync.safePoll())
        assertFalse(sync.safeDrainActions())

        verify(engine).beginPoll()
        verify(engine).takeRunnableActions()
        verifyNoInteractions(client)
    }

    @Test
    fun `local alarm delivery contains an engine failure`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        doThrow(IllegalStateException("alarm")).`when`(engine).onLocalAlarm(key)
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { enrollment },
        )

        deliverLocalAlarmLikeRuntime(engine, sync, key)

        verify(engine).onLocalAlarm(key)
        verifyNoInteractions(client)
    }

    @Test
    fun `drain actions maps a throwing client action to retry`() {
        val engine = mock(ReminderEngine::class.java)
        val client = mock(CoreRemindersClient::class.java)
        val pending = PendingAction(key, ReminderActionType.VISTO, queuedAtMillis = 0)
        `when`(engine.takeRunnableActions()).thenReturn(listOf(pending), emptyList())
        `when`(client.visto(enrollment, "a")).thenThrow(IllegalStateException("action"))
        val sync = ReminderSync(
            engine = engine,
            client = client,
            enrollment = { enrollment },
        )

        assertTrue(sync.drainActions())

        verify(engine, times(2)).takeRunnableActions()
        verify(engine).onActionOutcome(pending, ReminderActionOutcome.Retry)
        verify(client).visto(enrollment, "a")
    }
}
