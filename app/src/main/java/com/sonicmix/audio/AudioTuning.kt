package com.sonicmix.audio

import android.content.Context
import kotlin.math.pow

/**
 * Developer-mode audio tuning. One immutable snapshot ([Values]) is published atomically; native
 * parameters are pushed on every change and the controller re-applies normalization via [onChanged].
 */
object AudioTuning {
    data class Values(
        // Loudness normalization
        val targetLufs: Float = -11f,
        val maxBoostDb: Float = 12f,
        /** On: never boost a track beyond ceiling + allowance (peak budget). Off: always honour the target LUFS. */
        val peakAwareBoost: Boolean = true,
        /** How many dB the limiter may shave off a track's peaks before normalization stops boosting it. */
        val limiterAllowanceDb: Float = 2f,
        // Per-route digital gain (native clamps route gain to 0..+12 dB)
        val speakerGainDb: Float = 3f,
        val bluetoothGainDb: Float = 5f,
        val wiredGainDb: Float = 5f,
        val globalGainDb: Float = 0f,
        // Limiter
        val ceilingDb: Float = -1f,
        val kneeDb: Float = 0.4f,
        val attackMs: Float = 1.2f,
        val releaseMs: Float = 70f,
        // Deck pre-buffer before a fresh track starts
        val primeMs: Float = 150f,
    )

    val PRESET_CLEAN = Values(
        targetLufs = -14f, limiterAllowanceDb = 0.5f,
        speakerGainDb = 2f, bluetoothGainDb = 3f, wiredGainDb = 3f,
    )
    val PRESET_BALANCED = Values()
    val PRESET_LOUD = Values(
        targetLufs = -9f, limiterAllowanceDb = 3.5f,
        speakerGainDb = 4f, bluetoothGainDb = 6f, wiredGainDb = 6f,
    )

    @Volatile
    var values: Values = Values()
        private set

    /** Invoked on the thread that calls [update]; the controller uses it to refresh deck gains. */
    @Volatile
    var onChanged: (() -> Unit)? = null

    private const val PREFS = "sonicmix_audio_tuning"
    private var loaded = false

    fun dbToLinear(db: Float): Float = 10.0.pow(db / 20.0).toFloat()

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val d = Values()
        values = Values(
            targetLufs = p.getFloat("targetLufs", d.targetLufs),
            maxBoostDb = p.getFloat("maxBoostDb", d.maxBoostDb),
            peakAwareBoost = p.getBoolean("peakAwareBoost", d.peakAwareBoost),
            limiterAllowanceDb = p.getFloat("limiterAllowanceDb", d.limiterAllowanceDb),
            speakerGainDb = p.getFloat("speakerGainDb", d.speakerGainDb),
            bluetoothGainDb = p.getFloat("bluetoothGainDb", d.bluetoothGainDb),
            wiredGainDb = p.getFloat("wiredGainDb", d.wiredGainDb),
            globalGainDb = p.getFloat("globalGainDb", d.globalGainDb),
            ceilingDb = p.getFloat("ceilingDb", d.ceilingDb),
            kneeDb = p.getFloat("kneeDb", d.kneeDb),
            attackMs = p.getFloat("attackMs", d.attackMs),
            releaseMs = p.getFloat("releaseMs", d.releaseMs),
            primeMs = p.getFloat("primeMs", d.primeMs),
        )
        applyNative()
    }

    /** Publish new values, push the native ones, persist, and notify the controller. */
    fun update(context: Context, next: Values) {
        values = next
        applyNative()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putFloat("targetLufs", next.targetLufs)
            .putFloat("maxBoostDb", next.maxBoostDb)
            .putBoolean("peakAwareBoost", next.peakAwareBoost)
            .putFloat("limiterAllowanceDb", next.limiterAllowanceDb)
            .putFloat("speakerGainDb", next.speakerGainDb)
            .putFloat("bluetoothGainDb", next.bluetoothGainDb)
            .putFloat("wiredGainDb", next.wiredGainDb)
            .putFloat("globalGainDb", next.globalGainDb)
            .putFloat("ceilingDb", next.ceilingDb)
            .putFloat("kneeDb", next.kneeDb)
            .putFloat("attackMs", next.attackMs)
            .putFloat("releaseMs", next.releaseMs)
            .putFloat("primeMs", next.primeMs)
            .apply()
        onChanged?.invoke()
    }

    fun applyNative() {
        val v = values
        NativeAudio.nativeSetLimiterParams(v.ceilingDb, v.kneeDb, v.attackMs, v.releaseMs)
        NativeAudio.nativeSetGlobalGainDb(v.globalGainDb)
        NativeAudio.nativeSetPrimeMs(v.primeMs)
    }
}
