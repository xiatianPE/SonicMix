# PrototypeBridge.cpp exports name-based JNI symbols for NewAudioEngineNative.
# Keep the exact owner class and native method names stable under R8.
-keep class com.sonicmix.audio.NewAudioEngineNative {
    native <methods>;
}

-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
