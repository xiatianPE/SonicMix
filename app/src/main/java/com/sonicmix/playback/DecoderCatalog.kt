package com.sonicmix.playback

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Log

/** Selects Android platform MediaCodec implementations for the two playback decks. */
object DecoderCatalog {
    const val PREF_KEY = "decoder_mode"

    enum class Mode(val title: String, val description: String) {
        SYSTEM_AUTO("系统自动选择", "由 Android 根据格式和设备能力选择解码器"),
        HARDWARE_PREFERRED("优先硬件解码", "优先使用厂商硬件解码器；不可用时回退系统选择"),
        SOFTWARE_ONLY("软件解码", "仅使用 CPU 软件解码器；设备不支持时会提示错误")
    }

    data class DecoderInfo(
        val name: String,
        val mimeTypes: List<String>,
        val hardwareAccelerated: Boolean,
        val softwareOnly: Boolean,
        val vendor: Boolean
    )

    fun readMode(context: Context): Mode {
        val value = context.applicationContext
            .getSharedPreferences("sonicmix_audio_preferences", Context.MODE_PRIVATE)
            .getString(PREF_KEY, Mode.SYSTEM_AUTO.name)
        return runCatching { Mode.valueOf(value ?: Mode.SYSTEM_AUTO.name) }
            .getOrDefault(Mode.SYSTEM_AUTO)
    }

    fun listAudioDecoders(): List<DecoderInfo> = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .asSequence()
            .filterNot { it.isEncoder }
            .mapNotNull { info ->
                val types = info.supportedTypes
                    .filter { it.startsWith("audio/", ignoreCase = true) }
                    .distinct()
                    .sorted()
                if (types.isEmpty()) null else DecoderInfo(
                    info.name, types, info.isHardwareAccelerated, info.isSoftwareOnly, info.isVendor
                )
            }
            .sortedWith(compareByDescending<DecoderInfo> { it.hardwareAccelerated }
                .thenByDescending { it.vendor }
                .thenBy { it.name })
            .toList()
    }.getOrElse {
        Log.e("SonicMixDecoder", "Unable to enumerate platform audio decoders", it)
        emptyList()
    }

    fun createStartedDecoder(context: Context, format: MediaFormat): MediaCodec {
        val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME)) { "Audio format has no MIME type" }
        val mode = readMode(context)

        fun configureAndStart(codec: MediaCodec): MediaCodec {
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                return codec
            } catch (t: Throwable) {
                runCatching { codec.release() }
                throw t
            }
        }

        if (mode == Mode.SYSTEM_AUTO) return configureAndStart(MediaCodec.createDecoderByType(mime))

        val matching = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .asSequence()
            .filterNot { it.isEncoder }
            .filter { info -> info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
            .toList()

        fun supportsFormat(info: MediaCodecInfo): Boolean =
            runCatching { info.getCapabilitiesForType(mime).isFormatSupported(format) }.getOrDefault(false)

        val exactMatches = matching.filter(::supportsFormat)
        val candidates = if (exactMatches.isNotEmpty()) exactMatches else matching

        return when (mode) {
            Mode.SYSTEM_AUTO -> configureAndStart(MediaCodec.createDecoderByType(mime))
            Mode.HARDWARE_PREFERRED -> {
                val hardware = candidates.firstOrNull { it.isHardwareAccelerated }
                if (hardware == null) {
                    Log.w("SonicMixDecoder", "No matching hardware decoder for $mime; using Android automatic selection")
                    configureAndStart(MediaCodec.createDecoderByType(mime))
                } else {
                    try {
                        configureAndStart(MediaCodec.createByCodecName(hardware.name))
                    } catch (t: Throwable) {
                        Log.w("SonicMixDecoder", "Hardware decoder ${hardware.name} failed; falling back to Android automatic selection", t)
                        configureAndStart(MediaCodec.createDecoderByType(mime))
                    }
                }
            }
            Mode.SOFTWARE_ONLY -> {
                val software = candidates.firstOrNull { it.isSoftwareOnly }
                    ?: throw IllegalStateException("当前设备没有支持 $mime 的软件解码器")
                configureAndStart(MediaCodec.createByCodecName(software.name))
            }
        }
    }

}
