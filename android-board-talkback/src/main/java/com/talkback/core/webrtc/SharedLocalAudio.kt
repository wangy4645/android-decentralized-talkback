package com.talkback.core.webrtc

import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnectionFactory

/**
 * One local microphone capture source shared by all PeerConnections.
 * Each PC receives its own [AudioTrack] so enable/disable/release cannot
 * mute or dispose another session's sender.
 */
internal object SharedLocalAudio {
    private val lock = Any()
    private var audioSource: AudioSource? = null
    private val tracks = mutableListOf<AudioTrack>()
    private var attachedPcCount = 0
    private var nextTrackSeq = 0

    fun acquireLocalTrack(factory: PeerConnectionFactory): AudioTrack {
        synchronized(lock) {
            val source = audioSource ?: run {
                val constraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                }
                factory.createAudioSource(constraints).also { audioSource = it }
            }
            val trackId = "tb_mic_${nextTrackSeq++}"
            val track = factory.createAudioTrack(trackId, source)
            track.setEnabled(false)
            tracks.add(track)
            return track
        }
    }

    fun releaseLocalTrack(track: AudioTrack?) {
        if (track == null) return
        synchronized(lock) {
            runCatching { track.setEnabled(false) }
            runCatching { track.dispose() }
            tracks.removeAll { it === track }
            if (tracks.isEmpty()) {
                runCatching { audioSource?.dispose() }
                audioSource = null
            }
        }
    }

    fun notePeerAttached() {
        synchronized(lock) { attachedPcCount++ }
    }

    fun notePeerDetached() {
        synchronized(lock) {
            if (attachedPcCount > 0) attachedPcCount--
        }
    }

    fun attachedPcCount(): Int = synchronized(lock) { attachedPcCount }

    fun liveTrackCount(): Int = synchronized(lock) { tracks.size }

    fun release() {
        synchronized(lock) {
            attachedPcCount = 0
            tracks.forEach { track ->
                runCatching { track.setEnabled(false) }
                runCatching { track.dispose() }
            }
            tracks.clear()
            runCatching { audioSource?.dispose() }
            audioSource = null
        }
    }
}
