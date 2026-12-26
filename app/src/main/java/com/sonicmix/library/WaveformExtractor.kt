package com.sonicmix.library

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 给过渡编辑器用的音量包络：每 BUCKET_MS 一个 0..1 的值，边解码边回调。 */
internal object WaveformExtractor {
    const val BUCKET_MS = 50L
    private val cache = HashMap<Uri, FloatArray>()

    suspend fun load(context: Context, uri: Uri, durationMs: Long, onUpdate: (FloatArray) -> Unit) {
        synchronized(cache) { cache[uri] }?.let { onUpdate(it); return }
        withContext(Dispatchers.Default) {
            val size = (durationMs / BUCKET_MS + 1).toInt().coerceIn(1, 100_000)
            val sums = FloatArray(size)
            val counts = IntArray(size)
            fun snapshot(): FloatArray {
                val values = FloatArray(size) { if (counts[it] > 0) sqrt(sums[it] / counts[it]) else 0f }
                val top = max(values.maxOrNull() ?: 0f, 0.01f)
                for (i in values.indices) values[i] /= top
                return values
            }
            val extractor = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                extractor.setDataSource(context, uri, null)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: return@withContext
                extractor.selectTrack(track)
                var format = extractor.getTrackFormat(track)
                val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                codec = decoder
                decoder.configure(format, null, null, 0)
                decoder.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var lastReport = 0L
                while (true) {
                    ensureActive()
                    if (!inputDone) {
                        val index = decoder.dequeueInputBuffer(5_000)
                        if (index >= 0) {
                            val read = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                            if (read < 0) {
                                decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(index, 0, read, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val out = decoder.dequeueOutputBuffer(info, 5_000)
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = decoder.outputFormat
                    if (out < 0) continue
                    val buffer = decoder.getOutputBuffer(out)!!
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    val data = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
                    val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    val width = when (encoding) {
                        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                        AudioFormat.ENCODING_PCM_8BIT -> 1
                        else -> 2
                    }
                    var sum = 0f
                    var n = 0
                    var i = 0
                    // 只画轮廓，隔点取样即可。
                    while (i + width <= info.size) {
                        val value = when (encoding) {
                            AudioFormat.ENCODING_PCM_FLOAT -> data.getFloat(i)
                            AudioFormat.ENCODING_PCM_32BIT -> data.getInt(i) / 2147483648f
                            AudioFormat.ENCODING_PCM_24BIT_PACKED -> data.get(i + 2) / 128f
                            AudioFormat.ENCODING_PCM_8BIT -> ((data.get(i).toInt() and 255) - 128) / 128f
                            else -> data.getShort(i) / 32768f
                        }
                        sum += abs(value) * abs(value)
                        n++
                        i += width * 7
                    }
                    val bucket = (info.presentationTimeUs / 1000 / BUCKET_MS).toInt()
                    if (n > 0 && bucket in 0 until size) {
                        sums[bucket] += sum / n
                        counts[bucket]++
                    }
                    decoder.releaseOutputBuffer(out, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    val now = System.currentTimeMillis()
                    if (now - lastReport > 500L) {
                        lastReport = now
                        val partial = snapshot()
                        withContext(Dispatchers.Main) { onUpdate(partial) }
                    }
                }
                val result = snapshot()
                synchronized(cache) {
                    if (cache.size >= 8) cache.clear()
                    cache[uri] = result
                }
                withContext(Dispatchers.Main) { onUpdate(result) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.sonicmix.AppLog.w("波形", "读取失败: ${e.message}")
            } finally {
                runCatching { codec?.release() }
                extractor.release()
            }
        }
    }
}
