package app.tsukumo.live

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the detector holds while it owns the microphone. Opened together and
 * freed together by [release]; stopping the record is the caller's job.
 */
internal class MicResources private constructor(
    val record: AudioRecord,
    val engine: WakeWordEngine,
    val tone: WakeAckPlayer?,
    private val wakeLock: PowerManager.WakeLock,
) {
    private val released = AtomicBoolean(false)

    /** Safe to call more than once; only the first call frees anything. */
    fun release() {
        if (released.compareAndSet(false, true)) free(record, engine, tone, wakeLock)
    }

    companion object {
        const val SAMPLE_RATE = 16000
        private const val CONFIRM_BUFFER_BYTES = SAMPLE_RATE * 2 * 200 / 1000

        /** Null when a step fails, after freeing what the earlier steps opened. */
        fun open(service: Service, decision: WakeWordDecision): MicResources? {
            val engine = try {
                WakeWordEngine(service.assets, decision)
            } catch (e: Exception) {
                Log.e(WakeWordService.TAG, "could not create the wake-word engine", e)
                return null
            }
            // A failed tone must not abort the start. WakeAckOpen.abortsListening
            // stays false, and playerOrNull keeps this engine running with no beep.
            val tone = openWakeAck { WakeAckPlayer(service) }.playerOrNull { error ->
                Log.e(
                    WakeWordService.TAG,
                    "could not create the wake acknowledgement; listening continues",
                    error,
                )
            }

            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            // Con confirmación, puntuar los 2 s retiene el hilo de escucha hasta
            // ~100 ms: 200 ms de PCM16 dan margen al búfer de AudioRecord.
            val bufferSize = if (BuildConfig.WAKE_CONFIRM) {
                maxOf(minBuffer, CONFIRM_BUFFER_BYTES)
            } else {
                maxOf(minBuffer, AudioFramer.CHUNK_BYTES * 4)
            }
            // Lint cannot see the check: WakeWordService.startListening, the only
            // caller, returns before this when RECORD_AUDIO is not granted. Without
            // it the constructor does not throw: the state check below catches it.
            @SuppressLint("MissingPermission")
            val record = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize,
                )
            } catch (e: RuntimeException) {
                Log.e(WakeWordService.TAG, "could not create the audio record", e)
                free(null, engine, tone, null)
                return null
            }
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.e(WakeWordService.TAG, "AudioRecord could not be initialised")
                free(record, engine, tone, null)
                return null
            }

            val wakeLock = try {
                (service.getSystemService(Context.POWER_SERVICE) as PowerManager)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wakeword:mic")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            } catch (e: RuntimeException) {
                Log.e(WakeWordService.TAG, "could not acquire the wake lock", e)
                free(record, engine, tone, null)
                return null
            }
            return MicResources(record, engine, tone, wakeLock)
        }

        /** The one release order, also used for a partly opened set. */
        private fun free(
            record: AudioRecord?,
            engine: WakeWordEngine,
            tone: WakeAckPlayer?,
            wakeLock: PowerManager.WakeLock?,
        ) {
            runCatching { record?.release() }
            runCatching { engine.close() }
            runCatching { tone?.release() }
            runCatching { if (wakeLock?.isHeld == true) wakeLock.release() }
        }
    }
}
