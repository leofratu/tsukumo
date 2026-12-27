package app.tsukumo.live

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * El pitido de error no puede depender del volumen de notificaciones: se oye
 * por el flujo de música, que es el que el dueño controla con el volumen
 * general del dispositivo.
 */
class ErrorToneTest {
    @Test
    fun `the error tone uses the media stream, not notifications`() {
        assertEquals(AudioManager.STREAM_MUSIC, ErrorTone.STREAM)
        assertNotEquals(AudioManager.STREAM_NOTIFICATION, ErrorTone.STREAM)
    }
}
