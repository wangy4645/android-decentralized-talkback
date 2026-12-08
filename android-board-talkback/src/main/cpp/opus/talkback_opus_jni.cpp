#include <jni.h>

#include <cstdint>

#include <opus.h>

namespace {

OpusDecoder* decoderFromHandle(jlong handle) {
    return reinterpret_cast<OpusDecoder*>(static_cast<uintptr_t>(handle));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_talkback_core_conference_runtime_NativeOpusJni_nativeCreate(
        JNIEnv* /*env*/,
        jclass /*clazz*/,
        jint sample_rate_hz,
        jint channels) {
    int error = OPUS_OK;
    OpusDecoder* decoder = opus_decoder_create(sample_rate_hz, channels, &error);
    if (error != OPUS_OK || decoder == nullptr) {
        if (decoder != nullptr) {
            opus_decoder_destroy(decoder);
        }
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(decoder));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_talkback_core_conference_runtime_NativeOpusJni_nativeDecode(
        JNIEnv* env,
        jclass /*clazz*/,
        jlong handle,
        jbyteArray packet,
        jshortArray pcm,
        jboolean /*fec*/) {
    OpusDecoder* decoder = decoderFromHandle(handle);
    if (decoder == nullptr || packet == nullptr || pcm == nullptr) {
        return -1;
    }
    const jsize packet_len = env->GetArrayLength(packet);
    const jsize pcm_len = env->GetArrayLength(pcm);
    // A null or empty packet is how libopus starts PLC. Keep the Java failure path instead.
    if (packet_len <= 0 || pcm_len <= 0) {
        return -1;
    }

    jbyte* packet_bytes = env->GetByteArrayElements(packet, nullptr);
    jshort* pcm_samples = env->GetShortArrayElements(pcm, nullptr);
    if (packet_bytes == nullptr || pcm_samples == nullptr) {
        if (packet_bytes != nullptr) {
            env->ReleaseByteArrayElements(packet, packet_bytes, JNI_ABORT);
        }
        if (pcm_samples != nullptr) {
            env->ReleaseShortArrayElements(pcm, pcm_samples, JNI_ABORT);
        }
        return -1;
    }

    const int decoded =
            opus_decode(
                    decoder,
                    reinterpret_cast<const unsigned char*>(packet_bytes),
                    packet_len,
                    pcm_samples,
                    pcm_len,
                    0);
    env->ReleaseByteArrayElements(packet, packet_bytes, JNI_ABORT);
    env->ReleaseShortArrayElements(pcm, pcm_samples, decoded > 0 ? 0 : JNI_ABORT);
    return decoded;
}

extern "C" JNIEXPORT void JNICALL
Java_com_talkback_core_conference_runtime_NativeOpusJni_nativeDestroy(
        JNIEnv* /*env*/,
        jclass /*clazz*/,
        jlong handle) {
    OpusDecoder* decoder = decoderFromHandle(handle);
    if (decoder != nullptr) {
        opus_decoder_destroy(decoder);
    }
}
