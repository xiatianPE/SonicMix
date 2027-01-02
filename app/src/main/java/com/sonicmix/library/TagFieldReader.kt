package com.sonicmix.library

import android.content.Context
import android.net.Uri
import com.sonicmix.library.EmbeddedTagReader.beInt
import com.sonicmix.library.EmbeddedTagReader.beLong
import com.sonicmix.library.EmbeddedTagReader.decode
import com.sonicmix.library.EmbeddedTagReader.leInt
import com.sonicmix.library.EmbeddedTagReader.readAt
import com.sonicmix.library.EmbeddedTagReader.synchsafe
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.nio.channels.FileChannel

/** 直接从文件里读歌名 / 歌手 / 专辑 / 曲目号，补系统媒体库读不出来的部分。不读封面。 */
internal object TagFieldReader {
    data class Fields(val title: String?, val artist: String?, val album: String?, val track: Int?)

    private const val MAX_TEXT = 64 * 1024

    /** 各种标签里的键名统一成 TITLE / ARTIST / ALBUM / ALBUMARTIST / TRACK。 */
    private val KEYS = mapOf(
        "TIT2" to "TITLE", "TT2" to "TITLE", "\u00A9NAM" to "TITLE", "TITLE" to "TITLE",
        "TPE1" to "ARTIST", "TP1" to "ARTIST", "\u00A9ART" to "ARTIST", "ARTIST" to "ARTIST",
        "ARTISTS" to "ARTIST", "AUTHOR" to "ARTIST",
        "TALB" to "ALBUM", "TAL" to "ALBUM", "\u00A9ALB" to "ALBUM", "ALBUM" to "ALBUM",
        "WM/ALBUMTITLE" to "ALBUM",
        "TPE2" to "ALBUMARTIST", "TP2" to "ALBUMARTIST", "AART" to "ALBUMARTIST",
        "ALBUMARTIST" to "ALBUMARTIST", "ALBUM ARTIST" to "ALBUMARTIST", "WM/ALBUMARTIST" to "ALBUMARTIST",
        "TRCK" to "TRACK", "TRK" to "TRACK", "TRKN" to "TRACK", "TRACKNUMBER" to "TRACK",
        "TRACK" to "TRACK", "WM/TRACKNUMBER" to "TRACK",
    )

    private class Bag {
        val values = HashMap<String, LinkedHashSet<String>>()
        fun put(rawKey: String, value: String) {
            val key = KEYS[rawKey.uppercase()] ?: return
            // 多位歌手：重复字段或 \0 分隔
            value.split('\u0000').map { it.trim().trim('\uFEFF') }.filter { it.isNotEmpty() }
                .forEach { values.getOrPut(key) { LinkedHashSet() }.add(it) }
        }
        operator fun get(key: String) = values[key]?.joinToString(" / ")
    }

    fun read(context: Context, uri: Uri): Fields? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { fd ->
            FileInputStream(fd.fileDescriptor).use { stream ->
                val ch = stream.channel
                val bag = Bag()
                runCatching { readHead(ch, bag) }
                if (bag["ARTIST"] == null) runCatching { readApe(ch, bag) }
                if (bag["ARTIST"] == null) runCatching { readId3v1(ch, bag) }
                Fields(bag["TITLE"], bag["ARTIST"] ?: bag["ALBUMARTIST"], bag["ALBUM"],
                    bag["TRACK"]?.substringBefore('/')?.trim()?.toIntOrNull())
            }
        }
    }.getOrNull()

    private fun ascii(b: ByteArray, from: Int, len: Int) = String(b, from, len, Charsets.ISO_8859_1)

    private fun readHead(ch: FileChannel, bag: Bag) {
        var start = 0L
        val id3 = readAt(ch, 0, 10) ?: return
        if (ascii(id3, 0, 3) == "ID3") {
            readId3(ch, 0, bag)
            start = 10L + synchsafe(id3, 6) + if (id3[5].toInt() and 0x10 != 0) 10 else 0
        }
        val h = readAt(ch, start, 12) ?: return
        val magic = ascii(h, 0, 4)
        when {
            magic == "fLaC" -> readFlac(ch, start + 4, bag)
            magic == "OggS" -> readOgg(ch, start, bag)
            ascii(h, 4, 4) == "ftyp" -> walkMp4(ch, start, ch.size(), bag, 0)
            magic == "RIFF" || magic == "FORM" -> readChunks(ch, start, magic == "RIFF", bag)
            magic == "DSD " -> readAt(ch, start + 20, 8)?.let {
                val at = (leInt(it, 0).toLong() and 0xFFFFFFFFL) or (leInt(it, 4).toLong() shl 32)
                if (at > 0) readId3(ch, at, bag)
            }
            h[0] == 0x30.toByte() && h[1] == 0x26.toByte() && h[2] == 0xB2.toByte() -> readAsf(ch, bag)
        }
    }

    private fun readId3(ch: FileChannel, base: Long, bag: Bag) {
        val head = readAt(ch, base, 10) ?: return
        if (ascii(head, 0, 3) != "ID3") return
        val version = head[3].toInt()
        if (version !in 2..4) return
        val end = base + 10 + synchsafe(head, 6)
        var pos = base + 10
        if (version >= 3 && head[5].toInt() and 0x40 != 0) {
            val ext = readAt(ch, pos, 4) ?: return
            pos += if (version == 4) synchsafe(ext, 0) else beInt(ext, 0) + 4
        }
        val headerLen = if (version == 2) 6 else 10
        while (pos + headerLen <= end) {
            val f = readAt(ch, pos, headerLen) ?: return
            if (f[0].toInt() == 0) return
            val id = ascii(f, 0, if (version == 2) 3 else 4)
            val size = when (version) {
                2 -> beInt(byteArrayOf(0, f[3], f[4], f[5]), 0)
                3 -> beInt(f, 4)
                else -> synchsafe(f, 4)
            }
            if (size < 0 || pos + headerLen + size > end) return
            if (id in KEYS && size in 2..MAX_TEXT) {
                readAt(ch, pos + headerLen, size)?.let {
                    bag.put(id, decode(it, 1, it.size, it[0].toInt() and 0xFF))
                }
            }
            pos += headerLen + size
        }
    }

    private fun comments(data: ByteArray, bag: Bag) {
        var p = 4 + leInt(data, 0)
        var left = leInt(data, p); p += 4
        while (left-- > 0 && p + 4 <= data.size) {
            val len = leInt(data, p); p += 4
            if (len < 0 || len > data.size - p) return
            if (len <= MAX_TEXT) {
                val entry = String(data, p, len, Charsets.UTF_8)
                bag.put(entry.substringBefore('='), entry.substringAfter('=', ""))
            }
            p += len
        }
    }

    private fun readFlac(ch: FileChannel, start: Long, bag: Bag) {
        var pos = start
        repeat(64) {
            val h = readAt(ch, pos, 4) ?: return
            val len = beInt(byteArrayOf(0, h[1], h[2], h[3]), 0)
            if (h[0].toInt() and 0x7F == 4) { readAt(ch, pos + 4, len)?.let { comments(it, bag) }; return }
            if (h[0].toInt() and 0x80 != 0) return
            pos += 4L + len
        }
    }

    private fun readOgg(ch: FileChannel, start: Long, bag: Bag) {
        val packet = ByteArrayOutputStream()
        var serial: Int? = null
        var pos = start
        repeat(2048) {
            val h = readAt(ch, pos, 27) ?: return
            if (ascii(h, 0, 4) != "OggS") return
            val lacing = readAt(ch, pos + 27, h[26].toInt() and 0xFF) ?: return
            var body = pos + 27 + lacing.size
            for (l in lacing) {
                val n = l.toInt() and 0xFF
                if (serial == null) serial = leInt(h, 14)
                if (serial == leInt(h, 14)) {
                    packet.write(readAt(ch, body, n) ?: return)
                    if (packet.size() > 8 * 1024 * 1024) return
                    if (n < 255) {
                        val d = packet.toByteArray()
                        packet.reset()
                        val head = ascii(d, 0, minOf(8, d.size))
                        val skip = if (head == "OpusTags") 8 else if (head.startsWith("\u0003vorbis")) 7 else 0
                        if (skip > 0) { comments(d.copyOfRange(skip, d.size), bag); return }
                    }
                }
                body += n
            }
            pos = body
        }
    }

    private fun walkMp4(ch: FileChannel, start: Long, end: Long, bag: Bag, depth: Int) {
        var pos = start
        while (depth <= 6 && pos + 8 <= end) {
            val h = readAt(ch, pos, 8) ?: return
            var size = beInt(h, 0).toLong() and 0xFFFFFFFFL
            var header = 8L
            if (size == 1L) { size = beLong(readAt(ch, pos + 8, 8) ?: return); header = 16 }
            else if (size == 0L) size = end - pos
            if (size < header) return
            val type = ascii(h, 4, 4)
            val from = pos + header
            val to = minOf(pos + size, end)
            if (type == "moov" || type == "udta" || type == "ilst") walkMp4(ch, from, to, bag, depth + 1)
            else if (type == "meta") walkMp4(ch, from + 4, to, bag, depth + 1)
            else if (type.uppercase() in KEYS && to - from in 17..MAX_TEXT.toLong()) {
                // 里面是一个 data 盒：8 字节盒头 + 4 类型 + 4 区域
                val d = readAt(ch, from, (to - from).toInt())
                if (d != null && ascii(d, 4, 4) == "data") {
                    if (type == "trkn") { if (d.size >= 20) bag.put(type, (d[19].toInt() and 0xFF).toString()) }
                    else bag.put(type, String(d, 16, d.size - 16, Charsets.UTF_8))
                }
            }
            pos += size
        }
    }

    private fun readChunks(ch: FileChannel, start: Long, little: Boolean, bag: Bag) {
        var pos = start + 12
        repeat(256) {
            val h = readAt(ch, pos, 8) ?: return
            val size = (if (little) leInt(h, 4) else beInt(h, 4)).toLong() and 0xFFFFFFFFL
            if (ascii(h, 0, 4).equals("id3 ", true)) readId3(ch, pos + 8, bag)
            pos += 8 + size + (size and 1)
        }
    }

    private fun readApe(ch: FileChannel, bag: Bag) {
        for (tail in longArrayOf(0L, 128L)) {
            val at = ch.size() - tail - 32
            val f = readAt(ch, at, 32) ?: continue
            if (ascii(f, 0, 8) != "APETAGEX") continue
            val size = leInt(f, 12) - 32
            val data = readAt(ch, at - size, size) ?: return
            var p = 0
            while (p + 8 < data.size) {
                val len = leInt(data, p)
                var end = p + 8
                while (end < data.size && data[end].toInt() != 0) end++
                if (len < 0 || len > data.size - end - 1) return
                if (len <= MAX_TEXT) bag.put(ascii(data, p + 8, end - p - 8), String(data, end + 1, len, Charsets.UTF_8))
                p = end + 1 + len
            }
            return
        }
    }

    private fun readId3v1(ch: FileChannel, bag: Bag) {
        val d = readAt(ch, ch.size() - 128, 128) ?: return
        if (ascii(d, 0, 3) != "TAG") return
        fun text(from: Int) = decode(d, from, from + 30, 0).substringBefore('\u0000')
        bag.put("TITLE", text(3)); bag.put("ARTIST", text(33)); bag.put("ALBUM", text(63))
    }

    /** WMA：内容描述对象（歌名、歌手）和扩展内容描述对象（专辑等）。 */
    private fun readAsf(ch: FileChannel, bag: Bag) {
        var pos = 30L
        repeat(64) {
            val h = readAt(ch, pos, 24) ?: return
            val size = leInt(h, 16).toLong() and 0xFFFFFFFFL
            if (size < 24) return
            val id = leInt(h, 0)
            if (id == 0x75B22633 || id == 0xD2D0A440.toInt()) {
                val d = readAt(ch, pos + 24, (size - 24).toInt()) ?: return@repeat
                fun short(o: Int) = (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
                fun text(o: Int, n: Int) = String(d, o, n, Charsets.UTF_16LE).trimEnd('\u0000')
                if (id == 0x75B22633) {
                    val title = short(0)
                    bag.put("TITLE", text(10, title))
                    bag.put("AUTHOR", text(10 + title, short(2)))
                } else {
                    var p = 2
                    repeat(short(0)) {
                        val nameLen = short(p)
                        val name = text(p + 2, nameLen)
                        p += 2 + nameLen
                        val type = short(p)
                        val valueLen = short(p + 2)
                        if (type == 0) bag.put(name, text(p + 4, valueLen))
                        p += 4 + valueLen
                    }
                }
            }
            pos += size
        }
    }
}
