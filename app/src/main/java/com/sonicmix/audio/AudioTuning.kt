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
        val targetLufs: Float = -12f,
        val maxBoostDb: Float = 12f,
        /** On: never boost a track beyond ceiling + allowance (peak budget). Off: always honour the target LUFS. */
        val peakAwareBoost: Boolean = true,
        /** How many dB the limiter may shave off a track's peaks before normalization stops boosting it. */
        val limiterAllowanceDb: Float = 4.0f,
        // Per-route digital gain (native clamps route gain to 0..+12 dB)
        val speakerGainDb: Float = 2f,
        val bluetoothGainDb: Float = 3f,
        val wiredGainDb: Float = 3f,
        val globalGainDb: Float = 0f,
        // Limiter
        /** Off: no limiting; normalization then caps every track strictly at the ceiling (allowance 0), so nothing hard-clips. */
        val limiterEnabled: Boolean = true,
        val ceilingDb: Float = -1f,
        val kneeDb: Float = 1.0f,
        val attackMs: Float = 1.5f,
        val releaseMs: Float = 120f,
        // Deck pre-buffer before a fresh track starts
        val primeMs: Float = 150f,
    )

    val PRESET_CLEAN = Values(
        targetLufs = -14f, limiterAllowanceDb = 0.5f,
        speakerGainDb = 2f, bluetoothGainDb = 3f, wiredGainDb = 3f,
    )
    val PRESET_BALANCED = Values()
    val PRESET_LOUD = Values(
        targetLufs = -9f, limiterAllowanceDb = 6f,
        speakerGainDb = 4f, bluetoothGainDb = 6f, wiredGainDb = 6f,
    )

    @Volatile
    var values: Values = Values()
        private set

    /** Invoked on the thread that calls [update]; the controller uses it to refresh deck gains. */
    @Volatile
    var onChanged: (() -> Unit)? = null

    private const val PREFS = "sonicmix_audio_tuning"
    /** Bump when defaults change so old saved values (e.g. the harsh limiter) are replaced. */
    private const val TUNING_VERSION = 3
    private var loaded = false

    fun dbToLinear(db: Float): Float = 10.0.pow(db / 20.0).toFloat()

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val d = Values()
        val savedVersion = p.getInt("tuningVersion", 1)
        if (savedVersion < 2) {
            p.edit().clear().putInt("tuningVersion", TUNING_VERSION).apply()
        } else if (savedVersion < TUNING_VERSION) {
            // v3: the limiter allowance default went up (2.5 -> 4 dB). Only that value is reset,
            // so the user's other tuning (route gains, target, on/off switches) is kept.
            p.edit().remove("limiterAllowanceDb").putInt("tuningVersion", TUNING_VERSION).apply()
        }
        values = Values(
            targetLufs = p.getFloat("targetLufs", d.targetLufs),
            maxBoostDb = p.getFloat("maxBoostDb", d.maxBoostDb),
            peakAwareBoost = p.getBoolean("peakAwareBoost", d.peakAwareBoost),
            limiterAllowanceDb = p.getFloat("limiterAllowanceDb", d.limiterAllowanceDb),
            speakerGainDb = p.getFloat("speakerGainDb", d.speakerGainDb),
            bluetoothGainDb = p.getFloat("bluetoothGainDb", d.bluetoothGainDb),
            wiredGainDb = p.getFloat("wiredGainDb", d.wiredGainDb),
            globalGainDb = p.getFloat("globalGainDb", d.globalGainDb),
            limiterEnabled = p.getBoolean("limiterEnabled", d.limiterEnabled),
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
            .putBoolean("limiterEnabled", next.limiterEnabled)
            .putFloat("ceilingDb", next.ceilingDb)
            .putFloat("kneeDb", next.kneeDb)
            .putFloat("attackMs", next.attackMs)
            .putFloat("releaseMs", next.releaseMs)
            .putFloat("primeMs", next.primeMs)
            .putInt("tuningVersion", TUNING_VERSION)
            .apply()
        onChanged?.invoke()
    }

    fun applyNative() {
        val v = values
        NativeAudio.nativeSetLimiterEnabled(v.limiterEnabled)
        NativeAudio.nativeSetLimiterParams(v.ceilingDb, v.kneeDb, v.attackMs, v.releaseMs)
        NativeAudio.nativeSetGlobalGainDb(v.globalGainDb)
        NativeAudio.nativeSetPrimeMs(v.primeMs)
    }
}
