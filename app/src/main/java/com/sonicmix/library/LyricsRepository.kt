package com.sonicmix.library

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import kotlin.math.abs
import java.util.concurrent.ConcurrentHashMap

data class LyricWord(
    val timeMs: Long,
    val text: String,
    /** 这个字/音节唱多久；0 表示文件里没给（界面会用下一个字的起点估算）。 */
    val durationMs: Long = 0L,
    /** 这个字后面原文里是否有空格（英文逐字歌词需要，中日文一般为 false）。 */
    val spaceAfter: Boolean = false
)

data class LyricLine(
    val timeMs: Long,
    val originalText: String,
    val translatedText: String = "",
    val wordTimings: List<LyricWord> = emptyList()
) {
    val text: String get() = originalText
}

data class LyricsResult(
    val lines: List<LyricLine>,
    val synced: Boolean,
    val source: String
) {
    val isEmpty: Boolean get() = lines.isEmpty()
    val hasTranslation: Boolean get() = lines.any { it.translatedText.isNotBlank() }
}

/** 二分查找：返回最后一个 timeMs <= positionMs 的行；还没唱到第一句时返回 -1。仅对已同步歌词使用。 */
fun List<LyricLine>.activeIndexAt(positionMs: Long): Int {
    var lo = 0
    var hi = size - 1
    var answer = -1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        if (this[mid].timeMs <= positionMs) {
            answer = mid
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return answer
}

/**
 * 歌词来源优先级：音频内嵌标签 > 同名 TTML/LRC 文件 > 本地缓存 > 可选在线源。
 * 在线源由设置开关控制；关闭时不会发起网络请求。
 */
object LyricsRepository {
    private const val CACHE_DIR = "lyrics-cache-v5" // v5：内嵌歌词与 TTML 逐字时间轴
    private val preloaded = ConcurrentHashMap<String, LyricsResult>()
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    private val TIME_TAG = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    private val WORD_TAG = Regex("<(?:\\d{1,3}:)?\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?>") // 增强 LRC 逐字标签，支持 mm:ss 与 hh:mm:ss
    private val QUOTED_PAIR = Regex("^「(.+?)」\\s*(?:/|／|｜|\\|)?\\s*「(.+?)」$")
    // 只在「前后有空格的 / |」或全角 ／｜ 处拆分，避免把 AC/DC、1/2 这类误拆
    private val INLINE_SPLIT = Regex("\\s+[/|]\\s+|\\s*[｜／]\\s*")
    private val BRACKETS = Regex("[\\(（\\[【].*?[\\)）\\]】]")
    private val NOISE = Regex("[\\s\\p{Punct}·・，。、！？：；“”‘’]+")

    private val TRANSLATION_SUFFIXES = listOf(
        ".trans.lrc", ".tr.lrc", ".zh.lrc", ".cn.lrc", ".chs.lrc",
        "_trans.lrc", "_tr.lrc", ".translation.lrc", ".tlrc"
    )

    private fun preloadKey(track: Track): String =
        "${track.id}|${track.filePath}|${track.modifiedTimeSec}"

    suspend fun load(context: Context, track: Track, allowOnline: Boolean = true): LyricsResult {
        preloaded.remove(preloadKey(track))?.let { return it }
        return loadUncached(context, track, allowOnline)
    }

    fun peekPreloaded(track: Track): LyricsResult? = preloaded[preloadKey(track)]

    /** 在当前歌曲播放期间准备下一首歌词；结果按曲目身份缓存，切歌时直接交付。 */
    suspend fun preload(context: Context, track: Track, allowOnline: Boolean = true) {
        val key = preloadKey(track)
        if (preloaded.containsKey(key)) return
        val result = loadUncached(context, track, allowOnline)
        if (!result.isEmpty) preloaded[key] = result
        while (preloaded.size > 4) {
            val oldest = preloaded.keys.firstOrNull() ?: break
            preloaded.remove(oldest)
        }
    }

    private suspend fun loadUncached(context: Context, track: Track, allowOnline: Boolean): LyricsResult {
        runCatchingCancellable { EmbeddedLyricsParser.read(context, track) }
            .getOrNull()?.takeUnless { it.isEmpty }?.let { return it }
        runCatchingCancellable { EmbeddedLyricsParser.readSidecar(track) }
            .getOrNull()?.takeUnless { it.isEmpty }?.let { return it }
        runCatchingCancellable { loadLocalLrc(track) }.getOrNull()?.let { return it }
        runCatchingCancellable { loadCache(context, track) }.getOrNull()?.let { return it }
        if (!allowOnline) return LyricsResult(emptyList(), false, "未找到本地歌词")
        return loadOnline(context, track)
    }

    /** 给内嵌歌词解析器使用：支持标准 LRC 与增强逐字时间标签。 */
    internal fun parseEmbeddedLrc(raw: String): List<LyricLine> = parseLrc(raw, splitInline = false)

    // ───────────────────────── 本地 ─────────────────────────

    private fun loadLocalLrc(track: Track): LyricsResult? {
        val path = track.filePath
        if (path.startsWith("content://") || path.startsWith("file://")) return null
        val audio = File(path)
        val dir = audio.parentFile ?: return null
        val base = audio.nameWithoutExtension
        val main = listOf("$base.lrc", "$base.LRC").map { File(dir, it) }
            .firstOrNull { it.isFile && it.canRead() } ?: return null
        var lines = parseLrc(readLrcText(main))
        if (lines.isEmpty()) return null
        if (lines.none { it.translatedText.isNotBlank() }) {
            val sidecar = TRANSLATION_SUFFIXES.map { File(dir, base + it) }
                .firstOrNull { it.isFile && it.canRead() }
            if (sidecar != null) lines = mergeTranslation(lines, parseTranslationLrc(readLrcText(sidecar)))
        }
        val result = LyricsResult(lines, true, "本地 LRC")
        return if (result.hasTranslation) result.copy(source = "本地 LRC · 双语") else result
    }

    /** 优先按 UTF-8 严格解码，失败再按 GBK（很多中文 LRC 是 GBK 编码），并处理 BOM。 */
    private fun readLrcText(file: File): String {
        val bytes = file.readBytes()
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte())
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        val offset = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset))
                .toString()
        } catch (_: CharacterCodingException) {
            String(bytes, offset, bytes.size - offset, Charset.forName("GBK"))
        }
    }

    // ───────────────────────── 在线 ─────────────────────────

    private suspend fun loadOnline(context: Context, track: Track): LyricsResult = coroutineScope {
        val lrclibJob = async { attempt { loadFromLrclib(track) } }
        val neteaseJob = async { attempt { loadFromNetease(track) } }
        val lrclibRun = lrclibJob.await()
        val neteaseRun = neteaseJob.await()
        val lrclib = lrclibRun.getOrNull()?.takeUnless { it.isEmpty }
        val netease = neteaseRun.getOrNull()?.takeUnless { it.isEmpty }

        val chosen = when {
            netease != null && netease.hasTranslation -> netease
            lrclib != null -> lrclib
            netease != null -> netease
            lrclibRun.isFailure && neteaseRun.isFailure -> return@coroutineScope LyricsResult(emptyList(), false, "获取歌词失败")
            else -> return@coroutineScope LyricsResult(emptyList(), false, "未找到匹配歌词")
        }
        // 某个来源请求失败时，不把「没有译文」的结果写进缓存，下次打开还能再试一次拿双语
        if (chosen.hasTranslation || (lrclibRun.isSuccess && neteaseRun.isSuccess)) saveCache(context, track, chosen)
        chosen
    }

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        Result.failure(e)
    }

    private inline fun <T> attempt(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun loadFromLrclib(track: Track): LyricsResult? {
        val exactQuery = buildList {
            add("track_name" to track.title)
            add("artist_name" to track.artist)
            if (track.album.isNotBlank()) add("album_name" to track.album)
            add("duration" to (track.durationMs / 1000L).toString())
        }.joinToString("&") { (key, value) -> "$key=${encode(value)}" }

        requestJson("https://lrclib.net/api/get?$exactQuery")?.let { exact ->
            extractLrclib(exact, "LRCLIB")?.let { return it }
        }

        val searchQuery = encode("${track.title} ${track.artist}")
        val search = requestArray("https://lrclib.net/api/search?q=$searchQuery")
        val titleN = norm(track.title)
        val artistN = norm(track.artist)
        val best = (0 until search.length()).mapNotNull { search.optJSONObject(it) }
            .mapNotNull { candidate ->
                var score = 0
                if (norm(candidate.optString("trackName")) == titleN) score += 4
                if (norm(candidate.optString("artistName")) == artistN) score += 4
                if (track.album.isNotBlank() && candidate.optString("albumName").equals(track.album, true)) score += 1
                val seconds = candidate.optDouble("duration", -1.0)
                if (seconds >= 0 && abs(seconds - track.durationMs / 1000.0) <= 3.0) score += 2
                if (score >= 4) candidate to score else null
            }.maxByOrNull { it.second }?.first
        return best?.let { extractLrclib(it, "LRCLIB 搜索") }
    }

    private fun extractLrclib(json: JSONObject, source: String): LyricsResult? {
        val synced = json.optString("syncedLyrics").trim()
        if (synced.isNotEmpty()) {
            val parsed = parseLrc(synced)
            if (parsed.isNotEmpty()) return LyricsResult(parsed, true, source)
        }
        val plain = json.optString("plainLyrics").trim()
        if (plain.isNotEmpty()) {
            val originals = plain.lines().filter { it.isNotBlank() }.map { it.trim() }
            return LyricsResult(originals.map { LyricLine(-1L, it) }, false, "$source · 纯文本")
        }
        return null
    }

    /**
     * 网易云的非官方公开接口，只用来补充译文（LRCLIB 没有翻译）。
     * 接口随时可能变动或不可用，所有失败都会被吞掉并回退到 LRCLIB。
     */
    private fun loadFromNetease(track: Track): LyricsResult? {
        val artistKnown = !isUnknown(track.artist)
        val keyword = if (artistKnown) "${track.title} ${track.artist}" else track.title
        val headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://music.163.com/")
        val search = requestJson(
            "https://music.163.com/api/search/get/web?csrf_token=&type=1&offset=0&total=true&limit=8&s=${encode(keyword)}",
            headers
        ) ?: return null
        val songs = search.optJSONObject("result")?.optJSONArray("songs") ?: return null

        val titleN = norm(track.title)
        val artistN = norm(track.artist)
        var bestId = -1L
        var bestScore = 0
        for (i in 0 until songs.length()) {
            val song = songs.optJSONObject(i) ?: continue
            val titleScore = norm(song.optString("name")).let { name ->
                when {
                    name.isEmpty() || titleN.isEmpty() -> 0
                    name == titleN -> 4
                    name.contains(titleN) || titleN.contains(name) -> 2
                    else -> 0
                }
            }
            if (titleScore == 0) continue
            val artists = song.optJSONArray("artists") ?: song.optJSONArray("ar")
            val artistScore = if (artistKnown && artists != null &&
                (0 until artists.length()).any { idx ->
                    val n = norm(artists.optJSONObject(idx)?.optString("name").orEmpty())
                    n.isNotEmpty() && (artistN.contains(n) || n.contains(artistN))
                }) 3 else 0
            val duration = song.optLong("duration", song.optLong("dt", -1L))
            val durationScore = if (duration >= 0 && abs(duration - track.durationMs) <= 3_000L) 3 else 0
            val total = titleScore + artistScore + durationScore
            if ((artistScore > 0 || durationScore > 0) && total >= 5 && total > bestScore) {
                bestScore = total
                bestId = song.optLong("id", -1L)
            }
        }
        if (bestId <= 0L) return null

        val lyric = requestJson("https://music.163.com/api/song/lyric?id=$bestId&lv=1&kv=1&tv=-1", headers) ?: return null
        val original = parseLrc(lyric.optJSONObject("lrc")?.optString("lyric").orEmpty(), splitInline = false)
        if (original.isEmpty()) return null
        val translatedRaw = lyric.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        val merged = if (translatedRaw.isNotBlank()) mergeTranslation(original, parseTranslationLrc(translatedRaw)) else original
        val result = LyricsResult(merged, true, "网易云")
        return if (result.hasTranslation) result.copy(source = "网易云 · 双语") else result
    }

    private fun requestJson(url: String, headers: Map<String, String> = emptyMap()): JSONObject? {
        val body = request(url, headers) ?: return null
        return runCatching { JSONObject(body) }.getOrNull()
    }

    private fun requestArray(url: String): JSONArray {
        val body = request(url) ?: return JSONArray()
        return runCatching { JSONArray(body) }.getOrDefault(JSONArray())
    }

    private fun request(url: String, headers: Map<String, String> = emptyMap()): String? {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6_000
            readTimeout = 6_000
            setRequestProperty("User-Agent", "SonicMix/0.2 (Android music player)")
            setRequestProperty("Accept", "application/json")
            headers.forEach { (key, value) -> setRequestProperty(key, value) }
        }
        return try {
            if (connection.responseCode !in 200..299) null
            else connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    // ───────────────────────── 解析 / 合并 ─────────────────────────

    /**
     * 解析 LRC。双语的几种常见写法都支持：
     * 1. 同一时间戳连续两行（第一行原文、之后为译文）
     * 2. 单行内「原文 / 译文」「原文｜译文」「「原文」「译文」」
     */
    private fun parseLrc(raw: String, splitInline: Boolean = true): List<LyricLine> {
        val grouped = linkedMapOf<Long, MutableList<LyricLine>>()
        raw.lineSequence().forEach { line ->
            val matches = TIME_TAG.findAll(line).toList()
            val lyric = line.replace(TIME_TAG, "").replace(WORD_TAG, "").trim()
            if (matches.isEmpty() || lyric.isEmpty()) return@forEach
            val pieces = if (splitInline) splitInlineTranslation(lyric) else listOf(lyric)
            val wordTimings = if (pieces.size == 1) parseWordTimings(line) else emptyList()
            matches.forEach { match ->
                val minutes = match.groupValues[1].toLongOrNull() ?: 0L
                val seconds = match.groupValues[2].toLongOrNull() ?: 0L
                val fractionRaw = match.groupValues[3]
                val fraction = when (fractionRaw.length) {
                    0 -> 0L
                    1 -> (fractionRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fractionRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fractionRaw.toLongOrNull() ?: 0L
                }
                val timestamp = (minutes * 60L + seconds) * 1_000L + fraction
                grouped.getOrPut(timestamp) { mutableListOf() }.add(
                    LyricLine(timestamp, pieces.first(), pieces.drop(1).joinToString(" ").trim(), wordTimings)
                )
            }
        }
        return grouped.toSortedMap().mapNotNull { (time, entries) ->
            val nonBlank = entries.filter { it.originalText.isNotBlank() }
            if (nonBlank.isEmpty()) null
            else LyricLine(
                time,
                nonBlank.first().originalText,
                nonBlank.drop(1).joinToString(" ") { it.originalText }.ifBlank { nonBlank.first().translatedText },
                nonBlank.first().wordTimings
            )
        }
    }

    /**
     * 解析逐字 LRC（`<mm:ss.xx>字`）。保留绝对时间戳、每个字的时长（取到下一个标签，
     * 行尾的空标签可当作结束时间）以及字间空格，供歌词页做逐字扫光。
     */
    private fun parseWordTimings(line: String): List<LyricWord> {
        val tags = WORD_TAG.findAll(line).toList()
        if (tags.isEmpty()) return emptyList()
        // 第一个逐字标签之前还有文字：无法和时间对齐，退回整行高亮
        if (line.substring(0, tags.first().range.first).replace(TIME_TAG, "").isNotBlank()) return emptyList()
        val segments = tags.mapIndexedNotNull { index, tag ->
            val time = parseTagTime(tag.value) ?: return@mapIndexedNotNull null
            val end = tags.getOrNull(index + 1)?.range?.first ?: line.length
            time to line.substring(tag.range.last + 1, end)
        }
        val words = ArrayList<LyricWord>()
        segments.forEachIndexed { index, (time, raw) ->
            val text = raw.trim()
            if (text.isEmpty()) {
                // 纯空白片段：只表示上一个字后面有空格
                if (raw.isNotEmpty() && words.isNotEmpty()) words[words.lastIndex] = words.last().copy(spaceAfter = true)
                return@forEachIndexed
            }
            if (raw.first().isWhitespace() && words.isNotEmpty()) words[words.lastIndex] = words.last().copy(spaceAfter = true)
            val duration = segments.getOrNull(index + 1)?.let { (it.first - time).coerceAtLeast(0L) } ?: 0L
            words += LyricWord(time, text, duration, spaceAfter = raw.last().isWhitespace())
        }
        return words
    }

    private fun parseTagTime(tag: String): Long? {
        val clock = tag.removePrefix("<").removeSuffix(">")
        val timeAndFraction = clock.split('.', ':')
        if (timeAndFraction.size < 2) return null
        val fractionRaw = if (clock.contains('.')) timeAndFraction.last() else ""
        val timeParts = if (clock.contains('.')) timeAndFraction.dropLast(1) else timeAndFraction
        val values = timeParts.map { it.toLongOrNull() ?: return null }
        val seconds = when (values.size) {
            2 -> values[0] * 60L + values[1]
            3 -> values[0] * 3_600L + values[1] * 60L + values[2]
            else -> return null
        }
        val fraction = when (fractionRaw.length) {
            0 -> 0L
            1 -> (fractionRaw.toLongOrNull() ?: 0L) * 100L
            2 -> (fractionRaw.toLongOrNull() ?: 0L) * 10L
            else -> fractionRaw.take(3).toLongOrNull() ?: 0L
        }
        return seconds * 1_000L + fraction
    }

    private fun parseTranslationLrc(raw: String): List<Pair<Long, String>> =
        parseLrc(raw, splitInline = false).map { it.timeMs to "${it.originalText} ${it.translatedText}".trim() }

    /** 按时间戳把译文对齐到原文行（容差内取最近的一条）。 */
    private fun mergeTranslation(
        lines: List<LyricLine>,
        translations: List<Pair<Long, String>>,
        toleranceMs: Long = 800L
    ): List<LyricLine> {
        if (translations.isEmpty()) return lines
        return lines.map { line ->
            val nearest = translations.minByOrNull { abs(it.first - line.timeMs) }
            if (nearest != null && nearest.second.isNotBlank() && abs(nearest.first - line.timeMs) <= toleranceMs)
                line.copy(translatedText = nearest.second)
            else line
        }
    }

    private fun splitInlineTranslation(text: String): List<String> {
        QUOTED_PAIR.matchEntire(text)?.let { return listOf(it.groupValues[1], it.groupValues[2]) }
        val separated = INLINE_SPLIT.split(text, limit = 2)
        return if (separated.size == 2 && separated.all { it.isNotBlank() }) separated else listOf(text)
    }

    private fun isUnknown(artist: String): Boolean {
        val a = artist.trim()
        return a.isEmpty() || a.equals("<unknown>", true) || a.equals("unknown", true) || a == "未知艺术家"
    }

    private fun norm(value: String): String =
        value.lowercase().replace(BRACKETS, "").replace(NOISE, "")

    // ───────────────────────── 缓存 ─────────────────────────

    private fun cacheFile(context: Context, track: Track): File {
        val key = "${track.filePath}|${track.modifiedTimeSec}|${track.title}|${track.artist}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(context.cacheDir, CACHE_DIR).apply { mkdirs() }, "$digest.json")
    }

    private fun loadCache(context: Context, track: Track): LyricsResult? = runCatchingCancellable {
        val file = cacheFile(context, track)
        if (!file.isFile) return null
        val json = JSONObject(file.readText(Charsets.UTF_8))
        val lines = json.getJSONArray("lines")
        val parsed = (0 until lines.length()).mapNotNull { index ->
            val item = lines.optJSONObject(index) ?: return@mapNotNull null
            val words = item.optJSONArray("words")?.let { array ->
                (0 until array.length()).mapNotNull { wordIndex ->
                    val word = array.optJSONObject(wordIndex) ?: return@mapNotNull null
                    LyricWord(
                        word.optLong("timeMs", -1L), word.optString("text"),
                        word.optLong("dur", 0L), word.optBoolean("space", false)
                    )
                }
            }.orEmpty()
            LyricLine(item.optLong("timeMs", -1L), item.optString("original"), item.optString("translated"), words)
        }
        parsed.takeIf { it.isNotEmpty() }?.let {
            val source = json.optString("source").ifBlank { "歌词" }
            LyricsResult(it, json.optBoolean("synced"), "$source · 缓存")
        }
    }.getOrNull()

    private fun saveCache(context: Context, track: Track, result: LyricsResult) {
        if (result.isEmpty) return
        runCatching {
            val lines = JSONArray()
            result.lines.forEach { line ->
                val words = JSONArray()
                line.wordTimings.forEach { word ->
                    words.put(
                        JSONObject().put("timeMs", word.timeMs).put("text", word.text)
                            .put("dur", word.durationMs).put("space", word.spaceAfter)
                    )
                }
                lines.put(JSONObject().put("timeMs", line.timeMs)
                    .put("original", line.originalText).put("translated", line.translatedText)
                    .put("words", words))
            }
            val json = JSONObject().put("synced", result.synced).put("source", result.source).put("lines", lines)
            cacheFile(context, track).writeText(json.toString(), Charsets.UTF_8)
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value.trim(), Charsets.UTF_8.name())
}
