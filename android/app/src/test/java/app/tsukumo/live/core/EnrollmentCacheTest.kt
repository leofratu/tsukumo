package app.tsukumo.live.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * La caché que leen la pantalla y las detecciones. Un fallo de lectura no
 * puede quedarse cacheado: la siguiente consulta vuelve a leer, y un refresco
 * que falla no borra un estado bueno que ya estaba.
 */
class EnrollmentCacheTest {
    private val token = "ab".repeat(32)
    private val enrollment = StoredEnrollment(
        baseUrl = URL("https://127.0.0.1:8443"),
        pin = "sha256/" + "A".repeat(43) + "=",
        token = token,
        revoked = false,
    )
    private val enrolled = EnrollmentSnapshot.from(enrollment)
    private val missing = EnrollmentSnapshot.from(null)

    @Test
    fun `a readable snapshot is served from the cache without another read`() {
        var reads = 0
        val cache = EnrollmentCache { reads += 1; enrolled }

        assertEquals(enrolled, cache.refresh())
        assertEquals(enrolled, cache.cached())
        assertEquals(enrolled, cache.cached())
        assertEquals(1, reads)
    }

    @Test
    fun `an unreadable read is never served twice from the cache`() {
        var reads = 0
        val cache = EnrollmentCache {
            reads += 1
            if (reads == 1) EnrollmentSnapshot.unreadable() else enrolled
        }

        assertEquals(CoreEnrollmentState.UNREADABLE, cache.refresh().state)
        assertNull(cache.cached())
        // Antes se devolvía siempre la caché UNREADABLE: la detección quedaba
        // sorda hasta otro cambio de fase o un reinicio.
        assertEquals(enrolled, cache.refresh())
        assertEquals(2, reads)
    }

    @Test
    fun `a readable snapshot is refreshed when the enrollment changes`() {
        var next = enrolled
        var reads = 0
        val cache = EnrollmentCache { reads += 1; next }

        assertEquals(enrolled, cache.refresh())
        next = missing
        assertEquals(missing, cache.refresh())
        assertEquals(missing, cache.cached())
        assertEquals(2, reads)
    }

    @Test
    fun `a failed refresh keeps the last readable snapshot`() {
        var fail = false
        val cache = EnrollmentCache {
            if (fail) EnrollmentSnapshot.unreadable() else enrolled
        }
        assertEquals(enrolled, cache.refresh())

        fail = true
        assertEquals(CoreEnrollmentState.UNREADABLE, cache.refresh().state)
        // El fallo pasajero no borra el estado bueno cacheado.
        assertEquals(enrolled, cache.cached())
    }

    @Test
    fun `a reader that throws is treated as unreadable and retried`() {
        var throwNow = true
        val cache = EnrollmentCache {
            if (throwNow) throw IllegalStateException("keystore busy") else enrolled
        }

        assertEquals(CoreEnrollmentState.UNREADABLE, cache.refresh().state)
        assertNull(cache.cached())
        throwNow = false
        assertEquals(enrolled, cache.refresh())
    }

    @Test
    fun `invalidating drops the cached state so the next query rereads`() {
        var next = enrolled
        var reads = 0
        val cache = EnrollmentCache { reads += 1; next }

        assertEquals(enrolled, cache.refresh())
        cache.invalidate()
        assertNull(cache.cached())

        next = missing
        assertEquals(missing, cache.refresh())
        assertEquals(2, reads)
    }

    @Test
    fun `a read in flight when the enrollment changes does not repopulate the cache`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lock = Any()
        var reads = 0
        val cache = EnrollmentCache {
            val read = synchronized(lock) { reads += 1; reads }
            if (read == 1) {
                started.countDown()
                assertTrue(release.await(2, TimeUnit.SECONDS))
                enrolled
            } else {
                missing
            }
        }

        val worker = Thread({ cache.refresh() }).apply { start() }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        cache.invalidate()
        release.countDown()
        worker.join(2_000)

        assertNull("una lectura vieja repobló la caché", cache.cached())
    }

    @Test
    fun `a read that started earlier and finishes late does not overwrite a newer one`() {
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val lock = Any()
        var reads = 0
        val older = EnrollmentSnapshot.from(enrollment.copy(token = token))
        val newer = EnrollmentSnapshot.from(enrollment.copy(token = "cd".repeat(32)))
        val cache = EnrollmentCache {
            val read = synchronized(lock) { reads += 1; reads }
            if (read == 1) {
                firstStarted.countDown()
                assertTrue(releaseFirst.await(2, TimeUnit.SECONDS))
                older
            } else {
                newer
            }
        }

        val worker = Thread({ cache.refresh() }).apply { start() }
        assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
        assertEquals(newer, cache.refresh())
        releaseFirst.countDown()
        worker.join(2_000)

        assertEquals("una lectura vieja pisó a una más nueva", newer, cache.cached())
    }

    @Test
    fun `an empty cache reports no snapshot and reads on demand`() {
        val cache = EnrollmentCache { missing }
        assertNull(cache.cached())
        assertEquals(missing, cache.refresh())
        assertEquals(missing, cache.cached())
    }
    @Test
    fun `a nested readable refresh is kept when the outer read started earlier`() {
        lateinit var cache: EnrollmentCache
        var reads = 0
        cache = EnrollmentCache {
            reads += 1
            if (reads == 1) {
                cache.invalidate()
                val inner = cache.refresh()
                assertEquals(missing, inner)
                enrolled
            } else {
                missing
            }
        }
        assertEquals(missing, cache.refresh())
        assertEquals(missing, cache.cached())
    }

}
