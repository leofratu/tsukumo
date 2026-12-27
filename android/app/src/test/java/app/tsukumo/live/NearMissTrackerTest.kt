package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Un intento de conversación que falla antes del traspaso deja en el anillo lo
 * dicho durante el intento. Hasta que cuatro segundos de audio nuevo no lo
 * sobrescriban, ningún clip puede salir de ahí.
 */
class NearMissTrackerTest {
    @Test
    fun `clips are blocked until four seconds after the session closed`() {
        val tracker = NearMissTracker()
        tracker.onSessionOpened()
        assertFalse(tracker.allowsClip(1_000L))
        tracker.onSessionClosed(1_000L)
        assertFalse(tracker.allowsClip(4_999L))
        assertTrue(tracker.allowsClip(5_000L))
        assertTrue(tracker.allowsClip(9_000L))
    }

    @Test
    fun `no clip is written while any part of a conversation owns the microphone`() {
        assertFalse(
            NearMissClip.conversationBlocks(
                detectorSuppressedForLive = false,
                liveSessionActive = false,
                deliveryActive = false,
            ),
        )
        assertTrue(
            NearMissClip.conversationBlocks(
                detectorSuppressedForLive = true,
                liveSessionActive = false,
                deliveryActive = false,
            ),
        )
        assertTrue(
            NearMissClip.conversationBlocks(
                detectorSuppressedForLive = false,
                liveSessionActive = true,
                deliveryActive = false,
            ),
        )
        assertTrue(
            NearMissClip.conversationBlocks(
                detectorSuppressedForLive = false,
                liveSessionActive = false,
                deliveryActive = true,
            ),
        )
    }

    @Test
    fun `opening a session discards the episode in progress`() {
        val tracker = NearMissTracker()
        assertNull(tracker.observe(0.7f, activated = false, nowElapsed = 10L))
        tracker.onSessionOpened()
        tracker.onSessionClosed(100L)
        // Sin el reinicio al abrir, el episodio anterior saldría al cerrar.
        assertNull(tracker.end(5_000L))
    }

    @Test
    fun `observations during the quiet window never produce an episode`() {
        val tracker = NearMissTracker()
        tracker.onSessionClosed(100L)
        assertNull(tracker.observe(0.7f, activated = false, nowElapsed = 200L))
        assertNull(tracker.observe(0.2f, activated = false, nowElapsed = 300L))
        assertNull(tracker.observe(0.9f, activated = false, nowElapsed = 4_099L))
        assertNull(tracker.end(4_099L))
        assertNull(tracker.observe(0.7f, activated = false, nowElapsed = 4_100L))
        assertEquals(0.7f, tracker.end(4_200L)!!, 0.0001f)
    }

    @Test
    fun `the ten second interval is measured with the monotonic clock`() {
        var now = 5_000L
        val throttle = NearMissThrottle({ now })
        assertTrue(throttle.tryAccept())
        now += 9_999
        assertFalse(throttle.tryAccept())
        // Un rechazo no alarga la espera.
        now = 5_000L + NearMissClip.MIN_INTERVAL_MS
        assertTrue(throttle.tryAccept())
        now += 1
        assertFalse(throttle.tryAccept())
    }
}
