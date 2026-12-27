package app.tsukumo.live.webrtc.dialect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LiveDialectsTest {

    private val gemini = LiveProfile(
        clientChannel = "events",
        serverChannel = "events",
        offersVideo = false,
        waitsForReady = true,
        relaysTools = true,
        appRunsConversation = true,
    )
    private val openAi = LiveProfile(
        clientChannel = "oai-events",
        serverChannel = null,
        offersVideo = true,
        waitsForReady = false,
        relaysTools = false,
        appRunsConversation = false,
    )

    @Test
    fun `el registro lista los proveedores de Core con su perfil`() {
        assertEquals(listOf("gemini", "openai"), LiveDialects.all.map { it.id })
        assertEquals(gemini, LiveDialects.find("gemini")?.profile)
        assertEquals(openAi, LiveDialects.find("openai")?.profile)
        assertNull(LiveDialects.find("stub"))
        assertNull(LiveDialects.find("Gemini"))
    }

    @Test
    fun `por Core manda el proveedor y uno desconocido no habilita nada`() {
        assertEquals(gemini, LiveDialects.profile(usesCoreCap = true, provider = "gemini"))
        assertEquals(openAi, LiveDialects.profile(usesCoreCap = true, provider = "openai"))
        val unknown = openAi.copy(clientChannel = "events", offersVideo = false)
        assertEquals(unknown, LiveDialects.profile(usesCoreCap = true, provider = "otro"))
        assertEquals(unknown, LiveDialects.profile(usesCoreCap = true, provider = "stub"))
    }

    @Test
    fun `sin Core es el servidor de prueba, sea cual sea el proveedor guardado`() {
        for (provider in listOf("gemini", "openai", "otro")) {
            assertEquals(StubDialect.profile, LiveDialects.profile(usesCoreCap = false, provider = provider))
        }
        assertEquals("stub", StubDialect.id)
        assertEquals(openAi, StubDialect.profile)
    }
}
