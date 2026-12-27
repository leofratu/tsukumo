package app.tsukumo.live.webrtc

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Ganancia fija y limitador suave para el audio que sale del anillo del
 * detector (anillo y residual), nunca para el audio en vivo.
 *
 * El anillo usa `VOICE_RECOGNITION`, que entrega la voz del dueno unos 15 dB
 * mas baja que `VOICE_COMMUNICATION`. Se compensa con [FIXED_GAIN_DB].
 *
 * [softLimit] no tiene memoria: por debajo del codo la senal es lineal y por
 * encima se comprime con `tanh` hasta [CEILING]. Al no recordar el pico
 * anterior no hay bombeo ni recuperacion que tape la voz que sigue al tono, y
 * la salida nunca pasa de [CEILING] de escala completa: no hay recorte duro ni
 * desborde de 16 bits. Es una funcion pura: mismas muestras, mismo resultado.
 */
object RingAudioGain {
    const val FIXED_GAIN_DB = 15.0

    private const val FULL_SCALE = 32767.0

    /** Techo del limitador como fraccion de escala completa. */
    private const val CEILING = 0.95

    /** Hasta aqui la senal queda lineal; arriba empieza la compresion suave. */
    private const val KNEE = 0.7

    /**
     * Copia [input] (PCM16 little-endian) en [output] con la ganancia y el
     * limitador aplicados. [output] debe medir lo mismo que [input] y puede ser
     * el mismo arreglo.
     */
    fun applyGain(
        input: ByteArray,
        output: ByteArray = ByteArray(input.size),
        gainDb: Double = FIXED_GAIN_DB,
    ): ByteArray {
        require(gainDb >= 0.0) { "gainDb debe ser no negativo" }
        require(output.size == input.size) {
            "output (${output.size} bytes) debe medir lo mismo que input (${input.size} bytes)"
        }
        if (gainDb == 0.0) {
            // Sin ganancia no se toca la senal: pasa identica bit a bit, sin
            // limitador ni redondeo, tambien por encima del codo.
            input.copyInto(output)
            return output
        }
        val gain = 10.0.pow(gainDb / 20.0)
        var i = 0
        while (i + 1 < input.size) {
            val lo = input[i].toInt() and 0xFF
            val hi = input[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            val normalized = sample / FULL_SCALE
            val limited = softLimit(abs(normalized) * gain)
            val magnitude = (limited * FULL_SCALE).roundToInt()
            val signed = if (normalized < 0.0) -magnitude else magnitude
            val clamped = signed.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output[i] = (clamped and 0xFF).toByte()
            output[i + 1] = ((clamped shr 8) and 0xFF).toByte()
            i += 2
        }
        if (i < input.size) output[i] = input[i]
        return output
    }

    private fun softLimit(value: Double): Double {
        if (value <= KNEE) return value
        val span = CEILING - KNEE
        return KNEE + span * tanh((value - KNEE) / span)
    }
}
