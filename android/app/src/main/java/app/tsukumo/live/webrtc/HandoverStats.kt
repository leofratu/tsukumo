package app.tsukumo.live.webrtc

data class HandoverStats(
    val sampleRate: Int,
    val warmupFramesSent: Int,
    val drainFramesSent: Int,
    val drainSamplesSent: Int,
    val drainBytesSent: Int,
    val drainSha256: String,
    val drainDurationMs: Double,
    val maxDrainPacingJitterMs: Double,
    val unexpectedLiveReadsDuringDrain: Int,
    val handoverZeroReadFrames: Int,
    val handoverDurationMs: Double,
    val detectorStopDurationMs: Double,
    val detectorReadChunkBytes: Int,
    val liveFramesSent: Int,
    val liveSamplesSent: Int,
    val liveBytesSent: Int,
    val liveSha256: String,
    val livePrefixSha256: String,
    val livePrefixSamples: Int,
    val liveDurationMs: Double,
    val livePeakRms: Double,
    val speakerUnmutedAtLiveFrame: Int,
    val speakerUnmuteDelayActualMs: Double,
    val combinedSha256: String,
    val drainMode: String,
    val ringFramesSent: Int,
    val ringBytesSent: Int,
    val ringSha256: String,
    val ringBytesDropped: Int,
    /** Bytes descartados del principio (lo mas viejo); con ritmo debe ser 0. */
    val ringBytesDroppedStart: Int,
    /** Bytes descartados del final (lo posterior a lo conservado). */
    val ringBytesDroppedEnd: Int,
    /** Bytes que el escritor ni siquiera guardó para no pisar la ventana de la palabra clave. */
    val ringWriterDroppedBytes: Long,
    val ringOverrunBytes: Long,
    /** Bytes aun en el anillo justo despues de parar el detector. Salen antes del audio en vivo, solapados con la apertura. */
    val ringResidualBytes: Int,
    val ringBytesAddedDuringStop: Int,
    /** Bytes de residual que salieron por el callback (sin el relleno de ceros). */
    val residualBytesSent: Int,
    /** Bytes de residual descartados: cola de solape llena (lo mas viejo) o cola impar que no forma una muestra. */
    val residualBytesDropped: Int,
    /** Bytes de audio en vivo puestos detras del residual mientras la cola de solape no estaba vacia. */
    val liveBytesQueued: Int,
    /** Bytes de audio en vivo descartados porque la cola seguia llena y ya no quedaba residual. */
    val liveBytesDropped: Int,
    /** Bytes de silencio del anillo que se saltaron durante el vaciado. */
    val ringSilenceSkippedBytes: Int,
    /** Duracion en ms del silencio saltado. */
    val ringSilenceSkippedMs: Double,
    /** Audio del anillo enviado por segundo de reloj (multiplica el tiempo real). */
    val ringDrainSpeed: Double,
    /** true si el tope de [HandoverFeeder.DEFAULT_RING_DRAIN_CAP_MS] corto el vaciado y descarto lo que quedaba. */
    val ringDrainCapped: Boolean,
    /** Nivel de referencia de la voz del dueño en dBFS; NaN si no se midio. */
    val ringVoiceReferenceDb: Double,
    /** Piso de ruido medido en dBFS; NaN si no se midio. */
    val ringNoiseFloorDb: Double,
    val failureReason: String?,
) {
    /** Cota superior en ms de la lectura en vuelo del detector interrumpida al parar. */
    val detectorInFlightReadMaxMs: Double
        get() {
            val bytesPerMs = (sampleRate * 2) / 1000.0
            return if (bytesPerMs > 0.0) detectorReadChunkBytes / bytesPerMs else 0.0
        }
}
