package app.tsukumo.live.webrtc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionFinishTest {
    @Test
    fun `a not addressed close is silent`() {
        assertFalse(LiveSessionFinish.playsErrorTone(ok = true, serviceDestroyed = false))
    }

    @Test
    fun `a real failure still plays the error tone unless the service is gone`() {
        assertTrue(LiveSessionFinish.playsErrorTone(ok = false, serviceDestroyed = false))
        assertFalse(LiveSessionFinish.playsErrorTone(ok = false, serviceDestroyed = true))
    }

    @Test
    fun `after not addressed the service takes the path that restores the detector`() {
        // Sesión abierta por palabra clave: el detector se entregó a WebRTC y
        // el cierre ordenado no cambia el camino de vuelta a la escucha local.
        assertTrue(
            LiveSessionFinish.restoresDetector(
                detectorStopped = true,
                stoppedForHandover = true,
                listeningRequested = true,
                serviceDestroyed = false,
            ),
        )
        assertTrue(
            LiveSessionFinish.restoresDetector(
                detectorStopped = false,
                stoppedForHandover = true,
                listeningRequested = true,
                serviceDestroyed = false,
            ),
        )
    }

    @Test
    fun `no listening request or a destroyed service does not restore the detector`() {
        assertFalse(
            LiveSessionFinish.restoresDetector(
                detectorStopped = true,
                stoppedForHandover = true,
                listeningRequested = false,
                serviceDestroyed = false,
            ),
        )
        assertFalse(
            LiveSessionFinish.restoresDetector(
                detectorStopped = true,
                stoppedForHandover = true,
                listeningRequested = true,
                serviceDestroyed = true,
            ),
        )
        assertFalse(
            LiveSessionFinish.restoresDetector(
                detectorStopped = false,
                stoppedForHandover = false,
                listeningRequested = true,
                serviceDestroyed = false,
            ),
        )
    }
}
