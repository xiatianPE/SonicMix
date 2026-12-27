package com.sonicmix

import com.sonicmix.library.PlaylistTransitions
import com.sonicmix.library.TransitionStyle
import com.sonicmix.ui.Favorites
import com.sonicmix.playback.AnalysisCoordinator
import android.content.Context
import android.database.ContentObserver
import android.media.MediaScannerConnection
import android.provider.MediaStore
import java.io.File
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.*
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.sonicmix.audio.AudioTuning
import com.sonicmix.audio.PlaybackAudioRouter
import com.sonicmix.library.MusicScanner
import com.sonicmix.library.MusicArchiver
import com.sonicmix.library.MusicLibraryStore
import com.sonicmix.library.Track
import com.sonicmix.library.TrackBeatAnalysis
import com.sonicmix.library.ChorusCandidate
import com.sonicmix.library.ChorusToChorusAnalyzer
import java.util.concurrent.ConcurrentHashMap
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsSourceMode
import com.sonicmix.library.VocalEnd
import com.sonicmix.library.VocalDetector
import com.sonicmix.playback.MediaCodecDeck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.roundToInt
import kotlin.math.pow

internal fun PlaybackController.refreshQueueSnapshots() {
    queueSnapshot = queueOrder.toList()
    queueTracksSnapshot = queueSnapshot.mapNotNull { tracksSnapshot.getOrNull(it) }
}

internal fun PlaybackController.selectTrackImpl(index: Int) {
    if (index !in tracks.indices) return
    isPlaylistQueue = false
    playlistQueueSource.clear()
    rebuildQueueFrom(index, tracks.indices.toList(), preservePlayed = false)
    playIndex(index)
}

internal fun PlaybackController.playPlaylistImpl(indices: List<Int>) {
    val valid = indices.distinct().filter { it in tracks.indices }
    if (valid.isEmpty()) {
        status = "这个播放列表还没有可播放的歌曲"
        return
    }
    isPlaylistQueue = true
    playlistQueueSource.clear()
    playlistQueueSource.addAll(valid)
    rebuildQueueFrom(valid.first(), valid, preservePlayed = false)
    playIndex(valid.first(), "playlist")
}

internal fun PlaybackController.setPlaybackModeImpl(mode: PlaybackMode) {
    if (playbackMode == mode) return
    // Do not let a mode change reorder the incoming track underneath an active crossfade.
    if (isMixing) finishMix()
    val preparationToCancel = mixPreparationJob
    if (mixPreparing) {
        mixPreparationGeneration++
        preparationToCancel?.cancel()
        mixPreparationJob = null
        mixPreparing = false
        deck(mixTargetDeck).setTimeStretchRatio(1f)
    }
    smartQueueGeneration++
    smartQueueDebounceJob?.cancel()
    smartQueueDebounceJob = null
    playbackMode = mode
    if (currentIndex in tracks.indices) {
        val sourceOrder = if (isPlaylistQueue) {
            playlistQueueSource.ifEmpty { queueOrder.toList() }
        } else tracks.indices.toList()
        rebuildQueueFrom(currentIndex, sourceOrder, preservePlayed = true)
    } else if (tracks.isNotEmpty()) {
        rebuildQueueFrom(tracks.indices.first(), tracks.indices.toList(), preservePlayed = false)
    }
    if (isPlaying && mode != PlaybackMode.REPEAT_ONE) {
        loadUpcoming()
    } else if (mode == PlaybackMode.REPEAT_ONE) {
        val otherDeck = 1 - activeDeck
        deck(otherDeck).stop()
        deck(otherDeck).setTimeStretchRatio(1f)
        audioEngine.setCrossfade(0f, false)
        audioEngine.setDeckGain(activeDeck, 1f)
        audioEngine.setDeckGain(otherDeck, 0f)
    }
    status = when (mode) {
        PlaybackMode.SEQUENTIAL -> "已切换为顺序播放 · 本轮歌曲不会重复"
        PlaybackMode.REPEAT_ONE -> "单曲循环已开启 · 当前歌曲结束后重新播放"
        PlaybackMode.SHUFFLE -> "已切换为随机播放 · 本轮歌曲不会重复"
        PlaybackMode.SMART_DJ -> "智能 DJ 已开启 · 按 BPM 安排未播放歌曲"
    }
    saveSession()
    publishPlayerState()
    if (mode == PlaybackMode.SMART_DJ && currentIndex in tracks.indices) rebuildSmartQueue(currentIndex)
}

/** 点播队列中的某一首：不重建队列，只移动当前位置。 */
internal fun PlaybackController.playQueueItemImpl(index: Int) {
    if (index !in tracks.indices || index !in queueOrder) return
    playIndex(index, "queue-select")
}

/** 拖动排序：位置均为 queueOrder 内的下标，只允许调整“当前曲目之后”的待播部分。 */
internal fun PlaybackController.moveQueueItemImpl(fromPosition: Int, toPosition: Int) {
    val current = queueOrder.indexOf(currentIndex)
    if (current < 0 || fromPosition == toPosition) return
    if (fromPosition <= current || toPosition <= current) return
    if (fromPosition !in queueOrder.indices || toPosition !in queueOrder.indices) return
    // 正在过渡 / 准备过渡时，下一首已经装载，不能再换掉它
    if ((isMixing || mixPreparing) &&
        (fromPosition == current + 1 || toPosition == current + 1)
    ) return
    val item = queueOrder.removeAt(fromPosition)
    queueOrder.add(toPosition, item)
    refreshQueueSnapshots()
    if (isPlaying && playbackMode != PlaybackMode.REPEAT_ONE) loadUpcoming()
    saveSession()
    publishPlayerState()
}

/** 清除当前曲目之后的所有待播歌曲；已播放的和正在播放的保留。 */
internal fun PlaybackController.clearUpcomingQueueImpl() {
    val current = queueOrder.indexOf(currentIndex)
    if (current < 0 || current >= queueOrder.lastIndex) return
    if (isMixing) {
        status = "正在过渡，结束后再清除队列"
        publishPlayerState()
        return
    }
    val preparationToCancel = mixPreparationJob
    if (mixPreparing) {
        mixPreparationGeneration++
        preparationToCancel?.cancel()
        mixPreparationJob = null
        mixPreparing = false
        deck(mixTargetDeck).setTimeStretchRatio(1f)
    }
    smartQueueGeneration++
    smartQueueDebounceJob?.cancel()
    smartQueueDebounceJob = null
    while (queueOrder.size > current + 1) queueOrder.removeAt(queueOrder.lastIndex)
    pinnedNext.clear()
    // 已经预载到另一副碟的下一首作废
    val otherDeck = 1 - activeDeck
    deck(otherDeck).stop()
    deck(otherDeck).setTimeStretchRatio(1f)
    audioEngine.setCrossfade(0f, false)
    audioEngine.setDeckGain(activeDeck, 1f)
    audioEngine.setDeckGain(otherDeck, 0f)
    refreshQueueSnapshots()
    status = "已清除待播队列"
    saveSession()
    publishPlayerState()
}

internal fun PlaybackController.enqueue(trackId: Long, next: Boolean) {
    val index = tracks.indexOfFirst { it.id == trackId }
    if (index < 0) return
    if (currentIndex !in tracks.indices) {
        playPlaylist(listOf(index))
        return
    }
    if (index == currentIndex) {
        status = "这首歌正在播放"
        publishPlayerState()
        return
    }
    if (isMixing) {
        status = "正在过渡，稍后再试"
        publishPlayerState()
        return
    }
    dropPreparedNext()
    queueOrder.remove(index)
    pinnedNext.remove(index)
    if (next) {
        queueOrder.add(queueOrder.indexOf(currentIndex) + 1, index)
        pinnedNext.add(0, index)
    } else {
        queueOrder.add(index)
    }
    if (isPlaylistQueue && index !in playlistQueueSource) playlistQueueSource.add(index)
    refreshQueueSnapshots()
    if (isPlaying && playbackMode != PlaybackMode.REPEAT_ONE) loadUpcoming()
    status = if (next) "下一首播放：${tracks[index].title}" else "已加入队列末尾：${tracks[index].title}"
    saveSession()
    publishPlayerState()
}

internal fun PlaybackController.applyPinnedNext() {
    val current = queueOrder.indexOf(currentIndex)
    if (current < 0) return
    val played = queueOrder.take(current + 1).toSet()
    pinnedNext.removeAll { it in played }
    val pinned = pinnedNext.filter { it in queueOrder }
    queueOrder.removeAll(pinned.toSet())
    queueOrder.addAll(current + 1, pinned)
}

/** 队列即将改变：取消正在准备的过渡，作废已预载的下一首。 */
internal fun PlaybackController.dropPreparedNext() {
    if (mixPreparing) {
        mixPreparationGeneration++
        mixPreparationJob?.cancel()
        mixPreparationJob = null
        mixPreparing = false
    }
    smartQueueGeneration++
    smartQueueDebounceJob?.cancel()
    smartQueueDebounceJob = null
    val otherDeck = 1 - activeDeck
    deck(otherDeck).stop()
    deck(otherDeck).setTimeStretchRatio(1f)
    audioEngine.setCrossfade(0f, false)
    audioEngine.setDeckGain(activeDeck, 1f)
    audioEngine.setDeckGain(otherDeck, 0f)
}

/** Preserve the already-played prefix; only reorder the unplayed tail. */
internal fun PlaybackController.rebuildQueueFrom(startIndex: Int, candidates: List<Int>, preservePlayed: Boolean) {
    if (startIndex !in tracks.indices) return
    val currentPosition = if (preservePlayed) queueOrder.indexOf(currentIndex) else -1
    val playedPrefix = if (currentPosition > 0) queueOrder.take(currentPosition).distinct() else emptyList()
    val excluded = playedPrefix.toSet() + startIndex
    val remaining = candidates.distinct().filter { it in tracks.indices && it !in excluded }
    val future = when (playbackMode) {
        PlaybackMode.SEQUENTIAL, PlaybackMode.REPEAT_ONE -> remaining
        PlaybackMode.SHUFFLE -> remaining.shuffled()
        PlaybackMode.SMART_DJ -> queueManager.buildSmartQueue(
            tracks.toList(), bpmById.toMap(), startIndex, playedPrefix.toSet(), candidates
        ).drop(1)
    }
    queueOrder.clear()
    queueOrder.addAll((playedPrefix + startIndex + future).distinct())
    if (preservePlayed) applyPinnedNext() else pinnedNext.clear()
    refreshQueueSnapshots()
}

internal fun PlaybackController.rebuildSmartQueue(startIndex: Int, debounceMs: Long = 0L) {
    if (playbackMode != PlaybackMode.SMART_DJ || startIndex !in tracks.indices) return
    smartQueueDebounceJob?.cancel()
    val generation = ++smartQueueGeneration
    val queueBefore = queueOrder.toList()
    val currentPosition = queueBefore.indexOf(startIndex)
    val playedPrefix = if (currentPosition > 0) queueBefore.take(currentPosition).distinct() else emptyList()
    val candidates = if (isPlaylistQueue) {
        playlistQueueSource.ifEmpty { queueBefore }
    } else tracks.indices.toList()
    smartQueueDebounceJob = activityScope.launch {
        if (debounceMs > 0L) delay(debounceMs)
        if (generation != smartQueueGeneration || playbackMode != PlaybackMode.SMART_DJ) return@launch
        val trackSnapshot = tracks.toList()
        val bpmSnapshot = bpmById.toMap()
        val sorted = withContext(Dispatchers.Default) {
            queueManager.buildSmartQueue(trackSnapshot, bpmSnapshot, startIndex, playedPrefix.toSet(), candidates)
        }
        if (generation != smartQueueGeneration || playbackMode != PlaybackMode.SMART_DJ || sorted.isEmpty()) return@launch
        val previousNextId = nextTrackIndex()?.let { tracks.getOrNull(it)?.id }
        queueOrder.clear()
        queueOrder.addAll((playedPrefix + sorted).distinct())
        applyPinnedNext()
        refreshQueueSnapshots()
        val updatedNextId = nextTrackIndex()?.let { tracks.getOrNull(it)?.id }
        if (isPlaying && previousNextId != updatedNextId) loadUpcoming()
        smartQueueDebounceJob = null
        saveSession()
        publishPlayerState()
    }
}

internal fun PlaybackController.nextTrackIndex(): Int? =
    queueManager.nextTrackIndex(tracks.size, queueOrder, currentIndex)

internal fun PlaybackController.previousTrackIndex(): Int? =
    queueManager.previousTrackIndex(tracks.size, queueOrder, currentIndex)
