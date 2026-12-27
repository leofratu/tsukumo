package app.tsukumo.live

import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class WakeAckPlayerTest {
    private fun handler(): Handler = mock(Handler::class.java)

    @Test
    fun `rejects a track that cannot load and releases it`() {
        val track = FakeTrack(AudioTrack.STATE_UNINITIALIZED, AudioTrack.STATE_INITIALIZED)
        val error = assertThrows(IllegalStateException::class.java) {
            WakeAckPlayer({ track }, { FakeLoop() }, { FakeFocus() })
        }
        assertTrue(error.message!!.contains("did not initialise"))
        assertEquals(1, track.releaseCount)
    }

    @Test
    fun `rejects a short write and releases the track`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        track.shortWrite = true
        val error = assertThrows(IllegalStateException::class.java) {
            WakeAckPlayer({ track }, { FakeLoop() }, { FakeFocus() })
        }
        assertTrue(error.message!!.contains("wrote"))
        assertEquals(1, track.releaseCount)
    }

    @Test
    fun `rejects a track that cannot play after the write`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_NO_STATIC_DATA)
        val error = assertThrows(IllegalStateException::class.java) {
            WakeAckPlayer({ track }, { FakeLoop() }, { FakeFocus() })
        }
        assertTrue(error.message!!.contains("after write"))
        assertEquals(1, track.releaseCount)
    }

    @Test
    fun `loop setup failure releases the track`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        assertThrows(IllegalStateException::class.java) {
            WakeAckPlayer({ track }, { throw IllegalStateException("no looper") }, { FakeFocus() })
        }
        assertEquals(1, track.releaseCount)
    }

    @Test
    fun `focus setup failure quits a live loop and releases the track`() {
        val liveTrack = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val liveLoop = FakeLoop()
        assertThrows(IllegalStateException::class.java) {
            WakeAckPlayer(
                { liveTrack },
                { liveLoop },
                { throw IllegalStateException("no focus") },
            )
        }
        assertEquals(1, liveLoop.quitCount)
        assertEquals(1, liveTrack.releaseCount)

        val deadTrack = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val deadLoop = FakeLoop().apply { alive = false }
        assertThrows(IllegalStateException::class.java) {
            WakeAckPlayer(
                { deadTrack },
                { deadLoop },
                { throw IllegalStateException("no focus") },
            )
        }
        assertEquals(0, deadLoop.quitCount)
        assertEquals(1, deadTrack.releaseCount)
    }

    @Test
    fun `play requests focus plays and schedules abandon`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply { runInline = false }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.play()
        assertEquals(0, focus.requestCalls)
        loop.runNext()
        assertEquals(1, focus.requestCalls)
        assertEquals(1, track.playCount)
        assertEquals(WakeAckFocus.HOLD_MS, loop.scheduledDelays.single())
        assertEquals(0, focus.abandonCalls)
        loop.scheduledCallbacks.single()()
        assertEquals(1, focus.abandonCalls)
        loop.runInline = true
        player.release()
        assertEquals(1, focus.abandonCalls)
        assertEquals(1, track.stopCount)
        assertEquals(1, track.releaseCount)
        assertEquals(1, loop.quitCount)
    }

    @Test
    fun `play still starts when focus is refused`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply { runInline = false }
        val focus = FakeFocus().apply { granted = false }
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.play()
        loop.runNext()
        assertEquals(1, track.playCount)
        assertTrue(loop.scheduledDelays.isEmpty())
        loop.runInline = true
        player.release()
        assertEquals(0, focus.abandonCalls)
    }

    @Test
    fun `replaying rewinds a started track`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply { runInline = false }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.play()
        player.play()
        loop.runNext()
        loop.runNext()
        assertEquals(2, track.playCount)
        assertEquals(1, track.stopCount)
        assertEquals(1, track.reloadCount)
    }

    @Test
    fun `a failed rewind abandons focus and is swallowed by play`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        track.reloadResult = AudioTrack.ERROR_BAD_VALUE
        val loop = FakeLoop().apply { runInline = false }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.play()
        player.play()
        loop.runNext()
        loop.runNext()
        assertEquals(1, track.playCount)
        assertEquals(1, focus.abandonCalls)
        loop.runInline = true
        player.release()
        assertEquals(1, track.releaseCount)
    }

    @Test
    fun `a throwing playback abandons focus`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        track.playThrows = true
        val loop = FakeLoop().apply { runInline = false }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.play()
        loop.runNext()
        assertEquals(1, focus.requestCalls)
        assertEquals(1, focus.abandonCalls)
        loop.runInline = true
        player.release()
    }

    @Test
    fun `play after release does nothing`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply { runInline = true }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.release()
        loop.runInline = false
        player.play()
        loop.runNext()
        assertEquals(0, track.playCount)
        assertEquals(0, focus.requestCalls)
    }

    @Test
    fun `release from the loop thread tears down without waiting`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply {
            runInline = false
            onThread = true
        }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.release()
        assertEquals(1, track.releaseCount)
        assertEquals(1, track.stopCount)
        assertEquals(1, loop.quitCount)
        assertTrue(loop.queued.isEmpty())
    }

    @Test
    fun `release skips waiting when the loop refuses the task`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply {
            runInline = false
            acceptPost = false
        }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.release()
        assertEquals(0, track.releaseCount)
        assertEquals(1, loop.quitCount)
    }

    @Test
    fun `release times out when the loop does not run teardown and then quits`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply { runInline = false }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        val done = AtomicBoolean(false)
        val releaser = Thread({
            player.release()
            done.set(true)
        }, "wake-ack-release")
        releaser.start()
        awaitQueue(loop)
        releaser.join(WakeAckPlayer.RELEASE_WAIT_MS + 500)
        assertFalse("release se quedo bloqueado", releaser.isAlive)
        assertTrue(done.get())
        assertEquals(0, track.releaseCount)
        assertEquals(1, loop.quitCount)
        loop.runNext()
        assertEquals(1, track.releaseCount)
    }

    @Test
    fun `release restores the interrupt flag when interrupted while waiting`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply { runInline = false }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        val interrupted = AtomicBoolean(false)
        val releaser = Thread({
            player.release()
            interrupted.set(Thread.currentThread().isInterrupted)
        }, "wake-ack-interrupt")
        releaser.start()
        awaitQueue(loop)
        releaser.interrupt()
        releaser.join(2_000)
        assertFalse(releaser.isAlive)
        assertTrue(interrupted.get())
        assertEquals(1, loop.quitCount)
        loop.runNext()
        assertEquals(1, track.releaseCount)
    }

    @Test
    fun `a second release does not tear down twice`() {
        val track = FakeTrack(AudioTrack.STATE_NO_STATIC_DATA, AudioTrack.STATE_INITIALIZED)
        val loop = FakeLoop().apply { runInline = true }
        val focus = FakeFocus()
        val player = WakeAckPlayer({ track }, { loop }, { focus })
        player.release()
        player.release()
        assertEquals(1, track.releaseCount)
        assertEquals(2, loop.quitCount)
    }

    @Test
    fun `audio focus client reports granted and denied requests`() {
        val manager = mock(AudioManager::class.java)
        val request = mock(AudioFocusRequest::class.java)
        `when`(manager.requestAudioFocus(request)).thenReturn(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        val focus = AudioWakeAckFocus(manager, request)
        assertTrue(focus.request())
        `when`(manager.requestAudioFocus(request)).thenReturn(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        assertFalse(focus.request())
    }

    @Test
    fun `audio focus client treats request errors as refused and swallows abandon errors`() {
        val manager = mock(AudioManager::class.java)
        val request = mock(AudioFocusRequest::class.java)
        `when`(manager.requestAudioFocus(request)).thenThrow(RuntimeException("busy"))
        val focus = AudioWakeAckFocus(manager, request)
        assertFalse(focus.request())
        `when`(manager.abandonAudioFocusRequest(request)).thenThrow(RuntimeException("gone"))
        focus.abandon()
        verify(manager).abandonAudioFocusRequest(request)
    }

    private fun awaitQueue(loop: FakeLoop) {
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline) {
            if (loop.queued.isNotEmpty()) return
            Thread.sleep(5)
        }
        throw AssertionError("release no encolo el teardown")
    }

    private class FakeTrack(
        private val loadState: Int,
        private val playState: Int,
    ) : WakeAckTrack {
        var shortWrite = false
        var playThrows = false
        var reloadResult = AudioTrack.SUCCESS
        var writes = 0
        var playCount = 0
        var stopCount = 0
        var releaseCount = 0
        var reloadCount = 0

        override val state: Int
            get() = if (writes == 0) loadState else playState

        override fun write(pcm: ShortArray, offset: Int, size: Int): Int {
            writes += 1
            return if (shortWrite) size - 1 else size
        }

        override fun play() {
            playCount += 1
            if (playThrows) throw IllegalStateException("play failed")
        }

        override fun stop() {
            stopCount += 1
        }

        override fun release() {
            releaseCount += 1
        }

        override fun reloadStaticData(): Int {
            reloadCount += 1
            return reloadResult
        }
    }

    private class FakeLoop : WakeAckLoop {
        var alive = true
        var runInline = true
        var acceptPost = true
        var onThread = false
        var quitCount = 0
        var cancelCount = 0
        val queued = ArrayDeque<() -> Unit>()
        val scheduledDelays = mutableListOf<Long>()
        val scheduledCallbacks = mutableListOf<() -> Unit>()
        private val handler: Handler = mock(Handler::class.java)

        override val focusHandler: Handler
            get() = handler

        override val isAlive: Boolean
            get() = alive

        override fun post(block: () -> Unit): Boolean {
            if (!acceptPost) return false
            if (runInline) block() else queued.addLast(block)
            return true
        }

        override fun isOnLoopThread(): Boolean = onThread

        override fun quitSafely() {
            quitCount += 1
            alive = false
        }

        override fun schedule(delayMs: Long, callback: () -> Unit) {
            cancelCount += 1
            scheduledDelays += delayMs
            scheduledCallbacks += callback
        }

        override fun cancel() {
            cancelCount += 1
        }

        fun runNext() {
            queued.removeFirst()()
        }
    }

    private class FakeFocus : WakeAckFocus.FocusClient {
        var granted = true
        var requestCalls = 0
        var abandonCalls = 0
        override fun request(): Boolean {
            requestCalls += 1
            return granted
        }

        override fun abandon() {
            abandonCalls += 1
        }
    }
}
