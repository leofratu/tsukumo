package app.tsukumo.live.webrtc

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.webrtc.PeerConnection
import org.webrtc.RTCStatsCollectorCallback
import org.webrtc.RTCStatsReport

/** Plazo corto para `getStats`: no puede demorar el cierre. */
private const val RTP_STATS_TIMEOUT_MS = 1_200L

/**
 * Contadores RTP de audio con un plazo corto: el cierre de la sesion no
 * espera a que el recolector de estadisticas conteste. Devuelve null si no
 * llego a tiempo; no toca el reporte.
 */
internal fun collectRtpAudioCounters(pc: PeerConnection?): RtpAudioCounters? {
    if (pc == null) return null
    val latch = CountDownLatch(1)
    val snapshot = AtomicReference<List<Map<String, Any?>>>(emptyList())
    runCatching {
        pc.getStats(object : RTCStatsCollectorCallback {
            override fun onStatsDelivered(stats: RTCStatsReport) {
                // Callback JNI: nunca deja escapar una excepcion y
                // siempre suelta la espera del cierre.
                try {
                    runCatching { snapshot.set(rtcStatsSnapshot(stats)) }
                } finally {
                    latch.countDown()
                }
            }
        })
    }.onFailure { latch.countDown() }
    val arrived = runCatching { latch.await(RTP_STATS_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
        .getOrDefault(false)
    if (!arrived) return null
    return rtpAudioCounters(snapshot.get())
}

internal fun statsToJson(s: HandoverStats): JSONObject = JSONObject().apply {
    put("sample_rate", s.sampleRate)
    put("drain_mode", s.drainMode)
    put("ring_frames_sent", s.ringFramesSent)
    put("ring_bytes_sent", s.ringBytesSent)
    put("ring_sha256", s.ringSha256)
    put("ring_bytes_dropped", s.ringBytesDropped)
    put("ring_bytes_dropped_start", s.ringBytesDroppedStart)
    put("ring_bytes_dropped_end", s.ringBytesDroppedEnd)
    put("ring_writer_dropped_bytes", s.ringWriterDroppedBytes)
    put("ring_silence_skipped_ms", s.ringSilenceSkippedMs)
    put("ring_drain_duration_ms", s.drainDurationMs)
    put("ring_drain_speed", s.ringDrainSpeed)
    put("ring_drain_capped", s.ringDrainCapped)
    put("ring_voice_reference_db", finiteOrNull(s.ringVoiceReferenceDb))
    put("ring_noise_floor_db", finiteOrNull(s.ringNoiseFloorDb))
    put("ring_overrun_bytes", s.ringOverrunBytes)
    put("ring_residual_bytes", s.ringResidualBytes)
    put("ring_bytes_added_during_stop", s.ringBytesAddedDuringStop)
    put("residual_bytes_sent", s.residualBytesSent)
    put("residual_bytes_dropped", s.residualBytesDropped)
    put("live_bytes_queued", s.liveBytesQueued)
    put("live_bytes_dropped", s.liveBytesDropped)
    put("detector_stop_duration_ms", s.detectorStopDurationMs)
    put("detector_read_chunk_bytes", s.detectorReadChunkBytes)
    put("detector_in_flight_read_max_ms", s.detectorInFlightReadMaxMs)
    put("handover_zero_read_frames", s.handoverZeroReadFrames)
    put("handover_duration_ms", s.handoverDurationMs)
    put("live_frames_sent", s.liveFramesSent)
    put("live_samples_sent", s.liveSamplesSent)
    put("live_bytes_sent", s.liveBytesSent)
    put("live_sha256", s.liveSha256)
    put("live_duration_ms", s.liveDurationMs)
    put("live_peak_rms", s.livePeakRms)
    put("speaker_unmuted_at_live_frame", s.speakerUnmutedAtLiveFrame)
    put("speaker_unmute_delay_actual_ms", s.speakerUnmuteDelayActualMs)
    put("combined_sha256", s.combinedSha256)
    put("failure_reason", s.failureReason ?: JSONObject.NULL)
}

private fun finiteOrNull(value: Double): Any = if (value.isFinite()) value else JSONObject.NULL
