#include <jni.h>
#include "PrototypeAudioEngine.h"
#include <cstdint>
#include <algorithm>
static sonicmix::prototype::AudioEngine engine;

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_start(JNIEnv*,jobject,jint rate,jint deviceId) {
 return engine.start(rate,deviceId) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_startAAudio(JNIEnv*,jobject,jint rate,jint deviceId) {
 return engine.startAAudio(rate,deviceId) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_startAudioTrack(JNIEnv*,jobject,jint rate) {
 return engine.startAudioTrack(rate) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_stop(JNIEnv*,jobject) { engine.stop(); }

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_pull(JNIEnv* env,jobject,jobject buffer,jint frames) {
 if(!buffer||frames<=0||frames>8192)return JNI_FALSE;
 auto* out=static_cast<float*>(env->GetDirectBufferAddress(buffer));
 const jlong capacity=env->GetDirectBufferCapacity(buffer);
 if(!out||capacity<static_cast<jlong>(frames)*2*sizeof(float))return JNI_FALSE;
 engine.render(out,frames);return JNI_TRUE;
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_push(JNIEnv* env,jobject,jint deck,jobject buffer,jint frames) {
 if(!buffer||frames<=0||frames>2048||deck<0||deck>1)return JNI_FALSE;
 auto* pcm=static_cast<float*>(env->GetDirectBufferAddress(buffer));
 const jlong capacity=env->GetDirectBufferCapacity(buffer);
 if(!pcm||capacity<static_cast<jlong>(frames)*2*sizeof(float))return JNI_FALSE;
 return engine.push(deck,pcm,static_cast<uint32_t>(frames))?JNI_TRUE:JNI_FALSE;
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_clearDeck(JNIEnv*,jobject,jint deck){engine.clearDeck(deck);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setCrossfade(JNIEnv*,jobject,jfloat p,jboolean active){engine.setCrossfade(p,active==JNI_TRUE);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setCrossfadeGains(JNIEnv*,jobject,jfloat p,jfloat gainA,jfloat gainB,jboolean active){engine.setCrossfadeGains(p,gainA,gainB,active==JNI_TRUE);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setTransition(JNIEnv*,jobject,jlong startFrame,jlong durationFrames,jint outgoingDeck,jboolean bassSwap,jlong bassSwapCenterFrames,jlong bassSwapHalfWidthFrames){
 engine.setTransition(static_cast<uint64_t>(std::max<jlong>(0,startFrame)),static_cast<uint64_t>(std::max<jlong>(1,durationFrames)),outgoingDeck,bassSwap==JNI_TRUE,
  static_cast<uint64_t>(std::max<jlong>(0,bassSwapCenterFrames)),static_cast<uint64_t>(std::max<jlong>(0,bassSwapHalfWidthFrames)));
}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setVocalBlend(JNIEnv*,jobject,jboolean enabled){engine.setVocalBlend(enabled==JNI_TRUE);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_markEnd(JNIEnv*,jobject,jint deck){engine.markEnd(deck);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_armChain(JNIEnv*,jobject,jint deck){engine.armChain(deck);}
extern "C" JNIEXPORT jlong JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_takeChainFrame(JNIEnv*,jobject){return engine.takeChainFrame();}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setActiveDeck(JNIEnv*,jobject,jint deck){engine.setActiveDeck(deck);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setDeckGain(JNIEnv*,jobject,jint deck,jfloat gain){engine.setDeckGain(deck,gain);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setDeckEq(JNIEnv*,jobject,jint deck,jfloat lowDb,jfloat midDb,jfloat highDb){engine.setDeckEq(deck,lowDb,midDb,highDb);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setNormalizationGain(JNIEnv*,jobject,jint deck,jfloat gain){engine.setNormalizationGain(deck,gain);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setMasterGain(JNIEnv*,jobject,jfloat gain){engine.setMasterGain(gain);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setRouteGain(JNIEnv*,jobject,jfloat gain){engine.setRouteGain(gain);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setGlobalGain(JNIEnv*,jobject,jfloat gain){engine.setGlobalGain(gain);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setLimiterParams(JNIEnv*,jobject,jfloat ceiling,jfloat knee,jfloat attack,jfloat release){engine.setLimiterParams(ceiling,knee,attack,release);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setLimiterEnabled(JNIEnv*,jobject,jboolean enabled){engine.setLimiterEnabled(enabled==JNI_TRUE);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setVirtualBass(JNIEnv*,jobject,jboolean enabled,jfloat amount,jfloat cutoffHz,jfloat lowCutHz){engine.setVirtualBass(enabled==JNI_TRUE,amount,cutoffHz,lowCutHz);}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setPaused(JNIEnv*,jobject,jboolean paused){engine.setPaused(paused==JNI_TRUE);}
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_sampleRate(JNIEnv*,jobject){return engine.sampleRate();}
extern "C" JNIEXPORT jlong JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_outputFrames(JNIEnv*,jobject){return static_cast<jlong>(engine.outputFrames());}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_hasOutputError(JNIEnv*,jobject){return engine.hasOutputError()?JNI_TRUE:JNI_FALSE;}
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_latencyFrames(JNIEnv*,jobject){return engine.latencyFrames();}
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_outputDeviceId(JNIEnv*,jobject){return engine.outputDeviceId();}
extern "C" JNIEXPORT void JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_setBluetoothOutput(JNIEnv*,jobject,jboolean enabled){engine.setBluetoothOutput(enabled==JNI_TRUE);}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_isStarted(JNIEnv*,jobject){return engine.isStarted()?JNI_TRUE:JNI_FALSE;}
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_metrics(JNIEnv* env,jobject) {
 float values[6]{};engine.metrics(values);auto result=env->NewFloatArray(6);
 if(result)env->SetFloatArrayRegion(result,0,6,values);return result;
}
extern "C" JNIEXPORT jlongArray JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_counters(JNIEnv* env,jobject) {
 int64_t values[4]{};engine.counters(values);auto result=env->NewLongArray(4);
 if(result)env->SetLongArrayRegion(result,0,4,reinterpret_cast<const jlong*>(values));return result;
}
extern "C" JNIEXPORT jint JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_bufferedFrames(JNIEnv*,jobject,jint deck){
 return static_cast<jint>(engine.bufferedFrames(deck));
}
extern "C" JNIEXPORT jfloat JNICALL
Java_com_sonicmix_audio_NewAudioEngineNative_takeLimiterMinGain(JNIEnv*,jobject){
 return engine.takeLimiterMinGainForUi();
}