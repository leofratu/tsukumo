package app.tsukumo.live

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.anyLong
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.concurrent.atomic.AtomicBoolean

class HandlerWakeAckLoopTest {
    private class Fixture : AutoCloseable {
        val looper: Looper = mock(Looper::class.java)
        val threadConstruction = mockConstruction(HandlerThread::class.java) { mock, _ ->
            `when`(mock.looper).thenReturn(looper)
            `when`(mock.isAlive).thenReturn(true)
        }
        val handlerConstruction = mockConstruction(Handler::class.java) { mock, _ ->
            `when`(mock.post(any(Runnable::class.java))).thenReturn(true)
            `when`(mock.postDelayed(any(Runnable::class.java), anyLong())).thenReturn(true)
        }
        val loop = HandlerWakeAckLoop()
        val thread: HandlerThread = threadConstruction.constructed().single()
        val handler: Handler = handlerConstruction.constructed().single()

        override fun close() {
            handlerConstruction.close()
            threadConstruction.close()
        }
    }

    @Test
    fun `loop exposes the handler thread state and delegates lifecycle calls`() {
        val f = Fixture()
        try {
            assertSame(f.handler, f.loop.focusHandler)
            assertTrue(f.loop.isAlive)
            val block = Runnable { }
            assertTrue(f.loop.post { block.run() })
            verify(f.handler).post(any(Runnable::class.java))
            f.loop.quitSafely()
            verify(f.thread).quitSafely()
            assertTrue(f.threadConstruction.constructed().size == 1)
            assertTrue(f.handlerConstruction.constructed().size == 1)
        } finally {
            f.close()
        }
    }

    @Test
    fun `isOnLoopThread compares the current looper with the handler thread looper`() {
        val f = Fixture()
        val statics = mockStatic(Looper::class.java)
        try {
            statics.`when`<Looper?> { Looper.myLooper() }.thenReturn(f.looper)
            assertTrue(f.loop.isOnLoopThread())
            statics.`when`<Looper?> { Looper.myLooper() }.thenReturn(null)
            assertFalse(f.loop.isOnLoopThread())
        } finally {
            statics.close()
            f.close()
        }
    }

    @Test
    fun `schedule replaces a pending callback and cancel removes it`() {
        val f = Fixture()
        try {
            val first = AtomicBoolean()
            val second = AtomicBoolean()

            f.loop.schedule(10L) { first.set(true) }
            val firstToken = lastPostDelayed(f.handler, 10L)

            f.loop.schedule(20L) { second.set(true) }
            verify(f.handler).removeCallbacks(firstToken)
            val secondToken = lastPostDelayed(f.handler, 20L)

            // Running the old token must not clear the new pending callback,
            // but its own callback still runs.
            firstToken.run()
            assertTrue(first.get())
            assertFalse(second.get())
            secondToken.run()
            assertTrue(second.get())

            // The second token cleared pending, so cancelling does nothing.
            f.loop.cancel()
            assertEquals(1, removeCallbacksCount(f.handler))

            // Schedule once more and cancel while pending.
            f.loop.schedule(30L) {}
            val thirdToken = lastPostDelayed(f.handler, 30L)
            f.loop.cancel()
            assertEquals(2, removeCallbacksCount(f.handler))
            verify(f.handler).removeCallbacks(thirdToken)
            // Cancelling again does not touch the already removed callback.
            f.loop.cancel()
            assertEquals(2, removeCallbacksCount(f.handler))
        } finally {
            f.close()
        }
    }

    private fun lastPostDelayed(handler: Handler, expectedDelay: Long): Runnable {
        val invocation = org.mockito.Mockito.mockingDetails(handler).invocations
            .last { it.method.name == "postDelayed" }
        assertEquals(expectedDelay, invocation.getArgument<Long>(1))
        return invocation.getArgument(0) as Runnable
    }

    private fun removeCallbacksCount(handler: Handler): Int =
        org.mockito.Mockito.mockingDetails(handler).invocations
            .count { it.method.name == "removeCallbacks" }

    @Test
    fun `a handler construction failure quits the started thread`() {
        val threadConstruction = mockConstruction(HandlerThread::class.java) { mock, _ ->
            `when`(mock.looper).thenThrow(IllegalStateException("no looper"))
        }
        try {
            val error = assertThrows(IllegalStateException::class.java) {
                HandlerWakeAckLoop()
            }
            assertEquals("no looper", error.message)
            val constructed = threadConstruction.constructed()
            assertTrue(constructed.isNotEmpty())
            verify(constructed.first()).quitSafely()
        } finally {
            threadConstruction.close()
        }
    }
}
