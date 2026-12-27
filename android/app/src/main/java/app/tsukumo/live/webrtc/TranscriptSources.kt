package app.tsukumo.live.webrtc

/**
 * Los eventos de transcripción de Gemini solo traen `source` en el `start`;
 * después `delta` y `stop` llegan con `transcript_id` y sin `source`. Aquí se
 * recuerda `transcript_id -> source` para que las políticas no ignoren los
 * deltas, con un tope de ids para no crecer sin fin.
 */
internal class TranscriptSources(private val maxIds: Int = DEFAULT_MAX_IDS) {
    private val lock = Any()
    private val sources = LinkedHashMap<String, String>()

    /** Devuelve la fuente efectiva del evento, o null si no se conoce. */
    fun observe(transcriptId: String?, source: String?): String? {
        val id = transcriptId?.trim().orEmpty()
        val direct = source?.trim()?.ifEmpty { null }
        synchronized(lock) {
            if (id.isNotEmpty() && direct != null) {
                sources.remove(id)
                sources[id] = direct
                while (sources.size > maxIds) {
                    sources.remove(sources.keys.first())
                }
                return direct
            }
            if (id.isNotEmpty()) {
                return sources[id] ?: direct
            }
            return direct
        }
    }

    companion object {
        const val DEFAULT_MAX_IDS = 64
    }
}
