package com.sonicmix.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlin.math.abs

@Stable
internal class SeekState {
    var isDragging by mutableStateOf(false)
        private set
    var dragProgress by mutableFloatStateOf(0f)
        private set
    var pendingSeekTarget by mutableStateOf<Float?>(null)
        private set

    fun onValueChange(value: Float) {
        if (!isDragging) {
            pendingSeekTarget = null
            isDragging = true
        }
        dragProgress = value
    }

    fun finish(durationMs: Long, onSeek: (Long) -> Unit) {
        val target = dragProgress.coerceIn(0f, 1f)
        pendingSeekTarget = target
        onSeek((target * durationMs).toLong().coerceIn(0L, durationMs.coerceAtLeast(0L)))
        isDragging = false
    }

    fun displayProgress(playerProgress: Float): Float = when {
        isDragging -> dragProgress
        pendingSeekTarget != null -> pendingSeekTarget!!
        else -> playerProgress
    }

    fun displayedPosition(durationMs: Long, playerPositionMs: Long): Long {
        if (isDragging) return (dragProgress * durationMs).toLong()
        val progress = if (durationMs > 0L) {
            (playerPositionMs.toFloat() / durationMs).coerceIn(0f, 1f)
        } else 0f
        return (displayProgress(progress) * durationMs).toLong()
    }

    fun clearPendingTarget() {
        pendingSeekTarget = null
    }
}

@Composable
internal fun rememberSeekState(
    trackId: Long,
    positionMs: () -> Long,
    durationMs: Long,
): SeekState {
    val state = remember(trackId) { SeekState() }
    val playerPosition = positionMs()
    val playerProgress = if (durationMs > 0L) {
        (playerPosition.toFloat() / durationMs).coerceIn(0f, 1f)
    } else 0f
    val latestPlayerProgress by rememberUpdatedState(playerProgress)

    LaunchedEffect(state.pendingSeekTarget) {
        val target = state.pendingSeekTarget ?: return@LaunchedEffect
        if (abs(latestPlayerProgress - target) < 0.01f) {
            state.clearPendingTarget()
            return@LaunchedEffect
        }
        delay(500L)
        state.clearPendingTarget()
    }
    return state
}
