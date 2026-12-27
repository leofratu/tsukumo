package app.tsukumo.live.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoreVoiceTest {
    @Test
    fun `el idioma sale del mismo cuerpo y sin el es es`() {
        assertEquals("zz", CoreVoice.from("""{"provider":"openai","idioma":"zz"}""")?.idioma)
        assertEquals("es", CoreVoice.from("""{"provider":"openai"}""")?.idioma)
        assertEquals("es", CoreVoice.from("""{"provider":"openai","idioma":" "}""")?.idioma)
        assertEquals("es", CoreVoice.LEGACY.idioma)
    }

    @Test
    fun `provider and dialect are the ones Core sends`() {
        assertEquals(
            CoreVoice("acme", "openai"),
            CoreVoice.from("""{"ok":true,"provider":"acme","dialect":"openai"}"""),
        )
    }

    @Test
    fun `without a dialect Core speaks the one named like its provider`() {
        assertEquals(CoreVoice("openai", "openai"), CoreVoice.from("""{"provider":"openai"}"""))
        assertEquals(CoreVoice("openai", "openai"), CoreVoice.from("""{"provider":"openai","dialect":" "}"""))
    }

    @Test
    fun `an old Core that names no provider says nothing and Gemini stays`() {
        assertNull(CoreVoice.from("""{"ok":true,"version":"0.1.0"}"""))
        assertNull(CoreVoice.from("""{"provider":""}"""))
        assertNull(CoreVoice.from("ok"))
        assertEquals(CoreVoice("gemini", "gemini"), CoreVoice.LEGACY)
    }

    @Test
    fun `only the current events channel changes the stored voice`() {
        val store = savedStore()
        val channels = mutableListOf<LiveEventsClient.Listener>()
        val saved = mutableListOf<CoreVoice>()
        val published = mutableListOf<SseEvent>()
        val coordinator = CoreCoordinator(
            store = store,
            erase = { store.delete() },
            openClient = { _, listener ->
                channels += listener
                parkedClient(listener)
            },
            checkHealth = { _, _ -> },
            probeEvents = { _, _, _ -> 200 },
            onPhase = {},
            onLiveEvent = { published += it },
            onVoice = {
                saved += it
                check(it.provider != "falla") { "no se pudo guardar" }
            },
        )
        fun voice(provider: String) =
            SseEvent("voice", """{"type":"voice","provider":"$provider","dialect":"openai"}""")

        coordinator.acquire()
        val first = channels.single()
        val delivered = listOf(
            voice("openai"),
            SseEvent("voice", """{"type":"voice"}"""),
            SseEvent("voice", "ilegible"),
            SseEvent("otro", """{"provider":"acme"}"""),
            voice("falla"),
        )
        delivered.forEach(first::onEvent)
        coordinator.release()
        first.onEvent(voice("detenido"))
        coordinator.acquire()
        first.onEvent(voice("reemplazado"))
        channels.last().onEvent(voice("acme"))
        coordinator.release()

        assertEquals(listOf("openai", "falla", "acme"), saved.map { it.provider })
        assertEquals(delivered + voice("acme"), published)
    }
}
