package app.tsukumo.live

/**
 * Optional second stage that scores the audio before an activation. A null
 * score means there was not enough audio for one full window, so the
 * activation is accepted. Scoring failures throw; callers decide to accept
 * and log them.
 */
interface WakeWordConfirmation : AutoCloseable {
    val cutoff: Float

    fun score(pcm: ByteArray): Float?

    fun accepts(score: Float): Boolean = score >= cutoff

    override fun close()
}
