package app.tsukumo.live

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal interface WakeAckTrack {
    val state: Int
    fun write(pcm: ShortArray, offset: Int, size: Int): Int
    fun play()
    fun stop()
    fun release()
    fun reloadStaticData(): Int
}

internal class AudioWakeAckTrack(attributes: AudioAttributes) : WakeAckTrack {
    private val track: AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(attributes)
        .setAudioFormat(
            AudioFormat.Builder()
                .setSampleRate(WakeAckTone.SAMPLE_RATE_HZ)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
        )
        .setTransferMode(AudioTrack.MODE_STATIC)
        .setBufferSizeInBytes(WakeAckTone.pcm16().size * WakeAckPlayer.BYTES_PER_SAMPLE)
        .build()

    override val state: Int
        get() = track.state

    override fun write(pcm: ShortArray, offset: Int, size: Int): Int =
        track.write(pcm, offset, size)

    override fun play() {
        track.play()
    }

    override fun stop() {
        track.stop()
    }

    override fun release() {
        track.release()
    }

    override fun reloadStaticData(): Int = track.reloadStaticData()
}

internal class AudioWakeAckFocus(
    private val audioManager: AudioManager,
    private val focusRequest: AudioFocusRequest,
) : WakeAckFocus.FocusClient {
    override fun request(): Boolean = try {
        audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    } catch (e: RuntimeException) {
        Log.e(WakeWordService.TAG, "wake ack focus request failed", e)
        false
    }

    override fun abandon() {
        runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
    }
}

internal interface WakeAckLoop : WakeAckFocus.Scheduler {
    val focusHandler: Handler
    val isAlive: Boolean
    fun post(block: () -> Unit): Boolean
    fun isOnLoopThread(): Boolean
    fun quitSafely()
}

/**
 * Timer for [WakeAckFocus]. Callbacks run on [handler], which is this
 * player's thread, so they never share a lock with the detector.
 */
internal class HandlerWakeAckLoop : WakeAckLoop {
    private val thread = HandlerThread(THREAD_NAME)
    private val handler: Handler
    private var pending: Runnable? = null

    init {
        thread.start()
        try {
            handler = Handler(thread.looper)
        } catch (e: RuntimeException) {
            thread.quitSafely()
            throw e
        }
    }

    override val focusHandler: Handler
        get() = handler

    override val isAlive: Boolean
        get() = thread.isAlive

    override fun post(block: () -> Unit): Boolean = handler.post(block)

    override fun isOnLoopThread(): Boolean = Looper.myLooper() === thread.looper

    override fun quitSafely() {
        thread.quitSafely()
    }

    override fun schedule(delayMs: Long, callback: () -> Unit) {
        cancel()
        lateinit var token: Runnable
        token = Runnable {
            if (pending === token) pending = null
            callback()
        }
        pending = token
        handler.postDelayed(token, delayMs)
    }

    override fun cancel() {
        pending?.let { handler.removeCallbacks(it) }
        pending = null
    }

    private companion object {
        const val THREAD_NAME = "wake-ack"
    }
}

/**
 * Plays [WakeAckTone] as an assistant sonification
 * ([AudioAttributes.USAGE_ASSISTANT], [AudioAttributes.CONTENT_TYPE_SONIFICATION]).
 *
 * On the platform default, that usage follows the media volume: with media
 * at zero the ack stays silent, and muting the notification stream does
 * not mute it. It also plays with the screen off.
 *
 * Asks for [AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK] for the tone
 * plus [WakeAckFocus.MIXER_MARGIN_MS], then abandons it, so other audio dips
 * for that moment and comes back. Playback still starts if the focus request
 * is refused.
 *
 * [play] is posted to this player's own thread. The wake-word detector must
 * not block on the focus and track binder calls, and the abandon timer shares
 * that thread so it does not take the main looper.
 */
class WakeAckPlayer internal constructor(
    private val trackFactory: () -> WakeAckTrack,
    private val loopFactory: () -> WakeAckLoop,
    private val focusFactory: (Handler) -> WakeAckFocus.FocusClient,
) {
    private val track: WakeAckTrack
    private val loop: WakeAckLoop
    private val session: WakeAckFocus
    private var started = false
    private var released = false

    constructor(context: Context) : this(
        trackFactory = { AudioWakeAckTrack(attributes()) },
        loopFactory = { HandlerWakeAckLoop() },
        focusFactory = { handler ->
            val audioManager =
                context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            AudioWakeAckFocus(
                audioManager,
                AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes())
                    .setOnAudioFocusChangeListener({ _: Int -> }, handler)
                    .build(),
            )
        },
    )

    init {
        val pcm = WakeAckTone.pcm16()
        val built = trackFactory()
        try {
            // MODE_STATIC is STATE_NO_STATIC_DATA until this write. Rejecting
            // that state drops a track that has not been given its PCM yet.
            if (!WakeAckTrackGate.canLoad(built.state)) {
                throw IllegalStateException(
                    "wake ack track did not initialise (state=${built.state})",
                )
            }
            val written = built.write(pcm, 0, pcm.size)
            if (written != pcm.size) {
                throw IllegalStateException("wake ack track wrote $written of ${pcm.size}")
            }
            if (!WakeAckTrackGate.canPlay(built.state)) {
                throw IllegalStateException(
                    "wake ack track did not initialise after write (state=${built.state})",
                )
            }
        } catch (e: RuntimeException) {
            built.release()
            throw e
        }
        track = built
        var opened: WakeAckLoop? = null
        try {
            val activeLoop = loopFactory()
            opened = activeLoop
            val focus = WakeAckFocus(
                scheduler = activeLoop,
                focus = focusFactory(activeLoop.focusHandler),
                playback = WakeAckFocus.Playback {
                    rewindIfStarted()
                    track.play()
                    started = true
                },
            )
            loop = activeLoop
            session = focus
        } catch (e: RuntimeException) {
            opened?.let { if (it.isAlive) it.quitSafely() }
            track.release()
            throw e
        }
    }

    fun play() {
        loop.post {
            if (released) return@post
            try {
                session.play()
            } catch (e: RuntimeException) {
                Log.e(WakeWordService.TAG, "wake ack play failed", e)
            }
        }
    }

    fun release() {
        if (loop.isOnLoopThread()) {
            teardown()
            loop.quitSafely()
            return
        }
        val done = CountDownLatch(1)
        val posted = loop.post {
            try {
                teardown()
            } finally {
                done.countDown()
            }
        }
        if (posted) {
            try {
                if (!done.await(RELEASE_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    Log.w(WakeWordService.TAG, "wake ack release timed out")
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        // Teardown is already queued and due. Quit only after that, so the
        // looper still runs it and then stops the thread.
        loop.quitSafely()
    }

    private fun teardown() {
        if (released) return
        released = true
        try {
            session.release()
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    private fun rewindIfStarted() {
        if (!started) return
        track.stop()
        val rewound = track.reloadStaticData()
        if (rewound != AudioTrack.SUCCESS) {
            throw IllegalStateException("wake ack rewind failed: $rewound")
        }
    }

    internal companion object {
        const val BYTES_PER_SAMPLE = 2
        const val RELEASE_WAIT_MS = 1_000L

        fun attributes(): AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }
}
