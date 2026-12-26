package com.sonicmix.library

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Bounded chroma estimator; called only from the background analysis queue. */
object KeyAnalyzer {
    data class Result(val keyIndex: Int, val confidence: Float)
    private const val RATE = 11_025
    private const val FFT_WINDOW = 4_096
    private const val MAX_SECONDS = 22
    // Krumhansl-Kessler major/minor tonal profiles.
    private val major = doubleArrayOf(6.35,2.23,3.48,2.33,4.38,4.09,2.52,5.19,2.39,3.66,2.29,2.88)
    private val minor = doubleArrayOf(6.33,2.68,3.52,5.38,2.60,3.53,2.54,4.75,3.98,2.69,3.34,3.17)

    suspend fun analyze(context: Context, uri: Uri, durationMs: Long): Result? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var track = -1
            var format: MediaFormat? = null
            var durationUs = durationMs.coerceAtLeast(0L) * 1_000L
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    track = i; format = f
                    if (durationUs <= 0L && f.containsKey(MediaFormat.KEY_DURATION)) durationUs = f.getLong(MediaFormat.KEY_DURATION)
                    break
                }
            }
            if (track < 0 || format == null) return null
            val spanMs = minOf(MAX_SECONDS * 1_000L, if (durationUs > 0L) durationUs / 3L else MAX_SECONDS * 1_000L)
            if (spanMs < 8_000L) return null
            val startUs = if (durationUs > spanMs * 1_000L) (durationUs - spanMs * 1_000L) / 2L else 0L
            extractor.selectTrack(track)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            val samples = DoubleArray(MAX_SECONDS * RATE)
            var count = 0
            var resamplePhase = 0L
            var inputEos = false
            var outputEos = false
            var idle = 0
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(format, null, null, 0); codec.start()
            val info = MediaCodec.BufferInfo()
            while (!outputEos && count < samples.size) {
                currentCoroutineContext().ensureActive()
                var progressed = false
                if (!inputEos) {
                    val inputIndex = codec.dequeueInputBuffer(8_000)
                    if (inputIndex >= 0) {
                        progressed = true
                        val input = codec.getInputBuffer(inputIndex) ?: return null
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        val pts = extractor.sampleTime
                        if (size < 0 || pts < 0L || pts >= startUs + spanMs * 1_000L) {
                            codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputEos = true
                        } else {
                            codec.queueInputBuffer(inputIndex, 0, size, pts, extractor.sampleFlags); extractor.advance()
                        }
                    }
                }
                when (val outIndex = codec.dequeueOutputBuffer(info, 8_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        sampleRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(1)
                        channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        encoding = if (out.containsKey(MediaFormat.KEY_PCM_ENCODING)) out.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        progressed = true
                    }
                    else -> if (outIndex >= 0) {
                        progressed = true
                        val output = codec.getOutputBuffer(outIndex)
                        if (output != null && info.size > 0) {
                            output.position(info.offset); output.limit(info.offset + info.size)
                            val pcm = output.slice().order(ByteOrder.LITTLE_ENDIAN)
                            val bytes = when (encoding) {
                                AudioFormat.ENCODING_PCM_16BIT -> 2
                                AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                                AudioFormat.ENCODING_PCM_8BIT -> 1
                                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                                else -> 0
                            }
                            if (bytes > 0) {
                                val frameBytes = channels * bytes
                                for (frame in 0 until info.size / frameBytes) {
                                    if (count >= samples.size) break
                                    val frameTimeUs = info.presentationTimeUs + frame * 1_000_000L / sampleRate
                                    if (frameTimeUs < startUs) continue
                                    if (frameTimeUs >= startUs + spanMs * 1_000L) break
                                    var mono = 0.0
                                    for (ch in 0 until channels) {
                                        val o = frame * frameBytes + ch * bytes
                                        mono += when (encoding) {
                                            AudioFormat.ENCODING_PCM_16BIT -> pcm.getShort(o).toDouble() / 32768.0
                                            AudioFormat.ENCODING_PCM_FLOAT -> pcm.getFloat(o).toDouble().coerceIn(-1.0,1.0)
                                            AudioFormat.ENCODING_PCM_32BIT -> pcm.getInt(o).toDouble() / 2147483648.0
                                            AudioFormat.ENCODING_PCM_8BIT -> ((pcm.get(o).toInt() and 255) - 128) / 128.0
                                            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                                                val a=pcm.get(o).toInt() and 255; val b=pcm.get(o+1).toInt() and 255; val c=pcm.get(o+2).toInt()
                                                var v=a or (b shl 8) or (c shl 16); if ((v and 0x800000)!=0) v=v or -0x1000000
                                                v.toDouble()/8388608.0
                                            }
                                            else -> 0.0
                                        }
                                    }
                                    resamplePhase += RATE.toLong()
                                    if (resamplePhase >= sampleRate) {
                                        samples[count++] = mono / channels
                                        resamplePhase -= sampleRate.toLong()
                                    }
                                }
                            }
                        }
                        outputEos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outIndex, false)
                    }
                }
                if (progressed) idle=0 else idle++
                if (idle > 250) return null
            }
            return estimate(samples, count)
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { extractor.release() }
        }
    }

    private fun estimate(samples: DoubleArray, size: Int): Result? {
        if (size < FFT_WINDOW * 2) return null
        val chroma = DoubleArray(12)
        val hann = DoubleArray(FFT_WINDOW) { i -> 0.5 - 0.5 * cos(2.0 * PI * i / (FFT_WINDOW - 1)) }
        var used = 0
        var start = 0
        while (start + FFT_WINDOW <= size) {
            var rmsPower=0.0
            for (i in 0 until FFT_WINDOW) rmsPower += samples[start+i] * samples[start+i]
            if (sqrt(rmsPower / FFT_WINDOW) >= 0.002) {
                for (pitch in 0 until 12) {
                    var pitchEnergy=0.0
                    for (octave in 0 until 5) {
                        val frequency=55.0 * 2.0.pow(octave.toDouble()) * 2.0.pow(pitch / 12.0)
                        if (frequency >= RATE / 2.0) continue
                        val coefficient=2.0*cos(2.0*PI*frequency/RATE)
                        var q1=0.0; var q2=0.0
                        for (i in 0 until FFT_WINDOW) {
                            val q0=samples[start+i]*hann[i]+coefficient*q1-q2
                            q2=q1; q1=q0
                        }
                        pitchEnergy += (q1*q1+q2*q2-coefficient*q1*q2).coerceAtLeast(0.0)
                    }
                    chroma[pitch] += pitchEnergy
                }
                used++
            }
            start += RATE * 2
        }
        val total=chroma.sum()
        if (used < 2 || total <= 1e-12) return null
        for (i in chroma.indices) chroma[i] /= total
        val scores=DoubleArray(24)
        for (key in 0 until 24) {
            val profile=if (key<12) major else minor
            val tonic=key%12
            val meanProfile=profile.average(); val meanChroma=chroma.average()
            var dot=0.0; var normA=0.0; var normB=0.0
            for (i in 0 until 12) {
                val a=chroma[(i+tonic)%12]-meanChroma; val b=profile[i]-meanProfile
                dot+=a*b; normA+=a*a; normB+=b*b
            }
            scores[key]=dot/(sqrt(normA*normB)+1e-12)
        }
        val order=scores.indices.sortedByDescending { scores[it] }
        val best=order[0]
        val confidence=((scores[best]-scores[order[1]])/max(0.08,kotlin.math.abs(scores[best]))).toFloat().coerceIn(0f,1f)
        return if (scores[best] < 0.08 || confidence < 0.08f) null else Result(best,confidence)
    }
}
