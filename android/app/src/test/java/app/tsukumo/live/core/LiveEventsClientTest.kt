package app.tsukumo.live.core

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.mockConstruction

class LiveEventsClientTest {
    private class FakeSource(
        private val lines: MutableList<String?> = mutableListOf(),
        val onRead: ((Int) -> Unit)? = null,
        val onClose: () -> Unit = {},
        private val readError: IOException? = null,
    ) : LineSource {
        var reads = 0
        var closed = 0

        override fun readLine(): String? {
            reads++
            onRead?.invoke(reads)
            if (lines.isEmpty()) return readError?.let { throw it }
            return lines.removeAt(0)
        }

        override fun close() {
            closed++
            onClose()
        }
    }

    @Test
    fun `run reports connection events and reconnects after a drop`() {
        val sources = ArrayDeque<LineSource>()
        val first = FakeSource(
            mutableListOf("data: hi", "", ": heartbeat", ": note", null),
        )
        val second = FakeSource(mutableListOf(null))
        sources += first
        sources += second
        val events = mutableListOf<String>()
        val heartbeats = mutableListOf<Long>()
        val reconnects = mutableListOf<Long>()
        var connected = 0
        var connects = 0
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect {
                connects++
                if (connects <= 2) {
                    sources.removeFirst()
                } else {
                    client.requestStop()
                    throw IOException("done")
                }
            },
            listener = object : LiveEventsClient.Listener {
                override fun onConnected() { connected++ }
                override fun onHeartbeat() { heartbeats += 1 }
                override fun onEvent(event: SseEvent) { events += event.data }
                override fun onReconnecting(delayMs: Long) { reconnects += delayMs }
            },
            sleep = { delay -> if (delay > 0) reconnects += -delay },
            clock = { 0L },
            minStableMs = 10_000L,
        )
        client.run()

        assertEquals(listOf("hi"), events)
        assertEquals(2, connected)
        assertTrue(heartbeats.contains(1L))
        assertTrue(reconnects.contains(1_000L))
        assertTrue(reconnects.contains(-1_000L))
        assertEquals(1, first.closed)
        assertEquals(1, second.closed)
    }

    @Test
    fun `the default listener ignores every callback path`() {
        var connects = 0
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect {
                connects += 1
                if (connects == 1) {
                    FakeSource(mutableListOf(": heartbeat", "data: x", "", null))
                } else {
                    client.requestStop()
                    throw IOException("done")
                }
            },
            sleep = {},
            clock = { 0L },
            minStableMs = 10_000L,
        )
        client.run()
        assertEquals(2, connects)

        var revokedConnects = 0
        val revoked = LiveEventsClient(
            connect = EventConnect {
                revokedConnects += 1
                throw CoreUnauthorized()
            },
        )
        revoked.run()
        assertEquals(1, revokedConnects)
    }

    @Test
    fun `stop closes the source that is still current after another run finishes`() {
        val bReading = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val aConnected = CountDownLatch(1)
        val aClosed = CountDownLatch(1)
        var connects = 0
        var bClosed = 0
        var aClosedCalls = 0
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect {
                connects += 1
                if (connects == 1) {
                    object : LineSource {
                        override fun readLine(): String? {
                            bReading.countDown()
                            releaseB.await(2, TimeUnit.SECONDS)
                            client.requestStop()
                            return null
                        }

                        override fun close() {
                            bClosed++
                        }
                    }
                } else {
                    object : LineSource {
                        override fun readLine(): String? {
                            aClosed.await(2, TimeUnit.SECONDS)
                            return null
                        }

                        override fun close() {
                            aClosedCalls++
                            aClosed.countDown()
                        }
                    }
                }
            },
            listener = object : LiveEventsClient.Listener {
                override fun onConnected() {
                    if (connects == 2) aConnected.countDown()
                }
            },
            sleep = {},
            clock = { 0L },
            minStableMs = 10_000L,
        )
        val bThread = thread { client.run() }
        assertTrue(bReading.await(2, TimeUnit.SECONDS))
        val aThread = thread { client.run() }
        assertTrue(aConnected.await(2, TimeUnit.SECONDS))
        releaseB.countDown()
        bThread.join(2_000)
        assertFalse(bThread.isAlive)
        assertEquals(1, bClosed)
        client.stop()
        assertTrue("stop deberia cerrar la fuente vigente", aClosed.await(2, TimeUnit.SECONDS))
        assertTrue("stop deberia cerrar la fuente vigente", aClosedCalls >= 1)
        aThread.join(2_000)
        assertFalse(aThread.isAlive)
    }

    @Test
    fun `a revoked token stops the loop and reports revoked`() {
        var revoked = 0
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect {
                throw CoreUnauthorized()
            },
            listener = object : LiveEventsClient.Listener {
                override fun onRevoked() { revoked++ }
            },
        )
        client.run()
        assertEquals(1, revoked)

        var revokedWhileStopped = 0
        lateinit var stopped: LiveEventsClient
        stopped = LiveEventsClient(
            connect = EventConnect {
                stopped.requestStop()
                throw CoreUnauthorized()
            },
            listener = object : LiveEventsClient.Listener {
                override fun onRevoked() { revokedWhileStopped++ }
            },
        )
        stopped.run()
        assertEquals(0, revokedWhileStopped)
    }

    @Test
    fun `an IOException before connecting waits unless stop was requested`() {
        val delays = mutableListOf<Long>()
        var calls = 0
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect {
                calls++
                if (calls == 1) throw IOException("down")
                client.requestStop()
                throw IOException("down again")
            },
            listener = object : LiveEventsClient.Listener {
                override fun onReconnecting(delayMs: Long) { delays += delayMs }
            },
            sleep = {},
        )
        client.run()
        assertEquals(listOf(1_000L), delays)
        assertEquals(2, calls)
    }

    @Test
    fun `stopping from another thread closes the current source`() {
        val readStarted = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.CountDownLatch(1)
        val source = object : LineSource {
            override fun readLine(): String? {
                readStarted.countDown()
                closed.await(2, java.util.concurrent.TimeUnit.SECONDS)
                return null
            }

            override fun close() {
                closed.countDown()
            }
        }
        val client = LiveEventsClient(
            connect = EventConnect { source },
            sleep = {},
        )
        val runner = Thread { client.run() }
        runner.start()
        assertTrue(readStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        client.stop()
        assertTrue(closed.await(2, java.util.concurrent.TimeUnit.SECONDS))
        runner.join(2_000)
        assertFalse(runner.isAlive)
    }

    @Test
    fun `a failed source closes and stops when stopped during read`() {
        val closed = java.util.concurrent.atomic.AtomicInteger()
        lateinit var client: LiveEventsClient
        var connects = 0
        val source = FakeSource(
            onRead = { client.requestStop() },
            onClose = { closed.incrementAndGet() },
            readError = IOException("closed"),
        )
        client = LiveEventsClient(
            connect = EventConnect {
                connects++
                source
            },
            sleep = {},
        )
        client.run()
        assertEquals(1, connects)
        assertEquals(1, closed.get())
    }

    @Test
    fun `an interrupted wait sets stopped and restores the interrupt flag`() {
        val delays = mutableListOf<Long>()
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect { FakeSource(mutableListOf(null)) },
            listener = object : LiveEventsClient.Listener {
                override fun onReconnecting(delayMs: Long) { delays += delayMs }
            },
            sleep = { throw InterruptedException("stop") },
        )
        try {
            client.run()
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(listOf(1_000L), delays)
        assertFalse(delays.isEmpty())
    }

    @Test
    fun `default construction uses the real clock and sleeps once before stopping`() {
        var connects = 0
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect {
                connects++
                if (connects == 1) {
                    FakeSource(mutableListOf(null))
                } else {
                    client.requestStop()
                    throw CoreUnauthorized()
                }
            },
        )
        client.run()
        assertEquals(2, connects)
    }

    @Test
    fun `a source returned while stopping is closed before it is used`() {
        lateinit var client: LiveEventsClient
        var connected = 0
        val source = FakeSource(mutableListOf("data: x"))
        client = LiveEventsClient(
            connect = EventConnect {
                client.requestStop()
                source
            },
            listener = object : LiveEventsClient.Listener {
                override fun onConnected() { connected++ }
            },
        )
        client.run()
        assertEquals(0, connected)
        assertEquals(1, source.closed)
    }

    @Test
    fun `a stop requested during a read ends the loop before parsing`() {
        val events = mutableListOf<String>()
        lateinit var client: LiveEventsClient
        val source = FakeSource(
            mutableListOf("data: x", "data: y"),
            onRead = { client.requestStop() },
        )
        client = LiveEventsClient(
            connect = EventConnect { source },
            listener = object : LiveEventsClient.Listener {
                override fun onEvent(event: SseEvent) { events += event.data }
            },
            sleep = {},
        )
        client.run()
        assertTrue(events.isEmpty())
    }

    @Test
    fun `the default listener ignores every event`() {
        val source = FakeSource(mutableListOf(": heartbeat", ": note", "", "data: x", null))
        var connects = 0
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = EventConnect {
                connects++
                if (connects == 1) {
                    source
                } else {
                    client.requestStop()
                    throw java.io.IOException("done")
                }
            },
            sleep = {},
        )
        client.run()
        assertEquals(2, connects)
        assertEquals(1, source.closed)
    }

    @Test
    fun `an event delivered before any stop takes the not-stopped branch`() {
        val events = mutableListOf<String>()
        var connects = 0
        lateinit var client: LiveEventsClient
        val source = FakeSource(mutableListOf("data: x", "", null))
        client = LiveEventsClient(
            connect = EventConnect {
                if (++connects == 1) {
                    source
                } else {
                    client.requestStop()
                    throw IOException("done")
                }
            },
            listener = object : LiveEventsClient.Listener {
                override fun onEvent(event: SseEvent) { events += event.data }
            },
            sleep = {},
        )
        client.run()
        assertEquals(listOf("x"), events)
    }

    @Test
    fun `comment and blank lines yield null parser items before the event`() {
        val events = mutableListOf<String>()
        var connects = 0
        lateinit var client: LiveEventsClient
        val source = FakeSource(mutableListOf(": note", "event: named", "id: 1", "retry: 100", "data:", "", "data: y", "", null))
        client = LiveEventsClient(
            connect = EventConnect {
                if (++connects == 1) {
                    source
                } else {
                    client.requestStop()
                    throw IOException("done")
                }
            },
            listener = object : LiveEventsClient.Listener {
                override fun onEvent(event: SseEvent) { events += event.data }
            },
            sleep = {},
        )
        client.run()
        assertEquals(listOf("", "y"), events)
    }

    @Test
    fun `a real null parser item is ignored by the loop`() {
        val parser = Mockito.mock(SseParser::class.java)
        Mockito.`when`(parser.push(Mockito.anyString())).thenReturn(null)
        val construction = mockConstruction(SseParser::class.java) { _, _ -> parser }
        val events = mutableListOf<String>()
        try {
            lateinit var client: LiveEventsClient
            var connects = 0
            val lines = source("data: x", "", null)
            client = LiveEventsClient(
                connect = EventConnect {
                    if (++connects == 1) {
                        lines
                    } else {
                        client.requestStop()
                        throw IOException("done")
                    }
                },
                listener = object : LiveEventsClient.Listener {
                    override fun onEvent(event: SseEvent) { events += event.data }
                },
                sleep = {},
            )
            client.run()
        } finally {
            construction.close()
        }
        assertTrue(events.isEmpty())
    }

    private fun source(vararg lines: String?): LineSource {
        val queue = ArrayDeque(lines.toList())
        return object : LineSource {
            override fun readLine(): String? = queue.removeFirstOrNull()
            override fun close() {}
        }
    }
}
