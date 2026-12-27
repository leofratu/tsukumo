package app.tsukumo.live

import app.tsukumo.live.ajustes.Settings
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The exact text of the score and the threshold, with values the detector and the slider produce. */
class MainActivityNumberTextJvmTest {
    private val previousLocale = Locale.getDefault()

    /** A decimal comma as default, so formatting with the default locale shows up. */
    @Before
    fun useDecimalComma() = Locale.setDefault(Locale.GERMANY)

    @After
    fun restoreLocale() = Locale.setDefault(previousLocale)

    @Test
    fun `spanish shows the score and threshold digits unchanged`() {
        assertNumberTexts(
            folder = "values-es",
            score = "Detectado. Última puntuación: ",
            threshold = "Umbral de detección: %s (más alto = menos falsos positivos)",
        )
    }

    @Test
    fun `english shows the score and threshold digits unchanged`() {
        assertNumberTexts(
            folder = "values",
            score = "Detected. Last score: ",
            threshold = "Detection threshold: %s (higher = fewer false positives)",
        )
    }

    private fun assertNumberTexts(folder: String, score: String, threshold: String) {
        MainActivityJvmHarness(
            mapOf(Settings.KEY_THRESHOLD to 0.9f),
            stringsFolder = folder,
        ).use { h ->
            h.launch()
            h.assertShows(threshold.replace("%s", "0.90"))

            val (bar, state) = h.seekRecords.single()
            val listener = state.seekListener!!
            for ((progress, digits) in listOf(0 to "0.50", 1 to "0.50", 470 to "0.97", 499 to "1.00")) {
                listener.onProgressChanged(bar, progress, true)
                h.assertShows(threshold.replace("%s", digits))
            }

            for ((value, digits) in listOf(0.5f to "0.50", 0.93f to "0.93", 0.99609375f to "1.00", 0.125f to "0.13")) {
                h.deliverDetection(count = 1, score = value)
                h.assertShows(score + digits)
            }
        }
    }

    private fun MainActivityJvmHarness.assertShows(text: String) {
        assertTrue("missing '$text' in ${texts()}", hasText(text))
    }
}
