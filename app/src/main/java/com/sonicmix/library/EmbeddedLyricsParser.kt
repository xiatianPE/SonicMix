package com.sonicmix.library

import android.content.Context
import android.media.MediaMetadataRetriever
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import kotlin.math.max

/**
 * Reads lyrics exposed by Android's media metadata extractor and parses TTML timed text.
 * The retriever is always created and released on the caller's IO dispatcher.
 */
internal object EmbeddedLyricsParser {
    fun read(context: Context, track: Track): LyricsResult? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, track.uri)
            val raw = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LYRICS)
                ?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            parse(raw)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun readSidecar(track: Track): LyricsResult? {
        val path = track.filePath
        if (path.startsWith("content://") || path.startsWith("file://")) return null
        val audio = java.io.File(path)
        val base = audio.nameWithoutExtension
        val sidecar = listOf(java.io.File(audio.parentFile, "$base.ttml"), java.io.File(audio.parentFile, "$base.TTML"),
            java.io.File(audio.parentFile, "$base.xml"))
            .firstOrNull { it.isFile && it.canRead() && it.length() in 1..5_000_000L } ?: return null
        return runCatching { parse(sidecar.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun parse(raw: String): LyricsResult? {
        val trimmed = raw.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (trimmed.startsWith("<") &&
            (trimmed.contains(":tt") || trimmed.contains("ttml", true) ||
                trimmed.contains("<tt", true) || trimmed.contains("<p", true))) {
            parseTtml(trimmed)?.let { return it }
        }
        val lines = LyricsRepository.parseEmbeddedLrc(raw)
        return lines.takeIf { it.isNotEmpty() }?.let { LyricsResult(it, true, "内嵌歌词") }
            ?: raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
                .takeIf { it.isNotEmpty() }
                ?.let { text -> LyricsResult(text.map { LyricLine(-1L, it) }, false, "内嵌歌词 · 纯文本") }
    }

    private data class Span(
        val beginMs: Long?,
        val endMs: Long?,
        val text: String
    )

    private fun parseTtml(raw: String): LyricsResult? = runCatching {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(ByteArrayInputStream(raw.toByteArray(Charsets.UTF_8)), "UTF-8")

        val output = ArrayList<LyricLine>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name.equals("p", true)) {
                val paragraphStart = parseTime(attribute(parser, "begin")) ?: 0L
                val paragraphEnd = parseTime(attribute(parser, "end"))
                    ?: attribute(parser, "dur")?.let { paragraphStart + (parseTime(it) ?: 0L) }
                val paragraphDepth = parser.depth
                val spans = ArrayList<Span>()
                val plain = StringBuilder()
                var cursor = paragraphStart
                var nestedDepth = 0
                var pendingBegin: Long? = null
                var pendingEnd: Long? = null
                var pendingText = StringBuilder()
                var pEvent = parser.next()
                while (!(pEvent == XmlPullParser.END_TAG && parser.depth == paragraphDepth && parser.name.equals("p", true))) {
                    when (pEvent) {
                        XmlPullParser.START_TAG -> {
                            nestedDepth++
                            if (parser.name.equals("span", true)) {
                                pendingBegin = parseTime(attribute(parser, "begin"))?.let { paragraphStart + it }
                                    ?: cursor
                                pendingEnd = parseTime(attribute(parser, "end"))?.let { paragraphStart + it }
                                    ?: attribute(parser, "dur")?.let { (pendingBegin ?: cursor) + (parseTime(it) ?: 0L) }
                                pendingText = StringBuilder()
                            }
                        }
                        XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                            val text = parser.text.orEmpty()
                            plain.append(text)
                            if (nestedDepth > 0) pendingText.append(text)
                        }
                        XmlPullParser.END_TAG -> {
                            if (parser.name.equals("span", true) && pendingText.isNotEmpty()) {
                                val start = pendingBegin ?: cursor
                                val end = pendingEnd ?: paragraphEnd
                                spans += Span(start, end, pendingText.toString())
                                cursor = max(cursor, end ?: start)
                                pendingBegin = null
                                pendingEnd = null
                                pendingText = StringBuilder()
                            }
                            nestedDepth = (nestedDepth - 1).coerceAtLeast(0)
                        }
                    }
                    pEvent = parser.next()
                }
                val text = plain.toString().replace(Regex("\\s+"), " ").trim()
                if (text.isNotEmpty()) {
                    val words = spans.mapNotNull { span ->
                        val word = span.text.trim()
                        val start = span.beginMs ?: return@mapNotNull null
                        if (word.isEmpty()) null else LyricWord(
                            start,
                            word,
                            span.endMs?.let { (it - start).coerceAtLeast(0L) } ?: 0L
                        )
                    }.sortedBy { it.timeMs }
                    output += LyricLine(paragraphStart, text, wordTimings = words)
                }
            }
            event = parser.next()
        }
        output.sortedBy { it.timeMs }.takeIf { it.isNotEmpty() }
            ?.let { LyricsResult(it, true, "内嵌 TTML") }
    }.getOrNull()

    private fun attribute(parser: XmlPullParser, name: String): String? {
        for (i in 0 until parser.attributeCount) {
            if (parser.getAttributeName(i).equals(name, true) ||
                parser.getAttributeName(i).endsWith(":$name", true)) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    /** TTML clock-time and offset-time forms: hh:mm:ss.mmm, mm:ss.mmm, 1.2s, 250ms. */
    private fun parseTime(value: String?): Long? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            when {
                raw.endsWith("ms") -> (raw.dropLast(2).toDouble() * 1.0).toLong()
                raw.endsWith("h") -> (raw.dropLast(1).toDouble() * 3_600_000.0).toLong()
                raw.endsWith("m") -> (raw.dropLast(1).toDouble() * 60_000.0).toLong()
                raw.endsWith("s") -> (raw.dropLast(1).toDouble() * 1_000.0).toLong()
                raw.contains(':') -> {
                    val parts = raw.split(':')
                    when (parts.size) {
                        3 -> ((parts[0].toDouble() * 3600 + parts[1].toDouble() * 60 +
                            parts[2].toDouble()) * 1000).toLong()
                        2 -> ((parts[0].toDouble() * 60 + parts[1].toDouble()) * 1000).toLong()
                        else -> null
                    }
                }
                else -> null
            }
        }.getOrNull()
    }
}
