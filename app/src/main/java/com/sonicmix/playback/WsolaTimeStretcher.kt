package com.sonicmix.playback

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Streaming stereo WSOLA time stretcher.
 *
 * speedRatio is playback speed (1.0 = original pitch and tempo). The processor
 * runs on the MediaCodec decoder worker, never on the audio output callback.
 * Its bounded search and overlap are deliberately small because it is used
 * only for the subtle tempo corrections required during an AutoMix transition.
 */
internal class WsolaTimeStretcher(sampleRate: Int) {
    private val overlapFrames = (sampleRate / 100).coerceIn(240, 600) // 10 ms
    private val windowFrames = overlapFrames * 2
    private val searchFrames = (sampleRate / 400).coerceIn(60, 180) // 2.5 ms
    private var input = FloatArray(windowFrames * 4 * CHANNELS)
    private var inputFrames = 0
    private var expectedFrame = 0
    private var lastOutputEndFrame = 0
    private val tail = FloatArray(overlapFrames * CHANNELS)
    private var hasTail = false
    private var currentSpeed = 1f

    fun reset() {
        inputFrames = 0
        expectedFrame = 0
        lastOutputEndFrame = 0
        hasTail = false
        currentSpeed = 1f
    }

    /**
     * Append one interleaved stereo PCM block and return the WSOLA output block.
     * The result may be empty while the first overlap window is being primed.
     */
    fun process(samples: FloatArray, sampleCount: Int, speedRatio: Float): FloatArray {
        val safeCount = sampleCount.coerceIn(0, samples.size - (samples.size % CHANNELS))
        if (safeCount == 0) return FloatArray(0)
        val speed = speedRatio.coerceIn(0.94f, 1.06f)

        if (abs(speed - 1f) < 0.001f && abs(currentSpeed - 1f) < 0.001f) {
            if (!hasTail) {
                if (inputFrames == 0) return samples.copyOf(safeCount)
                val bufferedSamples = inputFrames * CHANNELS
                val result = FloatArray(bufferedSamples + safeCount)
                System.arraycopy(input, 0, result, 0, bufferedSamples)
                System.arraycopy(samples, 0, result, bufferedSamples, safeCount)
                reset()
                return result
            }
            val pendingStart = max(expectedFrame, lastOutputEndFrame).coerceAtMost(inputFrames)
            val pendingFrames = (inputFrames - pendingStart).coerceAtLeast(0)
            val result = FloatArray((overlapFrames + pendingFrames) * CHANNELS + safeCount)
            System.arraycopy(tail, 0, result, 0, tail.size)
            if (pendingFrames > 0) {
                System.arraycopy(input, pendingStart * CHANNELS, result, tail.size, pendingFrames * CHANNELS)
            }
            System.arraycopy(samples, 0, result, (overlapFrames + pendingFrames) * CHANNELS, safeCount)
            reset()
            return result
        }

        append(samples, safeCount)
        if (!hasTail) {
            if (inputFrames < overlapFrames) return FloatArray(0)
            System.arraycopy(input, 0, tail, 0, tail.size)
            expectedFrame = overlapFrames
            hasTail = true
        }

        val maxIterations = (inputFrames / overlapFrames + 1).coerceAtLeast(1)
        val output = FloatArray(maxIterations * overlapFrames * CHANNELS)
        var outputFrames = 0
        while (true) {
            val low = max(0, expectedFrame - searchFrames)
            val high = min(expectedFrame + searchFrames, inputFrames - windowFrames)
            if (high < low) break

            var best = low
            var bestCorrelation = Double.NEGATIVE_INFINITY
            var candidate = low
            while (candidate <= high) {
                var correlation = 0.0
                val base = candidate * CHANNELS
                for (frame in 0 until overlapFrames) {
                    val offset = frame * CHANNELS
                    correlation += tail[offset].toDouble() * input[base + offset]
                    correlation += tail[offset + 1].toDouble() * input[base + offset + 1]
                }
                if (correlation > bestCorrelation) {
                    bestCorrelation = correlation
                    best = candidate
                }
                candidate++
            }

            val source = best * CHANNELS
            val destination = outputFrames * CHANNELS
            for (frame in 0 until overlapFrames) {
                val blend = frame.toFloat() / overlapFrames
                val offset = frame * CHANNELS
                output[destination + offset] = tail[offset] * (1f - blend) + input[source + offset] * blend
                output[destination + offset + 1] = tail[offset + 1] * (1f - blend) + input[source + offset + 1] * blend
            }
            System.arraycopy(input, (best + overlapFrames) * CHANNELS, tail, 0, tail.size)
            outputFrames += overlapFrames
            lastOutputEndFrame = best + windowFrames
            // Smooth WSOLA's analysis-hop correction across overlap windows instead of
            // applying a new 200 ms controller target as an abrupt hop-size step.
            currentSpeed += (speed - currentSpeed) * 0.25f
            if (abs(speed - currentSpeed) < 0.0005f) currentSpeed = speed
            expectedFrame = best + (overlapFrames * currentSpeed).roundToInt().coerceAtLeast(1)
        }

        compactIfNeeded()
        return if (outputFrames == 0) FloatArray(0) else output.copyOf(outputFrames * CHANNELS)
    }

    /** Drain the retained overlap and buffered tail at end-of-stream. */
    fun flush(): FloatArray {
        if (!hasTail) {
            if (inputFrames == 0) return FloatArray(0)
            val result = input.copyOf(inputFrames * CHANNELS)
            reset()
            return result
        }
        val pendingStart = max(expectedFrame, lastOutputEndFrame).coerceAtMost(inputFrames)
        val pendingFrames = (inputFrames - pendingStart).coerceAtLeast(0)
        val result = FloatArray((overlapFrames + pendingFrames) * CHANNELS)
        System.arraycopy(tail, 0, result, 0, tail.size)
        if (pendingFrames > 0) {
            System.arraycopy(input, pendingStart * CHANNELS, result, tail.size, pendingFrames * CHANNELS)
        }
        reset()
        return result
    }

    private fun append(samples: FloatArray, sampleCount: Int) {
        val frames = sampleCount / CHANNELS
        val required = (inputFrames + frames) * CHANNELS
        if (required > input.size) {
            var capacity = input.size
            while (capacity < required) capacity = (capacity * 2).coerceAtLeast(required)
            input = input.copyOf(capacity)
        }
        System.arraycopy(samples, 0, input, inputFrames * CHANNELS, frames * CHANNELS)
        inputFrames += frames
    }

    private fun compactIfNeeded() {
        if (expectedFrame <= windowFrames * 3) return
        val discard = (expectedFrame - searchFrames - windowFrames).coerceAtLeast(0)
        if (discard == 0) return
        val remaining = inputFrames - discard
        if (remaining > 0) {
            System.arraycopy(input, discard * CHANNELS, input, 0, remaining * CHANNELS)
        }
        inputFrames = remaining
        expectedFrame -= discard
        lastOutputEndFrame = (lastOutputEndFrame - discard).coerceAtLeast(0)
    }

    private companion object {
        const val CHANNELS = 2
    }
}
