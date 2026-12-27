package app.tsukumo.live.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ReconnectBackoffTest {
    @Test
    fun `backoff doubles until the cap and resets after a successful connect`() {
        val backoff = ReconnectBackoff()
        assertEquals(
            listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L),
            List(7) { backoff.nextDelayMs() },
        )
        backoff.reset()
        assertEquals(1_000L, backoff.nextDelayMs())
    }

    @Test
    fun `reconnect backoff validates bounds and caps on overflow`() {
        assertThrows(IllegalArgumentException::class.java) { ReconnectBackoff(initialMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { ReconnectBackoff(initialMs = 10, capMs = 9) }
        assertThrows(IllegalArgumentException::class.java) { ReconnectBackoff(multiplier = 1) }

        val custom = ReconnectBackoff(initialMs = 5, capMs = 17, multiplier = 3)
        assertEquals(listOf(5L, 15L, 17L, 17L), List(4) { custom.nextDelayMs() })
        custom.reset()
        assertEquals(5L, custom.nextDelayMs())

        val huge = ReconnectBackoff(
            initialMs = Long.MAX_VALUE / 2 + 1,
            capMs = Long.MAX_VALUE,
            multiplier = 2,
        )
        assertEquals(Long.MAX_VALUE / 2 + 1, huge.nextDelayMs())
        assertEquals(Long.MAX_VALUE, huge.nextDelayMs())
    }
}
