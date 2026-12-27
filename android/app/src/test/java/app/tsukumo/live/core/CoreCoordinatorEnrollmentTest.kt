package app.tsukumo.live.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreCoordinatorEnrollmentTest {
    @After
    fun cleanThreads() {
        awaitQuiet()
    }

    @Test
    fun `acquire during unenroll does not start a stream on the file being deleted`() {
        val store = enrollment()
        val starts = AtomicInteger(0)
        val deleting = CountDownLatch(1)
        val finishDelete = CountDownLatch(1)
        val cleared = AtomicBoolean(false)
        val coordinator = startCountingCoordinator(store, starts) {
            deleting.countDown()
            assertTrue(finishDelete.await(2, TimeUnit.SECONDS))
            store.delete()
        }
        val unenrolling = Thread { cleared.set(coordinator.unenroll()) }
        unenrolling.start()
        assertTrue(deleting.await(1, TimeUnit.SECONDS))
        val acquiring = Thread { coordinator.acquire() }
        acquiring.start()
        try {
            assertTrue(awaitBlocked(acquiring))
            assertEquals(0, starts.get())
            assertNotNull(store.load())
        } finally {
            finishDelete.countDown()
        }
        unenrolling.join(1_000)
        acquiring.join(1_000)
        assertFalse(unenrolling.isAlive)
        assertFalse(acquiring.isAlive)
        assertTrue(cleared.get())
        assertEquals(0, starts.get())
        assertNull(store.load())
        assertEquals(CorePhase.IDLE, coordinator.phase)
    }

    @Test
    fun `an enroll in flight does not save or restart after unenroll`() {
        val store = enrollment()
        val pin = store.peek()!!.pin
        val token = "ab".repeat(32)
        val starts = AtomicInteger(0)
        val probing = CountDownLatch(1)
        val finishProbe = CountDownLatch(1)
        val coordinator = startCountingCoordinator(
            store,
            starts,
            probe = { _, _, _ ->
                probing.countDown()
                assertTrue(finishProbe.await(2, TimeUnit.SECONDS))
                200
            },
        ) { store.delete() }
        coordinator.acquire()
        assertEquals(1, starts.get())
        val result = AtomicReference<EnrollResult?>(null)
        val enrolling = Thread {
            result.set(coordinator.enroll("https://127.0.0.1:8443", pin, token))
        }
        enrolling.start()
        try {
            assertTrue(probing.await(1, TimeUnit.SECONDS))
            assertTrue(coordinator.unenroll())
            assertNull(store.load())
        } finally {
            finishProbe.countDown()
        }
        enrolling.join(1_000)
        assertFalse(enrolling.isAlive)
        assertNull(store.load())
        assertEquals(1, starts.get())
        val rejected = result.get() as EnrollResult.Rejected
        assertEquals(EnrollProblem.UNREACHABLE, rejected.problem)
        assertEquals(CorePhase.IDLE, coordinator.phase)
        awaitQuiet()
    }

    @Test
    fun `enroll saves and starts the stream while the link is held`() {
        val directory = java.nio.file.Files.createTempDirectory("core-save").toFile()
        val store = EnrollmentStore(
            directory,
            AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 4 }, "AES")),
        )
        val pin = CertificatePin.ofPublicKey(keyPair().public)
        val token = "cd".repeat(32)
        val starts = AtomicInteger(0)
        val coordinator = startCountingCoordinator(store, starts) { store.delete() }
        coordinator.acquire()
        assertEquals(0, starts.get())
        val saved = coordinator.enroll("https://127.0.0.1:8443", pin, token) as EnrollResult.Saved
        assertEquals("127.0.0.1", saved.baseUrl.host)
        assertEquals(token, store.load()?.token)
        assertEquals(1, starts.get())
        assertTrue(
            coordinator.phase == CorePhase.RECONNECTING ||
                coordinator.phase == CorePhase.CONNECTED,
        )
        coordinator.release()
        awaitQuiet()
    }

    @Test
    fun `enroll and unenroll log the core origin and never the token`() {
        val directory = java.nio.file.Files.createTempDirectory("core-log").toFile()
        val store = EnrollmentStore(
            directory,
            AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 5 }, "AES")),
        )
        val pin = CertificatePin.ofPublicKey(keyPair().public)
        val token = "ef".repeat(32)
        val logs = mutableListOf<String>()
        val coordinator = startCountingCoordinator(
            store,
            AtomicInteger(0),
            info = { logs += it },
        ) { store.delete() }
        coordinator.enroll("https://10.1.2.3:8443", pin, token)
        assertTrue(coordinator.unenroll())
        assertEquals(2, logs.size)
        assertTrue(logs[0], logs[0].contains("https://10.1.2.3:8443"))
        assertTrue(logs[1], logs[1].contains("https://10.1.2.3:8443"))
        assertTrue(logs.none { it.contains(token) })
    }

    @Test
    fun `unenroll reports failure when erase throws`() {
        val store = enrollment()
        val starts = AtomicInteger(0)
        val coordinator = startCountingCoordinator(store, starts) { throw IOException("delete") }
        assertFalse(coordinator.unenroll())
        assertNotNull(store.load())
        assertEquals(CorePhase.FAILED, coordinator.phase)
    }

    @Test
    fun `a write error while enrolling is rejected as storage`() {
        val blocker = File(dir(), "not-a-directory")
        blocker.writeText("x")
        val store = EnrollmentStore(File(blocker, "nested"), cipher)
        val errors = mutableListOf<String>()
        val coordinator = coordinator(store, errors = errors)
        val result = coordinator.enroll(base.toString(), pin, oldToken)
        assertEquals(EnrollResult.Rejected(EnrollProblem.STORAGE), result)
        assertTrue(errors.contains("enroll failed"))
    }

    @Test
    fun `a failed write while enrolling keeps the previous enrollment`() {
        val directory = dir()
        val store = savedStore(directory)
        val previous = store.load()
        // La escritura pasa por el temporal: un directorio en su lugar la hace fallar.
        assertTrue(File(directory, "${EnrollmentStore.FILE_NAME}.tmp").mkdir())
        val result = coordinator(store).enroll(base.toString(), pin, "ab".repeat(32))
        assertEquals(EnrollResult.Rejected(EnrollProblem.STORAGE), result)
        assertEquals(previous, store.load())
    }

    @Test
    fun `unenroll handles corrupt peek and reports origin and erase outcomes`() {
        val file = dir()
        val store = savedStore(file)
        file.resolve(EnrollmentStore.FILE_NAME).writeText("bad")
        val infos = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val c = unconnectedCoordinator(store, infos = infos, errors = errors)
        assertTrue(c.unenroll())
        assertTrue(infos.any { it.contains("origen=sin registro") })
        file.resolve(EnrollmentStore.FILE_NAME).writeText("bad")
        val fail = unconnectedCoordinator(store, erase = { throw java.io.IOException("x") }, errors = errors)
        assertFalse(fail.unenroll())
        assertEquals(1, errors.size)
        assertTrue(fail.phase == CorePhase.FAILED)

        val good = dir()
        val goodStore = savedStore(good)
        val goodC = unconnectedCoordinator(goodStore, infos = infos)
        assertTrue(goodC.unenroll())
        assertTrue(infos.any { it.contains("origen=https://127.0.0.1:8443") })
        assertNull(goodStore.peek())
    }

    @Test
    fun `enroll storage failure is rejected and transient read failures keep retrying`() {
        val file = dir()
        val noDir = File(file, "file")
        noDir.writeText("x")
        val throwingStore = EnrollmentStore(File(noDir, "nested"), ThrowingCipher())
        val errors = mutableListOf<String>()
        val c = unconnectedCoordinator(throwingStore, errors = errors)
        val result = c.enroll(base.toString(), pin, token)
        assertEquals(EnrollResult.Rejected(EnrollProblem.STORAGE), result)
        assertTrue(errors.contains("enroll storage failed"))

        val timer = RecordingTimer()
        val flakyDir = dir()
        flakyDir.resolve(EnrollmentStore.FILE_NAME).writeText("bad")
        val flaky = EnrollmentStore(flakyDir, cipher)
        val retry = unconnectedCoordinator(flaky, timer = timer)
        retry.acquire()
        repeat(6) { timer.runNext() }
        assertEquals(CorePhase.FAILED, retry.phase)
        assertEquals(7, timer.delays.size)
        assertEquals(1, timer.jobs.size)
        assertTrue(timer.delays.zipWithNext().all { (a, b) -> b >= a })
        retry.release()
    }

    @Test
    fun `unenrolling an empty store reports no origin`() {
        val infos = mutableListOf<String>()
        val store = EnrollmentStore(dir(), cipher)
        val c = unconnectedCoordinator(store, infos = infos)
        assertTrue(c.unenroll())
        assertTrue(infos.any { it.contains("origen=sin registro") })
    }
}
