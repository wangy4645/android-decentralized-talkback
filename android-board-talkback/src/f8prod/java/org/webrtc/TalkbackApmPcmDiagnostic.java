package org.webrtc;

/** Knife 2 JNI stub; native implementation lives in libjingle_peerconnection_so.so. */
public final class TalkbackApmPcmDiagnostic {
    private TalkbackApmPcmDiagnostic() {}

    /** Observe-only JNI state: 0 unknown, 1 ok, 2 missing. */
    private static volatile int jniState = 0;

    public static void setEnabled(boolean enabled) {
        try {
            nativeSetEnabled(enabled);
            jniState = 1;
        } catch (UnsatisfiedLinkError e) {
            jniState = 2;
            throw e;
        }
    }

    /** Observe-only: unknown | ok | missing */
    public static String getJniState() {
        switch (jniState) {
            case 1:
                return "ok";
            case 2:
                return "missing";
            default:
                return "unknown";
        }
    }

    private static native void nativeSetEnabled(boolean enabled);
}
