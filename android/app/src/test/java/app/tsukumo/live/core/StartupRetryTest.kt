package app.tsukumo.live.core

import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class StartupRetryTest {
    private val base = URL("https://127.0.0.1:8443")

    private val pin = "sha256/" + "A".repeat(43) + "="

    private val token = "ab".repeat(32)

    @Test
    fun `a transient keystore failure is retried until the enrollment loads`() {
        val timer = FakeTimer()
        val store = store(FlakyCipher(failures = 2))
        val phases = mutableListOf<CorePhase>()
        val starts = AtomicInteger()
        val coordinator = coordinator(store, timer, phases, starts)
        try {
            coordinator.acquire()
            assertEquals(CorePhase.FAILED, coordinator.phase)
            assertEquals(1, timer.jobs.size)

            timer.runNext()
            assertEquals(CorePhase.FAILED, coordinator.phase)
            assertEquals(1, timer.jobs.size)
            assertTrue(timer.delays[1] > timer.delays[0])

            timer.runNext()
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertEquals(1, starts.get())
            assertEquals(CoreEnrollmentState.ENROLLED, coordinator.enrollmentState())
            assertTrue(phases.contains(CorePhase.FAILED))
            assertTrue(phases.contains(CorePhase.RECONNECTING))
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a long keystore failure keeps retrying instead of sticking to FAILED`() {
        val timer = FakeTimer()
        val store = store(FlakyCipher(failures = 12))
        val starts = AtomicInteger()
        val coordinator = coordinator(store, timer, mutableListOf(), starts)
        try {
            coordinator.acquire()
            repeat(12) {
                assertEquals(CorePhase.FAILED, coordinator.phase)
                assertTrue("debe quedar un reintento programado", timer.jobs.isNotEmpty())
                timer.runNext()
            }
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertEquals(1, starts.get())
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `releasing cancels a pending retry`() {
        val timer = FakeTimer()
        val store = store(FlakyCipher(failures = 5))
        val starts = AtomicInteger()
        val coordinator = coordinator(store, timer, mutableListOf(), starts)
        coordinator.acquire()
        assertEquals(1, timer.jobs.size)
        coordinator.release()
        assertEquals(1, timer.cancelled)

        timer.runNext()
        assertEquals(CorePhase.FAILED, coordinator.phase)
        assertEquals(0, starts.get())
        awaitQuiet()
    }

    @Test
    fun `an enroll during the retry wait does not open a second stream`() {
        val timer = FakeTimer()
        val store = store(FlakyCipher(failures = 1))
        val starts = AtomicInteger()
        val listeners = mutableListOf<LiveEventsClient.Listener>()
        val clients = mutableListOf<LiveEventsClient>()
        val received = mutableListOf<SseEvent>()
        val coordinator = coordinator(store, timer, mutableListOf(), starts, listeners, clients, received)
        try {
            coordinator.acquire()
            assertEquals(CorePhase.FAILED, coordinator.phase)
            assertEquals(1, timer.jobs.size)

            coordinator.enroll(base.toString(), pin, token)
            assertEquals(1, starts.get())

            timer.runNext()
            assertEquals(1, starts.get())
            listeners[0].onEvent(SseEvent("probe", "enroll"))
            assertEquals(listOf(SseEvent("probe", "enroll")), received)
        } finally {
            clients.forEach { it.stop() }
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a release and acquire during the retry wait does not open a second stream`() {
        val timer = FakeTimer()
        val store = store(FlakyCipher(failures = 1))
        val starts = AtomicInteger()
        val listeners = mutableListOf<LiveEventsClient.Listener>()
        val clients = mutableListOf<LiveEventsClient>()
        val received = mutableListOf<SseEvent>()
        val coordinator = coordinator(store, timer, mutableListOf(), starts, listeners, clients, received)
        try {
            coordinator.acquire()
            assertEquals(CorePhase.FAILED, coordinator.phase)
            assertEquals(1, timer.jobs.size)

            coordinator.release()
            assertEquals(1, timer.cancelled)
            coordinator.acquire()
            assertEquals(1, starts.get())

            timer.runNext()
            assertEquals(1, starts.get())
            listeners[0].onEvent(SseEvent("probe", "acquire"))
            assertEquals(listOf(SseEvent("probe", "acquire")), received)
        } finally {
            clients.forEach { it.stop() }
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a late retry after a failed unenroll opens nothing and keeps FAILED`() {
        val timer = FakeTimer()
        val store = store(FlakyCipher(failures = 1))
        val starts = AtomicInteger()
        val listeners = mutableListOf<LiveEventsClient.Listener>()
        val clients = mutableListOf<LiveEventsClient>()
        val coordinator = coordinator(
            store = store,
            timer = timer,
            phases = mutableListOf(),
            starts = starts,
            listeners = listeners,
            clients = clients,
            erase = { throw java.io.IOException("delete") },
        )
        try {
            coordinator.acquire()
            assertEquals(1, timer.jobs.size)
            assertFalse(coordinator.unenroll())
            assertEquals(CorePhase.FAILED, coordinator.phase)

            timer.runNext()
            assertEquals(0, starts.get())
            assertEquals(CorePhase.FAILED, coordinator.phase)
        } finally {
            clients.forEach { it.stop() }
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `the retry backs off but never gives up while the link is held`() {
        val delays = mutableListOf<Long>()
        for (attempt in 0 until 200) {
            val delay = startupRetryDelayMs(attempt)
            assertNotNull("el intento $attempt no debe rendirse", delay)
            delays += delay!!
        }
        assertTrue(delays.size >= 2)
        assertEquals(delays.sorted(), delays)
        assertTrue("el tope debe quedar entre 30 y 60 s", delays.last() in 30_000L..60_000L)
        assertNull(startupRetryDelayMs(-1))
    }

    @Test
    fun `startup retry delay doubles then caps and rejects negative attempts`() {
        assertEquals(250L, startupRetryDelayMs(0))
        assertEquals(500L, startupRetryDelayMs(1))
        assertEquals(8_000L, startupRetryDelayMs(5))
        assertEquals(45_000L, startupRetryDelayMs(8))
        assertEquals(45_000L, startupRetryDelayMs(200))
        assertNull(startupRetryDelayMs(-1))
    }

    @Test
    fun `a startup retry with no holders does not start the stream again`() {
        val store = Mockito.mock(EnrollmentStore::class.java)
        val timer = RecordingTimer()
        val c = inertCoordinator(store, timer)
        val schedule = CoreCoordinator::class.java.getDeclaredMethod("scheduleStartupRetryLocked")
        schedule.isAccessible = true
        schedule.invoke(c)
        assertTrue(timer.jobs.isNotEmpty())
        timer.jobs.removeAt(0).invoke()
    }

    private fun coordinator(
        store: EnrollmentStore,
        timer: RetryTimer,
        phases: MutableList<CorePhase>,
        starts: AtomicInteger,
        listeners: MutableList<LiveEventsClient.Listener> = mutableListOf(),
        clients: MutableList<LiveEventsClient> = mutableListOf(),
        received: MutableList<SseEvent> = mutableListOf(),
        erase: () -> Unit = { store.delete() },
    ) = CoreCoordinator(
        store = store,
        erase = erase,
        openClient = { _, listener ->
            starts.incrementAndGet()
            listeners += listener
            parkedClient(listener).also { clients += it }
        },
        checkHealth = { _, _ -> },
        probeEvents = { _, _, _ -> 200 },
        onPhase = { phases += it },
        onLiveEvent = { received += it },
        retryTimer = timer,
    )

    private fun store(cipher: TokenCipher): EnrollmentStore {
        val directory = java.nio.file.Files.createTempDirectory("core-startup-retry").toFile()
        val store = EnrollmentStore(directory, cipher)
        store.save(base, pin, token)
        return store
    }

    private class FakeTimer : RetryTimer {
        data class Job(val delay: Long, val action: () -> Unit)

        val jobs = mutableListOf<Job>()
        val delays = mutableListOf<Long>()
        var cancelled = 0

        override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
            delays += delayMillis
            jobs += Job(delayMillis, action)
            return { cancelled += 1 }
        }

        fun runNext() {
            jobs.removeAt(0).action()
        }
    }

    private fun inertCoordinator(store: EnrollmentStore, timer: RetryTimer = RecordingTimer()) = CoreCoordinator(
        store = store,
        erase = {},
        openClient = { _, _ -> throw IllegalStateException("unexpected") },
        checkHealth = { _, _ -> },
        probeEvents = { _, _, _ -> 200 },
        onPhase = {},
        retryTimer = timer,
    )
}
