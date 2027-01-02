package com.sonicmix.library

import android.content.Context
import com.sonicmix.AppLog
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 直接读取音频文件里的内嵌歌词（Android 的 MediaMetadataRetriever 没有歌词字段）。
 * 支持：FLAC（Vorbis Comment）、MP3 等带 ID3v2 的文件（USLT / SYLT / TXXX）、M4A（©lyr）。
 * 通过 FileChannel 随机读取，只读歌词帧，不会把封面图读进内存。
 */
internal object EmbeddedTagReader {
    private const val MAX_BLOCK = 8 * 1024 * 1024

    /** Read BPM from ID3 TBPM/TXXX or FLAC Vorbis comments without decoding audio. */
    fun readBpm(context: Context, uri: android.net.Uri): Double? {
        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
            ?: return null
        return try {
            pfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { stream ->
                    readBpmChannel(stream.channel)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readBpmChannel(ch: FileChannel): Double? {
        val head = readAt(ch, 0L, 10) ?: return null
        var audioStart = 0L
        if (head.size >= 10 && head[0] == 'I'.code.toByte() &&
            head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()
        ) {
            val version = head[3].toInt() and 0xff
            val tagSize = synchsafe(head, 6)
            var pos = 10L
            val tagEnd = (10L + tagSize).coerceAtMost(ch.size())
            if (version >= 3 && (head[5].toInt() and 0x40) != 0) {
                val ext = readAt(ch, pos, 4)
                if (ext != null) pos += (if (version == 4) synchsafe(ext, 0) else beInt(ext, 0) + 4).coerceAtLeast(0)
            }
            val idLen = if (version == 2) 3 else 4
            val headerLen = if (version == 2) 6 else 10
            while (pos + headerLen <= tagEnd) {
                val frame = readAt(ch, pos, headerLen) ?: break
                if (frame[0].toInt() == 0) break
                val id = String(frame, 0, idLen, Charsets.ISO_8859_1)
                val size = when (version) {
                    2 -> ((frame[3].toInt() and 0xff) shl 16) or ((frame[4].toInt() and 0xff) shl 8) or (frame[5].toInt() and 0xff)
                    3 -> beInt(frame, 4)
                    else -> synchsafe(frame, 4)
                }
                if (size <= 0 || pos + headerLen + size > tagEnd) break
                if (id == "TBPM" || id == "TBP") {
                    val raw = readAt(ch, pos + headerLen, size)
                    val value = raw?.let { String(it, Charsets.ISO_8859_1).trim('\u0000', ' ', '\n', '\r').toDoubleOrNull() }
                    normalizeBpm(value)?.let { return it }
                } else if (id == "TXXX" || id == "TXX") {
                    val raw = readAt(ch, pos + headerLen, size)
                    if (raw != null && raw.isNotEmpty()) {
                        val enc = raw[0].toInt() and 0xff
                        val term = findTerminator(raw, 1, enc)
                        if (term > 0 && decode(raw, 1, term, enc).trim().equals("BPM", true)) {
                            val valueStart = term + if (enc == 1 || enc == 2) 2 else 1
                            val value = decode(raw, valueStart, raw.size, enc).trim().toDoubleOrNull()
                            normalizeBpm(value)?.let { return it }
                        }
                    }
                }
                pos += headerLen + size
            }
            audioStart = tagEnd + if ((head[5].toInt() and 0x10) != 0) 10L else 0L
        }
        val sig = readAt(ch, audioStart, 4) ?: return null
        if (String(sig, Charsets.ISO_8859_1) != "fLaC") return null
        var pos = audioStart + 4L
        var guard = 0
        while (guard++ < 64) {
            val h = readAt(ch, pos, 4) ?: break
            val last = (h[0].toInt() and 0x80) != 0
            val type = h[0].toInt() and 0x7f
            val len = ((h[1].toInt() and 0xff) shl 16) or ((h[2].toInt() and 0xff) shl 8) or (h[3].toInt() and 0xff)
            if (type == 4 && len in 8..MAX_BLOCK) {
                val data = readAt(ch, pos + 4L, len)
                if (data != null) {
                    var p = 0
                    val vendor = leInt(data, p); p += 4
                    if (vendor >= 0 && p + vendor + 4 <= data.size) {
                        p += vendor
                        val count = leInt(data, p); p += 4
                        repeat(count.coerceIn(0, 100_000)) {
                            if (p + 4 > data.size) return@repeat
                            val size = leInt(data, p); p += 4
                            if (size < 0 || p + size > data.size) return@repeat
                            val entry = String(data, p, size, Charsets.UTF_8)
                            p += size
                            val split = entry.indexOf('=')
                            if (split > 0 && entry.substring(0, split).trim().equals("BPM", true)) {
                                normalizeBpm(entry.substring(split + 1).trim().toDoubleOrNull())?.let { return it }
                            }
                        }
                    }
                }
            }
            pos += 4L + len
            if (last) break
        }
        return null
    }

    private fun normalizeBpm(value: Double?): Double? {
        if (value == null || !value.isFinite() || value <= 0.0) return null
        var bpm = value
        while (bpm < 60.0 && bpm * 2.0 <= 180.0) bpm *= 2.0
        while (bpm > 180.0 && bpm / 2.0 >= 60.0) bpm /= 2.0
        return bpm.takeIf { it in 60.0..180.0 }
    }

    /** 返回所有找到的歌词文本（可能是 LRC / TTML / 纯文本），带时间轴的排在前面。 */
    fun read(context: Context, track: Track): List<String> {
        val found = ArrayList<String>()
        val pfdResult = runCatching { context.contentResolver.openFileDescriptor(track.uri, "r") }
        val pfd = pfdResult.getOrNull()
        if (pfd == null) AppLog.w("歌词", "内嵌：无法通过 URI 打开音频（${pfdResult.exceptionOrNull()}），改用路径 ${track.filePath}")
        if (pfd != null) {
            pfd.use { desc -> FileInputStream(desc.fileDescriptor).use { found += readChannel(it.channel) } }
        } else {
            val file = File(track.filePath)
            if (file.isFile && file.canRead()) {
                FileInputStream(file).use { found += readChannel(it.channel) }
            }
        }
        val result = found.map { it.trim('\uFEFF', '\u0000') }.filter { it.isNotBlank() }
            .sortedByDescending { looksTimed(it) }
        AppLog.i("歌词", "内嵌：共找到 ${result.size} 段歌词文本" + result.firstOrNull()?.let { "，首段开头：" + it.take(40).replace("\n", " ") }.orEmpty())
        return result
    }

    private val TIMED = Regex("\\[\\d{1,3}:\\d{2}")

    private fun looksTimed(text: String): Boolean =
        TIMED.containsMatchIn(text) || (text.trimStart().startsWith("<") && text.contains("begin=", true))

    private fun readChannel(ch: FileChannel): List<String> {
        val out = ArrayList<String>()
        var audioStart = 0L
        val head = readAt(ch, 0, 10)
        if (head == null) { AppLog.w("歌词", "内嵌：文件头读取失败（文件为空或无法读取）"); return out }
        if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            val tagSize = synchsafe(head, 6)
            runCatching { out += readId3(ch, head, tagSize) }
            audioStart = 10L + tagSize + (if ((head[5].toInt() and 0x10) != 0) 10 else 0)
        }
        val sig = readAt(ch, audioStart, 8)
        AppLog.i("歌词", "内嵌：文件头 = " + (sig?.let { String(it, 0, 4, Charsets.ISO_8859_1).filter { c -> c.code in 32..126 } + "/" + String(it, 4, 4, Charsets.ISO_8859_1).filter { c -> c.code in 32..126 } } ?: "读取失败") + "，ID3 起始偏移 = $audioStart")
        if (sig != null) {
            if (String(sig, 0, 4, Charsets.ISO_8859_1) == "fLaC") {
                runCatching { out += readFlac(ch, audioStart + 4) }
            } else if (String(sig, 4, 4, Charsets.ISO_8859_1) == "ftyp") {
                runCatching { walkMp4(ch, audioStart, ch.size(), out, 0) }
            }
        }
        if (sig != null) runCatching { readOtherContainers(ch, String(sig, 0, 4, Charsets.ISO_8859_1), audioStart, out) }
        if (out.isEmpty()) runCatching { readApe(ch, out) }
        return out
    }

    // ───────────────────────── Ogg / WAV / AIFF / DSF / APE ─────────────────────────

    private fun readOtherContainers(ch: FileChannel, magic: String, start: Long, out: MutableList<String>) {
        when (magic) {
            "OggS" -> readOgg(ch, start, out)
            "RIFF", "FORM" -> {
                val little = magic == "RIFF"
                var pos = start + 12
                var guard = 0
                while (guard++ < 256) {
                    val h = readAt(ch, pos, 8) ?: break
                    val size = (if (little) leInt(h, 4) else beInt(h, 4)).toLong() and 0xFFFFFFFFL
                    if (String(h, 0, 4, Charsets.ISO_8859_1).equals("id3 ", true)) readId3At(ch, pos + 8, out)
                    pos += 8 + size + (size and 1)
                }
            }
            "DSD " -> {
                val h = readAt(ch, start + 20, 8) ?: return
                val offset = (leInt(h, 0).toLong() and 0xFFFFFFFFL) or (leInt(h, 4).toLong() shl 32)
                if (offset > 0) readId3At(ch, offset, out)
            }
        }
    }

    private fun readId3At(ch: FileChannel, base: Long, out: MutableList<String>) {
        val head = readAt(ch, base, 10) ?: return
        if (String(head, 0, 3, Charsets.ISO_8859_1) == "ID3") out += readId3(ch, head, synchsafe(head, 6), base)
    }

    /** 按页拼回数据包，找 Vorbis / Opus 的注释包（通常是第二个包）。 */
    private fun readOgg(ch: FileChannel, start: Long, out: MutableList<String>) {
        val packets = HashMap<Int, java.io.ByteArrayOutputStream>()
        var pos = start
        var pages = 0
        while (pages++ < 4096) {
            val h = readAt(ch, pos, 27) ?: return
            if (String(h, 0, 4, Charsets.ISO_8859_1) != "OggS") return
            val serial = leInt(h, 14)
            val lacing = readAt(ch, pos + 27, h[26].toInt() and 0xFF) ?: return
            var body = pos + 27 + lacing.size
            for (l in lacing) {
                val n = l.toInt() and 0xFF
                val packet = packets.getOrPut(serial) { java.io.ByteArrayOutputStream() }
                packet.write(readAt(ch, body, n) ?: return)
                body += n
                if (packet.size() > MAX_BLOCK) return
                if (n < 255) {
                    val data = packet.toByteArray()
                    packet.reset()
                    val text = String(data, 0, minOf(8, data.size), Charsets.ISO_8859_1)
                    val skip = when {
                        text == "OpusTags" -> 8
                        text.startsWith("\u0003vorbis") -> 7
                        else -> 0
                    }
                    if (skip > 0) { out += parseVorbisComments(data.copyOfRange(skip, data.size)); return }
                }
            }
            pos = body
        }
    }

    /** APEv2（.ape / .wv / .mpc，也见于部分 MP3）：标签在文件末尾，后面可能还跟着 128 字节的 ID3v1。 */
    private fun readApe(ch: FileChannel, out: MutableList<String>) {
        for (tail in longArrayOf(0L, 128L)) {
            val footerAt = ch.size() - tail - 32
            val f = readAt(ch, footerAt, 32) ?: continue
            if (String(f, 0, 8, Charsets.ISO_8859_1) != "APETAGEX") continue
            val size = leInt(f, 12) - 32
            val data = readAt(ch, footerAt - size, size) ?: return
            var p = 0
            var left = leInt(f, 16)
            while (left-- > 0 && p + 8 < data.size) {
                val len = leInt(data, p)
                var end = p + 8
                while (end < data.size && data[end].toInt() != 0) end++
                val key = String(data, p + 8, end - p - 8, Charsets.ISO_8859_1).uppercase()
                if (len < 0 || len > data.size - end - 1) return
                if (key.contains("LYRIC")) out += String(data, end + 1, len, Charsets.UTF_8)
                p = end + 1 + len
            }
            return
        }
    }

    // ───────────────────────── FLAC / Vorbis Comment ─────────────────────────

    private fun readFlac(ch: FileChannel, start: Long): List<String> {
        val out = ArrayList<String>()
        var pos = start
        var guard = 0
        while (guard++ < 64) {
            val h = readAt(ch, pos, 4) ?: break
            val isLast = (h[0].toInt() and 0x80) != 0
            val type = h[0].toInt() and 0x7F
            val len = ((h[1].toInt() and 0xFF) shl 16) or ((h[2].toInt() and 0xFF) shl 8) or (h[3].toInt() and 0xFF)
            if (type == 4 && len in 8..MAX_BLOCK) {
                readAt(ch, pos + 4, len)?.let { out += parseVorbisComments(it) }
            }
            pos += 4L + len
            if (isLast) break
        }
        return out
    }

    private fun parseVorbisComments(data: ByteArray): List<String> {
        val out = ArrayList<String>()
        var p = 0
        if (data.size < 8) return out
        val vendorLen = leInt(data, p); p += 4
        if (vendorLen < 0 || p + vendorLen + 4 > data.size) return out
        p += vendorLen
        val count = leInt(data, p); p += 4
        var i = 0
        while (i < count && p + 4 <= data.size) {
            val len = leInt(data, p); p += 4
            if (len < 0 || p + len > data.size) break
            val entry = String(data, p, len, Charsets.UTF_8)
            p += len
            i++
            val eq = entry.indexOf('=')
            if (eq <= 0) continue
            val key = entry.substring(0, eq).uppercase().replace(" ", "")
            AppLog.i("歌词", "内嵌：Vorbis 标签 $key（${entry.length - eq - 1} 字符）")
            if (key.startsWith("LYRIC") || key == "UNSYNCEDLYRICS" || key == "SYNCEDLYRICS" || key == "LYRICSTTML") {
                out += entry.substring(eq + 1)
            }
        }
        return out
    }

    // ───────────────────────── ID3v2 ─────────────────────────

    private fun readId3(ch: FileChannel, head: ByteArray, tagSize: Int, base: Long = 0L): List<String> {
        val out = ArrayList<String>()
        val version = head[3].toInt()
        if (version !in 2..4) return out
        val tagEnd = base + 10L + tagSize
        var pos = base + 10L
        if (version >= 3 && (head[5].toInt() and 0x40) != 0) {
            // 扩展头
            val ext = readAt(ch, pos, 4) ?: return out
            val extSize = if (version == 4) synchsafe(ext, 0) else beInt(ext, 0) + 4
            pos += extSize.coerceAtLeast(0)
        }
        val idLen = if (version == 2) 3 else 4
        val headerLen = if (version == 2) 6 else 10
        while (pos + headerLen <= tagEnd) {
            val fh = readAt(ch, pos, headerLen) ?: break
            if (fh[0].toInt() == 0) break
            val id = String(fh, 0, idLen, Charsets.ISO_8859_1)
            if (!id.all { it.isUpperCase() || it.isDigit() }) break
            if (id == "USLT" || id == "SYLT" || id == "TXXX") AppLog.i("歌词", "内嵌：ID3 帧 $id")
            val size = when (version) {
                2 -> ((fh[3].toInt() and 0xFF) shl 16) or ((fh[4].toInt() and 0xFF) shl 8) or (fh[5].toInt() and 0xFF)
                3 -> beInt(fh, 4)
                else -> synchsafe(fh, 4)
            }
            if (size < 0) break
            val flags2 = if (version >= 3) fh[9].toInt() and 0xFF else 0
            val dataStart = pos + headerLen
            val isLyricFrame = id == "USLT" || id == "ULT" || id == "SYLT" || id == "SLT" ||
                id == "TXXX" || id == "TXX"
            if (isLyricFrame && size in 1..MAX_BLOCK && dataStart + size <= tagEnd) {
                var data = readAt(ch, dataStart, size)
                if (data != null) {
                    if (version == 4 && (flags2 and 0x02) != 0) data = removeUnsync(data)
                    if (version == 4 && (flags2 and 0x01) != 0 && data.size > 4) data = data.copyOfRange(4, data.size)
                    when (id) {
                        "USLT", "ULT" -> parseUslt(data)?.let { out += it }
                        "SYLT", "SLT" -> parseSylt(data)?.let { out += it }
                        else -> parseTxxx(data)?.let { out += it }
                    }
                }
            }
            pos = dataStart + size
        }
        return out
    }

    private fun parseUslt(d: ByteArray): String? {
        if (d.size < 5) return null
        val enc = d[0].toInt() and 0xFF
        var p = 4 // 编码 + 3 字节语言
        val term = findTerminator(d, p, enc)
        if (term < 0) return null
        p = term + (if (enc == 1 || enc == 2) 2 else 1)
        return decode(d, p, d.size, enc).takeIf { it.isNotBlank() }
    }

    private fun parseTxxx(d: ByteArray): String? {
        if (d.size < 3) return null
        val enc = d[0].toInt() and 0xFF
        val term = findTerminator(d, 1, enc)
        if (term < 0) return null
        val desc = decode(d, 1, term, enc).lowercase()
        if (!desc.contains("lyric") && !desc.contains("歌词")) return null
        val p = term + (if (enc == 1 || enc == 2) 2 else 1)
        return decode(d, p, d.size, enc).takeIf { it.isNotBlank() }
    }

    /** SYLT：同步歌词。只支持毫秒时间戳（格式 2），转成标准 LRC 文本。 */
    private fun parseSylt(d: ByteArray): String? {
        if (d.size < 8) return null
        val enc = d[0].toInt() and 0xFF
        val format = d[4].toInt() and 0xFF
        if (format != 2) return null
        val termSize = if (enc == 1 || enc == 2) 2 else 1
        var p = 6
        val descEnd = findTerminator(d, p, enc)
        if (descEnd < 0) return null
        p = descEnd + termSize
        val sb = StringBuilder()
        while (p < d.size) {
            val end = findTerminator(d, p, enc)
            if (end < 0 || end + termSize + 4 > d.size) break
            val text = decode(d, p, end, enc).trim('\n', '\r')
            val ms = beInt(d, end + termSize).toLong() and 0xFFFFFFFFL
            p = end + termSize + 4
            if (text.isBlank()) continue
            val minutes = ms / 60_000
            val seconds = (ms % 60_000) / 1_000
            val hundredths = (ms % 1_000) / 10
            sb.append(String.format("[%02d:%02d.%02d]%s\n", minutes, seconds, hundredths, text))
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun findTerminator(b: ByteArray, from: Int, enc: Int): Int {
        if (enc == 1 || enc == 2) {
            var i = from
            while (i + 1 < b.size) {
                if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && (i - from) % 2 == 0) return i
                i++
            }
            return -1
        }
        for (i in from until b.size) if (b[i].toInt() == 0) return i
        return -1
    }

    internal fun decode(b: ByteArray, from: Int, to: Int, enc: Int): String {
        if (to <= from) return ""
        val len = to - from
        return when (enc) {
            1 -> when {
                len >= 2 && b[from] == 0xFE.toByte() && b[from + 1] == 0xFF.toByte() ->
                    String(b, from + 2, len - 2, Charsets.UTF_16BE)
                len >= 2 && b[from] == 0xFF.toByte() && b[from + 1] == 0xFE.toByte() ->
                    String(b, from + 2, len - 2, Charsets.UTF_16LE)
                else -> String(b, from, len, Charsets.UTF_16LE)
            }
            2 -> String(b, from, len, Charsets.UTF_16BE)
            3 -> String(b, from, len, Charsets.UTF_8)
            else -> decodeLegacy(b, from, len)
        }
    }

    /** 编码 0 本应是 Latin-1，但中文 MP3 标签里经常是 UTF-8 或 GBK，这里逐个尝试。 */
    private fun decodeLegacy(b: ByteArray, from: Int, len: Int): String {
        var high = false
        for (i in from until from + len) if (b[i].toInt() < 0) { high = true; break }
        if (!high) return String(b, from, len, Charsets.ISO_8859_1)
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b, from, len)).toString()
        } catch (_: CharacterCodingException) {
            runCatching { String(b, from, len, Charset.forName("GBK")) }
                .getOrElse { String(b, from, len, Charsets.ISO_8859_1) }
        }
    }

    private fun removeUnsync(data: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(data.size)
        var i = 0
        while (i < data.size) {
            out.write(data[i].toInt())
            if (data[i] == 0xFF.toByte() && i + 1 < data.size && data[i + 1].toInt() == 0) i++
            i++
        }
        return out.toByteArray()
    }

    // ───────────────────────── MP4 / M4A ─────────────────────────

    private fun walkMp4(ch: FileChannel, start: Long, end: Long, out: MutableList<String>, depth: Int) {
        if (depth > 6) return
        var pos = start
        while (pos + 8 <= end) {
            val h = readAt(ch, pos, 8) ?: return
            var size = beInt(h, 0).toLong() and 0xFFFFFFFFL
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            var header = 8L
            if (size == 1L) {
                val ext = readAt(ch, pos + 8, 8) ?: return
                size = beLong(ext)
                header = 16L
            } else if (size == 0L) {
                size = end - pos
            }
            if (size < header) return
            val bodyStart = pos + header
            val bodyEnd = minOf(pos + size, end)
            when (type) {
                "moov", "udta", "ilst" -> walkMp4(ch, bodyStart, bodyEnd, out, depth + 1)
                "meta" -> walkMp4(ch, bodyStart + 4, bodyEnd, out, depth + 1)
                "\u00A9lyr" -> readMp4Data(ch, bodyStart, bodyEnd)?.let { out += it }
            }
            pos += size
        }
    }

    private fun readMp4Data(ch: FileChannel, start: Long, end: Long): String? {
        var pos = start
        while (pos + 16 <= end) {
            val h = readAt(ch, pos, 8) ?: return null
            val size = beInt(h, 0).toLong() and 0xFFFFFFFFL
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            if (size < 8) return null
            if (type == "data") {
                val len = (size - 16).toInt()
                if (len <= 0 || len > MAX_BLOCK) return null
                val body = readAt(ch, pos + 16, len) ?: return null
                return String(body, Charsets.UTF_8).takeIf { it.isNotBlank() }
            }
            pos += size
        }
        return null
    }

    // ───────────────────────── 工具 ─────────────────────────

    internal fun readAt(ch: FileChannel, pos: Long, len: Int): ByteArray? {
        if (len < 0 || len > MAX_BLOCK || pos < 0) return null
        val buf = ByteBuffer.allocate(len)
        var p = pos
        while (buf.hasRemaining()) {
            val n = ch.read(buf, p)
            if (n < 0) break
            p += n
        }
        return if (buf.hasRemaining()) null else buf.array()
    }

    internal fun synchsafe(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0x7F) shl 21) or ((b[o + 1].toInt() and 0x7F) shl 14) or
            ((b[o + 2].toInt() and 0x7F) shl 7) or (b[o + 3].toInt() and 0x7F)

    internal fun beInt(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    internal fun beLong(b: ByteArray): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[i].toLong() and 0xFF)
        return v
    }

    internal fun leInt(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
}
