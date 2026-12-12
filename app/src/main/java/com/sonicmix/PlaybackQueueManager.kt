package com.sonicmix

import com.sonicmix.library.Track
import kotlin.math.abs

/** Pure queue-order calculations. A queue is one pass; navigation never wraps. */
internal class PlaybackQueueManager {
    fun buildSmartQueue(
        tracks: List<Track>,
        bpmById: Map<Long, Int>,
        startIndex: Int,
        excludedIndices: Set<Int> = emptySet(),
        candidateIndices: List<Int> = tracks.indices.toList()
    ): List<Int> {
        if (startIndex !in tracks.indices || startIndex in excludedIndices) return emptyList()
        val remaining = candidateIndices.asSequence()
            .filter { it in tracks.indices && it != startIndex && it !in excludedIndices }
            .distinct().toMutableSet()
        val bpm = IntArray(tracks.size) { bpmById[tracks[it].id] ?: Int.MIN_VALUE }
        val result = arrayListOf(startIndex)
        var cursor = startIndex
        while (remaining.isNotEmpty()) {
            val currentBpm = bpm[cursor]
            var best = -1
            var bestDistance = Int.MAX_VALUE
            for (candidate in remaining) {
                val candidateBpm = bpm[candidate]
                val distance = if (currentBpm == Int.MIN_VALUE || candidateBpm == Int.MIN_VALUE) {
                    if (currentBpm == Int.MIN_VALUE) candidate else Int.MAX_VALUE
                } else minOf(abs(currentBpm - candidateBpm), abs(currentBpm * 2 - candidateBpm), abs(currentBpm - candidateBpm * 2))
                if (best < 0 || distance < bestDistance || (distance == bestDistance && candidate < best)) {
                    best = candidate
                    bestDistance = distance
                }
            }
            if (best < 0) break
            result.add(best)
            remaining.remove(best)
            cursor = best
        }
        return result
    }

    fun nextTrackIndex(trackCount: Int, queueOrder: List<Int>, currentIndex: Int): Int? {
        if (trackCount <= 0) return null
        val order = queueOrder.filter { it in 0 until trackCount }.distinct()
            .ifEmpty { (0 until trackCount).toList() }
        val position = order.indexOf(currentIndex)
        // A stale queue must never restart from its first item: that silently
        // replays tracks and breaks the one-pass guarantee.
        if (position < 0) return null
        return order.getOrNull(position + 1)
    }

    fun previousTrackIndex(trackCount: Int, queueOrder: List<Int>, currentIndex: Int): Int? {
        if (trackCount <= 0) return null
        val order = queueOrder.filter { it in 0 until trackCount }.distinct()
            .ifEmpty { (0 until trackCount).toList() }
        val position = order.indexOf(currentIndex)
        if (position <= 0) return null
        return order[position - 1]
    }
}
