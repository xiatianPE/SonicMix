package com.sonicmix.library

import android.content.Context
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import android.net.Uri
import java.util.Locale

/** Reads genre metadata without decoding PCM. */
internal object GenreMetadataReader {
    fun readMediaStoreGenres(context: Context): Map<Long, List<String>> {
        val result = LinkedHashMap<Long, MutableSet<String>>()
        val resolver = context.contentResolver
        runCatching {
            resolver.query(
                MediaStore.Audio.Genres.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Genres._ID, MediaStore.Audio.Genres.NAME),
                null, null, null
            )?.use { genres ->
                val idCol = genres.getColumnIndexOrThrow(MediaStore.Audio.Genres._ID)
                val nameCol = genres.getColumnIndexOrThrow(MediaStore.Audio.Genres.NAME)
                while (genres.moveToNext()) {
                    val genreId = genres.getLong(idCol)
                    val names = normalize(genres.getString(nameCol).orEmpty())
                    if (names.isEmpty()) continue
                    val membersUri = MediaStore.Audio.Genres.Members.getContentUri("external", genreId)
                    resolver.query(
                        membersUri,
                        arrayOf(MediaStore.Audio.Genres.Members.AUDIO_ID),
                        null, null, null
                    )?.use { members ->
                        val audioIdCol = members.getColumnIndexOrThrow(MediaStore.Audio.Genres.Members.AUDIO_ID)
                        while (members.moveToNext()) {
                            val audioId = members.getLong(audioIdCol)
                            result.getOrPut(audioId) { linkedSetOf() }.addAll(names)
                        }
                    }
                }
            }
        }
        return result.mapValues { it.value.toList() }
    }

    fun readEmbeddedGenres(context: Context, uri: Uri): List<String> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            normalize(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE).orEmpty())
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun normalize(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split(Regex("[;,/|、，]+"))
            .mapNotNull { token ->
                val value = token.trim().trim('\u0000', ' ', '\t', '\r', '\n')
                if (value.isBlank()) return@mapNotNull null
                val canonical = ALIASES[value.lowercase(Locale.ROOT)] ?: value
                canonical.takeIf { it.isNotBlank() }
            }
            .distinctBy { it.lowercase(Locale.ROOT) }
    }

    private val ALIASES = mapOf(
        "alternative" to "Alternative Rock", "alt rock" to "Alternative Rock",
        "alt-rock" to "Alternative Rock", "r&b" to "R&B",
        "rhythm and blues" to "R&B", "hip hop" to "Hip-Hop",
        "rap" to "Hip-Hop", "edm" to "Electronic",
        "electronica" to "Electronic", "dnb" to "Drum & Bass",
        "drum and bass" to "Drum & Bass", "ost" to "Soundtrack",
        "score" to "Soundtrack", "original soundtrack" to "Soundtrack",
        "new age" to "Ambient", "古典" to "Classical", "流行" to "Pop",
        "摇滚" to "Rock", "电子" to "Electronic", "嘻哈" to "Hip-Hop",
        "爵士" to "Jazz", "民谣" to "Folk", "乡村" to "Country",
        "原声" to "Soundtrack"
    )
}
