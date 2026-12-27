package app.tsukumo.live

import android.media.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeAckStartupTest {
    @Test
    fun `a static track can be loaded before it has data and played only after`() {
        assertTrue(WakeAckTrackGate.canLoad(AudioTrack.STATE_NO_STATIC_DATA))
        assertTrue(WakeAckTrackGate.canLoad(AudioTrack.STATE_INITIALIZED))
        assertFalse(WakeAckTrackGate.canLoad(AudioTrack.STATE_UNINITIALIZED))
        assertFalse(WakeAckTrackGate.canPlay(AudioTrack.STATE_NO_STATIC_DATA))
        assertFalse(WakeAckTrackGate.canPlay(AudioTrack.STATE_UNINITIALIZED))
        assertTrue(WakeAckTrackGate.canPlay(AudioTrack.STATE_INITIALIZED))
    }

    @Test
    fun `listening continues when the acknowledgement cannot be created`() {
        val failure = IllegalStateException("wake ack track did not initialise")
        val opened = openWakeAck<String> { throw failure }
        var logged: RuntimeException? = null

        val tone = opened.playerOrNull { logged = it }

        assertTrue(opened is WakeAckOpen.Missing)
        assertSame(failure, logged)
        assertNull(tone)
        assertFalse(opened.abortsListening)
    }

    @Test
    fun `a built acknowledgement is kept and still does not abort`() {
        val opened = openWakeAck { "tone" }

        assertEquals("tone", opened.playerOrNull { error("a ready tone must not be logged") })
        assertFalse(opened.abortsListening)
    }
}
