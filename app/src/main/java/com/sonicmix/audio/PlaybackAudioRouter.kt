package com.sonicmix.audio

import android.content.Context
import android.content.SharedPreferences
import com.sonicmix.AppLog
import com.sonicmix.playback.PcmDeckOutput
import java.nio.ByteBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Single output-routing facade. The new PCM engine is the only playback engine. */
class PlaybackAudioRouter(
    private val context: Context,
    private val preferences: SharedPreferences
) : PcmDeckOutput, AutoCloseable {
    private val newEngine = NewAudioEngine()
    private val recoveryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var recoveryJob: Job? = null
    @Volatile private var outputRecoveryListener: ((state: Int, consecutiveFailures: Int) -> Unit)? = null
    @Volatile private var recoveryEnabled = false

    private val requestedBackend: String
        get() = preferences.getString(KEY_BACKEND, BACKEND_OBOE) ?: BACKEND_OBOE
    private val requestedDeviceId: Int
        get() = preferences.getInt(KEY_DEVICE_ID, -1)

    @Volatile private var usingNewEngine = false
    @Volatile private var mixerCrossfadeActive = false
    @Volatile private var audioTrackOutput: AudioTrackOutput? = null
    @Volatile private var tuningSnapshot: AudioTuning.Values = AudioTuning.values
    @Volatile private var masterGainValue = 1f
    @Volatile private var pausedIntent = true
    @Volatile private var bluetoothOutputIntent = false
    @Volatile private var rejectedRate = 0
    @Volatile private var activeSelectionBackend = BACKEND_UNAVAILABLE
    @Volatile private var activeSelectionDeviceId = -1
    @Volatile var actualBackend: String = BACKEND_UNAVAILABLE
        private set

    val requestedNewEngine: Boolean get() = true
    val isLegacyOutput: Boolean get() = false
    val isNewEngineActive: Boolean get() = usingNewEngine
    override val isPrototypeOutput: Boolean get() = true
    val actualEngine: String get() = ENGINE_NEW

    private fun newOutputRunning(): Boolean =
        !newEngine.hasOutputError() && newEngine.isStarted() &&
            (actualBackend != BACKEND_AUDIOTRACK || audioTrackOutput?.isRunning == true)

    fun isOutputRunning(): Boolean = usingNewEngine && newOutputRunning()

    override val sampleRate: Int
        get() = newEngine.sampleRate.takeIf { it > 0 }
            ?: preferences.getInt(KEY_RATE, 0).takeIf { it > 0 } ?: 48_000

    override fun push(deck: Int, pcm: ByteBuffer, frames: Int): Boolean =
        newEngine.push(deck, pcm, frames)

    override fun clearDeck(deck: Int) = newEngine.clearDeck(deck)

    override fun markEnd(deck: Int) = newEngine.markEnd(deck)

    fun setVocalBlend(enabled: Boolean) = newEngine.setVocalBlend(enabled)

    fun armChain(deck: Int) = newEngine.armChain(deck)

    fun takeChainFrame(): Long = newEngine.takeChainFrame()

    fun setOutputRecoveryListener(listener: ((state: Int, consecutiveFailures: Int) -> Unit)?) {
        outputRecoveryListener = listener
    }

    private fun ensureNewEngineRecoveryMonitor() {
        if (recoveryJob?.isActive == true) return
        recoveryJob = recoveryScope.launch {
            var failures = 0
            var backoffMs = INITIAL_BACKOFF_MS
            while (isActive && recoveryEnabled) {
                delay(250L)
                if (!recoveryEnabled || (usingNewEngine && newOutputRunning())) continue
                outputRecoveryListener?.invoke(OUTPUT_RECOVERY_RECOVERING, failures + 1)
                val recovered = runCatching { startSelectedNewEngine() }.getOrDefault(false)
                if (recovered && usingNewEngine && newOutputRunning()) {
                    failures = 0
                    backoffMs = INITIAL_BACKOFF_MS
                    outputRecoveryListener?.invoke(OUTPUT_RECOVERY_AVAILABLE, 0)
                } else {
                    failures++
                    if (failures == UNAVAILABLE_FAILURE_THRESHOLD) {
                        outputRecoveryListener?.invoke(OUTPUT_RECOVERY_UNAVAILABLE, failures)
                    }
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
                }
            }
        }
    }

    @Synchronized
    fun ensureStarted(): Boolean {
        if (usingNewEngine && newOutputRunning() && !hasPendingSelection()) return true
        stopActiveOutput()
        return startSelectedNewEngine()
    }

    private fun startBackend(backend: String, rate: Int, deviceId: Int): Boolean =
        when (backend) {
            BACKEND_AUDIOTRACK -> {
                val output = runCatching {
                    newEngine.startAudioTrack(rate, context, deviceId)
                }.getOrNull()
                if (output == null) false else {
                    audioTrackOutput = output
                    true
                }
            }
            BACKEND_AAUDIO -> runCatching {
                newEngine.startAAudio(rate, deviceId)
            }.getOrDefault(false)
            else -> runCatching {
                newEngine.start(rate, deviceId)
            }.getOrDefault(false)
        }

    @Synchronized
    private fun startSelectedNewEngine(rateOverride: Int = 0): Boolean {
        if (usingNewEngine || audioTrackOutput != null) stopNewEngine()

        val requestedRate = preferences.getInt(KEY_RATE, 0).takeIf { it > 0 } ?: 48_000
        if (requestedRate != rejectedRate) rejectedRate = 0
        val rate = when {
            rateOverride > 0 -> rateOverride
            requestedRate == rejectedRate -> SAFE_RATE
            else -> requestedRate
        }
        val deviceId = requestedDeviceId
        val preferred = requestedBackend
        val candidates = if (preferred == BACKEND_OBOE) {
            listOf(BACKEND_OBOE)
        } else {
            listOf(preferred, BACKEND_OBOE)
        }

        for (candidate in candidates) {
            newEngine.setBluetoothOutput(bluetoothOutputIntent)
            if (!startBackend(candidate, rate, deviceId)) {
                stopNewEngine()
                continue
            }
            if (rateOverride == 0 && !consumeRateMatches(rate)) {
                stopNewEngine()
                return startSelectedNewEngine(SAFE_RATE)
            }

            usingNewEngine = true
            actualBackend = candidate
            activeSelectionBackend = preferred
            activeSelectionDeviceId = deviceId
            applyNewTuning()
            newEngine.setPaused(pausedIntent)
            recoveryEnabled = true
            AppLog.i(TAG, "new engine started backend=" + candidate +
                " rate=" + newEngine.sampleRate + "Hz device=" + deviceId)
            ensureNewEngineRecoveryMonitor()
            return true
        }

        usingNewEngine = false
        actualBackend = BACKEND_UNAVAILABLE
        recoveryEnabled = true
        AppLog.e(TAG, "all new-engine output backends failed; recovery will retry")
        ensureNewEngineRecoveryMonitor()
        return false
    }

    /** Detect device drivers that report a high rate but drain frames at the wrong clock. */
    private fun consumeRateMatches(requested: Int): Boolean {
        if (requested < HIGH_RATE_CHECK_HZ) return true
        return try {
            Thread.sleep(150)
            val frames0 = newEngine.outputFrames()
            val t0 = System.nanoTime()
            Thread.sleep(500)
            val frames1 = newEngine.outputFrames()
            val t1 = System.nanoTime()
            val nominal = newEngine.sampleRate.coerceAtLeast(1)
            val ratio = (frames1 - frames0) * 1_000_000_000.0 /
                (t1 - t0).coerceAtLeast(1L) / nominal
            val ok = ratio in 0.8..1.25
            AppLog.i(TAG, "rate check requested=" + requested + "Hz nominal=" + nominal +
                "Hz consumeRatio=" + "%.3f".format(ratio) + " ok=" + ok)
            if (!ok) {
                rejectedRate = requested
                AppLog.w(TAG, requested.toString() + "Hz output clock mismatch; retrying at " +
                    SAFE_RATE + "Hz")
            }
            ok
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            true
        }
    }

    private fun stopNewEngine() {
        audioTrackOutput?.close()
        audioTrackOutput = null
        newEngine.stop()
        usingNewEngine = false
        mixerCrossfadeActive = false
    }

    @Synchronized
    private fun stopActiveOutput() {
        recoveryEnabled = false
        recoveryJob?.cancel()
        recoveryJob = null
        stopNewEngine()
        actualBackend = BACKEND_UNAVAILABLE
    }

    @Synchronized
    fun restartOutput(): Boolean {
        stopActiveOutput()
        return startSelectedNewEngine()
    }

    @Synchronized
    fun setOutputDeviceId(deviceId: Int): Boolean {
        if (deviceId < -1) return false
        val previous = requestedDeviceId
        if (deviceId == previous) return true
        preferences.edit().putInt(KEY_DEVICE_ID, deviceId).apply()
        if (!usingNewEngine && !recoveryEnabled) return true

        stopActiveOutput()
        if (startSelectedNewEngine()) return true

        preferences.edit().putInt(KEY_DEVICE_ID, previous).apply()
        stopActiveOutput()
        startSelectedNewEngine()
        return false
    }

    fun setOutputConfig(rate: Int, format: Int, exclusive: Boolean, reopen: Boolean): Boolean {
        if (!reopen) return true
        preferences.edit().putInt(KEY_RATE, rate).putInt(KEY_FORMAT, format)
            .putBoolean(KEY_EXCLUSIVE, exclusive).apply()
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
        newEngine.setVirtualBass(
            values.virtualBassEnabled, values.virtualBassAmount,
            values.virtualBassCutoffHz, values.virtualBassLowCutHz,
        )
        newEngine.setMasterGain(masterGainValue)
    }

    fun setPaused(paused: Boolean) {
        pausedIntent = paused
        if (usingNewEngine) newEngine.setPaused(paused)
    }

    fun setDeckGain(deck: Int, gain: Float) {
        if (usingNewEngine && !mixerCrossfadeActive) newEngine.setDeckGain(deck, gain)
    }

    fun setDeckEq(deck: Int, lowDb: Float, midDb: Float, highDb: Float) {
        if (usingNewEngine) newEngine.setDeckEq(deck, lowDb, midDb, highDb)
    }

    fun setNormalizationGain(deck: Int, gain: Float) {
        if (usingNewEngine) newEngine.setNormalizationGain(deck, gain)
    }

    fun setMasterGain(gain: Float) {
        masterGainValue = gain
        if (usingNewEngine) newEngine.setMasterGain(gain)
    }

    fun setOutputRouteGain(gain: Float) {
        if (usingNewEngine) newEngine.setRouteGain(gain)
    }

    fun setBluetoothOutput(enabled: Boolean) {
        bluetoothOutputIntent = enabled
        if (usingNewEngine) newEngine.setBluetoothOutput(enabled)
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

    fun setCrossfadeGains(progress: Float, gainA: Float, gainB: Float, active: Boolean) {
        if (usingNewEngine) {
            mixerCrossfadeActive = active
            newEngine.setCrossfadeGains(progress, gainA, gainB, active)
        }
    }

    fun setTransition(
        startOutputFrame: Long, durationFrames: Long, outgoingDeck: Int, bassSwap: Boolean,
        bassSwapCenterFrames: Long = 0L, bassSwapHalfWidthFrames: Long = 0L
    ) {
        if (usingNewEngine) {
            mixerCrossfadeActive = true
            newEngine.setTransition(
                startOutputFrame, durationFrames, outgoingDeck, bassSwap,
                bassSwapCenterFrames, bassSwapHalfWidthFrames
            )
        }
    }

    fun hasPendingSelection(): Boolean =
        !usingNewEngine || activeSelectionBackend != requestedBackend ||
            activeSelectionDeviceId != requestedDeviceId

    override fun bufferedFrames(deck: Int): Int =
        if (usingNewEngine) newEngine.bufferedFrames(deck) else 0

    suspend fun awaitDeckReady(
        deck: Int,
        minBufferMs: Int = AudioTuning.values.primeMs.toInt().coerceIn(0, 1_000),
        maxWaitMs: Long = 1_000L,
    ): Boolean {
        if (!usingNewEngine) return false
        val required = (sampleRate.coerceAtLeast(1) * minBufferMs / 1_000L).toInt()
        if (required <= 0) return true
        val attempts = (maxWaitMs / 20L).toInt().coerceAtLeast(1)
        repeat(attempts) {
            if (bufferedFrames(deck) >= required) return true
            delay(20L)
        }
        return bufferedFrames(deck) >= required
    }

    fun logDiagnostics() {
        if (!usingNewEngine) return
        AppLog.i(TAG, "diagnostic backend=" + actualBackend + " rate=" + sampleRate +
            "Hz device=" + outputDeviceId())
        if (actualBackend == BACKEND_AUDIOTRACK) {
            AppLog.i(TAG, "AudioTrack buffer=" + (audioTrackOutput?.bufferSizeInFrames ?: -1) +
                "frames underruns=" + (audioTrackOutput?.underrunCount ?: -1))
        }
        newEngine.logDiagnostics()
    }

    fun outputStatusDescription(): String {
        val pendingNote = if (hasPendingSelection()) " · 输出选择将在下一次启动时应用" else ""
        if (!usingNewEngine || !newOutputRunning()) {
            return "新引擎输出未启动 · 已选择：" + requestedBackend +
                " · 设备 " + requestedDeviceId + pendingNote
        }
        val metrics = NewAudioEngineNative.metrics()
        val bufferFrames = audioTrackOutput?.bufferSizeInFrames
            ?: metrics.getOrElse(4) { 0f }.toInt()
        val underruns = audioTrackOutput?.underrunCount
            ?: newEngine.counters().getOrElse(3) { -1L }.toInt()
        val latency = outputLatencyFrames()
        val latencyText = if (latency > 0L) latency.toString() + " 帧" else "未测量"
        val rateNote = if (rejectedRate > 0) {
            " · 设备在 " + rejectedRate + " Hz 下时钟异常，已自动回退 48 kHz"
        } else ""
        return "当前生效：新引擎 · " + actualBackend + " · " + sampleRate +
            " Hz · PCM_FLOAT 32-bit · 缓冲 " + bufferFrames + " 帧 · 延迟 " +
            latencyText + " · 输出欠载 " + underruns + rateNote + pendingNote
    }

    fun outputFrames(): Long = newEngine.outputFrames()
    fun outputLatencyFrames(): Long =
        (audioTrackOutput?.latencyFrames() ?: newEngine.latencyFrames()).toLong()
    fun outputSampleRate(): Int = sampleRate
    fun streamState(): Int = if (newOutputRunning()) STREAM_STATE_STARTED else STREAM_STATE_STOPPED
    fun outputDeviceId(): Int =
        audioTrackOutput?.routedDeviceId?.takeIf { it >= 0 } ?: newEngine.outputDeviceId()
    fun outputFormat(): Int = 0
    fun outputConfigStatus(): Int = 0
    fun streamInfo(): String = "backend=" + actualBackend + " PCM_FLOAT/32 rate=" + sampleRate + "Hz"
    fun underrunFrames(deck: Int): Long =
        newEngine.counters().getOrElse(deck) { 0L }
    fun deckStats(deck: Int): LongArray {
        val buffered = newEngine.bufferedFrames(deck).toLong()
        return longArrayOf(underrunFrames(deck), buffered, buffered)
    }
    fun outputXRunCount(): Int =
        if (actualBackend == BACKEND_AUDIOTRACK) audioTrackOutput?.underrunCount ?: -1
        else newEngine.counters().getOrElse(3) { -1L }.toInt()

    @Synchronized
    fun stop() = stopActiveOutput()

    override fun close() {
        stopActiveOutput()
        recoveryScope.cancel()
    }

    companion object {
        const val OUTPUT_RECOVERY_RECOVERING = 0
        const val OUTPUT_RECOVERY_AVAILABLE = 1
        const val OUTPUT_RECOVERY_UNAVAILABLE = 2
        const val KEY_ENGINE = "playback_engine"
        const val KEY_BACKEND = "new_output_backend"
        const val KEY_RATE = "out_rate"
        const val KEY_FORMAT = "out_format"
        const val KEY_EXCLUSIVE = "out_exclusive"
        const val KEY_DEVICE_ID = "out_device_id"
        const val ENGINE_LEGACY = "legacy"
        const val ENGINE_NEW = "new"
        const val BACKEND_OBOE = "oboe"
        const val BACKEND_AAUDIO = "aaudio"
        const val BACKEND_AUDIOTRACK = "audiotrack"
        const val BACKEND_UNAVAILABLE = "unavailable"
        const val STREAM_STATE_STOPPED = 0
        const val STREAM_STATE_STARTED = 4
        private const val SAFE_RATE = 48_000
        private const val HIGH_RATE_CHECK_HZ = 88_200
        private const val INITIAL_BACKOFF_MS = 200L
        private const val MAX_BACKOFF_MS = 2_000L
        private const val UNAVAILABLE_FAILURE_THRESHOLD = 5
        private const val TAG = "AudioEngineRouter"
    }
}