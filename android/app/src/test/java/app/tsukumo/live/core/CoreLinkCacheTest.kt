package app.tsukumo.live.core

import android.content.Context
import java.net.URL
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class CoreLinkCacheTest {
    private val context: Context = mock(Context::class.java)

    private val base = URL("https://127.0.0.1:8443")

    private val pin = "sha256/" + "A".repeat(43) + "="

    private val newToken = "cd".repeat(32)

    private val directory = java.nio.file.Files.createTempDirectory("core-link-cache").toFile()

    @After
    fun tearDown() {
        CoreLink.resetForTest()
        directory.deleteRecursively()
    }

    @Test
    fun `a detection rereads the new enrollment after the change even if the refresh failed`() {
        val store = ToggleStore(directory)
        CoreLink.installForTest(store)

        assertEquals(CoreEnrollmentState.MISSING, CoreLink.enrollmentSnapshot(context).state)

        store.save(base, pin, newToken)
        store.unreadable = true
        // La relectura que dispara el cambio falla (Keystore recuperándose).
        CoreLink.enrollmentChangedForTest()
        store.unreadable = false

        val detected = CoreLink.enrollmentSnapshot(context)
        assertEquals("la detección sirvió la caché vieja", CoreEnrollmentState.ENROLLED, detected.state)
        assertEquals(newToken, detected.enrollment!!.token)
    }

    @Test
    fun `an enrollment change through the coordinator invalidates the cache before rereading`() {
        val store = ToggleStore(directory)
        val coordinator = CoreLink.installForTest(store)

        assertEquals(CoreEnrollmentState.MISSING, CoreLink.enrollmentSnapshot(context).state)

        // El guardado pasa, pero la relectura del aviso falla: la caché no
        // puede quedarse con el registro viejo. Si CoreLink conectara el aviso
        // a enrollmentRead en vez de enrollmentChanged, no se invalidaría.
        store.unreadable = true
        val result = coordinator.enroll(base.toString(), pin, newToken)
        assertTrue(result is EnrollResult.Saved)
        store.unreadable = false

        val detected = CoreLink.enrollmentSnapshot(context)
        assertEquals(CoreEnrollmentState.ENROLLED, detected.state)
        assertEquals(newToken, detected.enrollment!!.token)
    }

    @Test
    fun `a failed notification reread keeps the last good enrollment`() {
        val store = ToggleStore(directory)
        store.save(base, pin, newToken)
        CoreLink.installForTest(store)

        assertEquals(CoreEnrollmentState.ENROLLED, CoreLink.enrollmentSnapshot(context).state)

        store.unreadable = true

        val notification = CoreLink.refreshEnrollmentSnapshot(context)
        assertEquals(CoreEnrollmentState.ENROLLED, notification.state)
        assertEquals(newToken, notification.enrollment!!.token)
    }
}
