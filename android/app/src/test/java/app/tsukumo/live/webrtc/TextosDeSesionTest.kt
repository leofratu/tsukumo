package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Test

/** Los errores de sesión existen en los dos idiomas de pantalla, con los mismos huecos. */
class TextosDeSesionTest {

    @Test
    fun `los dos idiomas tienen las mismas claves y huecos`() {
        val huecos = Regex("%\\d+[$]s")
        fun forma(carpeta: String) = recursosDeSesion(carpeta).mapValues { (_, texto) ->
            huecos.findAll(texto).map { it.value }.toSet()
        }
        assertEquals(13, forma("values-es").size)
        assertEquals(forma("values-es"), forma("values"))
    }
}
