package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearMissClipTest {
    @Test
    fun `the clip is about four seconds in the same wav format`() {
        val plan = NearMissClip.plan
        assertEquals(96_000 + 32_000, plan.totalBytes)
        assertEquals(0, plan.postBytes)
    }

    @Test
    fun `only a peak at or above the floor is saved`() {
        assertFalse(NearMissClip.shouldSave(0.49f))
        assertTrue(NearMissClip.shouldSave(0.50f))
        assertTrue(NearMissClip.shouldSave(0.98f))
        assertTrue(NearMissClip.shouldSave(0.99f))
        assertTrue(NearMissClip.shouldSave(1.0f))
    }

    @Test
    fun `a loose peak that the average did not activate is still saved`() {
        // Ventana de 5, umbral 0.99: el promedio 0.7984 no activa, pero el
        // máximo suelto (0.996) sí pasa el umbral y antes se descartaba.
        val scores = listOf(0.8f, 0.996f, 0.996f, 0.9f, 0.3f)
        val episode = NearMissEpisode()
        var ended: Float? = null
        scores.forEachIndexed { index, score ->
            ended = episode.observe(score, nowElapsed = index * 100L) ?: ended
        }
        assertEquals(0.996f, ended!!, 0.0001f)
        assertTrue(NearMissClip.shouldSave(ended))
    }

    @Test
    fun `after an activation everything is ignored until the score falls below the floor`() {
        val episode = NearMissEpisode()
        assertNull(episode.observe(0.99f, activated = true, nowElapsed = 0L))
        // La pausa sigue con puntajes altos: no abre un «casi» falso.
        assertNull(episode.observe(0.996f, nowElapsed = 100L))
        assertNull(episode.observe(0.98f, nowElapsed = 200L))
        assertNull(episode.observe(0.7f, nowElapsed = 300L))
        assertNull(episode.observe(0.3f, nowElapsed = 400L))
        // Ya en silencio y pasada la pausa, el siguiente episodio real sí cuenta.
        assertNull(episode.observe(0.3f, nowElapsed = 2_500L))
        assertNull(episode.observe(0.72f, nowElapsed = 2_600L))
        assertEquals(0.72f, episode.observe(0.2f, nowElapsed = 2_700L)!!, 0.0001f)
    }

    @Test
    fun `after an activation no nearly-miss is saved until the two second pause ends`() {
        val episode = NearMissEpisode()
        assertNull(episode.observe(0.99f, activated = true, nowElapsed = 10_000L))
        // Cae por debajo del piso dentro de la pausa: con solo mirar el puntaje
        // se abriría un episodio con el audio de la activación real.
        assertNull(episode.observe(0.40f, nowElapsed = 10_300L))
        assertNull(episode.observe(0.70f, nowElapsed = 10_600L))
        assertNull(episode.observe(0.40f, nowElapsed = 10_900L))
        assertNull(episode.observe(0.85f, nowElapsed = 11_500L))
        assertNull(episode.observe(0.40f, nowElapsed = 11_900L))
        // Recién terminada la pausa y con el puntaje bajo se vuelve a armar.
        assertNull(episode.observe(0.40f, nowElapsed = 12_100L))
        assertNull(episode.observe(0.80f, nowElapsed = 12_300L))
        assertEquals(0.80f, episode.observe(0.40f, nowElapsed = 12_400L)!!, 0.0001f)
    }

    @Test
    fun `the episode keeps its peak and ends below the floor`() {
        val episode = NearMissEpisode()
        assertNull(episode.observe(0.61f, nowElapsed = 0L))
        assertNull(episode.observe(0.83f, nowElapsed = 100L))
        assertNull(episode.observe(0.72f, nowElapsed = 200L))
        assertEquals(0.83f, episode.observe(0.49f, nowElapsed = 300L)!!, 0.0001f)
        assertNull(episode.observe(0.49f, nowElapsed = 400L))
    }

    @Test
    fun `an episode that ends in an activation saves no clip`() {
        val episode = NearMissEpisode()
        assertNull(episode.observe(0.70f, nowElapsed = 0L))
        assertNull(episode.observe(0.99f, activated = true, nowElapsed = 100L))
        assertNull(episode.observe(0.40f, nowElapsed = 200L))
        assertNull(episode.end())
    }

    @Test
    fun `two episodes in a row produce two independent peaks`() {
        val episode = NearMissEpisode()
        assertNull(episode.observe(0.60f, nowElapsed = 0L))
        assertEquals(0.60f, episode.observe(0.40f, nowElapsed = 100L)!!, 0.0001f)
        assertNull(episode.observe(0.75f, nowElapsed = 200L))
        assertEquals(0.75f, episode.observe(0.40f, nowElapsed = 300L)!!, 0.0001f)
    }

    @Test
    fun `finishing the session flushes the running episode`() {
        val episode = NearMissEpisode()
        assertNull(episode.observe(0.64f, nowElapsed = 0L))
        assertEquals(0.64f, episode.end()!!, 0.0001f)
        assertNull(episode.end())
    }

    @Test
    fun `at most one clip every ten seconds`() {
        assertTrue(NearMissClip.withinInterval(null, 1_000))
        assertFalse(NearMissClip.withinInterval(1_000, 10_999))
        assertTrue(NearMissClip.withinInterval(1_000, 11_000))
        assertTrue(NearMissClip.withinInterval(1_000, 12_000))
    }

    @Test
    fun `a write that starts too late is discarded`() {
        val now = 1_000_000L
        assertFalse(NearMissClip.isTooLate(now, now))
        assertFalse(NearMissClip.isTooLate(now, now + NearMissClip.MAX_WRITE_DELAY_MS))
        assertTrue(NearMissClip.isTooLate(now, now + NearMissClip.MAX_WRITE_DELAY_MS + 1))
    }

    @Test
    fun `the name carries the time and the score`() {
        assertEquals("near-1700000000000-0.731.wav", NearMissClip.fileName(1_700_000_000_000L, 0.7312f))
    }

    @Test
    fun `a rejected activation name carries both scores and a distinct prefix`() {
        assertEquals(
            "reject-1700000000000-0.993-0.004.wav",
            NearMissClip.rejectedFileName(1_700_000_000_000L, 0.9932f, 0.0041f),
        )
    }
}
