package com.sonicmix

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.util.Log

/**
 * Owns Android audio-focus requests and translates focus changes into callbacks.
 * Playback state and Oboe control remain owned by PlaybackController.
 */
internal class AudioFocusManager(
    context: Context,
    private val handler: Handler,
    private val isPlaying: () -> Boolean,
    private val pausePlayback: (String) -> Unit,
    private val resumePlayback: () -> Unit,
    private val setMasterGain: (Float) -> Unit,
    private val setStatus: (String) -> Unit
) {
    private val audioManager = context.applicationContext.getSystemService(AudioManager::class.java)
    private val audioFocusRequestDelegate = lazy {
        if (Build.VERSION.SDK_INT >= 26) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusListener, handler)
                .setAcceptsDelayedFocusGain(false)
                // Handle ducking in SonicMix so its master-gain policy is applied consistently.
                .setWillPauseWhenDucked(true)
                .build()
        } else {
            null
        }
    }
    private val audioFocusRequest: AudioFocusRequest? by audioFocusRequestDelegate
    @Volatile private var hasFocus = false
    private var focusWasPlaying = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        Log.d("SonicMixFocus", "change=$change isPlaying=${isPlaying()}")
        Log.i(TAG, "Audio focus change=$change playing=${isPlaying()} hasFocus=$hasFocus")
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                hasFocus = false
                focusWasPlaying = false
                if (isPlaying()) pausePlayback("音频焦点已被其他应用占用")
                setMasterGain(1f)
                setStatus("音频焦点已被其他应用占用")
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                focusWasPlaying = isPlaying()
                if (focusWasPlaying) pausePlayback("音频焦点暂时丢失 · 已暂停")
                setStatus("音频焦点暂时丢失 · 已暂停")
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                setMasterGain(0.20f)
                setStatus("其他应用播放 · 已自动降低音量")
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                setMasterGain(1f)
                if (focusWasPlaying) {
                    focusWasPlaying = false
                    resumePlayback()
                }
            }
        }
    }

    /** 取消“焦点归还后自动续播”。 */
    fun cancelPendingResume() { focusWasPlaying = false }

    fun request(): Boolean {
        if (hasFocus) return true
        val manager = audioManager ?: return false
        val granted = if (Build.VERSION.SDK_INT >= 26) {
            val request = audioFocusRequest ?: return false
            manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            manager.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        hasFocus = granted
        Log.i(TAG, "Audio focus request granted=$granted sdk=${Build.VERSION.SDK_INT}")
        return granted
    }

    fun abandon() {
        val manager = audioManager
        if (manager != null) {
            if (Build.VERSION.SDK_INT >= 26) {
                if (audioFocusRequestDelegate.isInitialized()) {
                    audioFocusRequest?.let { manager.abandonAudioFocusRequest(it) }
                }
            } else {
                @Suppress("DEPRECATION")
                manager.abandonAudioFocus(focusListener)
            }
        }
        hasFocus = false
        focusWasPlaying = false
        Log.i(TAG, "Audio focus abandoned")
    }

    private companion object {
        const val TAG = "SonicMixAudioFocus"
    }
}
