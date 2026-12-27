package app.tsukumo.live.core

import android.content.Context
import android.os.Looper
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockStatic

class CoreLinkMainThreadTest {
    private val directory = Files.createTempDirectory("core-link-main").toFile()

    @After
    fun tearDown() {
        CoreLink.resetForTest()
        directory.deleteRecursively()
    }

    @Test
    fun `the main thread does not read the keystore when the cache is full`() {
        val token = "ab".repeat(32)
        val store = CountingStore(directory)
        store.save(URL("https://127.0.0.1:8443"), "sha256/" + "A".repeat(43) + "=", token)
        CoreLink.installForTest(store = store)
        val context = mock(Context::class.java)
        assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentSnapshot(context).state)
        val loads = store.loads.get()

        val looper = mock(Looper::class.java)
        mockStatic(Looper::class.java).use { statics ->
            statics.`when`<Looper?> { Looper.myLooper() }.thenReturn(looper)
            statics.`when`<Looper?> { Looper.getMainLooper() }.thenReturn(looper)
            assertEquals(token, CoreLink.enrollmentSnapshot(context).enrollment!!.token)
            assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentState(context))
        }

        assertEquals(loads, store.loads.get())
    }

    private class CountingStore(directory: File) : EnrollmentStore(
        directory,
        AesGcmTokenCipher(SecretKeySpec(ByteArray(32) { 5 }, "AES")),
    ) {
        val loads = AtomicInteger()

        override fun load(): StoredEnrollment? {
            loads.incrementAndGet()
            return super.load()
        }
    }
}
