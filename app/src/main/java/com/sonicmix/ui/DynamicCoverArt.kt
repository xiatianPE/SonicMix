package com.sonicmix.ui

import android.content.Context
import android.net.Uri
import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.sonicmix.AppLog
import com.sonicmix.library.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

private const val TAG = "DynamicCover"

/**
 * Independent, muted artwork video. It never shares the music player's decoder, audio focus,
 * AudioTrack, Oboe stream, or playback clock (the audio track of the clip is disabled entirely).
 */
@Composable
internal fun DynamicCoverArt(track: Track, modifier: Modifier = Modifier, enabled: Boolean) {
    val context = LocalContext.current
    var videoUrl by remember(track.id, enabled) { mutableStateOf<String?>(null) }
    LaunchedEffect(track.id, track.title, track.artist, track.album, enabled) {
        videoUrl = if (enabled) withContext(Dispatchers.IO) { AppleMusicMotionArtwork.resolve(context, track) } else null
    }
    val url = videoUrl
    if (url != null) Box(modifier) { MutedArtworkVideo(url) }
}

@Composable
private fun MutedArtworkVideo(url: String) {
    val context = LocalContext.current
    var ready by remember(url) { mutableStateOf(false) }
    val alpha by animateFloatAsState(if (ready) 1f else 0f, tween(450), label = "motion-cover-alpha")

    val listener = remember(url) {
        object : Player.Listener {
            override fun onRenderedFirstFrame() { ready = true }
            override fun onPlayerError(error: PlaybackException) {
                ready = false
                AppLog.w(TAG, "动态封面播放失败: ${error.errorCodeName} $url")
            }
        }
    }
    val exoPlayer = remember(url) {
        ExoPlayer.Builder(context).build().apply {
            // 视频里的音轨整个禁用，避免和主播放链路抢 AudioTrack / 音频焦点。
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
            volume = 0f
            repeatMode = Player.REPEAT_MODE_ONE
            addListener(listener)
            setMediaItem(MediaItem.fromUri(url)) // Apple 动态封面是 HLS(.m3u8)，需要 media3-exoplayer-hls
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(exoPlayer) {
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }
    // 用 TextureView 而不是 PlayerView 默认的 SurfaceView：
    // SurfaceView 不跟随 Compose 的圆角裁剪 / 共享元素转场 / 阴影，会表现为方块、错位或直接不显示。
    AndroidView(
        factory = { viewContext ->
            TextureView(viewContext).also { exoPlayer.setVideoTextureView(it) }
        },
        onRelease = { exoPlayer.clearVideoTextureView(it) },
        modifier = Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha }
    )
}

private sealed interface Lookup {
    data class Found(val url: String) : Lookup
    data object Miss : Lookup      // 确认 Apple Music 没有这张专辑的动态封面（可缓存）
    data object Failed : Lookup    // 网络 / 鉴权 / 解析失败（不缓存，下次重试）
}

private class HttpStatusException(val code: Int, url: String) : IOException("HTTP $code $url")

/**
 * Apple Music web catalog lookup.
 * 动态封面挂在「专辑」(album) 的 editorialVideo 上，歌曲(song)对象上没有，所以必须搜专辑。
 */
private object AppleMusicMotionArtwork {
    private const val PREFS = "sonicmix_motion_artwork_cache_v2" // v2：丢弃旧版把“失败”也缓存成“没有”的脏缓存
    private const val MISS_TTL_MS = 3L * 24 * 3600 * 1000
    private const val HIT_TTL_MS = 30L * 24 * 3600 * 1000
    private const val TOKEN_TTL_MS = 6L * 3600 * 1000
    private const val API = "https://amp-api.music.apple.com/v1/catalog"
    private val SQUARE_KEYS = listOf("motionDetailSquare", "motionSquareVideo1x1", "motionSquare")

    @Volatile private var cachedToken: String? = null
    @Volatile private var tokenAt = 0L

    fun resolve(context: Context, track: Track): String? {
        if (track.title.isBlank()) return null
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = Uri.encode("${track.album.lowercase()}|${track.title.lowercase()}|${track.artist.lowercase()}")
        val now = System.currentTimeMillis()

        prefs.getString(key, null)?.let { raw ->
            val ts = raw.substringBefore('|').toLongOrNull() ?: 0L
            val url = raw.substringAfter('|', "")
            if (url.isNotBlank() && now - ts < HIT_TTL_MS) return url
            if (url.isBlank() && now - ts < MISS_TTL_MS) return null
        }

        return when (val r = runCatching { lookup(track) }.getOrElse {
            AppLog.w(TAG, "查询异常: ${it.javaClass.simpleName} ${it.message}"); Lookup.Failed
        }) {
            is Lookup.Found -> {
                AppLog.i(TAG, "命中动态封面: ${track.title} · ${track.artist}")
                prefs.edit().putString(key, "$now|${r.url}").apply(); r.url
            }
            Lookup.Miss -> {
                AppLog.i(TAG, "无动态封面: ${track.title} · ${track.artist}")
                prefs.edit().putString(key, "$now|").apply(); null
            }
            Lookup.Failed -> null
        }
    }

    private fun lookup(track: Track): Lookup {
        val token = token() ?: return Lookup.Failed.also { AppLog.w(TAG, "获取 Apple Music 网页 token 失败") }
        val queries = buildList {
            if (track.album.isNotBlank()) add(track.album to "${track.album} ${track.artist}")
            add(track.title to "${track.title} ${track.artist}")
        }
        var hadError = false
        for (storefront in storefronts(track)) {
            for ((targetName, term) in queries) {
                try {
                    searchAlbums(storefront, term, targetName, track.artist, token)?.let { return Lookup.Found(it) }
                } catch (e: HttpStatusException) {
                    hadError = true
                    AppLog.w(TAG, "请求失败 $storefront: ${e.message}")
                    if (e.code == 401 || e.code == 403) { cachedToken = null; return Lookup.Failed }
                } catch (e: Exception) {
                    hadError = true
                    AppLog.w(TAG, "请求异常 $storefront: ${e.javaClass.simpleName} ${e.message}")
                }
            }
        }
        return if (hadError) Lookup.Failed else Lookup.Miss
    }

    private fun storefronts(track: Track): List<String> {
        val cjk = Regex("[\\u3040-\\u30ff\\u3400-\\u9fff\\uac00-\\ud7af]")
        val text = "${track.title}${track.artist}${track.album}"
        return if (cjk.containsMatchIn(text)) listOf("cn", "tw", "jp", "us") else listOf("us", "gb", "jp")
    }

    private class Candidate(val score: Double, val id: String, val inlineVideo: String?)

    private fun searchAlbums(storefront: String, term: String, targetName: String, artist: String, token: String): String? {
        val enc = URLEncoder.encode(term, "UTF-8")
        val json = getJson("$API/$storefront/search?term=$enc&types=albums&limit=10&extend=editorialVideo", token)
        val albums = json.optJSONObject("results")?.optJSONObject("albums")?.optJSONArray("data") ?: return null
        val candidates = ArrayList<Candidate>()
        for (i in 0 until albums.length()) {
            val item = albums.optJSONObject(i) ?: continue
            val attrs = item.optJSONObject("attributes") ?: continue
            val nameSim = similarity(targetName, attrs.optString("name"))
            val artistSim = artistSimilarity(artist, attrs.optString("artistName"))
            if (nameSim < 0.85 || artistSim < 0.5) continue
            candidates += Candidate(nameSim * 2 + artistSim, item.optString("id"), pickVideo(attrs))
        }
        // 搜索结果里没带 editorialVideo 时，再按专辑 id 单独取一次详情。
        for (c in candidates.sortedByDescending { it.score }.take(3)) {
            c.inlineVideo?.let { return it }
            if (c.id.isBlank()) continue
            val detail = runCatching { getJson("$API/$storefront/albums/${c.id}?extend=editorialVideo", token) }.getOrNull()
            val attrs = detail?.optJSONArray("data")?.optJSONObject(0)?.optJSONObject("attributes") ?: continue
            pickVideo(attrs)?.let { return it }
        }
        return null
    }

    private fun pickVideo(attrs: JSONObject): String? {
        val editorial = attrs.optJSONObject("editorialVideo") ?: return null
        return SQUARE_KEYS.asSequence()
            .mapNotNull { editorial.optJSONObject(it)?.optString("video") }
            .firstOrNull { it.startsWith("https://") || it.startsWith("http://") }
    }

    private fun norm(s: String) = s.lowercase()
        .replace(Regex("\\(.*?\\)|\\[.*?\\]|（.*?）"), " ")
        .replace(Regex("\\s*-\\s*(single|ep)\\s*$"), "")
        .replace(Regex("[^\\p{L}\\p{N}]"), "")

    private fun similarity(a: String, b: String): Double {
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        if (x.contains(y) || y.contains(x)) return 0.85
        fun bigrams(s: String) = if (s.length < 2) setOf(s) else (0 until s.length - 1).map { s.substring(it, it + 2) }.toSet()
        val bx = bigrams(x)
        val by = bigrams(y)
        return 2.0 * bx.intersect(by).size / (bx.size + by.size)
    }

    /** 本地标签常写成 "A/B"、"A; B"、"A feat. B"，Apple 则是 "A & B"，只要有一位艺人对上就算。 */
    private fun artistSimilarity(local: String, remote: String): Double {
        val l = norm(local)
        if (l.isEmpty() || local.contains("unknown", ignoreCase = true) || local.contains("未知")) return 0.5
        val r = norm(remote)
        if (r.isEmpty()) return 0.0
        if (r.contains(l) || l.contains(r)) return 1.0
        val tokens = local.split(Regex("[/;,&、，+]|\\s+feat\\.?\\s+|\\s+ft\\.?\\s+|\\s+x\\s+", RegexOption.IGNORE_CASE))
            .map(::norm).filter { it.isNotEmpty() }
        return tokens.maxOfOrNull { if (r.contains(it)) 1.0 else similarity(it, remote) } ?: 0.0
    }

    // ---- token ----

    private fun token(): String? {
        val now = System.currentTimeMillis()
        cachedToken?.takeIf { now - tokenAt < TOKEN_TTL_MS }?.let { return it }
        val fresh = runCatching { fetchWebToken() }.getOrNull()
        if (fresh != null) { cachedToken = fresh; tokenAt = now }
        return fresh
    }

    private val jwt = Regex("""eyJ[A-Za-z0-9_-]{20,}\.eyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{20,}""")

    private fun fetchWebToken(): String? {
        val html = getText("https://music.apple.com/us/browse")
        // 部分版本把 token 直接放在 <meta> 配置里（URL 编码）。
        jwt.find(runCatching { java.net.URLDecoder.decode(html, "UTF-8") }.getOrDefault(html))?.let { return it.value }
        val scripts = Regex("""src="([^"]*/assets/[^"]+\.js)"""").findAll(html).map { it.groupValues[1] }.toList()
        // index*.js 优先，其余作为兜底。
        for (path in scripts.sortedBy { if (it.contains("/index")) 0 else 1 }.take(6)) {
            val url = if (path.startsWith("http")) path else "https://music.apple.com$path"
            val js = runCatching { getText(url) }.getOrNull() ?: continue
            jwt.find(js)?.let { return it.value }
        }
        return null
    }

    // ---- http ----

    private fun getJson(url: String, token: String): JSONObject = JSONObject(getText(url, token))

    private fun getText(address: String, token: String? = null): String {
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 9000
            connection.readTimeout = 12000
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
            connection.setRequestProperty("Origin", "https://music.apple.com")
            connection.setRequestProperty("Referer", "https://music.apple.com/")
            if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            val code = connection.responseCode
            if (code >= 400) throw HttpStatusException(code, address.substringBefore('?'))
            return connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
