package org.webrtc;

/**
 * Multicast playout PCM → shared WebRTC {@code AudioProcessing} reverse stream (APM seam ⑥).
 * Native lives in libjingle_peerconnection_so.so (talkback WebRTC AAR).
 */
public final class TalkbackApmReverseFeed {
    private TalkbackApmReverseFeed() {}

    /** Observe-only JNI state: 0 unknown, 1 ok, 2 missing (no audio behavior change). */
    private static volatile int setEnabledJniState = 0;
    private static volatile int injectJniState = 0;

    public static void setEnabled(boolean enabled) {
        try {
            nativeSetEnabled(enabled);
            setEnabledJniState = 1;
        } catch (UnsatisfiedLinkError ignored) {
            // Production AAR without reverse JNI: no-op; capture AEC unchanged.
            setEnabledJniState = 2;
        }
    }

    /**
     * @return true when native accepted the buffer (false if disabled, no APM, or JNI absent).
     */
    public static boolean injectPcm16(short[] pcm, int sampleRateHz, int channels) {
        try {
            boolean accepted = nativeInjectPcm16(pcm, sampleRateHz, channels);
            injectJniState = 1;
            return accepted;
        } catch (UnsatisfiedLinkError ignored) {
            injectJniState = 2;
            return false;
        }
    }

    /** Observe-only: unknown | ok | missing */
    public static String getSetEnabledJniState() {
        return jniStateName(setEnabledJniState);
    }

    /** Observe-only: unknown | ok | missing */
    public static String getInjectJniState() {
        return jniStateName(injectJniState);
    }

    private static String jniStateName(int state) {
        switch (state) {
            case 1:
                return "ok";
            case 2:
                return "missing";
            default:
                return "unknown";
        }
    }

    private static native void nativeSetEnabled(boolean enabled);

    private static native boolean nativeInjectPcm16(short[] pcm, int sampleRateHz, int channels);
}
