package app.tsukumo.live.core

import java.io.File
import java.nio.file.Files
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreCoordinatorPendingRevocationTest {
    @After
    fun cleanThreads() {
        awaitQuiet()
    }

    @Test
    fun `a pending 401 keeps retrying while the enrollment stays unreadable`() {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val errors = mutableListOf<String>()
        val coordinator = coordinator(store, timer, errors = errors)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            assertEquals(1, timer.jobs.size)

            timer.runNext()
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertTrue(errors.contains("enrollment unreadable"))
            assertEquals(1, timer.jobs.size)

            store.unreadable = false
            timer.runNext()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals("", store.load()?.token)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a pending 401 whose enrollment disappeared is dropped without revoking`() {
        assertPendingTokenDropped { store -> store.delete() }
    }

    @Test
    fun `a pending 401 whose enrollment is already revoked is dropped`() {
        assertPendingTokenDropped { store -> store.markRevoked() }
    }

    @Test
    fun `a pending 401 whose enrollment has an empty token is dropped`() {
        val timer = FakeTimer()
        val store = EmptyTokenStore(oldToken)
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            store.unreadable = false
            store.emptyToken = true

            timer.runNext()
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertTrue(timer.jobs.isEmpty())
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a pending revoke event retries when the fingerprint read fails`() {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val errors = mutableListOf<String>()
        val coordinator = coordinator(store, timer, errors = errors)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.revokeCurrent()
            assertEquals(1, timer.jobs.size)

            store.failFingerprint = true
            timer.runNext()
            assertTrue(errors.contains("enrollment unreadable"))
            assertEquals(1, timer.jobs.size)

            store.failFingerprint = false
            store.unreadable = false
            timer.runNext()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a pending revoke event with no fingerprint is discarded when retried`() {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            store.failFingerprint = true
            coordinator.revokeCurrent()
            assertEquals(1, timer.jobs.size)

            store.unreadable = false
            store.failFingerprint = false
            timer.runNext()
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertEquals(oldToken, store.load()?.token)
            assertTrue(timer.jobs.isEmpty())
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a pending revoke event with a fingerprint keeps retrying an unreadable store`() {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val errors = mutableListOf<String>()
        val coordinator = coordinator(store, timer, errors = errors)
        try {
            coordinator.acquire()
            store.unreadable = true
            store.failFingerprint = false
            coordinator.revokeCurrent()
            assertEquals(1, timer.jobs.size)

            timer.runNext()
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertTrue(errors.contains("enrollment unreadable"))
            assertEquals(1, timer.jobs.size)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a pending revoke event with a matching fingerprint is dropped when the enrollment is gone`() {
        assertPendingFingerprintDropped { store -> store.forceMissing = true }
    }

    @Test
    fun `a pending revoke event with a matching fingerprint is dropped when the enrollment is revoked`() {
        assertPendingFingerprintDropped { store -> store.forceRevoked = true }
    }

    @Test
    fun `a pending revoke event whose current fingerprint is gone is dropped`() {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.revokeCurrent()
            assertEquals(1, timer.jobs.size)

            store.unreadable = false
            store.nilFingerprint = true
            timer.runNext()
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertEquals(oldToken, store.load()?.token)
            assertTrue(timer.jobs.isEmpty())
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a pending revoke event whose fingerprint matches revokes the saved enrollment`() {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            store.failFingerprint = false
            coordinator.revokeCurrent()
            store.unreadable = false
            timer.runNext()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals("", store.load()?.token)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a second pending revocation does not schedule a second timer`() {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            coordinator.markRevoked(newToken)
            assertEquals(1, timer.jobs.size)

            store.unreadable = false
            timer.runNext()
            // Solo el token vigente coincide; el otro pendiente se descarta.
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals("", store.load()?.token)
            assertTrue(timer.jobs.isEmpty())
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a stale revocation timer firing after release does nothing`() {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            val stale = timer.jobs.removeAt(0).action
            store.unreadable = false
            coordinator.release()

            stale()
            assertEquals(oldToken, store.load()?.token)
            assertTrue(coordinator.phase != CorePhase.REVOKED)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `a revoke event pending without fingerprint does not erase a new enrollment`() {
        val store = corruptToggleStore()
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.revokeCurrent()
            assertEquals(1, timer.jobs.size)

            store.unreadable = false
            val saved = coordinator.enroll(base.toString(), pin, newToken)
            assertTrue(saved is EnrollResult.Saved)

            timer.drain()
            assertEquals(newToken, store.load()!!.token)
            assertTrue(coordinator.phase != CorePhase.REVOKED)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a pending revoke without fingerprint never deletes an unidentified enrollment`() {
        val store = corruptToggleStore()
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            store.save(base, pin, oldToken)
            coordinator.acquire()
            store.unreadable = true
            coordinator.revokeCurrent()
            store.unreadable = false

            timer.runNext()

            assertEquals(oldToken, store.load()!!.token)
            assertEquals(CoreEnrollmentState.ENROLLED, store.state())
            assertTrue(coordinator.phase != CorePhase.REVOKED)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a 401 pending is cleared when the same token is enrolled again`() {
        val store = corruptToggleStore()
        store.save(base, pin, oldToken)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            assertEquals(1, timer.jobs.size)
            store.unreadable = false

            val saved = coordinator.enroll(base.toString(), pin, oldToken)
            assertTrue(saved is EnrollResult.Saved)

            timer.drain()
            assertEquals(oldToken, store.load()!!.token)
            assertTrue(coordinator.phase != CorePhase.REVOKED)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a pending 401 does not survive re-enrolling the same token and reacquiring the link`() {
        val store = corruptToggleStore()
        store.save(base, pin, oldToken)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            assertEquals(1, timer.jobs.size)
            store.unreadable = false

            val saved = coordinator.enroll(base.toString(), pin, oldToken)
            assertTrue(saved is EnrollResult.Saved)

            coordinator.release()
            coordinator.acquire()
            assertTrue("el pendiente viejo volvió tras readquirir el enlace", timer.jobs.isEmpty())

            timer.drain()
            assertEquals(oldToken, store.load()!!.token)
            assertTrue(coordinator.phase != CorePhase.REVOKED)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a failed revocation write stays revoked in memory and is retried`() {
        val store = flakyMarkStore(failures = 1)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            coordinator.markRevoked(oldToken)

            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentSnapshot().state)
            // El archivo todavía no se pudo reescribir.
            assertEquals(CoreEnrollmentState.ENROLLED, store.state())
            assertEquals(1, timer.jobs.size)

            timer.runNext()
            assertEquals(CoreEnrollmentState.REVOKED, store.state())
            assertEquals("", store.load()?.token)
            assertTrue(timer.jobs.isEmpty())
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a revocation whose second write also fails keeps retrying`() {
        val store = flakyMarkStore(failures = 2)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            coordinator.markRevoked(oldToken)
            timer.runNext()
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())
            assertEquals(1, timer.jobs.size)

            timer.runNext()
            assertEquals(CoreEnrollmentState.REVOKED, store.state())
            assertTrue(timer.jobs.isEmpty())
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a 401 with no holders schedules no retry until the link is acquired`() {
        val store = corruptToggleStore()
        store.save(base, pin, oldToken)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            // Nadie sostiene el enlace (no hubo acquire) y la lectura falla.
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            assertTrue("sin holders no se programa reintento", timer.jobs.isEmpty())

            store.unreadable = false
            coordinator.acquire()
            assertEquals(1, timer.jobs.size)
            timer.runNext()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals("", store.load()?.token)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `pending revocations stop retrying while the link is unused and resume on acquire`() {
        val store = corruptToggleStore()
        store.save(base, pin, oldToken)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            // La lectura falla justo en el 401: queda pendiente con el token.
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            assertEquals(1, timer.jobs.size)
            store.unreadable = false

            coordinator.release()
            assertTrue(timer.cancelled >= 1)
            // El reintento cancelado no borra nada.
            assertEquals(oldToken, store.load()!!.token)
            assertTrue(coordinator.phase != CorePhase.REVOKED)

            coordinator.acquire()
            assertEquals(1, timer.jobs.size)
            timer.runNext()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals("", store.load()?.token)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `unenroll clears pending revocations so a later save is not erased`() {
        val store = corruptToggleStore(loadFailsOnly = true)
        val timer = FakeTimer()
        val coordinator = coordinator(store, timer)
        try {
            store.save(base, pin, oldToken)
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            assertEquals(1, timer.jobs.size)
            store.unreadable = false

            assertTrue(coordinator.unenroll())
            store.save(base, pin, newToken)

            coordinator.acquire()
            // Sin pendientes no se programa ninguna revocación nueva.
            assertTrue(timer.jobs.isEmpty())
            assertEquals(newToken, store.load()!!.token)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    private fun assertPendingTokenDropped(afterPending: (EnrollmentStore) -> Unit) {
        val timer = FakeTimer()
        val store = FlakyMarkStore(oldToken, failures = 1)
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            coordinator.markRevoked(oldToken)
            assertEquals(1, timer.jobs.size)
            afterPending(store)

            timer.runNext()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertTrue(timer.jobs.isEmpty())
        } finally {
            coordinator.release()
        }
    }

    private fun assertPendingFingerprintDropped(afterPending: (ToggleLoadStore) -> Unit) {
        val timer = FakeTimer()
        val store = ToggleLoadStore(oldToken)
        val coordinator = coordinator(store, timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.revokeCurrent()
            assertEquals(1, timer.jobs.size)
            store.unreadable = false
            afterPending(store)

            timer.runNext()
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertTrue(timer.jobs.isEmpty())
        } finally {
            coordinator.release()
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

    private fun flakyMarkStore(failures: Int): FlakyMarkStore =
        FlakyMarkStore(oldToken, failures)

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
