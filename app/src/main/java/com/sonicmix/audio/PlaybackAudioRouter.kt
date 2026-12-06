package com.sonicmix.audio

import android.content.SharedPreferences
import com.sonicmix.AppLog
import com.sonicmix.playback.PcmDeckOutput
import java.nio.ByteBuffer
import kotlinx.coroutines.delay

/** Single output-routing facade used by PlaybackController and both decoder Decks. */
class PlaybackAudioRouter(
    private val preferences: SharedPreferences
) : PcmDeckOutput, AutoCloseable {
    private val newEngine = NewAudioEngine()

    val requestedNewEngine: Boolean
        get() = preferences.getString(KEY_ENGINE, ENGINE_LEGACY) == ENGINE_NEW
    private val requestedBackend: String
        get() = preferences.getString(KEY_BACKEND, BACKEND_OBOE) ?: BACKEND_OBOE

    @Volatile private var usingNewEngine = false
    @Volatile private var mixerCrossfadeActive = false
    @Volatile private var legacyStarted = false
    @Volatile private var audioTrackOutput: AudioTrackOutput? = null
    @Volatile private var tuningSnapshot: AudioTuning.Values = AudioTuning.values
    @Volatile private var masterGainValue: Float = 1f
    @Volatile private var activeSelectionNewEngine = false
    @Volatile private var activeSelectionBackend = BACKEND_LEGACY
    @Volatile var actualBackend: String = BACKEND_LEGACY
        private set

    val isLegacyOutput: Boolean get() = !usingNewEngine
    val isNewEngineActive: Boolean get() = usingNewEngine
    override val isPrototypeOutput: Boolean get() = usingNewEngine
    val actualEngine: String
        get() = if (usingNewEngine) ENGINE_NEW
        else if (actualBackend == BACKEND_LEGACY_FALLBACK) "legacy-fallback" else ENGINE_LEGACY

    private fun newOutputRunning(): Boolean =
        newEngine.isStarted() &&
            (actualBackend != BACKEND_AUDIOTRACK || audioTrackOutput?.isRunning == true)

    override val sampleRate: Int
        get() = if (usingNewEngine) newEngine.sampleRate
        else NativeAudio.nativeGetOutputSampleRate().takeIf { it > 0 }
            ?: preferences.getInt(KEY_RATE, 0).takeIf { it > 0 } ?: 48_000

    override fun push(deck: Int, pcm: ByteBuffer, frames: Int): Boolean =
        if (usingNewEngine) newEngine.push(deck, pcm, frames)
        else NativeAudio.nativePush(deck, pcm, frames)

    override fun clearDeck(deck: Int) {
        if (usingNewEngine) newEngine.clearDeck(deck) else NativeAudio.nativeClearDeck(deck)
    }

    fun ensureStarted(): Boolean {
        val wantNew = requestedNewEngine
        val backend = if (wantNew) requestedBackend else BACKEND_LEGACY
        val selectionChanged = wantNew != activeSelectionNewEngine ||
            (wantNew && backend != activeSelectionBackend)

        if (selectionChanged) {
            stopActiveOutput()
            activeSelectionNewEngine = wantNew
            activeSelectionBackend = backend
            return if (wantNew) startSelectedNewEngine() else startLegacy(restart = false)
        }

        if (!wantNew) return startLegacy(restart = false)
        if (usingNewEngine && newOutputRunning()) return true

        if (!usingNewEngine && legacyStarted &&
            actualBackend == BACKEND_LEGACY_FALLBACK) {
            val state = NativeAudio.nativeGetStreamState()
            if (state == NativeAudio.STREAM_STATE_STARTING ||
                state == NativeAudio.STREAM_STATE_STARTED) return true
            return startLegacy(restart = true)
        }

        return startSelectedNewEngine()
    }

    private fun startSelectedNewEngine(): Boolean {
        if (legacyStarted || actualBackend == BACKEND_LEGACY_FALLBACK) {
            NativeAudio.nativeStop()
            legacyStarted = false
        }
        if (usingNewEngine || audioTrackOutput != null) stopNewEngine()

        val backend = requestedBackend
        val rate = preferences.getInt(KEY_RATE, 0).takeIf { it > 0 } ?: 48_000
        if (backend == BACKEND_AUDIOTRACK) {
            val output = runCatching { newEngine.startAudioTrack(rate) }.getOrNull()
            if (output != null) {
                audioTrackOutput = output
                usingNewEngine = true
                actualBackend = BACKEND_AUDIOTRACK
                applyNewTuning()
                AppLog.i(TAG, "selected AudioTrack backend started at ${rate}Hz")
                return true
            }
            AppLog.w(TAG, "AudioTrack backend failed; falling back to new-engine Oboe")
        } else if (backend == BACKEND_AAUDIO) {
            if (runCatching { newEngine.startAAudio(rate) }.getOrDefault(false)) {
                usingNewEngine = true
                actualBackend = BACKEND_AAUDIO
                applyNewTuning()
                AppLog.i(TAG, "selected AAudio backend started at ${newEngine.sampleRate}Hz")
                return true
            }
            AppLog.w(TAG, "AAudio backend failed; falling back to new-engine Oboe")
        }

        if (runCatching { newEngine.start(rate) }.getOrDefault(false)) {
            usingNewEngine = true
            actualBackend = BACKEND_OBOE
            applyNewTuning()
            AppLog.i(TAG, "new-engine Oboe backend started at ${newEngine.sampleRate}Hz")
            return true
        }

        AppLog.w(TAG, "new-engine Oboe failed; falling back to legacy Oboe")
        return startLegacy(restart = false)
    }

    private fun startLegacy(restart: Boolean): Boolean {
        val ready = runCatching {
            val state = NativeAudio.nativeGetStreamState()
            if (!restart && (state == NativeAudio.STREAM_STATE_STARTING ||
                        state == NativeAudio.STREAM_STATE_STARTED)) {
                true
            } else if (legacyStarted || restart) {
                NativeAudio.nativeRestartOutput()
            } else {
                NativeAudio.nativeSetOutputConfig(
                    preferences.getInt(KEY_RATE, 0),
                    preferences.getInt(KEY_FORMAT, 0),
                    preferences.getBoolean(KEY_EXCLUSIVE, false),
                    false
                )
                NativeAudio.nativeStart()
            }
        }.getOrDefault(false)

        usingNewEngine = false
        mixerCrossfadeActive = false
        legacyStarted = ready
        actualBackend = if (activeSelectionNewEngine) BACKEND_LEGACY_FALLBACK else BACKEND_LEGACY
        if (ready) AppLog.i(TAG, "legacy Oboe output active (fallback=${activeSelectionNewEngine})")
        else AppLog.e(TAG, "legacy Oboe output failed to start")
        return ready
    }

    private fun stopNewEngine() {
        audioTrackOutput?.close()
        audioTrackOutput = null
        newEngine.stop()
        usingNewEngine = false
        mixerCrossfadeActive = false
    }

    private fun stopActiveOutput() {
        val wasNew = usingNewEngine || audioTrackOutput != null
        if (wasNew) stopNewEngine()
        if (!wasNew && (legacyStarted || actualBackend == BACKEND_LEGACY_FALLBACK ||
                !requestedNewEngine)) {
            // The legacy native recovery loop may exist even when nativeStart() returned false.
            NativeAudio.nativeStop()
        }
        legacyStarted = false
    }

    fun restartOutput(): Boolean {
        val wantNew = requestedNewEngine
        val backend = if (wantNew) requestedBackend else BACKEND_LEGACY
        if (wantNew || wantNew != activeSelectionNewEngine ||
            (wantNew && backend != activeSelectionBackend)) {
            stopActiveOutput()
            activeSelectionNewEngine = wantNew
            activeSelectionBackend = backend
            return if (wantNew) startSelectedNewEngine() else startLegacy(restart = false)
        }
        return startLegacy(restart = true)
    }

    fun setOutputConfig(rate: Int, format: Int, exclusive: Boolean, reopen: Boolean): Boolean {
        val wantNew = requestedNewEngine
        val selectedBackend = if (wantNew) requestedBackend else BACKEND_LEGACY
        val selectionPending = wantNew != activeSelectionNewEngine ||
            (wantNew && selectedBackend != activeSelectionBackend)
        if (selectionPending) return true
        if (!wantNew) {
            return NativeAudio.nativeSetOutputConfig(rate, format, exclusive, reopen)
        }
        if (!reopen) return true
        return restartOutput()
    }

    fun applyTuning(values: AudioTuning.Values) {
        tuningSnapshot = values
        if (usingNewEngine) applyNewTuning()
    }

    private fun applyNewTuning() {
        val values = tuningSnapshot
        newEngine.setGlobalGain(AudioTuning.dbToLinear(values.globalGainDb))
        newEngine.setLimiterParams(values.ceilingDb, values.kneeDb, values.attackMs, values.releaseMs)
        newEngine.setLimiterEnabled(values.limiterEnabled)
        newEngine.setMasterGain(masterGainValue)
    }

    fun setPaused(paused: Boolean) {
        if (usingNewEngine) newEngine.setPaused(paused) else NativeAudio.nativeSetPaused(paused)
    }
    fun setDeckGain(deck: Int, gain: Float) {
        if (usingNewEngine) {
            if (!mixerCrossfadeActive) newEngine.setDeckGain(deck, gain)
        } else NativeAudio.nativeSetGain(deck, gain)
    }
    fun setNormalizationGain(deck: Int, gain: Float) {
        if (usingNewEngine) newEngine.setNormalizationGain(deck, gain)
        else NativeAudio.nativeSetNormalizationGain(deck, gain)
    }
    fun setMasterGain(gain: Float) {
        masterGainValue = gain
        if (usingNewEngine) newEngine.setMasterGain(gain) else NativeAudio.nativeSetMasterGain(gain)
    }
    fun setOutputRouteGain(gain: Float) {
        if (usingNewEngine) newEngine.setRouteGain(gain) else NativeAudio.nativeSetOutputRouteGain(gain)
    }
    fun setBluetoothOutput(enabled: Boolean) {
        if (!usingNewEngine) NativeAudio.nativeSetBluetoothOutput(enabled)
    }
    fun setActiveDeck(deck: Int) {
        if (usingNewEngine) newEngine.setActiveDeck(deck)
    }
    fun setCrossfade(progress: Float, active: Boolean) {
        if (usingNewEngine) {
            mixerCrossfadeActive = active
            newEngine.setCrossfade(progress, active)
        }
    }

    fun hasPendingSelection(): Boolean {
        val wantNew = requestedNewEngine
        val backend = if (wantNew) requestedBackend else BACKEND_LEGACY
        return wantNew != activeSelectionNewEngine ||
            (wantNew && backend != activeSelectionBackend)
    }

    fun bufferedFrames(deck: Int): Int =
        if (usingNewEngine) newEngine.bufferedFrames(deck) else 0

    suspend fun awaitDeckReady(deck: Int, minBufferMs: Int = 120, maxWaitMs: Long = 1_000L): Boolean {
        if (!usingNewEngine) return true
        val required = (sampleRate.coerceAtLeast(1) * minBufferMs / 1_000L).toInt()
        val attempts = (maxWaitMs / 20L).toInt().coerceAtLeast(1)
        repeat(attempts) {
            if (bufferedFrames(deck) >= required) return true
            delay(20L)
        }
        return bufferedFrames(deck) >= required
    }

    fun logDiagnostics() {
        if (!usingNewEngine) return
        AppLog.i(TAG, "diagnostic backend=$actualBackend rate=${sampleRate}Hz")
        if (actualBackend == BACKEND_AUDIOTRACK) {
            AppLog.i(TAG, "AudioTrack buffer=${audioTrackOutput?.bufferSizeInFrames ?: -1}frames underruns=${audioTrackOutput?.underrunCount ?: -1}")
        }
        newEngine.logDiagnostics()
    }

    fun outputStatusDescription(): String {
        val selectedBackend = if (requestedNewEngine) requestedBackend else BACKEND_LEGACY
        val selectionPending = requestedNewEngine != activeSelectionNewEngine ||
            (requestedNewEngine && selectedBackend != activeSelectionBackend)
        val pendingNote = if (selectionPending) " · 选择将在暂停后恢复或切歌时应用" else ""
        val started = if (usingNewEngine) newOutputRunning() else {
            val state = NativeAudio.nativeGetStreamState()
            state == NativeAudio.STREAM_STATE_STARTING || state == NativeAudio.STREAM_STATE_STARTED
        }
        if (!started) {
            val selectedName = if (requestedNewEngine) "新引擎 / $selectedBackend" else "旧引擎"
            return "尚未开始播放 · 已选择：$selectedName$pendingNote"
        }

        if (usingNewEngine) {
            val metrics = NewAudioEngineNative.metrics()
            val bufferFrames = audioTrackOutput?.bufferSizeInFrames
                ?: metrics.getOrElse(4) { 0f }.toInt()
            val underruns = audioTrackOutput?.underrunCount
                ?: newEngine.counters().getOrElse(3) { -1L }.toInt()
            val latency = outputLatencyFrames()
            val latencyText = if (latency > 0L) "$latency 帧" else "未测量"
            return "当前生效：新引擎 · $actualBackend · ${sampleRate} Hz · PCM_FLOAT 32-bit · " +
                "缓冲 $bufferFrames 帧 · 延迟 $latencyText · 输出欠载 $underruns$pendingNote"
        }

        val formatName = when (NativeAudio.nativeGetOutputFormat()) {
            1 -> "PCM 16-bit"
            2 -> "PCM 24-bit"
            3 -> "PCM 32-bit"
            else -> "PCM_FLOAT 32-bit"
        }
        val engineName = if (actualBackend == BACKEND_LEGACY_FALLBACK) "旧引擎（自动回退）" else "旧引擎"
        return "当前生效：$engineName · Oboe · ${NativeAudio.nativeGetOutputSampleRate()} Hz · " +
            "$formatName · ${NativeAudio.nativeGetStreamInfo()}$pendingNote"
    }

    fun outputFrames(): Long =
        if (usingNewEngine) newEngine.outputFrames() else NativeAudio.nativeGetOutputFrames()
    fun outputLatencyFrames(): Long =
        if (usingNewEngine) newEngine.latencyFrames().toLong()
        else NativeAudio.nativeGetOutputLatencyFrames()
    fun outputSampleRate(): Int = sampleRate
    fun streamState(): Int =
        if (usingNewEngine && newOutputRunning()) NativeAudio.STREAM_STATE_STARTED
        else if (usingNewEngine) 0 else NativeAudio.nativeGetStreamState()
    fun outputDeviceId(): Int = if (usingNewEngine) -1 else NativeAudio.nativeGetOutputDeviceId()
    fun outputFormat(): Int = if (usingNewEngine) 0 else NativeAudio.nativeGetOutputFormat()
    fun outputConfigStatus(): Int = if (usingNewEngine) 0 else NativeAudio.nativeGetOutputConfigStatus()
    fun streamInfo(): String =
        if (usingNewEngine) "backend=$actualBackend PCM_FLOAT/32 rate=${sampleRate}Hz"
        else NativeAudio.nativeGetStreamInfo()
    fun underrunFrames(deck: Int): Long =
        if (usingNewEngine) newEngine.counters().getOrElse(deck) { 0L }
        else NativeAudio.nativeGetUnderrunFrames(deck)
    fun deckStats(deck: Int): LongArray =
        if (usingNewEngine) {
            val buffered = newEngine.bufferedFrames(deck).toLong()
            longArrayOf(0L, buffered, buffered)
        } else NativeAudio.nativeGetDeckStats(deck)
    fun outputXRunCount(): Int =
        if (usingNewEngine) newEngine.counters().getOrElse(3) { -1L }.toInt()
        else NativeAudio.nativeGetXRunCount()

    fun stop() = stopActiveOutput()
    override fun close() = stop()

    companion object {
        const val KEY_ENGINE = "playback_engine"
        const val KEY_BACKEND = "new_output_backend"
        const val KEY_RATE = "out_rate"
        const val KEY_FORMAT = "out_format"
        const val KEY_EXCLUSIVE = "out_exclusive"
        const val ENGINE_LEGACY = "legacy"
        const val ENGINE_NEW = "new"
        const val BACKEND_OBOE = "oboe"
        const val BACKEND_AAUDIO = "aaudio"
        const val BACKEND_AUDIOTRACK = "audiotrack"
        const val BACKEND_LEGACY = "legacy"
        const val BACKEND_LEGACY_FALLBACK = "legacy-fallback"
        private const val TAG = "AudioEngineRouter"
    }
}
