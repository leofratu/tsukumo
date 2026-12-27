package app.tsukumo.live.webrtc

/**
 * Coordina la compuerta de audio de la prueba con las políticas de la sesión.
 *
 * Toda la decisión se toma bajo [lock] y los callbacks se aplican fuera de él,
 * en orden, con un solo drenador. Así un callback que termina en el hilo de
 * señalización de WebRTC (`onPlayoutChanged` → `setEnabled`) no puede quedar
 * esperando un candado que ese mismo hilo necesita para `onMessage`.
 *
 * Una respuesta en duda o muda empieza sin registrarse en la política de
 * silencio. Cuando la compuerta queda abierta de forma definitiva, aquí se
 * registra la respuesta en curso una sola vez, para que [ConversationIdlePolicy]
 * sepa que Tsukumo está hablando. Los ids nulos o vacíos usan una clave interna
 * y siempre se cierran con su `output.audio.stop`.
 */
internal class TrialAudioCoordinator(
    private val gate: TrialAudioGate,
    private val onIdleStart: (String) -> Unit,
    private val onIdleStop: (String) -> Unit = {},
    private val onDiscard: (String) -> Unit = {},
    private val onAddressedAudio: () -> Unit = {},
    private val onPlayoutChanged: () -> Unit = {},
) {
    private val lock = Any()
    private val pending = ArrayDeque<() -> Unit>()
    private var draining = false
    private var sequence = 0
    private var currentKey: String? = null
    private var addressedNotified = false
    private val registered = LinkedHashSet<String>()
    private val nullKeys = ArrayDeque<String>()

    fun onAudioStart(streamId: String?) = decide {
        val key = keyFor(streamId)
        currentKey = key
        if (streamId.isNullOrBlank()) nullKeys.addLast(key)
        if (gate.onAudioStart(streamId) == TrialAudioGate.AudioStart.OPEN) {
            // Un start nuevo con el mismo id renueva la marca de 120 s.
            notifyStart(key)
        }
        notifyAddressed()
        notifyPlayout()
    }

    fun onAudioStop(streamId: String?) = decide {
        val provided = streamId?.trim()?.takeIf { it.isNotEmpty() }
        val current = currentKey
        // Un stop con un id conocido que no es el de la respuesta en curso es
        // tardío: no puede terminar la respuesta nueva. Un id desconocido sí
        // cierra una respuesta que empezó sin id.
        val closesCurrent = provided == null ||
            current == null ||
            provided == current ||
            provided !in registered
        if (closesCurrent) gate.onAudioStop(streamId)
        // Primero se registra/avisa el cierre definitivo de esta respuesta;
        // después se suelta la clave para el stop de la política.
        notifyAddressed()
        val key = stopKey(streamId)
        if (key != null) {
            if (registered.remove(key)) enqueue { onIdleStop(key) }
            if (currentKey == key) currentKey = null
        }
        notifyPlayout()
    }

    fun onUserTranscript(transcriptId: String?, text: String) = decide {
        gate.onUserTranscriptDelta(transcriptId, text)
        discardMutedResponse()
        notifyAddressed()
        notifyPlayout()
    }

    fun onUserTranscriptClose(transcriptId: String?) = decide {
        gate.onUserTranscriptClose(transcriptId)
        discardMutedResponse()
        notifyAddressed()
        notifyPlayout()
    }

    fun onRealFunction() = decide {
        gate.onRealFunction()
        notifyAddressed()
        notifyPlayout()
    }

    fun onDoubtDeadline(): Boolean {
        val opened: Boolean
        synchronized(lock) {
            opened = gate.onDoubtDeadline()
            if (opened) {
                // Suena de forma provisional: la política de silencio debe
                // saberlo, pero la prueba no se da por superada todavía.
                currentKey?.let { notifyStart(it) }
            }
            notifyAddressed()
            notifyPlayout()
        }
        drain()
        return opened
    }

    fun onNotAddressed() = decide {
        gate.onNotAddressed()
        discardMutedResponse()
        notifyAddressed()
        notifyPlayout()
    }

    /**
     * Una respuesta que quedó muda no deja su marca de 120 s en la política de
     * silencio: se descarta en cuanto la compuerta lo reporta, venga del
     * `no_es_para_mi` o de un transcript ajeno.
     */
    private fun discardMutedResponse() {
        if (!gate.isResponseMuted()) return
        currentKey?.let { key ->
            if (registered.remove(key)) enqueue { onDiscard(key) }
        }
    }

    private fun notifyAddressed() {
        if (addressedNotified || !gate.passed()) return
        addressedNotified = true
        enqueue { onAddressedAudio() }
        currentKey?.takeIf { it !in registered }?.let { notifyStart(it) }
    }

    private fun notifyStart(key: String) {
        registered.add(key)
        // Se avisa siempre: un mismo id repetido sin stop también renueva.
        enqueue { onIdleStart(key) }
    }

    private fun notifyPlayout() {
        enqueue { onPlayoutChanged() }
    }

    private fun keyFor(streamId: String?): String {
        val provided = streamId?.trim()?.takeIf { it.isNotEmpty() }
        return provided ?: "audio#${++sequence}"
    }

    private fun stopKey(streamId: String?): String? {
        val provided = streamId?.trim()?.takeIf { it.isNotEmpty() }
        if (provided != null) {
            if (provided in registered) return provided
            // El stop de una respuesta muda que ya terminó suelta su clave
            // aunque nunca se haya registrado, antes de mirar los inicios sin id.
            if (currentKey == provided) {
                currentKey = null
                return null
            }
            // Un stop con id no registrado cierra la respuesta que empezó sin id
            // solo si esa respuesta es la actual.
            if (currentKey != null && currentKey == nullKeys.firstOrNull()) {
                return nullKeys.removeFirstOrNull()
            }
            return null
        }
        return nullKeys.removeFirstOrNull() ?: currentKey
    }

    private fun enqueue(action: () -> Unit) {
        pending.addLast(action)
    }

    /**
     * Toma el candado, decide y luego aplica las acciones fuera de él. Un solo
     * hilo drena; si otro llega mientras se aplica, encola y vuelve.
     */
    private inline fun <T> decide(block: () -> T): T {
        val result: T
        synchronized(lock) {
            result = block()
        }
        drain()
        return result
    }

    private fun drain() {
        synchronized(lock) {
            if (draining) return
            draining = true
        }
        // Una acción que lanza no puede dejar sin ejecutar las siguientes:
        // se ejecutan todas, en orden, y al final se relanza la primera falla.
        var failure: Throwable? = null
        while (true) {
            val action = synchronized(lock) {
                if (pending.isEmpty()) {
                    draining = false
                    null
                } else {
                    pending.removeFirst()
                }
            } ?: break
            try {
                action()
            } catch (error: Throwable) {
                if (failure == null) failure = error
            }
        }
        failure?.let { throw it }
    }
}
