package com.sonicmix.library

import android.content.Context
import java.io.File

/**
 * 读取内嵌歌词（FLAC / MP3 / M4A 标签）与同名歌词文件，
 * 解析 TTML / QRC / YRC / KRC / ASS / SRT / VTT / LRC / 纯文本。
 */
internal object EmbeddedLyricsParser {
    private val SIDECAR_EXTENSIONS =
        listOf("ttml", "xml", "qrc", "yrc", "krc", "ass", "ssa", "srt", "vtt")

    /** 内嵌歌词：优先返回带时间轴的；只有纯文本时返回纯文本，由上层决定是否继续找更好的来源。 */
    fun read(context: Context, track: Track): LyricsResult? {
        var plain: LyricsResult? = null
        var synced: LyricsResult? = null
        // 内嵌里可能同时有普通 LRC 和 TTML：逐字的优先，不能被排在前面的逐行歌词抢先
        for (raw in EmbeddedTagReader.read(context, track)) {
            val result = parse(raw, "内嵌歌词") ?: continue
            if (result.synced) {
                if (result.hasWordTimings) return result
                if (synced == null) synced = result
            } else if (plain == null) plain = result
        }
        return synced ?: plain
    }

    fun readSidecar(track: Track): LyricsResult? {
        val path = track.filePath
        if (path.startsWith("content://") || path.startsWith("file://")) return null
        val sidecar = findSibling(File(path), SIDECAR_EXTENSIONS)
            ?.takeIf { it.length() in 1..5_000_000L } ?: return null
        val label = "同名 ${sidecar.extension.uppercase()}"
        return runCatching { parse(sidecar.readText(Charsets.UTF_8), label) }.getOrNull()
    }

    /**
     * 在音频文件同目录找同名文件（扩展名不区分大小写）。
     * 注意：Android 11+ 读取 .lrc/.ttml 这类非媒体文件需要「所有文件访问权限」，否则这里会返回 null。
     */
    fun findSibling(audio: File, extensions: List<String>): File? {
        val dir = audio.parentFile ?: return null
        val base = audio.nameWithoutExtension
        for (ext in extensions) {
            for (name in listOf("$base.$ext", "$base.${ext.uppercase()}")) {
                val f = File(dir, name)
                if (f.isFile && f.canRead()) return f
            }
        }
        val files = dir.listFiles() ?: return null
        return files.firstOrNull { f ->
            f.isFile && f.canRead() && f.nameWithoutExtension.equals(base, true) &&
                extensions.any { f.extension.equals(it, true) }
        }
    }

    fun parse(raw: String, source: String): LyricsResult? {
        val trimmed = raw.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (trimmed.startsWith("<") &&
            (trimmed.contains(":tt") || trimmed.contains("ttml", true) ||
                trimmed.contains("<tt", true) || trimmed.contains("<p", true))
        ) {
            TtmlLyricsParser.parse(trimmed, "$source · TTML")?.let { return it }
        }
        val lines = ExtraLyricFormats.parse(trimmed).ifEmpty {
            ExtraLyricFormats.markSingers(LyricsRepository.parseEmbeddedLrc(raw))
        }
        if (lines.isNotEmpty()) {
            val hasWords = lines.any { it.wordTimings.isNotEmpty() }
            return LyricsResult(lines, true, if (hasWords) "$source · 逐字" else source)
        }
        val text = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return text.takeIf { it.isNotEmpty() }
            ?.let { list -> LyricsResult(list.map { LyricLine(-1L, it) }, false, "$source · 纯文本") }
    }
}
