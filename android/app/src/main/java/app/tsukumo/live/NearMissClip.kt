package app.tsukumo.live

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.Locale

/**
 * Clips de casi activaciones, solo para depuración y reentrenamiento. Un
 * episodio es el tramo en que el puntaje se mantiene a partir de [FLOOR]; si
 * su máximo se queda por debajo del umbral y no hubo activación, se guardan
 * los últimos cuatro segundos al terminar. El WAV y la carpeta van aparte de
 * los clips de activación.
 */
object NearMissClip {
    const val FLOOR = 0.50f
    const val MIN_INTERVAL_MS = 10_000L
    /** La pausa del detector tras activar: WakeWordDecision usa 2 s de audio. */
    const val ACTIVATION_PAUSE_MS = 2_000L
    const val MAX_FILES = 200
    const val MAX_BYTES = 26L * 1024 * 1024
    const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000
    /** Si el escritor arranca más tarde que esto, el clip se descarta. */
    const val MAX_WRITE_DELAY_MS = 500L
    const val DIR = "near-misses"
    const val PREFIX = "near-"
    const val REJECT_PREFIX = "reject-"

    /** Cuatro segundos: mismo PCM que los clips de activación, sin post-roll. */
    val plan: DetectionClip.Plan = DetectionClip.plan(preSeconds = 4, postSeconds = 0)

    fun shouldSave(peak: Float): Boolean = peak >= FLOOR

    fun withinInterval(lastSavedAtMillis: Long?, nowMillis: Long): Boolean =
        lastSavedAtMillis == null || nowMillis - lastSavedAtMillis >= MIN_INTERVAL_MS

    fun isTooLate(submittedAtMillis: Long, startedAtMillis: Long): Boolean =
        startedAtMillis - submittedAtMillis > MAX_WRITE_DELAY_MS

    fun fileName(epochMillis: Long, score: Float): String =
        "$PREFIX$epochMillis-${scoreText(score)}.wav"

    fun rejectedFileName(epochMillis: Long, detectorScore: Float, confirmScore: Float): String =
        "$REJECT_PREFIX$epochMillis-${scoreText(detectorScore)}-${scoreText(confirmScore)}.wav"

    private fun scoreText(score: Float): String = String.format(Locale.US, "%.3f", score)

    /** Nunca se guarda un clip mientras una conversación tiene el micrófono. */
    fun conversationBlocks(
        detectorSuppressedForLive: Boolean,
        liveSessionActive: Boolean,
        deliveryActive: Boolean,
    ): Boolean = detectorSuppressedForLive || liveSessionActive || deliveryActive

    fun retentionDeletions(
        files: List<FileRetention.StoredFile>,
        nowMillis: Long,
    ): List<FileRetention.StoredFile> = FileRetention.plan(
        files = files,
        maxCount = MAX_FILES,
        maxBytes = MAX_BYTES,
        maxAgeMillis = MAX_AGE_MS,
        nowMillis = nowMillis,
    )
}

/**
 * Puntaje de un episodio. [observe] devuelve el máximo cuando el puntaje cae
 * por debajo de [floor]; una activación cierra el episodio sin resultado y
 * deja el detector sordo hasta que el puntaje vuelva a bajar de [floor]: si no,
 * los puntajes altos de la pausa posterior abren un «casi» falso.
 */
class NearMissEpisode(private val floor: Float = NearMissClip.FLOOR) {
    private var active = false
    private var peak = 0f
    private var waitingForQuiet = false
    private var activatedAtElapsed: Long? = null

    fun observe(score: Float, activated: Boolean = false, nowElapsed: Long = 0L): Float? {
        if (activated) {
            reset()
            waitingForQuiet = true
            activatedAtElapsed = nowElapsed
            return null
        }
        if (waitingForQuiet) {
            // No basta con que el puntaje baje: la pausa de 2 s del detector
            // todavía puede devolver puntajes de la activación real. Hay que
            // esperar a que termine además de ver el puntaje bajo el piso.
            val pauseEnded = activatedAtElapsed?.let {
                nowElapsed - it >= NearMissClip.ACTIVATION_PAUSE_MS
            } ?: true
            if (score < floor && pauseEnded) {
                waitingForQuiet = false
                activatedAtElapsed = null
            }
            return null
        }
        if (score >= floor) {
            active = true
            if (score > peak) peak = score
            return null
        }
        return end()
    }

    /** Cierra el episodio en curso, por ejemplo al terminar la escucha. */
    fun end(): Float? {
        if (!active) return null
        val ended = peak
        reset()
        return ended
    }

    fun reset() {
        active = false
        peak = 0f
        waitingForQuiet = false
        activatedAtElapsed = null
    }
}

/**
 * Decide cuándo un episodio puede convertirse en clip: nunca durante una
 * conversación, y tampoco hasta que cuatro segundos completos de audio nuevo
 * hayan sobrescrito el anillo que conservó lo dicho durante un intento
 * fallido. El reloj es `elapsedRealtime`, inyectable para probarlo.
 */
class NearMissTracker(
    private val quietAfterSessionMs: Long = SILENCE_AFTER_SESSION_MS,
    floor: Float = NearMissClip.FLOOR,
) {
    private val episode = NearMissEpisode(floor)
    private var sessionOpen = false
    private var closedAtElapsed: Long? = null

    fun onSessionOpened() {
        sessionOpen = true
        closedAtElapsed = null
        episode.reset()
    }

    fun onSessionClosed(nowElapsed: Long) {
        sessionOpen = false
        closedAtElapsed = nowElapsed
    }

    fun resetEpisode() = episode.reset()

    fun allowsClip(nowElapsed: Long): Boolean {
        if (sessionOpen) return false
        val closedAt = closedAtElapsed ?: return true
        return nowElapsed - closedAt >= quietAfterSessionMs
    }

    fun observe(score: Float, activated: Boolean, nowElapsed: Long): Float? {
        if (!allowsClip(nowElapsed)) return null
        return episode.observe(score, activated, nowElapsed)
    }

    fun end(nowElapsed: Long): Float? {
        if (!allowsClip(nowElapsed)) {
            episode.reset()
            return null
        }
        return episode.end()
    }

    companion object {
        const val SILENCE_AFTER_SESSION_MS = 4_000L
    }
}

/**
 * Un clip cada [intervalMs], medido con un reloj monótono. La marca solo
 * avanza cuando el clip se acepta, así que un rechazo no alarga la espera.
 */
class NearMissThrottle(
    private val clock: () -> Long,
    private val intervalMs: Long = NearMissClip.MIN_INTERVAL_MS,
) {
    private var lastAccepted: Long? = null

    fun tryAccept(): Boolean {
        val now = clock()
        if (!NearMissClip.withinInterval(lastAccepted, now)) return false
        lastAccepted = now
        return true
    }
}

/**
 * Escritura y retención de los clips. El hilo de audio solo copia el PCM y
 * entrega el trabajo; todo error de disco se traga aquí para que la escucha
 * siga igual. [open] se inyecta para probar un disco lleno en la JVM.
 */
class NearMissStore(
    private val dir: File,
    private val open: (File) -> OutputStream = { FileOutputStream(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** @return el archivo escrito, o null si el disco falló o el directorio no existe. */
    fun write(pcm: ByteArray, epochMillis: Long, score: Float): File? =
        writeNamed(pcm, NearMissClip.fileName(epochMillis, score))

    /** Activación rechazada por la confirmación, aparte de los casi aciertos. */
    fun writeRejected(
        pcm: ByteArray,
        epochMillis: Long,
        detectorScore: Float,
        confirmScore: Float,
    ): File? = writeNamed(
        pcm,
        NearMissClip.rejectedFileName(epochMillis, detectorScore, confirmScore),
    )

    private fun writeNamed(pcm: ByteArray, name: String): File? {
        if (pcm.isEmpty()) return null
        val file = File(dir, name)
        val tmp = File(dir, "$name.tmp")
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) return null
            open(tmp).use { out -> WavWriter.write(out, pcm) }
            if (!tmp.renameTo(file)) throw IOException("could not rename ${tmp.name}")
            prune(clock())
            file
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            null
        }
    }

    /** Borra los sobrantes por antigüedad, cantidad o tamaño. Nunca lanza. */
    fun prune(nowMillis: Long) {
        try {
            dir.listFiles { candidate ->
                candidate.isFile && isClipName(candidate.name) &&
                    candidate.name.endsWith(".wav.tmp")
            }?.forEach { runCatching { it.delete() } }
            val clips = dir.listFiles { candidate ->
                candidate.isFile && isClipName(candidate.name) &&
                    candidate.name.endsWith(".wav")
            } ?: return
            val stored = clips.mapNotNull { file ->
                val rest = when {
                    file.name.startsWith(NearMissClip.PREFIX) ->
                        file.name.removePrefix(NearMissClip.PREFIX)
                    file.name.startsWith(NearMissClip.REJECT_PREFIX) ->
                        file.name.removePrefix(NearMissClip.REJECT_PREFIX)
                    else -> return@mapNotNull null
                }
                val epoch = rest.substringBefore('-').toLongOrNull() ?: return@mapNotNull null
                FileRetention.StoredFile(file.name, file.length(), epoch)
            }
            for (old in NearMissClip.retentionDeletions(stored, nowMillis)) {
                runCatching { File(dir, old.name).delete() }
            }
        } catch (_: Exception) {
            // La retención no puede interrumpir la escucha.
        }
    }

    private fun isClipName(name: String): Boolean =
        name.startsWith(NearMissClip.PREFIX) || name.startsWith(NearMissClip.REJECT_PREFIX)
}
