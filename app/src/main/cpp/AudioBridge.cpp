#include <jni.h>
#include "AudioEngine.h"

static sonicmix::AudioEngine gEngine;

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeStart(JNIEnv*, jobject) {
    return gEngine.start() ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeStop(JNIEnv*, jobject) {
    gEngine.stop();
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeRestartOutput(JNIEnv*, jobject) {
    return gEngine.restart() ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetOutputDeviceId(JNIEnv*, jobject, jint deviceId) {
    return gEngine.setOutputDeviceId(static_cast<int32_t>(deviceId)) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetGain(JNIEnv*, jobject, jint deck, jfloat gain) {
    gEngine.setGain(deck, gain);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetNormalizationGain(JNIEnv*, jobject, jint deck, jfloat gain) {
    gEngine.setNormalizationGain(deck, gain);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetMasterGain(JNIEnv*, jobject, jfloat gain) {
    gEngine.setMasterGain(gain);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetUserPreGain(JNIEnv*, jobject, jfloat gain) {
    gEngine.setUserPreGain(gain);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetPaused(JNIEnv*, jobject, jboolean paused) {
    gEngine.setPaused(paused == JNI_TRUE);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeClearDeck(JNIEnv*, jobject, jint deck) {
    gEngine.clearDeck(deck);
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetUnderrunFrames(JNIEnv*, jobject, jint deck) {
    return static_cast<jlong>(gEngine.underrunFrames(deck));
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetOutputFrames(JNIEnv*, jobject) {
    return static_cast<jlong>(gEngine.outputFrames());
}
extern "C" JNIEXPORT jlong JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetOutputLatencyFrames(JNIEnv*, jobject) {
    return static_cast<jlong>(gEngine.outputLatencyFrames());
}
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetOutputSampleRate(JNIEnv*, jobject) {
    return static_cast<jint>(gEngine.outputSampleRate());
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NativeAudio_nativePush(JNIEnv* env, jobject, jint deck,
                                               jobject pcmBuffer, jint frames) {
    if (deck < 0 || deck > 1 || frames <= 0 || frames > 2048 || !pcmBuffer)
        return JNI_FALSE;
    auto* data = static_cast<float*>(env->GetDirectBufferAddress(pcmBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(pcmBuffer);
    if (!data || capacity < static_cast<jlong>(frames) * 2 * sizeof(float))
        return JNI_FALSE;
    return gEngine.push(deck, data, static_cast<uint32_t>(frames)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetDeckStats(JNIEnv* env, jobject, jint deck) {
    const auto stats = gEngine.deckStats(deck);
    jlong values[3] = {
        static_cast<jlong>(stats[0]),
        static_cast<jlong>(stats[1]),
        static_cast<jlong>(stats[2])
    };
    jlongArray result = env->NewLongArray(3);
    if (result) env->SetLongArrayRegion(result, 0, 3, values);
    return result;
}
extern "C" JNIEXPORT jfloat JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetGain(JNIEnv*, jobject, jint deck) {
    return gEngine.gain(deck);
}
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetStreamState(JNIEnv*, jobject) {
    return static_cast<jint>(gEngine.streamState());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetUnderrunEvents(JNIEnv*, jobject, jint deck) {
    return static_cast<jlong>(gEngine.underrunEvents(deck));
}
extern "C" JNIEXPORT jfloat JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetMasterGain(JNIEnv*, jobject) {
    return gEngine.masterGain();
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeIsPaused(JNIEnv*, jobject) {
    return gEngine.isPaused() ? JNI_TRUE : JNI_FALSE;
}
