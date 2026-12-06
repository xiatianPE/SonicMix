package com.sonicmix.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import com.sonicmix.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Pull-driven AudioTrack backend, driven by its own audio-priority worker. */
class AudioTrackOutput(
    private val sampleRate: Int,
    private val framesPerWrite: Int = 512
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val failureCode = AtomicInteger(0)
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

    init {
        require(sampleRate > 0)
        check(track.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack initialization failed" }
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
        while (running.get()) {
            pcm.clear()
            if (!NewAudioEngineNative.pull(pcm, framesPerWrite)) {
                failureCode.compareAndSet(0, -1)
                running.set(false)
                break
            }
            pcm.position(0)
            pcm.limit(framesPerWrite * 2 * Float.SIZE_BYTES)
            while (running.get() && pcm.hasRemaining()) {
                val written = track.write(pcm, pcm.remaining(), AudioTrack.WRITE_BLOCKING)
                if (written <= 0) {
                    failureCode.compareAndSet(0, written)
                    running.set(false)
                    break
                }
            }
        }
    }

    fun pause() {
        running.set(false)
        runCatching { track.pause() }
        worker?.let { thread ->
            if (thread !== Thread.currentThread()) runCatching { thread.join(500) }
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
