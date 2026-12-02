package com.sonicmix

import com.sonicmix.library.Track
import kotlin.math.abs

/**
 * Pure queue-order calculations.
 *
 * This class deliberately does not own playback state or touch the audio engine.
 * PlaybackController remains responsible for publishing the resulting order.
 */
internal class PlaybackQueueManager {

    fun buildSmartQueue(
        tracks: List<Track>,
        bpmById: Map<Long, Int>,
        startIndex: Int
    ): List<Int> {
        if (startIndex !in tracks.indices) return emptyList()

        val remaining = tracks.indices.filter { it != startIndex }.toMutableList()
        val sorted = mutableListOf(startIndex)
        var cursor = startIndex

        while (remaining.isNotEmpty()) {
            val currentBpm = bpmById[tracks[cursor].id]
            val next = if (currentBpm == null) {
                remaining.minOrNull()!!
            } else {
                remaining.minWithOrNull(
                    compareBy<Int> { candidate ->
                        val candidateBpm = bpmById[tracks[candidate].id]
                        if (candidateBpm == null) Int.MAX_VALUE
                        else minOf(
                            abs(currentBpm - candidateBpm),
                            abs(currentBpm * 2 - candidateBpm),
                            abs(currentBpm - candidateBpm * 2)
                        )
                    }.thenBy { it }
                )!!
            }
            sorted += next
            remaining.remove(next)
            cursor = next
        }

        return sorted
    }

    fun nextTrackIndex(
        trackCount: Int,
        queueOrder: List<Int>,
        currentIndex: Int
    ): Int? {
        if (trackCount <= 0) return null
        val order = if (queueOrder.isEmpty()) (0 until trackCount).toList() else queueOrder
        val position = order.indexOf(currentIndex)
        return if (position < 0) order.firstOrNull() else order[(position + 1) % order.size]
    }

    fun previousTrackIndex(
        trackCount: Int,
        queueOrder: List<Int>,
        currentIndex: Int
    ): Int? {
        if (trackCount <= 0) return null
        val order = if (queueOrder.isEmpty()) (0 until trackCount).toList() else queueOrder
        val position = order.indexOf(currentIndex)
        return if (position < 0) order.firstOrNull() else order[(position - 1 + order.size) % order.size]
    }
}
