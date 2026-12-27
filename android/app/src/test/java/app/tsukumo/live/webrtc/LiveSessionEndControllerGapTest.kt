package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LiveSessionEndControllerGapTest {
    @Test
    fun `disconnect is ignored when audio is already completed or the session ended`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ends = AtomicInteger(0)
            val completed = LiveSessionEndController(
                graceMs = 20,
                scheduler = scheduler,
                isAudioCompleted = { true },
                isUserClosed = { false },
                onSessionEnd = { ends.incrementAndGet() },
            )
            completed.onConnected()
            completed.onDisconnected("ICE")
            Thread.sleep(80)
            assertEquals(0, ends.get())
            assertNull(completed.truncationReason())

            val afterEnd = LiveSessionEndController(
                graceMs = 20,
                scheduler = scheduler,
                isAudioCompleted = { false },
                isUserClosed = { false },
                onSessionEnd = { ends.incrementAndGet() },
            )
            afterEnd.onConnected()
            afterEnd.onFailed("first")
            assertEquals(1, ends.get())
            afterEnd.onDisconnected("ICE")
            afterEnd.onFailed("second")
            Thread.sleep(80)
            assertEquals(1, ends.get())
            assertEquals("first", afterEnd.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `armed grace is dismissed by user close and by an ended session`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ends = AtomicInteger(0)
            var userClosed = false
            val user = LiveSessionEndController(
                graceMs = 60,
                scheduler = scheduler,
                isAudioCompleted = { false },
                isUserClosed = { userClosed },
                onSessionEnd = { ends.incrementAndGet() },
            )
            user.onConnected()
            user.onDisconnected("ICE")
            userClosed = true
            Thread.sleep(150)
            assertEquals(0, ends.get())
            assertNull(user.truncationReason())

            val ended = LiveSessionEndController(
                graceMs = 60,
                scheduler = scheduler,
                isAudioCompleted = { false },
                isUserClosed = { false },
                onSessionEnd = { ends.incrementAndGet() },
            )
            ended.onConnected()
            ended.onDisconnected("ICE")
            ended.onFailed("failed")
            Thread.sleep(150)
            assertEquals(1, ends.get())
            assertEquals("failed", ended.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun `a completed close after a failed close keeps the first truncation reason`() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ended = CountDownLatch(1)
            val controller = LiveSessionEndController(
                graceMs = 10,
                scheduler = scheduler,
                isAudioCompleted = { true },
                isUserClosed = { false },
                onSessionEnd = { ended.countDown() },
            )
            controller.onFailed("ICE failed")
            assertTrue(ended.await(200, TimeUnit.MILLISECONDS))
            controller.onClosed("PeerConnection")
            assertEquals("ICE failed", controller.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }
}
