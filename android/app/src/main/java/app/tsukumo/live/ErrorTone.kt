package app.tsukumo.live

import android.media.AudioManager
import android.media.ToneGenerator

/**
 * Pitido de error del detector. Usa el flujo de música y no el de
 * notificaciones: con el volumen de notificaciones a cero el aviso seguiría
 * siendo inaudible. El flujo de música respeta el volumen general del
 * dispositivo, que el dueño sí controla.
 */
internal object ErrorTone {
    const val STREAM = AudioManager.STREAM_MUSIC
    const val VOLUME = 80
    const val TONE_MS = 180
    const val HOLD_MS = 220L

    fun play() {
        val tone = ToneGenerator(STREAM, VOLUME)
        try {
            tone.startTone(ToneGenerator.TONE_PROP_NACK, TONE_MS)
            Thread.sleep(HOLD_MS)
        } finally {
            tone.release()
        }
    }
}
