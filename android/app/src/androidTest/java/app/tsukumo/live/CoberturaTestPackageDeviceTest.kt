package app.tsukumo.live

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CoberturaTestPackageDeviceTest {
    @Test
    fun `rejects the owner package and names without the coverage suffix`() {
        assertFalse(CoberturaTestPackage.allows("app.tsukumo.live"))
        assertFalse(CoberturaTestPackage.allows("app.tsukumo.live.other"))
        assertFalse(CoberturaTestPackage.allows("cobertura"))
    }

    @Test
    fun `accepts the isolated coverage package`() {
        assertTrue(CoberturaTestPackage.allows("app.tsukumo.live.cobertura"))
    }
}
