package com.sonicmix.playback

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.*

/**
 * One producer coroutine per deck, serialized by decodeMutex. MediaCodec,
 * PCM conversion, FIR resampling and direct-buffer writes run on Dispatchers.IO.
 * Oboe's callback is the sole ring consumer and never enters JNI.
 */
class MediaCodecDeck(
    context: Context,
    private val deck: Int,
    private val pcmOutput: PcmDeckOutput,
    private val onDecodedEnergy: (deck: Int, timeMs: Long, rms: Float, peak: Float) -> Unit = { _, _, _, _ -> },
    private val onFinished: (String?) -> Unit
) {
    private val app = context.applicationContext
    // Dedicated audio-priority thread: decoding + sinc resampling must not be starved by
    // other IO work, otherwise the ring buffer underruns (audible as stutter, esp. on Bluetooth).
    private val decodeDispatcher = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            r.run()
        }, "SonicMix-decode-$deck")
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + decodeDispatcher)
    private val mutex = Mutex()
    private var worker: Job? = null
    private var decodePushWindowStartMs = 0L
    private var decodePushWindowNs = 0L
    private var decodePushWindowFrames = 0L
    @Volatile private var timeStretchRatio = 1f
    private val decodedEndPositionMs = AtomicLong(0L)
    var currentUri: Uri? = null
        private set
    val isWorkerRunning: Boolean
        get() = worker?.isActive == true
    private val direct = ByteBuffer.allocateDirect(MAX_FRAMES * 2 * 4).order(ByteOrder.nativeOrder())
    // Decoder-thread-only scratch storage; reused for every MediaCodec output buffer.
    private val channelScratch = FloatArray(8)
    private var stereoScratch = FloatArray(0)
    private val commands = Channel<DeckCommand>(
        capacity = Channel.CONFLATED,
        onUndeliveredElement = { command ->
            if (command is DeckCommand.Seek) command.result.complete(false)
        }
    )

    private sealed interface DeckCommand {
        data class Seek(val positionMs: Long, val requestId: Long, val result: CompletableDeferred<Boolean>) : DeckCommand
    }

    fun start(
        uri: Uri,
        startPositionMs: Long = 0L,
        onStartPositionFallback: (() -> Unit)? = null
    ) {
        worker?.cancel()
        currentUri = uri
        decodedEndPositionMs.set(startPositionMs.coerceAtLeast(0L))
        worker = scope.launch {
            mutex.withLock {
                var error: String? = null
                try {
                    clearOutputDeck()
                    val requestedPositionMs = startPositionMs.coerceAtLeast(0L)
                    var decoderStarted = false
                    try {
                        decode(uri, requestedPositionMs) { decoderStarted = true }
                    } catch (t: Throwable) {
                        if (t is CancellationException || requestedPositionMs <= 0L || decoderStarted) throw t
                        Log.w(TAG, "Deck $deck start at ${requestedPositionMs}ms failed; retrying from beginning", t)
                        clearOutputDeck()
                        withContext(Dispatchers.Main.immediate) {
                            onStartPositionFallback?.invoke()
                        }
                        decode(uri, 0L) {}
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    error = t.message ?: t.javaClass.simpleName
                    Log.e(TAG, "Deck $deck decode failed", t)
                } finally {
                    withContext(NonCancellable + Dispatchers.Main.immediate) { onFinished(error) }
                }
            }
        }
    }

    /** Enqueue a seek; MediaExtractor/MediaCodec are touched only by the decoder worker. */
    suspend fun seekTo(positionMs: Long, requestId: Long): Boolean {
        if (worker?.isActive != true) return false
        val result = CompletableDeferred<Boolean>()
        commands.send(DeckCommand.Seek(positionMs.coerceAtLeast(0L), requestId, result))
        return result.await()
    }

    /** Set a subtle playback-speed correction; PCM is stretched on this Deck's decode worker. */
    fun setTimeStretchRatio(ratio: Float) {
        timeStretchRatio = ratio.coerceIn(0.94f, 1.06f)
    }

    fun stop() { worker?.cancel(); worker = null; currentUri = null; timeStretchRatio = 1f; decodedEndPositionMs.set(0L) }

    /** Cancel and join the decoder producer before its PCM ring is cleared/reused. */
    suspend fun stopAndJoin() {
        val active = worker
        active?.cancelAndJoin()
        if (worker === active) worker = null
        currentUri = null
        timeStretchRatio = 1f
        decodedEndPositionMs.set(0L)
    }

    /**
     * Estimate the outgoing decoder's consumed media timeline. MediaCodec's end PTS
     * is ahead by PCM still queued in the deck ring, so subtract that pending output.
     */
    fun estimatedPlaybackPositionMs(): Long {
        val rate = pcmOutput.sampleRate.coerceAtLeast(1)
        val queuedFrames = pcmOutput.bufferedFrames(deck).coerceAtLeast(0)
        val queuedMediaMs = queuedFrames.toDouble() * 1_000.0 / rate * timeStretchRatio
        return (decodedEndPositionMs.get() - queuedMediaMs.toLong()).coerceAtLeast(0L)
    }

    fun release() { stop(); scope.cancel(); decodeDispatcher.close() }

    private suspend fun decode(uri: Uri, startPositionMs: Long, onDecoderStarted: () -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(app, uri, null)
            var track = -1
            var source: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    track = i; source = f; break
                }
            }
            require(track >= 0) { "No supported audio track found" }
            val selectedFormat = requireNotNull(source) { "No supported audio format" }
            extractor.selectTrack(track)
            if (startPositionMs > 0L) {
                val targetUs = startPositionMs.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
                extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            // Ask the decoder for 32-bit float PCM so 24-bit sources are not truncated to the
            // default 16-bit. Fall back to the stock format if the decoder rejects the request.
            // audio/raw (WAV/PCM) goes through c2.android.raw.decoder, a pass-through that cannot
            // convert: it echoes the requested encoding but outputs the file's real integer PCM.
            // Never request float there, or integer bytes get read as float (huge values -> limiter at -120 dB).
            val srcMime = selectedFormat.getString(MediaFormat.KEY_MIME) ?: ""
            val isRaw = srcMime.equals(MediaFormat.MIMETYPE_AUDIO_RAW, ignoreCase = true)
            // For raw PCM trust the container: the extractor's key if present, else the WAV header.
            val rawEncoding = if (!isRaw) AudioFormat.ENCODING_PCM_16BIT
                else if (selectedFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                    selectedFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
                else probeWavEncoding(uri) ?: AudioFormat.ENCODING_PCM_16BIT
            val floatFormat = if (android.os.Build.VERSION.SDK_INT >= 29 && !isRaw) {
                MediaFormat(selectedFormat).apply {
                    setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT)
                }
            } else null
            codec = floatFormat?.let {
                runCatching { DecoderCatalog.createStartedDecoder(app, it) }
                    .onFailure { e -> com.sonicmix.AppLog.w("解码", "Deck $deck 请求浮点PCM失败，回退默认(16位): ${e.message}") }
                    .getOrNull()
            } ?: DecoderCatalog.createStartedDecoder(app, selectedFormat)
            Log.i(TAG, "Deck $deck selected decoder=${codec.name} mime=${selectedFormat.getString(MediaFormat.KEY_MIME)} mode=${DecoderCatalog.readMode(app)}")
            // MediaCodec does not expose a public state property; track the documented lifecycle transitions here.
            var codecState = "EXECUTING"

            var format = codec.outputFormat
            var rate = intValue(format, MediaFormat.KEY_SAMPLE_RATE,
                intValue(selectedFormat, MediaFormat.KEY_SAMPLE_RATE, 44100))
            var channels = intValue(format, MediaFormat.KEY_CHANNEL_COUNT,
                intValue(selectedFormat, MediaFormat.KEY_CHANNEL_COUNT, 2))
            var encoding = if (isRaw) rawEncoding else intValue(format, MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            // Oboe requests 48 kHz, but shared-mode devices may negotiate another rate.
            val outputRate = pcmOutput.sampleRate.takeIf { it > 0 } ?: 48_000
            var resampler = SincResampler(rate, outputRate)
            val timeStretcher = WsolaTimeStretcher(outputRate)
            com.sonicmix.AppLog.i("解码", "Deck $deck 解码器=${codec.name} 源=${rate}Hz ${channels}ch 编码=${pcmEncodingName(encoding)} → 输出${outputRate}Hz${if (rate != outputRate) " (需重采样)" else ""}")
            Log.i(TAG, "Deck $deck initial output format: pcmEncoding=$encoding (${pcmEncodingName(encoding)}), sampleRate=$rate, channels=$channels, outputRate=$outputRate, pcmEncodingKey=${format.containsKey(MediaFormat.KEY_PCM_ENCODING)}")
            var inputEos = false
            var outputEos = false
            var targetUs = startPositionMs.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L // discard preroll before the requested start position
            val info = MediaCodec.BufferInfo()
            suspend fun applySeek(command: DeckCommand.Seek) {
                val startedAt = android.os.SystemClock.elapsedRealtime()
                val activeCodec = codec ?: error("Decoder is unavailable")
                Log.i("SonicMixSeek", "decode-start id=${command.requestId} deck=$deck targetMs=${command.positionMs} t=$startedAt codecState=$codecState codecName=${activeCodec.name} sawInputEOS=$inputEos sawOutputEOS=$outputEos")
                logBufferSnapshot(command.requestId, "before")
                extractor.seekTo(command.positionMs * 1_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                Log.i("SonicMixSeek", "extractor-seek id=${command.requestId} deck=$deck sampleTimeUs=${extractor.sampleTime} targetMs=${command.positionMs}")
                // flush() invalidates dequeued buffers; restart before queueing input again.
                Log.i("SonicMixSeek", "flush-before id=${command.requestId} deck=$deck codecState=$codecState codecName=${activeCodec.name} sawInputEOS=$inputEos sawOutputEOS=$outputEos")
                activeCodec.flush()
                codecState = "FLUSHED"
                Log.i("SonicMixSeek", "flush-after id=${command.requestId} deck=$deck codecState=$codecState codecName=${activeCodec.name} sawInputEOS=$inputEos sawOutputEOS=$outputEos")
                // Synchronous mode: flush() leaves the codec ready for input. start() is only
                // required after flush() in asynchronous (callback) mode and can throw here.
                codecState = "EXECUTING"
                targetUs = command.positionMs * 1_000L
                decodedEndPositionMs.set(command.positionMs)
                Log.i("SonicMixSeek", "restart-after-flush id=${command.requestId} deck=$deck codecState=$codecState codecName=${activeCodec.name}")
                clearOutputDeck()
                resampler = SincResampler(rate, outputRate)
                timeStretcher.reset()
                inputEos = false
                outputEos = false
                Log.i("SonicMixSeek", "decode-end id=${command.requestId} deck=$deck targetMs=${command.positionMs} t=${android.os.SystemClock.elapsedRealtime()} codecState=$codecState codecName=${activeCodec.name} sawInputEOS=$inputEos sawOutputEOS=$outputEos")
                logBufferSnapshot(command.requestId, "immediate")
                scope.launch {
                    delay(100)
                    logBufferSnapshot(command.requestId, "100ms")
                    delay(400)
                    logBufferSnapshot(command.requestId, "500ms")
                }
                command.result.complete(true)
            }

            fun takeLatestSeek(first: DeckCommand.Seek): DeckCommand.Seek {
                var latest = first
                while (true) {
                    val next = commands.tryReceive().getOrNull() as? DeckCommand.Seek ?: break
                    latest.result.complete(false)
                    latest = next
                }
                return latest
            }

            while (true) {
                currentCoroutineContext().ensureActive()
                val pending = if (outputEos) commands.receive() else commands.tryReceive().getOrNull()
                if (pending is DeckCommand.Seek) {
                    val latest = takeLatestSeek(pending)
                    try { applySeek(latest) }
                    catch (t: Throwable) { latest.result.completeExceptionally(t); throw t }
                    continue
                }
                if (outputEos) continue
                if (!inputEos) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val input = codec.getInputBuffer(index) ?: error("Missing codec input buffer")
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, extractor.sampleFlags)
                            extractor.advance()
                        }
                    }
                }

                when (val index = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        format = codec.outputFormat
                        val newRate = intValue(format, MediaFormat.KEY_SAMPLE_RATE, rate)
                        channels = intValue(format, MediaFormat.KEY_CHANNEL_COUNT, channels)
                        encoding = if (isRaw) rawEncoding else intValue(format, MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                        if (newRate != rate) {
                            rate = newRate
                            resampler = SincResampler(rate, outputRate)
                        }
                        Log.i(TAG, "Deck $deck output format changed: pcmEncoding=$encoding (${pcmEncodingName(encoding)}), sampleRate=$rate, channels=$channels, outputRate=$outputRate, pcmEncodingKey=${format.containsKey(MediaFormat.KEY_PCM_ENCODING)}")
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (index >= 0) {
                        onDecoderStarted()
                        var seekAfterRelease: DeckCommand.Seek? = null
                        try {
                            val out = codec.getOutputBuffer(index)
                            if (out != null && info.size > 0) {
                                out.position(info.offset); out.limit(info.offset + info.size)
                                val decodedSamples = toStereoFloat(out.slice().order(ByteOrder.LITTLE_ENDIAN),
                                    info.size, channels, encoding)
                                val decodedFrames = decodedSamples / 2
                                val skipFrames = if (targetUs > 0L && info.presentationTimeUs < targetUs) {
                                    ((targetUs - info.presentationTimeUs) * rate / 1_000_000L).toInt()
                                        .coerceAtLeast(0)
                                } else 0
                                val inputOffset = min(skipFrames, decodedFrames) * 2
                                // Meter decoded PCM on the producer thread; never run analysis in the output callback.
                                var energySquares = 0.0
                                var energyPeak = 0f
                                var energySamples = 0
                                for (sampleIndex in inputOffset until decodedSamples) {
                                    val sample = stereoScratch[sampleIndex]
                                    val magnitude = abs(sample)
                                    energySquares += sample.toDouble() * sample
                                    if (magnitude > energyPeak) energyPeak = magnitude
                                    energySamples++
                                }
                                if (energySamples > 0) {
                                    val rms = sqrt(energySquares / energySamples).toFloat()
                                    onDecodedEnergy(deck, info.presentationTimeUs / 1_000L, rms, energyPeak)
                                }
                                val chunk = resampler.process(stereoScratch, decodedSamples, false, inputOffset)
                                val stretched = timeStretcher.process(
                                    chunk.samples,
                                    chunk.sampleCount,
                                    timeStretchRatio
                                )
                                val chunkEndMs =
                                    (info.presentationTimeUs + decodedFrames * 1_000_000L / rate) / 1_000L
                                seekAfterRelease = pushAll(stretched, stretched.size, chunkEndMs)
                                if (seekAfterRelease == null) decodedEndPositionMs.set(chunkEndMs)
                            }
                            if (seekAfterRelease == null) {
                                outputEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                if (outputEos) {
                                    val chunk = resampler.process(EMPTY_PCM, 0, true)
                                    val stretched = timeStretcher.process(
                                        chunk.samples,
                                        chunk.sampleCount,
                                        timeStretchRatio
                                    )
                                    val tail = timeStretcher.flush()
                                    val finalPcm = if (tail.isEmpty()) stretched else
                                        FloatArray(stretched.size + tail.size).also {
                                            System.arraycopy(stretched, 0, it, 0, stretched.size)
                                            System.arraycopy(tail, 0, it, stretched.size, tail.size)
                                        }
                                    seekAfterRelease = pushAll(finalPcm, finalPcm.size)
                                    // 整首已推完：原生层据此在最后一个采样后直接接下一首。
                                    if (seekAfterRelease == null) pcmOutput.markEnd(deck)
                                }
                            }
                        } finally {
                            // Flush only after the dequeued output buffer has been released.
                            codec.releaseOutputBuffer(index, false)
                        }
                        if (seekAfterRelease != null) {
                            val latest = takeLatestSeek(seekAfterRelease!!)
                            try { applySeek(latest) }
                            catch (t: Throwable) { latest.result.completeExceptionally(t); throw t }
                        }
                    }
                }
            }
        } finally {
            while (true) {
                val pending = commands.tryReceive().getOrNull() ?: break
                if (pending is DeckCommand.Seek) pending.result.complete(false)
            }
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            extractor.release()
        }
    }

    private fun logBufferSnapshot(requestId: Long, phase: String) {
        val buffered = pcmOutput.bufferedFrames(deck)
        com.sonicmix.AppLog.i(
            "NewAudioEngine",
            "seek id=$requestId deck=$deck phase=$phase bufferedFrames=$buffered t=${android.os.SystemClock.elapsedRealtime()}"
        )
    }

    /** Convert into a reusable decoder-thread buffer; returns the valid sample count. */
    private fun toStereoFloat(buffer: ByteBuffer, bytes: Int, channels: Int, encoding: Int): Int {
        require(channels in 1..8) { "Unsupported channel count: $channels" }
        val sampleBytes = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT -> 4
            else -> error("Unsupported PCM encoding: $encoding")
        }
        val frames = bytes / (channels * sampleBytes)
        val requiredSamples = frames * 2
        if (stereoScratch.size < requiredSamples) {
            stereoScratch = FloatArray(max(requiredSamples, max(64, stereoScratch.size * 2)))
        }
        val result = stereoScratch
        var badSamples = 0
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val channelSamples = channelScratch
        for (frame in 0 until frames) {
            for (ch in 0 until channels) {
                channelSamples[ch] = when (encoding) {
                    // Android PCM_8BIT is unsigned: 0..255 maps to -1.0..(127/128).
                    AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 0xFF) - 128) / 128f
                    AudioFormat.ENCODING_PCM_16BIT -> buffer.short / 32768f
                    // Float PCM is already normalized; preserve values without integer scaling or clipping.
                    AudioFormat.ENCODING_PCM_FLOAT -> buffer.float.let {
                        if (it.isFinite() && kotlin.math.abs(it) <= 16f) it else { badSamples++; 0f }
                    }
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                        val b0 = buffer.get().toInt() and 255
                        val b1 = buffer.get().toInt() and 255
                        val b2 = buffer.get().toInt() and 255
                        var v = b0 or (b1 shl 8) or (b2 shl 16)
                        if (v and 0x800000 != 0) v = v or -0x1000000
                        v / 8388608f
                    }
                    AudioFormat.ENCODING_PCM_32BIT -> buffer.int / 2147483648f
                    else -> 0f
                }
            }
            downmix(channelSamples, channels, result, frame * 2)
        }
        if (badSamples > 0) {
            com.sonicmix.AppLog.w("解码", "Deck $deck 检测到 $badSamples 个异常样本(NaN/Inf/|x|>16)，疑似PCM编码误判 encoding=${pcmEncodingName(encoding)}")
        }
        return requiredSamples
    }

    // Assumed channel order: FL, FR, FC, LFE, BL, BR, SL, SR.
    // Use the actual decoded channel count, not channelScratch's fixed capacity.
    private fun downmix(c: FloatArray, channelCount: Int, out: FloatArray, offset: Int) {
        when (channelCount) {
            1 -> {
                out[offset] = c[0]
                out[offset + 1] = c[0]
            }
            2 -> {
                // Preserve stereo PCM at unity gain; do not apply surround fold-down attenuation.
                out[offset] = c[0]
                out[offset + 1] = c[1]
            }
            else -> {
                val k = 0.70710678f
                val left: Float
                val right: Float
                when (channelCount) {
                    3 -> { // FL, FR, FC
                        left = c[0] + c[2] * k
                        right = c[1] + c[2] * k
                    }
                    4 -> { // Quad: FL, FR, BL, BR
                        left = c[0] + c[2] * k
                        right = c[1] + c[3] * k
                    }
                    5 -> { // FL, FR, FC, BL, BR
                        left = c[0] + c[2] * k + c[3] * k
                        right = c[1] + c[2] * k + c[4] * k
                    }
                    6 -> { // 5.1: FL, FR, FC, LFE, BL, BR
                        val center = c[2] * k
                        val low = c[3] * 0.31622777f
                        left = c[0] + center + low + c[4] * k
                        right = c[1] + center + low + c[5] * k
                    }
                    7 -> { // 6.1: FL, FR, FC, LFE, BC, SL, SR
                        val center = c[2] * k
                        val low = c[3] * 0.31622777f
                        val backCenter = c[4] * k
                        left = c[0] + center + low + backCenter + c[5] * k
                        right = c[1] + center + low + backCenter + c[6] * k
                    }
                    else -> { // 7.1: FL, FR, FC, LFE, BL, BR, SL, SR
                        val center = c[2] * k
                        val low = c[3] * 0.31622777f
                        left = c[0] + center + low + c[4] * k + c[6] * k
                        right = c[1] + center + low + c[5] * k + c[7] * k
                    }
                }
                // Power-normalize the fold-down instead of applying a fixed -8 dB cut.
                // The final Oboe look-ahead limiter handles correlated peaks after all gains.
                val powerNorm = when (channelCount) {
                    3, 4 -> 1.22474487f // sqrt(1 + 0.5)
                    5 -> 1.41421356f    // sqrt(1 + 0.5 + 0.5)
                    6 -> 1.4491377f     // sqrt(1 + 0.5 + 0.1 + 0.5)
                    else -> 1.61245155f // sqrt(1 + 0.5 + 0.1 + 0.5 + 0.5)
                }
                out[offset] = left / powerNorm
                out[offset + 1] = right / powerNorm
            }
        }
    }

    /** Reads the WAV `fmt ` chunk to find the real sample format when the extractor gives none. */
    private fun probeWavEncoding(uri: Uri): Int? = runCatching {
        val head = ByteArray(4096)
        val n = app.contentResolver.openInputStream(uri)?.use { s ->
            var total = 0
            while (total < head.size) { val r = s.read(head, total, head.size - total); if (r <= 0) break; total += r }
            total
        } ?: return@runCatching null
        val b = ByteBuffer.wrap(head, 0, n).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(at: Int) = String(head, at, 4, Charsets.US_ASCII)
        if (n < 12 || (tag(0) != "RIFF" && tag(0) != "RF64") || tag(8) != "WAVE") return@runCatching null
        var pos = 12
        while (pos + 8 <= n) {
            val size = b.getInt(pos + 4).toLong() and 0xFFFFFFFFL
            if (tag(pos) == "fmt " && pos + 8 + 16 <= n) {
                var format = b.getShort(pos + 8).toInt() and 0xFFFF
                val bits = b.getShort(pos + 8 + 14).toInt() and 0xFFFF
                if (format == 0xFFFE && size >= 26 && pos + 8 + 26 <= n) format = b.getShort(pos + 8 + 24).toInt() and 0xFFFF
                return@runCatching when {
                    format == 3 && bits == 32 -> AudioFormat.ENCODING_PCM_FLOAT
                    format == 1 && bits == 8 -> AudioFormat.ENCODING_PCM_8BIT
                    format == 1 && bits == 16 -> AudioFormat.ENCODING_PCM_16BIT
                    format == 1 && bits == 24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
                    format == 1 && bits == 32 -> AudioFormat.ENCODING_PCM_32BIT
                    else -> null
                }
            }
            pos += 8 + size.toInt() + (size.toInt() and 1)
        }
        null
    }.getOrNull()

    private fun clearOutputDeck() = pcmOutput.clearDeck(deck)

    /** [endMs] 是这块 PCM 末尾对应的媒体时间；边推边更新位置，环形缓冲塞满等待时估算也不会落后一整块。 */
    private suspend fun pushAll(pcm: FloatArray, sampleCount: Int, endMs: Long = -1L): DeckCommand.Seek? {
        val fromMs = decodedEndPositionMs.get()
        val pushStartedNs = android.os.SystemClock.elapsedRealtimeNanos()
        var offset = 0
        val total = sampleCount / 2
        while (offset < total) {
            currentCoroutineContext().ensureActive()
            val frames = min(MAX_FRAMES, total - offset)
            // pcm is already interleaved L/R: one bulk copy instead of 2 putFloat calls per frame.
            direct.clear()
            direct.asFloatBuffer().put(pcm, offset * 2, frames * 2)
            direct.position(0)
            direct.limit(frames * 2 * 4)
            while (!(pcmOutput.push(deck, direct, frames))) {
                currentCoroutineContext().ensureActive()
                val pending = commands.tryReceive().getOrNull()
                if (pending is DeckCommand.Seek) return pending
                delay(2)
            }
            offset += frames
            if (endMs >= fromMs) decodedEndPositionMs.set(fromMs + (endMs - fromMs) * offset / total)
        }
        if (pcmOutput.isPrototypeOutput) {
            if (decodePushWindowStartMs == 0L) decodePushWindowStartMs = android.os.SystemClock.elapsedRealtime()
            decodePushWindowNs += android.os.SystemClock.elapsedRealtimeNanos() - pushStartedNs
            decodePushWindowFrames += total
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - decodePushWindowStartMs >= 1000L) {
                com.sonicmix.AppLog.i("NewAudioEngineDecode", "deck=$deck frames=$decodePushWindowFrames pushWorkerCostMs=${decodePushWindowNs / 1_000_000.0}")
                decodePushWindowStartMs = now
                decodePushWindowNs = 0L
                decodePushWindowFrames = 0L
            }
        }
        return null
    }

    private fun intValue(f: MediaFormat, key: String, fallback: Int) =
        if (f.containsKey(key)) f.getInteger(key) else fallback

    private fun pcmEncodingName(encoding: Int): String = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> "PCM_8BIT"
        AudioFormat.ENCODING_PCM_16BIT -> "PCM_16BIT"
        AudioFormat.ENCODING_PCM_FLOAT -> "PCM_FLOAT"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM_24BIT_PACKED"
        AudioFormat.ENCODING_PCM_32BIT -> "PCM_32BIT"
        else -> "UNKNOWN"
    }

    /**
     * Stateful 32-tap windowed-sinc FIR. Trigonometric coefficients are calculated
     * once when the decoder is created, not for every output sample. This keeps
     * resampling predictable on slower devices and while both decks are active.
     */
    private class SincResampler(sourceRate: Int, outputRate: Int) {
        private val safeSourceRate = sourceRate.coerceAtLeast(1)
        private val safeOutputRate = outputRate.coerceAtLeast(1)
        // Input phase advances by source frames per output frame.
        private val ratio = safeSourceRate.toDouble() / safeOutputRate
        private val cutoff = min(1.0, safeOutputRate.toDouble() / safeSourceRate) * 0.94
        private val half = 16
        private val tapCount = half * 2
        private val coefficients = buildCoefficientTable()
        private var carry = FloatArray(half * 2)
        private var carryFrames = half
        private var phase = half.toDouble()
        private var dataScratch = FloatArray(0)
        private var outputScratch = FloatArray(0)
        private val chunk = PcmChunk()

        /**
         * A 2048-phase table with one extra endpoint allows linear interpolation
         * between adjacent fractional phases without calling sin()/cos() in process().
         */
        private fun buildCoefficientTable(): FloatArray {
            val phaseCount = PHASE_COUNT
            val table = FloatArray((phaseCount + 1) * tapCount)
            for (phaseIndex in 0..phaseCount) {
                val fraction = phaseIndex.toDouble() / phaseCount
                val row = phaseIndex * tapCount
                var norm = 0.0
                for (tapIndex in 0 until tapCount) {
                    val offset = tapIndex - half + 1
                    val d = offset - fraction
                    val x = d / half
                    val weight = if (abs(x) >= 1.0) {
                        0.0
                    } else {
                        val window = 0.5 + 0.5 * cos(PI * x)
                        val z = d * cutoff
                        val sinc = if (abs(z) < 1e-9) 1.0 else sin(PI * z) / (PI * z)
                        cutoff * sinc * window
                    }
                    table[row + tapIndex] = weight.toFloat()
                    norm += weight
                }
                if (abs(norm) > 1e-12) {
                    val inverseNorm = (1.0 / norm).toFloat()
                    for (tapIndex in 0 until tapCount) {
                        table[row + tapIndex] *= inverseNorm
                    }
                }
            }
            return table
        }

        fun process(input: FloatArray, inputSampleCount: Int, eos: Boolean, inputOffset: Int = 0): PcmChunk {
            require(inputSampleCount in 0..input.size && inputOffset in 0..inputSampleCount && inputOffset % 2 == 0)
            val inFrames = (inputSampleCount - inputOffset) / 2
            val total = carryFrames + inFrames
            val requiredDataSamples = total * 2
            if (dataScratch.size < requiredDataSamples) {
                dataScratch = FloatArray(max(requiredDataSamples, max(64, dataScratch.size * 2)))
            }
            carry.copyInto(dataScratch, 0, 0, carryFrames * 2)
            input.copyInto(dataScratch, carryFrames * 2, inputOffset, inputSampleCount)

            val maxOutputFrames = ceil((total + half).toDouble() / ratio).toInt() + 2
            val requiredOutputSamples = maxOutputFrames * 2
            if (outputScratch.size < requiredOutputSamples) {
                outputScratch = FloatArray(max(requiredOutputSamples, max(64, outputScratch.size * 2)))
            }

            var outputFrames = 0
            while (if (eos) phase < total else phase + half < total) {
                val center = floor(phase).toInt()
                val phasePosition = (phase - center) * PHASE_COUNT
                val phaseIndex = phasePosition.toInt().coerceIn(0, PHASE_COUNT - 1)
                val interpolation = phasePosition - phaseIndex
                val row0 = phaseIndex * tapCount
                val row1 = row0 + tapCount
                var l = 0.0
                var r = 0.0
                for (tapIndex in 0 until tapCount) {
                    val tap = center - half + 1 + tapIndex
                    if (tap !in 0 until total) continue
                    val coefficient = (
                        coefficients[row0 + tapIndex] * (1.0 - interpolation) +
                            coefficients[row1 + tapIndex] * interpolation
                        )
                    l += dataScratch[tap * 2] * coefficient
                    r += dataScratch[tap * 2 + 1] * coefficient
                }
                outputScratch[outputFrames * 2] = l.toFloat()
                outputScratch[outputFrames * 2 + 1] = r.toFloat()
                outputFrames++
                phase += ratio
            }

            val keepFrom = (floor(phase).toInt() - half - 1).coerceIn(0, total)
            carryFrames = total - keepFrom
            val carrySamples = carryFrames * 2
            if (carry.size < carrySamples) carry = FloatArray(max(carrySamples, carry.size * 2))
            dataScratch.copyInto(carry, 0, keepFrom * 2, total * 2)
            phase -= keepFrom

            chunk.samples = outputScratch
            chunk.sampleCount = outputFrames * 2
            return chunk
        }

        companion object {
            private const val PHASE_COUNT = 2048
        }
    }

    private class PcmChunk(var samples: FloatArray = FloatArray(0), var sampleCount: Int = 0)

    companion object {
        private const val TAG = "SonicMixDecoder"
        private const val MAX_FRAMES = 2048
        private val EMPTY_PCM = FloatArray(0)
    }
}
