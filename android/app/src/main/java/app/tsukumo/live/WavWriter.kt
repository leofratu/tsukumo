package app.tsukumo.live

import app.tsukumo.live.anillo.PcmRingBuffer
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Writes the 44-byte header plus PCM for 16 kHz mono 16-bit WAV files. */
object WavWriter {
    const val HEADER_BYTES = 44

    fun header(
        dataBytes: Int,
        sampleRate: Int = PcmRingBuffer.SAMPLE_RATE,
        bytesPerSample: Int = PcmRingBuffer.BYTES_PER_SAMPLE,
        bitsPerSample: Int = 16,
    ): ByteArray {
        val blockAlign = bytesPerSample
        val buffer = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(byteArrayOf(0x52, 0x49, 0x46, 0x46)) // RIFF
        buffer.putInt(36 + dataBytes)
        buffer.put(byteArrayOf(0x57, 0x41, 0x56, 0x45)) // WAVE
        buffer.put(byteArrayOf(0x66, 0x6D, 0x74, 0x20)) // fmt
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(1)
        buffer.putInt(sampleRate)
        buffer.putInt(sampleRate * blockAlign)
        buffer.putShort(blockAlign.toShort())
        buffer.putShort(bitsPerSample.toShort())
        buffer.put(byteArrayOf(0x64, 0x61, 0x74, 0x61)) // data
        buffer.putInt(dataBytes)
        return buffer.array()
    }

    fun write(out: OutputStream, pcm: ByteArray, length: Int = pcm.size) {
        require(length >= 0 && length <= pcm.size) {
            "length $length does not fit in ${pcm.size} bytes"
        }
        out.write(header(length))
        out.write(pcm, 0, length)
    }
}
