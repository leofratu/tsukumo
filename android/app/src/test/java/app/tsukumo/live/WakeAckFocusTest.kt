package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeAckFocusTest {
    @Test
    fun `an overlapping play keeps focus when a new request would be refused`() {
        val focus = FakeFocus()
        val playback = FakePlayback()
        val scheduler = ManualScheduler()
        val session = session(scheduler, focus, playback)

        session.play()
        focus.grant = false
        session.play()

        assertEquals(1, focus.requests)
        assertEquals(0, focus.abandons)
        assertEquals(2, playback.plays)
        assertTrue(session.holding)
        assertEquals(WakeAckFocus.HOLD_MS, scheduler.delayMs)
        assertEquals(250L, scheduler.delayMs)
    }

    @Test
    fun `a refused focus request still plays and holds nothing`() {
        val focus = FakeFocus().apply { grant = false }
        val playback = FakePlayback()
        val scheduler = ManualScheduler()
        val session = session(scheduler, focus, playback)

        session.play()

        assertEquals(1, focus.requests)
        assertEquals(0, focus.abandons)
        assertEquals(1, playback.plays)
        assertFalse(session.holding)
        assertNull(scheduler.pending)
    }

    @Test
    fun `a playback failure abandons focus and leaves no timer`() {
        val focus = FakeFocus()
        val playback = FakePlayback()
        val scheduler = ManualScheduler()
        val session = session(scheduler, focus, playback)
        val failure = RuntimeException("audio track")

        session.play()
        playback.error = failure
        val thrown = assertThrows(RuntimeException::class.java) { session.play() }

        assertSame(failure, thrown)
        assertEquals(1, focus.requests)
        assertEquals(1, focus.abandons)
        assertEquals(2, playback.plays)
        assertFalse(session.holding)
        assertNull(scheduler.pending)
    }

    @Test
    fun `release drops focus and a late timer does not abandon again`() {
        val focus = FakeFocus()
        val scheduler = ManualScheduler()
        val session = session(scheduler, focus, FakePlayback())

        session.play()
        val stale = scheduler.pending!!
        session.release()

        assertFalse(session.holding)
        assertEquals(1, focus.abandons)
        assertNull(scheduler.pending)
        stale()
        session.release()
        assertEquals(1, focus.abandons)
        assertFalse(session.holding)
    }

    private fun session(
        scheduler: ManualScheduler,
        focus: FakeFocus,
        playback: FakePlayback,
    ) = WakeAckFocus(scheduler, focus, playback)

    private class ManualScheduler : WakeAckFocus.Scheduler {
        var pending: (() -> Unit)? = null
        var delayMs: Long? = null

        override fun schedule(delayMs: Long, callback: () -> Unit) {
            this.delayMs = delayMs
            pending = callback
        }

        override fun cancel() {
            pending = null
        }
    }

    private class FakeFocus : WakeAckFocus.FocusClient {
        var grant = true
        var requests = 0
        var abandons = 0

        override fun request(): Boolean {
            requests++
            return grant
        }

        override fun abandon() {
            abandons++
        }
    }

    private class FakePlayback : WakeAckFocus.Playback {
        var plays = 0
        var error: RuntimeException? = null

        override fun play() {
            plays++
            error?.let { throw it }
        }
    }

    @Test
    fun `play after release does nothing`() {
        val focus = FakeFocus()
        val scheduler = ManualScheduler()
        val playback = FakePlayback()
        val session = session(scheduler, focus, playback)

        session.play()
        session.release()
        session.play()
        assertEquals(1, playback.plays)
        assertEquals(1, focus.requests)
        assertNull(scheduler.pending)
    }

    @Test
    fun `a stale timer cannot abandon a newer play`() {
        val focus = FakeFocus()
        val scheduler = ManualScheduler()
        val playback = FakePlayback()
        val session = session(scheduler, focus, playback)

        session.play()
        val firstTimer = scheduler.pending!!
        session.play()
        val secondTimer = scheduler.pending!!
        assertTrue(firstTimer !== secondTimer)
        firstTimer()
        assertEquals(0, focus.abandons)
        assertTrue(session.holding)
        secondTimer()
        assertEquals(1, focus.abandons)
        assertFalse(session.holding)
    }

    @Test
    fun `releasing refused focus does not abandon what was never held`() {
        val focus = FakeFocus().apply { grant = false }
        val session = session(ManualScheduler(), focus, FakePlayback())
        session.play()
        session.release()
        assertEquals(0, focus.abandons)
        assertFalse(session.holding)
    }
}
