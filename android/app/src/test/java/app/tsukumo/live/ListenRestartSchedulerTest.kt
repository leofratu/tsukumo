package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListenRestartSchedulerTest {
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

        fun runScheduled() {
            scheduled.toList().forEach { it.run() }
        }
    }

    @Test
    fun `cancel removes the pending restart from the same poster that scheduled it`() {
        val poster = FakePoster()
        var starts = 0
        val scheduler = ListenRestartScheduler(poster, canStart = { true }, start = { starts++ })

        scheduler.schedule(5_000)
        assertTrue(scheduler.pending)
        assertEquals(listOf(5_000L), poster.delays)

        scheduler.cancel()
        assertFalse(scheduler.pending)
        poster.runScheduled()

        assertEquals(0, starts)
    }

    @Test
    fun `the delayed callback starts once when the service may still listen`() {
        val poster = FakePoster()
        var starts = 0
        val scheduler = ListenRestartScheduler(poster, canStart = { true }, start = { starts++ })

        scheduler.schedule(1_000)
        poster.runScheduled()

        assertEquals(1, starts)
        assertFalse(scheduler.pending)
    }

    @Test
    fun `a destroyed service never opens the detector from the delayed callback`() {
        val poster = FakePoster()
        var destroyed = false
        var starts = 0
        val scheduler = ListenRestartScheduler(
            poster,
            canStart = { !destroyed },
            start = { starts++ },
        )

        scheduler.schedule(0)
        destroyed = true
        poster.runScheduled()

        assertEquals(0, starts)
        assertFalse(scheduler.pending)
    }

    @Test
    fun `scheduling twice replaces the pending callback instead of stacking it`() {
        val poster = FakePoster()
        var starts = 0
        val scheduler = ListenRestartScheduler(poster, canStart = { true }, start = { starts++ })

        scheduler.schedule(1_000)
        scheduler.schedule(2_000)
        assertEquals(1, poster.scheduled.size)
        assertEquals(2_000L, poster.delays.last())
        poster.runScheduled()

        assertEquals(1, starts)
    }

    @Test
    fun `when listening no longer applies the callback gives up instead of starting`() {
        val poster = FakePoster()
        var starts = 0
        var gaveUp = 0
        val scheduler = ListenRestartScheduler(
            poster,
            canStart = { false },
            start = { starts++ },
            onGiveUp = { gaveUp++ },
        )

        scheduler.schedule(5_000)
        poster.runScheduled()

        assertEquals(0, starts)
        assertEquals(1, gaveUp)
        assertFalse(scheduler.pending)
    }
}
