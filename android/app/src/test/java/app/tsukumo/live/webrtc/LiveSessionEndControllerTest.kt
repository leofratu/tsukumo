package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class LiveSessionEndControllerTest {
    @Test
    fun disconnectedIsTransientUntilTheGraceExpires() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ended = CountDownLatch(1)
            val controller = controller(scheduler, graceMs = 150, onEnd = { ended.countDown() })
            controller.onConnected()
            controller.onDisconnected("ICE")
            assertFalse(ended.await(40, TimeUnit.MILLISECONDS))
            assertNull(controller.truncationReason())
            assertTrue(ended.await(400, TimeUnit.MILLISECONDS))
            assertEquals(
                "sesion truncada: ICE DISCONNECTED sin recuperar en 150 ms",
                controller.truncationReason(),
            )
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun reconnectCancelsTheDisconnectGrace() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ended = CountDownLatch(1)
            val controller = controller(scheduler, graceMs = 80, onEnd = { ended.countDown() })
            controller.onConnected()
            controller.onDisconnected("ICE")
            controller.onConnected()
            assertFalse(ended.await(250, TimeUnit.MILLISECONDS))
            assertNull(controller.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun disconnectBeforeTheFirstConnectionIsIgnored() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ended = CountDownLatch(1)
            val controller = controller(scheduler, graceMs = 40, onEnd = { ended.countDown() })
            controller.onDisconnected("ICE")
            assertFalse(ended.await(150, TimeUnit.MILLISECONDS))
            assertNull(controller.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun closedAndFailedEndImmediatelyAndClosedReportsTruncation() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val closedEnd = CountDownLatch(1)
            val closedController = controller(scheduler, graceMs = 5_000, onEnd = { closedEnd.countDown() })
            closedController.onConnected()
            closedController.onClosed("canal de datos")
            assertTrue(closedEnd.await(200, TimeUnit.MILLISECONDS))
            assertEquals("sesion truncada: canal de datos CLOSED", closedController.truncationReason())

            val failedEnd = CountDownLatch(1)
            val failedController = controller(scheduler, graceMs = 5_000, onEnd = { failedEnd.countDown() })
            failedController.onFailed("ICE failed")
            assertTrue(failedEnd.await(200, TimeUnit.MILLISECONDS))
            assertEquals("ICE failed", failedController.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun completedAudioAndUserCloseAreNotTruncation() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val completedEnd = CountDownLatch(1)
            var completed = true
            val completedController = LiveSessionEndController(
                graceMs = 30,
                scheduler = scheduler,
                isAudioCompleted = { completed },
                isUserClosed = { false },
                onSessionEnd = { completedEnd.countDown() },
            )
            completedController.onConnected()
            completedController.onClosed("PeerConnection")
            assertTrue(completedEnd.await(200, TimeUnit.MILLISECONDS))
            assertNull(completedController.truncationReason())

            val userEnd = CountDownLatch(1)
            val userController = LiveSessionEndController(
                graceMs = 30,
                scheduler = scheduler,
                isAudioCompleted = { false },
                isUserClosed = { true },
                onSessionEnd = { userEnd.countDown() },
            )
            userController.onConnected()
            userController.onClosed("PeerConnection")
            userController.onDisconnected("ICE")
            assertFalse(userEnd.await(120, TimeUnit.MILLISECONDS))
            assertNull(userController.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun connectedAndDuplicateDisconnectsOnlyArmOneGrace() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ended = CountDownLatch(1)
            val controller = controller(scheduler, graceMs = 80, onEnd = { ended.countDown() })
            assertFalse(controller.hasConnected())
            controller.onConnected()
            assertTrue(controller.hasConnected())
            controller.onDisconnected("ICE")
            controller.onDisconnected("ICE second")
            assertTrue(ended.await(400, TimeUnit.MILLISECONDS))
            assertEquals(
                "sesion truncada: ICE DISCONNECTED sin recuperar en 80 ms",
                controller.truncationReason(),
            )
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun rejectedScheduleClearsTheGraceFlagSoALaterDisconnectCanRetry() {
        val shutDown = Executors.newSingleThreadScheduledExecutor().also { it.shutdownNow() }
        val ended = java.util.concurrent.atomic.AtomicInteger(0)
        val controller = controller(shutDown, graceMs = 10, onEnd = { ended.incrementAndGet() })
        controller.onConnected()
        controller.onDisconnected("ICE")
        assertEquals(0, ended.get())
        assertNull(controller.truncationReason())
        controller.onFailed("ICE failed")
        assertEquals(1, ended.get())
    }

    @Test
    fun cancelPendingInvalidatesAnArmedGrace() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ended = CountDownLatch(1)
            val controller = controller(scheduler, graceMs = 500, onEnd = { ended.countDown() })
            controller.onConnected()
            controller.onDisconnected("ICE")
            controller.cancelPending()
            assertFalse(ended.await(150, TimeUnit.MILLISECONDS))
            assertNull(controller.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun completedAudioOnDisconnectedStillEndsWithoutTruncation() {
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        try {
            val ended = CountDownLatch(1)
            var completed = false
            val controller = LiveSessionEndController(
                graceMs = 30,
                scheduler = scheduler,
                isAudioCompleted = { completed },
                isUserClosed = { false },
                onSessionEnd = { ended.countDown() },
            )
            controller.onConnected()
            controller.onDisconnected("ICE")
            completed = true
            assertTrue(ended.await(400, TimeUnit.MILLISECONDS))
            assertNull(controller.truncationReason())
        } finally {
            scheduler.shutdownNow()
        }
    }

    private fun controller(
        scheduler: java.util.concurrent.ScheduledExecutorService,
        graceMs: Long,
        onEnd: () -> Unit,
    ) = LiveSessionEndController(
        graceMs = graceMs,
        scheduler = scheduler,
        isAudioCompleted = { false },
        isUserClosed = { false },
        onSessionEnd = onEnd,
    )
}
