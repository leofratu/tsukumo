package app.tsukumo.live

/**
 * Una poda cada [intervalMs] mientras el servicio viva, sin depender de que se
 * graben clips nuevos ni del interruptor de clips. El trabajo real corre en
 * [prune], que el servicio manda al hilo de archivos.
 */
class DailyPrune(
    private val postDelayed: (Long, Runnable) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val prune: () -> Unit,
    private val intervalMs: Long = DAY_MS,
) {
    private val task = object : Runnable {
        override fun run() {
            prune()
            postDelayed(intervalMs, this)
        }
    }

    fun start() {
        postDelayed(0L, task)
    }

    fun stop() {
        remove(task)
    }

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
