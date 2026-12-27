package app.tsukumo.live.webrtc

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito

class SessionStatsTest {
    private val stats = HandoverStats(
        sampleRate = 1_000, warmupFramesSent = 2, drainFramesSent = 3, drainSamplesSent = 4,
        drainBytesSent = 5, drainSha256 = "drain", drainDurationMs = 6.5,
        maxDrainPacingJitterMs = 7.5, unexpectedLiveReadsDuringDrain = 8,
        handoverZeroReadFrames = 9, handoverDurationMs = 10.5, detectorStopDurationMs = 11.5,
        detectorReadChunkBytes = 79, liveFramesSent = 13, liveSamplesSent = 14, liveBytesSent = 15,
        liveSha256 = "live", livePrefixSha256 = "prefix", livePrefixSamples = 16,
        liveDurationMs = 17.5, livePeakRms = 18.5, speakerUnmutedAtLiveFrame = 19,
        speakerUnmuteDelayActualMs = 20.5, combinedSha256 = "combined", drainMode = "mode",
        ringFramesSent = 21, ringBytesSent = 22, ringSha256 = "ring", ringBytesDropped = 23,
        ringBytesDroppedStart = 24, ringBytesDroppedEnd = 25, ringWriterDroppedBytes = 26L,
        ringOverrunBytes = 27L, ringResidualBytes = 28, ringBytesAddedDuringStop = 29,
        residualBytesSent = 30, residualBytesDropped = 31, liveBytesQueued = 32,
        liveBytesDropped = 33, ringSilenceSkippedBytes = 34, ringSilenceSkippedMs = 35.5,
        ringDrainSpeed = 36.5, ringDrainCapped = true, ringVoiceReferenceDb = -37.5,
        ringNoiseFloorDb = -38.5, failureReason = "reason",
    )

    private val expected = mapOf<String, Any>(
        "sample_rate" to 1000, "drain_mode" to "mode", "ring_frames_sent" to 21,
        "ring_bytes_sent" to 22, "ring_sha256" to "ring", "ring_bytes_dropped" to 23,
        "ring_bytes_dropped_start" to 24, "ring_bytes_dropped_end" to 25,
        "ring_writer_dropped_bytes" to 26, "ring_silence_skipped_ms" to 35.5,
        "ring_drain_duration_ms" to 6.5, "ring_drain_speed" to 36.5, "ring_drain_capped" to true,
        "ring_voice_reference_db" to -37.5, "ring_noise_floor_db" to -38.5,
        "ring_overrun_bytes" to 27, "ring_residual_bytes" to 28,
        "ring_bytes_added_during_stop" to 29, "residual_bytes_sent" to 30,
        "residual_bytes_dropped" to 31, "live_bytes_queued" to 32, "live_bytes_dropped" to 33,
        "detector_stop_duration_ms" to 11.5, "detector_read_chunk_bytes" to 79,
        "detector_in_flight_read_max_ms" to 39.5, "handover_zero_read_frames" to 9,
        "handover_duration_ms" to 10.5, "live_frames_sent" to 13, "live_samples_sent" to 14,
        "live_bytes_sent" to 15, "live_sha256" to "live", "live_duration_ms" to 17.5,
        "live_peak_rms" to 18.5, "speaker_unmuted_at_live_frame" to 19,
        "speaker_unmute_delay_actual_ms" to 20.5, "combined_sha256" to "combined",
        "failure_reason" to "reason",
    )

    /** En JVM el JSONObject es un stub: se leen las llamadas a `put`. */
    private fun values(stats: HandoverStats): Map<String, String> =
        Mockito.mockConstruction(JSONObject::class.java).use {
            Mockito.mockingDetails(statsToJson(stats)).invocations.associate {
                it.getArgument<String>(0) to it.getArgument<Any?>(1).toString()
            }
        }

    @Test
    fun `the feeder block maps every field to its own key`() {
        assertEquals(expected.mapValues { it.value.toString() }, values(stats))
    }
}
