package com.sonicmix.library

import android.content.Context
import kotlinx.coroutines.CancellationException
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
    val wordTimings: List<LyricWord> = emptyList(),
    /** 对唱：第二位歌手的行靠右显示（TTML 的 ttm:agent）。 */
    val alignEnd: Boolean = false,
    /** 整行音译（TTML 的 x-roman），没有则为空。 */
    val romanText: String = ""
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
    val hasRoman: Boolean get() = lines.any { it.romanText.isNotBlank() }
    val hasWordTimings: Boolean get() = lines.any { it.wordTimings.isNotEmpty() }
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
 * 歌词来源偏好。被选中的来源优先尝试，失败后按顺序回退到其它来源（「仅 AMLL」除外）。
 */
enum class LyricsSourceMode(val key: String, val label: String, val hint: String) {
    AUTO("auto", "自动（推荐）", "AMLL 逐字歌词 → 网易云（含译文）→ LRCLIB"),
    AMLL("amll", "仅 AMLL TTML DB", "只用社区逐字歌词库，不回退；适合检查这个来源是否可用"),
    NETEASE("netease", "网易云优先", "逐行歌词，通常带译文；失败后回退 AMLL / LRCLIB"),
    LRCLIB("lrclib", "LRCLIB 优先", "开放歌词库；失败后回退 AMLL / 网易云");

    companion object {
        fun fromKey(key: String?): LyricsSourceMode = values().firstOrNull { it.key == key } ?: AUTO
    }
}

/**
 * 歌词来源优先级：音频内嵌标签 > 同名 TTML/LRC 文件 > 本地缓存 > 可选在线源。
 * 在线源由设置开关控制；关闭时不会发起网络请求。
 * 只有「纯文本、没有时间轴」的结果会被当作最后的兜底：先继续找带时间轴的来源。
 */
object LyricsRepository {
    private const val CACHE_DIR = "lyrics-cache-v7" // v7：TTML 解析改进（对唱/相对时间/容错）
    private const val TAG = "歌词"
    private val preloaded = ConcurrentHashMap<String, LyricsResult>()
    private const val BROWSER_UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

    /** AMLL TTML DB 的下载地址：国内镜像在前，GitHub 原始地址兜底。目录结构与仓库一致。 */
    private val AMLL_BASES = listOf(
        "https://amlldb.bikonoo.com",
        "https://amll-ttml-db.gbclstudio.cn",
        "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/refs/heads/main"
    )

    private val TIME_TAG = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    private val WORD_TAG = Regex("<(?:\\d{1,3}:)?\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?>") // 增强 LRC 逐字标签，支持 mm:ss 与 hh:mm:ss
    private val QUOTED_PAIR = Regex("^「(.+?)」\\s*(?:/|／|｜|\\|)?\\s*「(.+?)」$")
    // 只在「前后有空格的 / |」或全角 ／｜ 处拆分，避免把 AC/DC、1/2 这类误拆
    private val INLINE_SPLIT = Regex("\\s+[/|]\\s+|\\s*[｜／]\\s*")
    private val BRACKETS = Regex("[\\(（\\[【].*?[\\)）\\]】]")
    private val NOISE = Regex("[\\s\\p{Punct}·・，。、！？：；“”‘’]+")
    private val LEADING_NUMBER = Regex("^\\d{1,3}\\s*[-._、)）]\\s*")

    private val TRANSLATION_SUFFIXES = listOf(
        ".trans.lrc", ".tr.lrc", ".zh.lrc", ".cn.lrc", ".chs.lrc",
        "_trans.lrc", "_tr.lrc", ".translation.lrc", ".tlrc"
    )

    private fun preloadKey(track: Track, allowOnline: Boolean, mode: LyricsSourceMode): String =
        "${track.id}|${track.filePath}|${track.modifiedTimeSec}|online=$allowOnline|mode=${mode.key}"

    /** 切换来源偏好后调用：旧偏好下预载的结果不能再用。 */
    fun clearPreloaded() = preloaded.clear()

    suspend fun load(
        context: Context,
        track: Track,
        allowOnline: Boolean = true,
        mode: LyricsSourceMode = LyricsSourceMode.AUTO,
        forceRefresh: Boolean = false
    ): LyricsResult {
        val cached = preloaded.remove(preloadKey(track, allowOnline, mode))
        if (!forceRefresh && cached != null) return cached
        return loadUncached(context, track, allowOnline, mode, forceRefresh)
    }

    fun peekPreloaded(
        track: Track,
        allowOnline: Boolean = true,
        mode: LyricsSourceMode = LyricsSourceMode.AUTO
    ): LyricsResult? = preloaded[preloadKey(track, allowOnline, mode)]

    /** 在当前歌曲播放期间准备下一首歌词；结果按曲目身份缓存，切歌时直接交付。 */
    suspend fun preload(
        context: Context,
        track: Track,
        allowOnline: Boolean = true,
        mode: LyricsSourceMode = LyricsSourceMode.AUTO
    ) {
        val key = preloadKey(track, allowOnline, mode)
        if (preloaded.containsKey(key)) return
        val result = loadUncached(context, track, allowOnline, mode, forceRefresh = false)
        if (!result.isEmpty) preloaded[key] = result
        while (preloaded.size > 4) {
            val oldest = preloaded.keys.firstOrNull() ?: break
            preloaded.remove(oldest)
        }
    }

    /** 所有来源（内嵌 / 本地 / 缓存 / 在线）统一在出口处去掉作词作曲等制作信息行。 */
    private suspend fun loadUncached(
        context: Context,
        track: Track,
        allowOnline: Boolean,
        mode: LyricsSourceMode,
        forceRefresh: Boolean
    ): LyricsResult = LyricsBlockList.apply(
        context,
        LyricsCreditFilter.strip(
            loadUncachedRaw(context, track, allowOnline, mode, forceRefresh), track.title, track.artist,
        ),
    )

    private suspend fun loadUncachedRaw(
        context: Context,
        track: Track,
        allowOnline: Boolean,
        mode: LyricsSourceMode,
        forceRefresh: Boolean
    ): LyricsResult {
        var plainFallback: LyricsResult? = null
        // 带时间轴的直接采用；纯文本先记下来，继续找更好的来源
        fun accept(result: LyricsResult?): LyricsResult? {
            if (result == null || result.isEmpty) return null
            if (result.synced) return result
            if (plainFallback == null) plainFallback = result
            return null
        }

        com.sonicmix.AppLog.i(TAG, "开始加载：${track.title} - ${track.artist}，路径=${track.filePath}，模式=${mode.key}，联网=$allowOnline，强制刷新=$forceRefresh")
        val embedded = runCatchingCancellable { EmbeddedLyricsParser.read(context, track) }
        embedded.exceptionOrNull()?.let { com.sonicmix.AppLog.e(TAG, "内嵌歌词读取异常：$it") }
        val sidecarTtml = runCatchingCancellable { EmbeddedLyricsParser.readSidecar(track) }
        sidecarTtml.exceptionOrNull()?.let { com.sonicmix.AppLog.e(TAG, "同名 TTML 读取异常：$it") }
        val localLrc = runCatchingCancellable { loadLocalLrc(track) }
        localLrc.exceptionOrNull()?.let { com.sonicmix.AppLog.e(TAG, "本地 LRC 读取异常：$it") }
        if (localLrc.getOrNull() == null) com.sonicmix.AppLog.i(TAG, "本地 LRC：未找到或无权限读取")
        // 本地几个来源一起比较：带逐字时间的优先（同名 TTML 放在最前，用户专门放的文件优先级最高），
        // 否则内嵌歌词里的逐行 LRC 会盖住旁边的逐字 TTML
        val locals = listOf(sidecarTtml.getOrNull(), embedded.getOrNull(), localLrc.getOrNull())
        locals.forEachIndexed { i, r ->
            val name = arrayOf("同名TTML", "内嵌", "本地LRC")[i]
            com.sonicmix.AppLog.i(TAG, "候选[$name]：" + (r?.let { "${it.lines.size} 行，同步=${it.synced}，逐字=${it.hasWordTimings}，来源=${it.source}" } ?: "无"))
        }
        locals.filterNotNull().filter { !it.isEmpty && it.synced && it.hasWordTimings }.firstOrNull()?.let { return it }
        for (r in locals) accept(r)?.let { return it }
        if (!forceRefresh) {
            accept(runCatchingCancellable { loadCache(context, track, mode) }.getOrNull())?.let { return it }
        }
        if (!allowOnline) {
            return plainFallback ?: LyricsResult(emptyList(), false, "未找到本地歌词")
        }
        val online = loadOnline(context, track, mode)
        accept(online)?.let { return it }
        return plainFallback ?: online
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
        val main = EmbeddedLyricsParser.findSibling(audio, listOf("lrc")) ?: return null
        var lines = parseLrc(readLrcText(main))
        if (lines.isEmpty()) return null
        if (lines.none { it.translatedText.isNotBlank() }) {
            val sidecar = TRANSLATION_SUFFIXES.map { File(dir, base + it) }
                .firstOrNull { it.isFile && it.canRead() }
            if (sidecar != null) lines = mergeTranslation(lines, parseTranslationLrc(readLrcText(sidecar)))
        }
        val hasWords = lines.any { it.wordTimings.isNotEmpty() }
        val label = if (hasWords) "本地 LRC · 逐字" else "本地 LRC"
        val result = LyricsResult(lines, true, label)
        return if (result.hasTranslation) result.copy(source = "$label · 双语") else result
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

    private class NeteaseData(val id: Long, val lyrics: LyricsResult?)

    private enum class Provider { AMLL, NETEASE, LRCLIB }

    private fun providerOrder(mode: LyricsSourceMode): List<Provider> = when (mode) {
        LyricsSourceMode.AUTO -> listOf(Provider.AMLL, Provider.NETEASE, Provider.LRCLIB)
        LyricsSourceMode.AMLL -> listOf(Provider.AMLL)
        LyricsSourceMode.NETEASE -> listOf(Provider.NETEASE, Provider.AMLL, Provider.LRCLIB)
        LyricsSourceMode.LRCLIB -> listOf(Provider.LRCLIB, Provider.AMLL, Provider.NETEASE)
    }

    private fun loadOnline(context: Context, track: Track, mode: LyricsSourceMode): LyricsResult {
        var attempts = 0
        var failures = 0
        var plainFallback: LyricsResult? = null
        var chosen: LyricsResult? = null

        // 网易云的搜索结果同时服务于「网易云歌词」和「AMLL（需要网易云歌曲 ID）」，只查一次
        var neteaseRun: Result<NeteaseData?>? = null
        fun netease(): Result<NeteaseData?> {
            neteaseRun?.let { return it }
            attempts++
            val run = attempt { fetchNetease(track) }
            if (run.isFailure) {
                failures++
                com.sonicmix.AppLog.w(TAG, "网易云请求失败：${run.exceptionOrNull()}")
            }
            neteaseRun = run
            return run
        }

        for (provider in providerOrder(mode)) {
            val result: LyricsResult? = when (provider) {
                Provider.NETEASE -> netease().getOrNull()?.lyrics
                Provider.AMLL -> {
                    val data = netease().getOrNull()
                    if (data == null) {
                        com.sonicmix.AppLog.i(TAG, "AMLL：网易云没有匹配到歌曲，无法查询")
                        null
                    } else {
                        attempts++
                        val run = attempt { loadFromAmll(data.id) }
                        if (run.isFailure) {
                            failures++
                            com.sonicmix.AppLog.w(TAG, "AMLL 请求失败：${run.exceptionOrNull()}")
                        }
                        run.getOrNull()?.let { amll ->
                            // AMLL 一般没有译文：用网易云译文按时间对齐补上
                            val translations = data.lyrics?.lines.orEmpty()
                                .filter { it.translatedText.isNotBlank() }
                                .map { it.timeMs to it.translatedText }
                            if (!amll.hasTranslation && translations.isNotEmpty()) {
                                val merged = mergeTranslation(amll.lines, translations, toleranceMs = 1_500L)
                                val withTranslation = amll.copy(lines = merged)
                                if (withTranslation.hasTranslation) withTranslation.copy(source = amll.source + " · 双语") else amll
                            } else amll
                        }
                    }
                }
                Provider.LRCLIB -> {
                    attempts++
                    val run = attempt { loadFromLrclib(track) }
                    if (run.isFailure) {
                        failures++
                        com.sonicmix.AppLog.w(TAG, "LRCLIB 请求失败：${run.exceptionOrNull()}")
                    }
                    run.getOrNull()
                }
            }
            com.sonicmix.AppLog.i(TAG, "${provider.name}：" + (result?.let { "命中 ${it.source}（${it.lines.size} 行）" } ?: "未命中"))
            if (result == null || result.isEmpty) continue
            if (result.synced) { chosen = result; break }
            if (plainFallback == null) plainFallback = result
        }

        val best = chosen ?: plainFallback
        if (best == null) {
            return if (attempts > 0 && failures == attempts) LyricsResult(emptyList(), false, "获取歌词失败（网络不可用或来源无响应）")
            else LyricsResult(emptyList(), false, "未找到匹配歌词")
        }
        // 有来源请求失败时不写缓存，下次打开还能再试一次拿更好的结果
        if (failures == 0) saveCache(context, track, mode, best)
        return best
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

    private fun cleanTitle(title: String): String =
        title.trim().replace(LEADING_NUMBER, "").trim().ifEmpty { title.trim() }

    // ───── AMLL TTML DB ─────

    /** 用网易云歌曲 ID 取 AMLL TTML DB 的逐字歌词。所有地址都无响应时抛出异常；收录库里没有则返回 null。 */
    private fun loadFromAmll(neteaseId: Long): LyricsResult? {
        var lastError: Exception? = null
        var reached = false
        for (base in AMLL_BASES) {
            try {
                val body = request(
                    "$base/ncm-lyrics/$neteaseId.ttml",
                    accept = "application/xml,text/xml,text/plain,*/*",
                    connectTimeoutMs = 4_000,
                    readTimeoutMs = 8_000
                )
                reached = true
                if (body.isNullOrBlank()) continue
                TtmlLyricsParser.parse(body, "AMLL TTML DB")?.let { return it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        if (!reached && lastError != null) throw lastError
        return null
    }

    // ───── LRCLIB ─────

    private fun loadFromLrclib(track: Track): LyricsResult? {
        val title = cleanTitle(track.title)
        val artistKnown = !isUnknown(track.artist)
        if (artistKnown) {
            val exactQuery = buildList {
                add("track_name" to title)
                add("artist_name" to track.artist)
                if (track.album.isNotBlank()) add("album_name" to track.album)
                add("duration" to (track.durationMs / 1000L).toString())
            }.joinToString("&") { (key, value) -> "$key=${encode(value)}" }

            requestJson("https://lrclib.net/api/get?$exactQuery")?.let { exact ->
                extractLrclib(exact, "LRCLIB")?.let { return it }
            }
        }

        val searchQuery = encode(if (artistKnown) "$title ${track.artist}" else title)
        val search = requestArray("https://lrclib.net/api/search?q=$searchQuery")
        val titleN = norm(title)
        val artistN = norm(track.artist)
        val best = (0 until search.length()).mapNotNull { search.optJSONObject(it) }
            .mapNotNull { candidate ->
                var score = 0
                if (norm(candidate.optString("trackName")) == titleN) score += 4
                if (artistKnown && norm(candidate.optString("artistName")) == artistN) score += 4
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

    // ───── 网易云 ─────

    private val NETEASE_HEADERS = mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://music.163.com/")

    /**
     * 网易云的非官方公开接口：搜索匹配歌曲 → 取歌词与译文。
     * 返回 null 表示没有匹配到歌曲；网络异常会向上抛出，由调用方统计失败。
     */
    private fun fetchNetease(track: Track): NeteaseData? {
        val id = findNeteaseId(track) ?: return null
        val lyric = requestJson("https://music.163.com/api/song/lyric?id=$id&lv=1&kv=1&tv=-1&yv=1", NETEASE_HEADERS)
            ?: return NeteaseData(id, null)
        val yrc = parseYrc(lyric.optJSONObject("yrc")?.optString("lyric").orEmpty())
        val original = yrc.ifEmpty {
            parseLrc(lyric.optJSONObject("lrc")?.optString("lyric").orEmpty(), splitInline = false)
        }
        if (original.isEmpty()) return NeteaseData(id, null)
        val baseLabel = if (yrc.isNotEmpty()) "网易云 · 逐字" else "网易云"
        val translatedRaw = lyric.optJSONObject("tlyric")?.optString("lyric").orEmpty()
        val merged = if (translatedRaw.isNotBlank()) mergeTranslation(original, parseTranslationLrc(translatedRaw)) else original
        val result = LyricsResult(merged, true, baseLabel)
        return NeteaseData(id, if (result.hasTranslation) result.copy(source = "$baseLabel · 双语") else result)
    }

    private fun findNeteaseId(track: Track): Long? {
        val title = cleanTitle(track.title)
        val artistKnown = !isUnknown(track.artist)
        val keywords = if (artistKnown) listOf("$title ${track.artist}", title) else listOf(title)
        for (keyword in keywords) {
            searchNetease(keyword, track, title, artistKnown)?.let { return it }
        }
        return null
    }

    private fun searchNetease(keyword: String, track: Track, title: String, artistKnown: Boolean): Long? {
        val search = requestJson(
            "https://music.163.com/api/search/get/web?csrf_token=&type=1&offset=0&total=true&limit=15&s=${encode(keyword)}",
            NETEASE_HEADERS
        ) ?: return null
        val songs = search.optJSONObject("result")?.optJSONArray("songs")
        if (songs == null) {
            com.sonicmix.AppLog.w(TAG, "网易云搜索无结果，响应开头：" + search.toString().take(160))
            return null
        }
        com.sonicmix.AppLog.i(TAG, "网易云搜索「$keyword」返回 ${songs.length()} 首")

        val titleN = norm(title)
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
        return bestId.takeIf { it > 0L }
    }

    // ───── HTTP ─────

    private fun requestJson(url: String, headers: Map<String, String> = emptyMap()): JSONObject? {
        val body = request(url, headers) ?: return null
        return runCatching { JSONObject(body) }.getOrNull()
    }

    private fun requestArray(url: String): JSONArray {
        val body = request(url) ?: return JSONArray()
        return runCatching { JSONArray(body) }.getOrDefault(JSONArray())
    }

    /** 非 2xx 返回 null；网络层错误（超时、DNS、断连）抛出 IOException。网络抖动时自动重试一次。 */
    private fun request(
        url: String,
        headers: Map<String, String> = emptyMap(),
        accept: String = "application/json",
        connectTimeoutMs: Int = 5_000,
        readTimeoutMs: Int = 8_000
    ): String? {
        var lastError: java.io.IOException? = null
        repeat(2) {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SonicMix/0.2 (Android music player)")
                setRequestProperty("Accept", accept)
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            try {
                val code = connection.responseCode
                if (code !in 200..299) {
                    com.sonicmix.AppLog.w(TAG, "HTTP $code ← ${url.substringBefore('?').take(90)}")
                    return null
                }
                val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                com.sonicmix.AppLog.i(TAG, "HTTP $code（${text.length} 字符）← ${url.substringBefore('?').take(90)}")
                return text
            } catch (e: java.io.IOException) {
                com.sonicmix.AppLog.w(TAG, "网络错误 ${e.javaClass.simpleName}: ${e.message} ← ${url.substringBefore('?').take(90)}")
                lastError = e
            } finally {
                connection.disconnect()
            }
        }
        throw lastError ?: java.io.IOException("request failed")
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
            parseBracketWordLine(line)?.let { parsed ->
                grouped.getOrPut(parsed.timeMs) { mutableListOf() }.add(parsed)
                return@forEach
            }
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
        return fillLastWordDuration(grouped.toSortedMap().mapNotNull { (time, entries) ->
            val nonBlank = entries.filter { it.originalText.isNotBlank() }
            if (nonBlank.isEmpty()) null
            else LyricLine(
                time,
                nonBlank.first().originalText,
                nonBlank.drop(1).joinToString(" ") { it.originalText }.ifBlank { nonBlank.first().translatedText },
                nonBlank.first().wordTimings
            )
        })
    }

    private fun tagTimeMs(match: MatchResult): Long {
        val minutes = match.groupValues[1].toLongOrNull() ?: 0L
        val seconds = match.groupValues[2].toLongOrNull() ?: 0L
        val fractionRaw = match.groupValues[3]
        val fraction = when (fractionRaw.length) {
            0 -> 0L
            1 -> (fractionRaw.toLongOrNull() ?: 0L) * 100L
            2 -> (fractionRaw.toLongOrNull() ?: 0L) * 10L
            else -> fractionRaw.take(3).toLongOrNull() ?: 0L
        }
        return (minutes * 60L + seconds) * 1_000L + fraction
    }

    /**
     * 方括号逐字写法：`[00:01.00]你[00:01.30]好[00:01.60]`（每个字前面都是 [mm:ss.xx]）。
     * 行首只有一个时间戳、后面还有「文字 + 时间戳」才算；行首连续多个时间戳是「压缩 LRC」，不在此列。
     * 末尾的空时间戳表示最后一个字的结束时间。
     */
    private fun parseBracketWordLine(line: String): LyricLine? {
        val tags = TIME_TAG.findAll(line).toList()
        if (tags.size < 3 || tags.first().range.first != 0) return null
        if (tags[1].range.first == tags[0].range.last + 1) return null // 行首连续多个时间戳
        val words = ArrayList<LyricWord>()
        tags.forEachIndexed { index, tag ->
            val time = tagTimeMs(tag)
            val textEnd = tags.getOrNull(index + 1)?.range?.first ?: line.length
            val raw = line.substring(tag.range.last + 1, textEnd)
            val text = raw.trim()
            if (text.isEmpty()) {
                if (raw.isNotEmpty() && words.isNotEmpty()) words[words.lastIndex] = words.last().copy(spaceAfter = true)
                // 末尾空标签：给最后一个字补上时长
                if (index == tags.lastIndex && words.isNotEmpty() && words.last().durationMs == 0L) {
                    words[words.lastIndex] = words.last().copy(durationMs = (time - words.last().timeMs).coerceAtLeast(0L))
                }
                return@forEachIndexed
            }
            if (raw.first().isWhitespace() && words.isNotEmpty()) words[words.lastIndex] = words.last().copy(spaceAfter = true)
            val next = tags.getOrNull(index + 1)?.let { tagTimeMs(it) }
            words += LyricWord(time, text, next?.let { (it - time).coerceAtLeast(0L) } ?: 0L, raw.last().isWhitespace())
        }
        if (words.isEmpty()) return null
        val text = buildString { words.forEach { append(it.text); if (it.spaceAfter) append(' ') } }.trim()
        return LyricLine(words.first().timeMs, text, "", words)
    }

    /** 行尾最后一个字没有给时长时，用到下一行开始的时间估算（限制在 0.3~4 秒）。 */
    private fun fillLastWordDuration(lines: List<LyricLine>): List<LyricLine> =
        lines.mapIndexed { index, line ->
            val last = line.wordTimings.lastOrNull()
            if (last == null || last.durationMs > 0L) line
            else {
                val nextStart = lines.getOrNull(index + 1)?.timeMs ?: (last.timeMs + 1_500L)
                val duration = (nextStart - last.timeMs).coerceIn(300L, 4_000L)
                line.copy(wordTimings = line.wordTimings.dropLast(1) + last.copy(durationMs = duration))
            }
        }

    /**
     * 网易云 YRC 逐字格式：`[行起点ms,行时长ms](字起点ms,字时长ms,0)字...`，时间都是绝对毫秒。
     * 以 `{` 开头的行是制作人员元数据，忽略。
     */
    private fun parseYrc(raw: String): List<LyricLine> {
        val lineHead = Regex("^\\[(\\d+),(\\d+)](.*)$")
        val wordTag = Regex("\\((\\d+),(\\d+),-?\\d+\\)")
        val out = ArrayList<LyricLine>()
        raw.lineSequence().forEach { line ->
            val head = lineHead.matchEntire(line.trim()) ?: return@forEach
            val body = head.groupValues[3]
            val tags = wordTag.findAll(body).toList()
            if (tags.isEmpty()) return@forEach
            val words = ArrayList<LyricWord>()
            tags.forEachIndexed { index, tag ->
                val textEnd = tags.getOrNull(index + 1)?.range?.first ?: body.length
                val rawText = body.substring(tag.range.last + 1, textEnd)
                val text = rawText.trim()
                if (text.isEmpty()) {
                    if (rawText.isNotEmpty() && words.isNotEmpty()) words[words.lastIndex] = words.last().copy(spaceAfter = true)
                    return@forEachIndexed
                }
                words += LyricWord(
                    tag.groupValues[1].toLongOrNull() ?: 0L, text,
                    tag.groupValues[2].toLongOrNull() ?: 0L, rawText.last().isWhitespace()
                )
            }
            if (words.isEmpty()) return@forEach
            val text = buildString { words.forEach { append(it.text); if (it.spaceAfter) append(' ') } }.trim()
            out += LyricLine(head.groupValues[1].toLongOrNull() ?: words.first().timeMs, text, "", words)
        }
        return out.sortedBy { it.timeMs }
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
        val a = artist.trim().lowercase()
        return a in setOf("", "<unknown>", "unknown", "unknown artist", "未知艺术家", "未知歌手", "未知")
    }

    private fun norm(value: String): String =
        value.lowercase().replace(BRACKETS, "").replace(NOISE, "")

    // ───────────────────────── 缓存 ─────────────────────────

    private fun cacheFile(context: Context, track: Track, mode: LyricsSourceMode): File {
        val key = "${track.filePath}|${track.modifiedTimeSec}|${track.title}|${track.artist}|${mode.key}"
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(context.cacheDir, CACHE_DIR).apply { mkdirs() }, "$digest.json")
    }

    private fun loadCache(context: Context, track: Track, mode: LyricsSourceMode): LyricsResult? = runCatchingCancellable {
        val file = cacheFile(context, track, mode)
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
            LyricLine(item.optLong("timeMs", -1L), item.optString("original"), item.optString("translated"), words, item.optBoolean("align", false), item.optString("roman"))
        }
        parsed.takeIf { it.isNotEmpty() }?.let {
            val source = json.optString("source").ifBlank { "歌词" }
            LyricsResult(it, json.optBoolean("synced"), "$source · 缓存")
        }
    }.getOrNull()

    private fun saveCache(context: Context, track: Track, mode: LyricsSourceMode, result: LyricsResult) {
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
                    .put("words", words).put("align", line.alignEnd).put("roman", line.romanText))
            }
            val json = JSONObject().put("synced", result.synced).put("source", result.source).put("lines", lines)
            cacheFile(context, track, mode).writeText(json.toString(), Charsets.UTF_8)
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value.trim(), Charsets.UTF_8.name())
}
