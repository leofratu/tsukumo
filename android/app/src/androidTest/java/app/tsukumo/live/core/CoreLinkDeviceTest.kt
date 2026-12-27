package app.tsukumo.live.core

import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.spec.SecretKeySpec

class CoreLinkDeviceTest {
    private val instrumentation by lazy { InstrumentationRegistry.getInstrumentation() }
    private val context: Context by lazy { instrumentation.targetContext }

    private val base = URL("https://127.0.0.1:8443")
    private val pin = "sha256/" + "A".repeat(43) + "="
    private val token = "ab".repeat(32)
    private val cipher = AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 3 }, "AES"))

    @After
    fun tearDown() {
        runCatching { offMain { CoreLink.unenroll(context) } }
        CoreLink.resetForTest()
        awaitQuiet()
    }

    @Test
    fun `production wiring starts clean and reports the saved state`() {
        CoreLink.resetForTest()
        CoreLink.release()
        assertTrue(offMain { CoreLink.unenroll(context) })
        assertNull(offMain { CoreLink.activeEnrollment(context) })
        assertNull(offMain { CoreLink.savedEndpoint(context) })
        assertEquals(CoreEnrollmentState.MISSING, offMain { CoreLink.enrollmentState(context) })
        assertEquals(CoreEnrollmentState.MISSING, offMain { CoreLink.enrollmentSnapshot(context) }.state)
        assertEquals(
            CoreEnrollmentState.MISSING,
            offMain { CoreLink.refreshEnrollmentSnapshot(context) }.state,
        )
        val rejected = offMain { CoreLink.enroll(context, "not-a-url", pin, token) }
        assertEquals(EnrollResult.Rejected(EnrollProblem.URL), rejected)
        offMain { CoreLink.acquire(context) }
        assertEquals(CorePhase.IDLE, CoreLink.phase)
        offMain { CoreLink.release() }
        offMain { CoreLink.markRevoked(context, token) }
        assertEquals(CorePhase.IDLE, CoreLink.phase)
        offMain { CoreLink.revokeCurrent(context) }
        assertEquals(CorePhase.IDLE, CoreLink.phase)
        assertNull(offMain { CoreLink.activeEnrollment(context) })
    }

    @Test
    fun `production wiring opens a stream and checks health for a saved enrollment`() {
        CoreLink.resetForTest()
        CoreLink.release()
        val probe = TlsCoreProbe()
        val protectedContext = context.createDeviceProtectedStorageContext()
        val store = EnrollmentStore(protectedContext.filesDir, AndroidTokenCipher(protectedContext))
        val url = URL(probe.base)
        store.save(url, probe.pin, token)
        try {
            assertEquals(token, offMain { CoreLink.activeEnrollment(context) }?.token)
            val saved = offMain { CoreLink.enroll(context, url.toString(), probe.pin, token) }
            assertTrue("esperaba Saved, fue $saved", saved is EnrollResult.Saved)
            assertEquals(1, probe.count("/v1/health"))
            assertEquals(1, probe.count("/v1/live/events"))

            offMain { CoreLink.acquire(context) }
            probe.awaitRequests("/v1/live/events", 2)
            awaitPhase(CorePhase.CONNECTED)
            assertEquals(1, probe.count("/v1/health"))
            assertEquals(token, CoreLink.activeEnrollment(context)?.token)
            offMain { CoreLink.release() }
        } finally {
            runCatching { offMain { CoreLink.release() } }
            store.delete()
            probe.close()
            awaitQuiet()
        }
    }

    private fun awaitPhase(expected: CorePhase) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (System.nanoTime() < deadline) {
            if (CoreLink.phase == expected) return
            Thread.sleep(10)
        }
        throw AssertionError("fase ${CoreLink.phase}, esperaba $expected")
    }

    @Test
    fun `production first snapshot use initializes the cache and reads the stored state`() {
        CoreLink.resetForTest()
        CoreLink.release()
        val protectedContext = context.createDeviceProtectedStorageContext()
        val store = EnrollmentStore(protectedContext.filesDir, AndroidTokenCipher(protectedContext))
        store.save(base, pin, token)
        try {
            val snapshot = offMain { CoreLink.enrollmentSnapshot(context) }
            assertEquals(CoreEnrollmentState.ENROLLED, snapshot.state)
            assertEquals(token, snapshot.enrollment?.token)
        } finally {
            runCatching { offMain { CoreLink.unenroll(context) } }
            store.delete()
            CoreLink.resetForTest()
            awaitQuiet()
        }
    }

    @Test
    fun `an unreadable stored enrollment reports failure through the production logger`() {
        CoreLink.resetForTest()
        CoreLink.release()
        val protectedContext = context.createDeviceProtectedStorageContext()
        val file = File(protectedContext.filesDir, EnrollmentStore.FILE_NAME)
        file.writeText("corrupt")
        try {
            offMain { CoreLink.acquire(context) }
            assertEquals(CorePhase.FAILED, CoreLink.phase)
            offMain { CoreLink.release() }
        } finally {
            file.delete()
            awaitQuiet()
        }
    }

    @Test
    fun `a device protected context is used directly`() {
        CoreLink.resetForTest()
        CoreLink.release()
        val protectedContext = context.createDeviceProtectedStorageContext()
        assertTrue(protectedContext.isDeviceProtectedStorage)
        val direct = object : ContextWrapper(protectedContext) {
            override fun getApplicationContext(): Context = this
        }
        assertNull(offMain { CoreLink.activeEnrollment(direct) })
        offMain { CoreLink.unenroll(direct) }
    }

    @Test
    fun `a broken storage context is caught by the guarded entry points`() {
        CoreLink.resetForTest()
        CoreLink.release()
        val broken = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun isDeviceProtectedStorage(): Boolean = false
            override fun createDeviceProtectedStorageContext(): Context =
                throw IllegalStateException("protected storage unavailable")
        }
        assertNull(offMain { CoreLink.activeEnrollment(broken) })
        assertNull(offMain { CoreLink.savedEndpoint(broken) })
        offMain { CoreLink.markRevoked(broken, token) }
        offMain { CoreLink.revokeCurrent(broken) }
        assertTrue(!offMain { CoreLink.unenroll(broken) })
        assertEquals(CorePhase.FAILED, CoreLink.phase)
        // El segundo fallo republica la misma fase y no avisa otra vez.
        assertTrue(!offMain { CoreLink.unenroll(broken) })
        assertEquals(CorePhase.FAILED, CoreLink.phase)
        assertEquals(
            EnrollResult.Rejected(EnrollProblem.UNREACHABLE),
            offMain { CoreLink.enroll(broken, base.toString(), pin, token) },
        )
    }

    @Test
    fun `main thread changes trigger an asynchronous refresh that notifies listeners`() {
        CoreLink.resetForTest()
        CoreLink.release()
        offMain { CoreLink.unenroll(context) }
        // El hilo de refresco avisa a los listeners después de leer. Retenerlo en
        // el primer aviso asegura que ninguna lectura asíncrona termine entre los
        // cambios siguientes y la consulta: si main ve un estado legible, lo leyó él.
        val mainThread = Looper.getMainLooper().thread
        val notifiers = CopyOnWriteArrayList<Thread>()
        val firstNotice = CountDownLatch(1)
        val secondNotice = CountDownLatch(2)
        val resumeRefresh = CountDownLatch(1)
        CoreLink.addListener {
            notifiers.add(Thread.currentThread())
            firstNotice.countDown()
            secondNotice.countDown()
            if (Thread.currentThread() != mainThread) resumeRefresh.await(10, TimeUnit.SECONDS)
        }
        try {
            instrumentation.runOnMainSync { CoreLink.enrollmentChangedForTest() }
            assertTrue("el refresco asincrono no aviso", firstNotice.await(3, TimeUnit.SECONDS))
            instrumentation.runOnMainSync {
                repeat(50) { CoreLink.enrollmentChangedForTest() }
                assertEquals(CoreEnrollmentState.UNREADABLE, CoreLink.enrollmentSnapshot(context).state)
            }
            assertEquals("main no debe leer ni avisar", 1, notifiers.size)
        } finally {
            resumeRefresh.countDown()
        }
        assertTrue(
            "los cambios durante el refresco no pidieron otro",
            secondNotice.await(3, TimeUnit.SECONDS),
        )
        awaitCacheThreads()
        assertFalse("el aviso salio del hilo principal", mainThread in notifiers)
        instrumentation.runOnMainSync {
            assertEquals(CoreEnrollmentState.MISSING, CoreLink.enrollmentSnapshot(context).state)
        }
    }

    @Test
    fun `main thread use without an app context only reads the cache`() {
        CoreLink.resetForTest()
        CoreLink.release()
        val dir = File(context.filesDir, "core-link-device-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val store = EnrollmentStore(dir, cipher)
        val coordinator = CoreLink.installForTest(store = store)
        instrumentation.runOnMainSync {
            assertEquals(CoreEnrollmentState.UNREADABLE, CoreLink.enrollmentSnapshot(context).state)
            CoreLink.enrollmentChangedForTest()
            CoreLink.enrollmentChangedForTest()
            assertEquals(CoreEnrollmentState.UNREADABLE, CoreLink.enrollmentSnapshot(context).state)
        }
        coordinator.release()
        dir.deleteRecursively()
    }

    @Test
    fun `a background looper is not taken for the main thread`() {
        CoreLink.resetForTest()
        CoreLink.release()
        val dir = File(context.filesDir, "core-link-looper-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val store = EnrollmentStore(dir, cipher)
        store.save(base, pin, token)
        val coordinator = CoreLink.installForTest(store = store)
        val notified = CountDownLatch(1)
        CoreLink.addListener { notified.countDown() }
        val thread = HandlerThread("core-link-looper")
        thread.start()
        try {
            Handler(thread.looper).post { CoreLink.enrollmentChangedForTest() }
            assertTrue("el refresco en hilo con looper no aviso", notified.await(2, TimeUnit.SECONDS))
        } finally {
            thread.quitSafely()
            coordinator.release()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `concurrent first use initializes one coordinator and returns the same snapshot`() {
        CoreLink.resetForTest()
        CoreLink.release()
        val entered = CountDownLatch(1)
        val releaseInit = CountDownLatch(1)
        val creations = AtomicInteger()
        val delayed = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun isDeviceProtectedStorage(): Boolean = false
            override fun createDeviceProtectedStorageContext(): Context {
                creations.incrementAndGet()
                entered.countDown()
                releaseInit.await(2, TimeUnit.SECONDS)
                return super.createDeviceProtectedStorageContext()
            }
        }
        val firstResult = AtomicReference<Any?>()
        val first = Thread({
            firstResult.set(CoreLink.activeEnrollment(delayed))
        }, "core-init-first").apply { start() }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val secondResult = AtomicReference<Any?>()
        val second = Thread({
            secondResult.set(CoreLink.activeEnrollment(delayed))
        }, "core-init-second").apply { start() }
        awaitState(second, Thread.State.BLOCKED)
        releaseInit.countDown()
        first.join(3_000)
        second.join(3_000)
        assertFalse(first.isAlive)
        assertFalse(second.isAlive)
        assertNull(firstResult.get())
        assertNull(secondResult.get())
        assertEquals(1, creations.get())
    }

    private fun awaitState(thread: Thread, state: Thread.State) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (thread.state == state) return
            Thread.sleep(5)
        }
        throw AssertionError("el hilo no llego a $state (estado ${thread.state})")
    }

    private fun <T> offMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        val thread = Thread({ result.set(runCatching(block)) }, "core-link-test")
        thread.start()
        thread.join(5_000)
        assertTrue("la tarea de prueba no termino", !thread.isAlive)
        return result.get().getOrThrow()
    }

    private fun awaitCacheThreads() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val alive = Thread.getAllStackTraces().keys.any {
                it.isAlive && (it.name == "core-cache" || it.name == "core-events" ||
                    it.name == "core-stop")
            }
            if (!alive) return
            Thread.sleep(20)
        }
        throw AssertionError("hilo de CoreLink aun vivo")
    }

    private fun awaitQuiet() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            val alive = Thread.getAllStackTraces().keys.any {
                it.isAlive && (it.name == "core-events" || it.name == "core-stop" ||
                    it.name == "core-cache")
            }
            if (!alive) return
            Thread.sleep(20)
        }
    }
}
