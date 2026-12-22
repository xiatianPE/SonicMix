# PrototypeBridge.cpp exports name-based JNI symbols for NewAudioEngineNative.
# Keep the exact owner class and native method names stable under R8.
-keep class com.sonicmix.audio.NewAudioEngineNative {
    native <methods>;
}

-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# 崩溃日志里保留可读的类名和行号
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
