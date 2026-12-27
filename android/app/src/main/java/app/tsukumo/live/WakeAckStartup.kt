package app.tsukumo.live

/**
 * Opening the wake acknowledgement. The tone is optional: if it cannot be
 * built, listening still starts and simply stays silent. [abortsListening]
 * is the signal the service follows, and it stays false.
 */
internal sealed class WakeAckOpen<out T> {
    abstract val abortsListening: Boolean

    data class Ready<T>(val player: T) : WakeAckOpen<T>() {
        override val abortsListening: Boolean = false
    }

    data class Missing(val error: RuntimeException) : WakeAckOpen<Nothing>() {
        override val abortsListening: Boolean = false
    }

    /**
     * The player when it was built, or null after [onMissing]. A missing
     * tone does not throw, so the caller keeps the microphone session.
     */
    fun playerOrNull(onMissing: (RuntimeException) -> Unit): T? = when (this) {
        is Ready -> player
        is Missing -> {
            if (abortsListening) throw error
            onMissing(error)
            null
        }
    }
}

internal fun <T> openWakeAck(create: () -> T): WakeAckOpen<T> = try {
    WakeAckOpen.Ready(create())
} catch (e: RuntimeException) {
    WakeAckOpen.Missing(e)
}
