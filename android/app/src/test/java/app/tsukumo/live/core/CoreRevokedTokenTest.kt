package app.tsukumo.live.core

import app.tsukumo.live.webrtc.CoreSignalingClient
import app.tsukumo.live.webrtc.CoreSignalingException
import app.tsukumo.live.webrtc.OfferMetadata
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import java.net.URL
import java.security.GeneralSecurityException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreRevokedTokenTest {
    private val oldToken = "ab".repeat(32)

    private val newToken = "cd".repeat(32)

    private val base = URL("https://127.0.0.1:8443")

    private val pin = "sha256/" + "A".repeat(43) + "="

    @Test
    fun `a 401 for the old token never erases the new enrollment`() {
        val store = storeWith(oldToken)
        val coordinator = coordinator(store)
        try {
            coordinator.acquire()

            store.save(base, pin, newToken)

            assertEquals(CoreEnrollmentState.ENROLLED, coordinator.enrollmentState())
            assertUnauthorizedKeepsNew(coordinator, store) {
                client(coordinator, oldToken).exchangeOffer(OFFER, OfferMetadata())
            }
            assertUnauthorizedKeepsNew(coordinator, store) {
                client(coordinator, oldToken).submitTool("s-1", "c-1", "hora", "{}")
            }
            assertUnauthorizedKeepsNew(coordinator, store) {
                client(coordinator, oldToken).renewSession("s-1")
            }
            assertUnauthorizedKeepsNew(coordinator, store) {
                client(coordinator, oldToken).closeLiveSession("s-1")
            }
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `an sse 401 from the old stream never erases the new enrollment`() {
        val store = storeWith(oldToken)
        val listener = CountDownLatch(1)
        val captured = arrayOfNulls<LiveEventsClient.Listener>(1)
        val coordinator = coordinator(store) { _, opened ->
            captured[0] = opened
            listener.countDown()
            parkedClient(opened)
        }
        try {
            coordinator.acquire()
            assertTrue(listener.await(2, TimeUnit.SECONDS))

            store.save(base, pin, newToken)
            captured[0]!!.onRevoked()

            assertEquals(CoreEnrollmentState.ENROLLED, coordinator.enrollmentState())
            assertEquals(newToken, store.load()!!.token)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a 401 whose read fails is retried and still revokes the current token`() {
        val timer = FakeTimer()
        val store = toggleStoreWith(oldToken)
        val coordinator = coordinator(store, timer = timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            assertEquals(CorePhase.RECONNECTING, coordinator.phase)
            assertEquals(1, timer.jobs.size)

            store.unreadable = false
            timer.runNext()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())
            assertEquals("", store.load()?.token)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a 401 whose read fails never revokes an enrollment saved meanwhile`() {
        val timer = FakeTimer()
        val store = toggleStoreWith(oldToken)
        val coordinator = coordinator(store, timer = timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.markRevoked(oldToken)
            assertEquals(1, timer.jobs.size)

            store.save(base, pin, newToken)
            store.unreadable = false
            timer.runNext()

            assertEquals(newToken, store.load()?.token)
            assertTrue(coordinator.phase != CorePhase.REVOKED)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a revoke event whose read fails is retried and still revokes`() {
        val timer = FakeTimer()
        val store = toggleStoreWith(oldToken)
        val coordinator = coordinator(store, timer = timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.revokeCurrent()
            assertEquals(1, timer.jobs.size)

            store.unreadable = false
            timer.runNext()
            assertEquals(CorePhase.REVOKED, coordinator.phase)
            assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a revoke event whose read fails never revokes an enrollment saved meanwhile`() {
        val timer = FakeTimer()
        val store = toggleStoreWith(oldToken)
        val coordinator = coordinator(store, timer = timer)
        try {
            coordinator.acquire()
            store.unreadable = true
            coordinator.revokeCurrent()
            assertEquals(1, timer.jobs.size)

            store.save(base, pin, newToken)
            store.unreadable = false
            timer.runNext()

            assertEquals(newToken, store.load()?.token)
            assertTrue(coordinator.phase != CorePhase.REVOKED)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a failed revocation write still publishes the revoked notice`() {
        val directory = java.nio.file.Files.createTempDirectory("core-revoke-write").toFile()
        val store = object : EnrollmentStore(
            directory,
            AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES")),
        ) {
            override fun markRevoked() {
                throw java.io.IOException("disk full")
            }
        }
        store.save(base, pin, oldToken)
        val coordinator = coordinator(store)
        try {
            coordinator.markRevoked(oldToken)
            assertEquals(CorePhase.REVOKED, coordinator.phase)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a 401 for a token that is no longer current refreshes the cached enrollment`() {
        val store = storeWith(newToken)
        var changes = 0
        val coordinator = coordinator(store, onEnrollmentChanged = { changes += 1 })
        try {
            coordinator.acquire()
            val before = changes

            coordinator.markRevoked(oldToken)

            assertTrue("un 401 del token viejo no refrescó la caché", changes > before)
            assertEquals(CoreEnrollmentState.ENROLLED, coordinator.enrollmentState())
            assertEquals(newToken, store.load()!!.token)
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    @Test
    fun `a 401 for the current token does revoke`() {
        val store = storeWith(oldToken)
        val coordinator = coordinator(store)
        try {
            coordinator.acquire()
            assertUnauthorizedRevokes(coordinator, store) {
                client(coordinator, oldToken).exchangeOffer(OFFER, OfferMetadata())
            }
        } finally {
            coordinator.release()
            awaitQuiet()
        }
    }

    private fun assertUnauthorizedKeepsNew(
        coordinator: CoreCoordinator,
        store: EnrollmentStore,
        call: () -> Unit,
    ) {
        runCatching { call() }.onFailure { assertTrue("fallo inesperado: $it", it is CoreSignalingException) }
        assertEquals(CoreEnrollmentState.ENROLLED, coordinator.enrollmentState())
        assertEquals(newToken, store.load()!!.token)
        assertTrue(coordinator.phase != CorePhase.REVOKED)
    }

    private fun assertUnauthorizedRevokes(
        coordinator: CoreCoordinator,
        store: EnrollmentStore,
        call: () -> Unit,
    ) {
        runCatching { call() }
        assertEquals(CoreEnrollmentState.REVOKED, coordinator.enrollmentState())
        assertEquals("", store.load()?.token)
        assertEquals(CorePhase.REVOKED, coordinator.phase)
    }

    private fun client(coordinator: CoreCoordinator, token: String) = CoreSignalingClient(
        base = base,
        pin = pin,
        token = token,
        clientVersion = "test",
        onUnauthorized = { rejected -> coordinator.markRevoked(rejected) },
        idioma = IDIOMA_VOZ_ES,
        quotaText = { "provider_quota" },
    ) { _, _, _, _, _ ->
        CoreHttpResult(401, "unauthorized")
    }

    private fun storeWith(
        token: String,
        cipher: TokenCipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES")),
    ): EnrollmentStore {
        val directory = java.nio.file.Files.createTempDirectory("core-revoked-token").toFile()
        val store = EnrollmentStore(directory, cipher)
        store.save(base, pin, token)
        return store
    }

    private fun toggleStoreWith(token: String): ToggleLoadStore {
        val directory = java.nio.file.Files.createTempDirectory("core-revoked-toggle").toFile()
        val store = ToggleLoadStore(
            directory,
            AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 7 }, "AES")),
        )
        store.save(base, pin, token)
        return store
    }

    private fun coordinator(
        store: EnrollmentStore,
        timer: RetryTimer = ThreadRetryTimer,
        onEnrollmentChanged: () -> Unit = {},
        open: (StoredEnrollment, LiveEventsClient.Listener) -> LiveEventsClient = { _, listener ->
            parkedClient(listener)
        },
    ): CoreCoordinator = CoreCoordinator(
        store = store,
        erase = { store.delete() },
        openClient = open,
        checkHealth = { _, _ -> },
        probeEvents = { _, _, _ -> 200 },
        onPhase = {},
        retryTimer = timer,
        onEnrollmentChanged = onEnrollmentChanged,
    )

    private class ToggleLoadStore(
        directory: java.io.File,
        cipher: TokenCipher,
    ) : EnrollmentStore(directory, cipher) {
        @Volatile var unreadable = false

        override fun load(): StoredEnrollment? {
            if (unreadable) throw GeneralSecurityException("keystore busy")
            return super.load()
        }
    }

    private class FakeTimer : RetryTimer {
        data class Job(val delay: Long, val action: () -> Unit)

        val jobs = mutableListOf<Job>()

        override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
            jobs += Job(delayMillis, action)
            return { }
        }

        fun runNext() {
            jobs.removeAt(0).action()
        }
    }

    private companion object {
        const val OFFER = "v=0\r\n"
    }
}
