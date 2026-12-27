package app.tsukumo.live.webrtc

import org.junit.Assert.assertEquals
import org.junit.Test
import org.webrtc.PeerConnection

class StationRtcConfigurationTest {
    @Test
    fun usesMaxBundleAndUnifiedPlan() {
        val config = LiveWebRtcSession.stationRtcConfiguration()
        assertEquals(PeerConnection.SdpSemantics.UNIFIED_PLAN, config.sdpSemantics)
        assertEquals(PeerConnection.BundlePolicy.MAXBUNDLE, config.bundlePolicy)
    }
}
