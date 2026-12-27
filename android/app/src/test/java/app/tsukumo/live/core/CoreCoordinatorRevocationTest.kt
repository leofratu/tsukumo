package app.tsukumo.live.core

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class CoreCoordinatorRevocationTest {
    @After
    fun cleanThreads() {
        awaitQuiet()
    }

    @Test
    fun `markRevoked drops the token and stops like an sse 401`() {
        val store = enrollment()
        val coordinator = startCountingCoordinator(store, AtomicInteger()) { store.delete() }
        try {
            coordinator.acquire()
            coordinator.markRevoked(store.load()!!.token)
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertTrue(store.peek()!!.revoked)
            assertEquals("", store.load()?.token)
            assertNull(coordinator.activeEnrollment())
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `revokeCurrent erases the saved enrollment and publishes revoked`() {
        val store = EnrollmentStore(dir(), cipher)
        store.save(base, pin, oldToken)
        val coordinator = coordinator(store)
        try {
            coordinator.acquire()
            coordinator.revokeCurrent()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())
            assertTrue(store.load()!!.revoked)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `revokeCurrent ignores an empty or revoked store`() {
        val empty = EnrollmentStore(dir(), cipher)
        val emptyCoordinator = coordinator(empty)
        emptyCoordinator.revokeCurrent()
        assertEquals(CorePhase.IDLE, emptyCoordinator.phase)

        val file = dir()
        file.resolve(EnrollmentStore.FILE_NAME).writeText("url=${base}\npin=${pin}\ntoken=\nrevoked=1\n")
        val revokedStore = EnrollmentStore(file, cipher)
        val revokedCoordinator = coordinator(revokedStore)
        revokedCoordinator.revokeCurrent()
        assertEquals(CorePhase.IDLE, revokedCoordinator.phase)
    }

    @Test
    fun `revokeCurrent ignores an enrollment with an empty token`() {
        val store = EmptyTokenStore(oldToken)
        store.emptyToken = true
        val coordinator = coordinator(store)
        coordinator.revokeCurrent()
        assertEquals(CorePhase.IDLE, coordinator.phase)
    }

    @Test
    fun `a revocation held in memory with an unreadable store reports unreadable`() {
        val store = FlakyMarkStore(oldToken, failures = 1)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            coordinator.markRevoked(oldToken)
            File(store.directory, EnrollmentStore.FILE_NAME).writeText("corrupt")
            assertEquals(CoreEnrollmentState.UNREADABLE, coordinator.enrollmentSnapshot().state)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a revocation held in memory does not hide a different saved token`() {
        val store = FlakyMarkStore(oldToken, failures = 1)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            coordinator.markRevoked(oldToken)
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())

            store.save(base, pin, newToken)
            val snapshot = coordinator.enrollmentSnapshot()
            assertEquals(CoreEnrollmentState.ENROLLED, snapshot.state)
            assertEquals(newToken, snapshot.enrollment!!.token)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `mark revoked ignores null corrupt mismatched and revoked records`() {
        val file = dir()
        val emptyStore = EnrollmentStore(file, cipher)
        val c = unconnectedCoordinator(emptyStore)
        c.markRevoked(token)
        assertTrue(c.phase == CorePhase.IDLE)

        val corruptFile = dir()
        val corrupt = EnrollmentStore(corruptFile, cipher)
        corrupt.save(base, pin, token)
        corruptFile.resolve(EnrollmentStore.FILE_NAME).writeText("bad")
        val c2 = unconnectedCoordinator(corrupt)
        c2.markRevoked(token)
        assertTrue(c2.phase == CorePhase.IDLE)

        val otherFile = dir()
        val other = EnrollmentStore(otherFile, cipher)
        other.save(base, pin, token)
        val c3 = unconnectedCoordinator(other)
        c3.markRevoked("cd".repeat(32))
        assertTrue(c3.phase == CorePhase.IDLE)

        val revokedFile = dir()
        val revoked = EnrollmentStore(revokedFile, cipher)
        revoked.save(base, pin, token)
        revoked.markRevoked()
        val c4 = unconnectedCoordinator(revoked)
        c4.markRevoked(token)
        assertTrue(c4.phase == CorePhase.IDLE)

        val failedRevoke = dir()
        val store = EnrollmentStore(failedRevoke, cipher)
        store.save(base, pin, token)
        store.markRevoked()
        assertFalse(store.load()!!.revoked.not())
        val c5 = unconnectedCoordinator(store)
        c5.markRevoked(token)
        assertTrue(c5.phase == CorePhase.IDLE)

        val realFile = dir()
        val realStore = EnrollmentStore(realFile, cipher)
        realStore.save(base, pin, token)
        val c6 = unconnectedCoordinator(realStore)
        c6.markRevoked(token)
        assertTrue(c6.phase == CorePhase.REVOKED)
        assertTrue(realStore.load()!!.revoked)
    }

    @Test
    fun `a failed mark revoked still detaches and publishes revoked`() {
        val file = dir()
        val store = savedStore(file)
        val c = unconnectedCoordinator(store)
        assertTrue(file.setWritable(false))
        try {
            c.markRevoked(token)
        } finally {
            file.setWritable(true)
        }
        assertTrue(c.phase == CorePhase.REVOKED)
    }

    @Test
    fun `an empty token is treated as unusable and ignored on revoke`() {
        val store = Mockito.mock(EnrollmentStore::class.java)
        Mockito.`when`(store.load()).thenReturn(StoredEnrollment(base, pin, "", false))
        val c = inertCoordinator(store)
        assertNull(c.activeEnrollment())
        c.markRevoked("whatever")
        assertTrue(c.phase == CorePhase.IDLE)
    }

    @Test
    fun `a new enrollment clears the revoked token held in memory`() {
        val store = flakyMarkStore(failures = 1)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            coordinator.markRevoked(oldToken)
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())

            val saved = coordinator.enroll(base.toString(), pin, newToken)
            assertTrue(saved is EnrollResult.Saved)

            assertEquals(CoreEnrollmentState.ENROLLED, coordinator.enrollmentState())
            assertEquals(newToken, coordinator.enrollmentSnapshot().enrollment!!.token)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `enrolling the same token again clears the revoked token held in memory`() {
        val store = flakyMarkStore(failures = 1)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            coordinator.markRevoked(oldToken)
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())

            val saved = coordinator.enroll(base.toString(), pin, oldToken)
            assertTrue(saved is EnrollResult.Saved)

            assertEquals(CoreEnrollmentState.ENROLLED, coordinator.enrollmentState())
            assertEquals(oldToken, coordinator.enrollmentSnapshot().enrollment!!.token)
        } finally {
            coordinator.release()
            awaitQuiet()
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

    private fun flakyMarkStore(failures: Int): FlakyMarkStore =
        FlakyMarkStore(oldToken, failures)

    @Test
    fun `a token whose revocation could not be saved is never used again`() {
        val store = flakyMarkStore(failures = Int.MAX_VALUE)
        val opened = AtomicInteger(0)
        val coordinator = startCountingCoordinator(store, opened) { store.delete() }
        coordinator.acquire()
        try {
            coordinator.markRevoked(token)
            assertEquals(1, opened.get())
            assertFalse(store.load()!!.revoked)
            assertNull(coordinator.activeEnrollment())

            coordinator.release()
            coordinator.acquire()

            assertEquals(1, opened.get())
            assertEquals(CorePhase.REVOKED, coordinator.phase)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a failed unenroll keeps a revocation that could not be saved`() {
        val store = flakyMarkStore(failures = Int.MAX_VALUE)
        val opened = AtomicInteger(0)
        var eraseFails = true
        val coordinator = startCountingCoordinator(store, opened) {
            if (eraseFails) throw java.io.IOException("x")
            store.delete()
        }
        coordinator.acquire()
        try {
            coordinator.markRevoked(oldToken)

            assertFalse(coordinator.unenroll())
            coordinator.release()
            coordinator.acquire()

            assertNull(coordinator.activeEnrollment())
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals(1, opened.get())

            eraseFails = false
            assertTrue(coordinator.unenroll())
            val saved = coordinator.enroll(base.toString(), pin, oldToken)

            assertTrue(saved is EnrollResult.Saved)
            assertEquals(oldToken, coordinator.activeEnrollment()!!.token)
            assertEquals(2, opened.get())
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }
}
