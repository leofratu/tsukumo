package app.tsukumo.live

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavWriterTest {
    @Test
    fun `header describes 16 kHz mono 16-bit pcm`() {
        val header = WavWriter.header(32_000)
        assertEquals(44, header.size)
        assertEquals("RIFF", header.decodeToString(0, 4))
        assertEquals("WAVE", header.decodeToString(8, 12))
        assertEquals("fmt ", header.decodeToString(12, 16))
        assertEquals("data", header.decodeToString(36, 40))
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + 32_000, buffer.getInt(4))
        assertEquals(1, buffer.getShort(20).toInt())
        assertEquals(1, buffer.getShort(22).toInt())
        assertEquals(16_000, buffer.getInt(24))
        assertEquals(32_000, buffer.getInt(28))
        assertEquals(2, buffer.getShort(32).toInt())
        assertEquals(16, buffer.getShort(34).toInt())
        assertEquals(32_000, buffer.getInt(40))
    }

    @Test
    fun `write emits only the requested length after the header`() {
        val out = ByteArrayOutputStream()
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
        WavWriter.write(out, pcm, 4)
        val bytes = out.toByteArray()
        assertEquals(44 + 4, bytes.size)
        assertArrayEquals(pcm.copyOfRange(0, 4), bytes.copyOfRange(44, bytes.size))
    }

    @Test
    fun `write defaults to the whole buffer and rejects lengths outside it`() {
        val out = ByteArrayOutputStream()
        val pcm = byteArrayOf(1, 2, 3, 4)
        WavWriter.write(out, pcm)
        assertEquals(44 + 4, out.toByteArray().size)
        assertThrows(IllegalArgumentException::class.java) { WavWriter.write(out, pcm, -1) }
        assertThrows(IllegalArgumentException::class.java) { WavWriter.write(out, pcm, 5) }
    }
}
