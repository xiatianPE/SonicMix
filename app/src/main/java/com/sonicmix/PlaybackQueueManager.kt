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

        val bpmValues = IntArray(tracks.size) { index ->
            bpmById[tracks[index].id] ?: Int.MIN_VALUE
        }
        val used = BooleanArray(tracks.size)
        val sorted = ArrayList<Int>(tracks.size)
        sorted.add(startIndex)
        used[startIndex] = true
        var remainingCount = tracks.size - 1
        var cursor = startIndex

        while (remainingCount > 0) {
            val currentBpm = bpmValues[cursor]
            var bestIndex = -1
            var bestDistance = Int.MAX_VALUE

            for (candidate in tracks.indices) {
                if (used[candidate]) continue

                val candidateBpm = bpmValues[candidate]
                val distance = if (currentBpm == Int.MIN_VALUE || candidateBpm == Int.MIN_VALUE) {
                    if (currentBpm == Int.MIN_VALUE) candidate else Int.MAX_VALUE
                } else {
                    minOf(
                        abs(currentBpm - candidateBpm),
                        abs(currentBpm * 2 - candidateBpm),
                        abs(currentBpm - candidateBpm * 2)
                    )
                }

                if (bestIndex < 0 || distance < bestDistance ||
                    (distance == bestDistance && candidate < bestIndex)
                ) {
                    bestIndex = candidate
                    bestDistance = distance
                }
            }

            if (bestIndex < 0) break
            sorted.add(bestIndex)
            used[bestIndex] = true
            remainingCount--
            cursor = bestIndex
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
