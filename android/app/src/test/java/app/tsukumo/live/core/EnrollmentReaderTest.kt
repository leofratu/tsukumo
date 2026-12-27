package app.tsukumo.live.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrollmentReaderTest {
    private val readers = CopyOnWriteArrayList<String>()
    private val refreshed = CountDownLatch(1)

    private fun read(): EnrollmentSnapshot {
        readers += Thread.currentThread().name
        return EnrollmentSnapshot(CoreEnrollmentState.MISSING, null)
    }

    @Test
    fun `the main thread with an empty cache reads in the background and then notifies`() {
        val reader = EnrollmentReader(::read, { refreshed.countDown() }, onMainThread = { true })

        assertEquals(CoreEnrollmentState.UNREADABLE, reader.snapshot().state)

        assertTrue(refreshed.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("core-cache"), readers.toList())
        assertEquals(CoreEnrollmentState.MISSING, reader.snapshot().state)
    }

    @Test
    fun `the main thread does not read at all when background refresh is not allowed`() {
        val reader = EnrollmentReader(
            ::read,
            { refreshed.countDown() },
            canRefreshInBackground = { false },
            onMainThread = { true },
        )

        assertEquals(CoreEnrollmentState.UNREADABLE, reader.snapshot().state)
        reader.changed()

        assertEquals(emptyList<String>(), readers.toList())
        assertEquals(1L, refreshed.count)
    }

    /** Lector cuya primera lectura se queda esperando; las demás dicen REVOKED. */
    private class HeldFirstRead {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()

        fun read(): EnrollmentSnapshot {
            if (reads.incrementAndGet() > 1) return EnrollmentSnapshot(CoreEnrollmentState.REVOKED, null)
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            return EnrollmentSnapshot(CoreEnrollmentState.MISSING, null)
        }
    }

    @Test
    fun `requests that arrive while reading are grouped into one more read`() {
        val source = HeldFirstRead()
        val reader = EnrollmentReader(source::read, {}, onMainThread = { true })

        reader.snapshot()
        assertTrue(source.entered.await(5, TimeUnit.SECONDS))
        repeat(3) { reader.readSucceeded() }
        source.release.countDown()
        awaitQuiet()

        assertEquals(2, source.reads.get())
    }
}
