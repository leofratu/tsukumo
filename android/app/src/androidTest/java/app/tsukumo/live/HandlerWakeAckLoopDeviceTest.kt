package app.tsukumo.live

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class HandlerWakeAckLoopDeviceTest {
    @Test
    fun `posts tasks on its own thread and reports loop membership`() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val loop = HandlerWakeAckLoop()
        try {
            assertTrue(loop.isAlive)
            assertFalse(loop.isOnLoopThread())
            val ran = CountDownLatch(1)
            val onLoop = AtomicBoolean(false)
            assertTrue(loop.post {
                onLoop.set(loop.isOnLoopThread())
                ran.countDown()
            })
            assertTrue(ran.await(2, TimeUnit.SECONDS))
            assertTrue(onLoop.get())
        } finally {
            loop.quitSafely()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (loop.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
        assertFalse(loop.isAlive)
    }

    @Test
    fun `scheduling replaces the previous callback and cancel drops it`() {
        val loop = HandlerWakeAckLoop()
        try {
            val firstRan = AtomicBoolean(false)
            val secondRan = CountDownLatch(1)
            val scheduled = CountDownLatch(1)
            assertTrue(loop.post {
                loop.schedule(20) { firstRan.set(true) }
                loop.schedule(1) { secondRan.countDown() }
                scheduled.countDown()
            })
            assertTrue(scheduled.await(2, TimeUnit.SECONDS))
            assertTrue(secondRan.await(2, TimeUnit.SECONDS))
            val proof = CountDownLatch(1)
            loop.schedule(60) { proof.countDown() }
            assertTrue(proof.await(2, TimeUnit.SECONDS))
            assertFalse("la programacion anterior deberia reemplazarse", firstRan.get())
        } finally {
            loop.quitSafely()
        }

        val cancelledLoop = HandlerWakeAckLoop()
        try {
            val cancelled = AtomicBoolean(false)
            cancelledLoop.schedule(20) { cancelled.set(true) }
            cancelledLoop.cancel()
            val proof = CountDownLatch(1)
            cancelledLoop.schedule(60) { proof.countDown() }
            assertTrue(proof.await(2, TimeUnit.SECONDS))
            assertFalse("cancel deberia haber quitado el callback", cancelled.get())
        } finally {
            cancelledLoop.quitSafely()
        }
    }
}
