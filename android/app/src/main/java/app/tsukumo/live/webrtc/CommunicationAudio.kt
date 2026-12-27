package app.tsukumo.live.webrtc

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import app.tsukumo.live.ajustes.Settings

/**
 * Audio del sistema mientras dura una conversación: modo, dispositivo de
 * comunicación, volumen y foco. Al crearse recuerda el modo que había.
 */
internal class CommunicationAudio(
    private val context: Context,
    private val platformSdkInt: Int,
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val previousAudioMode = audioManager.mode
    private var focusRequest: AudioFocusRequest? = null

    @SuppressLint("NewApi")
    fun enter(report: SessionReport) {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        var builtinSpeakerActive = false
        if (platformSdkInt >= 31) {
            val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            if (speaker != null) {
                val ok = audioManager.setCommunicationDevice(speaker)
                report.put("communication_device_set", ok)
                report.put("communication_device_type", speaker.type)
                val alreadyApplied = runCatching { Settings.callVolumeAppliedOnce(context) }
                    .getOrElse { error ->
                        report.put("call_volume_error", "${error.javaClass.simpleName}: ${error.message}")
                        false
                    }
                builtinSpeakerActive = ok && if (alreadyApplied) {
                    true
                } else {
                    runCatching {
                        audioManager.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }.getOrElse { error ->
                        report.put(
                            "communication_device_error",
                            "${error.javaClass.simpleName}: ${error.message}",
                        )
                        false
                    }
                }
            } else {
                report.put("communication_device_set", false)
                report.put("communication_device_error", "sin altavoz integrado")
            }
        } else {
            report.put("communication_device_set", false)
            report.put("communication_device_error", "API < 31")
        }
        CallVolumeEnforcer(
            audioManager = audioManager,
            alreadyApplied = { Settings.callVolumeAppliedOnce(context) },
            markApplied = { Settings.setCallVolumeAppliedOnce(context) },
            report = { key, value -> report.put(key, value) },
        ).enforce(builtinSpeakerActive)
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .build()
        val granted = audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        report.put("audio_focus_granted", granted)
        focusRequest = request
    }

    /** Cada paso se intenta aunque falle el anterior. */
    fun restore() {
        runCatching { focusRequest?.let { audioManager.abandonAudioFocusRequest(it) } }
        clearCommunicationDeviceIfSupported()
        runCatching { audioManager.mode = previousAudioMode }
    }

    @SuppressLint("NewApi")
    private fun clearCommunicationDeviceIfSupported() {
        if (platformSdkInt >= 31) {
            runCatching { audioManager.clearCommunicationDevice() }
        }
    }
}
