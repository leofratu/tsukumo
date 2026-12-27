package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class Group4PlayoutRenewalTest {
    @Test
    fun `apply to new target skips submission when a pass is already scheduled`() {
        val executor = FakeExecutor(hold = true)
        val playout = TrialAudioPlayout(executor) { true }
        try {
            var firstApplied: Boolean? = null
            playout.setTarget { firstApplied = it }
            assertEquals(1, executor.executeCalls.get())

            var setterCalls = 0
            playout.applyToNewTarget { setterCalls += 1 }
            assertEquals(1, setterCalls)
            assertEquals(1, executor.executeCalls.get())
        } finally {
            playout.close(100)
            executor.runHeld()
        }
    }

    @Test
    fun `a rejected executor task clears the scheduled mark for later passes`() {
        val executor = FakeExecutor(failExecute = true)
        val playout = TrialAudioPlayout(executor) { true }
        val applied = mutableListOf<Boolean>()
        playout.setTarget { applied += it }
        assertTrue(executor.executeFailures.get() >= 1)
        executor.failExecute = false
        playout.setWanted(true)
        playout.refresh()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && applied.lastOrNull() != true) Thread.sleep(2)
        assertEquals(listOf(true), applied)
        playout.close(1_000)
    }

    @Test
    fun `an interrupted await during close still shuts the executor down now`() {
        val executor = FakeExecutor(interruptAwait = true)
        val playout = TrialAudioPlayout(executor) { true }
        playout.close(100)
        assertTrue(executor.shutdownNowCalled.get())
    }

    @Test
    fun `a renewal stopped by budget ignores a stale scheduled tick`() {
        var now = 0L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var calls = 0
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delay, task -> scheduled += (now + delay) to task },
            dispatchNetwork = { it() },
            renew = {
                calls++
                RenewOutcome.Budget
            },
            onExtended = {},
            onExpired = {},
        )
        controller.start()
        val tick = scheduled.first { it.first == 60_000L }.second
        now = 60_000
        tick()
        assertEquals(1, calls)
        now = 60_001
        tick()
        assertEquals(1, calls)
        controller.onClosed()
    }

    @Test
    fun `a renewal stopped by budget schedules no new renew tick when started again`() {
        var now = 0L
        val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
        var calls = 0
        val controller = SessionRenewal(
            renewable = true,
            initialCapSeconds = 120,
            clockMs = { now },
            schedule = { delay, task -> scheduled += (now + delay) to task },
            dispatchNetwork = { it() },
            renew = {
                calls++
                RenewOutcome.Budget
            },
            onExtended = {},
            onExpired = {},
        )
        controller.start()
        val tick = scheduled.first { it.first == 60_000L }.second
        now = 60_000
        tick()
        assertEquals(1, calls)

        scheduled.clear()
        controller.start()
        assertEquals(1, scheduled.size)
        assertEquals(120_000L, scheduled.single().first)
        assertEquals(1, calls)
        controller.onClosed()
    }

    @Test
    fun `closing reentrantly from isOpen aborts applyToNewTarget before invoking the setter`() {
        val executor = FakeExecutor(hold = true)
        lateinit var playout: TrialAudioPlayout
        var armed = false
        playout = TrialAudioPlayout(executor) {
            if (armed) playout.close(100)
            true
        }
        val calls = mutableListOf<Boolean>()
        try {
            playout.setWanted(true)
            armed = true
            playout.applyToNewTarget { calls += it }
            assertTrue(calls.isEmpty())
        } finally {
            playout.close(100)
            executor.runHeld()
        }
    }

    @Test
    fun `closing reentrantly from the target setter skips a new pass submission`() {
        val executor = FakeExecutor(hold = true)
        val playout = TrialAudioPlayout(executor) { true }
        var setterCalls = 0
        try {
            playout.applyToNewTarget {
                setterCalls += 1
                playout.close(100)
            }
            assertEquals(1, setterCalls)
            assertEquals(1, executor.executeCalls.get())
        } finally {
            executor.runHeld()
        }
    }

    @Test
    fun `a throwing target setter still schedules a later pass`() {
        val executor = FakeExecutor(hold = true)
        val playout = TrialAudioPlayout(executor) { true }
        try {
            org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                playout.applyToNewTarget { throw IllegalStateException("setter failed") }
            }
            assertEquals(1, executor.executeCalls.get())
        } finally {
            playout.close(100)
            executor.runHeld()
        }
    }

    @Test
    fun `a target setter that closes and throws does not schedule another pass`() {
        val executor = FakeExecutor(hold = true)
        val playout = TrialAudioPlayout(executor) { true }
        var calls = 0
        try {
            org.junit.Assert.assertThrows(IllegalStateException::class.java) {
                playout.applyToNewTarget {
                    calls += 1
                    playout.close(100)
                    throw IllegalStateException("setter failed")
                }
            }
            assertEquals(1, calls)
            assertEquals(1, executor.executeCalls.get())
        } finally {
            executor.runHeld()
        }
    }

    private class FakeExecutor(
        var failExecute: Boolean = false,
        private val interruptAwait: Boolean = false,
        private val hold: Boolean = false,
    ) : ExecutorService {
        val executeFailures = AtomicInteger()
        val executeCalls = AtomicInteger()
        val shutdownNowCalled = AtomicBoolean(false)
        private val held = mutableListOf<Runnable>()
        private val delegate = Executors.newSingleThreadExecutor()

        override fun execute(command: Runnable) {
            executeCalls.incrementAndGet()
            if (failExecute) {
                executeFailures.incrementAndGet()
                throw RejectedExecutionException("full")
            }
            if (hold) {
                synchronized(held) { held += command }
            } else {
                delegate.execute(command)
            }
        }

        fun runHeld() {
            val copy = synchronized(held) { held.toList().also { held.clear() } }
            copy.forEach { it.run() }
        }

        override fun shutdown() {
            delegate.shutdown()
        }

        override fun shutdownNow(): MutableList<Runnable> {
            shutdownNowCalled.set(true)
            return delegate.shutdownNow()
        }

        override fun isShutdown(): Boolean = delegate.isShutdown
        override fun isTerminated(): Boolean = delegate.isTerminated
        override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean {
            if (interruptAwait) throw InterruptedException("interrupted")
            return delegate.awaitTermination(timeout, unit)
        }
        override fun <T> submit(task: java.util.concurrent.Callable<T>): java.util.concurrent.Future<T> =
            delegate.submit(task)
        override fun <T> submit(task: Runnable, result: T): java.util.concurrent.Future<T> =
            delegate.submit(task, result)
        override fun submit(task: Runnable): java.util.concurrent.Future<*> = delegate.submit(task)
        override fun <T> invokeAll(tasks: MutableCollection<out java.util.concurrent.Callable<T>>): MutableList<java.util.concurrent.Future<T>> =
            delegate.invokeAll(tasks)
        override fun <T> invokeAll(
            tasks: MutableCollection<out java.util.concurrent.Callable<T>>,
            timeout: Long,
            unit: TimeUnit,
        ): MutableList<java.util.concurrent.Future<T>> = delegate.invokeAll(tasks, timeout, unit)
        override fun <T> invokeAny(tasks: MutableCollection<out java.util.concurrent.Callable<T>>): T =
            delegate.invokeAny(tasks)
        override fun <T> invokeAny(
            tasks: MutableCollection<out java.util.concurrent.Callable<T>>,
            timeout: Long,
            unit: TimeUnit,
        ): T = delegate.invokeAny(tasks, timeout, unit)
    }
}
