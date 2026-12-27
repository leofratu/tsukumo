package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

class ListeningStatsTest {
    private class Recorded {
        val lines = mutableListOf<FloatArray>()

        fun listener() = ListeningStats.SecondListener { peak, average, rms, feature ->
            lines.add(floatArrayOf(peak, average, rms, feature))
        }
    }

    private fun pcm(vararg samples: Int): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for ((index, sample) in samples.withIndex()) {
            bytes[index * 2] = (sample and 0xFF).toByte()
            bytes[index * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun feedSecond(stats: ListeningStats, sample: Int, count: Int) {
        stats.addPcm(pcm(*IntArray(count) { sample }), 0, count * 2)
    }

    @Test
    fun `a quiet second below both gates is not reported`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 4).also { it.listener = recorded.listener() }
        stats.noteProbability(0.19f)
        stats.noteWindowAverage(0.1f)
        stats.noteFeature(-1f)
        feedSecond(stats, 103, 4)
        assertTrue(recorded.lines.isEmpty())
    }

    @Test
    fun `peak at the floor is reported even when the mic is quiet`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 2).also { it.listener = recorded.listener() }
        stats.noteProbability(0.2f)
        feedSecond(stats, 1, 2)
        assertEquals(1, recorded.lines.size)
        assertEquals(0.2f, recorded.lines[0][0], 0.0001f)
    }

    @Test
    fun `rms just above minus fifty dBFS is reported with a low peak`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 1).also { it.listener = recorded.listener() }
        stats.noteProbability(0.01f)
        stats.addPcm(pcm(104), 0, 2)
        assertEquals(1, recorded.lines.size)
        assertTrue(recorded.lines[0][2] > -50f)
    }

    @Test
    fun `rms at or below minus fifty dBFS stays quiet when the peak is low`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 1).also { it.listener = recorded.listener() }
        stats.noteProbability(0.199f)
        stats.addPcm(pcm(103), 0, 2)
        assertTrue(recorded.lines.isEmpty())
    }

    @Test
    fun `the second keeps the max probability average and feature`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 4).also { it.listener = recorded.listener() }
        stats.noteProbability(0.4f)
        stats.noteProbability(0.91f)
        stats.noteProbability(0.2f)
        stats.noteWindowAverage(0.3f)
        stats.noteWindowAverage(0.88f)
        stats.noteWindowAverage(0.5f)
        stats.noteFeature(-2f)
        stats.noteFeature(4.5f)
        stats.noteFeature(1f)
        feedSecond(stats, 1000, 4)
        assertEquals(1, recorded.lines.size)
        assertEquals(0.91f, recorded.lines[0][0], 0.0001f)
        assertEquals(0.88f, recorded.lines[0][1], 0.0001f)
        assertEquals(4.5f, recorded.lines[0][3], 0.0001f)
    }

    @Test
    fun `rms is twenty log ten of the sample rms over full scale`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 4).also { it.listener = recorded.listener() }
        val samples = intArrayOf(1000, -1000, 1000, -1000)
        stats.noteProbability(0.5f)
        stats.addPcm(pcm(*samples), 0, samples.size * 2)
        val meanSquare = samples.sumOf { it.toDouble() * it.toDouble() } / samples.size
        val expected = (20.0 * log10(sqrt(meanSquare) / 32768.0)).toFloat()
        assertEquals(expected, recorded.lines[0][2], 0.001f)
    }

    @Test
    fun `a missing average or feature is logged as zero`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 1).also { it.listener = recorded.listener() }
        stats.noteProbability(0.4f)
        stats.addPcm(pcm(0), 0, 2)
        assertEquals(0f, recorded.lines[0][1], 0f)
        assertEquals(0f, recorded.lines[0][3], 0f)
    }

    @Test
    fun `seconds do not leak into each other`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 2).also { it.listener = recorded.listener() }
        stats.noteProbability(0.9f)
        stats.noteWindowAverage(0.8f)
        stats.noteFeature(9f)
        feedSecond(stats, 2000, 2)
        stats.noteProbability(0.3f)
        stats.noteFeature(1f)
        feedSecond(stats, 2000, 2)
        assertEquals(2, recorded.lines.size)
        assertEquals(0.9f, recorded.lines[0][0], 0.0001f)
        assertEquals(0.8f, recorded.lines[0][1], 0.0001f)
        assertEquals(9f, recorded.lines[0][3], 0.0001f)
        assertEquals(0.3f, recorded.lines[1][0], 0.0001f)
        assertEquals(0f, recorded.lines[1][1], 0f)
        assertEquals(1f, recorded.lines[1][3], 0.0001f)
    }

    @Test
    fun `an odd trailing byte is completed by the next buffer`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 1).also { it.listener = recorded.listener() }
        stats.noteProbability(0.5f)
        val bytes = pcm(104)
        stats.addPcm(bytes, 0, 1)
        assertTrue(recorded.lines.isEmpty())
        stats.addPcm(bytes, 1, 1)
        assertEquals(1, recorded.lines.size)
        assertTrue(recorded.lines[0][2] > -50f)
    }

    @Test
    fun `a loud second with no listener completes without throwing and clears its aggregates`() {
        val stats = ListeningStats(samplesPerSecond = 4)
        assertTrue(stats.listener == null)
        stats.noteProbability(0.99f)
        stats.noteWindowAverage(0.8f)
        stats.noteFeature(7f)
        feedSecond(stats, 30000, 4)
        val recorded = Recorded()
        stats.listener = recorded.listener()
        stats.noteProbability(0.1f)
        feedSecond(stats, 1, 4)
        assertTrue(recorded.lines.isEmpty())
    }

    @Test
    fun `an empty buffer keeps a pending odd byte for the next call`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 1).also { it.listener = recorded.listener() }
        stats.noteProbability(0.5f)
        val bytes = pcm(104)
        stats.addPcm(bytes, 0, 1)
        stats.addPcm(bytes, 0, 0)
        assertTrue(recorded.lines.isEmpty())
        stats.addPcm(bytes, 1, 1)
        assertEquals(1, recorded.lines.size)
    }

    @Test
    fun `reset drops a partial second`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 4).also { it.listener = recorded.listener() }
        stats.noteProbability(0.99f)
        stats.addPcm(pcm(30000, 30000), 0, 4)
        stats.reset()
        feedSecond(stats, 1, 4)
        assertTrue(recorded.lines.isEmpty())
    }

    @Test
    fun `the log line uses fixed decimals`() {
        assertEquals(
            "stats peak=0.500 avg=0.250 rms=-12.5 feat=1.000",
            ListeningStats.formatLine(0.5f, 0.25f, -12.5f, 1f),
        )
    }

    @Test
    fun `one buffer covering several seconds logs each completed second`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 2).also { it.listener = recorded.listener() }
        stats.noteProbability(0.4f)
        val first = intArrayOf(1000, -1000, 2000, -2000, 3000)
        stats.addPcm(pcm(*first), 0, first.size * 2)
        assertEquals(2, recorded.lines.size)
        assertEquals(0.4f, recorded.lines[0][0], 0.0001f)
        assertEquals(0f, recorded.lines[1][0], 0f)
        assertEquals(rmsDb(1000, -1000), recorded.lines[0][2], 0.001f)
        assertEquals(rmsDb(2000, -2000), recorded.lines[1][2], 0.001f)
        stats.noteProbability(0.7f)
        stats.addPcm(pcm(-3000), 0, 2)
        assertEquals(3, recorded.lines.size)
        assertEquals(0.7f, recorded.lines[2][0], 0.0001f)
        assertEquals(rmsDb(3000, -3000), recorded.lines[2][2], 0.001f)
    }

    @Test
    fun `silence with a peak at the floor logs negative infinity rms`() {
        val recorded = Recorded()
        val stats = ListeningStats(samplesPerSecond = 2).also { it.listener = recorded.listener() }
        stats.noteProbability(0.2f)
        stats.addPcm(pcm(0, 0), 0, 4)
        assertEquals(1, recorded.lines.size)
        assertEquals(0.2f, recorded.lines[0][0], 0f)
        assertEquals(Float.NEGATIVE_INFINITY, recorded.lines[0][2], 0f)
        assertEquals(
            "stats peak=0.200 avg=0.000 rms=-Infinity feat=0.000",
            ListeningStats.formatLine(
                recorded.lines[0][0],
                recorded.lines[0][1],
                recorded.lines[0][2],
                recorded.lines[0][3],
            ),
        )
    }

    @Test
    fun `constant amplitude one oh three is not above the rms gate`() {
        val quiet = 20.0 * log10(103.0 / 32768.0)
        val loud = 20.0 * log10(104.0 / 32768.0)
        assertTrue(abs(quiet) > 0)
        assertTrue(quiet <= -50.0)
        assertTrue(loud > -50.0)
    }

    private fun rmsDb(vararg samples: Int): Float {
        val meanSquare = samples.sumOf { it.toDouble() * it.toDouble() } / samples.size
        return (20.0 * log10(sqrt(meanSquare) / 32768.0)).toFloat()
    }
}
