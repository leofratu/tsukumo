package app.tsukumo.live

/**
 * Pure retention policy over saved capture files. Oldest is by [StoredFile.savedAtMillis],
 * with name as a stable tie-breaker, so an injected clock and fake sizes are
 * enough to test both limits.
 */
object FileRetention {
    data class StoredFile(val name: String, val sizeBytes: Long, val savedAtMillis: Long)

    /**
     * Un archivo con fecha futura (reloj movido) se trata como el más viejo:
     * así no desplaza al clip recién guardado y la poda lo retira primero.
     */
    private fun oldestFirst(
        files: List<StoredFile>,
        nowMillis: Long = Long.MAX_VALUE,
    ): List<StoredFile> = files.sortedWith(
        compareBy(
            { if (it.savedAtMillis > nowMillis) Long.MIN_VALUE else it.savedAtMillis },
            { it.name },
        ),
    )

    /** Files to delete so that at most [maxCount] newest remain. */
    fun byCount(
        files: List<StoredFile>,
        maxCount: Int,
        nowMillis: Long = Long.MAX_VALUE,
    ): List<StoredFile> {
        require(maxCount >= 0) { "maxCount must not be negative" }
        val oldestFirst = oldestFirst(files, nowMillis)
        val excess = (oldestFirst.size - maxCount).coerceAtLeast(0)
        return oldestFirst.take(excess)
    }

    /** Files to delete, oldest first, until the total size fits [maxBytes]. */
    fun byBytes(
        files: List<StoredFile>,
        maxBytes: Long,
        nowMillis: Long = Long.MAX_VALUE,
    ): List<StoredFile> {
        require(maxBytes >= 0) { "maxBytes must not be negative" }
        val oldestFirst = oldestFirst(files, nowMillis)
        var total = oldestFirst.sumOf { it.sizeBytes }
        val doomed = ArrayList<StoredFile>()
        for (file in oldestFirst) {
            if (total <= maxBytes) break
            doomed.add(file)
            total -= file.sizeBytes
        }
        return doomed
    }

    /**
     * All files to delete so the remaining set satisfies the three limits at
     * once: age, then count, then total size, all oldest first. Each limit is
     * applied to what the previous ones already left, so the plan never deletes
     * a file twice. Una fecha futura no prueba antigüedad: si el reloj
     * retrocedió, el clip recién guardado no puede caer por edad. Sigue
     * ordenándose como el más viejo para la poda por cantidad o tamaño.
     */
    fun plan(
        files: List<StoredFile>,
        maxCount: Int,
        maxBytes: Long,
        maxAgeMillis: Long,
        nowMillis: Long,
    ): List<StoredFile> {
        require(maxCount >= 0) { "maxCount must not be negative" }
        require(maxBytes >= 0) { "maxBytes must not be negative" }
        val oldestFirst = oldestFirst(files, nowMillis)
        val aged = oldestFirst.filter { nowMillis - it.savedAtMillis > maxAgeMillis }
        val agedNames = aged.mapTo(HashSet()) { it.name }
        val afterAge = oldestFirst.filter { it.name !in agedNames }

        val countExcess = if (afterAge.size > maxCount) {
            afterAge.take(afterAge.size - maxCount)
        } else {
            emptyList()
        }
        val afterCount = afterAge.drop(countExcess.size)

        var total = afterCount.sumOf { it.sizeBytes }
        val byteExcess = ArrayList<StoredFile>()
        for (file in afterCount) {
            if (total <= maxBytes) break
            byteExcess.add(file)
            total -= file.sizeBytes
        }
        return aged + countExcess + byteExcess
    }
}
