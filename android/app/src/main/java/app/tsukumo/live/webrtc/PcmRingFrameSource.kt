package app.tsukumo.live.webrtc

import app.tsukumo.live.anillo.PcmRingBuffer

/**
 * Fuente de tramas sobre [PcmRingBuffer] para [HandoverFeeder].
 *
 * - [fromTail] abre el cursor de inmediato (en el instante de la palabra clave)
 *   para incluir el pre-roll de 1500 ms y todo lo que el detector grabe mientras
 *   WebRTC negocia y conecta. Tambien captura, en ese mismo instante, la
 *   referencia de voz (ultimos 1,2 s) y el piso de ruido (hasta 4 s) para el
 *   salto de silencios; el feeder solo los usa si [HandoverFeeder] tiene el
 *   ritmo encendido.
 * - [fromOldest] abre el cursor desde el byte mas antiguo del anillo (hoy solo
 *   lo usan las pruebas) y no trae ventanas de medicion.
 */
class PcmRingFrameSource private constructor(
    private val ring: PcmRingBuffer,
    private val cursorProvider: () -> PcmRingBuffer.DrainCursor,
    private val reference: ByteArray = ByteArray(0),
    private val noiseFloor: ByteArray = ByteArray(0),
) : HandoverFeeder.RingFrameSource {
    private val cursor: PcmRingBuffer.DrainCursor by lazy(cursorProvider)

    override val referencePcm: ByteArray get() = reference

    override val noiseFloorPcm: ByteArray get() = noiseFloor

    override val capacityBytes: Int get() = ring.capacity

    override fun bufferedBytes(): Int = cursor.bufferedBytes()

    override fun overrunBytes(): Long = cursor.overrunBytes()

    override fun writerDroppedBytes(): Long = ring.writerDroppedBytes

    /** Libera la proteccion de este cursor; el anillo vuelve a sobrescribir. */
    fun releaseProtection() {
        cursor.releaseProtection()
    }

    override fun dropOldest(bytes: Int): Int = cursor.dropOldest(bytes)

    override fun poll(dest: ByteArray): Boolean = cursor.poll(dest)

    override fun pollUpTo(dest: ByteArray, maxBytes: Int): Int = cursor.pollUpTo(dest, maxBytes)

    companion object {
        /**
         * Abre el cursor de inmediato a [preRollBytes] antes de la cabeza actual
         * del anillo. Debe llamarse en el instante en que dispara la palabra clave.
         */
        fun fromTail(
            ring: PcmRingBuffer,
            preRollBytes: Int = PcmRingBuffer.WAKE_PRE_ROLL_BYTES,
        ): PcmRingFrameSource {
            val opened = ring.openDrainCursorFromTail(preRollBytes)
            // Las ventanas se toman en el instante de la palabra clave, antes
            // de que el cursor consuma nada: el audio viejo sigue en el anillo.
            val reference = ring.copyTailPcm(RingSilenceSkipper.referenceWindowBytes())
            val noiseFloor = ring.copyTailPcm(RingSilenceSkipper.noiseFloorWindowBytes())
            return PcmRingFrameSource(ring, { opened }, reference, noiseFloor)
        }

        /** Abre el cursor al empezar a leer, desde el byte mas antiguo del anillo. */
        fun fromOldest(ring: PcmRingBuffer): PcmRingFrameSource =
            PcmRingFrameSource(ring, { ring.openDrainCursor() })
    }
}
