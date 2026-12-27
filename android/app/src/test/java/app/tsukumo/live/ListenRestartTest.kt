package app.tsukumo.live

import app.tsukumo.live.escucha.RestartWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenRestartTest {
    private class FakePoster : ListenRestartScheduler.Poster {
        val scheduled = mutableListOf<Runnable>()
        val delays = mutableListOf<Long>()

        override fun postDelayed(work: Runnable, delayMillis: Long) {
            scheduled.add(work)
            delays.add(delayMillis)
        }

        override fun remove(work: Runnable) {
            scheduled.remove(work)
        }
    }

    @Test
    fun `the first restart is immediate and the wait then grows`() {
        assertEquals(0L, ListenRestart.delayMillis(0))
        val waits = (1..4).map { ListenRestart.delayMillis(it) }
        assertEquals(listOf(1_000L, 5_000L, 15_000L, 60_000L), waits)
        assertTrue(waits.zipWithNext().all { (a, b) -> b > a })
    }

    @Test
    fun `the wait is capped and negative attempts are treated as the first`() {
        assertEquals(60_000L, ListenRestart.delayMillis(5))
        assertEquals(60_000L, ListenRestart.delayMillis(99))
        assertEquals(0L, ListenRestart.delayMillis(-3))
    }

    @Test
    fun `the stable-listening timer fires once at sixty seconds on the same poster`() {
        val poster = FakePoster()
        var stable = 0
        val timer = StableListeningTimer(poster) { stable++ }

        timer.schedule()
        assertEquals(listOf(ListenRestart.STABLE_LISTENING_MS), poster.delays)
        poster.scheduled.toList().forEach { it.run() }

        assertEquals(1, stable)
    }

    @Test
    fun `scheduling the stable timer twice never stacks two callbacks`() {
        val poster = FakePoster()
        var stable = 0
        val timer = StableListeningTimer(poster) { stable++ }

        timer.schedule()
        timer.schedule()
        assertEquals(1, poster.scheduled.size)
        poster.scheduled.toList().forEach { it.run() }

        assertEquals(1, stable)
    }

    @Test
    fun `a cancelled stable timer never clears the counter`() {
        val poster = FakePoster()
        var stable = 0
        val timer = StableListeningTimer(poster) { stable++ }

        timer.schedule()
        timer.cancel()
        poster.scheduled.toList().forEach { it.run() }

        assertEquals(0, stable)
    }

    @Test
    fun `the microphone opens only when no detector, WebRTC or delivery owns it`() {
        assertTrue(ListenGate.canOpenMicrophone(false, false, false))
        assertFalse(ListenGate.canOpenMicrophone(true, false, false))
        assertFalse(ListenGate.canOpenMicrophone(false, true, false))
        // A wake-word delivery has the microphone before the live state leaves
        // IDLE: the WebRTC object already exists while the off-session still
        // reports idle.
        assertFalse(ListenGate.canOpenMicrophone(false, false, true))
    }

    @Test
    fun `a start deferred by a closing live session resumes exactly once at idle`() {
        val idle = IdleResume()
        assertFalse(idle.pending)
        idle.defer()
        assertTrue(idle.pending)

        assertTrue(idle.consume())
        assertFalse(idle.pending)
        assertFalse("a second IDLE must not open a microphone nobody asked for", idle.consume())
    }

    @Test
    fun `a dropped request stops the service instead of leaving it foreground without microphone`() {
        // A deferred start whose request was cancelled meanwhile must stop:
        // a foreground service with no detector is a zombie.
        assertEquals(
            IdleResumeAction.Result.STOP,
            IdleResumeAction.afterIdle(
                pending = true,
                serviceDestroyed = false,
                listeningRequested = false,
                otherOwnerActive = false,
            ),
        )
        assertEquals(
            IdleResumeAction.Result.RESUME,
            IdleResumeAction.afterIdle(
                pending = true,
                serviceDestroyed = false,
                listeningRequested = true,
                otherOwnerActive = false,
            ),
        )
        assertEquals(
            IdleResumeAction.Result.WAIT,
            IdleResumeAction.afterIdle(
                pending = true,
                serviceDestroyed = false,
                listeningRequested = true,
                otherOwnerActive = true,
            ),
        )
        assertEquals(
            IdleResumeAction.Result.NOTHING,
            IdleResumeAction.afterIdle(
                pending = false,
                serviceDestroyed = false,
                listeningRequested = false,
                otherOwnerActive = false,
            ),
        )
        assertEquals(
            IdleResumeAction.Result.NOTHING,
            IdleResumeAction.afterIdle(
                pending = true,
                serviceDestroyed = true,
                listeningRequested = false,
                otherOwnerActive = false,
            ),
        )
    }

    @Test
    fun `giving up clears the restart marker before the service stops`() {
        val wait = RestartWait()
        wait.markPending()
        assertTrue(wait.pending)

        var stopped = 0
        wait.giveUp { stopped++ }

        assertFalse(wait.pending)
        assertEquals(1, stopped)
    }

    @Test
    fun `idle resume and restart wait markers can be cancelled and cleared`() {
        val idle = IdleResume()
        idle.defer()
        idle.cancel()
        assertFalse(idle.pending)
        assertFalse(idle.consume())

        val wait = RestartWait()
        wait.markPending()
        wait.clear()
        assertFalse(wait.pending)
    }

    @Test
    fun `a foreground refusal applies its plan in order`() {
        val calls = mutableListOf<String>()
        ListenStop.apply(
            plan = ListenStop.foregroundDenied(),
            showNotice = { calls.add("notice") },
            report = { running -> calls.add("report=$running") },
            stop = { calls.add("stop") },
        )
        assertEquals(listOf("notice", "report=false", "stop"), calls)
    }
}
