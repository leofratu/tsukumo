package app.tsukumo.live.webrtc

import app.tsukumo.live.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class PalabraActivacionTest {
    @Test
    fun `uppercase phrase gives the lowercase call word`() {
        assertEquals("jarvis", palabraActivacion("HEY JARVIS"))
    }

    @Test
    fun `two word phrase keeps only the name`() {
        assertEquals("jarvis", palabraActivacion("Oye Jarvis"))
    }

    @Test
    fun `accents do not change the call word`() {
        assertEquals("jarvis", palabraActivacion("Oye Járvis"))
        assertEquals("jose", palabraActivacion("José"))
    }

    @Test
    fun `blank phrase is rejected`() {
        assertThrows(IllegalArgumentException::class.java) { palabraActivacion("  ") }
        assertThrows(IllegalArgumentException::class.java) { palabraActivacion("¿?") }
    }

    @Test
    fun `built manifest carries a usable call word`() {
        val manifest = File(System.getProperty("wakeModel.dir"), "assets/wakewords")
            .listFiles().orEmpty().single { it.extension == "json" }
        val wakeWord = Regex(""""wake_word"\s*:\s*"([^"]+)"""")
            .find(manifest.readText())?.groupValues?.get(1)
            ?: error("sin wake_word en ${manifest.name}")
        assertEquals(wakeWord, BuildConfig.WAKE_WORD)
        assertEquals(palabraActivacion(wakeWord), palabraActivacion(BuildConfig.WAKE_WORD))
    }
}
