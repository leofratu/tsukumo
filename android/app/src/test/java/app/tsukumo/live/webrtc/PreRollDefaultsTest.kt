package app.tsukumo.live.webrtc

import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import org.junit.Assert.assertEquals
import org.junit.Test

class PreRollDefaultsTest {
    @Test
    fun theInformedPreRollMatchesTheRealOne() {
        assertEquals(1500, OfferMetadata().preRollMs)
        val config = LiveWebRtcSession.Config(sessionOrigin = SessionOrigin.WAKE_WORD, idioma = IDIOMA_VOZ_ES)
        assertEquals(1500, config.preRollMs)
    }
}
