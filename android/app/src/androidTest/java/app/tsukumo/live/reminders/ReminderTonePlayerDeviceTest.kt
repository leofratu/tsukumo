package app.tsukumo.live.reminders

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reproductor real sobre AudioTrack. El JVM no puede crear un AudioTrack ni
 * tocar el flujo de alarma del dispositivo. Todo se detiene en `finally`.
 */
class ReminderTonePlayerDeviceTest {
    private fun context(): Context =
        InstrumentationRegistry.getInstrumentation().targetContext

    private class RecordingFallback : ReminderFallback {
        val plays = AtomicInteger(0)
        val stops = AtomicInteger(0)
        val quietChanges = mutableListOf<Boolean>()

        override fun play(tipo: ReminderType, quiet: Boolean) {
            plays.incrementAndGet()
        }

        override fun setQuiet(quiet: Boolean) {
            quietChanges += quiet
        }

        override fun stop() {
            stops.incrementAndGet()
        }
    }

    @Test
    fun `the reminder player uses the alarm stream and not the notification one`() {
        val ctx = context()
        val audio = ctx.getSystemService(AudioManager::class.java)
        assertEquals(AudioAttributes.USAGE_ALARM, ReminderTonePlayer.USAGE)
        assertEquals(AudioAttributes.CONTENT_TYPE_SONIFICATION, ReminderTonePlayer.CONTENT_TYPE)
        assertTrue(audio.getStreamMaxVolume(AudioManager.STREAM_ALARM) > 0)
    }

    @Test
    fun `a single reminder tone and a quiet looping alarm play and stop without throwing`() {
        val ctx = context()
        val player = ReminderTonePlayer(ctx)
        val now = System.currentTimeMillis()
        try {
            val reminder = ActiveAlert(
                key = ReminderKey("prueba-tono:${System.nanoTime()}", 1),
                tipo = ReminderType.RECORDATORIO,
                texto = "tono corto",
                quiet = false,
                startedAtMillis = now,
            )
            player.play(reminder)
            Thread.sleep(150)
            player.stop()

            val alarm = ActiveAlert(
                key = ReminderKey("prueba-tono:${System.nanoTime()}", 2),
                tipo = ReminderType.ALARMA,
                texto = "alarma",
                quiet = true,
                startedAtMillis = now,
            )
            player.play(alarm)
            Thread.sleep(1_400)
            player.setQuiet(false)
            Thread.sleep(150)
        } finally {
            player.stop()
        }
    }

    @Test
    fun `a failing AudioTrack retries and falls back to the system sound`() {
        val ctx = context()
        val attempts = AtomicInteger(0)
        val fallback = RecordingFallback()
        val player = ReminderTonePlayer(
            context = ctx,
            trackFactory = { _, _ ->
                attempts.incrementAndGet()
                throw IllegalStateException("AudioTrack de prueba no disponible")
            },
            fallback = fallback,
        )
        try {
            val alarm = ActiveAlert(
                key = ReminderKey("prueba-fallo:${System.nanoTime()}", 3),
                tipo = ReminderType.ALARMA,
                texto = "alarma con respaldo",
                quiet = true,
                startedAtMillis = System.currentTimeMillis(),
            )
            player.play(alarm)
            val deadline = System.currentTimeMillis() + 3_000
            while (fallback.plays.get() == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertTrue(attempts.get() >= 3)
            assertEquals(1, fallback.plays.get())
        } finally {
            player.stop()
        }
        assertTrue(fallback.stops.get() >= 1)
    }

    @Test
    fun `the real system fallback plays a short reminder and stops cleanly`() {
        val ctx = context()
        val fallback = RingtoneFallback(ctx)
        try {
            fallback.play(ReminderType.RECORDATORIO, true)
            Thread.sleep(50)
            fallback.setQuiet(false)
        } finally {
            fallback.stop()
        }
    }
}
