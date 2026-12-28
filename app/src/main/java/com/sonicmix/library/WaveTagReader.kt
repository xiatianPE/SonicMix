package com.sonicmix.library

import android.content.Context
import android.net.Uri
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset

/** RIFF/WAVE 元标签读取器：只遍历容器块，不解码或载入 PCM。 */
internal object WaveTagReader {
    data class Tags(val title: String? = null, val artist: String? = null, val album: String? = null, val trackNumber: Int? = null)
    private const val MAX_CHUNK = 4 * 1024 * 1024L

    fun read(context: Context, uri: Uri): Tags {
        val pfd = runCatching { context.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return Tags()
        return try { pfd.use { fd -> FileInputStream(fd.fileDescriptor).use { read(it.channel) } } }
        catch (_: Exception) { Tags() }
    }

    private fun read(ch: FileChannel): Tags {
        val h = readAt(ch, 0L, 12) ?: return Tags()
        if (ascii(h, 0, 4) !in setOf("RIFF", "RF64") || ascii(h, 8, 4) != "WAVE") return Tags()
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var track: Int? = null
        var pos = 12L
        val fileSize = ch.size()
        var count = 0
        while (pos + 8L <= fileSize && count++ < 4096) {
            val head = readAt(ch, pos, 8) ?: break
            val id = ascii(head, 0, 4)
            val size = uint32le(head, 4)
            val start = pos + 8L
            if (start > fileSize || size < 0L) break
            val end = minOf(start + size, fileSize)
            val available = end - start
            when (id) {
                "LIST" -> if (available >= 4L && readAt(ch, start, 4)?.let { ascii(it, 0, 4) } == "INFO") {
                    val info = readInfo(ch, start + 4L, end)
                    title = title ?: info["INAM"]; artist = artist ?: info["IART"]
                    album = album ?: info["IPRD"]; track = track ?: parseTrack(info["ITRK"])
                }
                "ID3 ", "id3 " -> if (available in 10L..MAX_CHUNK) {
                    val tags = readAt(ch, start, available.toInt())?.let(::readId3).orEmpty()
                    title = title ?: tags["TIT2"]; artist = artist ?: tags["TPE1"]
                    album = album ?: tags["TALB"]; track = track ?: parseTrack(tags["TRCK"])
                }
                "bext" -> if (available >= 256L) {
                    val bytes = readAt(ch, start, minOf(available, 384L).toInt())
                    if (bytes != null) {
                        title = title ?: decodeText(bytes.copyOfRange(0, 256))
                        if (bytes.size >= 384) artist = artist ?: decodeText(bytes.copyOfRange(256, 384))
                    }
                }
                "iXML" -> if (available in 1L..MAX_CHUNK) {
                    val xml = readAt(ch, start, available.toInt())?.let(::decodeText).orEmpty()
                    title = title ?: xmlValue(xml, "TITLE"); artist = artist ?: xmlValue(xml, "ARTIST")
                    album = album ?: xmlValue(xml, "PROJECT")
                }
            }
            if (title != null && artist != null && album != null && track != null) break
            val next = start + size + (size and 1L)
            if (next <= pos || next > fileSize) break
            pos = next
        }
        return Tags(title.clean(), artist.clean(), album.clean(), track)
    }

    private fun readInfo(ch: FileChannel, start: Long, end: Long): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        var pos = start; var count = 0
        while (pos + 8L <= end && count++ < 256) {
            val h = readAt(ch, pos, 8) ?: break
            val key = ascii(h, 0, 4); val size = uint32le(h, 4); val valueStart = pos + 8L
            if (size < 0L || size > MAX_CHUNK || valueStart + size > end) break
            if (key in setOf("INAM", "IART", "IPRD", "ITRK")) {
                readAt(ch, valueStart, size.toInt())?.let(::decodeText)?.takeIf(String::isNotBlank)?.let { out[key] = it }
            }
            pos = valueStart + size + (size and 1L)
        }
        return out
    }

    private fun readId3(data: ByteArray): Map<String, String> {
        if (data.size < 10 || ascii(data, 0, 3) != "ID3") return emptyMap()
        val version = data[3].toInt() and 255
        if (version !in 3..4) return emptyMap()
        val end = 10 + synchsafe(data, 6).coerceAtMost(data.size - 10)
        val out = LinkedHashMap<String, String>(); var pos = 10
        while (pos + 10 <= end) {
            val id = ascii(data, pos, 4)
            if (id.all { it == 0.toChar() }) break
            val size = if (version == 4) synchsafe(data, pos + 4) else beInt(data, pos + 4)
            if (size <= 0 || pos + 10L + size > end) break
            if (id in setOf("TIT2", "TPE1", "TALB", "TRCK")) {
                decodeId3Text(data, pos + 10, size)?.takeIf(String::isNotBlank)?.let { out[id] = it }
            }
            pos += 10 + size
        }
        return out
    }

    private fun decodeId3Text(data: ByteArray, offset: Int, size: Int): String? {
        if (size <= 1) return null
        val enc = data[offset].toInt() and 255
        val bytes = data.copyOfRange(offset + 1, offset + size)
        val charset = when (enc) {
            1 -> if (bytes.size >= 2 && bytes[0] == 0xFE.toByte()) Charsets.UTF_16BE else Charsets.UTF_16LE
            2 -> Charsets.UTF_16BE
            3 -> Charsets.UTF_8
            else -> Charsets.ISO_8859_1
        }
        return runCatching { String(bytes, charset).trim(0.toChar(), ' ', '\r', '\n') }.getOrNull()
    }

    private fun xmlValue(xml: String, tag: String): String? =
        Regex("<\\s*$tag\\s*>(.*?)<\\s*/\\s*$tag\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
            .find(xml)?.groupValues?.getOrNull(1)?.trim()?.takeIf(String::isNotBlank)

    private fun parseTrack(value: String?): Int? = value?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf { it > 0 }
    private fun String?.clean(): String? = this?.trim()?.trim(0.toChar())?.takeIf(String::isNotBlank)

    private fun decodeText(bytes: ByteArray): String {
        val zero = bytes.indexOf(0); val raw = bytes.copyOfRange(0, if (zero < 0) bytes.size else zero)
        val utf8 = runCatching { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(raw)).toString() }.getOrNull()
        return (utf8?.takeIf(String::isNotBlank)
            ?: runCatching { String(raw, Charset.forName("GBK")) }.getOrElse { String(raw, Charsets.ISO_8859_1) }).trim()
    }

    private fun readAt(ch: FileChannel, pos: Long, len: Int): ByteArray? {
        if (pos < 0L || len < 0 || pos + len > ch.size()) return null
        val b = ByteBuffer.allocate(len); var p = pos
        while (b.hasRemaining()) { val n = ch.read(b, p); if (n <= 0) return null; p += n }
        return b.array()
    }
    private fun ascii(b: ByteArray, p: Int, n: Int) = String(b, p, n, Charsets.ISO_8859_1)
    private fun uint32le(b: ByteArray, p: Int): Long =
        (b[p].toLong() and 255L) or ((b[p + 1].toLong() and 255L) shl 8) or
            ((b[p + 2].toLong() and 255L) shl 16) or ((b[p + 3].toLong() and 255L) shl 24)
    private fun beInt(b: ByteArray, p: Int): Int =
        ((b[p].toInt() and 255) shl 24) or ((b[p + 1].toInt() and 255) shl 16) or
            ((b[p + 2].toInt() and 255) shl 8) or (b[p + 3].toInt() and 255)
    private fun synchsafe(b: ByteArray, p: Int): Int =
        ((b[p].toInt() and 127) shl 21) or ((b[p + 1].toInt() and 127) shl 14) or
            ((b[p + 2].toInt() and 127) shl 7) or (b[p + 3].toInt() and 127)
}
