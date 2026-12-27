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

internal fun PlaybackController.analyzeBpmImpl() {
    val snapshot = tracksSnapshot.ifEmpty { tracks.toList() }
    if (snapshot.isEmpty()) {
        status = "曲库为空 · 请先扫描音乐"
        publishPlayerState()
        return
    }
    if (bpmAnalysisRunning) {
        status = "BPM 分析正在进行"
        publishPlayerState()
        return
    }
    status = "正在重新分析 ${snapshot.size} 首歌曲的 BPM…"
    analysisCoordinator.scheduleBpmAnalysis(snapshot, forceReanalyze = true)
}

internal fun PlaybackController.archiveMusicImpl(destinationTreeUri: String) {
    if (archiveJob?.isActive == true) {
        status = "歌曲归档正在进行"
        publishPlayerState()
        return
    }
    val snapshot = tracksSnapshot.ifEmpty { tracks.toList() }
    if (snapshot.isEmpty()) {
        status = "曲库为空 · 请先扫描音乐"
        publishPlayerState()
        return
    }
    archiveJob = activityScope.launch {
        try {
            status = "正在整理归档目录…"
            publishPlayerState()
            val result = withContext(Dispatchers.IO) {
                val archivePreferences = ctx.getSharedPreferences(
                    "sonicmix_library_settings", Context.MODE_PRIVATE
                )
                val excludeRecordings = archivePreferences.getBoolean("archive_exclude_system_recordings", true)
                val categoryMode = archivePreferences.getString("archive_category_mode", MusicArchiver.CATEGORY_GENRE)
                    ?: MusicArchiver.CATEGORY_GENRE
                MusicArchiver.archive(
                    ctx, snapshot, Uri.parse(destinationTreeUri),
                    excludeSystemRecordings = excludeRecordings,
                    categoryMode = categoryMode,
                    onProgress = { completed, total ->
                        val updateInterval = (total / 100).coerceAtLeast(1)
                        if (completed == total || completed % updateInterval == 0) {
                            activityScope.launch(Dispatchers.Main.immediate) {
                                status = "正在分类歌曲 · $completed/$total"
                                publishPlayerState()
                            }
                        }
                    }
                )
            }
            result.destinationPath?.let { destinationPath ->
                val preferences = ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
                val configuredFolders = preferences.getStringSet("scan_folders", emptySet()).orEmpty()
                // An empty set means "scan everything"; do not turn that into a
                // destination-only restriction after the first archive operation.
                if (configuredFolders.isNotEmpty()) {
                    val folders = configuredFolders.toMutableSet()
                    folders += destinationPath.trimEnd('/') + "/"
                    preferences.edit().putStringSet("scan_folders", folders).apply()
                }
            }
            status = buildString {
                append("归档完成 · 已移动 ${result.moved} 首 · 跳过 ${result.skipped} 首")
                if (result.alreadyInPlace > 0) append(" · 原本已归位 ${result.alreadyInPlace} 首")
                if (result.renamed > 0) append(" · 重名改名 ${result.renamed} 首")
                result.errors.firstOrNull()?.let { append(" · ").append(it) }
            }
            publishPlayerState()
            if (result.moved > 0) {
                delay(800L)
                scanMusic()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e("SonicMixArchive", "Music archive failed", error)
            status = "归档失败 · 原文件已保留：${error.message ?: error.javaClass.simpleName}"
            publishPlayerState()
        } finally {
            if (archiveJob === currentCoroutineContext()[Job]) archiveJob = null
        }
    }
}

internal fun PlaybackController.refreshLibraryImpl() {
    // 合并短时间内的多次通知
    handler.removeCallbacks(refreshRunnable)
    handler.postDelayed(refreshRunnable, 1_500L)
}

internal fun PlaybackController.hiddenIds(): Set<String> =
    ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
        .getStringSet("removed_ids", emptySet()).orEmpty()

internal fun PlaybackController.syncLibrary() {
    if (scanJob != null || refreshJob?.isActive == true || isMixing || pendingPlayRequest != null ||
        routeRestartInFlight || outputDeckRebuildInFlight
    ) {
        refreshLibrary()
        return
    }
    val before = tracksSnapshot
    if (!runCatching { libraryStore.hasSnapshot() }.getOrDefault(false)) return
    refreshJob = activityScope.launch {
        try {
            val found = withContext(Dispatchers.IO) {
                // 有些编辑器改完标签不通知系统：文件时间对不上的，让系统重新读取（完成后会再触发同步）
                val stale = before.filter {
                    val modified = File(it.filePath).lastModified() / 1000L
                    modified > 0L && modified != it.modifiedTimeSec &&
                        rescanRequested.add("${it.filePath}|$modified")
                }.map { it.filePath }
                if (stale.isNotEmpty()) {
                    MediaScannerConnection.scanFile(ctx, stale.toTypedArray(), null, null)
                }
                val hidden = hiddenIds()
                MusicScanner.scan(ctx).filterNot { it.id.toString() in hidden }
            }
            // 查不到任何歌曲时（权限被收回、存储未挂载）保留原曲库
            if (found.isEmpty() || found == before) return@launch
            if (before !== tracksSnapshot || scanJob != null || isMixing || pendingPlayRequest != null ||
                routeRestartInFlight || outputDeckRebuildInFlight
            ) {
                refreshLibrary()
                return@launch
            }
            applyLibraryUpdate(found)
            val snapshot = tracksSnapshot
            withContext(Dispatchers.IO) { libraryStore.replace(snapshot) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e("SonicMixLibrary", "library sync failed", error)
        }
    }
}

/** 按曲目 ID 把队列和当前曲目映射到新列表上，播放不中断。 */
internal fun PlaybackController.applyLibraryUpdate(found: List<Track>) {
    val old = tracks.toList()
    val current = old.getOrNull(currentIndex)
    // 正在播放的曲目即使查不到了，也先保留到下次同步
    val updated = if (current != null && found.none { it.id == current.id }) found + current else found
    val newIndex = updated.indices.associateBy { updated[it].id }
    fun remap(list: List<Int>) = list.mapNotNull { i -> old.getOrNull(i)?.let { newIndex[it.id] } }
    val oldIds = old.map { it.id }.toSet()
    val added = updated.indices.filter { updated[it].id !in oldIds }
    val source = remap(playlistQueueSource.toList())
    val queue = remap(queueOrder.toList()) + if (source.isEmpty()) added else emptyList()
    val pinned = remap(pinnedNext.toList())

    dropPreparedNext()
    mixLabelIndex = -1
    tracks.clear()
    tracks.addAll(updated)
    tracksSnapshot = updated.toList()
    queueOrder.clear()
    queueOrder.addAll(queue.distinct())
    playlistQueueSource.clear()
    playlistQueueSource.addAll(source)
    pinnedNext.clear()
    pinnedNext.addAll(pinned)
    currentIndex = current?.let { newIndex[it.id] } ?: -1
    refreshQueueSnapshots()

    val oldFiles = old.map { it.bpmCacheKey() }.toSet()
    if (updated.size != old.size || updated.any { it.bpmCacheKey() !in oldFiles }) {
        analysisCoordinator.scheduleBpmAnalysis(updated)
        analysisCoordinator.scheduleLoudnessAnalysis(updated)
    }
    val now = tracks.getOrNull(currentIndex)
    if (now != null && now != current) loadArtwork(now)
    if (isPlaying && playbackMode != PlaybackMode.REPEAT_ONE) loadUpcoming()
    saveSession()
    syncMedia(forceState = true)
    publishPlayerState()
}

internal fun PlaybackController.scanMusicImpl() {
    scanJob?.cancel()
    refreshJob?.cancel()
    // 手动扫描会把移除过的歌曲重新找回来
    ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE)
        .edit().remove("removed_ids").apply()
    status = "正在扫描曲库…"
    scanJob = activityScope.launch {
        val scanStartedAt = SystemClock.elapsedRealtime()
        try {
            val previous = tracksSnapshot.toList()
            val found = withContext(Dispatchers.IO) { MusicScanner.scan(ctx) }
            currentCoroutineContext().ensureActive()
            // Persist first and propagate database failures: never publish an unpersisted scan as successful.
            withContext(Dispatchers.IO) { libraryStore.replace(found) }
            currentCoroutineContext().ensureActive()
            val previousPaths = previous.map { it.filePath }.toSet()
            val foundPaths = found.map { it.filePath }.toSet()
            val addedCount = (foundPaths - previousPaths).size
            val removedCount = (previousPaths - foundPaths).size
            val scanDurationMs = (SystemClock.elapsedRealtime() - scanStartedAt).coerceAtLeast(0L)
            ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE).edit()
                .putLong("last_scan_at", System.currentTimeMillis())
                .putLong("last_scan_duration_ms", scanDurationMs)
                .putInt("last_scan_count", found.size)
                .putInt("last_scan_added", addedCount)
                .putInt("last_scan_removed", removedCount)
                .apply()

            // Publish one complete scan result only after the latest scan succeeds.
            tracks.clear()
            tracks.addAll(found)
            tracksSnapshot = found.toList()
            queueOrder.clear()
            queueOrder.addAll(found.indices)
            playlistQueueSource.clear()
            pinnedNext.clear()
            refreshQueueSnapshots()
            bpmById.clear()
            bpmAnalyzing.clear()
            beatAnalysisById.clear()
            analysisCoordinator.refreshBpmSnapshots()
            analysisCoordinator.scheduleBpmAnalysis(found)
            analysisCoordinator.scheduleLoudnessAnalysis(found)
            sessionRestorer.restoreSessionAfterScan()
            status = if (found.isEmpty()) {
                "当前扫描条件下没有找到音乐"
            } else {
                "找到 ${found.size} 首歌曲（已去重）" +
                    if (loudnessTotal > 0) "，正在分析 $loudnessTotal 首的音量" else "，音量已就绪"
            }
            publishPlayerState()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e("SonicMixLibrary", "Music scan failed", error)
            status = "扫描失败，已保留原曲库：${error.message ?: error.javaClass.simpleName}"
        } finally {
            if (scanJob === currentCoroutineContext()[Job]) scanJob = null
        }
    }
}

internal fun PlaybackController.removeTrackImpl(trackId: Long) {
    // 切换输出设备期间有异步任务按下标持有曲目，等它结束再移除
    if (routeRestartInFlight || outputDeckRebuildInFlight) {
        handler.postDelayed({ removeTrack(trackId) }, 300L)
        return
    }
    if (isMixing) finishMix()
    val removed = tracks.indexOfFirst { it.id == trackId }
    if (removed < 0) return
    ctx.getSharedPreferences("sonicmix_library_settings", Context.MODE_PRIVATE).edit()
        .putStringSet("removed_ids", hiddenIds() + trackId.toString()).apply()
    val removingCurrent = removed == currentIndex
    val wasPlaying = isPlaying || pendingResumePlayback
    val nextId = if (removingCurrent) nextTrackIndex()?.let { tracks.getOrNull(it)?.id } else null
    dropPreparedNext()
    mixLabelIndex = -1
    if (removingCurrent) {
        playRequestId++
        seekRequestId++
        resumeRequestId++
        pendingPlayRequest = null
        pendingResumePlayback = false
        isPlaying = false
        lastClock = 0L
        audioEngine.setPaused(true)
        deck(activeDeck).stop()
        currentIndex = -1
        positionMs = 0L
        positionBaseMs = 0L
        deckBPositionMs = 0L
    }
    deckTrackIds[0] = null
    deckTrackIds[1] = null

    fun shift(i: Int) = if (i > removed) i - 1 else i
    fun remap(list: List<Int>) = list.filter { it != removed }.map { shift(it) }
    val queue = remap(queueOrder.toList())
    val source = remap(playlistQueueSource.toList())
    val pinned = remap(pinnedNext.toList())
    val newCurrent = if (currentIndex >= 0) shift(currentIndex) else -1
    pendingPlayRequest = pendingPlayRequest?.takeIf { it.index != removed }
        ?.let { it.copy(index = shift(it.index)) }

    tracks.removeAt(removed)
    tracksSnapshot = tracks.toList()
    queueOrder.clear()
    queueOrder.addAll(queue)
    playlistQueueSource.clear()
    playlistQueueSource.addAll(source)
    pinnedNext.clear()
    pinnedNext.addAll(pinned)
    currentIndex = newCurrent
    refreshQueueSnapshots()

    val snapshot = tracksSnapshot
    activityScope.launch(Dispatchers.IO) {
        runCatching { libraryStore.replace(snapshot) }
            .onFailure { Log.e("SonicMixLibrary", "remove track failed", it) }
    }
    val next = nextId?.let { id -> tracks.indexOfFirst { it.id == id } } ?: -1
    if (removingCurrent && next >= 0) {
        playIndex(next, "removed-current", startPaused = !wasPlaying)
    } else if (isPlaying && playbackMode != PlaybackMode.REPEAT_ONE) {
        loadUpcoming()
    }
    saveSession()
    syncMedia(forceState = true)
    publishPlayerState()
}
