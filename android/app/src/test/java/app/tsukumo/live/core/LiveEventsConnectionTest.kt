package app.tsukumo.live.core

import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveEventsConnectionTest {
    @Test
    fun `sse headers do not ask for a replay`() {
        val headers = liveEventHeaders("ab".repeat(32))
        assertEquals("Bearer " + "ab".repeat(32), headers["Authorization"])
        assertTrue(headers.keys.none { it.equals("Last-Event-ID", ignoreCase = true) })
        assertEquals(3, headers.size)
    }

    @Test
    fun `the event stream reconnects after a drop and stops on 401`() {
        var opens = 0
        val delays = mutableListOf<Long>()
        val events = mutableListOf<String>()
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = {
                opens += 1
                when (opens) {
                    1 -> scripted(listOf(": heartbeat"), failAfter = true)
                    else -> scripted(listOf("event: close", "data: {\"type\":\"close\"}", "")) {
                        client.stop()
                    }
                }
            },
            sleep = { delays += it },
            listener = object : LiveEventsClient.Listener {
                override fun onEvent(event: SseEvent) {
                    events += event.name
                }
            },
        )
        client.run()
        assertEquals(2, opens)
        assertEquals(listOf(LiveEvent.CLOSE), events)
        assertEquals(listOf(ReconnectBackoff.INITIAL_MS), delays)

        var revoked = 0
        var slept = 0
        var unauthorizedOpens = 0
        LiveEventsClient(
            connect = {
                unauthorizedOpens += 1
                throw CoreUnauthorized()
            },
            sleep = { slept += 1 },
            listener = object : LiveEventsClient.Listener {
                override fun onRevoked() {
                    revoked += 1
                }
            },
        ).run()
        assertEquals(1, unauthorizedOpens)
        assertEquals(1, revoked)
        assertEquals(0, slept)
    }

    @Test
    fun `close unblocks a reader without taking the reader lock`() {
        val body = HoldStream()
        val source = HttpLineSource(IdleConnection(body), body)
        val reader = Thread {
            runCatching { source.readLine() }
        }
        reader.start()
        assertTrue(body.awaitEntered())
        val finished = AtomicBoolean(false)
        val closer = Thread {
            source.close()
            finished.set(true)
        }
        closer.start()
        closer.join(500)
        assertFalse("close blocked on the reader lock", closer.isAlive)
        assertTrue(finished.get())
        reader.join(1_000)
        assertFalse(reader.isAlive)
    }

    @Test
    fun `stop ignores a late revocation and a late connect`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var revoked = 0
        val client = LiveEventsClient(
            connect = {
                entered.countDown()
                assertTrue(release.await(2, TimeUnit.SECONDS))
                throw CoreUnauthorized()
            },
            listener = object : LiveEventsClient.Listener {
                override fun onRevoked() {
                    revoked += 1
                }
            },
        )
        val thread = Thread { client.run() }
        thread.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        client.stop()
        release.countDown()
        thread.join(1_000)
        assertFalse(thread.isAlive)
        assertEquals(0, revoked)

        val opened = CountDownLatch(1)
        val allow = CountDownLatch(1)
        var connected = 0
        val late = LiveEventsClient(
            connect = {
                opened.countDown()
                assertTrue(allow.await(2, TimeUnit.SECONDS))
                object : LineSource {
                    override fun readLine(): String? = null
                    override fun close() = Unit
                }
            },
            listener = object : LiveEventsClient.Listener {
                override fun onConnected() {
                    connected += 1
                }
            },
        )
        val second = Thread { late.run() }
        second.start()
        assertTrue(opened.await(1, TimeUnit.SECONDS))
        late.stop()
        allow.countDown()
        second.join(1_000)
        assertFalse(second.isAlive)
        assertEquals(0, connected)
    }

    @Test
    fun `stop cancels a connect that has not returned`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = AtomicBoolean(false)
        val client = LiveEventsClient(
            connect = {
                entered.countDown()
                assertTrue(release.await(2, TimeUnit.SECONDS))
                if (cancelled.get()) throw IOException("cancelled")
                throw CoreUnauthorized()
            },
            cancel = {
                cancelled.set(true)
                release.countDown()
            },
        )
        val thread = Thread { client.run() }
        thread.start()
        assertTrue(entered.await(1, TimeUnit.SECONDS))
        client.stop()
        thread.join(1_000)
        assertFalse(thread.isAlive)
        assertTrue(cancelled.get())
    }

    @Test
    fun `an empty 200 does not reset the reconnect backoff`() {
        var opens = 0
        val delays = mutableListOf<Long>()
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = {
                opens += 1
                when (opens) {
                    1, 2 -> eof()
                    3 -> scripted(listOf(": heartbeat"), failAfter = true)
                    else -> eof { client.stop() }
                }
            },
            sleep = { delays += it },
        )
        client.run()
        assertEquals(listOf(1_000L, 2_000L, 1_000L), delays)
    }

    @Test
    fun `a connection that stays up resets the backoff`() {
        var now = 0L
        var opens = 0
        val delays = mutableListOf<Long>()
        lateinit var client: LiveEventsClient
        client = LiveEventsClient(
            connect = {
                opens += 1
                when (opens) {
                    1 -> eof()
                    2 -> eof { now += LiveEventsClient.MIN_STABLE_MS }
                    else -> eof { client.stop() }
                }
            },
            sleep = { delays += it },
            clock = { now },
            minStableMs = LiveEventsClient.MIN_STABLE_MS,
        )
        client.run()
        assertEquals(listOf(1_000L, 1_000L), delays)
    }

    private class IdleConnection(
        private val body: InputStream? = null,
    ) : HttpURLConnection(URL("https://127.0.0.1/")) {
        override fun disconnect() {
            body?.close()
        }

        override fun usingProxy(): Boolean = false

        override fun connect() = Unit
    }

    /**
     * Delivers [payload] and then blocks. [read] of a whole buffer returns
     * only the bytes still queued, so a decoder can see the CR before the
     * stream stalls.
     */

    private class HoldStream : InputStream() {
        private val entered = CountDownLatch(1)
        private val monitor = Object()

        @Volatile
        private var closed = false

        fun awaitEntered(): Boolean = entered.await(1, TimeUnit.SECONDS)

        override fun read(): Int {
            entered.countDown()
            synchronized(monitor) {
                while (!closed) monitor.wait()
            }
            return -1
        }

        override fun close() {
            synchronized(monitor) {
                closed = true
                monitor.notifyAll()
            }
        }
    }

    companion object {
        const val VECTOR = "IiIiIiIiIiIiIiIidpVkLTGIQRL6tIkjUDQr+V07Yuc="
    }
}
