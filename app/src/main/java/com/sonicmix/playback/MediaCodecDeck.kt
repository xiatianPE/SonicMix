package com.sonicmix.playback

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.sonicmix.audio.NativeAudio
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

/**
 * One decoder worker per deck. Decoded PCM is converted to float stereo
 * and linearly resampled to the engine's fixed 48 kHz rate.
 */
class MediaCodecDeck(
    private val context: Context,
    private val deck: Int,
    private val onFinished: (String?) -> Unit
) {
    @Volatile private var worker: Thread? = null
    @Volatile private var stopRequested = false

    fun start(uri: Uri) {
        stop()
        NativeAudio.nativeClearDeck(deck)
        stopRequested = false
        worker = Thread({
            var error: String? = null
            try {
                decode(uri)
            } catch (t: Throwable) {
                error = t.message ?: t.javaClass.simpleName
            } finally {
                onFinished(error)
            }
        }, "SonicMix-Decoder-$deck").apply {
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    fun stop() {
        stopRequested = true
        worker?.interrupt()
        worker?.join(500)
        worker = null
    }

    private fun decode(uri: Uri) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    inputFormat = f
                    break
                }
            }
            require(trackIndex >= 0 && inputFormat != null) {
                "No supported audio track found"
            }
            extractor.selectTrack(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            var sampleRate = if (inputFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
            var channels = if (inputFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2

            while (!outputEos && !stopRequested) {
                if (!inputEos) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inIndex)!!
                        inputBuffer.clear()
                        val size = extractor.readSampleData(inputBuffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIndex, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(
                                inIndex, 0, size,
                                extractor.sampleTime,
                                extractor.sampleFlags
                            )
                            extractor.advance()
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex >= 0) {
                    val outputBuffer = codec.getOutputBuffer(outIndex)
                    if (info.size > 0 && outputBuffer != null) {
                        outputBuffer.position(info.offset)
                        outputBuffer.limit(info.offset + info.size)
                        val outFormat = codec.outputFormat
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        val pcm = outputBuffer.slice().order(ByteOrder.LITTLE_ENDIAN)
                        val floats = pcm16ToStereo48k(pcm, info.size, channels, sampleRate)
                        pushAll(floats)
                    }
                    outputEos =
                        (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    codec.releaseOutputBuffer(outIndex, false)
                }
            }
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            extractor.release()
        }
    }

    private fun pcm16ToStereo48k(
        buffer: ByteBuffer,
        byteCount: Int,
        channels: Int,
        sourceRate: Int
    ): FloatArray {
        require(channels in 1..8) { "Unsupported channel count: $channels" }
        require(sourceRate > 0) { "Invalid sample rate" }
        val bytesPerFrame = channels * 2
        val sourceFrames = byteCount / bytesPerFrame
        if (sourceFrames <= 0) return FloatArray(0)

        val src = FloatArray(sourceFrames * 2)
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val channelSamples = ShortArray(channels)
        for (i in 0 until sourceFrames) {
            for (ch in 0 until channels) {
                channelSamples[ch] = buffer.short
            }
            val left = channelSamples[0] / 32768.0f
            val right = if (channels == 1) left
                        else channelSamples[1] / 32768.0f
            src[i * 2] = left
            src[i * 2 + 1] = right
        }

        if (sourceRate == 48000) return src
        val outFrames = floor(sourceFrames * 48000.0 / sourceRate).toInt()
        val out = FloatArray(outFrames * 2)
        val ratio = sourceRate.toDouble() / 48000.0
        for (i in 0 until outFrames) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceAtMost(sourceFrames - 1)
            val i1 = (i0 + 1).coerceAtMost(sourceFrames - 1)
            val frac = (pos - i0).toFloat()
            for (ch in 0..1) {
                val a = src[i0 * 2 + ch]
                val b = src[i1 * 2 + ch]
                out[i * 2 + ch] = a + (b - a) * frac
            }
        }
        return out
    }

    private fun pushAll(pcm: FloatArray) {
        var offsetFrames = 0
        val totalFrames = pcm.size / 2
        while (offsetFrames < totalFrames && !stopRequested) {
            val frames = minOf(2048, totalFrames - offsetFrames)
            val chunk = pcm.copyOfRange(
                offsetFrames * 2, (offsetFrames + frames) * 2
            )
            while (!stopRequested &&
                !NativeAudio.nativePush(deck, chunk, frames)) {
                try { Thread.sleep(3) } catch (_: InterruptedException) {
                    if (stopRequested) return
                }
            }
            offsetFrames += frames
        }
    }
}
