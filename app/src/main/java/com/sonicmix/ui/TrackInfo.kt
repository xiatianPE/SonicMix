package com.sonicmix.ui

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sonicmix.library.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private typealias InfoSection = Pair<String, List<Pair<String, String>>>

/** 从文件里读标签和音频参数；读不到的项目直接不显示。耗时操作，需在 IO 线程调用。 */
private fun readTrackInfo(context: Context, track: Track, bpm: Int?): List<InfoSection> {
    val tags = mutableMapOf<Int, String>()
    val retriever = MediaMetadataRetriever()
    runCatching {
        retriever.setDataSource(context, track.uri)
        val keys = mutableListOf(
            MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,
            MediaMetadataRetriever.METADATA_KEY_COMPOSER,
            MediaMetadataRetriever.METADATA_KEY_GENRE,
            MediaMetadataRetriever.METADATA_KEY_YEAR,
            MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER,
            MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER,
            MediaMetadataRetriever.METADATA_KEY_BITRATE,
        )
        if (Build.VERSION.SDK_INT >= 31) keys += MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE
        keys.forEach { key ->
            retriever.extractMetadata(key)?.takeIf { it.isNotBlank() }?.let { tags[key] = it }
        }
    }
    runCatching { retriever.release() }

    var mime: String? = null
    var sampleRate: Int? = null
    var channels: Int? = null
    val extractor = MediaExtractor()
    runCatching {
        extractor.setDataSource(context, track.uri, null)
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val type = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (!type.startsWith("audio/")) continue
            mime = type
            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            break
        }
    }
    runCatching { extractor.release() }

    fun rows(vararg items: Pair<String, String?>) =
        items.mapNotNull { (label, value) -> value?.takeIf { it.isNotBlank() }?.let { label to it } }

    fun db(value: Float?) = value?.let { String.format(Locale.US, "%+.2f dB", it) }
    fun peak(value: Float?) = value?.let { String.format(Locale.US, "%.6f", it) }

    val seconds = track.durationMs / 1000
    val bitrate = track.bitrate.takeIf { it > 0 }
        ?: tags[MediaMetadataRetriever.METADATA_KEY_BITRATE]?.toLongOrNull()
    val bits = if (Build.VERSION.SDK_INT >= 31) tags[MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE] else null

    return listOf(
        "基本信息" to rows(
            "标题" to track.title,
            "歌手" to track.artist,
            "专辑" to track.album,
            "专辑歌手" to tags[MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST],
            "作曲" to tags[MediaMetadataRetriever.METADATA_KEY_COMPOSER],
            "流派" to tags[MediaMetadataRetriever.METADATA_KEY_GENRE],
            "年份" to tags[MediaMetadataRetriever.METADATA_KEY_YEAR],
            "音轨号" to tags[MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER],
            "碟片号" to tags[MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER],
            "时长" to String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60),
            "BPM" to bpm?.takeIf { it > 0 }?.toString(),
        ),
        "音频参数" to rows(
            "文件格式" to track.filePath.substringAfterLast('.', "").takeIf { it.length in 2..5 }?.uppercase(),
            "编码类型" to mime,
            "采样率" to sampleRate?.let { String.format(Locale.US, "%.1f kHz", it / 1000f) },
            "位深" to bits?.let { "$it bit" },
            "声道" to channels?.let { if (it == 1) "单声道" else if (it == 2) "立体声" else "$it 声道" },
            "码率" to bitrate?.let { "${it / 1000} kbps" },
        ),
        "响度" to rows(
            "单曲增益" to db(track.replayGainTrackDb),
            "单曲峰值" to peak(track.replayGainTrackPeak),
            "专辑增益" to db(track.replayGainAlbumDb),
            "专辑峰值" to peak(track.replayGainAlbumPeak),
            "Sound Check" to db(track.soundCheckGainDb),
        ),
        "文件" to rows(
            "大小" to track.fileSizeBytes.takeIf { it > 0 }
                ?.let { String.format(Locale.US, "%.2f MB", it / 1048576.0) },
            "修改时间" to track.modifiedTimeSec.takeIf { it > 0 }
                ?.let { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(it * 1000)) },
            "路径" to track.filePath,
        ),
    ).filter { it.second.isNotEmpty() }
}

@Composable
internal fun TrackInfoList(track: Track, bpm: Int?) {
    val context = LocalContext.current.applicationContext
    val sections by produceState<List<InfoSection>?>(null, track.id) {
        value = withContext(Dispatchers.IO) { readTrackInfo(context, track, bpm) }
    }
    val dim = Color(0xFF9A9CA0)
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
        val loaded = sections
        if (loaded == null) Text("读取中…", color = dim, fontSize = 13.sp)
        loaded?.forEach { (title, rows) ->
            Text(title, color = dim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
            rows.forEach { (label, value) ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(label, color = dim, fontSize = 13.sp, modifier = Modifier.width(84.dp))
                    Text(value, color = Color(0xFFF2F2F2), fontSize = 13.sp, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
