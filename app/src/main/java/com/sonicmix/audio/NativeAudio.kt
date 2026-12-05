package com.sonicmix.audio

import androidx.annotation.Keep
import java.nio.ByteBuffer

object NativeAudio {
    const val STREAM_STATE_STARTING = 3
    const val STREAM_STATE_STARTED = 4

    const val OUTPUT_RECOVERY_RECOVERING = 0
    const val OUTPUT_RECOVERY_AVAILABLE = 1
    const val OUTPUT_RECOVERY_UNAVAILABLE = 2

    @Volatile
    private var outputRecoveryListener: ((state: Int, consecutiveFailures: Int) -> Unit)? = null

    init { System.loadLibrary("sonicmix") }

    fun setOutputRecoveryListener(
        listener: ((state: Int, consecutiveFailures: Int) -> Unit)?
    ) {
        outputRecoveryListener = listener
    }

    /** Called from the native recovery thread; listeners must dispatch UI work to Main. */
    @JvmStatic
    @Keep
    fun onNativeOutputStateChanged(state: Int, consecutiveFailures: Int) {
        outputRecoveryListener?.invoke(state, consecutiveFailures)
    }

    external fun nativeStart(): Boolean
    external fun nativeStop()
    external fun nativeRestartOutput(): Boolean
    external fun nativeSetOutputDeviceId(deviceId: Int): Boolean
    external fun nativeSetGain(deck: Int, gain: Float)
    external fun nativeSetNormalizationGain(deck: Int, gain: Float)
    external fun nativeSetMasterGain(gain: Float)
    external fun nativeSetPaused(paused: Boolean)
    external fun nativeClearDeck(deck: Int)
    external fun nativeGetUnderrunFrames(deck: Int): Long
    external fun nativeGetUnderrunEvents(deck: Int): Long
    external fun nativeGetMasterGain(): Float
    external fun nativeIsPaused(): Boolean
    external fun nativeGetDeckStats(deck: Int): LongArray
    external fun nativeGetGain(deck: Int): Float
    external fun nativeGetStreamState(): Int
    external fun nativeGetXRunCount(): Int
    external fun nativeGetOutputFrames(): Long
    external fun nativeGetOutputLatencyFrames(): Long
    external fun nativeGetOutputSampleRate(): Int
    external fun nativeGetOutputDeviceId(): Int
    external fun nativeSetOutputRouteGain(gain: Float)
    external fun nativeSetBluetoothOutput(enabled: Boolean)
    /** Developer tuning: ceiling dBFS, knee width dB, attack ms, release ms. */
    external fun nativeSetLimiterParams(ceilingDb: Float, kneeDb: Float, attackMs: Float, releaseMs: Float)
    external fun nativeSetLimiterEnabled(enabled: Boolean)
    external fun nativeSetGlobalGainDb(db: Float)
    external fun nativeSetPrimeMs(ms: Float)
    /** Lowest limiter gain (linear, 1.0 = untouched) since the previous call. */
    external fun nativeTakeLimiterMinGain(): Float
    external fun nativeGetStreamInfo(): String
    /** rate 0 = default 48 kHz; format 0=float 1=int16 2=int24 3=int32. */
    external fun nativeSetOutputConfig(rate: Int, format: Int, exclusive: Boolean, reopen: Boolean): Boolean
    external fun nativeGetOutputFormat(): Int
    /** 0 default, 1 native, 2 system-converted, 3 fell back to default. */
    external fun nativeGetOutputConfigStatus(): Int

    /** Direct-buffer write from the decoder coroutine; never called by Oboe callback. */
    external fun nativePush(deck: Int, pcm: ByteBuffer, frames: Int): Boolean
}
