package app.tsukumo.live.core

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class LiveEventsClientStopTest {
    @Test
    fun `a stop triggered by the backoff reset breaks heartbeat and event loops`() {
        for (line in listOf(": heartbeat", "data: x")) {
            val backoff = Mockito.mock(ReconnectBackoff::class.java)
            lateinit var client: LiveEventsClient
            val lines = if (line.startsWith("data")) source(line, "") else source(line)
            var connects = 0
            Mockito.doAnswer {
                client.requestStop()
                null
            }.`when`(backoff).reset()
            client = LiveEventsClient(
                connect = EventConnect {
                    if (++connects == 1) {
                        lines
                    } else {
                        client.requestStop()
                        throw IOException("done")
                    }
                },
                backoff = backoff,
                sleep = {},
            )
            client.run()
            assertEquals(1, Mockito.mockingDetails(backoff).invocations.size)
        }
    }

    @Test
    fun `a stop from the clock makes pause return immediately`() {
        var calls = 0
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect { source(null) },
            clock = {
                calls++
                if (calls == 2) client.requestStop()
                20_000L * calls
            },
            sleep = {},
        )
        client.run()
        assertEquals(2, calls)
    }

    @Test
    fun `stopping from an event listener exits through the while condition`() {
        var events = 0
        lateinit var client: LiveEventsClient
        val source = object : LineSource {
            private val lines = ArrayDeque(listOf("data: x", "", null))
            override fun readLine(): String? = lines.removeFirstOrNull()
            override fun close() {}
        }
        client = LiveEventsClient(
            connect = EventConnect { source },
            listener = object : LiveEventsClient.Listener {
                override fun onEvent(event: SseEvent) {
                    events++
                    client.requestStop()
                }
            },
            sleep = {},
        )
        client.run()
        assertEquals(1, events)
    }

    @Test
    fun `a new source replaces current and stop closes it after the old run finishes`() {
        val inFirstConnect = CountDownLatch(1)
        val inSecondConnect = CountDownLatch(1)
        val releaseFirstConnect = CountDownLatch(1)
        val releaseSecondConnect = CountDownLatch(1)
        val firstClosing = CountDownLatch(1)
        val secondClosing = CountDownLatch(1)
        val stopClosedNewSource = AtomicBoolean(false)
        val secondCloseCalls = AtomicInteger()
        var connects = 0
        lateinit var client: LiveEventsClient
        lateinit var firstRun: Thread

        val firstSource = object : LineSource {
            override fun readLine(): String? = null
            override fun close() {
                firstClosing.countDown()
                assertTrue(secondClosing.await(2, TimeUnit.SECONDS))
            }
        }
        val secondSource = object : LineSource {
            override fun readLine(): String? = null
            override fun close() {
                val call = secondCloseCalls.incrementAndGet()
                if (call == 1) {
                    secondClosing.countDown()
                    firstRun.join(2_000)
                    client.stop()
                } else {
                    stopClosedNewSource.set(true)
                }
            }
        }

        client = LiveEventsClient(
            connect = EventConnect {
                when (++connects) {
                    1 -> {
                        inFirstConnect.countDown()
                        assertTrue(releaseFirstConnect.await(2, TimeUnit.SECONDS))
                        firstSource
                    }
                    2 -> {
                        inSecondConnect.countDown()
                        assertTrue(releaseSecondConnect.await(2, TimeUnit.SECONDS))
                        secondSource
                    }
                    else -> throw IOExceptionDone()
                }
            },
            sleep = {},
        )

        firstRun = thread { client.run() }
        assertTrue(inFirstConnect.await(2, TimeUnit.SECONDS))
        val secondRun = thread { client.run() }
        assertTrue(inSecondConnect.await(2, TimeUnit.SECONDS))
        client.requestStop()
        releaseFirstConnect.countDown()
        assertTrue(firstClosing.await(2, TimeUnit.SECONDS))
        releaseSecondConnect.countDown()
        firstRun.join(2_000)
        secondRun.join(2_000)
        assertFalse(firstRun.isAlive)
        assertFalse(secondRun.isAlive)
        assertTrue("stop debe cerrar la fuente nueva que quedó vigente", stopClosedNewSource.get())
    }

    @Test
    fun `an io error in a replaced source leaves the new source current for stop`() {
        val firstReading = CountDownLatch(1)
        val releaseFirstRead = CountDownLatch(1)
        val secondReading = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val firstLoopAgain = CountDownLatch(1)
        val releaseThirdConnect = CountDownLatch(1)
        val secondCloseCalls = AtomicInteger()
        var connects = 0
        lateinit var client: LiveEventsClient

        val firstSource = object : LineSource {
            override fun readLine(): String? {
                firstReading.countDown()
                assertTrue(releaseFirstRead.await(2, TimeUnit.SECONDS))
                throw java.io.IOException("dropped")
            }
            override fun close() {}
        }
        val secondSource = object : LineSource {
            override fun readLine(): String? {
                secondReading.countDown()
                assertTrue(releaseSecond.await(2, TimeUnit.SECONDS))
                return null
            }
            override fun close() {
                secondCloseCalls.incrementAndGet()
            }
        }

        client = LiveEventsClient(
            connect = EventConnect {
                when (++connects) {
                    1 -> firstSource
                    2 -> secondSource
                    else -> {
                        firstLoopAgain.countDown()
                        assertTrue(releaseThirdConnect.await(2, TimeUnit.SECONDS))
                        throw IOExceptionDone()
                    }
                }
            },
            sleep = {},
        )

        val firstRun = thread { client.run() }
        assertTrue(firstReading.await(2, TimeUnit.SECONDS))
        val secondRun = thread { client.run() }
        assertTrue(secondReading.await(2, TimeUnit.SECONDS))
        releaseFirstRead.countDown()
        assertTrue(firstLoopAgain.await(2, TimeUnit.SECONDS))
        client.stop()
        assertEquals("stop debe cerrar la fuente nueva", 1, secondCloseCalls.get())
        releaseSecond.countDown()
        releaseThirdConnect.countDown()
        firstRun.join(2_000)
        secondRun.join(2_000)
        assertFalse(firstRun.isAlive)
        assertFalse(secondRun.isAlive)
    }

    private fun source(vararg lines: String?): LineSource {
        val queue = ArrayDeque(lines.toList())
        return object : LineSource {
            override fun readLine(): String? = queue.removeFirstOrNull()
            override fun close() {}
        }
    }

    private class IOExceptionDone : java.io.IOException()
}
