package com.sonicmix.audio

import com.sonicmix.AppLog
import com.sonicmix.playback.PcmDeckOutput
import java.nio.ByteBuffer
import kotlin.math.ln

object NewAudioEngineNative {
    init { System.loadLibrary("sonicmix") }
    external fun start(sampleRate: Int, deviceId: Int): Boolean
    external fun startAAudio(sampleRate: Int, deviceId: Int): Boolean
    external fun startAudioTrack(sampleRate: Int): Boolean
    external fun stop()
    external fun pull(pcm: ByteBuffer, frames: Int): Boolean
    external fun push(deck: Int, pcm: ByteBuffer, frames: Int): Boolean
    external fun clearDeck(deck: Int)
    external fun setCrossfade(progress: Float, active: Boolean)
    external fun setCrossfadeGains(progress: Float, gainA: Float, gainB: Float, active: Boolean)
    external fun setTransition(
        startOutputFrame: Long, durationFrames: Long, outgoingDeck: Int, bassSwap: Boolean,
        bassSwapCenterFrames: Long, bassSwapHalfWidthFrames: Long
    )
    external fun setActiveDeck(deck: Int)
    external fun markEnd(deck: Int)
    external fun setVocalBlend(enabled: Boolean)
    external fun armChain(deck: Int)
    external fun takeChainFrame(): Long
    external fun setDeckGain(deck: Int, gain: Float)
    external fun setDeckEq(deck: Int, lowDb: Float, midDb: Float, highDb: Float)
    external fun setNormalizationGain(deck: Int, gain: Float)
    external fun setMasterGain(gain: Float)
    external fun setRouteGain(gain: Float)
    external fun setGlobalGain(gain: Float)
    external fun setLimiterParams(ceilingDb: Float, kneeDb: Float, attackMs: Float, releaseMs: Float)
    external fun setLimiterEnabled(enabled: Boolean)
    external fun setVirtualBass(enabled: Boolean, amount: Float, cutoffHz: Float, lowCutHz: Float)
    external fun setPaused(paused: Boolean)
    external fun sampleRate(): Int
    external fun outputFrames(): Long
    external fun hasOutputError(): Boolean
    external fun latencyFrames(): Int
    external fun outputDeviceId(): Int
    external fun setBluetoothOutput(enabled: Boolean)
    external fun isStarted(): Boolean
    external fun metrics(): FloatArray
    external fun counters(): LongArray
    external fun takeLimiterMinGain(): Float
    external fun bufferedFrames(deck: Int): Int
}

class NewAudioEngine : PcmDeckOutput {
    override val isPrototypeOutput: Boolean get() = true
    override val sampleRate: Int get() = NewAudioEngineNative.sampleRate()

    fun start(sampleRate: Int = 48_000, deviceId: Int = -1): Boolean {
        val ok = NewAudioEngineNative.start(sampleRate, deviceId)
        AppLog.i("NewAudioEngine", "start=$ok backend=Oboe rate=${this.sampleRate}Hz PCM_FLOAT")
        return ok
    }

    fun startAAudio(sampleRate: Int = 48_000, deviceId: Int = -1): Boolean {
        val ok = NewAudioEngineNative.startAAudio(sampleRate, deviceId)
        AppLog.i("NewAudioEngine", "start=$ok backend=AAudio rate=${this.sampleRate}Hz PCM_FLOAT")
        return ok
    }

    fun startAudioTrack(sampleRate: Int = 48_000, context: android.content.Context, deviceId: Int = -1): AudioTrackOutput? {
        val output = try {
            AudioTrackOutput(sampleRate, context, deviceId)
        } catch (error: Exception) {
            AppLog.w("NewAudioEngine", "AudioTrack initialization failed: ${error.message}")
            return null
        }
        val actualRate = output.actualSampleRate
        if (!NewAudioEngineNative.startAudioTrack(actualRate)) {
            output.close()
            return null
        }
        if (!output.start()) {
            output.close()
            NewAudioEngineNative.stop()
            return null
        }
        AppLog.i("NewAudioEngine", "started backend=AudioTrack rate=${actualRate}Hz PCM_FLOAT")
        return output
    }

    fun stop() = NewAudioEngineNative.stop()
    override fun push(deck: Int, pcm: ByteBuffer, frames: Int) =
        NewAudioEngineNative.push(deck, pcm, frames)
    override fun clearDeck(deck: Int) = NewAudioEngineNative.clearDeck(deck)
    override fun markEnd(deck: Int) = NewAudioEngineNative.markEnd(deck)
    fun setVocalBlend(enabled: Boolean) = NewAudioEngineNative.setVocalBlend(enabled)
    fun armChain(deck: Int) = NewAudioEngineNative.armChain(deck)
    fun takeChainFrame(): Long = NewAudioEngineNative.takeChainFrame()
    fun setCrossfade(progress: Float, active: Boolean) =
        NewAudioEngineNative.setCrossfade(progress.coerceIn(0f, 1f), active)
    fun setCrossfadeGains(progress: Float, gainA: Float, gainB: Float, active: Boolean) =
        NewAudioEngineNative.setCrossfadeGains(progress.coerceIn(0f, 1f), gainA, gainB, active)
    fun setTransition(
        startOutputFrame: Long, durationFrames: Long, outgoingDeck: Int, bassSwap: Boolean,
        bassSwapCenterFrames: Long = 0L, bassSwapHalfWidthFrames: Long = 0L
    ) = NewAudioEngineNative.setTransition(
        startOutputFrame, durationFrames, outgoingDeck, bassSwap,
        bassSwapCenterFrames.coerceAtLeast(0L), bassSwapHalfWidthFrames.coerceAtLeast(0L)
    )
    fun setActiveDeck(deck: Int) = NewAudioEngineNative.setActiveDeck(deck)
    fun setDeckGain(deck: Int, gain: Float) = NewAudioEngineNative.setDeckGain(deck, gain)
    fun setDeckEq(deck: Int, lowDb: Float, midDb: Float, highDb: Float) =
        NewAudioEngineNative.setDeckEq(deck, lowDb, midDb, highDb)
    fun setNormalizationGain(deck: Int, gain: Float) =
        NewAudioEngineNative.setNormalizationGain(deck, gain)
    fun setMasterGain(gain: Float) = NewAudioEngineNative.setMasterGain(gain)
    fun setRouteGain(gain: Float) = NewAudioEngineNative.setRouteGain(gain)
    fun setGlobalGain(gain: Float) = NewAudioEngineNative.setGlobalGain(gain)
    fun setLimiterParams(ceilingDb: Float, kneeDb: Float, attackMs: Float, releaseMs: Float) =
        NewAudioEngineNative.setLimiterParams(ceilingDb, kneeDb, attackMs, releaseMs)
    fun setLimiterEnabled(enabled: Boolean) = NewAudioEngineNative.setLimiterEnabled(enabled)
    fun setVirtualBass(enabled: Boolean, amount: Float, cutoffHz: Float, lowCutHz: Float) =
        NewAudioEngineNative.setVirtualBass(enabled, amount.coerceIn(0f, 1f), cutoffHz, lowCutHz)
    fun setPaused(paused: Boolean) = NewAudioEngineNative.setPaused(paused)
    fun outputFrames() = NewAudioEngineNative.outputFrames()
    fun hasOutputError() = NewAudioEngineNative.hasOutputError()
    fun latencyFrames() = NewAudioEngineNative.latencyFrames()
    fun outputDeviceId() = NewAudioEngineNative.outputDeviceId()
    fun setBluetoothOutput(enabled: Boolean) = NewAudioEngineNative.setBluetoothOutput(enabled)
    fun isStarted() = NewAudioEngineNative.isStarted()
    override fun bufferedFrames(deck: Int) = NewAudioEngineNative.bufferedFrames(deck)
    fun counters() = NewAudioEngineNative.counters()
    fun takeLimiterMinGain() = NewAudioEngineNative.takeLimiterMinGain()

    private var lastDiagFrames = -1L
    private var lastDiagNs = 0L

    fun logDiagnostics() {
        val nowNs = System.nanoTime()
        val frames = NewAudioEngineNative.outputFrames()
        if (lastDiagFrames >= 0 && nowNs > lastDiagNs && frames >= lastDiagFrames) {
            val measured = (frames - lastDiagFrames) * 1_000_000_000.0 / (nowNs - lastDiagNs)
            AppLog.i("NewAudioEngine", "measuredConsumeRate=${measured.toLong()}Hz nominal=${NewAudioEngineNative.sampleRate()}Hz ratio=${"%.3f".format(measured / NewAudioEngineNative.sampleRate().coerceAtLeast(1))}")
        }
        lastDiagFrames = frames
        lastDiagNs = nowNs
        val m = NewAudioEngineNative.metrics()
        val c = NewAudioEngineNative.counters()
        fun db(v: Float) = if (v <= 0f) Double.NEGATIVE_INFINITY else 20.0 * ln(v.toDouble()) / ln(10.0)
        val rms = db(m[0]); val peak = db(m[1]); val ref = AudioTrackReferencePlayer.lastMetrics
        val delta = if (ref == null) "" else
            " AudioTrackDeltaRMS=${"%.2f".format(rms-ref.first)}dB AudioTrackDeltaPeak=${"%.2f".format(peak-ref.second)}dB"
        AppLog.i("NewAudioEngine", "format=PCM_FLOAT/32-bit rate=${m[2].toInt()}Hz burst=${m[3].toInt()} buffer=${m[4]}frames RMS=${"%.2f".format(rms)}dBFS peak=${"%.2f".format(peak)}dBFS underrunA=${c[0]} underrunB=${c[1]} xrun=${c[3]} limiterTriggers=${c[2]} maxAttenuation=${m[5]}dB$delta")
    }
}