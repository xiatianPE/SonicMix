package com.sonicmix.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.content.Context
import android.os.Process
import com.sonicmix.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Pull-driven AudioTrack backend, driven by its own audio-priority worker. */
class AudioTrackOutput(
    private val sampleRate: Int,
    context: Context,
    preferredDeviceId: Int = -1,
    private val framesPerWrite: Int = 512
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val failureCode = AtomicInteger(0)
    private val framesWritten = AtomicLong(0)
    private val minBytes = AudioTrack.getMinBufferSize(
        sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT
    ).coerceAtLeast(framesPerWrite * 2 * Float.SIZE_BYTES)

    private val track = AudioTrack.Builder()
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        )
        .setAudioFormat(
            AudioFormat.Builder().setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build()
        )
        .setBufferSizeInBytes(maxOf(minBytes * 2, framesPerWrite * 2 * Float.SIZE_BYTES))
        .setTransferMode(AudioTrack.MODE_STREAM).build()

    private val pcm = ByteBuffer.allocateDirect(framesPerWrite * 2 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())

    @Volatile private var worker: Thread? = null
    val isRunning: Boolean get() = running.get() && worker?.isAlive == true
    val actualSampleRate: Int get() = track.sampleRate
    val bufferSizeInFrames: Int get() = track.bufferSizeInFrames
    val underrunCount: Int get() = track.underrunCount
    val routedDeviceId: Int get() = runCatching { track.routedDevice?.id ?: -1 }.getOrDefault(-1)

    /** Frames handed to the track that have not been played yet (for position compensation). */
    fun latencyFrames(): Int {
        val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
        val queued = ((framesWritten.get() and 0xFFFFFFFFL) - head) and 0xFFFFFFFFL
        val capacity = track.bufferSizeInFrames.toLong()
        return if (queued > capacity * 2) 0 else minOf(queued, capacity).toInt()
    }

    init {
        require(sampleRate > 0)
        check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack initialization failed" }
        if (preferredDeviceId >= 0) {
            val manager = context.getSystemService(AudioManager::class.java)
            val device = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.id == preferredDeviceId && it.isSink }
                ?: error("Requested output device $preferredDeviceId is unavailable")
            check(track.setPreferredDevice(device)) { "AudioTrack rejected output device $preferredDeviceId" }
        }
    }

    fun start(): Boolean {
        if (released.get()) return false
        if (!running.compareAndSet(false, true)) return true
        return runCatching {
            val previous = worker
            if (previous?.isAlive == true) {
                previous.join(500)
                check(!previous.isAlive) { "Previous AudioTrack worker is still active" }
            }
            track.play()
            Thread(::writeLoop, "SonicMix-AudioTrack").also {
                worker = it
                it.start()
            }
            true
        }.getOrElse {
            running.set(false)
            AppLog.e("AudioTrackOutput", "start failed: ${it.message}")
            false
        }
    }

    private fun writeLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        try {
            while (running.get()) {
                pcm.clear()
                if (!NewAudioEngineNative.pull(pcm, framesPerWrite)) {
                    failureCode.compareAndSet(0, -1)
                    break
                }
                pcm.position(0)
                pcm.limit(framesPerWrite * 2 * Float.SIZE_BYTES)
                while (running.get() && pcm.hasRemaining()) {
                    val written = track.write(pcm, pcm.remaining(), AudioTrack.WRITE_BLOCKING)
                    if (written <= 0) {
                        failureCode.compareAndSet(0, written)
                        break
                    }
                    framesWritten.addAndGet((written / (2 * Float.SIZE_BYTES)).toLong())
                }
            }
        } catch (_: Throwable) {
            // Route teardown can race a blocking write. Treat platform exceptions as
            // a recoverable backend failure instead of letting the worker crash the process.
            failureCode.compareAndSet(0, -2)
        } finally {
            running.set(false)
        }
    }

    fun pause() {
        running.set(false)
        // The writer is normally parked inside a blocking write() on a full buffer; a paused
        // track never drains, so flush to release it instead of waiting out the join timeout.
        runCatching { track.pause(); track.flush() }
        worker?.let { thread ->
            if (thread !== Thread.currentThread()) {
                runCatching { thread.join(1_000) }
                if (thread.isAlive) {
                    thread.interrupt()
                    runCatching { track.stop() }
                    runCatching { thread.join(1_000) }
                }
            }
        }
    }

    override fun close() {
        if (!released.compareAndSet(false, true)) return
        pause()
        runCatching { track.flush(); track.release() }
        val failure = failureCode.get()
        if (failure != 0) AppLog.e("AudioTrackOutput", "worker stopped with error=$failure")
    }
}
