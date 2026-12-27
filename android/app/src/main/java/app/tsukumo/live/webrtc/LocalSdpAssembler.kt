package app.tsukumo.live.webrtc

import org.webrtc.IceCandidate
import org.webrtc.PeerConnection
import org.webrtc.SessionDescription
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Arma la oferta que se envía al stub o a Core.
 *
 * En la tablet, `iceGatheringState` pasa a COMPLETE y los candidatos host
 * llegan después por [PeerConnection.Observer.onIceCandidate], fuera de
 * `localDescription`. No hay trickle: la oferta sale completa, con
 * `a=end-of-candidates` y sin `a=ice-options:trickle` (RFC 8840).
 */
internal object LocalSdpAssembler {
    /** Tras COMPLETE, silencio sin candidatos nuevos antes de cerrar la oferta. */
    const val SETTLE_QUIET_MS = 100L

    fun awaitGatheredOffer(
        peerConnection: PeerConnection,
        offer: SessionDescription,
        gatheringComplete: CountDownLatch,
        timeoutMs: Long,
        candidates: () -> List<IceCandidate>,
        isCancelled: () -> Boolean = { false },
    ): String = awaitGatheredOffer(
        localDescription = { peerConnection.localDescription?.description },
        gatheringState = { peerConnection.iceGatheringState() },
        offerSdp = offer.description,
        gatheringComplete = gatheringComplete,
        timeoutMs = timeoutMs,
        candidates = candidates,
        isCancelled = isCancelled,
    )

    fun awaitGatheredOffer(
        localDescription: () -> String?,
        gatheringState: () -> PeerConnection.IceGatheringState,
        offerSdp: String,
        gatheringComplete: CountDownLatch,
        timeoutMs: Long,
        candidates: () -> List<IceCandidate>,
        isCancelled: () -> Boolean = { false },
        nanoTime: () -> Long = System::nanoTime,
        park: (Long) -> Unit = { waitMs ->
            if (gatheringComplete.count > 0L) {
                gatheringComplete.await(waitMs, TimeUnit.MILLISECONDS)
            } else {
                Thread.sleep(waitMs)
            }
        },
    ): String {
        val deadlineNs = nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        var lastKey: String? = null
        var quietSinceNs = 0L
        while (true) {
            if (isCancelled()) {
                return withCandidates(localDescription() ?: offerSdp, candidates())
            }
            val now = nanoTime()
            val current = candidates()
            val merged = withCandidates(localDescription() ?: offerSdp, current)
            val remainMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - now)
            if (remainMs <= 0L) return merged
            if (gatheringState() != PeerConnection.IceGatheringState.COMPLETE) {
                lastKey = null
                park(minOf(remainMs, 50L).coerceAtLeast(1L))
                continue
            }
            val key = current.joinToString("\n") { candidate ->
                "${candidate.sdpMLineIndex}|${candidate.sdp}|${candidate.usernameFragment}"
            }
            if (key != lastKey) {
                lastKey = key
                quietSinceNs = now
            }
            val quietMs = TimeUnit.NANOSECONDS.toMillis(now - quietSinceNs)
            if (quietMs >= SETTLE_QUIET_MS) return merged
            park(minOf(remainMs, SETTLE_QUIET_MS - quietMs, 50L).coerceAtLeast(1L))
        }
    }

    fun withCandidates(sdp: String, candidates: List<IceCandidate>): String {
        if (sdp.isEmpty()) return sdp
        val newline = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val lines = sdp.split(Regex("\r\n|\n|\r")).toMutableList()
        stripTrickle(lines)
        val mediaStarts = lines.indices.filter { lines[it].trim().startsWith("m=") }
        if (mediaStarts.isNotEmpty() && candidates.isNotEmpty()) {
            insertCandidates(lines, mediaStarts, candidates)
        }
        ensureEndOfCandidates(lines)
        val joined = lines.joinToString(newline)
        return if (joined.endsWith(newline)) joined else joined + newline
    }

    private fun insertCandidates(
        lines: MutableList<String>,
        mediaStarts: List<Int>,
        candidates: List<IceCandidate>,
    ) {
        val already = mediaStarts.indices.map { section ->
            sectionLines(lines, mediaStarts, section)
                .map { it.trim() }
                .filter { it.startsWith("a=candidate:") }
                .toMutableSet()
        }
        val pending = ArrayList<Pair<Int, String>>(candidates.size * 2)
        for (candidate in candidates) {
            val line = candidateLine(candidate) ?: continue
            if (!line.startsWith("a=candidate:")) continue
            val section = candidate.sdpMLineIndex
            if (section !in mediaStarts.indices) continue
            val ufrag = candidateUfrag(candidate)
            if (!ufragMatches(ufrag, sectionUfrag(lines, mediaStarts, section))) continue
            if (line in already[section]) continue
            pending.add(insertIndex(lines, mediaStarts, section) to line)
            already[section].add(line)
            if (section != 0 &&
                ufragMatches(ufrag, sectionUfrag(lines, mediaStarts, 0)) &&
                line !in already[0]
            ) {
                pending.add(insertIndex(lines, mediaStarts, 0) to line)
                already[0].add(line)
            }
        }
        val ordered = pending.withIndex().sortedWith(
            compareByDescending<IndexedValue<Pair<Int, String>>> { it.value.first }
                .thenByDescending { it.index },
        )
        for (item in ordered) {
            lines.add(item.value.first.coerceIn(0, lines.size), item.value.second)
        }
    }

    private fun stripTrickle(lines: MutableList<String>) {
        var index = 0
        while (index < lines.size) {
            val trimmed = lines[index].trim()
            if (!trimmed.startsWith("a=ice-options:")) {
                index++
                continue
            }
            val tokens = trimmed.removePrefix("a=ice-options:")
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() && !it.equals("trickle", ignoreCase = true) }
            if (tokens.isEmpty()) {
                lines.removeAt(index)
            } else {
                lines[index] = "a=ice-options:${tokens.joinToString(" ")}"
                index++
            }
        }
    }

    private fun ensureEndOfCandidates(lines: MutableList<String>) {
        val mediaStarts = lines.indices.filter { lines[it].trim().startsWith("m=") }
        if (mediaStarts.isEmpty()) {
            if (lines.none { it.trim() == "a=end-of-candidates" }) {
                lines.add(contentEnd(lines, 0, lines.size), "a=end-of-candidates")
            }
            return
        }
        for (section in mediaStarts.indices.reversed()) {
            val start = mediaStarts[section]
            val next = if (section + 1 < mediaStarts.size) mediaStarts[section + 1] else lines.size
            val end = contentEnd(lines, start, next)
            val exists = (start until end).any { lines[it].trim() == "a=end-of-candidates" }
            if (!exists) lines.add(end, "a=end-of-candidates")
        }
    }

    private fun contentEnd(lines: List<String>, start: Int, next: Int): Int {
        var end = next
        while (end > start && lines[end - 1].trim().isEmpty()) end--
        return end
    }

    private fun sectionLines(lines: List<String>, mediaStarts: List<Int>, section: Int): List<String> {
        val start = mediaStarts[section]
        val next = if (section + 1 < mediaStarts.size) mediaStarts[section + 1] else lines.size
        return lines.subList(start, contentEnd(lines, start, next))
    }

    private fun sectionUfrag(lines: List<String>, mediaStarts: List<Int>, section: Int): String? {
        val local = sectionLines(lines, mediaStarts, section)
            .map { it.trim() }
            .firstOrNull { it.startsWith("a=ice-ufrag:") }
            ?.removePrefix("a=ice-ufrag:")
        if (local != null) return local
        val sessionEnd = mediaStarts.firstOrNull() ?: lines.size
        return (0 until sessionEnd).asSequence()
            .map { lines[it].trim() }
            .firstOrNull { it.startsWith("a=ice-ufrag:") }
            ?.removePrefix("a=ice-ufrag:")
    }

    private fun ufragMatches(candidateUfrag: String?, sectionUfrag: String?): Boolean {
        if (candidateUfrag == null || sectionUfrag == null) return true
        return candidateUfrag == sectionUfrag
    }

    private fun candidateLine(candidate: IceCandidate): String? {
        val body = candidate.sdp.trim().removePrefix("a=").trim()
        if (body.isEmpty()) return null
        return if (body.startsWith("candidate:")) "a=$body" else "a=candidate:$body"
    }

    private fun candidateUfrag(candidate: IceCandidate): String? {
        val fromField = candidate.usernameFragment?.takeIf { it.isNotEmpty() }
        if (fromField != null) return fromField
        val parts = candidate.sdp.trim().split(Regex("\\s+"))
        val index = parts.indexOf("ufrag")
        return if (index >= 0 && index + 1 < parts.size) parts[index + 1] else null
    }

    private fun insertIndex(lines: List<String>, mediaStarts: List<Int>, section: Int): Int {
        val start = mediaStarts[section]
        val next = if (section + 1 < mediaStarts.size) mediaStarts[section + 1] else lines.size
        val end = contentEnd(lines, start, next)
        val endOfCandidates = (start until end).firstOrNull {
            lines[it].trim().startsWith("a=end-of-candidates")
        }
        return endOfCandidates ?: end
    }
}
