package app.tsukumo.live.reminders

import kotlin.math.PI
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Tono generado por la app, sin muestras de terceros. El recordatorio es un
 * tono corto; alarma y temporizador usan un patrón de pitido y silencio que se
 * repite en el reproductor.
 */
object ReminderTone {
    const val SAMPLE_RATE_HZ = 48_000
    const val RECORDATORIO_MS = 600
    const val ALARM_TONE_MS = 600
    const val ALARM_GAP_MS = 600
    const val RECORDATORIO_HZ = 880.0
    const val ALARM_HZ = 660.0
    const val PEAK = 0.8

    fun pcm16(tipo: ReminderType): ShortArray = when (tipo) {
        ReminderType.RECORDATORIO -> tone(RECORDATORIO_MS, RECORDATORIO_HZ)
        ReminderType.ALARMA,
        ReminderType.TEMPORIZADOR,
        -> tone(ALARM_TONE_MS, ALARM_HZ) + tone(ALARM_GAP_MS, 0.0)
    }

    fun sampleCount(durationMs: Int): Int =
        (durationMs.toLong() * SAMPLE_RATE_HZ / 1000L).toInt()

    fun durationMs(tipo: ReminderType): Int = when (tipo) {
        ReminderType.RECORDATORIO -> RECORDATORIO_MS
        ReminderType.ALARMA,
        ReminderType.TEMPORIZADOR,
        -> ALARM_TONE_MS + ALARM_GAP_MS
    }

    private fun tone(durationMs: Int, frequencyHz: Double): ShortArray {
        val count = sampleCount(durationMs)
        val pcm = ShortArray(count)
        if (frequencyHz <= 0.0) return pcm
        val fade = sampleCount(5).coerceAtMost(count / 2)
        val amplitude = PEAK * Short.MAX_VALUE
        for (i in 0 until count) {
            val envelope = when {
                fade == 0 -> 1.0
                i < fade -> i.toDouble() / fade
                i >= count - fade -> (count - 1 - i).toDouble() / fade
                else -> 1.0
            }
            val theta = 2.0 * PI * frequencyHz * i / SAMPLE_RATE_HZ
            pcm[i] = (sin(theta) * amplitude * envelope)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return pcm
    }
}

/**
 * Volumen creciente para alarma y temporizador durante los 10 min que suena.
 * Con una conversación abierta se queda bajito.
 */
object ReminderVolume {
    const val MAX_MS = 600_000L
    const val START = 0.2f
    const val QUIET_CAP = 0.35f

    fun gain(elapsedMs: Long, quiet: Boolean): Float {
        val clamped = elapsedMs.coerceIn(0L, MAX_MS)
        val progress = clamped.toFloat() / MAX_MS.toFloat()
        val rising = START + (1f - START) * progress
        return if (quiet) min(rising, QUIET_CAP) else rising
    }

    fun singleToneGain(quiet: Boolean): Float = if (quiet) QUIET_CAP else 0.8f
}
