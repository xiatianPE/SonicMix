package com.sonicmix.playback

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.util.Log

/** Decoder choices exposed by Android's MediaCodec registry. */
object DecoderCatalog {
    const val MODE_SYSTEM = "system"
    const val MODE_SOFTWARE = "software"
    const val MODE_HARDWARE = "hardware"

    data class Entry(
        val name: String,
        val mimeTypes: List<String>,
        val isHardwareAccelerated: Boolean,
        val isSoftwareOnly: Boolean,
        val isVendor: Boolean,
    )

    fun entries(): List<Entry> = runCatching {
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .asSequence()
            .filterNot { it.isEncoder }
            .mapNotNull { info ->
                val audioTypes = info.supportedTypes
                    .filter { it.startsWith("audio/", ignoreCase = true) }
                    .distinct()
                    .sorted()
                if (audioTypes.isEmpty()) null else Entry(
                    name = info.name,
                    mimeTypes = audioTypes,
                    isHardwareAccelerated = info.isHardwareAccelerated,
                    isSoftwareOnly = info.isSoftwareOnly,
                    isVendor = info.isVendor,
                )
            }
            .sortedWith(compareBy<Entry> { it.mimeTypes.firstOrNull().orEmpty() }.thenBy { it.name })
            .toList()
    }.getOrElse {
        Log.w("SonicMixDecoder", "Unable to enumerate MediaCodec decoders", it)
        emptyList()
    }

    fun createDecoder(mime: String, mode: String): MediaCodec {
        if (mode == MODE_SYSTEM) return MediaCodec.createDecoderByType(mime)

        val candidates = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
            .filter { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    when (mode) {
                        MODE_SOFTWARE -> info.isSoftwareOnly
                        MODE_HARDWARE -> info.isHardwareAccelerated
                        else -> false
                    }
            }
            .sortedWith(compareBy<MediaCodecInfo> { it.isVendor.not() }.thenBy { it.name })

        val selected = candidates.firstOrNull()
        if (selected != null) {
            Log.i("SonicMixDecoder", "Selected ${selected.name} for $mime (mode=$mode)")
            runCatching { MediaCodec.createByCodecName(selected.name) }
                .onFailure { Log.w("SonicMixDecoder", "Unable to create ${selected.name}; falling back", it) }
                .getOrNull()?.let { return it }
        }

        Log.w("SonicMixDecoder", "No $mode decoder for $mime; falling back to Android system selection")
        return MediaCodec.createDecoderByType(mime)
    }
}
