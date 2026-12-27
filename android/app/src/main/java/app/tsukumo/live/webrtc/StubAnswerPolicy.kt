package app.tsukumo.live.webrtc

/**
 * Solo para el stub de desarrollo. Un answer de Core (tarea 2.2) puede usar
 * IPs publicas y no debe pasar por aqui.
 *
 * El stub no tiene autenticacion: si el answer manda el audio a un candidato o
 * a una direccion `c=` fuera de loopback/RFC1918, se rechaza antes de aplicar
 * el SDP. `0.0.0.0` y `::` son placeholders y no cuentan como destino.
 */
internal object StubAnswerPolicy {
    fun rejectPublicMediaAddresses(sdp: String) {
        val rejected = ArrayList<String>(4)
        for (line in sdp.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
            val address = when {
                line.startsWith("c=") -> connectionAddress(line)
                line.startsWith("a=candidate:") -> candidateAddress(line)
                else -> null
            } ?: continue
            if (isUnspecified(address)) continue
            if (!StubUrlPolicy.isLoopbackOrRfc1918(address)) {
                if (rejected.size < 4) rejected += address
            }
        }
        if (rejected.isNotEmpty()) {
            throw IllegalArgumentException(
                "answer del stub apunta fuera de loopback/RFC1918: ${rejected.joinToString()}",
            )
        }
    }

    private fun connectionAddress(line: String): String? {
        val parts = line.removePrefix("c=").trim().split(Regex("\\s+"))
        if (parts.size < 3) return null
        return parts[2].substringBefore('/').trim()
    }

    private fun candidateAddress(line: String): String? {
        val parts = line.removePrefix("a=candidate:").trim().split(Regex("\\s+"))
        if (parts.size < 5) return null
        return parts[4]
    }

    private fun isUnspecified(address: String): Boolean {
        val normalized = address.trim().lowercase()
        return normalized == "0.0.0.0" || normalized == "::" || normalized == "0:0:0:0:0:0:0:0"
    }
}
