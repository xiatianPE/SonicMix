package com.sonicmix.ui

import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.sonicmix.library.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Independent, muted artwork video. It never shares the music player's decoder, audio focus,
 * AudioTrack, Oboe stream, or playback clock.
 */
@Composable
internal fun DynamicCoverArt(
    track: Track,
    modifier: Modifier = Modifier,
    cornerRadius: androidx.compose.ui.unit.Dp = androidx.compose.ui.unit.Dp.Unspecified,
) {
    val context = LocalContext.current
    val enabled = remember(context) {
        context.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
            .getBoolean("dynamic_cover_enabled", false)
    }
    var videoUrl by remember(track.id, enabled) { mutableStateOf<String?>(null) }
    LaunchedEffect(track.id, track.title, track.artist, enabled) {
        videoUrl = if (enabled) withContext(Dispatchers.IO) {
            AppleMusicMotionArtwork.resolve(context, track)
        } else null
    }
    Box(modifier.background(Color.Transparent)) {
        if (videoUrl != null) {
            MutedArtworkVideo(videoUrl!!)
        } else {
            androidx.compose.runtime.CompositionLocalProvider {
                // The caller retains the static poster underneath this layer.
            }
        }
    }
}

@Composable
private fun MutedArtworkVideo(url: String) {
    val context = LocalContext.current
    val player = remember(url) {
        ExoPlayer.Builder(context).build().apply {
            volume = 0f
            repeatMode = Player.REPEAT_MODE_ONE
            setMediaItem(MediaItem.fromUri(url))
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    AndroidView(
        factory = { viewContext ->
            PlayerView(viewContext).apply {
                useController = false
                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                player = player
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                setShutterBackgroundColor(android.graphics.Color.TRANSPARENT)
            }
        },
        update = { it.player = player },
        modifier = Modifier.fillMaxSize()
    )
}

/** Apple Music web catalog lookup. Results (including misses) are cached per local track identity. */
private object AppleMusicMotionArtwork {
    private const val PREFS = "sonicmix_motion_artwork_cache"

    fun resolve(context: Context, track: Track): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = Uri.encode("${track.title.lowercase()}|${track.artist.lowercase()}")
        if (prefs.contains(key)) return prefs.getString(key, null)?.takeIf(String::isNotBlank)
        val found = runCatching { lookup(track) }.getOrNull()
        prefs.edit().putString(key, found.orEmpty()).apply()
        return found
    }

    private fun lookup(track: Track): String? {
        val token = fetchWebToken() ?: return null
        val term = URLEncoder.encode("${track.title} ${track.artist}", "UTF-8")
        val search = getJson(
            "https://amp-api.music.apple.com/v1/catalog/us/search?term=$term&types=songs&limit=8",
            token
        )
        val songs = search.optJSONObject("results")?.optJSONObject("songs")
            ?.optJSONArray("data") ?: return null
        var best: Pair<Int, String>? = null
        for (i in 0 until songs.length()) {
            val item = songs.optJSONObject(i) ?: continue
            val attrs = item.optJSONObject("attributes") ?: continue
            val title = attrs.optString("name")
            val artist = attrs.optString("artistName")
            val score = similarity(track.title, title) * 2 + similarity(track.artist, artist)
            val editorial = attrs.optJSONObject("editorialVideo") ?: continue
            val video = sequenceOf("motionDetailSquare", "motionSquare", "motionDetailTall")
                .mapNotNull { editorial.optJSONObject(it)?.optString("video") }
                .firstOrNull { it.startsWith("https://") || it.startsWith("http://") }
                ?: continue
            if (score >= 2.2 && (best == null || score > best!!.first)) best = score.toInt() to video
        }
        return best?.second
    }

    private fun similarity(a: String, b: String): Double {
        fun norm(s: String) = s.lowercase()
            .replace(Regex("\\(.*?\\)|\\[.*?\\]"), " ")
            .replace(Regex("[^\\p{L}\\p{N}]"), "")
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        if (x.contains(y) || y.contains(x)) return 0.85
        val common = x.toSet().intersect(y.toSet()).size.toDouble()
        return common / maxOf(x.length, y.length)
    }

    private fun fetchWebToken(): String? {
        val html = getText("https://music.apple.com/us/browse")
        val scriptPath = Regex("""src="([^"]*/assets/index[^"]+\\.js)"""")
            .findAll(html).lastOrNull()?.groupValues?.get(1) ?: return null
        val scriptUrl = if (scriptPath.startsWith("http")) scriptPath else "https://music.apple.com$scriptPath"
        val js = getText(scriptUrl)
        val token = Regex("""eyJ[A-Za-z0-9_-]{20,}\\.eyJ[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]{20,}""")
            .find(js)?.value ?: return null
        return token
    }

    private fun getJson(url: String, token: String): JSONObject =
        JSONObject(getText(url, token))

    private fun getText(address: String, token: String? = null): String {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 9000
            connection.readTimeout = 12000
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            connection.setRequestProperty("Origin", "https://music.apple.com")
            connection.setRequestProperty("Referer", "https://music.apple.com/")
            if (token != null) {
                connection.setRequestProperty("Authorization", "Bearer $token")
                connection.setRequestProperty("Music-User-Token", "")
            }
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
