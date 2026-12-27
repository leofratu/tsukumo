package app.tsukumo.live.webrtc

import app.tsukumo.live.BuildConfig
import app.tsukumo.live.webrtc.idioma.IDIOMA_VOZ_ES
import app.tsukumo.live.webrtc.idioma.IdiomaVoz
import java.text.Normalizer

/**
 * Cómo quedó el transcript del usuario acumulado en una sesión de prueba.
 *
 * - [LLAMA]: empieza llamando a Tsukumo o trae en cualquier parte un saludo de
 *   llamado seguido del nombre («…, oye Jarvis, prende la luz»).
 * - [AJENO]: ya hay al menos [FOREIGN_WORDS] palabras completas después de los
 *   saludos iniciales y no llama a Tsukumo.
 * - [INDECISO]: el resto, o sin transcript.
 */
internal enum class TranscriptVerdict { LLAMA, AJENO, INDECISO }

/**
 * Estado de la pista remota durante la prueba de la palabra clave.
 *
 * Empieza cerrada (muda). Se abre de inmediato y queda abierta toda la sesión
 * si el transcript llamó a Tsukumo o si llega una función real. Un
 * `output.audio.start` indeciso deja [DOUBT_MUTE_MS] de duda: si en ese plazo
 * llega `no_es_para_mi` o el transcript pasa a ajeno, la respuesta queda muda;
 * si el plazo vence, se abre de forma provisional y solo queda definitiva si
 * la respuesta terminó habiendo sonado. Un `no_es_para_mi` anterior al audio
 * silencia la siguiente respuesta; solo un `transcript_id` nuevo borra ese
 * silencio. El reloj se inyecta para probarla sin esperar.
 */
internal class TrialAudioGate(
    private val clockMs: () -> Long,
    private val muteMs: Long = DOUBT_MUTE_MS,
    private val activeCapMs: Long = ACTIVE_RESPONSE_CAP_MS,
    private val idioma: IdiomaVoz = IDIOMA_VOZ_ES,
) {
    internal enum class AudioStart { OPEN, DOUBT, MUTED }

    private val lock = Any()
    private val transcripts = LinkedHashMap<String, String>()
    private var lastTranscriptId: String? = null
    private var verdict = TranscriptVerdict.INDECISO
    private var foreignContext = false
    private var latched = false
    private var provisional = false
    private var doubtDeadlineMs: Long? = null
    private var activeStreamId: String? = null
    private var responseActive = false
    private var activeStartMs = 0L
    private var activeAudible = false
    private var activeMuted = false
    private var mutedResponse = false
    private var pendingMuteNext = false
    private var pendingMuteTranscriptId: String? = null
    private var anyAudible = false
    private var discarded = 0
    private var byCall = 0
    private var byDoubt = 0

    fun isOpen(): Boolean = synchronized(lock) { latched || provisional }

    /** La apertura ya es definitiva y no la revierte nada. */
    fun passed(): Boolean = synchronized(lock) { latched }

    /** Alguna respuesta llegó a sonar (la compuerta estaba abierta con audio). */
    fun sounded(): Boolean = synchronized(lock) { anyAudible }

    /**
     * Acumula deltas por `transcript_id`. [complete] cierra la última palabra
     * del texto (llegó el `stop` o se cierra la sesión): sin él, la última
     * palabra de un delta puede venir cortada y no cuenta todavía.
     */
    fun onUserTranscriptDelta(transcriptId: String?, text: String, complete: Boolean = false) {
        if (text.isEmpty() && !complete) return
        synchronized(lock) {
            if (latched) return
            val provided = transcriptId?.trim().orEmpty()
            // Un transcript sin id se acumula en una clave interna: cuenta para
            // la clasificación, pero nunca es un id nuevo que borre el silencio.
            val key = provided.ifEmpty { NULL_TRANSCRIPT_KEY }
            val next = (transcripts[key] ?: "") + text
            transcripts[key] = next
            while (transcripts.size > MAX_TRANSCRIPTS) {
                transcripts.remove(transcripts.keys.first())
            }
            lastTranscriptId = key
            if (pendingMuteNext && provided.isNotEmpty() && key != pendingMuteTranscriptId) {
                pendingMuteNext = false
                pendingMuteTranscriptId = null
            }
            val wordComplete = complete || next.isEmpty() || !next.last().isLetterOrDigit()
            verdict = classifyTranscript(next, wordComplete, idioma)
            applyVerdictLocked()
        }
    }

    /** Cierra la última palabra del transcript sin esperar otro delta. */
    fun onUserTranscriptClose(transcriptId: String?) {
        onUserTranscriptDelta(transcriptId, "", complete = true)
    }

    fun onAudioStart(streamId: String?): AudioStart = synchronized(lock) {
        val now = clockMs()
        resolveLocked(now)
        finishActiveLocked()
        val key = streamId?.trim()?.takeIf { it.isNotEmpty() }
        activeStreamId = key
        responseActive = true
        activeStartMs = now
        activeAudible = false
        activeMuted = false
        mutedResponse = false
        if (latched) {
            markAudibleLocked()
            return@synchronized AudioStart.OPEN
        }
        if (provisional) {
            markAudibleLocked()
            return@synchronized AudioStart.OPEN
        }
        if (pendingMuteNext || verdict == TranscriptVerdict.AJENO || foreignContext) {
            pendingMuteNext = false
            pendingMuteTranscriptId = null
            muteActiveLocked()
            return@synchronized AudioStart.MUTED
        }
        doubtDeadlineMs = now + muteMs
        AudioStart.DOUBT
    }

    fun onAudioStop(streamId: String?) {
        synchronized(lock) {
            val now = clockMs()
            resolveLocked(now)
            if (!responseActive) return
            val key = streamId?.trim()?.takeIf { it.isNotEmpty() }
            // Un start sin id puede cerrarse con un stop que trae un id no
            // registrado; un stop de otro stream no toca la respuesta actual.
            val matches = key == null || activeStreamId == null || key == activeStreamId
            if (matches) finishActiveLocked()
        }
    }

    /** Una función real (RELAY o despedida) abre y deja abierta la sesión. */
    fun onRealFunction() {
        synchronized(lock) {
            val now = clockMs()
            resolveLocked(now)
            if (latched) return
            latched = true
            provisional = false
            clearDoubtLocked()
            pendingMuteNext = false
            pendingMuteTranscriptId = null
            if (responseActive) {
                // Abre a mitad de una respuesta muda: suena desde ahora.
                activeMuted = false
                mutedResponse = false
                markAudibleLocked()
            }
        }
    }

    fun onNotAddressed() {
        synchronized(lock) {
            val now = clockMs()
            resolveLocked(now)
            if (latched) return
            if (responseActive) {
                provisional = false
                clearDoubtLocked()
                muteActiveLocked()
                return
            }
            provisional = false
            clearDoubtLocked()
            pendingMuteNext = true
            pendingMuteTranscriptId = lastTranscriptId
        }
    }

    /**
     * Vence el plazo de duda. Devuelve true cuando la compuerta se abrió de
     * forma provisional: el llamador debe reaplicar el playout.
     */
    fun onDoubtDeadline(nowMs: Long = clockMs()): Boolean = synchronized(lock) {
        resolveLocked(nowMs)
    }

    fun discardedResponses(): Int = synchronized(lock) { discarded }

    fun openedByCall(): Int = synchronized(lock) { byCall }

    fun openedByDoubt(): Int = synchronized(lock) { byDoubt }

    /** Instante en que vence la duda en curso, o null si no hay duda. */
    fun doubtDeadlineMs(): Long? = synchronized(lock) { doubtDeadlineMs }

    /** Respuesta de audio en curso, o null si ya terminó. */
    fun activeStreamId(): String? = synchronized(lock) { activeStreamId }

    /**
     * Hay una respuesta audible en curso o una duda por vencer. Una respuesta
     * muda o más corta que la duda no frena los cierres; un start sin stop deja
     * de frenar pasado [ACTIVE_RESPONSE_CAP_MS].
     */
    fun hasActiveResponse(): Boolean = synchronized(lock) {
        // Una duda pendiente dura a lo más [DOUBT_MUTE_MS] y todavía puede
        // tratarse de una respuesta dirigida: no se cierra mientras corre.
        if (doubtDeadlineMs != null) return true
        if (!responseActive) return false
        if (clockMs() - activeStartMs >= activeCapMs) return false
        activeAudible || provisional
    }

    /** La respuesta en curso quedó muda por `no_es_para_mi`. */
    fun isResponseMuted(): Boolean = synchronized(lock) { mutedResponse }

    private fun applyVerdictLocked() {
        when (verdict) {
            TranscriptVerdict.LLAMA -> openByCallLocked()
            TranscriptVerdict.AJENO -> {
                if (!latched) {
                    foreignContext = true
                    if (responseActive) {
                        provisional = false
                        clearDoubtLocked()
                        muteActiveLocked()
                    } else {
                        provisional = false
                        clearDoubtLocked()
                    }
                }
            }
            TranscriptVerdict.INDECISO -> Unit
        }
    }

    private fun openByCallLocked() {
        if (latched) return
        latched = true
        provisional = false
        clearDoubtLocked()
        pendingMuteNext = false
        pendingMuteTranscriptId = null
        if (responseActive) {
            activeMuted = false
            mutedResponse = false
            markAudibleLocked()
        }
        byCall += 1
    }

    private fun resolveLocked(nowMs: Long): Boolean {
        val deadline = doubtDeadlineMs ?: return false
        if (nowMs < deadline) return false
        doubtDeadlineMs = null
        if (latched || !responseActive) return false
        provisional = true
        markAudibleLocked()
        byDoubt += 1
        return true
    }

    private fun finishActiveLocked() {
        if (!responseActive) return
        if (provisional && activeAudible && !activeMuted) {
            latched = true
        }
        provisional = false
        clearDoubtLocked()
        responseActive = false
        activeStreamId = null
        activeMuted = false
        mutedResponse = false
    }

    private fun muteActiveLocked() {
        if (!responseActive) return
        if (activeMuted) return
        activeMuted = true
        activeAudible = false
        mutedResponse = true
        discarded += 1
    }

    private fun markAudibleLocked() {
        activeAudible = true
        anyAudible = true
    }

    private fun clearDoubtLocked() {
        doubtDeadlineMs = null
    }

    companion object {
        const val DOUBT_MUTE_MS = 700L
        const val ACTIVE_RESPONSE_CAP_MS = 120_000L
        /** Clave de los transcripts sin `transcript_id`, igual que en el banco. */
        const val NULL_TRANSCRIPT_KEY = "__sin_id__"
        private const val MAX_TRANSCRIPTS = 16
    }
}

private val WAKE_NAME = palabraActivacion(BuildConfig.WAKE_WORD)
internal const val FOREIGN_WORDS = 3

internal fun palabraActivacion(frase: String): String {
    val palabras = normalizeWords(frase)
    require(palabras.isNotEmpty()) {
        "la frase de activación «$frase» no trae una palabra utilizable"
    }
    return palabras.last()
}

/**
 * Clasifica el texto acumulado. [lastWordComplete] indica si la última palabra
 * cerró; si no, no se cuenta todavía.
 */
internal fun classifyTranscript(
    text: String,
    lastWordComplete: Boolean = true,
    idioma: IdiomaVoz = IDIOMA_VOZ_ES,
    wakeName: String = WAKE_NAME,
): TranscriptVerdict {
    if (isCallingTsukumo(text, idioma, wakeName) || containsCallName(text, idioma, wakeName)) return TranscriptVerdict.LLAMA
    val tokens = normalizeWords(text)
    var complete = tokens.size
    if (!lastWordComplete && complete > 0) complete -= 1
    var index = 0
    while (index < complete && tokens[index] in idioma.palabrasLlamado) index++
    return if (complete - index >= FOREIGN_WORDS) {
        TranscriptVerdict.AJENO
    } else {
        TranscriptVerdict.INDECISO
    }
}

/**
 * True si el texto acumulado empieza llamando a Tsukumo: hasta dos palabras
 * iniciales de [IdiomaVoz.palabrasLlamado] y luego `jarvis` o algo a distancia de edición 1.
 * «Le pregunté a Tsukumo» y «jardín» no califican.
 */
internal fun isCallingTsukumo(
    text: String,
    idioma: IdiomaVoz = IDIOMA_VOZ_ES,
    wakeName: String = WAKE_NAME,
): Boolean {
    val tokens = normalizeWords(text)
    if (tokens.isEmpty()) return false
    var index = 0
    while (index < 2 && index < tokens.size && tokens[index] in idioma.palabrasLlamado) index++
    if (index >= tokens.size) return false
    val candidate = tokens[index]
    return candidate == wakeName || editDistanceAtMostOne(candidate, wakeName)
}

/**
 * True si en cualquier parte hay un saludo de llamado seguido del nombre
 * («…, oye Jarvis, …»). «Le pregunté a Tsukumo» no califica: el saludo tiene
 * que ir justo antes del nombre.
 */
internal fun containsCallName(
    text: String,
    idioma: IdiomaVoz = IDIOMA_VOZ_ES,
    wakeName: String = WAKE_NAME,
): Boolean {
    val tokens = normalizeWords(text)
    for (index in 0 until tokens.size - 1) {
        if (tokens[index] in idioma.palabrasLlamado) {
            val candidate = tokens[index + 1]
            if (candidate == wakeName || editDistanceAtMostOne(candidate, wakeName)) return true
        }
    }
    return false
}

internal fun normalizeWords(text: String): List<String> {
    val decomposed = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
    val withoutMarks = buildString {
        for (char in decomposed) {
            if (char.code < 0x300 || char.code > 0x36f) append(char)
        }
    }
    return withoutMarks
        .split(Regex("[^a-z0-9]+"))
        .filter { it.isNotEmpty() }
}

private fun editDistanceAtMostOne(left: String, right: String): Boolean {
    if (left == right) return true
    val lengthGap = left.length - right.length
    if (lengthGap > 1 || lengthGap < -1) return false
    var i = 0
    var j = 0
    var edits = 0
    while (i < left.length && j < right.length) {
        if (left[i] == right[j]) {
            i++
            j++
            continue
        }
        edits++
        if (edits > 1) return false
        when {
            left.length > right.length -> i++
            left.length < right.length -> j++
            else -> {
                i++
                j++
            }
        }
    }
    if (i < left.length || j < right.length) edits++
    return edits <= 1
}
