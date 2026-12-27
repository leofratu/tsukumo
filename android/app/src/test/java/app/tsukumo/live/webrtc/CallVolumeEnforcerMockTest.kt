package app.tsukumo.live.webrtc

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import app.tsukumo.live.ajustes.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class CallVolumeEnforcerMockTest {
    private val stream = AudioManager.STREAM_VOICE_CALL

    private fun mockAudio(max: Int = 15): AudioManager {
        val audio = Mockito.mock(AudioManager::class.java)
        Mockito.`when`(audio.getStreamMaxVolume(stream)).thenReturn(max)
        Mockito.`when`(audio.isVolumeFixed).thenReturn(false)
        return audio
    }

    @Test
    fun `success raises call stream to target verifies and marks`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5, 12)
        val report = mutableMapOf<String, Any?>()
        var marks = 0
        val target = targetVolumeFor(15)

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(15, report["call_volume_max"])
        assertEquals(5, report["call_volume_before"])
        assertEquals(target, report["call_volume_target"])
        assertEquals(12, report["call_volume_after"])
        assertEquals(CallVolumeReason.RAISE.wire, report["call_volume_adjustment"])
        assertFalse(report.containsKey("call_volume_error"))
        assertEquals(1, marks)
        Mockito.verify(audio).getStreamMaxVolume(stream)
        Mockito.verify(audio, Mockito.times(2)).getStreamVolume(stream)
        Mockito.verify(audio).setStreamVolume(stream, target, 0)
        Mockito.verify(audio, Mockito.never())
            .setStreamVolume(Mockito.eq(AudioManager.STREAM_MUSIC), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `at target marks applied without touching the stream`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(12)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(1, marks)
        assertEquals(CallVolumeReason.AT_OR_ABOVE_TARGET.wire, report["call_volume_adjustment"])
        assertEquals(12, report["call_volume_after"])
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `above target marks applied and never lowers`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(13)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(1, marks)
        assertEquals(CallVolumeReason.AT_OR_ABOVE_TARGET.wire, report["call_volume_adjustment"])
        assertEquals(13, report["call_volume_after"])
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `two sessions starting above target keep the owner volume after lowering it`() {
        val volume = intArrayOf(13)
        val applied = booleanArrayOf(false)
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenAnswer { volume[0] }
        Mockito.doAnswer { invocation ->
            volume[0] = invocation.getArgument(1)
            null
        }.`when`(audio).setStreamVolume(Mockito.eq(stream), Mockito.anyInt(), Mockito.anyInt())
        var marks = 0

        val firstReport = mutableMapOf<String, Any?>()
        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { applied[0] },
            markApplied = { marks++; applied[0] = true; true },
            report = { key, value -> firstReport[key] = value },
        ).enforce(builtinSpeakerActive = true)
        assertEquals(13, volume[0])

        volume[0] = 4
        val secondReport = mutableMapOf<String, Any?>()
        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { applied[0] },
            markApplied = { marks++; applied[0] = true; true },
            report = { key, value -> secondReport[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(4, volume[0])
        assertTrue(applied[0])
        assertEquals(1, marks)
        assertEquals(CallVolumeReason.ALREADY_APPLIED.wire, secondReport["call_volume_adjustment"])
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `headphones or bluetooth never raise nor mark`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = false)

        assertEquals(0, marks)
        assertEquals(CallVolumeReason.NOT_BUILTIN_SPEAKER.wire, report["call_volume_adjustment"])
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `fixed volume never raises nor marks`() {
        val audio = mockAudio()
        Mockito.`when`(audio.isVolumeFixed).thenReturn(true)
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(0, marks)
        assertEquals(CallVolumeReason.VOLUME_FIXED.wire, report["call_volume_adjustment"])
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `already applied leaves the owner volume alone`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { true },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(0, marks)
        assertEquals(5, report["call_volume_after"])
        assertEquals(CallVolumeReason.ALREADY_APPLIED.wire, report["call_volume_adjustment"])
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `invalid max range is reported without touching or marking`() {
        val audio = mockAudio(max = 0)
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(0, marks)
        assertEquals(CallVolumeReason.INVALID_RANGE.wire, report["call_volume_adjustment"])
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `invalid negative current volume is reported without touching or marking`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(-1)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(0, marks)
        assertEquals(CallVolumeReason.INVALID_RANGE.wire, report["call_volume_adjustment"])
        Mockito.verify(audio, Mockito.never()).setStreamVolume(Mockito.anyInt(), Mockito.anyInt(), Mockito.anyInt())
    }

    @Test
    fun `security exception on apply leaves it unmarked and reported`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5)
        Mockito.doThrow(SecurityException("denied"))
            .`when`(audio).setStreamVolume(stream, 12, 0)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(0, marks)
        assertEquals(5, report["call_volume_after"])
        assertEquals("apply_failed", report["call_volume_adjustment"])
        assertTrue(report["call_volume_error"].toString().contains("SecurityException"))
    }

    @Test
    fun `different reread does not mark and is reported`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5, 11)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; true },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(0, marks)
        assertEquals(11, report["call_volume_after"])
        assertEquals("not_applied", report["call_volume_adjustment"])
        assertEquals("volumen no aplicado", report["call_volume_error"])
    }

    @Test
    fun `a false mark result is reported in call volume error`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5, 12)
        val report = mutableMapOf<String, Any?>()
        var marks = 0

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { marks++; false },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(1, marks)
        assertEquals(12, report["call_volume_after"])
        assertEquals(CallVolumeReason.RAISE.wire, report["call_volume_adjustment"])
        assertTrue(report.containsKey("call_volume_error"))
    }

    @Test
    fun `set call volume applied once returns the commit result`() {
        val editor = Mockito.mock(SharedPreferences.Editor::class.java)
        val prefs = Mockito.mock(SharedPreferences::class.java)
        val deviceProtected = Mockito.mock(Context::class.java)
        val app = Mockito.mock(Context::class.java)
        Mockito.`when`(prefs.getBoolean(Settings.KEY_DEVICE_PROTECTED_MIGRATED, false)).thenReturn(true)
        Mockito.`when`(prefs.edit()).thenReturn(editor)
        Mockito.`when`(editor.putBoolean(Settings.KEY_CALL_VOLUME_APPLIED_ONCE, true)).thenReturn(editor)
        Mockito.`when`(editor.commit()).thenReturn(false, true)
        Mockito.`when`(deviceProtected.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE))
            .thenReturn(prefs)
        Mockito.`when`(app.isDeviceProtectedStorage).thenReturn(false)
        Mockito.`when`(app.createDeviceProtectedStorageContext()).thenReturn(deviceProtected)
        Mockito.`when`(app.applicationContext).thenReturn(app)

        assertFalse(Settings.setCallVolumeAppliedOnce(app))
        assertTrue(Settings.setCallVolumeAppliedOnce(app))
        Mockito.verify(editor, Mockito.times(2)).putBoolean(Settings.KEY_CALL_VOLUME_APPLIED_ONCE, true)
    }

    @Test
    fun `a throwing mark is reported without cutting the conversation`() {
        val audio = mockAudio()
        Mockito.`when`(audio.getStreamVolume(stream)).thenReturn(5, 12)
        val report = mutableMapOf<String, Any?>()

        CallVolumeEnforcer(
            audioManager = audio,
            alreadyApplied = { false },
            markApplied = { throw SecurityException("storage") },
            report = { key, value -> report[key] = value },
        ).enforce(builtinSpeakerActive = true)

        assertEquals(12, report["call_volume_after"])
        assertEquals(CallVolumeReason.RAISE.wire, report["call_volume_adjustment"])
        assertTrue(report["call_volume_error"].toString().contains("SecurityException"))
    }
}
