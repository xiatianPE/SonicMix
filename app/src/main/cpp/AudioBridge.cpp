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
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetGain(
    JNIEnv*, jobject, jint deck, jfloat gain) {
    gEngine.setGain(deck, gain);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetPaused(
    JNIEnv*, jobject, jboolean paused) {
    gEngine.setPaused(paused == JNI_TRUE);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeClearDeck(
    JNIEnv*, jobject, jint deck) {
    gEngine.clearDeck(deck);
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NativeAudio_nativePush(
    JNIEnv* env, jobject, jint deck, jfloatArray pcm, jint frames) {
    if (deck < 0 || deck > 1 || frames <= 0 || frames > 16384 ||
        env->GetArrayLength(pcm) < frames * 2) return JNI_FALSE;
    jfloat* data = env->GetFloatArrayElements(pcm, nullptr);
    if (!data) return JNI_FALSE;
    const bool ok = gEngine.push(deck, data, static_cast<uint32_t>(frames));
    env->ReleaseFloatArrayElements(pcm, data, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}
