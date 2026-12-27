package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ListeningNoticeTest {
    @Test
    fun `the lost-enrollment warning wins over the detection text`() {
        assertEquals(
            "sin registro",
            listeningNotificationText(coreWarning = "sin registro", extraText = "3 detecciones", defaultText = "escuchando"),
        )
        assertEquals(
            "3 detecciones",
            listeningNotificationText(coreWarning = null, extraText = "3 detecciones", defaultText = "escuchando"),
        )
        assertEquals(
            "escuchando",
            listeningNotificationText(coreWarning = null, extraText = null, defaultText = "escuchando"),
        )
    }

    @Test
    fun `a refresh only publishes while this instance still listens`() {
        assertTrue(shouldRefreshListeningNotification(serviceDestroyed = false, foregroundListening = true))
        assertFalse(shouldRefreshListeningNotification(serviceDestroyed = true, foregroundListening = true))
        assertFalse(shouldRefreshListeningNotification(serviceDestroyed = false, foregroundListening = false))
        assertFalse(shouldRefreshListeningNotification(serviceDestroyed = true, foregroundListening = false))
    }
}
