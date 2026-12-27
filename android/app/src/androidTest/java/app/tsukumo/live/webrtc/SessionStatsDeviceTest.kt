package app.tsukumo.live.webrtc

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** `JSONObject.NULL` y el rechazo de `NaN` solo existen en el org.json de la plataforma. */
@RunWith(AndroidJUnit4::class)
class SessionStatsDeviceTest {
    @Test
    fun levelsThatAreNotNumbersAndAMissingFailureAreWrittenAsNull() {
        val json = statsToJson(
            HandoverStats(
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
                ringDrainSpeed = 36.5, ringDrainCapped = true, ringVoiceReferenceDb = Double.NaN,
                ringNoiseFloorDb = Double.NEGATIVE_INFINITY, failureReason = null,
            ),
        )
        for (key in listOf("ring_voice_reference_db", "ring_noise_floor_db", "failure_reason")) {
            assertEquals(key, JSONObject.NULL, json.get(key))
        }
    }
}
