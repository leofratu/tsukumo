package app.tsukumo.live

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AssistantAbiDocTest {
    @Test
    fun task17DocumentsOnlyArm64() {
        val candidates = listOf(
            File("../README.md"),
            File("README.md"),
            File("android/README.md"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("android/README.md not found from ${File(".").absolutePath}")
        val bullet = file.readLines().firstOrNull {
            it.contains("Implementado en `master`") && it.contains("libjingle_peerconnection_so.so")
        } ?: error("task 1.7 implementation bullet not found")

        assertTrue(bullet, bullet.contains("solo `arm64-v8a`"))
        assertFalse(bullet, bullet.contains("tres ABIs"))
    }
}
