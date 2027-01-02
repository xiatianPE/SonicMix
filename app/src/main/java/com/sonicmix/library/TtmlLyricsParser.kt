package com.sonicmix.library

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

/**
 * TTML 歌词解析（Apple Music / AMLL TTML DB 格式）。
 *
 * 要点：
 * - span 的 begin/end 是「绝对时间」，不能再加上 p 的起点；
 * - `ttm:role="x-translation"` 是译文、`x-roman` 是音译，都不能混进原文；
 * - `ttm:role="x-bg"` 是背景和声，并入同一行并加括号；
 * - span 之间只有空格（不含换行）才表示英文单词间的空格。
 */
internal object TtmlLyricsParser {
    private val TIME_ATTRS = arrayOf("begin", "end", "dur")

    private class Node(val name: String, val attrs: Map<String, String>) {
        /** 子节点：Node 或 String（文本）。 */
        val children = ArrayList<Any>()
    }

    private class Collector {
        val main = ArrayList<LyricWord>()
        val bg = ArrayList<LyricWord>()
        val untimed = StringBuilder()
        var translation = ""
        var roman = ""
    }

    fun parse(raw: String, source: String): LyricsResult? =
        parseInternal(raw, source) ?: parseInternal(sanitizeXml(raw), source)

    /** 修复常见的“不合法 XML”：裸 `&`、BOM、XML 声明前的空白。 */
    private fun sanitizeXml(raw: String): String =
        raw.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
            .replace(Regex("&(?!(?:amp|lt|gt|quot|apos|#\\d+|#x[0-9a-fA-F]+);)"), "&amp;")

    private fun parseInternal(raw: String, source: String): LyricsResult? = runCatching {
        val root = buildTree(raw) ?: return@runCatching null

        // iTunes 风格：译文放在 metadata 里，用 p 的 itunes:key 对应 text 的 for
        val itunesTranslations = HashMap<String, String>()
        val translationNodes = ArrayList<Node>()
        findAll(root, "translation", translationNodes)
        translationNodes.firstOrNull()?.children?.forEach { child ->
            if (child is Node && child.name.equals("text", true)) {
                val key = child.attrs["for"]
                val text = textOf(child).trim()
                if (key != null && text.isNotEmpty()) itunesTranslations[key] = text
            }
        }

        val paragraphs = ArrayList<Node>()
        findAll(root, "p", paragraphs)

        val lines = ArrayList<LyricLine>()
        // 对唱分区（和 Apple Music 一致）：v1 在左，其余歌手（v2、v3…）在右；
        // 文件里没有 v1 时，第一个出现的歌手在左。v1000 之类是背景人声，不参与分区。
        val agents = paragraphs.mapNotNull { para ->
            para.attrs["agent"]?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("v1000") }
        }
        val leftAgent = agents.firstOrNull { it.equals("v1", ignoreCase = true) } ?: agents.firstOrNull()
        for (p in paragraphs) {
            val collector = Collector()
            walk(p, collector, inBg = false)

            val paragraphBegin = parseTime(p.attrs["begin"])
            val paragraphEnd = parseTime(p.attrs["end"])
                ?: parseTime(p.attrs["dur"])?.let { (paragraphBegin ?: 0L) + it }
            // 标准 TTML 的 span 时间相对 p；Apple/AMLL 用绝对时间。全部早于 p 起点时按相对时间处理
            shiftIfRelative(collector.main, paragraphBegin)
            shiftIfRelative(collector.bg, paragraphBegin)

            val agent = p.attrs["agent"]?.trim()?.takeIf { it.isNotEmpty() }
            val alignEnd = agent != null && leftAgent != null && !agent.startsWith("v1000") &&
                !agent.equals(leftAgent, ignoreCase = true)

            val words = ArrayList<LyricWord>(collector.main)
            if (collector.bg.isNotEmpty()) {
                val bg = ArrayList(collector.bg)
                val first = bg.first()
                if (!first.text.startsWith("(") && !first.text.startsWith("（")) {
                    bg[0] = first.copy(text = "(" + first.text)
                    val last = bg.last()
                    bg[bg.lastIndex] = last.copy(text = last.text + ")", spaceAfter = false)
                }
                words += bg
            }
            words.sortBy { it.timeMs }
            // 最后一个字没给结束时间：用整行的结束时间补上，扫光才能唱满
            val tail = words.lastOrNull()
            if (tail != null && tail.durationMs <= 0L && paragraphEnd != null && paragraphEnd > tail.timeMs) {
                words[words.lastIndex] = tail.copy(durationMs = paragraphEnd - tail.timeMs)
            }

            val text = if (words.isNotEmpty()) buildText(words)
            else collector.untimed.toString().replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty()) continue

            val translation = collector.translation.ifBlank {
                p.attrs["key"]?.let { itunesTranslations[it] }.orEmpty()
            }
            val time = paragraphBegin ?: words.firstOrNull()?.timeMs ?: -1L
            lines += LyricLine(time, text, translation, words, alignEnd, collector.roman)
        }
        if (lines.isEmpty()) return@runCatching null

        val synced = lines.all { it.timeMs >= 0L }
        val finalLines = if (synced) lines.sortedBy { it.timeMs }
        else lines.map { it.copy(timeMs = -1L, wordTimings = emptyList()) }
        val hasWords = finalLines.any { it.wordTimings.isNotEmpty() }
        com.sonicmix.AppLog.i("歌词", "TTML 解析：${finalLines.size} 行，逐字行 ${finalLines.count { it.wordTimings.isNotEmpty() }} 行，同步=$synced")
        LyricsResult(finalLines, synced, if (hasWords) "$source · 逐字" else source)
    }.onFailure { com.sonicmix.AppLog.e("歌词", "TTML 解析失败：$it") }.getOrNull()

    private fun shiftIfRelative(words: MutableList<LyricWord>, paragraphBegin: Long?) {
        if (words.isEmpty() || paragraphBegin == null) return
        if (words.all { it.timeMs < paragraphBegin - 50L }) {
            for (i in words.indices) words[i] = words[i].copy(timeMs = words[i].timeMs + paragraphBegin)
        }
    }

    private fun buildText(words: List<LyricWord>): String {
        val sb = StringBuilder()
        words.forEach { word ->
            sb.append(word.text)
            if (word.spaceAfter) sb.append(' ')
        }
        return sb.toString().trim()
    }

    private fun buildTree(raw: String): Node? {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(raw))
        val stack = ArrayList<Node>()
        var root: Node? = null
        var tickRate = 1.0
        var frameRate = 30.0
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val attrs = HashMap<String, String>()
                    for (i in 0 until parser.attributeCount) {
                        attrs[parser.getAttributeName(i)] = parser.getAttributeValue(i)
                    }
                    if (root == null) {
                        tickRate = attrs["tickRate"]?.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 1.0
                        val baseFrameRate = attrs["frameRate"]?.toDoubleOrNull()?.takeIf { it > 0.0 } ?: 30.0
                        val multiplier = attrs["frameRateMultiplier"]?.trim()?.split(Regex("\\s+"))
                        val scale = if (multiplier?.size == 2) {
                            val numerator = multiplier[0].toDoubleOrNull()
                            val denominator = multiplier[1].toDoubleOrNull()
                            if (numerator != null && denominator != null && numerator > 0.0 && denominator > 0.0) numerator / denominator else 1.0
                        } else 1.0
                        frameRate = baseFrameRate * scale
                    }
                    // 将 TTML 的 tick、frame offset 和四段式帧时钟统一换成毫秒。
                    for (key in TIME_ATTRS) {
                        val v = attrs[key]?.trim() ?: continue
                        val converted = when {
                            v.endsWith("t") -> v.dropLast(1).toDoubleOrNull()?.let { it / tickRate * 1000.0 }
                            v.endsWith("f") -> v.dropLast(1).toDoubleOrNull()?.let { it / frameRate * 1000.0 }
                            v.count { it == ':' } == 3 -> {
                                val parts = v.split(':')
                                if (parts.size == 4) {
                                    val hours = parts[0].toDoubleOrNull()
                                    val minutes = parts[1].toDoubleOrNull()
                                    val seconds = parts[2].toDoubleOrNull()
                                    val frames = parts[3].toDoubleOrNull()
                                    if (hours != null && minutes != null && seconds != null && frames != null) {
                                        (hours * 3600.0 + minutes * 60.0 + seconds + frames / frameRate) * 1000.0
                                    } else null
                                } else null
                            }
                            else -> null
                        }
                        if (converted != null && converted.isFinite() && converted >= 0.0) {
                            attrs[key] = "${converted.toLong()}ms"
                        }
                    }
                    val node = Node(parser.name, attrs)
                    stack.lastOrNull()?.children?.add(node)
                    if (root == null) root = node
                    stack.add(node)
                }
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                    stack.lastOrNull()?.children?.add(parser.text ?: "")
                }
                XmlPullParser.END_TAG -> {
                    if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                }
            }
            event = parser.next()
        }
        return root
    }

    private fun findAll(node: Node, name: String, out: MutableList<Node>) {
        if (node.name.equals(name, true)) out.add(node)
        node.children.forEach { if (it is Node) findAll(it, name, out) }
    }

    private fun textOf(node: Node): String {
        val sb = StringBuilder()
        node.children.forEach { child ->
            when (child) {
                is String -> sb.append(child)
                is Node -> sb.append(textOf(child))
            }
        }
        return sb.toString()
    }

    private fun walk(node: Node, c: Collector, inBg: Boolean) {
        val list = if (inBg) c.bg else c.main
        for (child in node.children) {
            when (child) {
                is String -> {
                    if (child.isBlank()) {
                        // 只有「纯空格、不含换行」才算词间空格；带换行的是 XML 缩进，忽略
                        if (child.isNotEmpty() && !child.contains('\n') && !child.contains('\r') && list.isNotEmpty()) {
                            list[list.lastIndex] = list.last().copy(spaceAfter = true)
                        }
                    } else if (!inBg) {
                        c.untimed.append(child)
                    }
                }
                is Node -> {
                    if (!child.name.equals("span", true)) continue
                    val role = child.attrs["role"]?.lowercase()
                    when {
                        role == "x-translation" -> {
                            val t = textOf(child).trim()
                            if (t.isNotEmpty()) c.translation = if (c.translation.isEmpty()) t else c.translation + " " + t
                        }
                        role == "x-roman" -> {
                            val r = textOf(child).trim()
                            if (r.isNotEmpty()) c.roman = if (c.roman.isEmpty()) r else c.roman + " " + r
                        }
                        role == "x-bg" -> walk(child, c, inBg = true)
                        child.children.any { it is Node && it.name.equals("span", true) } -> walk(child, c, inBg)
                        else -> addWord(child, list)
                    }
                }
            }
        }
    }

    private fun addWord(span: Node, list: MutableList<LyricWord>) {
        val raw = textOf(span)
        val text = raw.trim()
        if (text.isEmpty()) {
            if (raw.isNotEmpty() && !raw.contains('\n') && list.isNotEmpty()) {
                list[list.lastIndex] = list.last().copy(spaceAfter = true)
            }
            return
        }
        if (raw.first().isWhitespace() && !raw.first().let { it == '\n' || it == '\r' } && list.isNotEmpty()) {
            list[list.lastIndex] = list.last().copy(spaceAfter = true)
        }
        val begin = parseTime(span.attrs["begin"])
        val end = parseTime(span.attrs["end"])
            ?: parseTime(span.attrs["dur"])?.let { (begin ?: 0L) + it }
        val start = begin ?: list.lastOrNull()?.let { it.timeMs + it.durationMs } ?: 0L
        val duration = end?.let { (it - start).coerceAtLeast(0L) } ?: 0L
        list += LyricWord(start, text, duration, spaceAfter = raw.last().isWhitespace() && raw.last() != '\n')
    }

    /** hh:mm:ss.mmm、mm:ss.mmm、ss.mmm、1.2s、250ms 等写法。 */
    fun parseTime(value: String?): Long? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            when {
                raw.endsWith("ms") -> raw.dropLast(2).toDouble().toLong()
                raw.endsWith("h") -> (raw.dropLast(1).toDouble() * 3_600_000.0).toLong()
                raw.endsWith("m") -> (raw.dropLast(1).toDouble() * 60_000.0).toLong()
                raw.endsWith("s") -> (raw.dropLast(1).toDouble() * 1_000.0).toLong()
                raw.contains(':') -> {
                    val parts = raw.split(':')
                    when (parts.size) {
                        3 -> ((parts[0].toDouble() * 3600 + parts[1].toDouble() * 60 + parts[2].toDouble()) * 1000).toLong()
                        2 -> ((parts[0].toDouble() * 60 + parts[1].toDouble()) * 1000).toLong()
                        else -> null
                    }
                }
                else -> (raw.toDouble() * 1000.0).toLong()
            }
        }.getOrNull()
    }
}
