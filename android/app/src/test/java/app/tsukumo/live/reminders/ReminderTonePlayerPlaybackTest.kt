package app.tsukumo.live.reminders

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyBoolean
import org.mockito.ArgumentMatchers.anyFloat
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyLong
import org.mockito.Mockito

private fun toneVerification(block: () -> Unit) = object : org.mockito.MockedStatic.Verification {
    override fun apply() = block()
}

class ReminderTonePlayerPlaybackTest {
    private class RecordingFallback(
        var failPlay: Boolean = false,
        var failStop: Boolean = false,
    ) : ReminderFallback {
        val plays = mutableListOf<Pair<ReminderType, Boolean>>()
        val quietChanges = mutableListOf<Boolean>()
        var stops = 0
        override fun play(tipo: ReminderType, quiet: Boolean) {
            if (failPlay) throw IllegalStateException("respaldo")
            plays += tipo to quiet
        }
        override fun setQuiet(quiet: Boolean) {
            quietChanges += quiet
        }
        override fun stop() {
            stops++
            if (failStop) throw IllegalStateException("parar respaldo")
        }
    }

    private data class Task(val runnable: Runnable, val due: Long)

    private class Scheduler {
        var now = 0L
        var executePosts = true
        var postResult = true
        val delayed = mutableListOf<Task>()
        fun next(): Task? = delayed.minByOrNull { it.due }
        fun popNext(): Task? {
            val task = next() ?: return null
            delayed.remove(task)
            return task
        }
        fun runNext() {
            val task = popNext() ?: error("no hay tarea programada")
            task.runnable.run()
        }
    }

    private class Harness {
        val scheduler = Scheduler()
        val statics = mutableListOf<org.mockito.MockedStatic<*>>()
        val constructions = mutableListOf<org.mockito.MockedConstruction<*>>()
        val context: Context = Mockito.mock(Context::class.java)
        val looper: Looper = Mockito.mock(Looper::class.java)
        val attributes: AudioAttributes = Mockito.mock(AudioAttributes::class.java)
        var looperStatic: org.mockito.MockedStatic<Looper>
        lateinit var track: AudioTrack
        lateinit var player: ReminderTonePlayer
        var trackFactory: (ShortArray, AudioAttributes) -> AudioTrack = { _, _ -> track }

        init {
            Mockito.`when`(context.applicationContext).thenReturn(context)
            val threadConstruction = Mockito.mockConstruction(HandlerThread::class.java) { mock, _ ->
                Mockito.`when`(mock.looper).thenReturn(looper)
            }
            constructions += threadConstruction
            val handlerConstruction = Mockito.mockConstruction(Handler::class.java) { mock, _ ->
                Mockito.`when`(mock.post(any(Runnable::class.java))).thenAnswer { inv ->
                    val runnable = inv.getArgument<Runnable>(0)
                    if (!scheduler.postResult) return@thenAnswer false
                    if (scheduler.executePosts) runnable.run()
                    true
                }
                Mockito.`when`(mock.postDelayed(any(Runnable::class.java), anyLong())).thenAnswer { inv ->
                    val runnable = inv.getArgument<Runnable>(0)
                    val delay = inv.getArgument<Long>(1)
                    scheduler.delayed += Task(runnable, scheduler.now + delay)
                    true
                }
                Mockito.doAnswer { inv ->
                    val runnable = inv.getArgument<Runnable>(0)
                    scheduler.delayed.removeAll { it.runnable === runnable }
                    null
                }.`when`(mock).removeCallbacks(any(Runnable::class.java))
            }
            constructions += handlerConstruction
            val attrBuilder = Mockito.mockConstruction(AudioAttributes.Builder::class.java) { mock, _ ->
                Mockito.`when`(mock.setUsage(anyInt())).thenAnswer { mock }
                Mockito.`when`(mock.setContentType(anyInt())).thenAnswer { mock }
                Mockito.`when`(mock.build()).thenReturn(attributes)
            }
            constructions += attrBuilder
            val clockStatic = Mockito.mockStatic(SystemClock::class.java)
            clockStatic.`when`<Any>(toneVerification { SystemClock.elapsedRealtime() })
                .thenAnswer { scheduler.now }
            statics += clockStatic
            looperStatic = Mockito.mockStatic(Looper::class.java)
            looperStatic.`when`<Any>(toneVerification { Looper.myLooper() }).thenReturn(null)
            statics += looperStatic
        }

        fun newTrack(): AudioTrack {
            val mock = Mockito.mock(AudioTrack::class.java)
            Mockito.`when`(mock.state).thenReturn(AudioTrack.STATE_INITIALIZED)
            Mockito.`when`(mock.write(any(ShortArray::class.java), anyInt(), anyInt()))
                .thenAnswer { inv -> inv.getArgument<ShortArray>(0).size }
            return mock
        }

        fun newPlayer(fallback: ReminderFallback): ReminderTonePlayer {
            track = newTrack()
            return ReminderTonePlayer(
                context = context,
                trackFactory = { pcm, attrs -> trackFactory(pcm, attrs) },
                fallback = fallback,
            )
        }

        fun close() {
            constructions.forEach { it.close() }
            constructions.clear()
            statics.forEach { it.close() }
            statics.clear()
        }
    }

    private val harnesses = mutableListOf<Harness>()

    private fun harness(): Harness = Harness().also { harnesses += it }

    private fun verification(block: () -> Unit) = object : org.mockito.MockedStatic.Verification {
        override fun apply() = block()
    }

    private fun alert(tipo: ReminderType = ReminderType.ALARMA, quiet: Boolean = false) =
        ActiveAlert(ReminderKey("a", 1), tipo, "texto", quiet, 0L)

    @After
    fun tearDown() {
        harnesses.forEach { it.close() }
        harnesses.clear()
    }

    @Test
    fun `recordatorio plays a single tone, ignores quiet gain changes and stops cleanly`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        val track = h.track
        player.play(alert(ReminderType.RECORDATORIO))
        Mockito.verify(track).write(any(ShortArray::class.java), Mockito.eq(0), anyInt())
        Mockito.verify(track).setVolume(ReminderVolume.singleToneGain(false))
        Mockito.verify(track).play()
        assertEquals(1, h.scheduler.delayed.size)
        assertEquals(ReminderEngine.REMINDER_TONE_MS + 100L, h.scheduler.delayed.single().due)
        val stopRunnable = h.scheduler.delayed.single().runnable

        player.setQuiet(true)
        Mockito.verify(track, Mockito.times(1)).setVolume(anyFloat())
        player.setQuiet(false)
        assertTrue(fallback.plays.isEmpty())

        assertEquals(1, fallback.stops)
        player.stop()
        Mockito.verify(track).stop()
        Mockito.verify(track).release()
        assertEquals(2, fallback.stops)
        // stale stop runnable does nothing after stop
        stopRunnable.run()
        assertEquals(2, fallback.stops)
    }

    @Test
    fun `stop from inside the player looper thread stops without posting`() {
        val h = harness()
        h.looperStatic.`when`<Any>(toneVerification { Looper.myLooper() }).thenReturn(h.looper)
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        player.stop()
        assertEquals(1, fallback.stops)
        Mockito.verify(h.track, Mockito.never()).stop()
    }

    @Test
    fun `stop from another thread tolerates refused posts and interrupts`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        val afterPlay = fallback.stops
        h.scheduler.postResult = false
        player.stop()
        assertEquals(afterPlay, fallback.stops)

        h.scheduler.postResult = true
        h.scheduler.executePosts = false
        Thread.currentThread().interrupt()
        player.stop()
        assertTrue(Thread.currentThread().isInterrupted)
        Thread.interrupted()
        assertEquals(afterPlay, fallback.stops)
    }

    @Test
    fun `alarm repeats, changes gain with quiet and stops at the maximum duration`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        val track = h.track
        player.play(alert(ReminderType.ALARMA, quiet = false))
        val repeatRunnable = h.scheduler.popNext()!!.runnable
        val cycle = ReminderTone.durationMs(ReminderType.ALARMA).toLong()

        h.scheduler.now = 300_000L
        player.setQuiet(true)
        Mockito.verify(track).setVolume(ReminderVolume.gain(300_000L, true))

        repeatRunnable.run()
        Mockito.verify(track).reloadStaticData()
        Mockito.verify(track, Mockito.times(2)).play()
        val next = h.scheduler.popNext()!!
        assertEquals(h.scheduler.now + cycle, next.due)

        h.scheduler.now = ReminderVolume.MAX_MS + 10
        next.runnable.run()
        Mockito.verify(track, Mockito.times(2)).stop()
        Mockito.verify(track).release()
        assertEquals(2, fallback.stops)
    }

    @Test
    fun `an old repeat runnable for another generation does nothing`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        player.play(alert(ReminderType.ALARMA))
        val old = h.scheduler.popNext()!!.runnable
        player.play(alert(ReminderType.ALARMA))
        val before = h.scheduler.delayed.size
        old.run()
        assertEquals(before, h.scheduler.delayed.size)
        assertEquals(0, fallback.plays.size)
    }

    @Test
    fun `repeat falls back when the track fails during a repetition`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        val track = h.track
        Mockito.doThrow(RuntimeException("falla")).`when`(track).reloadStaticData()
        player.play(alert(ReminderType.ALARMA))
        val repeat = h.scheduler.popNext()!!.runnable
        h.scheduler.now = 1_000L
        repeat.run()
        Mockito.verify(track).release()
        assertEquals(listOf(ReminderType.ALARMA to false), fallback.plays)
    }

    @Test
    fun `setQuiet forwards to the fallback while active and adjusts an active alarm track`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        val track = h.track
        player.play(alert(ReminderType.ALARMA, quiet = true))
        h.scheduler.now = 500_000L
        player.setQuiet(false)
        Mockito.verify(track).setVolume(ReminderVolume.gain(0L, true))
        Mockito.verify(track).setVolume(ReminderVolume.gain(500_000L, false))

        Mockito.doThrow(RuntimeException("volumen")).`when`(track).setVolume(anyFloat())
        h.scheduler.now = 600_000L
        player.setQuiet(true)
        assertTrue(fallback.quietChanges.isEmpty())

    }

    @Test
    fun `setQuiet forwards to the fallback while the system sound is active`() {
        val h = harness()
        val fallback = RecordingFallback()
        h.trackFactory = { _, _ -> throw IllegalStateException("sin track") }
        val player = h.newPlayer(fallback)
        player.play(alert(ReminderType.RECORDATORIO, quiet = true))
        repeat(2) { h.scheduler.runNext() }
        assertEquals(1, fallback.plays.size)
        assertEquals(ReminderType.RECORDATORIO, fallback.plays.single().first)
        player.setQuiet(true)
        assertEquals(listOf(true), fallback.quietChanges)
        player.stop()
    }

    @Test
    fun `track creation failures retry and then use the system fallback`() {
        val h = harness()
        val fallback = RecordingFallback()
        var attempts = 0
        h.trackFactory = { _, _ ->
            attempts++
            throw IllegalStateException("no track")
        }
        val player = h.newPlayer(fallback)
        player.play(alert(ReminderType.ALARMA, quiet = false))
        assertEquals(1, attempts)
        assertEquals(1, h.scheduler.delayed.size)
        h.scheduler.runNext()
        assertEquals(2, attempts)
        h.scheduler.runNext()
        assertEquals(3, attempts)
        assertEquals(listOf(ReminderType.ALARMA to false), fallback.plays)
        assertTrue(h.scheduler.delayed.isEmpty())
    }

    @Test
    fun `checked exception from track creation also retries and falls back`() {
        val h = harness()
        val fallback = RecordingFallback()
        h.trackFactory = { _, _ -> throw java.io.IOException("sin track") }
        val player = h.newPlayer(fallback)
        player.play(alert(ReminderType.RECORDATORIO))
        repeat(2) { h.scheduler.runNext() }
        assertEquals(listOf(ReminderType.RECORDATORIO to false), fallback.plays)
        assertEquals(1, h.scheduler.delayed.size)
        h.scheduler.runNext()
        assertEquals(2, fallback.stops)
    }

    @Test
    fun `fallback play failure is swallowed and fallback active still receives quiet changes`() {
        val h = harness()
        val fallback = RecordingFallback(failPlay = true, failStop = true)
        h.trackFactory = { _, _ -> throw IllegalStateException("sin track") }
        val player = h.newPlayer(fallback)
        player.play(alert(ReminderType.ALARMA, quiet = true))
        repeat(2) { h.scheduler.runNext() }
        assertTrue(fallback.plays.isEmpty())
        // fallbackActive was set even though play failed
        player.setQuiet(false)
        assertEquals(listOf(false), fallback.quietChanges)
        player.stop()
    }

    @Test
    fun `invalid track state, short writes and play failures are released and retried`() {
        val h = harness()
        val fallback = RecordingFallback()
        val badState = Mockito.mock(AudioTrack::class.java)
        Mockito.`when`(badState.state).thenReturn(AudioTrack.STATE_UNINITIALIZED)
        val shortWrite = h.newTrack()
        Mockito.`when`(shortWrite.write(any(ShortArray::class.java), anyInt(), anyInt())).thenReturn(1)
        val failingPlay = h.newTrack()
        Mockito.doThrow(RuntimeException("play")).`when`(failingPlay).play()
        val tracks = ArrayDeque(listOf(badState, shortWrite, failingPlay))
        h.trackFactory = { _, _ -> tracks.removeFirst() }
        val player = h.newPlayer(fallback)
        player.play(alert(ReminderType.ALARMA))
        repeat(2) { h.scheduler.runNext() }
        assertEquals(listOf(ReminderType.ALARMA to false), fallback.plays)
        Mockito.verify(badState).release()
        Mockito.verify(shortWrite).release()
        Mockito.verify(failingPlay).release()
    }

    @Test
    fun `play cancels a pending retry from an older generation`() {
        val h = harness()
        val fallback = RecordingFallback()
        h.trackFactory = { _, _ -> throw IllegalStateException("sin track") }
        val player = h.newPlayer(fallback)
        player.play(alert(ReminderType.ALARMA))
        val oldRetry = h.scheduler.popNext()!!.runnable
        player.play(alert(ReminderType.TEMPORIZADOR))
        oldRetry.run()
        assertEquals(0, fallback.plays.size)
        assertEquals(1, h.scheduler.delayed.size)
    }

    @Test
    fun `the recordatorio stop runnable stops the track while still active`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        val track = h.track
        player.play(alert(ReminderType.RECORDATORIO))
        val stopTask = h.scheduler.popNext()!!
        stopTask.runnable.run()
        Mockito.verify(track).stop()
        Mockito.verify(track).release()
        assertEquals(2, fallback.stops)
        // a second run of the stale runnable does nothing
        stopTask.runnable.run()
        assertEquals(2, fallback.stops)
    }

    @Test
    fun `setQuiet ignores a null playing type and a missing active track`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        val track = h.track
        player.play(alert(ReminderType.ALARMA))
        player.stop()
        player.setQuiet(true)
        Mockito.verify(track).stop()
        Mockito.verify(track).release()
        assertTrue(fallback.quietChanges.isEmpty())

        h.trackFactory = { _, _ -> throw IllegalStateException("sin track") }
        val player2 = h.newPlayer(fallback)
        player2.play(alert(ReminderType.ALARMA))
        player2.setQuiet(true)
        assertTrue("no debe haber tocado el respaldo antes de agotar reintentos", fallback.plays.isEmpty())
        player2.stop()
        assertTrue(fallback.quietChanges.isEmpty())
        assertTrue(h.scheduler.delayed.isEmpty())
    }

    @Test
    fun `a stale fallback stop runnable after stop does nothing`() {
        val h = harness()
        val fallback = RecordingFallback()
        h.trackFactory = { _, _ -> throw IllegalStateException("sin track") }
        val player = h.newPlayer(fallback)
        player.play(alert(ReminderType.RECORDATORIO))
        repeat(2) { h.scheduler.runNext() }
        val stopTask = h.scheduler.popNext()!!
        player.stop()
        val stops = fallback.stops
        stopTask.runnable.run()
        assertEquals(stops, fallback.stops)
    }

    @Test
    fun `stopInternal tolerates a failing track stop and release`() {
        val h = harness()
        val fallback = RecordingFallback()
        val player = h.newPlayer(fallback)
        val track = h.track
        Mockito.doThrow(RuntimeException("stop")).`when`(track).stop()
        Mockito.doThrow(RuntimeException("release")).`when`(track).release()
        player.play(alert(ReminderType.ALARMA))
        player.stop()
        Mockito.verify(track).stop()
        Mockito.verify(track).release()
    }

    @Test
    fun `the public constructor builds the real alarm track and default fallback`() {
        val h = harness()
        val track = h.newTrack()
        val format = Mockito.mock(AudioFormat::class.java)
        val trackBuilder = Mockito.mockConstruction(AudioTrack.Builder::class.java) { mock, _ ->
            Mockito.`when`(mock.setAudioAttributes(any(AudioAttributes::class.java))).thenAnswer { mock }
            Mockito.`when`(mock.setAudioFormat(any(AudioFormat::class.java))).thenAnswer { mock }
            Mockito.`when`(mock.setTransferMode(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.setBufferSizeInBytes(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.build()).thenReturn(track)
        }
        h.constructions += trackBuilder
        val formatBuilder = Mockito.mockConstruction(AudioFormat.Builder::class.java) { mock, _ ->
            Mockito.`when`(mock.setSampleRate(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.setEncoding(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.setChannelMask(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.build()).thenReturn(format)
        }
        h.constructions += formatBuilder
        val player = ReminderTonePlayer(h.context)
        player.play(alert(ReminderType.ALARMA))
        Mockito.verify(track).write(any(ShortArray::class.java), Mockito.eq(0), anyInt())
        Mockito.verify(track).play()
        player.stop()
        Mockito.verify(track).release()

        val fallback = RecordingFallback()
        val viaDefaultFactory = ReminderTonePlayer(context = h.context, fallback = fallback)
        viaDefaultFactory.play(alert(ReminderType.RECORDATORIO))
        Mockito.verify(track, Mockito.times(2)).write(any(ShortArray::class.java), Mockito.eq(0), anyInt())
        viaDefaultFactory.stop()
    }

    @Test
    fun `the internal constructor default fallback plays the system ringtone when no fallback is passed`() {
        val h = harness()
        val tone = Mockito.mock(Ringtone::class.java)
        val uri = Mockito.mock(Uri::class.java)
        val rm = Mockito.mockStatic(RingtoneManager::class.java)
        try {
            rm.`when`<Uri>(toneVerification { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }).thenReturn(uri)
            rm.`when`<Ringtone>(toneVerification {
                RingtoneManager.getRingtone(any(Context::class.java), any(Uri::class.java))
            }).thenReturn(tone)
            h.trackFactory = { _, _ -> throw IllegalStateException("sin track") }
            val player = ReminderTonePlayer(
                context = h.context,
                trackFactory = { pcm, attrs -> h.trackFactory(pcm, attrs) },
            )
            player.play(alert(ReminderType.ALARMA))
            repeat(2) { h.scheduler.runNext() }
            Mockito.verify(tone).play()
            player.stop()
            Mockito.verify(tone).stop()
        } finally {
            rm.close()
        }
    }

    @Test
    fun `ringtone fallback covers alarm and notification uris quiet and null tones`() {
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(null)
        val alarmUri = Mockito.mock(Uri::class.java)
        val notificationUri = Mockito.mock(Uri::class.java)
        val tone = Mockito.mock(Ringtone::class.java)
        val attrBuilder = Mockito.mockConstruction(AudioAttributes.Builder::class.java) { mock, _ ->
            Mockito.`when`(mock.setUsage(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.setContentType(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.build()).thenReturn(Mockito.mock(AudioAttributes::class.java))
        }
        val rm = Mockito.mockStatic(RingtoneManager::class.java)
        try {
            rm.`when`<Uri>(toneVerification { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) })
                .thenReturn(alarmUri, null, null)
            rm.`when`<Uri>(toneVerification { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) })
                .thenReturn(notificationUri)
            rm.`when`<Ringtone>(toneVerification { RingtoneManager.getRingtone(any(Context::class.java), any(Uri::class.java)) })
                .thenReturn(tone)
            val fallback = RingtoneFallback(context)
            fallback.play(ReminderType.ALARMA, quiet = false)
            Mockito.verify(tone).setLooping(true)
            Mockito.verify(tone).play()

            fallback.play(ReminderType.RECORDATORIO, quiet = true)
            Mockito.verify(tone).setLooping(false)
            Mockito.verify(tone, Mockito.atLeastOnce()).setVolume(ReminderVolume.QUIET_CAP)
            Mockito.verify(tone, Mockito.atLeast(1)).stop()

            fallback.setQuiet(false)
            Mockito.verify(tone).setVolume(1f)
            fallback.setQuiet(true)
            Mockito.verify(tone, Mockito.atLeast(2)).setVolume(ReminderVolume.QUIET_CAP)

            // both default uris missing -> play returns before creating a ringtone
            rm.`when`<Uri>(toneVerification { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }).thenReturn(null)
            rm.`when`<Uri>(toneVerification { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) }).thenReturn(null)
            fallback.play(ReminderType.ALARMA, quiet = false)
            fallback.stop()
            fallback.setQuiet(true)

            // notification uri is used when alarm is missing, and a null ringtone returns
            rm.`when`<Uri>(toneVerification { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }).thenReturn(null)
            rm.`when`<Uri>(toneVerification { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) }).thenReturn(notificationUri)
            rm.`when`<Ringtone>(toneVerification { RingtoneManager.getRingtone(any(Context::class.java), any(Uri::class.java)) }).thenReturn(null)
            fallback.play(ReminderType.ALARMA, quiet = false)
            fallback.stop()
        } finally {
            rm.close()
            attrBuilder.close()
        }
    }

    @Test
    fun `ringtone fallback tolerates tone setter failures and stop with a real context`() {
        val context = Mockito.mock(Context::class.java)
        val app = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(app)
        val tone = Mockito.mock(Ringtone::class.java)
        val uri = Mockito.mock(Uri::class.java)
        val attrBuilder = Mockito.mockConstruction(AudioAttributes.Builder::class.java) { mock, _ ->
            Mockito.`when`(mock.setUsage(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.setContentType(anyInt())).thenAnswer { mock }
            Mockito.`when`(mock.build()).thenReturn(Mockito.mock(AudioAttributes::class.java))
        }
        val rm = Mockito.mockStatic(RingtoneManager::class.java)
        try {
            rm.`when`<Uri>(toneVerification { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }).thenReturn(uri)
            rm.`when`<Ringtone>(toneVerification { RingtoneManager.getRingtone(any(Context::class.java), any(Uri::class.java)) }).thenReturn(tone)
            Mockito.doThrow(RuntimeException("attrs")).`when`(tone).setAudioAttributes(any(AudioAttributes::class.java))
            Mockito.doThrow(RuntimeException("loop")).`when`(tone).setLooping(anyBoolean())
            Mockito.doThrow(RuntimeException("vol")).`when`(tone).setVolume(anyFloat())
            Mockito.doThrow(RuntimeException("stop")).`when`(tone).stop()
            val fallback = RingtoneFallback(context)
            fallback.play(ReminderType.ALARMA, quiet = true)
            fallback.setQuiet(true)
            fallback.stop()
            Mockito.verify(tone).play()
            Mockito.verify(tone).stop()
        } finally {
            rm.close()
            attrBuilder.close()
        }
    }
}
