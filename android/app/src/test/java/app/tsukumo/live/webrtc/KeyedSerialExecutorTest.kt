package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class KeyedSerialExecutorTest {
    @Test
    fun `tasks for the same key keep the arrival order and never overlap`() {
        val pool = Executors.newFixedThreadPool(4)
        val done = CountDownLatch(3)
        val events = mutableListOf<String>()
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)
        try {
            val executor = KeyedSerialExecutor(pool)
            for (index in 1..3) {
                executor.execute("dispositivo:tele") {
                    val nowActive = active.incrementAndGet()
                    maxActive.updateAndGet { maxOf(it, nowActive) }
                    synchronized(events) { events += "start$index" }
                    Thread.sleep(40)
                    synchronized(events) { events += "end$index" }
                    active.decrementAndGet()
                    done.countDown()
                }
            }
            assertTrue(done.await(3, TimeUnit.SECONDS))
            assertEquals(
                listOf("start1", "end1", "start2", "end2", "start3", "end3"),
                synchronized(events) { events.toList() },
            )
            assertEquals(1, maxActive.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `tasks for different keys run at the same time`() {
        val pool = Executors.newFixedThreadPool(4)
        val started = CountDownLatch(2)
        val release = CountDownLatch(1)
        try {
            val executor = KeyedSerialExecutor(pool)
            executor.execute("dispositivo:tele") {
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            executor.execute("dispositivo:tv") {
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `a full queue is rejected instead of growing`() {
        val pool = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val executor = KeyedSerialExecutor(pool, maxQueuedPerKey = 1)
            executor.execute("luz") {
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
            assertTrue(started.await(1, TimeUnit.SECONDS))
            executor.execute("luz") { }
            try {
                executor.execute("luz") { }
                fail("la cola llena debia rechazar")
            } catch (_: RejectedExecutionException) {
                // Esperado.
            }
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `a closed executor rejects new work`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            val executor = KeyedSerialExecutor(pool)
            executor.close()
            try {
                executor.execute("luz") { }
                fail("un ejecutor cerrado debia rechazar")
            } catch (_: RejectedExecutionException) {
                // Esperado.
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a task already dispatched does not run after close`() {
        val captured = mutableListOf<Runnable>()
        val delegate = Executor { captured += it }
        val ran = AtomicInteger(0)
        val executor = KeyedSerialExecutor(delegate)
        executor.execute("luz") { ran.incrementAndGet() }
        executor.close()
        captured.single().run()
        assertEquals(0, ran.get())
    }

    @Test
    fun `closing while a task runs removes its lane without crashing`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = KeyedSerialExecutor(Executor { it.run() })
        val runner = Thread {
            executor.execute("luz") {
                started.countDown()
                release.await(2, TimeUnit.SECONDS)
            }
        }.apply { isDaemon = true; start() }
        assertTrue(started.await(1, TimeUnit.SECONDS))
        executor.close()
        release.countDown()
        runner.join(2_000)
        assertTrue("el hilo del carril no termino", !runner.isAlive)
        try {
            executor.execute("luz") { }
            fail("un ejecutor cerrado debia rechazar")
        } catch (_: RejectedExecutionException) {
        }
    }

    @Test
    fun `a delegate that closes the executor before rejecting has no pending lane to clean`() {
        lateinit var executor: KeyedSerialExecutor
        val delegate = Executor {
            executor.close()
            throw RejectedExecutionException("pool detenido")
        }
        executor = KeyedSerialExecutor(delegate)
        try {
            executor.execute("luz") { }
            fail("el rechazo debia propagarse")
        } catch (_: RejectedExecutionException) {
        }
    }

    @Test
    fun `a non rejection failure from the delegate frees the lane`() {
        val pool = Executors.newSingleThreadExecutor()
        val attempts = AtomicInteger(0)
        val ran = CountDownLatch(1)
        val delegate = Executor { task ->
            if (attempts.getAndIncrement() == 0) error("delegate roto")
            pool.execute(task)
        }
        try {
            val executor = KeyedSerialExecutor(delegate)
            try {
                executor.execute("luz") { }
                fail("el error del delegate debia propagarse")
            } catch (_: IllegalStateException) {
                // Esperado.
            }
            executor.execute("luz") { ran.countDown() }
            assertTrue("el carril quedo trabado", ran.await(2, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `queued tasks are rejected when the delegate stops mid lane`() {
        val stored = mutableListOf<Runnable>()
        val dispatches = AtomicInteger(0)
        val delegate = Executor { task ->
            if (dispatches.getAndIncrement() == 0) stored += task
            else throw RejectedExecutionException("pool detenido")
        }
        val executor = KeyedSerialExecutor(delegate)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queuedRan = AtomicInteger(0)
        val queuedRejected = AtomicInteger(0)
        val rejectedRan = AtomicInteger(0)
        executor.execute("luz") {
            started.countDown()
            release.await(2, TimeUnit.SECONDS)
        }
        val worker = Thread {
            stored.single().run()
        }.apply { isDaemon = true; start() }
        assertTrue(started.await(1, TimeUnit.SECONDS))
        executor.execute("luz", { queuedRan.incrementAndGet() }) { queuedRejected.incrementAndGet() }
        executor.execute("luz", { rejectedRan.incrementAndGet() }) { queuedRejected.incrementAndGet() }
        release.countDown()
        worker.join(2_000)
        assertEquals(0, queuedRan.get())
        assertEquals(0, rejectedRan.get())
        assertEquals(2, queuedRejected.get())
    }
}
