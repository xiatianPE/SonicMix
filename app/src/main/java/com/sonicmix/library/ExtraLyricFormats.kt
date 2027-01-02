package com.sonicmix.library

/**
 * QRC / YRC / KRC（均为解密后的明文）、ASS / SSA、SRT / VTT 解析，以及“男：/女：”对唱标记。
 * 认不出格式时返回空列表，由调用方继续按 LRC 解析。
 */
internal object ExtraLyricFormats {
    private val TIMED_HEAD = Regex("^\\[(\\d+),(\\d+)](.*)$")
    private val YRC_TAG = Regex("\\((\\d+),(\\d+),-?\\d+\\)")
    private val KRC_TAG = Regex("<(\\d+),(\\d+),-?\\d+>")
    private val QRC_TAG = Regex("\\((\\d+),(\\d+)\\)")
    private val CUE = Regex("((?:\\d+:)?\\d{1,2}:\\d{2}[,.]\\d{1,3})\\s*-->")
    private val ASS_KARAOKE = Regex("\\\\(?:kf|ko|k|K)(\\d+)")
    private val ASS_BLOCK = Regex("\\{[^}]*\\}")
    private val MARKUP = Regex("<[^>]+>")
    private val SINGER = Regex("^\\s*([男女合])\\s*[:：]\\s*")

    fun parse(raw: String): List<LyricLine> {
        // QRC 常见的 XML 外壳：歌词放在 LyricContent 属性里。
        val text = if ("LyricContent=\"" in raw) {
            raw.substringAfter("LyricContent=\"").substringBeforeLast("\"")
                .replace("&#10;", "\n").replace("&#13;", "").replace("&quot;", "\"")
                .replace("&apos;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
        } else raw
        val lines = when {
            "Dialogue:" in text -> parseAss(text)
            CUE.containsMatchIn(text) -> parseCues(text)
            else -> parseTimed(text)
        }
        return markSingers(lines)
    }

    private fun parseTimed(raw: String): List<LyricLine> = raw.lineSequence().mapNotNull { source ->
        val head = TIMED_HEAD.matchEntire(source.trim()) ?: return@mapNotNull null
        val lineStart = head.groupValues[1].toLongOrNull() ?: return@mapNotNull null
        val body = head.groupValues[3]
        val krc = KRC_TAG.findAll(body).toList()
        val yrc = YRC_TAG.findAll(body).toList()
        val words = when {
            krc.isNotEmpty() -> wordsAfterTags(body, krc, lineStart)
            yrc.isNotEmpty() -> wordsAfterTags(body, yrc, 0L)
            else -> {
                // QRC：文字在时间标签前面。
                var from = 0
                QRC_TAG.findAll(body).mapNotNull { tag ->
                    val piece = body.substring(from, tag.range.first)
                    from = tag.range.last + 1
                    word(piece, tag.groupValues[1].toLongOrNull(), tag.groupValues[2].toLongOrNull())
                }.toList()
            }
        }
        if (words.isEmpty()) null else LyricLine(lineStart, joinWords(words), "", words)
    }.toList().sortedBy { it.timeMs }

    /** YRC / KRC：文字在时间标签后面；KRC 的字时间是相对行首的。 */
    private fun wordsAfterTags(body: String, tags: List<MatchResult>, base: Long): List<LyricWord> =
        tags.mapIndexedNotNull { index, tag ->
            val end = tags.getOrNull(index + 1)?.range?.first ?: body.length
            val time = tag.groupValues[1].toLongOrNull()?.let { it + base }
            word(body.substring(tag.range.last + 1, end), time, tag.groupValues[2].toLongOrNull())
        }

    private fun word(piece: String, time: Long?, duration: Long?): LyricWord? {
        val text = piece.trim()
        if (text.isEmpty() || time == null) return null
        return LyricWord(time, text, duration ?: 0L, piece.last().isWhitespace())
    }

    private fun joinWords(words: List<LyricWord>): String =
        buildString { words.forEach { append(it.text); if (it.spaceAfter) append(' ') } }.trim()

    private fun clock(value: String): Long? {
        val parts = value.trim().replace(',', '.').split(':')
        var seconds = 0.0
        for (part in parts) seconds = seconds * 60 + (part.toDoubleOrNull() ?: return null)
        return Math.round(seconds * 1000)
    }

    private fun parseCues(raw: String): List<LyricLine> =
        raw.replace("\r", "").split(Regex("\n\\s*\n")).mapNotNull { block ->
            val rows = block.lines()
            val at = rows.indexOfFirst { CUE.containsMatchIn(it) }
            if (at < 0) return@mapNotNull null
            val start = CUE.find(rows[at])?.let { clock(it.groupValues[1]) } ?: return@mapNotNull null
            val content = rows.drop(at + 1).map { it.replace(MARKUP, "").trim() }.filter { it.isNotEmpty() }
            if (content.isEmpty()) null
            else LyricLine(start, content.first(), content.drop(1).joinToString(" "))
        }.sortedBy { it.timeMs }

    private fun parseAss(raw: String): List<LyricLine> {
        var firstActor: String? = null
        val events = raw.lineSequence().mapNotNull { source ->
            if (!source.startsWith("Dialogue:")) return@mapNotNull null
            val fields = source.removePrefix("Dialogue:").split(",", limit = 10)
            if (fields.size < 10) return@mapNotNull null
            val start = clock(fields[1]) ?: return@mapNotNull null
            val actor = fields[4].trim()
            if (actor.isNotEmpty() && firstActor == null) firstActor = actor
            val second = actor.isNotEmpty() && actor != firstActor
            val rows = fields[9].split("\\N", "\\n")
            val main = rows.first()
            val tags = ASS_KARAOKE.findAll(main).toList()
            var time = start
            val words = tags.mapIndexedNotNull { index, tag ->
                val duration = (tag.groupValues[1].toLongOrNull() ?: 0L) * 10L
                val end = tags.getOrNull(index + 1)?.range?.first ?: main.length
                var piece = main.substring(tag.range.last + 1, end)
                if ('}' in piece) piece = piece.substringAfter('}')
                val result = word(piece.replace(ASS_BLOCK, "").substringBefore('{'), time, duration)
                time += duration
                result
            }
            val text = main.replace(ASS_BLOCK, "").trim()
            val translated = rows.drop(1).joinToString(" ") { it.replace(ASS_BLOCK, "").trim() }.trim()
            if (text.isEmpty()) null else LyricLine(start, text, translated, words, second)
        }.toList()
        // 同一时间、同一侧的两条字幕视为原文 + 译文。
        return events.groupBy { it.timeMs to it.alignEnd }.values.map { group ->
            val main = group.firstOrNull { it.wordTimings.isNotEmpty() } ?: group.first()
            val others = group.filter { it !== main }.joinToString(" ") { it.originalText }
            if (others.isEmpty()) main else main.copy(translatedText = others)
        }.sortedBy { it.timeMs }
    }

    /** 只有男、女标记都出现时才当作对唱：先开口的靠左，另一位靠右，合唱靠左。 */
    fun markSingers(lines: List<LyricLine>): List<LyricLine> {
        val found = lines.mapNotNull { SINGER.find(it.originalText)?.groupValues?.get(1) }
        if ("男" !in found || "女" !in found) return lines
        val first = found.first { it != "合" }
        var current = first
        return lines.mapNotNull { line ->
            val match = SINGER.find(line.originalText)
            if (match != null) current = match.groupValues[1]
            val right = current != first && current != "合"
            if (match == null) return@mapNotNull line.copy(alignEnd = right)
            val text = line.originalText.substring(match.range.last + 1).trim()
            if (text.isEmpty()) return@mapNotNull null
            // 逐字时间里也要去掉标记占用的字。
            var remaining = match.value.count { !it.isWhitespace() }
            val words = line.wordTimings.mapNotNull { word ->
                if (remaining <= 0) word
                else {
                    val cut = minOf(remaining, word.text.length)
                    remaining -= cut
                    word.text.drop(cut).takeIf { it.isNotBlank() }?.let { word.copy(text = it) }
                }
            }
            line.copy(originalText = text, wordTimings = words, alignEnd = right)
        }
    }
}
