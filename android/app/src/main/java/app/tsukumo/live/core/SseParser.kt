package app.tsukumo.live.core

import java.io.IOException

data class SseEvent(val name: String, val data: String)

object LiveEvent {
    const val CAMERA_ON = "camera.on"
    const val CLOSE = "close"
    const val BUDGET_REVOKED = "budget.revoked"
    const val VOICE = "voice"
}

sealed class SseItem {
    data object Heartbeat : SseItem()
    data class Event(val event: SseEvent) : SseItem()
}

/**
 * Incremental SSE parser. Comment lines whose text is `heartbeat` are the
 * Core heartbeat. `id` and `retry` are ignored: this channel does not replay.
 */
class SseParser(
    private val maxLineChars: Int = MAX_LINE_CHARS,
) {
    private var name = "message"
    private val data = StringBuilder()
    private var dataStarted = false

    fun push(line: String): SseItem? {
        if (line.length > maxLineChars) throw IOException("sse line")
        val raw = line.removeSuffix("\r")
        if (raw.isEmpty()) {
            if (!dataStarted) {
                reset()
                return null
            }
            val event = SseEvent(name, data.toString())
            reset()
            return SseItem.Event(event)
        }
        if (raw.startsWith(":")) {
            val comment = raw.removePrefix(":").trim()
            return if (comment == "heartbeat") SseItem.Heartbeat else null
        }
        val colon = raw.indexOf(':')
        val field = if (colon < 0) raw else raw.substring(0, colon)
        var value = if (colon < 0) "" else raw.substring(colon + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "event" -> name = value
            "data" -> {
                if (dataStarted) data.append('\n')
                data.append(value)
                dataStarted = true
                if (data.length > maxLineChars) throw IOException("sse data")
            }
            "id", "retry" -> Unit
        }
        return null
    }

    private fun reset() {
        name = "message"
        data.setLength(0)
        dataStarted = false
    }

    companion object {
        const val MAX_LINE_CHARS = 8 * 1024
    }
}
