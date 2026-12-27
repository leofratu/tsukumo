package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DailyPruneTest {
    @Test
    fun `pruning runs at once and then once a day while alive`() {
        val posted = mutableListOf<Pair<Long, Runnable>>()
        var pruned = 0
        val daily = DailyPrune(
            postDelayed = { delay, work -> posted += delay to work },
            remove = { },
            prune = { pruned += 1 },
        )
        daily.start()
        assertEquals(0L, posted[0].first)
        posted.removeAt(0).second.run()
        assertEquals(1, pruned)
        assertEquals(DailyPrune.DAY_MS, posted[0].first)
        posted.removeAt(0).second.run()
        assertEquals(2, pruned)
        assertEquals(DailyPrune.DAY_MS, posted[0].first)
    }

    @Test
    fun `stopping removes the pending prune`() {
        val posted = mutableListOf<Pair<Long, Runnable>>()
        var removed: Runnable? = null
        var pruned = 0
        val daily = DailyPrune(
            postDelayed = { delay, work -> posted += delay to work },
            remove = { work -> removed = work },
            prune = { pruned += 1 },
        )
        daily.start()
        daily.stop()
        assertTrue(removed === posted[0].second)
        assertFalse(posted[0].second === null)
    }
}
