package com.sonicmix.library

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.math.min

data class ReplayGainTags(
    val trackGainDb: Float?,
    val albumGainDb: Float?,
)

/**
 * Reads embedded ReplayGain tags without decoding audio.
 *
 * Supported containers in this first version:
 * - MP3: ID3v2 TXXX frames
 * - FLAC: Vorbis Comment metadata block
 */
object ReplayGainReader {
    private const val MAX_TAG_BYTES = 4 * 1024 * 1024

    fun read(context: Context, uri: Uri): ReplayGainTags? {
        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                var total = 0
                while (total < MAX_TAG_BYTES) {
                    val count = input.read(buffer, 0, min(buffer.size, MAX_TAG_BYTES - total))
                    if (count <= 0) break
                    output.write(buffer, 0, count)
                    total += count
                }
                output.toByteArray()
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        val values = when {
            bytes.size >= 4 && bytes[0] == 'f'.code.toByte() &&
                bytes[1] == 'L'.code.toByte() && bytes[2] == 'a'.code.toByte() &&
                bytes[3] == 'C'.code.toByte() -> readFlacComments(bytes)
            bytes.size >= 3 && bytes[0] == 'I'.code.toByte() &&
                bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte() ->
                readId3Comments(bytes)
            else -> emptyMap()
        }

        return ReplayGainTags(
            trackGainDb = values["REPLAYGAIN_TRACK_GAIN"]?.toGainDb(),
            albumGainDb = values["REPLAYGAIN_ALBUM_GAIN"]?.toGainDb(),
        )
    }

    private fun readFlacComments(data: ByteArray): Map<String, String> {
        val result = HashMap<String, String>()
        var offset = 4
        while (offset + 4 <= data.size) {
            val header = data[offset].toInt() and 0xff
            val type = header and 0x7f
            val last = (header and 0x80) != 0
            val length = ((data[offset + 1].toInt() and 0xff) shl 16) or
                ((data[offset + 2].toInt() and 0xff) shl 8) or
                (data[offset + 3].toInt() and 0xff)
            offset += 4
            if (length < 0 || offset + length > data.size) break
            if (type == 4) {
                parseVorbisComment(data, offset, length, result)
                break
            }
            offset += length
            if (last) break
        }
        return result
    }

    private fun parseVorbisComment(
        data: ByteArray,
        start: Int,
        length: Int,
        output: MutableMap<String, String>,
    ) {
        val end = start + length
        var offset = start
        if (offset + 4 > end) return
        val vendorLength = littleEndianInt(data, offset)
        offset += 4
        if (vendorLength < 0 || offset + vendorLength + 4 > end) return
        offset += vendorLength
        val count = littleEndianInt(data, offset)
        offset += 4
        if (count < 0 || count > 100_000) return
        repeat(count) {
            if (offset + 4 > end) return
            val itemLength = littleEndianInt(data, offset)
            offset += 4
            if (itemLength <= 0 || offset + itemLength > end) return
            val item = String(data, offset, itemLength, StandardCharsets.UTF_8)
            offset += itemLength
            val split = item.indexOf('=')
            if (split > 0) {
                val key = item.substring(0, split).trim().uppercase()
                if (key == "REPLAYGAIN_TRACK_GAIN" || key == "REPLAYGAIN_ALBUM_GAIN") {
                    output[key] = item.substring(split + 1).trim()
                }
            }
        }
    }

    private fun readId3Comments(data: ByteArray): Map<String, String> {
        val result = HashMap<String, String>()
        if (data.size < 10) return result
        val majorVersion = data[3].toInt() and 0xff
        if (majorVersion !in 3..4) return result
        val tagSize = synchsafeInt(data, 6)
        val tagEnd = min(data.size, 10 + tagSize)
        var offset = 10
        while (offset + 10 <= tagEnd) {
            val frameId = String(data, offset, 4, StandardCharsets.ISO_8859_1)
            if (frameId.all { it == '\u0000' }) break
            val frameSize = if (majorVersion == 4) synchsafeInt(data, offset + 4)
                else bigEndianInt(data, offset + 4)
            offset += 10
            if (frameSize <= 0 || offset + frameSize > tagEnd) break
            if (frameId == "TXXX") parseTxxx(data, offset, frameSize, result)
            offset += frameSize
        }
        return result
    }

    private fun parseTxxx(
        data: ByteArray,
        offset: Int,
        length: Int,
        output: MutableMap<String, String>,
    ) {
        if (length < 3) return
        val encoding = data[offset].toInt() and 0xff
        val charset = when (encoding) {
            1 -> Charsets.UTF_16
            2 -> Charset.forName("UTF-16BE")
            3 -> StandardCharsets.UTF_8
            else -> StandardCharsets.ISO_8859_1
        }
        val terminatorWidth = if (encoding == 1 || encoding == 2) 2 else 1
        var split = offset + 1
        val end = offset + length
        while (split < end) {
            if (data[split] == 0.toByte() &&
                (terminatorWidth == 1 || (split + 1 < end && data[split + 1] == 0.toByte()))) break
            split += terminatorWidth
        }
        if (split >= end) return
        val description = String(data, offset + 1, split - (offset + 1), charset)
            .trim('\u0000', ' ', '\uFEFF').uppercase()
        val valueStart = split + terminatorWidth
        if (valueStart >= end) return
        val value = String(data, valueStart, end - valueStart, charset)
            .trim('\u0000', ' ', '\uFEFF')
        if (description == "REPLAYGAIN_TRACK_GAIN" || description == "REPLAYGAIN_ALBUM_GAIN") {
            output[description] = value
        }
    }

    private fun String.toGainDb(): Float? {
        val match = Regex("[-+]?\\d+(?:\\.\\d+)?").find(this) ?: return null
        return match.value.toFloatOrNull()?.takeIf { it.isFinite() }
    }

    private fun synchsafeInt(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return -1
        return ((data[offset].toInt() and 0x7f) shl 21) or
            ((data[offset + 1].toInt() and 0x7f) shl 14) or
            ((data[offset + 2].toInt() and 0x7f) shl 7) or
            (data[offset + 3].toInt() and 0x7f)
    }

    private fun bigEndianInt(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return -1
        return ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).int
    }

    private fun littleEndianInt(data: ByteArray, offset: Int): Int {
        if (offset + 4 > data.size) return -1
        return ByteBuffer.wrap(data, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }
}
