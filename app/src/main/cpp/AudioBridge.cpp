#include <jni.h>
#include "AudioEngine.h"

static sonicmix::AudioEngine gEngine;

namespace {
JavaVM* gJavaVm = nullptr;
jclass gNativeAudioClass = nullptr;
jmethodID gRecoveryStateMethod = nullptr;

// Invoked only by AudioEngine's recovery thread, never by Oboe's data callback.
void dispatchOutputRecoveryState(int32_t state, int32_t consecutiveFailures) {
    JavaVM* vm = gJavaVm;
    jclass callbackClass = gNativeAudioClass;
    jmethodID callbackMethod = gRecoveryStateMethod;
    if (!vm || !callbackClass || !callbackMethod) return;

    JNIEnv* env = nullptr;
    bool attachedHere = false;
    const jint getEnvResult = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (getEnvResult == JNI_EDETACHED) {
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attachedHere = true;
    } else if (getEnvResult != JNI_OK) {
        return;
    }

    env->CallStaticVoidMethod(callbackClass, callbackMethod,
                              static_cast<jint>(state),
                              static_cast<jint>(consecutiveFailures));
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attachedHere) vm->DetachCurrentThread();
}
} // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }

    jclass localClass = env->FindClass("com/sonicmix/audio/NativeAudio");
    if (!localClass) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return JNI_ERR;
    }
    gNativeAudioClass = static_cast<jclass>(env->NewGlobalRef(localClass));
    env->DeleteLocalRef(localClass);
    if (!gNativeAudioClass) return JNI_ERR;

    gRecoveryStateMethod = env->GetStaticMethodID(
        gNativeAudioClass, "onNativeOutputStateChanged", "(II)V");
    if (!gRecoveryStateMethod) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteGlobalRef(gNativeAudioClass);
        gNativeAudioClass = nullptr;
        return JNI_ERR;
    }

    gJavaVm = vm;
    gEngine.setRecoveryStateCallback(&dispatchOutputRecoveryState);
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* vm, void*) {
    gEngine.setRecoveryStateCallback(nullptr);
    JNIEnv* env = nullptr;
    if (gNativeAudioClass &&
        vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
        env->DeleteGlobalRef(gNativeAudioClass);
    }
    gNativeAudioClass = nullptr;
    gRecoveryStateMethod = nullptr;
    gJavaVm = nullptr;
}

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
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetOutputDeviceId(JNIEnv*, jobject) {
    return static_cast<jint>(gEngine.outputDeviceId());
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetOutputRouteGain(JNIEnv*, jobject, jfloat gain) {
    gEngine.setOutputRouteGain(gain);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetLimiterParams(JNIEnv*, jobject, jfloat ceilingDb, jfloat kneeDb, jfloat attackMs, jfloat releaseMs) {
    gEngine.setLimiterParams(ceilingDb, kneeDb, attackMs, releaseMs);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetLimiterEnabled(JNIEnv*, jobject, jboolean enabled) {
    gEngine.setLimiterEnabled(enabled == JNI_TRUE);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetGlobalGainDb(JNIEnv*, jobject, jfloat db) {
    gEngine.setGlobalGainDb(db);
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetPrimeMs(JNIEnv*, jobject, jfloat ms) {
    gEngine.setPrimeMs(ms);
}
extern "C" JNIEXPORT jfloat JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeTakeLimiterMinGain(JNIEnv*, jobject) {
    return gEngine.takeLimiterMinGainForUi();
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetBluetoothOutput(JNIEnv*, jobject, jboolean enabled) {
    gEngine.setBluetoothOutput(enabled == JNI_TRUE);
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
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetXRunCount(JNIEnv*, jobject) {
    return static_cast<jint>(gEngine.xRunCount());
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

extern "C" JNIEXPORT jstring JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetStreamInfo(JNIEnv* env, jobject) {
    return env->NewStringUTF(gEngine.describeStream().c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeSetOutputConfig(JNIEnv*, jobject, jint rate, jint format, jboolean exclusive, jboolean reopen) {
    return gEngine.setOutputConfig(static_cast<int32_t>(rate), static_cast<int32_t>(format),
                                   exclusive == JNI_TRUE, reopen == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetOutputFormat(JNIEnv*, jobject) {
    return static_cast<jint>(gEngine.outputFormat());
}
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NativeAudio_nativeGetOutputConfigStatus(JNIEnv*, jobject) {
    return static_cast<jint>(gEngine.configStatus());
}
