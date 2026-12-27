package app.tsukumo.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FileRetentionTest {
    private fun file(name: String, size: Long, at: Long) = FileRetention.StoredFile(name, size, at)

    @Test
    fun `count retention deletes only the oldest excess`() {
        val files = (1..5).map { file("det-$it.wav", 100, it.toLong()) }
        val doomed = FileRetention.byCount(files, 3)
        assertEquals(listOf("det-1.wav", "det-2.wav"), doomed.map { it.name })
    }

    @Test
    fun `count retention keeps everything when under the limit`() {
        val files = (1..3).map { file("det-$it.wav", 100, it.toLong()) }
        assertEquals(emptyList<String>(), FileRetention.byCount(files, 5).map { it.name })
    }

    @Test
    fun `count retention breaks ties by name so the order is deterministic`() {
        val files = listOf(
            file("det-b.wav", 10, 7),
            file("det-a.wav", 10, 7),
            file("det-c.wav", 10, 8),
        )
        assertEquals(listOf("det-a.wav"), FileRetention.byCount(files, 2).map { it.name })
    }

    @Test
    fun `byte retention deletes oldest files until the total fits`() {
        val files = listOf(
            file("a.wav", 40, 1),
            file("b.wav", 30, 2),
            file("c.wav", 20, 3),
            file("d.wav", 10, 4),
        )
        assertEquals(listOf("a.wav", "b.wav"), FileRetention.byBytes(files, 50).map { it.name })
    }

    @Test
    fun `byte retention deletes the exact boundary file`() {
        val files = listOf(
            file("a.wav", 25, 1),
            file("b.wav", 25, 2),
            file("c.wav", 25, 3),
        )
        assertEquals(listOf("a.wav"), FileRetention.byBytes(files, 50).map { it.name })
    }

    @Test
    fun `byte retention keeps everything when the total already fits`() {
        val files = listOf(file("a.wav", 10, 1), file("b.wav", 10, 2))
        assertEquals(emptyList<String>(), FileRetention.byBytes(files, 20).map { it.name })
    }

    @Test
    fun `byte retention can delete a single file larger than the cap`() {
        val files = listOf(file("big.wav", 500, 1), file("new.wav", 10, 2))
        assertEquals(listOf("big.wav"), FileRetention.byBytes(files, 100).map { it.name })
    }

    @Test
    fun `byte retention with zero cap deletes every oldest first`() {
        val files = listOf(file("a.wav", 10, 1), file("b.wav", 10, 2))
        assertEquals(listOf("a.wav", "b.wav"), FileRetention.byBytes(files, 0).map { it.name })
    }

    private val day = 24L * 60 * 60 * 1000

    @Test
    fun `the combined plan deletes by age only clips older than the limit`() {
        val now = 20L * day
        val files = listOf(
            file("old.wav", 10, now - 15 * day),
            file("edge.wav", 10, now - 14 * day),
            file("fresh.wav", 10, now - 1 * day),
        )
        assertEquals(
            listOf("old.wav"),
            FileRetention.plan(files, 200, Long.MAX_VALUE, 14 * day, now).map { it.name },
        )
    }

    @Test
    fun `the combined plan deletes excess by count`() {
        val now = 1_000L
        val files = (1..205).map { file("near-$it.wav", 100, it.toLong()) }
        val doomed = FileRetention.plan(files, 200, Long.MAX_VALUE, Long.MAX_VALUE, now)
        assertEquals(5, doomed.size)
        assertEquals((1L..5L).toList(), doomed.map { it.savedAtMillis })
    }

    @Test
    fun `the combined plan deletes excess by space`() {
        val now = 1_000L
        val mb = 1024L * 1024
        val files = listOf(
            file("a.wav", 10 * mb, 1),
            file("b.wav", 10 * mb, 2),
            file("c.wav", 10 * mb, 3),
        )
        assertEquals(listOf("a.wav"), FileRetention.plan(files, 200, 26 * mb, Long.MAX_VALUE, now).map { it.name })
    }

    @Test
    fun `the combined plan deletes excess by days`() {
        val now = 20L * day
        val files = listOf(
            file("old.wav", 10, now - 20 * day),
            file("fresh.wav", 10, now - 2 * day),
        )
        assertEquals(listOf("old.wav"), FileRetention.plan(files, 200, Long.MAX_VALUE, 14 * day, now).map { it.name })
    }

    @Test
    fun `the combined plan applies all limits without double counting`() {
        val now = 20L * day
        val files = (1..5).map { file("near-$it.wav", 10, now - it * day) } +
            file("ancient.wav", 10, now - 30 * day)
        val doomed = FileRetention.plan(files, 4, 30, 14 * day, now)
        assertEquals(listOf("ancient.wav", "near-5.wav", "near-4.wav"), doomed.map { it.name })
    }

    @Test
    fun `a future dated clip is not deleted by age when the clock went backwards`() {
        val now = 20L * day
        val future = file("future.wav", 10, now + 5 * day)
        val fresh = file("fresh.wav", 10, now)
        val files = listOf(future, fresh)
        // El reloj retrocedió: la fecha futura no prueba antigüedad, así que la
        // poda por edad no puede borrar el clip recién guardado ni el futuro.
        assertEquals(
            emptyList<String>(),
            FileRetention.plan(files, 200, Long.MAX_VALUE, 14 * day, now).map { it.name },
        )
    }

    @Test
    fun `a future dated clip is pruned before the freshly saved one`() {
        val now = 20L * day
        val future = file("future.wav", 10, now + 5 * day)
        val fresh = file("fresh.wav", 10, now)
        val old = file("old.wav", 10, now - 2 * day)
        val doomedByCount = FileRetention.byCount(listOf(future, fresh, old), 2, now)
        assertEquals(listOf("future.wav"), doomedByCount.map { it.name })
        val doomedByPlan = FileRetention.plan(
            listOf(future, fresh, old),
            maxCount = 2,
            maxBytes = Long.MAX_VALUE,
            maxAgeMillis = Long.MAX_VALUE,
            nowMillis = now,
        )
        assertEquals(listOf("future.wav"), doomedByPlan.map { it.name })
    }

    @Test
    fun `negative retention limits are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { FileRetention.byCount(emptyList(), -1) }
        assertThrows(IllegalArgumentException::class.java) { FileRetention.byBytes(emptyList(), -1) }
    }
}
