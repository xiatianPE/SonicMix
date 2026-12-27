package com.sonicmix.ui

import android.content.SharedPreferences
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.sonicmix.library.LyricsSourceMode

/**
 * Preference-backed UI settings.
 *
 * Each property is Compose-observable and every setter persists to the existing key so
 * upgrades keep the user's current visual and lyric preferences.
 */
@Stable
class SettingsUiState internal constructor(
    private val preferences: SharedPreferences,
) {
    var coverMotion by mutableStateOf(preferences.getBoolean("cover_motion", true))
        private set

    var dynamicCoverEnabled by mutableStateOf(preferences.getBoolean("dynamic_cover_enabled", false))
        private set

    var showTranslation by mutableStateOf(preferences.getBoolean("lyrics_translation", true))
        private set

    var traditionalToSimplified by mutableStateOf(preferences.getBoolean("lyrics_traditional_to_simplified", false))
        private set

    var onlineLyricsEnabled by mutableStateOf(preferences.getBoolean("lyrics_online_enabled", true))
        private set

    var lyricsSourceMode by mutableStateOf(
        LyricsSourceMode.fromKey(preferences.getString("lyrics_source_mode", null))
    )
        private set

    var immersiveStatusBar by mutableStateOf(preferences.getBoolean("immersive_status_bar", false))
        private set

    var miniSubtitleMode by mutableStateOf(
        preferences.getString("mini_subtitle_mode", "artist") ?: "artist"
    )
        private set

    var flowMode by mutableStateOf(FlowMode.load(preferences))
        private set

    var themeMode by mutableStateOf(
        ThemeMode.fromName(preferences.getString("theme_mode", null))
    )
        private set

    fun updateCoverMotion(value: Boolean) {
        coverMotion = value
        preferences.edit().putBoolean("cover_motion", value).apply()
    }

    fun updateDynamicCoverEnabled(value: Boolean) {
        dynamicCoverEnabled = value
        preferences.edit().putBoolean("dynamic_cover_enabled", value).apply()
    }

    fun updateShowTranslation(value: Boolean) {
        showTranslation = value
        preferences.edit().putBoolean("lyrics_translation", value).apply()
    }

    fun updateTraditionalToSimplified(value: Boolean) {
        traditionalToSimplified = value
        preferences.edit().putBoolean("lyrics_traditional_to_simplified", value).apply()
    }

    fun updateOnlineLyricsEnabled(value: Boolean) {
        onlineLyricsEnabled = value
        preferences.edit().putBoolean("lyrics_online_enabled", value).apply()
    }

    fun updateLyricsSourceMode(value: LyricsSourceMode) {
        lyricsSourceMode = value
        preferences.edit().putString("lyrics_source_mode", value.key).apply()
    }

    fun updateImmersiveStatusBar(value: Boolean) {
        immersiveStatusBar = value
        preferences.edit().putBoolean("immersive_status_bar", value).apply()
    }

    fun updateMiniSubtitleMode(value: String) {
        miniSubtitleMode = value
        preferences.edit().putString("mini_subtitle_mode", value).apply()
    }

    fun updateFlowMode(value: FlowMode) {
        flowMode = value
        preferences.edit().putString("flow_mode", value.key).apply()
    }

    fun updateThemeMode(value: ThemeMode) {
        themeMode = value
        preferences.edit().putString("theme_mode", value.name).apply()
    }
}
