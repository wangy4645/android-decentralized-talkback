package org.webrtc;

import com.talkback.core.webrtc.PostApmPcmDispatcher;

/**
 * POST_SOFTWARE_APM_PRE_ENCODER PCM delivery (native APM_OUT tap).
 * Single bridge for M1 AAR builds; shadows empty stub in stream-webrtc-android if present at compile time.
 */
public final class TalkbackApmPcmProduction {
    private TalkbackApmPcmProduction() {}

    /** Observe-only JNI state: 0 unknown, 1 ok, 2 missing. */
    private static volatile int deliveryJniState = 0;

    public static void setDeliveryEnabled(boolean enabled) {
        try {
            nativeSetDeliveryEnabled(enabled);
            deliveryJniState = 1;
        } catch (UnsatisfiedLinkError ignored) {
            deliveryJniState = 2;
        }
    }

    public static String getDeliveryJniState() {
        switch (deliveryJniState) {
            case 1:
                return "ok";
            case 2:
                return "missing";
            default:
                return "unknown";
        }
    }

    @CalledByNative
    public static void onPcm16Frame(byte[] audioData, int sampleRateHz, int channels, int frames) {
        PostApmPcmDispatcher.onNativePcm16Frame(audioData, sampleRateHz, channels, frames);
    }

    private static native void nativeSetDeliveryEnabled(boolean enabled);
}