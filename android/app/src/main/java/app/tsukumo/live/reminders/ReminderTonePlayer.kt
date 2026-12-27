package app.tsukumo.live.reminders

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Reproductor de recordatorios por el flujo de alarma
 * ([AudioAttributes.USAGE_ALARM]), no por el de notificaciones. No pide foco
 * de audio ni toca el micrófono. Si AudioTrack falla, reintenta y usa un
 * sonido de respaldo del sistema por el mismo flujo de alarma.
 */
class ReminderTonePlayer internal constructor(
    context: Context,
    private val trackFactory: (ShortArray, AudioAttributes) -> AudioTrack = ::buildAlarmTrack,
    private val fallback: ReminderFallback = RingtoneFallback(context),
) : ReminderPlayer {
    constructor(context: Context) : this(
        context = context,
        trackFactory = ::buildAlarmTrack,
        fallback = RingtoneFallback(context),
    )

    private val attributes = AudioAttributes.Builder()
        .setUsage(USAGE)
        .setContentType(CONTENT_TYPE)
        .build()
    private val thread = HandlerThread(THREAD_NAME).apply { start() }
    private val handler = Handler(thread.looper)
    private var track: AudioTrack? = null
    private var playingType: ReminderType? = null
    private var quiet = false
    private var startedAtElapsed = 0L
    private var generation = 0L
    private var repeatRunnable: Runnable? = null
    private var stopRunnable: Runnable? = null
    private var retryRunnable: Runnable? = null
    private var fallbackActive = false

    override fun play(alert: ActiveAlert) {
        handler.post {
            stopInternal()
            quiet = alert.quiet
            val type = alert.tipo
            val pcm = ReminderTone.pcm16(type)
            val gen = ++generation
            playingType = type
            startedAtElapsed = SystemClock.elapsedRealtime()
            tryPlay(gen, type, pcm, 0)
        }
    }

    override fun setQuiet(value: Boolean) {
        handler.post {
            quiet = value
            if (fallbackActive) {
                fallback.setQuiet(value)
                return@post
            }
            val type = playingType
            val active = track
            if (type != null && type != ReminderType.RECORDATORIO && active != null) {
                val elapsed = SystemClock.elapsedRealtime() - startedAtElapsed
                val gain = ReminderVolume.gain(elapsed, quiet)
                runCatching { active.setVolume(gain) }
            }
        }
    }

    override fun stop() {
        if (Looper.myLooper() === thread.looper) {
            stopInternal()
            return
        }
        val done = CountDownLatch(1)
        val posted = handler.post {
            try {
                stopInternal()
            } finally {
                done.countDown()
            }
        }
        if (posted) {
            try {
                done.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun tryPlay(gen: Long, type: ReminderType, pcm: ShortArray, attempt: Int) {
        if (generation != gen || playingType != type) return
        val built = try {
            trackFactory(pcm, attributes)
        } catch (e: RuntimeException) {
            Log.e(TAG, "no se pudo crear AudioTrack de recordatorio (intento ${attempt + 1})", e)
            null
        } catch (e: Exception) {
            Log.e(TAG, "no se pudo crear AudioTrack de recordatorio (intento ${attempt + 1})", e)
            null
        }
        if (built != null) {
            try {
                if (built.state != AudioTrack.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioTrack sin inicializar (state=${built.state})")
                }
                val written = built.write(pcm, 0, pcm.size)
                if (written != pcm.size) {
                    throw IllegalStateException("AudioTrack escribio $written de ${pcm.size}")
                }
                track = built
                startedAtElapsed = SystemClock.elapsedRealtime()
                val gain = if (type == ReminderType.RECORDATORIO) {
                    ReminderVolume.singleToneGain(quiet)
                } else {
                    ReminderVolume.gain(0L, quiet)
                }
                built.setVolume(gain)
                built.play()
                fallbackActive = false
                if (type == ReminderType.RECORDATORIO) {
                    val stop = Runnable {
                        stopRunnable = null
                        if (generation == gen && playingType == type) stopInternal()
                    }
                    stopRunnable = stop
                    handler.postDelayed(stop, ReminderTone.RECORDATORIO_MS + STOP_MARGIN_MS)
                } else {
                    scheduleRepeat(gen, type)
                }
                return
            } catch (e: RuntimeException) {
                Log.e(TAG, "no se pudo reproducir el recordatorio (intento ${attempt + 1})", e)
                runCatching { built.release() }
                track = null
            }
        }
        if (attempt + 1 < MAX_TRACK_ATTEMPTS) {
            val retry = Runnable {
                retryRunnable = null
                if (generation == gen && playingType == type) {
                    tryPlay(gen, type, pcm, attempt + 1)
                }
            }
            retryRunnable = retry
            handler.postDelayed(retry, RETRY_DELAY_MS)
            return
        }
        startFallback(gen, type)
    }

    private fun startFallback(gen: Long, type: ReminderType) {
        Log.w(TAG, "AudioTrack fallo; usando sonido de respaldo del sistema")
        track?.let { runCatching { it.release() } }
        track = null
        fallbackActive = true
        runCatching { fallback.play(type, quiet) }
            .onFailure { Log.e(TAG, "tampoco se pudo reproducir el respaldo", it) }
        if (type == ReminderType.RECORDATORIO) {
            val stop = Runnable {
                stopRunnable = null
                if (generation == gen && playingType == type) stopInternal()
            }
            stopRunnable = stop
            handler.postDelayed(stop, ReminderTone.RECORDATORIO_MS + STOP_MARGIN_MS)
        }
    }

    private fun scheduleRepeat(gen: Long, type: ReminderType) {
        val cycle = ReminderTone.durationMs(type).toLong()
        val repeat = object : Runnable {
            override fun run() {
                if (generation != gen || playingType != type) return
                val elapsed = SystemClock.elapsedRealtime() - startedAtElapsed
                if (elapsed >= ReminderVolume.MAX_MS) {
                    stopInternal()
                    return
                }
                val active = track
                if (active != null) {
                    try {
                        active.stop()
                        active.reloadStaticData()
                        val gain = ReminderVolume.gain(elapsed, quiet)
                        active.setVolume(gain)
                        active.play()
                    } catch (e: RuntimeException) {
                        Log.e(TAG, "AudioTrack fallo durante la repeticion", e)
                        runCatching { active.release() }
                        track = null
                        repeatRunnable = null
                        startFallback(gen, type)
                        return
                    }
                }
                handler.postDelayed(this, cycle)
            }
        }
        repeatRunnable = repeat
        handler.postDelayed(repeat, cycle)
    }

    private fun stopInternal() {
        generation++
        repeatRunnable?.let { handler.removeCallbacks(it) }
        repeatRunnable = null
        stopRunnable?.let { handler.removeCallbacks(it) }
        stopRunnable = null
        retryRunnable?.let { handler.removeCallbacks(it) }
        retryRunnable = null
        val active = track
        track = null
        playingType = null
        fallbackActive = false
        if (active != null) {
            runCatching { active.stop() }
            runCatching { active.release() }
        }
        runCatching { fallback.stop() }
    }

    companion object {
        const val USAGE = AudioAttributes.USAGE_ALARM
        const val CONTENT_TYPE = AudioAttributes.CONTENT_TYPE_SONIFICATION
        private const val TAG = "Reminders"
        private const val THREAD_NAME = "reminder-sound"
        private const val BYTES_PER_SAMPLE = 2
        private const val STOP_MARGIN_MS = 100L
        private const val STOP_WAIT_MS = 1_000L
        private const val MAX_TRACK_ATTEMPTS = 3
        private const val RETRY_DELAY_MS = 200L

        private fun buildAlarmTrack(pcm: ShortArray, attributes: AudioAttributes): AudioTrack =
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(ReminderTone.SAMPLE_RATE_HZ)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(pcm.size * BYTES_PER_SAMPLE)
                .build()
    }
}

interface ReminderFallback {
    fun play(tipo: ReminderType, quiet: Boolean)
    fun setQuiet(quiet: Boolean)
    fun stop()
}

/** Sonido de respaldo del sistema por el flujo de alarma. */
class RingtoneFallback(context: Context) : ReminderFallback {
    private val appContext = context.applicationContext ?: context
    private val attributes = AudioAttributes.Builder()
        .setUsage(ReminderTonePlayer.USAGE)
        .setContentType(ReminderTonePlayer.CONTENT_TYPE)
        .build()
    private var ringtone: Ringtone? = null

    override fun play(tipo: ReminderType, quiet: Boolean) {
        stop()
        val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val tone = uri?.let { RingtoneManager.getRingtone(appContext, it) }
        if (tone == null) {
            Log.e("Reminders", "no hay tono de respaldo; el recordatorio queda sin sonido")
            return
        }
        runCatching { tone.setAudioAttributes(attributes) }
        runCatching { tone.isLooping = tipo != ReminderType.RECORDATORIO }
        if (quiet) runCatching { tone.volume = ReminderVolume.QUIET_CAP }
        ringtone = tone
        tone.play()
    }

    override fun setQuiet(quiet: Boolean) {
        val tone = ringtone ?: return
        val volume = if (quiet) ReminderVolume.QUIET_CAP else 1f
        runCatching { tone.volume = volume }
    }

    override fun stop() {
        val tone = ringtone
        ringtone = null
        if (tone != null) {
            runCatching { tone.stop() }
        }
    }
}
