package com.sonicmix.library

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

data class LyricLine(
    val timeMs: Long,
    val originalText: String,
    val translatedText: String = ""
) {
    val text: String get() = originalText
}

data class LyricsResult(
    val lines: List<LyricLine>,
    val synced: Boolean,
    val source: String
) {
    val isEmpty: Boolean get() = lines.isEmpty()
}

/** Local LRC wins, followed by a persistent per-track cache and LRCLIB. */
object LyricsRepository {
    fun load(context: Context, track: Track): LyricsResult {
        loadLocalLrc(track)?.let { return it }
        loadCache(context, track)?.let { return it }
        return try {
            loadFromLrclib(track)?.also { result ->
                if (!result.isEmpty) saveCache(context, track, result)
            } ?: LyricsResult(emptyList(), false, "未找到匹配歌词")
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

    private fun loadFromLrclib(track: Track): LyricsResult? {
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
            }.maxByOrNull { it.second }?.first
        return best?.let { extractLyrics(it, "LRCLIB 搜索") }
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

        // Some lyric providers expose a separate translation field. Pair it by line order.
        val plain = json.optString("plainLyrics").trim()
        val translated = sequenceOf("translatedLyrics", "translationLyrics", "translation")
            .map { json.optString(it).trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        if (plain.isNotEmpty()) {
            val originals = plain.lines().filter { it.isNotBlank() }.map { it.trim() }
            val translations = translated.lines().filter { it.isNotBlank() }.map { it.trim() }
            return LyricsResult(
                originals.mapIndexed { index, text -> LyricLine(-1L, text, translations.getOrNull(index).orEmpty()) },
                false,
                "$source · 纯文本"
            )
        }
        return null
    }

    private fun parseLrc(raw: String): List<LyricLine> {
        val timeTag = Regex("\\[(\\d{1,2}):(\\d{2})(?:[.:](\\d{1,3}))?]")
        val grouped = linkedMapOf<Long, MutableList<String>>()
        raw.lineSequence().forEach { line ->
            val matches = timeTag.findAll(line).toList()
            val lyric = line.replace(timeTag, "").trim()
            if (matches.isEmpty() || lyric.isEmpty()) return@forEach
            val pieces = splitInlineTranslation(lyric)
            matches.forEach { match ->
                val minutes = match.groupValues[1].toLongOrNull() ?: 0L
                val seconds = match.groupValues[2].toLongOrNull() ?: 0L
                val fractionRaw = match.groupValues[3]
                val fraction = when (fractionRaw.length) {
                    1 -> (fractionRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fractionRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fractionRaw.toLongOrNull() ?: 0L
                }
                val timestamp = (minutes * 60L + seconds) * 1_000L + fraction
                grouped.getOrPut(timestamp) { mutableListOf() }.addAll(pieces)
            }
        }
        return grouped.toSortedMap().mapNotNull { (time, parts) ->
            val nonBlank = parts.map { it.trim() }.filter { it.isNotEmpty() }
            if (nonBlank.isEmpty()) null
            else LyricLine(time, nonBlank.first(), nonBlank.drop(1).joinToString(" ").trim())
        }
    }

    private fun splitInlineTranslation(text: String): List<String> {
        val quoted = Regex("^「(.+?)」\\s*(?:/|／|｜|\\|)?\\s*「(.+?)」$").matchEntire(text)
        if (quoted != null) return listOf(quoted.groupValues[1], quoted.groupValues[2])
        val separated = Regex("\\s*(?:/|／|｜|\\|)\\s*").split(text, limit = 2)
        return if (separated.size == 2 && separated.all { it.isNotBlank() }) separated else listOf(text)
    }

    private fun cacheFile(context: Context, track: Track): File {
        val key = "${track.filePath}|${track.modifiedTimeSec}|${track.title}|${track.artist}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(context.cacheDir, "lyrics-cache").apply { mkdirs() }, "$digest.json")
    }

    private fun loadCache(context: Context, track: Track): LyricsResult? = runCatching {
        val file = cacheFile(context, track)
        if (!file.isFile) return null
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val lines = json.getJSONArray("lines")
        val parsed = (0 until lines.length()).mapNotNull { index ->
            val item = lines.optJSONObject(index) ?: return@mapNotNull null
            LyricLine(item.optLong("timeMs", -1L), item.optString("original"), item.optString("translated"))
        }
        parsed.takeIf { it.isNotEmpty() }?.let {
            LyricsResult(it, json.optBoolean("synced"), "本地歌词缓存")
        }
    }.getOrNull()

    private fun saveCache(context: Context, track: Track, result: LyricsResult) {
        runCatching {
            val lines = JSONArray()
            result.lines.forEach { line ->
                lines.put(JSONObject().put("timeMs", line.timeMs)
                    .put("original", line.originalText).put("translated", line.translatedText))
            }
            val json = JSONObject().put("synced", result.synced).put("lines", lines)
            cacheFile(context, track).writeText(json.toString(), Charsets.UTF_8)
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value.trim(), Charsets.UTF_8.name())
}
