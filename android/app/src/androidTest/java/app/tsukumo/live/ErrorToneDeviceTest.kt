package app.tsukumo.live

import android.media.AudioManager
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * El sonido de error se construye sobre el flujo de música. Un flujo de
 * notificaciones a cero silenciaría el aviso; el de música sigue el volumen
 * general del dispositivo. No reproduce el tono: la tablet es compartida y
 * no se hace sonar nada por el altavoz.
 */
class ErrorToneDeviceTest {
    @Test
    fun `the error tone uses the media stream`() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = context.getSystemService(AudioManager::class.java)
        assertEquals(AudioManager.STREAM_MUSIC, ErrorTone.STREAM)
        assertTrue(audio.getStreamMaxVolume(ErrorTone.STREAM) > 0)
    }
}
