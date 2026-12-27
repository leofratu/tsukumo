package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.dialect.LiveDialects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.DataChannel

class ServerChannelAdoptionTest {
    private class FakeDataChannel(
        private val label: String,
        private val closeError: Throwable? = null,
        private val disposeError: Throwable? = null,
    ) : DataChannel(0) {
        val calls = mutableListOf<String>()
        var disposed = false

        override fun label(): String = label

        override fun close() {
            calls += "close"
            if (closeError != null) throw closeError
        }

        override fun dispose() {
            calls += "dispose"
            if (disposeError != null) throw disposeError
            disposed = true
        }
    }

    @Test
    fun `an ignored server channel is closed then disposed and not adopted`() {
        val dc = FakeDataChannel("otro")
        val adopted = mutableListOf<DataChannel>()

        adoptServerChannel(dc, usesCoreCap = true, liveProvider = "gemini") { adopted += it }

        assertEquals(listOf("close", "dispose"), dc.calls)
        assertTrue(dc.disposed)
        assertTrue(adopted.isEmpty())
    }

    @Test
    fun `a server channel without the core cap is closed then disposed`() {
        val dc = FakeDataChannel(LiveDialects.profile(usesCoreCap = true, provider = "gemini").clientChannel)
        val adopted = mutableListOf<DataChannel>()

        adoptServerChannel(dc, usesCoreCap = false, liveProvider = "gemini") { adopted += it }

        assertEquals(listOf("close", "dispose"), dc.calls)
        assertTrue(dc.disposed)
        assertTrue(adopted.isEmpty())
    }

    @Test
    fun `a failing close still disposes and does not escape the callback`() {
        val dc = FakeDataChannel("otro", closeError = IllegalStateException("cerrado"))
        val adopted = mutableListOf<DataChannel>()

        adoptServerChannel(dc, usesCoreCap = true, liveProvider = "gemini") { adopted += it }

        assertEquals(listOf("close", "dispose"), dc.calls)
        assertTrue(dc.disposed)
        assertTrue(adopted.isEmpty())
    }

    @Test
    fun `a failing dispose still closes first and does not escape the callback`() {
        val dc = FakeDataChannel("otro", disposeError = IllegalStateException("liberado"))
        val adopted = mutableListOf<DataChannel>()

        adoptServerChannel(dc, usesCoreCap = true, liveProvider = "gemini") { adopted += it }

        assertEquals(listOf("close", "dispose"), dc.calls)
        assertFalse(dc.disposed)
        assertTrue(adopted.isEmpty())
    }

    @Test
    fun `the matching server channel is adopted without close or dispose`() {
        val dc = FakeDataChannel(LiveDialects.profile(usesCoreCap = true, provider = "gemini").clientChannel)
        val adopted = mutableListOf<DataChannel>()

        adoptServerChannel(dc, usesCoreCap = true, liveProvider = "gemini") { adopted += it }

        assertTrue(dc.calls.isEmpty())
        assertFalse(dc.disposed)
        assertTrue(adopted.single() === dc)
    }
}
