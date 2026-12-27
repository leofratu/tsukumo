package app.tsukumo.live

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.anyInt
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class AudioWakeAckTrackTest {
    @Test
    fun `track adapter delegates every call to the platform AudioTrack`() {
        val track = mock(AudioTrack::class.java)
        `when`(track.state).thenReturn(AudioTrack.STATE_INITIALIZED)
        `when`(track.write(any(ShortArray::class.java), anyInt(), anyInt())).thenReturn(320)
        `when`(track.reloadStaticData()).thenReturn(0)

        val format = mock(AudioFormat::class.java)
        val formatConstruct = mockConstruction(AudioFormat.Builder::class.java) { builder, _ ->
            `when`(builder.setSampleRate(anyInt())).thenReturn(builder)
            `when`(builder.setEncoding(anyInt())).thenReturn(builder)
            `when`(builder.setChannelMask(anyInt())).thenReturn(builder)
            `when`(builder.build()).thenReturn(format)
        }
        val trackConstruct = mockConstruction(AudioTrack.Builder::class.java) { builder, _ ->
            `when`(builder.setAudioAttributes(any())).thenReturn(builder)
            `when`(builder.setAudioFormat(any())).thenReturn(builder)
            `when`(builder.setTransferMode(anyInt())).thenReturn(builder)
            `when`(builder.setBufferSizeInBytes(anyInt())).thenReturn(builder)
            `when`(builder.build()).thenReturn(track)
        }
        try {
            val attributes = mock(AudioAttributes::class.java)
            val adapter = AudioWakeAckTrack(attributes)
            assertEquals(AudioTrack.STATE_INITIALIZED, adapter.state)

            val pcm = shortArrayOf(1, 2, 3)
            assertEquals(320, adapter.write(pcm, 1, 2))
            verify(track).write(pcm, 1, 2)

            adapter.play()
            verify(track).play()
            adapter.stop()
            verify(track).stop()
            assertEquals(0, adapter.reloadStaticData())
            verify(track).reloadStaticData()
            adapter.release()
            verify(track).release()
        } finally {
            trackConstruct.close()
            formatConstruct.close()
        }
    }
}
