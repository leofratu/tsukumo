package app.tsukumo.live

import android.media.AudioTrack

/**
 * Load rules for the static acknowledgement track.
 *
 * [AudioTrack.MODE_STATIC] stays in [AudioTrack.STATE_NO_STATIC_DATA] until
 * the PCM is written. Treating that as a failed init rejects a track that
 * is ready to load. A write is legal in that state and in
 * [AudioTrack.STATE_INITIALIZED]. After the whole buffer is in, playback
 * needs [AudioTrack.STATE_INITIALIZED].
 */
internal object WakeAckTrackGate {
    fun canLoad(state: Int): Boolean =
        state == AudioTrack.STATE_NO_STATIC_DATA || state == AudioTrack.STATE_INITIALIZED

    fun canPlay(state: Int): Boolean = state == AudioTrack.STATE_INITIALIZED
}
