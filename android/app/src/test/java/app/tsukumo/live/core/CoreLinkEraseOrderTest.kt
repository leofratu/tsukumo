package app.tsukumo.live.core

import android.content.Context
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class CoreLinkEraseOrderTest {
    @Test
    fun `unenroll drops the key before the file so a key failure can be retried`() {
        val files = tempDir()
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        Mockito.`when`(context.isDeviceProtectedStorage).thenReturn(true)
        Mockito.`when`(context.filesDir).thenReturn(files)
        EnrollmentStore(files, cipher).save(base, pin, token)
        val record = files.resolve(EnrollmentStore.FILE_NAME)
        val recordAtKeyDelete = mutableListOf<Boolean>()
        CoreLink.resetForTest()
        try {
            // El borrado es el de producción; solo el Keystore es de mentira.
            Mockito.mockConstructionWithAnswer(AndroidTokenCipher::class.java, { call ->
                if (call.method.name == "deleteKey") {
                    recordAtKeyDelete += record.exists()
                    if (recordAtKeyDelete.size == 1) throw IOException("keystore busy")
                }
                null
            }).use {
                assertFalse(CoreLink.unenroll(context))
                assertTrue("el registro sigue para reintentar", record.exists())
                assertTrue(CoreLink.unenroll(context))
            }
        } finally {
            CoreLink.resetForTest()
        }
        assertFalse(record.exists())
        assertEquals(listOf(true, true), recordAtKeyDelete)
    }
}
