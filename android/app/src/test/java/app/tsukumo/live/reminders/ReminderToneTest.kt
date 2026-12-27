package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ReminderToneTest {
    @Test
    fun `the generated tones are not silent and start and end near zero`() {
        for (tipo in ReminderType.values()) {
            val pcm = ReminderTone.pcm16(tipo)
            assertTrue("$tipo vacío", pcm.size > ReminderTone.SAMPLE_RATE_HZ / 2)
            assertTrue("$tipo mudo", pcm.maxOf { abs(it.toInt()) } > 1000)
            assertTrue("$tipo clic al inicio", abs(pcm.first().toInt()) < 200)
            assertTrue("$tipo clic al final", abs(pcm.last().toInt()) < 200)
        }
    }

    @Test
    fun `the alarm pattern is longer than the single reminder tone`() {
        assertTrue(
            ReminderTone.pcm16(ReminderType.ALARMA).size >
                ReminderTone.pcm16(ReminderType.RECORDATORIO).size,
        )
    }

    @Test
    fun `the alarm volume rises and is capped quietly during a conversation`() {
        val start = ReminderVolume.gain(elapsedMs = 0, quiet = false)
        val middle = ReminderVolume.gain(elapsedMs = 300_000, quiet = false)
        val end = ReminderVolume.gain(elapsedMs = 600_000, quiet = false)
        assertTrue(start < middle)
        assertTrue(middle < end)
        assertEquals(end, ReminderVolume.gain(elapsedMs = 900_000, quiet = false))

        val quiet = ReminderVolume.gain(elapsedMs = 600_000, quiet = true)
        assertTrue(quiet <= ReminderVolume.QUIET_CAP)
        assertTrue(quiet < end)
    }
}
