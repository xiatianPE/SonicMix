package com.sonicmix.audio

import java.nio.ByteBuffer

object NativeAudio {
    init { System.loadLibrary("sonicmix") }

    external fun nativeStart(): Boolean
    external fun nativeStop()
    external fun nativeRestartOutput(): Boolean
    external fun nativeSetOutputDeviceId(deviceId: Int): Boolean
    external fun nativeSetGain(deck: Int, gain: Float)
    external fun nativeSetNormalizationGain(deck: Int, gain: Float)
    external fun nativeSetMasterGain(gain: Float)
    external fun nativeSetUserPreGain(gain: Float)
    external fun nativeSetPaused(paused: Boolean)
    external fun nativeClearDeck(deck: Int)
    external fun nativeGetUnderrunFrames(deck: Int): Long
    external fun nativeGetUnderrunEvents(deck: Int): Long
    external fun nativeGetMasterGain(): Float
    external fun nativeIsPaused(): Boolean
    external fun nativeGetDeckStats(deck: Int): LongArray
    external fun nativeGetGain(deck: Int): Float
    external fun nativeGetStreamState(): Int
    external fun nativeGetOutputFrames(): Long
    external fun nativeGetOutputLatencyFrames(): Long
    external fun nativeGetOutputSampleRate(): Int

    /** Direct-buffer write from the decoder coroutine; never called by Oboe callback. */
    external fun nativePush(deck: Int, pcm: ByteBuffer, frames: Int): Boolean
}
