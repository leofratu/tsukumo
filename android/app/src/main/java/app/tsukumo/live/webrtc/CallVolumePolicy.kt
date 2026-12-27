package app.tsukumo.live.webrtc

internal const val CALL_VOLUME_TARGET_PERCENT = 80

internal enum class CallVolumeReason(val wire: String) {
    RAISE("raise"),
    ALREADY_APPLIED("already_applied"),
    NOT_BUILTIN_SPEAKER("not_builtin_speaker"),
    VOLUME_FIXED("volume_fixed"),
    INVALID_RANGE("invalid_range"),
    AT_OR_ABOVE_TARGET("at_or_above_target"),
}

internal data class CallVolumePlan(
    val targetVolume: Int?,
    val reason: CallVolumeReason,
)

internal fun decideCallVolume(
    alreadyApplied: Boolean,
    builtinSpeakerActive: Boolean,
    volumeFixed: Boolean,
    currentVolume: Int,
    maxVolume: Int,
    targetPercent: Int = CALL_VOLUME_TARGET_PERCENT,
): CallVolumePlan {
    if (alreadyApplied) return CallVolumePlan(null, CallVolumeReason.ALREADY_APPLIED)
    if (!builtinSpeakerActive) return CallVolumePlan(null, CallVolumeReason.NOT_BUILTIN_SPEAKER)
    if (volumeFixed) return CallVolumePlan(null, CallVolumeReason.VOLUME_FIXED)
    if (maxVolume <= 0 || currentVolume < 0) return CallVolumePlan(null, CallVolumeReason.INVALID_RANGE)
    val target = targetVolumeFor(maxVolume, targetPercent)
    if (currentVolume >= target) return CallVolumePlan(null, CallVolumeReason.AT_OR_ABOVE_TARGET)
    return CallVolumePlan(target, CallVolumeReason.RAISE)
}

internal fun targetVolumeFor(
    maxVolume: Int,
    targetPercent: Int = CALL_VOLUME_TARGET_PERCENT,
): Int {
    if (maxVolume <= 0) return 0
    return ((maxVolume * targetPercent + 99) / 100).coerceAtMost(maxVolume)
}

internal fun callVolumeWasApplied(
    appliedWithoutError: Boolean,
    requestedVolume: Int,
    rereadVolume: Int,
): Boolean = appliedWithoutError && rereadVolume == requestedVolume
