package app.tsukumo.live.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreCoordinatorLifecycleTest {
    @Test
    fun `constructor defaults and nested holds work`() {
        val file = dir()
        val store = EnrollmentStore(file, cipher)
        val coordinator = CoreCoordinator(
            store = store,
            erase = {},
            openClient = { _, _ -> throw IllegalStateException("no") },
            checkHealth = { _, _ -> },
            probeEvents = { _, _, _ -> 200 },
            onPhase = {},
            retryTimer = RecordingTimer(),
        )
        coordinator.acquire()
        coordinator.acquire()
        coordinator.release()
        assertEquals(CorePhase.IDLE, coordinator.phase)
        coordinator.release()
        assertEquals(CorePhase.IDLE, coordinator.phase)
    }

    @Test
    fun `active enrollment covers corrupt revoked and valid records`() {
        val file = dir()
        val savedStore = savedStore(file)
        val store = EnrollmentStore(file, ThrowingCipher())
        val errors = mutableListOf<String>()
        val c = unconnectedCoordinator(store, errors = errors)
        assertNull(c.activeEnrollment())
        assertEquals(listOf("enrollment unreadable"), errors)
        val revokedFile = dir()
        val revokedStore = savedStore(revokedFile)
        revokedStore.markRevoked()
        assertNull(unconnectedCoordinator(revokedStore).activeEnrollment())
        val validStore = savedStore()
        assertEquals(token, unconnectedCoordinator(validStore).activeEnrollment()?.token)
        assertEquals(CoreEnrollmentState.ENROLLED, unconnectedCoordinator(validStore).enrollmentState())
        assertEquals(base.toString(), unconnectedCoordinator(validStore).peek()?.baseUrl)
        assertTrue(unconnectedCoordinator(validStore).enrollmentSnapshot().state == CoreEnrollmentState.ENROLLED)
    }

    @Test
    fun `revoked start and listener callbacks update phase and events`() {
        val revokedFile = dir()
        val revokedStore = savedStore(revokedFile)
        revokedStore.markRevoked()
        val revoked = unconnectedCoordinator(revokedStore)
        revoked.acquire()
        assertTrue(revoked.phase == CorePhase.REVOKED)
        revoked.release()

        val listeners = mutableListOf<LiveEventsClient.Listener>()
        val clients = mutableListOf<LiveEventsClient>()
        val phases = mutableListOf<CorePhase>()
        val infos = mutableListOf<String>()
        val events = mutableListOf<SseEvent>()
        val store = savedStore()
        val hold = java.util.concurrent.CountDownLatch(1)
        val c = unconnectedCoordinator(
            store,
            open = { _, listener ->
                listeners += listener
                LiveEventsClient(
                    connect = {
                        hold.await()
                        throw IllegalStateException("boom")
                    },
                    listener = listener,
                ).also { clients += it }
            },
            phases = phases,
            infos = infos,
            events = events,
        )
        c.acquire()
        assertEquals(1, listeners.size)
        val listener = listeners[0]
        listener.onConnected()
        assertEquals(CorePhase.CONNECTED, c.phase)
        listener.onReconnecting(42)
        assertEquals(CorePhase.RECONNECTING, c.phase)
        assertTrue(infos.any { it.contains("sse reconnect in 42ms") })
        listener.onEvent(SseEvent("probe", "x"))
        assertEquals(listOf(SseEvent("probe", "x")), events)
        hold.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline && c.phase != CorePhase.FAILED) Thread.sleep(5)
        assertTrue(c.phase == CorePhase.FAILED)
        c.release()
        assertEquals(token, c.activeEnrollment()?.token)
    }

    @Test
    fun `the default live event sink swallows session events`() {
        val store = savedStore()
        var listener: LiveEventsClient.Listener? = null
        val c = CoreCoordinator(
            store = store,
            erase = {},
            openClient = { _, l ->
                listener = l
                LiveEventsClient(connect = { throw java.io.IOException("down") }, listener = l)
            },
            checkHealth = { _, _ -> },
            probeEvents = { _, _, _ -> 200 },
            onPhase = {},
            retryTimer = RecordingTimer(),
        )
        c.acquire()
        listener?.onEvent(SseEvent("message", "{}"))
        c.release()
        assertEquals(token, c.activeEnrollment()?.token)
    }

    @Test
    fun `active enrollment is null when nothing is saved`() {
        val c = unconnectedCoordinator(EnrollmentStore(dir(), cipher))
        assertNull(c.activeEnrollment())
    }

    @Test
    fun `starting the link with a readable enrollment announces the snapshot`() {
        val store = corruptToggleStore()
        store.save(base, pin, oldToken)
        val timer = FakeTimer()
        var changes = 0
        val coordinator = coordinator(store, timer, onEnrollmentChanged = { changes += 1 })
        try {
            coordinator.acquire()
            assertEquals(1, changes)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `the same failed phase is not republished on every retry`() {
        val cipher = FlakyCipher(failures = 3)
        val directory = java.nio.file.Files.createTempDirectory("core-round2-phases").toFile()
        val store = EnrollmentStore(directory, cipher)
        store.save(base, pin, oldToken)
        val timer = FakeTimer()
        val phases = mutableListOf<CorePhase>()
        val coordinator = coordinator(store, timer, onPhase = { phases += it })
        try {
            coordinator.acquire()
            assertEquals(listOf(CorePhase.FAILED), phases)
            repeat(3) { timer.runNext() }
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertEquals(1, phases.count { it == CorePhase.FAILED })
            assertEquals(CorePhase.RECONNECTING, phases.last())
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `enrollment changes are announced even when the phase stays the same`() {
        val store = corruptToggleStore()
        val timer = FakeTimer()
        var changes = 0
        val coordinator = coordinator(store, timer, onEnrollmentChanged = { changes += 1 })
        try {
            coordinator.enroll(base.toString(), pin, oldToken)
            assertTrue(changes >= 1)
            val before = changes
            assertTrue(coordinator.unenroll())
            assertTrue(changes > before)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    private fun corruptToggleStore(loadFailsOnly: Boolean = false): CorruptToggleStore {
        val directory = java.nio.file.Files.createTempDirectory("core-round2-toggle").toFile()
        return CorruptToggleStore(
            directory,
            AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 3 }, "AES")),
            loadFailsOnly,
        )
    }

    private class CorruptToggleStore(
        directory: java.io.File,
        cipher: TokenCipher,
        private val loadFailsOnly: Boolean,
    ) : EnrollmentStore(directory, cipher) {
        @Volatile var unreadable = false

        override fun load(): StoredEnrollment? {
            if (unreadable) throw CorruptEnrollment()
            return super.load()
        }

        override fun tokenFingerprint(): String? {
            if (unreadable && !loadFailsOnly) throw CorruptEnrollment()
            return super.tokenFingerprint()
        }
    }
}
