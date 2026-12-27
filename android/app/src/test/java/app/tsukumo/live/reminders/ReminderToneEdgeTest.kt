package app.tsukumo.live.reminders

import org.junit.Assert.assertEquals
import org.junit.Test

class ReminderToneEdgeTest {
    @Test
    fun `tone durations and single tone gains follow the reminder type`() {
        assertEquals(ReminderTone.RECORDATORIO_MS, ReminderTone.durationMs(ReminderType.RECORDATORIO))
        assertEquals(
            ReminderTone.ALARM_TONE_MS + ReminderTone.ALARM_GAP_MS,
            ReminderTone.durationMs(ReminderType.ALARMA),
        )
        assertEquals(
            ReminderTone.ALARM_TONE_MS + ReminderTone.ALARM_GAP_MS,
            ReminderTone.durationMs(ReminderType.TEMPORIZADOR),
        )
        assertEquals(
            ReminderTone.sampleCount(ReminderTone.RECORDATORIO_MS),
            ReminderTone.pcm16(ReminderType.RECORDATORIO).size,
        )
        assertEquals(ReminderVolume.QUIET_CAP, ReminderVolume.singleToneGain(quiet = true), 0.0001f)
        assertEquals(0.8f, ReminderVolume.singleToneGain(quiet = false), 0.0001f)
    }
}
