package app.tsukumo.live.webrtc

import android.media.AudioManager

/**
 * Sube el volumen de llamada una sola vez por instalación cuando el parlante
 * integrado ya es el dispositivo de comunicación. Nunca lo baja y cualquier
 * fallo queda en el reporte sin cortar la conversación.
 */
internal class CallVolumeEnforcer(
    private val audioManager: AudioManager,
    private val alreadyApplied: () -> Boolean,
    private val markApplied: () -> Boolean,
    private val report: (String, Any?) -> Unit,
) {
    fun enforce(builtinSpeakerActive: Boolean) {
        val max = runCatching {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        }.getOrElse { error ->
            report("call_volume_error", errorText(error))
            -1
        }
        val before = runCatching {
            audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        }.getOrElse { error ->
            report("call_volume_error", errorText(error))
            -1
        }
        val fixed = runCatching { audioManager.isVolumeFixed }.getOrDefault(false)
        val appliedBefore = runCatching { alreadyApplied() }.getOrElse { false }
        val plan = decideCallVolume(
            alreadyApplied = appliedBefore,
            builtinSpeakerActive = builtinSpeakerActive,
            volumeFixed = fixed,
            currentVolume = before,
            maxVolume = max,
        )

        report("call_volume_max", max)
        report("call_volume_before", before)
        report("call_volume_target", plan.targetVolume ?: targetVolumeFor(max))
        report("call_volume_plan", plan.reason.wire)

        var after = before
        var adjustment = plan.reason.wire
        val target = plan.targetVolume
        if (target != null) {
            val applied = runCatching {
                audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, target, 0)
                true
            }.getOrElse { error ->
                report("call_volume_error", errorText(error))
                false
            }
            after = runCatching {
                audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
            }.getOrElse { after }
            if (callVolumeWasApplied(applied, target, after)) {
                markAppliedOrReport()
                adjustment = CallVolumeReason.RAISE.wire
            } else {
                if (applied) report("call_volume_error", "volumen no aplicado")
                adjustment = if (applied) "not_applied" else "apply_failed"
            }
        } else if (plan.reason == CallVolumeReason.AT_OR_ABOVE_TARGET) {
            markAppliedOrReport()
        }

        report("call_volume_after", after)
        report("call_volume_adjustment", adjustment)
    }

    private fun markAppliedOrReport() {
        val marked = runCatching { markApplied() }.getOrElse { error ->
            report("call_volume_error", errorText(error))
            return
        }
        if (!marked) report("call_volume_error", "marca no guardada")
    }

    private fun errorText(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message}"
}
