package app.tsukumo.live.webrtc

/**
 * Comprobaciones sobre el SDP de la oferta generada por WebRTC antes de
 * enviarla al stub o a Core.
 */
object SdpOfferValidator {
    data class OfferInspection(
        val hasAudio: Boolean,
        val audioSendRecv: Boolean,
        val hasVideo: Boolean,
        val videoSendOnly: Boolean,
        val hasDataChannel: Boolean,
        val usableCandidateCount: Int,
    ) {
        val hasUsableIceCandidate: Boolean get() = usableCandidateCount > 0

        fun meetsRequirements(includeVideo: Boolean): Boolean =
            requirementGaps(includeVideo).isEmpty()

        /** Lo que falta para una oferta de sesion: audio sendrecv, canal de datos, ICE y video sendonly si aplica. */
        fun requirementGaps(includeVideo: Boolean): List<String> {
            val gaps = ArrayList<String>(4)
            if (!audioSendRecv) gaps += "m=audio sendrecv"
            if (!hasDataChannel) gaps += "canal de datos"
            if (includeVideo && !(hasVideo && videoSendOnly)) gaps += "m=video sendonly"
            if (!hasUsableIceCandidate) gaps += "candidato ICE"
            return gaps
        }
    }

    fun inspect(sdp: String): OfferInspection {
        val lines = sdp.lineSequence().map { it.trim() }.toList()
        var currentMedia: String? = null
        var hasAudio = false
        var audioSendRecv = false
        var hasVideo = false
        var videoSendOnly = false
        var hasDataChannel = false
        var usableCandidates = 0

        for (line in lines) {
            when {
                line.startsWith("m=") -> {
                    currentMedia = line.substring(2).substringBefore(' ').lowercase()
                    when (currentMedia) {
                        "audio" -> hasAudio = true
                        "video" -> hasVideo = true
                        "application" -> {
                            if (line.contains("webrtc-datachannel", ignoreCase = true)) {
                                hasDataChannel = true
                            }
                        }
                    }
                }
                line == "a=sendrecv" && currentMedia == "audio" -> audioSendRecv = true
                line == "a=sendonly" && currentMedia == "audio" -> audioSendRecv = false
                line == "a=recvonly" && currentMedia == "audio" -> audioSendRecv = false
                line == "a=inactive" && currentMedia == "audio" -> audioSendRecv = false
                line == "a=sendonly" && currentMedia == "video" -> videoSendOnly = true
                line == "a=sendrecv" && currentMedia == "video" -> videoSendOnly = false
                line == "a=recvonly" && currentMedia == "video" -> videoSendOnly = false
                line == "a=inactive" && currentMedia == "video" -> videoSendOnly = false
                line.startsWith("a=candidate:") -> {
                    if (isUsableCandidateLine(line)) {
                        usableCandidates++
                    }
                }
            }
        }
        return OfferInspection(
            hasAudio = hasAudio,
            audioSendRecv = audioSendRecv,
            hasVideo = hasVideo,
            videoSendOnly = videoSendOnly,
            hasDataChannel = hasDataChannel,
            usableCandidateCount = usableCandidates,
        )
    }

    fun hasUsableIceCandidate(sdp: String): Boolean = inspect(sdp).hasUsableIceCandidate

    /**
     * Un candidato ICE valido tiene al menos 8 campos RFC 5245:
     * `a=candidate:<foundation> <component> <transport> <priority> <ip> <port> typ <type> ...`
     * Se descartan direcciones vacias, `0.0.0.0` / `::`, puerto 0, loopback
     * y link-local. Esas no sirven como unico candidato hacia un servidor en la LAN.
     */
    private fun isUsableCandidateLine(line: String): Boolean {
        val payload = line.removePrefix("a=candidate:").trim()
        val parts = payload.split(Regex("\\s+"))
        if (parts.size < 8) return false
        val ip = parts[4]
        val port = parts[5].toIntOrNull() ?: return false
        if (port <= 0) return false
        if (ip.isEmpty() || ip == "0.0.0.0" || ip == "::") return false
        if (isMalformedIpLiteral(ip)) return false
        if (isLoopbackOrLinkLocal(ip)) return false
        return parts[6].equals("typ", ignoreCase = true) && parts[7].isNotEmpty()
    }

    private fun isMalformedIpLiteral(address: String): Boolean {
        val bare = address.substringBefore('%')
        if (bare.contains(':')) return !isValidIpv6(bare)
        val dotted = bare.split('.')
        if (dotted.size > 1 && dotted.any { it.isNotEmpty() } &&
            dotted.all { part -> part.isEmpty() || part.all { it in '0'..'9' } }
        ) {
            return !isValidIpv4(dotted)
        }
        return false
    }

    private fun isValidIpv4(dotted: List<String>): Boolean =
        dotted.size == 4 && dotted.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && part.toInt() <= 255
        }

    private fun isValidIpv6(value: String): Boolean {
        if (value.isEmpty()) return false
        val compression = value.indexOf("::")
        if (compression >= 0 && value.indexOf("::", compression + 1) >= 0) return false
        val compressed = compression >= 0
        val headRaw = if (compressed) value.substring(0, compression) else value
        val tailRaw = if (compressed) value.substring(compression + 2) else ""
        val head = if (headRaw.isEmpty()) emptyList() else headRaw.split(':')
        val tail = if (tailRaw.isEmpty()) emptyList() else tailRaw.split(':')
        val groups = head + tail
        if (groups.any { it.isEmpty() }) return false
        var count = 0
        for ((index, group) in groups.withIndex()) {
            if (index == groups.lastIndex && group.contains('.')) {
                if (!isValidIpv4(group.split('.'))) return false
                count += 2
            } else {
                if (group.length !in 1..4) return false
                if (group.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return false
                count++
            }
        }
        return if (compressed) count < 8 else count == 8
    }

    /** Loopback y link-local no alcanzan a un servidor en la LAN si son el único candidato. */
    private fun isLoopbackOrLinkLocal(ip: String): Boolean {
        val bare = ip.substringBefore('%').lowercase()
        if (bare == "::1" || bare == "0:0:0:0:0:0:0:1") return true
        val dotted = bare.split('.')
        if (dotted.size == 4) {
            val first = dotted[0].toIntOrNull() ?: return false
            val second = dotted[1].toIntOrNull() ?: return false
            return first == 127 || (first == 169 && second == 254)
        }
        val head = bare.substringBefore(':')
        if (head.length != 4) return false
        val value = head.toIntOrNull(16) ?: return false
        return value in 0xfe80..0xfebf
    }
}
