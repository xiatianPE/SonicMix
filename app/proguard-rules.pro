# AudioBridge.cpp exports JNI methods using the NativeAudio class and method names.
# Keep the native declarations and their owner class stable for JNI symbol lookup.
-keep class com.sonicmix.audio.NativeAudio {
    native <methods>;
}
