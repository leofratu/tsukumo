package app.tsukumo.live.webrtc

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Usa el AudioManager real de la tablet con un almacenamiento de prueba. No se
 * corre en la revisión: la tablet se usa por turnos. Deja el volumen, el modo y
 * el dispositivo de comunicación exactamente como estaban en `finally`.
 */
class CallVolumeDeviceTest {
    @Test
    fun raisesCallVolumeOnceAndKeepsOwnerControl() {
        assumeTrue(
            "solo corre con -e call_volume_device true porque cambia el volumen real",
            InstrumentationRegistry.getArguments().getString("call_volume_device") == "true",
        )
        assumeTrue(Build.VERSION.SDK_INT >= 31)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_VOICE_CALL
        val originalMode = audioManager.mode
        val prefs = context.getSharedPreferences("call_volume_device_test", Context.MODE_PRIVATE)
        var speaker: AudioDeviceInfo? = null
        var originalVolume: Int? = null
        try {
            prefs.edit().clear().commit()
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            speaker = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            assertNotNull("la tablet no ofrece parlante integrado", speaker)
            assertTrue(
                "no se pudo poner el parlante integrado como dispositivo de comunicación",
                audioManager.setCommunicationDevice(speaker!!),
            )
            originalVolume = audioManager.getStreamVolume(stream)
            val max = audioManager.getStreamMaxVolume(stream)
            assumeTrue("el volumen de llamada es fijo en esta tablet", max > 0)
            val target = targetVolumeFor(max)
            val start = maxOf(0, target - 2)
            audioManager.setStreamVolume(stream, start, 0)

            val report = mutableMapOf<String, Any?>()
            val enforcer = CallVolumeEnforcer(
                audioManager = audioManager,
                alreadyApplied = { prefs.getBoolean("applied", false) },
                markApplied = { prefs.edit().putBoolean("applied", true).commit() },
                report = { key, value -> report[key] = value },
            )

            enforcer.enforce(builtinSpeakerActive = true)
            assertEquals(target, audioManager.getStreamVolume(stream))
            assertEquals(start, report["call_volume_before"])
            assertEquals(max, report["call_volume_max"])
            assertEquals(target, report["call_volume_after"])
            assertEquals(CallVolumeReason.RAISE.wire, report["call_volume_adjustment"])
            assertTrue("no quedo la marca de aplicado", prefs.getBoolean("applied", false))

            val loweredByOwner = maxOf(0, target - 3)
            audioManager.setStreamVolume(stream, loweredByOwner, 0)
            enforcer.enforce(builtinSpeakerActive = true)
            assertEquals(loweredByOwner, audioManager.getStreamVolume(stream))
            assertEquals(CallVolumeReason.ALREADY_APPLIED.wire, report["call_volume_adjustment"])
            assertEquals(loweredByOwner, report["call_volume_after"])
        } finally {
            val reselect = runCatching {
                speaker?.let {
                    check(audioManager.setCommunicationDevice(it)) {
                        "no se pudo reseleccionar el parlante para restaurar el volumen"
                    }
                }
            }
            val restoreVolume = runCatching {
                originalVolume?.let {
                    audioManager.setStreamVolume(stream, it, 0)
                    assertEquals(
                        "el volumen de llamada no quedo restaurado",
                        it,
                        audioManager.getStreamVolume(stream),
                    )
                }
            }
            val clear = runCatching { audioManager.clearCommunicationDevice() }
            val restoreMode = runCatching { audioManager.mode = originalMode }
            val clearPrefs = runCatching { prefs.edit().clear().commit() }
            listOf(reselect, restoreVolume, clear, restoreMode, clearPrefs)
                .firstNotNullOfOrNull { it.exceptionOrNull() }
                ?.let { throw it }
        }
    }
}
