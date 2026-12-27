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

/**
 * Apply extra gain compensation when the opened Oboe stream is actually routed
 * to a headphone-class output (Bluetooth, wired headphones/headset, USB headset).
 * These routes are capped by Android's safe-volume limit and drive low-impedance
 * loads, so they sound quieter than the built-in speaker at the same level.
 * The engine's look-ahead limiter protects against clipping. Unknown/unmatched
 * routes (including the speaker) fail closed to unity.
 */
internal fun PlaybackController.updateOutputRouteGain(quiet: Boolean = false) {
    val streamDeviceId = runCatching { audioEngine.outputDeviceId() }.getOrDefault(-1)
    val devices = runCatching {
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
    }.getOrDefault(emptyArray())
    val sinks = devices.filter { it.isSink }
    val bluetoothTypes = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER
    )
    val wiredTypes = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET
    )
    val matched = sinks.firstOrNull { it.id == streamDeviceId }
    // AAudio often reports an id that does not match any AudioDeviceInfo when the
    // stream follows the system default route. In that case fall back to the
    // system's routing priority (wired/USB headset > Bluetooth > speaker) instead
    // of silently staying at unity, which left headphones quiet.
    val type = when {
        matched != null -> matched.type
        sinks.any { it.type in wiredTypes } -> sinks.first { it.type in wiredTypes }.type
        sinks.any { it.type in bluetoothTypes } -> sinks.first { it.type in bluetoothTypes }.type
        else -> -1
    }
    val isBluetoothOutput = type in bluetoothTypes
    val isWiredHeadphoneOutput = type in wiredTypes
    val tuning = AudioTuning.values
    val routeGainDb = when {
        isBluetoothOutput -> tuning.bluetoothGainDb
        isWiredHeadphoneOutput -> tuning.wiredGainDb
        else -> tuning.speakerGainDb
    }.coerceIn(0f, 12f)
    val routeGain = AudioTuning.dbToLinear(routeGainDb)
    audioEngine.setOutputRouteGain(routeGain)
    // Normalization needs to know the digital gain applied after it, so the limiter's
    // peak budget covers the whole chain and not just the normalization stage.
    val changed = kotlin.math.abs(downstreamGainDb - routeGainDb) > 0.01f
    downstreamGainDb = routeGainDb
    if (changed) reapplyDeckNormalization()
    audioEngine.setBluetoothOutput(isBluetoothOutput)
    if (!quiet) {
        AppLog.i("路由", "类型=$type 蓝牙=$isBluetoothOutput 有线=$isWiredHeadphoneOutput 路由增益=$routeGain 流设备=$streamDeviceId 匹配=${matched != null} | ${audioEngine.streamInfo()}")
        Log.i(
            "SonicMixRouteGain",
            "streamDeviceId=$streamDeviceId matched=${matched != null} sinks=${sinks.map { it.type }} type=$type bluetooth=$isBluetoothOutput wired=$isWiredHeadphoneOutput gain=$routeGain"
        )
    }
}

/** Re-evaluate normalization for the tracks currently on the decks (route or developer tuning changed). */
internal fun PlaybackController.reapplyDeckNormalization() {
    deckTrackIds.forEachIndexed { deckIndex, id ->
        if (id != null) tracksSnapshot.firstOrNull { it.id == id }?.let { applyDeckNormalization(deckIndex, it) }
    }
}

/** Called by the developer screen after [AudioTuning.update]. */
internal fun PlaybackController.onAudioTuningChangedImpl() {
    audioEngine.applyTuning(AudioTuning.values)
    updateOutputRouteGain(quiet = true)
    reapplyDeckNormalization()
}

internal suspend fun PlaybackController.setOutputDeviceIdImpl(deviceId: Int): Boolean = withContext(Dispatchers.Main.immediate) {
    if (deviceId < -1) return@withContext false

    if (audioPrefs.getInt("out_device_id", -1) == deviceId) return@withContext true

    // A route callback can already be rebuilding because Android reported the
    // device change. Accept the user's selection immediately and fold it into
    // that rebuild (or schedule one follow-up if the current rebuild read the
    // previous preference already). Never make the first tap wait or fail.
    if (routeRestartInFlight || outputDeckRebuildInFlight) {
        audioPrefs.edit().putInt("out_device_id", deviceId).apply()
        routeRestartPending = true
        return@withContext true
    }

    // Before the engine starts, only persist the preferred device. There are no
    // live decoder clocks or PCM rings to rebuild yet.
    if (!engineStarted) {
        val saved = withContext(Dispatchers.IO) { audioEngine.setOutputDeviceId(deviceId) }
        return@withContext saved
    }

    routeRestartInFlight = true
    val wasPlaying = isPlaying || pendingResumePlayback
    pendingResumePlayback = false
    if (isPlaying) updatePlaybackPosition()
    if (isMixing) finishMix()
    val heldIndex = currentIndex
    val heldTrack = tracks.getOrNull(heldIndex)
    val heldPosition = positionMs.coerceAtLeast(0L)
    val preparationToCancel = mixPreparationJob
    if (mixPreparing) {
        mixPreparationGeneration++
        preparationToCancel?.cancel()
        mixPreparationJob = null
        mixPreparing = false
    }

    isPlaying = false
    lastClock = 0L
    audioEngine.setPaused(true)
    seekRequestId++
    status = "正在切换输出设备…"
    publishPlayerState()

    try {
        preparationToCancel?.cancelAndJoin()
        deckA.stopAndJoin()
        deckB.stopAndJoin()
        audioEngine.clearDeck(0)
        audioEngine.clearDeck(1)
        deckTrackIds[0] = null
        deckTrackIds[1] = null

        // Router performs a transactional device switch: if the requested route
        // cannot open, it restores the previous device before returning false.
        val changed = withContext(Dispatchers.IO) {
            audioEngine.setOutputDeviceId(deviceId)
        }
        if (!audioEngine.isNewEngineActive) {
            status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
            if (heldTrack != null && pendingPlayRequest == null) {
                pendingPlayRequest = PendingPlayRequest(
                    heldIndex, "device-switch-recovery", !wasPlaying, false,
                    heldPosition.coerceAtMost(heldTrack.durationMs), ++playRequestId
                )
            }
            return@withContext false
        }

        audioEngine.setActiveDeck(activeDeck)
        audioEngine.setCrossfade(0f, false)
        audioEngine.setDeckGain(activeDeck, 1f)
        audioEngine.setDeckGain(1 - activeDeck, 0f)
        updateOutputRouteGain(quiet = true)

        if (heldTrack != null && heldIndex in tracks.indices) {
            val target = heldPosition.coerceIn(0L, heldTrack.durationMs.coerceAtLeast(0L))
            assignDeckTrack(activeDeck, heldTrack)
            analysisCoordinator.ensureQuickLoudness(heldTrack)
            positionMs = target
            positionBaseMs = target
            deckBPositionMs = 0L
            deck(activeDeck).start(heldTrack.uri, target) {
                positionMs = 0L
                positionBaseMs = 0L
                positionAnchorFrames = (audioEngine.outputFrames() -
                    audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
                playbackViewModel.updateProgress(0L)
            }
            val primed = audioEngine.awaitDeckReady(activeDeck, minBufferMs = 180, maxWaitMs = 2_500L)
            if (!primed) AppLog.w("路由", "手动切换设备后 Deck $activeDeck 未达到预缓冲目标")
            positionMs = target
            positionBaseMs = target
            positionAnchorFrames = (audioEngine.outputFrames() -
                audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
            isPlaying = wasPlaying
            lastClock = if (wasPlaying) SystemClock.elapsedRealtime() else 0L
            audioEngine.setPaused(!wasPlaying)
            reapplyDeckNormalization()
            loadUpcoming()
        } else {
            audioEngine.setPaused(true)
        }

        outputDeckRebuildPending = false
        pendingResumePlayback = false
        isMixing = false
        mixLabelIndex = -1
        mixCompleted = false
        manualOverrideForTrack = false
        mixRetryAfterElapsedMs = 0L
        status = when {
            !changed -> "目标设备不可用 · 已恢复原输出"
            wasPlaying -> "输出设备已切换 · 已继续播放"
            else -> "输出设备已切换 · 保持暂停"
        }
        syncMedia(forceState = true)
        publishPlayerState()
        AppLog.i("路由", "手动设备切换完成 requested=" + deviceId + " actual=" + audioEngine.outputDeviceId() + " rate=" + audioEngine.outputSampleRate() + "Hz")
        handler.removeCallbacks(routeRestartRunnable)
        routeRestartPending = false
        changed
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        AppLog.e("路由", "手动设备切换失败: " + (error.message ?: error.javaClass.simpleName))
        status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
        if (heldTrack != null && audioEngine.isOutputRunning() && pendingPlayRequest == null) {
            pendingPlayRequest = PendingPlayRequest(
                heldIndex, "device-switch-recovery", !wasPlaying, false,
                heldPosition.coerceAtMost(heldTrack.durationMs), ++playRequestId
            )
        }
        false
    } finally {
        routeRestartInFlight = false
        if (pendingPlayRequest != null && audioEngine.isOutputRunning()) {
            handleOutputAvailable()
        }
        if (routeRestartPending) {
            routeRestartPending = false
            restartOutputAfterRouteChange()
        }
    }
}

internal fun PlaybackController.setOutputConfigImpl(rate: Int, format: Int, exclusive: Boolean) {
    audioPrefs.edit().putInt("out_rate", rate).putInt("out_format", format)
        .putBoolean("out_exclusive", exclusive).apply()
    AppLog.i("输出设置", "请求 rate=${if (rate == 0) "默认" else rate} format=$format 独占=$exclusive")
    activityScope.launch {
        val wasPlaying = isPlaying
        if (wasPlaying) updatePlaybackPosition()
        val heldPosition = positionMs
        val index = currentIndex
        val ok = withContext(Dispatchers.IO) {
            runCatching { audioEngine.setOutputConfig(rate, format, exclusive, engineStarted) }.getOrDefault(false)
        }
        AppLog.i("输出设置", "结果=${ok} 实际=${audioEngine.outputSampleRate()}Hz 格式=${audioEngine.outputFormat()} 状态=${audioEngine.outputConfigStatus()} | ${audioEngine.streamInfo()}")
        if (engineStarted && index in tracks.indices) {
            playIndex(index, "output-config", startPaused = !wasPlaying, persistTrackChange = false, startPositionMs = heldPosition)
        }
    }
}

internal fun PlaybackController.restartOutputAfterRouteChange() {
    if (!engineStarted) return
    handler.removeCallbacks(routeRestartRunnable)
    handler.postDelayed(routeRestartRunnable, ROUTE_RESTART_DEBOUNCE_MS)
}

/**
 * Rebuild the complete playback route, not just the platform output stream.
 * MediaCodecDeck captures pcmOutput.sampleRate when decoding starts; keeping
 * old decks/ring data after a route reopen can cause speed and pitch changes.
 */
internal fun PlaybackController.performOutputRestartAfterRouteChange() {
    if (!engineStarted) return
    if (routeRestartInFlight || outputDeckRebuildInFlight) {
        routeRestartPending = true
        return
    }
    routeRestartInFlight = true

    val wasPlaying = isPlaying || pendingResumePlayback
    pendingResumePlayback = false
    if (isPlaying) updatePlaybackPosition()
    val preparationToCancel = mixPreparationJob
    if (mixPreparing) {
        mixPreparationGeneration++
        preparationToCancel?.cancel()
        mixPreparationJob = null
        mixPreparing = false
        deck(mixTargetDeck).setTimeStretchRatio(1f)
    }
    if (isMixing) finishMix()

    val heldIndex = currentIndex
    val heldTrack = tracks.getOrNull(heldIndex)
    val heldPosition = positionMs.coerceAtLeast(0L)
    val requestGeneration = playRequestId

    // Quiesce both PCM producers and mute before destroying the platform stream.
    isPlaying = false
    lastClock = 0L
    audioEngine.setPaused(true)
    seekRequestId++
    deckTrackIds[0] = null
    deckTrackIds[1] = null
    isMixing = false
    mixLabelIndex = -1
    mixCompleted = false
    manualOverrideForTrack = false
    mixRetryAfterElapsedMs = 0L
    audioEngine.setCrossfade(0f, false)
    audioEngine.setActiveDeck(activeDeck)
    audioEngine.setDeckGain(0, if (activeDeck == 0) 1f else 0f)
    audioEngine.setDeckGain(1, if (activeDeck == 1) 1f else 0f)
    deckA.setTimeStretchRatio(1f)
    deckB.setTimeStretchRatio(1f)
    status = "正在切换音频设备…"
    publishPlayerState()

    activityScope.launch {
        try {
            // Join the preparation coroutine and both producers before clearing rings.
            preparationToCancel?.cancelAndJoin()
            deckA.stopAndJoin()
            deckB.stopAndJoin()
            audioEngine.clearDeck(0)
            audioEngine.clearDeck(1)
            val requestedDeviceId = audioPrefs.getInt("out_device_id", -1)
            val requestedDeviceAvailable = requestedDeviceId < 0 ||
                audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    ?.any { it.isSink && it.id == requestedDeviceId } == true
            val restarted = withContext(Dispatchers.IO) {
                if (requestedDeviceId >= 0 && !requestedDeviceAvailable) {
                    AppLog.w("路由", "已选输出设备已断开，回退到系统默认输出")
                    if (audioEngine.setOutputDeviceId(-1)) {
                        true
                    } else {
                        // The transactional setter restores the old preference on failure.
                        // Force the safe default before the recovery monitor retries.
                        audioPrefs.edit().putInt("out_device_id", -1).apply()
                        audioEngine.restartOutput()
                    }
                } else {
                    audioEngine.restartOutput()
                }
            }
            if (!restarted) {
                AppLog.w("路由", "输出设备切换后重建失败")
                status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
                if (heldTrack != null && pendingPlayRequest == null) {
                    pendingPlayRequest = PendingPlayRequest(
                        heldIndex, "route-change-recovery", !wasPlaying,
                        false, heldPosition.coerceAtMost(heldTrack.durationMs), ++playRequestId
                    )
                }
                return@launch
            }

            // A newer user track request wins over this route-change snapshot.
            if (requestGeneration != playRequestId || heldIndex != currentIndex ||
                (heldTrack != null && tracks.getOrNull(currentIndex)?.id != heldTrack.id)
            ) {
                AppLog.i("路由", "切换期间播放请求已更新，稍后执行新的播放请求")
                return@launch
            }

            audioEngine.setActiveDeck(activeDeck)
            audioEngine.setCrossfade(0f, false)
            audioEngine.setDeckGain(activeDeck, 1f)
            audioEngine.setDeckGain(1 - activeDeck, 0f)
            updateOutputRouteGain(quiet = true)

            if (heldTrack == null || heldIndex !in tracks.indices) {
                audioEngine.setPaused(true)
                status = "音频输出设备已切换"
                return@launch
            }

            val resumePosition = heldPosition.coerceIn(0L, heldTrack.durationMs.coerceAtLeast(0L))
            assignDeckTrack(activeDeck, heldTrack)
            analysisCoordinator.ensureQuickLoudness(heldTrack)
            positionMs = resumePosition
            positionBaseMs = resumePosition
            deckBPositionMs = 0L
            deck(activeDeck).start(heldTrack.uri, resumePosition) {
                positionMs = 0L
                positionBaseMs = 0L
                positionAnchorFrames = (audioEngine.outputFrames() -
                    audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
                playbackViewModel.updateProgress(0L)
                status = "设备已切换 · 进度恢复失败，已从头播放"
                publishPlayerState()
            }

            val primed = audioEngine.awaitDeckReady(activeDeck, minBufferMs = 180, maxWaitMs = 2_500L)
            if (!primed) {
                AppLog.w("路由", "设备切换后 Deck $activeDeck 未达到预缓冲目标")
            }
            positionBaseMs = positionMs
            positionAnchorFrames = (audioEngine.outputFrames() -
                audioEngine.outputLatencyFrames()).coerceAtLeast(0L)
            outputDeckRebuildPending = false
            isPlaying = wasPlaying
            pendingResumePlayback = false
            lastClock = if (wasPlaying) SystemClock.elapsedRealtime() else 0L
            audioEngine.setPaused(!wasPlaying)
            status = if (wasPlaying) "音频设备已切换 · 已继续播放" else "音频设备已切换 · 保持暂停"
            reapplyDeckNormalization()
            loadUpcoming()
            syncMedia(forceState = true)
            publishPlayerState()
            AppLog.i("路由", "完整重建完成 track=" + heldTrack.id + " position=" + positionMs + "ms rate=" + audioEngine.outputSampleRate() + "Hz backend=" + audioEngine.actualBackend)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLog.e("路由", "完整重建异常: " + (error.message ?: error.javaClass.simpleName))
            status = AUDIO_OUTPUT_UNAVAILABLE_STATUS
            if (heldTrack != null) {
                if (audioEngine.isOutputRunning()) {
                    playIndex(
                        heldIndex, "route-change-recovery", startPaused = !wasPlaying,
                        persistTrackChange = false,
                        startPositionMs = heldPosition.coerceAtMost(heldTrack.durationMs)
                    )
                } else if (pendingPlayRequest == null) {
                    pendingPlayRequest = PendingPlayRequest(
                        heldIndex, "route-change-recovery", !wasPlaying,
                        false, heldPosition.coerceAtMost(heldTrack.durationMs), ++playRequestId
                    )
                }
            }
        } finally {
            routeRestartInFlight = false
            if (pendingPlayRequest != null && audioEngine.isOutputRunning()) {
                handleOutputAvailable()
            }
            if (routeRestartPending) {
                routeRestartPending = false
                restartOutputAfterRouteChange()
            }
        }
    }
}
