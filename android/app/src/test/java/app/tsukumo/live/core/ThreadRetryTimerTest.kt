package app.tsukumo.live.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadRetryTimerTest {
    @Test
    fun `schedule runs the action once when it is not cancelled`() {
        val ran = CountDownLatch(1)
        val calls = AtomicInteger()
        ThreadRetryTimer.schedule(0L) {
            calls.incrementAndGet()
            ran.countDown()
        }
        assertTrue("la accion no corrio a tiempo", ran.await(3, TimeUnit.SECONDS))
        assertEquals(1, calls.get())
    }

    @Test
    fun `cancel interrupts the sleeping timer and never runs the action`() {
        val calls = AtomicInteger()
        val cancel = ThreadRetryTimer.schedule(60_000L) { calls.incrementAndGet() }
        cancel()
        cancel()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (retryThreadAlive() && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertFalse("el hilo del temporizador quedo vivo", retryThreadAlive())
        assertEquals(0, calls.get())
    }

    @Test
    fun `thread retry timer runs delayed action and cancellation interrupts it`() {
        val ran = java.util.concurrent.CountDownLatch(1)
        val cancel = ThreadRetryTimer.schedule(10) { ran.countDown() }
        assertTrue(ran.await(2, TimeUnit.SECONDS))
        cancel()
        val notRun = java.util.concurrent.CountDownLatch(1)
        val cancelLong = ThreadRetryTimer.schedule(5_000) { notRun.countDown() }
        cancelLong()
        assertFalse(notRun.await(100, TimeUnit.MILLISECONDS))
        val cancelInterrupt = ThreadRetryTimer.schedule(60_000) { notRun.countDown() }
        cancelInterrupt()
        assertFalse(notRun.await(50, TimeUnit.MILLISECONDS))
    }

    private fun retryThreadAlive(): Boolean =
        Thread.getAllStackTraces().keys.any { thread ->
            thread.isAlive && thread.name == "core-retry"
        }
}
