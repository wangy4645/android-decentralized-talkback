package com.talkback.core.webrtc

/**
 * Desk-test stand-in for [SharedLocalAudio]: one capture source, independent tracks.
 */
internal object StubSharedLocalAudio {
    class Track(
        val id: String,
    ) {
        @Volatile
        var enabled: Boolean = false
            private set

        @Volatile
        var disposed: Boolean = false
            private set

        fun setEnabled(value: Boolean) {
            if (disposed) return
            enabled = value
        }

        fun dispose() {
            enabled = false
            disposed = true
        }
    }

    private val lock = Any()
    private val tracks = mutableListOf<Track>()
    private var nextTrackSeq = 0

    fun acquire(): Track {
        synchronized(lock) {
            val track = Track("tb_mic_${nextTrackSeq++}")
            tracks.add(track)
            return track
        }
    }

    fun release(track: Track?) {
        if (track == null) return
        synchronized(lock) {
            track.dispose()
            tracks.removeAll { it === track }
        }
    }

    fun liveTracks(): List<Track> = synchronized(lock) { tracks.toList() }

    fun resetForTest() {
        synchronized(lock) {
            tracks.forEach { it.dispose() }
            tracks.clear()
            nextTrackSeq = 0
        }
    }
}
