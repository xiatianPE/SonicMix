package com.sonicmix.library

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class LyricLine(val timeMs: Long, val text: String)

data class LyricsResult(
    val lines: List<LyricLine>,
    val synced: Boolean,
    val source: String
) {
    val isEmpty: Boolean get() = lines.isEmpty()
}

/**
 * Loads a readable same-folder LRC file first, then queries LRCLIB.
 * Call from Dispatchers.IO; HTTP connections have bounded timeouts.
 */
object LyricsRepository {
    fun load(context: Context, track: Track): LyricsResult {
        loadLocalLrc(track)?.let { return it }
        return try {
            loadFromLrclib(track)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            LyricsResult(emptyList(), false, "获取歌词失败")
        }
    }

    private fun loadLocalLrc(track: Track): LyricsResult? {
        val path = track.filePath
        if (path.startsWith("content://") || path.startsWith("file://")) return null
        val audio = File(path)
        val candidates = listOf(
            File(audio.parentFile, audio.nameWithoutExtension + ".lrc"),
            File(audio.parentFile, audio.nameWithoutExtension + ".LRC")
        )
        val file = candidates.firstOrNull { it.isFile && it.canRead() } ?: return null
        val lines = parseLrc(file.readText(Charsets.UTF_8))
        return lines.takeIf { it.isNotEmpty() }?.let { LyricsResult(it, true, "本地 LRC") }
    }

    private fun loadFromLrclib(track: Track): LyricsResult {
        val exactQuery = buildList {
            add("track_name" to track.title)
            add("artist_name" to track.artist)
            if (track.album.isNotBlank()) add("album_name" to track.album)
            add("duration" to (track.durationMs / 1000L).toString())
        }.joinToString("&") { (key, value) -> "$key=${encode(value)}" }

        requestJson("https://lrclib.net/api/get?$exactQuery")?.let { exact ->
            extractLyrics(exact, "LRCLIB")?.let { return it }
        }

        val searchQuery = encode("${track.title} ${track.artist}")
        val search = requestArray("https://lrclib.net/api/search?q=$searchQuery")
        val best = (0 until search.length()).mapNotNull { search.optJSONObject(it) }
            .mapNotNull { candidate ->
                var score = 0
                if (candidate.optString("trackName").equals(track.title, true)) score += 4
                if (candidate.optString("artistName").equals(track.artist, true)) score += 4
                if (track.album.isNotBlank() && candidate.optString("albumName").equals(track.album, true)) score += 1
                val seconds = candidate.optDouble("duration", -1.0)
                if (seconds >= 0 && kotlin.math.abs(seconds - track.durationMs / 1000.0) <= 3.0) score += 2
                if (score >= 4) candidate to score else null
            }
            .maxByOrNull { it.second }
            ?.first
        return best?.let { extractLyrics(it, "LRCLIB 搜索") }
            ?: LyricsResult(emptyList(), false, "未找到匹配歌词")
    }

    private fun requestJson(url: String): JSONObject? {
        val body = request(url) ?: return null
        return runCatching { JSONObject(body) }.getOrNull()
    }

    private fun requestArray(url: String): JSONArray {
        val body = request(url) ?: return JSONArray()
        return runCatching { JSONArray(body) }.getOrDefault(JSONArray())
    }

    private fun request(url: String): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", "SonicMix/0.2 (Android music player)")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun extractLyrics(json: JSONObject, source: String): LyricsResult? {
        val synced = json.optString("syncedLyrics").trim()
        if (synced.isNotEmpty()) {
            val parsed = parseLrc(synced)
            if (parsed.isNotEmpty()) return LyricsResult(parsed, true, source)
        }
        val plain = json.optString("plainLyrics").trim()
        if (plain.isNotEmpty()) {
            return LyricsResult(
                plain.lines().filter { it.isNotBlank() }.map { LyricLine(-1L, it.trim()) },
                false,
                "$source · 纯文本"
            )
        }
        return null
    }

    private fun parseLrc(raw: String): List<LyricLine> {
        val timeTag = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?]")
        return raw.lineSequence().flatMap { line ->
            val matches = timeTag.findAll(line).toList()
            val text = line.replace(timeTag, "").trim()
            if (matches.isEmpty() || text.isEmpty()) emptySequence()
            else matches.asSequence().map { match ->
                val minutes = match.groupValues[1].toLongOrNull() ?: 0L
                val seconds = match.groupValues[2].toLongOrNull() ?: 0L
                val fractionRaw = match.groupValues[3]
                val fraction = when (fractionRaw.length) {
                    1 -> (fractionRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fractionRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fractionRaw.toLongOrNull() ?: 0L
                }
                LyricLine((minutes * 60L + seconds) * 1_000L + fraction, text)
            }
        }.sortedBy { it.timeMs }.toList()
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value.trim(), Charsets.UTF_8.name())
}
