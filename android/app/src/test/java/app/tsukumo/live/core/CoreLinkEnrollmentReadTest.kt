package app.tsukumo.live.core

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito
import org.mockito.Mockito.mock

class CoreLinkEnrollmentReadTest {
    private val context: Context = mock(Context::class.java)

    @After
    fun tearDown() {
        CoreLink.resetForTest()
        awaitQuiet()
    }

    @Test
    fun `enrollmentSnapshot returns unreadable when initialization fails and retries later`() {
        initFailureThenRecovery { CoreLink.enrollmentSnapshot(it).state }
    }

    @Test
    fun `enrollmentState returns unreadable when initialization fails and retries later`() {
        initFailureThenRecovery { CoreLink.enrollmentState(it) }
    }

    @Test
    fun `refreshEnrollmentSnapshot returns unreadable when initialization fails and retries later`() {
        initFailureThenRecovery { CoreLink.refreshEnrollmentSnapshot(it).state }
    }

    @Test
    fun `a first unreadable refresh is retried in the same call`() {
        val store = FailOnceStore(dir())
        store.save(base, pin, token)
        store.armed = true
        val coordinator = CoreLink.installForTest(store = store)
        try {
            val read = CoreLink.refreshEnrollmentSnapshot(context)
            assertEquals(CoreEnrollmentState.ENROLLED, read.state)
            assertEquals(token, read.enrollment!!.token)
            assertEquals(2, store.loadAttempts)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `refresh falls back to the last good enrollment or the fresh read`() {
        val store = ToggleStore(dir())
        store.save(base, pin, token)
        val coordinator = CoreLink.installForTest(store = store)
        try {
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentSnapshot(context).state)
            store.unreadable = true
            val kept = CoreLink.refreshEnrollmentSnapshot(context)
            assertEquals(CoreEnrollmentState.ENROLLED, kept.state)
            assertEquals(token, kept.enrollment!!.token)

            val broken = ToggleStore(dir())
            broken.save(base, pin, token)
            broken.unreadable = true
            val brokenCoordinator = CoreLink.installForTest(store = broken)
            try {
                val read = CoreLink.refreshEnrollmentSnapshot(context)
                assertEquals(CoreEnrollmentState.UNREADABLE, read.state)
            } finally {
                brokenCoordinator.release()
            }
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `snapshot rereads an unreadable cache and caches the fresh value`() {
        val store = ToggleStore(dir())
        store.save(base, pin, token)
        store.unreadable = true
        val coordinator = CoreLink.installForTest(store = store)
        try {
            assertEquals(CoreEnrollmentState.UNREADABLE, CoreLink.enrollmentSnapshot(context).state)
            store.unreadable = false
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentSnapshot(context).state)
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentSnapshot(context).state)
        } finally {
            coordinator.release()
        }
    }

    @Test
    fun `snapshot falls back to a direct read and change notifications skip a missing cache`() {
        val store = ToggleStore(dir())
        store.save(base, pin, token)
        val coordinator = CoreLink.installForTest(
            store = store,
            openClient = { _, opened -> parkedClient(opened) },
        )
        try {
            CoreLink.clearCacheForTest()
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentSnapshot(context).state)
            CoreLink.enrollmentChangedForTest()
            assertEquals(CorePhase.IDLE, CoreLink.phase)
        } finally {
            coordinator.release()
        }
    }

    private fun initFailureThenRecovery(call: (Context) -> CoreEnrollmentState) {
        CoreLink.resetForTest()
        val dir = Files.createTempDirectory("core-link-init").toFile()
        val working = mock(Context::class.java)
        Mockito.`when`(working.isDeviceProtectedStorage).thenReturn(true)
        Mockito.`when`(working.filesDir).thenReturn(dir)
        val app = mock(Context::class.java)
        Mockito.`when`(app.applicationContext).thenReturn(app)
        Mockito.`when`(app.isDeviceProtectedStorage).thenReturn(false)
        val attempts = AtomicInteger(0)
        Mockito.`when`(app.createDeviceProtectedStorageContext()).thenAnswer {
            if (attempts.getAndIncrement() == 0) throw GeneralSecurityException("keystore init")
            working
        }
        val context = mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(app)
        try {
            assertEquals(CoreEnrollmentState.UNREADABLE, call(context))
            assertEquals(CoreEnrollmentState.MISSING, call(context))
            assertEquals(2, attempts.get())
        } finally {
            dir.deleteRecursively()
        }
    }

    private class FailOnceStore(directory: File) : EnrollmentStore(
        directory,
        AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 9 }, "AES")),
    ) {
        @Volatile var armed = false
        var loadAttempts = 0

        override fun load(): StoredEnrollment? {
            if (armed) {
                loadAttempts += 1
                if (loadAttempts == 1) throw GeneralSecurityException("keystore busy")
            }
            return super.load()
        }
    }
}
