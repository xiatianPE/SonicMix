package com.sonicmix.audio

object NativeAudio {
    init { System.loadLibrary("sonicmix") }

    external fun nativeStart(): Boolean
    external fun nativeStop()
    external fun nativeSetGain(deck: Int, gain: Float)
    external fun nativeSetPaused(paused: Boolean)
    external fun nativeClearDeck(deck: Int)
    external fun nativePush(deck: Int, pcm: FloatArray, frames: Int): Boolean
}
