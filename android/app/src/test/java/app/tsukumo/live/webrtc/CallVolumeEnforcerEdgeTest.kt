package app.tsukumo.live.webrtc

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class CallVolumeEnforcerEdgeTest {
    private val stream = AudioManager.STREAM_VOICE_CALL

    private fun audio(): AudioManager {
        val audio = Mockito.mock(AudioManager::class.java)
        Mockito.`when`(audio.getStreamMaxVolume(stream)).thenReturn(15)
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5)
        Mockito.`when`(audio.isVolumeFixed).thenReturn(false)
        return audio
    }

    @Test
    fun `max volume failure is reported and leaves the stream untouched`() {
        val audio = audio()
        Mockito.doThrow(SecurityException("max denied")).`when`(audio).getStreamMaxVolume(stream)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(-1, report["call_volume_max"])
        assertEquals(CallVolumeReason.INVALID_RANGE.wire, report["call_volume_adjustment"])
        assertEquals(0, marks)
        assertTrue(report["call_volume_error"].toString().contains("SecurityException"))
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `current volume failure is reported without raising`() {
        val audio = audio()
        Mockito.doThrow(SecurityException("read denied")).`when`(audio).getStreamVolume(stream)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(15, report["call_volume_max"])
        assertEquals(-1, report["call_volume_before"])
        assertEquals(CallVolumeReason.INVALID_RANGE.wire, report["call_volume_adjustment"])
        assertEquals(0, marks)
        assertTrue(report["call_volume_error"].toString().contains("SecurityException"))
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `fixed volume read error is treated as not fixed and still raises`() {
        val audio = audio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5, 12)
        Mockito.doThrow(IllegalStateException("fixed?")).`when`(audio).isVolumeFixed
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(12, report["call_volume_after"])
        assertEquals(CallVolumeReason.RAISE.wire, report["call_volume_adjustment"])
        assertEquals(1, marks)
        assertEquals(false, report.containsKey("call_volume_error"))
    }

    @Test
    fun `already applied read error is treated as not applied and still raises`() {
        val audio = audio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5, 12)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { throw IllegalStateException("prefs busy") },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(12, report["call_volume_after"])
        assertEquals(CallVolumeReason.RAISE.wire, report["call_volume_adjustment"])
        assertEquals(1, marks)
    }

    @Test
    fun `a failing reread after apply keeps the old value and reports not applied`() {
        val audio = audio()
        Mockito.`when`(audio.getStreamVolume(stream))
            .thenReturn(5)
            .thenThrow(IllegalStateException("reread failed"))
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(5, report["call_volume_after"])
        assertEquals("not_applied", report["call_volume_adjustment"])
        assertEquals(0, marks)
        assertEquals("volumen no aplicado", report["call_volume_error"])
    }
}
