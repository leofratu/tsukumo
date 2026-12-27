package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TranscriptSourcesTest {
    @Test
    fun `the start event records the source and the delta resolves through the id`() {
        val sources = TranscriptSources()
        assertEquals("user", sources.observe("tr_0", "user"))
        assertEquals("user", sources.observe("tr_0", null))
        assertEquals("user", sources.observe("tr_0", null))
    }

    @Test
    fun `a delta with an unknown id has no source`() {
        val sources = TranscriptSources()
        assertNull(sources.observe("tr_9", null))
        assertNull(sources.observe(null, null))
    }

    @Test
    fun `the remembered ids are bounded`() {
        val sources = TranscriptSources(maxIds = 2)
        sources.observe("tr_0", "user")
        sources.observe("tr_1", "user")
        sources.observe("tr_2", "model")
        assertNull("el id viejo seguia recordado", sources.observe("tr_0", null))
        assertEquals("user", sources.observe("tr_1", null))
        assertEquals("model", sources.observe("tr_2", null))
    }

    @Test
    fun `a direct source still wins for events that carry it`() {
        val sources = TranscriptSources()
        assertEquals("model", sources.observe("tr_0", "model"))
        assertEquals("model", sources.observe("tr_0", null))
    }

    @Test
    fun `blank sources and ids are normalized and direct sources skip memory`() {
        val sources = TranscriptSources()
        assertNull(sources.observe(null, ""))
        assertNull(sources.observe("  ", "   "))
        assertEquals("model", sources.observe(null, " model "))
        assertEquals("user", sources.observe(null, " user "))
        assertNull(sources.observe("  ", null))
        assertEquals("user", sources.observe(" tr_1 ", "user"))
        assertEquals("user", sources.observe("tr_1", " "))
    }
}
