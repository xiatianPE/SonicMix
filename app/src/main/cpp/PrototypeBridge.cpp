#include <jni.h>
#include "PrototypeAudioEngine.h"
#include <cstdint>
static sonicmix::prototype::AudioEngine engine;
extern "C" JNIEXPORT jboolean JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_start(JNIEnv*,jobject){return engine.start()?JNI_TRUE:JNI_FALSE;}
extern "C" JNIEXPORT jboolean JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_startAudioTrack(JNIEnv*,jobject,jint rate){return engine.startAudioTrack(rate)?JNI_TRUE:JNI_FALSE;}
extern "C" JNIEXPORT void JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_stop(JNIEnv*,jobject){engine.stop();}
extern "C" JNIEXPORT jboolean JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_pull(JNIEnv* e,jobject,jobject buffer,jint frames){
 if(!buffer||frames<=0||frames>8192)return JNI_FALSE;
 auto* out=static_cast<float*>(e->GetDirectBufferAddress(buffer));const jlong cap=e->GetDirectBufferCapacity(buffer);
 if(!out||cap<static_cast<jlong>(frames)*2*sizeof(float))return JNI_FALSE;
 engine.render(out,frames);return JNI_TRUE;
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_push(JNIEnv* e,jobject,jint d,jobject b,jint n){
 if(!b||n<=0||n>2048||d<0||d>1)return JNI_FALSE;
 auto* p=static_cast<float*>(e->GetDirectBufferAddress(b));const jlong cap=e->GetDirectBufferCapacity(b);
 if(!p||cap<static_cast<jlong>(n)*2*sizeof(float))return JNI_FALSE;
 return engine.push(d,p,static_cast<uint32_t>(n))?JNI_TRUE:JNI_FALSE;
}
extern "C" JNIEXPORT void JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_clearDeck(JNIEnv*,jobject,jint d){engine.clearDeck(d);}
extern "C" JNIEXPORT void JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_setCrossfade(JNIEnv*,jobject,jfloat p,jboolean a){engine.setCrossfade(p,a==JNI_TRUE);}
extern "C" JNIEXPORT void JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_setActiveDeck(JNIEnv*,jobject,jint d){engine.setActiveDeck(d);}
extern "C" JNIEXPORT jint JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_sampleRate(JNIEnv*,jobject){return engine.sampleRate();}
extern "C" JNIEXPORT jfloatArray JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_metrics(JNIEnv* e,jobject){
 float v[6]{};engine.metrics(v);auto a=e->NewFloatArray(6);if(a)e->SetFloatArrayRegion(a,0,6,v);return a;
}
extern "C" JNIEXPORT jlongArray JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_counters(JNIEnv* e,jobject){
 int64_t v[4]{};engine.counters(v);auto a=e->NewLongArray(4);if(a)e->SetLongArrayRegion(a,0,4,reinterpret_cast<const jlong*>(v));return a;
}
extern "C" JNIEXPORT jint JNICALL Java_com_sonicmix_audio_NewAudioEngineNative_bufferedFrames(JNIEnv*,jobject,jint d){return static_cast<jint>(engine.bufferedFrames(d));}
