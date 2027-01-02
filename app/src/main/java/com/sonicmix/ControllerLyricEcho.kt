package com.sonicmix

import android.content.Context
import com.sonicmix.library.EchoAligner
import com.sonicmix.library.LyricLine
import com.sonicmix.library.LyricsRepository
import com.sonicmix.library.LyricsSourceMode
import com.sonicmix.library.Track
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 相同歌词人声重叠：旧歌后段和新歌开头有一样的歌词时，让这两句在同一时刻唱出来。
 */
private data class EchoLine(val text: String, val startMs: Long, val lengthMs: Long)

private data class EchoMatch(
    val outStartMs: Long,
    val inStartMs: Long,
    val outLengthMs: Long,
    val speed: Float,
    val chars: Int,
    val text: String
)

private class EchoResult(val match: EchoMatch?)

private val echoLinesByKey = ConcurrentHashMap<String, List<EchoLine>>()
private val echoResultByPair = ConcurrentHashMap<String, EchoResult>()
private val echoLoading: MutableSet<String> = ConcurrentHashMap.newKeySet()
private val echoVerifying: MutableSet<String> = ConcurrentHashMap.newKeySet()

private const val ECHO_LEAD_MS = 3_000L
private const val ECHO_MIN_LEAD_MS = 1_000L
private const val ECHO_TAIL_MS = 1_500L
private const val ECHO_MAX_OVERLAP_MS = 20_000L
private const val ECHO_MAX_INTRO_MS = 90_000L
private const val ECHO_DRIFT_MS = 350.0

/** 去掉标点、空格和大小写差异；太短或纯语气词（啦啦啦）返回 null。 */
private fun normalizeLyric(raw: String): String? {
    val text = raw.lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }
    val minLength = if (text.any { it.code > 0x2E7F }) 4 else 10
    return text.takeIf { it.length >= minLength && it.toSet().size >= 3 }
}

private fun toEchoLines(lines: List<LyricLine>): List<EchoLine> {
    val sorted = lines.filter { it.originalText.isNotBlank() }.sortedBy { it.timeMs }
    return sorted.mapIndexedNotNull { index, line ->
        val text = normalizeLyric(line.originalText) ?: return@mapIndexedNotNull null
        val words = line.wordTimings
        val start: Long
        val end: Long
        if (words.isNotEmpty()) {
            start = words.minOf { it.timeMs }
            end = words.maxOf { it.timeMs + it.durationMs }
        } else {
            start = line.timeMs
            end = sorted.getOrNull(index + 1)?.timeMs ?: return@mapIndexedNotNull null
        }
        if (end - start !in 1_000L..10_000L) null else EchoLine(text, start, end - start)
    }
}

/** 返回 null 表示歌词还在后台读取。 */
private fun PlaybackController.echoLines(track: Track): List<EchoLine>? {
    val key = edgeKey(track)
    echoLinesByKey[key]?.let { return it }
    if (!echoLoading.add(key)) return null
    val prefs = ctx.getSharedPreferences("sonicmix_visual_preferences", Context.MODE_PRIVATE)
    val online = prefs.getBoolean("lyrics_online_enabled", true)
    val mode = LyricsSourceMode.fromKey(prefs.getString("lyrics_source_mode", null))
    activityScope.launch {
        try {
            val lyrics = withContext(Dispatchers.IO) {
                LyricsRepository.load(ctx, track, allowOnline = online, mode = mode)
            }
            echoLinesByKey[key] = if (lyrics != null && lyrics.synced) toEchoLines(lyrics.lines) else emptyList()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            echoLinesByKey[key] = emptyList()
            AppLog.w("歌词重叠", "歌词读取失败：${error.message}")
        } finally {
            echoLoading.remove(key)
        }
    }
    return null
}

/** 找最长的一段相同歌词；相同长度时优先用旧歌更靠后、新歌更靠前的那一处。 */
private fun findEcho(
    outgoing: List<EchoLine>,
    incoming: List<EchoLine>,
    outDurationMs: Long,
    inDurationMs: Long,
    endLimitMs: Long
): EchoMatch? {
    val found = mutableListOf<EchoMatch>()
    for (i in outgoing.indices) {
        val first = outgoing[i]
        if (first.startMs < outDurationMs * 6 / 10) continue
        for (j in incoming.indices) {
            val other = incoming[j]
            if (other.text != first.text || other.startMs > minOf(ECHO_MAX_INTRO_MS, inDurationMs / 2)) continue
            // 两句唱速相差超过 6% 时叠在一起会越走越开，放弃。
            val speed = other.lengthMs.toFloat() / first.lengthMs.toFloat()
            if (speed !in 0.94f..1.06f) continue
            val lead = minOf(ECHO_LEAD_MS, (other.startMs / speed).toLong())
            if (lead < ECHO_MIN_LEAD_MS || first.startMs + first.lengthMs > endLimitMs) continue
            var length = first.lengthMs
            var chars = first.text.length
            var k = 1
            while (i + k < outgoing.size && j + k < incoming.size) {
                val a = outgoing[i + k]
                val b = incoming[j + k]
                val drift = (b.startMs - other.startMs) / speed.toDouble() - (a.startMs - first.startMs)
                val newLength = a.startMs + a.lengthMs - first.startMs
                if (a.text != b.text || kotlin.math.abs(drift) > ECHO_DRIFT_MS ||
                    lead + newLength + ECHO_TAIL_MS > ECHO_MAX_OVERLAP_MS ||
                    first.startMs + newLength > endLimitMs
                ) break
                length = newLength
                chars += a.text.length
                k++
            }
            found += EchoMatch(first.startMs, other.startMs, length, speed, chars, first.text)
        }
    }
    return found.sortedWith(
        compareByDescending<EchoMatch> { it.chars }
            .thenByDescending { it.outStartMs }
            .thenBy { it.inStartMs }
    ).firstOrNull()
}

/** 用音频复核歌词匹配：没有人声就放弃，否则微调新歌句首；复核出错时保留歌词时间。 */
private fun PlaybackController.verifyEcho(pairKey: String, current: Track, next: Track, match: EchoMatch) {
    if (!echoVerifying.add(pairKey)) return
    activityScope.launch {
        try {
            val result = try {
                withContext(Dispatchers.Default) {
                    EchoAligner.align(
                        ctx, current.uri, match.outStartMs, match.outLengthMs,
                        next.uri, match.inStartMs, match.speed
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                AppLog.w("歌词重叠", "音频复核失败，沿用歌词时间：${error.message}")
                null
            }
            echoResultByPair[pairKey] = EchoResult(
                when {
                    result == null -> match
                    !result.hasVocal -> null
                    else -> match.copy(inStartMs = (match.inStartMs + result.shiftMs).coerceAtLeast(0L))
                }
            )
            if (result != null) {
                AppLog.i(
                    "歌词重叠",
                    "音频复核：有人声=${result.hasVocal}，微调=${result.shiftMs}ms，" +
                        "节奏相似=${"%.2f".format(java.util.Locale.US, result.rhythm)}，" +
                        "音高相似=${"%.2f".format(java.util.Locale.US, result.pitch)}"
                )
            }
        } finally {
            echoVerifying.remove(pairKey)
        }
    }
}

/** 没有可对齐的相同歌词时返回 null，沿用原来的过渡方案。 */
internal fun PlaybackController.buildLyricEchoPlan(
    current: Track,
    next: Track,
    fallback: AutoMixPlan
): AutoMixPlan? {
    if (fallback.transitionMode == "custom") return null
    val outgoing = echoLines(current)
    val incoming = echoLines(next)
    if (outgoing == null || incoming == null) return null
    val endLimit = minOf(
        edgesOf(current)?.soundEndMs ?: current.durationMs,
        current.durationMs - MIX_TAIL_GUARD_MS
    )
    val pairKey = "${edgeKey(current)}>${edgeKey(next)}>$endLimit"
    val result = echoResultByPair[pairKey]
    if (result == null) {
        if (pairKey !in echoVerifying) {
            val found = findEcho(outgoing, incoming, current.durationMs, next.durationMs, endLimit)
            if (found == null) {
                echoResultByPair[pairKey] = EchoResult(null)
                AppLog.i("歌词重叠", "${current.title} → ${next.title} 没有可对齐的相同歌词")
            } else {
                AppLog.i("歌词重叠", "找到相同歌词：${found.text}，旧歌=${found.outStartMs}ms，新歌=${found.inStartMs}ms")
                verifyEcho(pairKey, current, next, found)
            }
        }
        return null
    }
    val match = result.match ?: return null
    val lead = minOf(ECHO_LEAD_MS, (match.inStartMs / match.speed).toLong())
    val start = match.outStartMs - lead
    // 已经错过切入点（例如拖了进度条）就不再强行对齐。
    if (deck(activeDeck).estimatedPlaybackPositionMs() > start + 250L) return null
    val duration = minOf(lead + match.outLengthMs + ECHO_TAIL_MS, endLimit - start)
    return AutoMixPlan(
        startPositionMs = start,
        durationMs = duration,
        targetStartMs = (match.inStartMs - (lead * match.speed).toLong()).coerceAtLeast(0L),
        tempoSpeed = match.speed,
        beatCount = 0,
        transitionMode = "lyric_echo",
        transitionReason = "两首歌有相同歌词，人声对齐重叠",
        speedRatio = match.speed,
        duet = true,
        alignEnter = true
    )
}
