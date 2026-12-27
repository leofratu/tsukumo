package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallVolumePolicyTest {
    @Test
    fun `below target on builtin speaker raises to eighty percent`() {
        val plan = decideCallVolume(
            alreadyApplied = false,
            builtinSpeakerActive = true,
            volumeFixed = false,
            currentVolume = 5,
            maxVolume = 15,
        )
        assertEquals(CallVolumeReason.RAISE, plan.reason)
        assertEquals(12, plan.targetVolume)
    }

    @Test
    fun `equal to target is left alone`() {
        val plan = decideCallVolume(
            alreadyApplied = false,
            builtinSpeakerActive = true,
            volumeFixed = false,
            currentVolume = 12,
            maxVolume = 15,
        )
        assertEquals(CallVolumeReason.AT_OR_ABOVE_TARGET, plan.reason)
        assertNull(plan.targetVolume)
    }

    @Test
    fun `above target is never lowered`() {
        val plan = decideCallVolume(
            alreadyApplied = false,
            builtinSpeakerActive = true,
            volumeFixed = false,
            currentVolume = 14,
            maxVolume = 15,
        )
        assertEquals(CallVolumeReason.AT_OR_ABOVE_TARGET, plan.reason)
        assertNull(plan.targetVolume)
    }

    @Test
    fun `once applied the owner keeps control even when volume is low again`() {
        val plan = decideCallVolume(
            alreadyApplied = true,
            builtinSpeakerActive = true,
            volumeFixed = false,
            currentVolume = 5,
            maxVolume = 15,
        )
        assertEquals(CallVolumeReason.ALREADY_APPLIED, plan.reason)
        assertNull(plan.targetVolume)
    }

    @Test
    fun `a failed or unverified apply does not mark the installation`() {
        assertFalse(callVolumeWasApplied(appliedWithoutError = false, requestedVolume = 12, rereadVolume = 12))
        assertFalse(callVolumeWasApplied(appliedWithoutError = true, requestedVolume = 12, rereadVolume = 5))
        assertTrue(callVolumeWasApplied(appliedWithoutError = true, requestedVolume = 12, rereadVolume = 12))
    }

    @Test
    fun `headphones and bluetooth leave the call volume alone`() {
        val plan = decideCallVolume(
            alreadyApplied = false,
            builtinSpeakerActive = false,
            volumeFixed = false,
            currentVolume = 5,
            maxVolume = 15,
        )
        assertEquals(CallVolumeReason.NOT_BUILTIN_SPEAKER, plan.reason)
        assertNull(plan.targetVolume)
    }

    @Test
    fun `a fixed volume device is reported without touching the stream`() {
        val plan = decideCallVolume(
            alreadyApplied = false,
            builtinSpeakerActive = true,
            volumeFixed = true,
            currentVolume = 5,
            maxVolume = 15,
        )
        assertEquals(CallVolumeReason.VOLUME_FIXED, plan.reason)
        assertNull(plan.targetVolume)
    }

    @Test
    fun `target rounds up so the stream reaches at least eighty percent`() {
        assertEquals(12, targetVolumeFor(15))
        assertEquals(6, targetVolumeFor(7))
        assertEquals(0, targetVolumeFor(0))
    }
}
