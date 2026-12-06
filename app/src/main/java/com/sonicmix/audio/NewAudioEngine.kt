package com.sonicmix.audio

import com.sonicmix.AppLog
import com.sonicmix.playback.PcmDeckOutput
import java.nio.ByteBuffer
import kotlin.math.ln

object NewAudioEngineNative {
    init { System.loadLibrary("sonicmix") }
    external fun start(): Boolean
    external fun startAudioTrack(sampleRate: Int): Boolean
    external fun stop()
    external fun pull(pcm: ByteBuffer, frames: Int): Boolean
    external fun push(deck: Int, pcm: ByteBuffer, frames: Int): Boolean
    external fun clearDeck(deck: Int)
    external fun setCrossfade(progress: Float, active: Boolean)
    external fun setActiveDeck(deck: Int)
    external fun sampleRate(): Int
    external fun metrics(): FloatArray
    external fun counters(): LongArray
    external fun bufferedFrames(deck: Int): Int
}

class NewAudioEngine : PcmDeckOutput {
    override val sampleRate: Int get() = NewAudioEngineNative.sampleRate()

    fun start(): Boolean {
        val ok = NewAudioEngineNative.start()
        AppLog.i("NewAudioEngine", "start=$ok backend=Oboe rate=${sampleRate}Hz PCM_FLOAT gainChain=0dB-direct normalization=off")
        return ok
    }

    fun startAudioTrack(sampleRate: Int = 48000): AudioTrackOutput? {
        if (!NewAudioEngineNative.startAudioTrack(sampleRate)) return null
        val output = AudioTrackOutput(sampleRate)
        if (!output.start()) {
            output.close()
            NewAudioEngineNative.stop()
            return null
        }
        AppLog.i("NewAudioEngine", "started backend=AudioTrack rate=${sampleRate}Hz PCM_FLOAT")
        return output
    }

    fun stop() = NewAudioEngineNative.stop()
    override fun push(deck: Int, pcm: ByteBuffer, frames: Int) = NewAudioEngineNative.push(deck, pcm, frames)
    override fun clearDeck(deck: Int) = NewAudioEngineNative.clearDeck(deck)
    fun setCrossfade(progress: Float, active: Boolean) = NewAudioEngineNative.setCrossfade(progress.coerceIn(0f, 1f), active)
    fun setActiveDeck(deck: Int) = NewAudioEngineNative.setActiveDeck(deck)
    fun bufferedFrames(deck: Int) = NewAudioEngineNative.bufferedFrames(deck)

    fun logDiagnostics() {
        val m = NewAudioEngineNative.metrics()
        val c = NewAudioEngineNative.counters()
        fun db(v: Float) = if (v <= 0f) Double.NEGATIVE_INFINITY else 20.0 * ln(v.toDouble()) / ln(10.0)
        val rms = db(m[0]); val peak = db(m[1]); val ref = AudioTrackReferencePlayer.lastMetrics
        val delta = if (ref == null) "" else
            " AudioTrackDeltaRMS=${"%.2f".format(rms-ref.first)}dB AudioTrackDeltaPeak=${"%.2f".format(peak-ref.second)}dB"
        AppLog.i("NewAudioEngine", "format=PCM_FLOAT/32-bit rate=${m[2].toInt()}Hz burst=${m[3].toInt()} buffer=${m[4]}frames RMS=${"%.2f".format(rms)}dBFS peak=${"%.2f".format(peak)}dBFS underrunA=${c[0]} underrunB=${c[1]} xrun=${c[3]} limiterTriggers=${c[2]} maxAttenuation=${m[5]}dB$delta")
    }
}
