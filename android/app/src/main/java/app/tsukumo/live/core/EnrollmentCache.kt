package app.tsukumo.live.core

/**
 * Caché del registro para no descifrar con el Keystore en cada consulta.
 * Nunca deja cacheado un resultado UNREADABLE: un fallo de lectura no puede
 * dejar sorda a la detección hasta el próximo cambio de fase o un reinicio.
 * Y un refresco que falla no borra un estado bueno que ya estaba.
 *
 * La lectura la ejecuta quien llama, así que solo se usa fuera del hilo
 * principal (o desde el refresco asíncrono de
 * [EnrollmentReader]).
 */
internal class EnrollmentCache(
    private val read: () -> EnrollmentSnapshot,
) {
    private val lock = Any()

    @Volatile
    private var cached: EnrollmentSnapshot? = null

    /** Cambia con cada invalidación: una lectura que empezó antes no cachea. */
    private var generation = 0L

    /** Orden de arranque de las lecturas, para que una vieja no pise a una nueva. */
    private var started = 0L
    private var applied = 0L

    /** El último estado legible cacheado, o null si todavía no hay uno. */
    fun cached(): EnrollmentSnapshot? = cached

    /** Descarta el estado cacheado porque el registro cambió. */
    fun invalidate() {
        synchronized(lock) {
            cached = null
            generation += 1
        }
    }

    /**
     * Relee y solo cachea un resultado legible y de la generación vigente. Si
     * una lectura más nueva ya se aplicó, no la pisa. Nunca lanza.
     */
    fun refresh(): EnrollmentSnapshot {
        val sequence: Long
        val readGeneration: Long
        synchronized(lock) {
            sequence = ++started
            readGeneration = generation
        }
        val next = try {
            read()
        } catch (_: Exception) {
            EnrollmentSnapshot.unreadable()
        }
        if (next.state == CoreEnrollmentState.UNREADABLE) return next
        return synchronized(lock) {
            when {
                readGeneration != generation -> cached ?: EnrollmentSnapshot.unreadable()
                sequence <= applied -> cached ?: next
                else -> {
                    cached = next
                    applied = sequence
                    next
                }
            }
        }
    }
}
