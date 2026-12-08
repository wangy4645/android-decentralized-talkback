package com.talkback.core.conference.runtime

/**
 * JNI entry for libopus decode. Loaded only when a meeting asks for the native backend.
 */
internal object NativeOpusJni {
    @Volatile
    private var loaded: Boolean = false

    fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("talkback_opus_jni")
                loaded = true
            }
        }
    }

    external fun nativeCreate(sampleRateHz: Int, channels: Int): Long

    /**
     * @return decoded sample count, or a negative value on empty/corrupt/error.
     * FEC is ignored and always passed to libopus as disabled.
     */
    external fun nativeDecode(
        handle: Long,
        packet: ByteArray,
        pcm: ShortArray,
        fec: Boolean,
    ): Int

    external fun nativeDestroy(handle: Long)
}
