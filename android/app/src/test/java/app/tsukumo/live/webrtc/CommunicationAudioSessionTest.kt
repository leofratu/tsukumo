package app.tsukumo.live.webrtc

import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import app.tsukumo.live.ajustes.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Fija lo que una [LiveWebRtcSession] le hace al audio del sistema: cada
 * llamada, en orden y con el hilo que la corre, al entrar y al salir.
 */
class CommunicationAudioSessionTest {
    private val host = LiveWebRtcSessionJvmTest()

    @Test(timeout = 12_000)
    fun `from API 31 it routes to the speaker and restores what was there`() {
        assertEquals(
            listOf(
                "modo ${AudioManager.MODE_IN_COMMUNICATION}",
                "buscar dispositivos",
                "elegir parlante",
                "subir volumen",
                "pedir foco",
                "soltar foco",
                "soltar dispositivo",
                "modo ${AudioManager.MODE_RINGTONE}",
            ).map { "$it@session-jvm-test" },
            llamadas(sdk = 31),
        )
    }

    @Test(timeout = 12_000)
    fun `before API 31 it never touches the communication device`() {
        assertEquals(
            listOf(
                "modo ${AudioManager.MODE_IN_COMMUNICATION}",
                "pedir foco",
                "soltar foco",
                "modo ${AudioManager.MODE_RINGTONE}",
            ).map { "$it@session-jvm-test" },
            llamadas(sdk = 30),
        )
    }

    private fun llamadas(sdk: Int): List<String> {
        val registro = CopyOnWriteArrayList<String>()
        fun paso(nombre: String) {
            registro += "$nombre@${Thread.currentThread().name}"
        }
        val rig = host.Rig(
            config = host.baseConfig().copy(platformSdkInt = sdk),
            signaling = LiveWebRtcSessionJvmTest.FakeSignaling(usesCore = true),
        )
        rig.setup()
        try {
            rig.prefs.values.remove(Settings.KEY_CALL_VOLUME_APPLIED_ONCE)
            val parlante = Mockito.mock(AudioDeviceInfo::class.java)
            Mockito.`when`(parlante.type).thenReturn(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            val modo = AtomicInteger(AudioManager.MODE_RINGTONE)
            Mockito.`when`(rig.audio.mode).thenAnswer { modo.get() }
            Mockito.`when`(rig.audio.communicationDevice).thenReturn(parlante)
            Mockito.`when`(rig.audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL)).thenReturn(2)
            Mockito.doAnswer {
                modo.set(it.getArgument(0))
                paso("modo ${it.getArgument<Int>(0)}")
                null
            }.`when`(rig.audio).setMode(anyInt())
            Mockito.doAnswer {
                paso("buscar dispositivos")
                listOf(parlante)
            }.`when`(rig.audio).availableCommunicationDevices
            Mockito.doAnswer {
                paso("elegir parlante")
                true
            }.`when`(rig.audio).setCommunicationDevice(parlante)
            Mockito.doAnswer {
                paso("subir volumen")
                null
            }.`when`(rig.audio).setStreamVolume(anyInt(), anyInt(), anyInt())
            Mockito.doAnswer {
                paso("pedir foco")
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }.`when`(rig.audio).requestAudioFocus(any(AudioFocusRequest::class.java))
            Mockito.doAnswer {
                paso("soltar foco")
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }.`when`(rig.audio).abandonAudioFocusRequest(any(AudioFocusRequest::class.java))
            Mockito.doAnswer {
                paso("soltar dispositivo")
                null
            }.`when`(rig.audio).clearCommunicationDevice()

            rig.start()
            rig.completeWithOneFrame()
            assertTrue("la sesion no termino: $registro", rig.done.await(8, TimeUnit.SECONDS))
            rig.launchError.get()?.let { throw it }
            assertTrue(rig.result.get()!!.error, rig.result.get()!!.ok)
            return registro.toList()
        } finally {
            rig.close()
        }
    }
}
