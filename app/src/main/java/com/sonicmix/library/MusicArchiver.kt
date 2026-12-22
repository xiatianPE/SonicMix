package com.sonicmix.library

import android.content.ContentResolver
import android.content.Context
import android.media.MediaScannerConnection
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import java.util.Locale
import com.sonicmix.playback.DecoderCatalog

/**
 * Moves existing audio documents into one user-selected archive directory.
 * It deliberately uses the Storage Access Framework move operation: no second
 * copy of a large FLAC/WAV file is created.
 */
object MusicArchiver {
    data class Result(val moved: Int, val skipped: Int, val errors: List<String>, val destinationPath: String?)

    fun archive(
        context: Context,
        tracks: List<Track>,
        destinationTreeUri: Uri,
        excludeSystemRecordings: Boolean = true,
        categoryMode: String = CATEGORY_GENRE,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> }
    ): Result {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            "当前 Android 版本不支持安全的文件移动归档"
        }
        val resolver = context.contentResolver
        require(destinationTreeUri.authority == EXTERNAL_STORAGE_AUTHORITY) {
            "请选择手机内部存储或 SD 卡中的文件夹作为归档位置"
        }
        val targetRoot = DocumentsContract.buildDocumentUriUsingTree(
            destinationTreeUri,
            DocumentsContract.getTreeDocumentId(destinationTreeUri)
        )
        val targetVolume = volumeOfDocumentId(DocumentsContract.getDocumentId(targetRoot))
        // The folder selected in the system picker is the archive root itself.
        // Users can create or rename it in the picker; never create another
        // same-named wrapper directory inside it.
        val archiveRoot = targetRoot
        val unrecognizedDirectory = findOrCreateDirectory(resolver, archiveRoot, "未识别")
        val archiveRootPath = documentIdToPath(DocumentsContract.getDocumentId(archiveRoot))
        val existingNamesByDirectory = mutableMapOf<String, MutableSet<String>>()

        var moved = 0
        var skipped = 0
        val errors = mutableListOf<String>()
        val rescanPaths = mutableListOf<String>()

        tracks.forEachIndexed { index, track ->
            try {
                val classification = classifyTrack(context, track)
                if (classification == TrackClassification.SYSTEM_RECORDING && excludeSystemRecordings) {
                    skipped++
                    errors += "${track.title}：识别为系统录音，已排除归档"
                    return@forEachIndexed
                }
                val source = sourceDocument(track.filePath) ?: run {
                    skipped++
                    errors += "${track.title}：无法识别原文件位置"
                    return@forEachIndexed
                }
                if (source.volume != targetVolume) {
                    skipped++
                    errors += "${track.title}：来源与目标不在同一存储卷，无法无副本移动"
                    return@forEachIndexed
                }
                val targetDirectory = if (classification == TrackClassification.UNRECOGNIZED) {
                    unrecognizedDirectory
                } else {
                    categoryDirectory(context, resolver, archiveRoot, track, categoryMode)
                }
                val targetDirectoryId = DocumentsContract.getDocumentId(targetDirectory)
                val existingNames = existingNamesByDirectory.getOrPut(targetDirectoryId) {
                    childNames(resolver, targetDirectory).toMutableSet()
                }
                if (existingNames.any { it.equals(source.name, ignoreCase = true) }) {
                    skipped++
                    errors += "${track.title}：目标已有同名文件 ${source.name}"
                    return@forEachIndexed
                }
                val sourceUri = DocumentsContract.buildDocumentUri(
                    EXTERNAL_STORAGE_AUTHORITY, source.documentId
                )
                val sourceParentUri = DocumentsContract.buildDocumentUri(
                    EXTERNAL_STORAGE_AUTHORITY, source.parentDocumentId
                )
                val movedUri = runCatching {
                    DocumentsContract.moveDocument(resolver, sourceUri, sourceParentUri, targetDirectory)
                }.getOrNull()
                if (movedUri != null) {
                    existingNames += source.name
                    moved++
                    documentIdToPath(DocumentsContract.getDocumentId(movedUri))?.let(rescanPaths::add)
                } else {
                    skipped++
                    errors += "${track.title}：系统未能完成无副本移动，原文件已保留"
                }
            } catch (error: Exception) {
                skipped++
                errors += "${track.title}：${error.message ?: error.javaClass.simpleName}"
                Log.w(TAG, "Archive move failed for ${track.filePath}", error)
            } finally {
                onProgress(index + 1, tracks.size)
            }
        }

        if (rescanPaths.isNotEmpty()) {
            MediaScannerConnection.scanFile(context, rescanPaths.toTypedArray(), null, null)
        }
        return Result(moved, skipped, errors.take(30), archiveRootPath)
    }

    const val CATEGORY_GENRE = "genre"
    const val CATEGORY_ALBUM = "album"
    const val CATEGORY_LANGUAGE = "language"

    private fun categoryDirectory(
        context: Context,
        resolver: ContentResolver,
        archiveRoot: Uri,
        track: Track,
        mode: String
    ): Uri {
        // Keep the archive flat: the selected category itself is the only
        // directory below the archive root. Never create category/subcategory.
        val folderName = when (mode) {
            CATEGORY_ALBUM -> {
                val album = track.album.takeIf { it.isNotBlank() } ?: "未分类专辑"
                val artist = track.artist.takeIf { it.isNotBlank() && it != "<unknown>" }
                safeFolderName(if (artist == null) album else "$artist - $album")
            }
            CATEGORY_LANGUAGE -> languageFolder(context, track)
            else -> genreFolder(context, track)
        }
        return findOrCreateDirectory(resolver, archiveRoot, folderName)
    }

    private fun genreFolder(context: Context, track: Track): String {
        val retriever = MediaMetadataRetriever()
        val rawGenre = try {
            retriever.setDataSource(context, track.uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE).orEmpty()
        } catch (_: Exception) {
            ""
        } finally {
            runCatching { retriever.release() }
        }
        // Genre 标签经常包含多个逗号/斜线/下划线拼接的子标签。
        // 不直接拿原始标签建目录，统一映射到短而稳定的一级分类。
        val genre = rawGenre.lowercase(Locale.ROOT)
            .replace('_', ' ')
            .replace('-', ' ')
            .replace(Regex("\\s+"), " ")
        return when {
            genre.contains("acg") || genre.contains("anime") || genre.contains("game") ||
                genre.contains("动漫") || genre.contains("游戏") || genre.contains("二次元") -> "ACG"
            genre.contains("r&b") || genre.contains("rnb") || genre.contains("rhythm and blues") ||
                genre.contains("节奏布鲁斯") || genre.contains("灵魂乐") -> "R&B"
            genre.contains("hip hop") || genre.contains("hip-hop") || genre.contains("rap") ||
                genre.contains("嘻哈") || genre.contains("说唱") -> "嘻哈"
            genre.contains("classical") || genre.contains("古典") || genre.contains("交响") -> "古典"
            genre.contains("jazz") || genre.contains("爵士") -> "爵士"
            genre.contains("metal") || genre.contains("金属") -> "金属"
            genre.contains("rock") || genre.contains("摇滚") -> "摇滚"
            genre.contains("electronic") || genre.contains("edm") || genre.contains("dance") ||
                genre.contains("house") || genre.contains("techno") || genre.contains("trance") ||
                genre.contains("电子") || genre.contains("舞曲") -> "电子"
            genre.contains("folk") || genre.contains("民谣") -> "民谣"
            genre.contains("country") || genre.contains("乡村") -> "乡村"
            genre.contains("blues") || genre.contains("蓝调") -> "蓝调"
            genre.contains("reggae") || genre.contains("雷鬼") -> "雷鬼"
            genre.contains("soundtrack") || genre.contains("原声") || genre.contains("影视") -> "原声"
            genre.contains("pop") || genre.contains("流行") -> "流行"
            genre.isBlank() -> "未分类"
            else -> "其他"
        }
    }

    private fun languageFolder(context: Context, track: Track): String {
        // Prefer the language tag stored in the audio stream/container. Many
        // files do not provide one, so use conservative script/text hints next.
        val taggedLanguage = readAudioLanguageTag(context, track)
        languageFolderFromTag(taggedLanguage)?.let { return it }

        val text = listOf(track.title, track.artist, track.album).joinToString(" ")
        val letters = text.filter { Character.isLetter(it) }
        if (letters.isEmpty()) return "未知语言"

        val hasKana = letters.any { it in '\u3040'..'\u30FF' }
        val hasHangul = letters.any { it in '\uAC00'..'\uD7AF' || it in '\u1100'..'\u11FF' }
        val han = letters.count { it in '\u4E00'..'\u9FFF' }
        val latin = letters.count { it in 'A'..'Z' || it in 'a'..'z' || it in '\u00C0'..'\u024F' }
        val cyrillic = letters.count { it in '\u0400'..'\u052F' }
        val other = letters.length - han - latin - cyrillic -
            letters.count { it in '\u3040'..'\u30FF' || it in '\uAC00'..'\uD7AF' || it in '\u1100'..'\u11FF' }

        return when {
            hasKana -> "日文"
            hasHangul -> "韩文"
            han > 0 && han >= latin -> "中文"
            cyrillic > 0 || other > 0 -> "其他语言"
            latin > 0 -> detectCommonLatinLanguage(text) ?: "未知语言"
            else -> "未知语言"
        }
    }

    private fun readAudioLanguageTag(context: Context, track: Track): String? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, track.uri, null)
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if ((format.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    format.getString(MediaFormat.KEY_LANGUAGE)
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() && !it.equals("und", true) }
                        ?.let { return it }
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun languageFolderFromTag(rawTag: String?): String? {
        val tag = rawTag?.lowercase(Locale.ROOT)
            ?.substringBefore('-')?.substringBefore('_') ?: return null
        return when (tag) {
            "zh", "cmn", "yue" -> "中文"
            "en" -> "英文"
            "ja" -> "日文"
            "ko" -> "韩文"
            "fr" -> "法文"
            "de" -> "德文"
            "es" -> "西班牙文"
            "it", "pt", "ru", "ar", "hi", "th", "vi", "nl", "pl", "tr" -> "其他语言"
            else -> null
        }
    }

    private fun detectCommonLatinLanguage(text: String): String? {
        val normalized = text.lowercase(Locale.ROOT)
        val words = Regex("[a-zÀ-ÿ]+").findAll(normalized).map { it.value }.toSet()
        val frenchHints = setOf("le", "la", "les", "des", "une", "un", "et", "est", "amour", "avec", "pour")
        val germanHints = setOf("der", "die", "das", "und", "ist", "nicht", "ich", "ein", "eine", "mit")
        val spanishHints = setOf("el", "los", "las", "una", "uno", "y", "que", "para", "con", "amor")
        val englishHints = setOf("the", "you", "your", "and", "love", "with", "for", "this", "that", "my")
        return when {
            words.any { it in frenchHints } || normalized.any { it in "éèêëàâçîïôùûüÿœ" } -> "法文"
            words.any { it in germanHints } || normalized.any { it in "äöüß" } -> "德文"
            words.any { it in spanishHints } || normalized.any { it in "ñ¿¡" } -> "西班牙文"
            words.any { it in englishHints } -> "英文"
            else -> null
        }
    }

    private fun safeFolderName(value: String): String {
        val cleaned = value.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim('.', ' ')
        return cleaned.take(80).ifBlank { "未分类" }
    }

    private enum class TrackClassification {
        MUSIC,
        SYSTEM_RECORDING,
        UNRECOGNIZED
    }

    /**
     * Use the same platform MediaCodec selection as playback to verify that
     * at least one non-empty PCM buffer can actually be decoded. This is a
     * lightweight preflight, not a full-file integrity scan.
     */
    private fun classifyTrack(context: Context, track: Track): TrackClassification {
        if (isLikelySystemRecording(track.filePath)) {
            return TrackClassification.SYSTEM_RECORDING
        }
        return if (canDecodeFirstAudioBuffer(context, track)) {
            TrackClassification.MUSIC
        } else {
            TrackClassification.UNRECOGNIZED
        }
    }

    private fun canDecodeFirstAudioBuffer(context: Context, track: Track): Boolean {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(context.applicationContext, track.uri, null)
            var audioFormat: MediaFormat? = null
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                if ((format.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                    extractor.selectTrack(index)
                    audioFormat = format
                    break
                }
            }
            val format = audioFormat ?: return false
            codec = DecoderCatalog.createStartedDecoder(context, format)
            val info = MediaCodec.BufferInfo()
            var inputEos = false
            var outputEos = false
            val deadline = android.os.SystemClock.elapsedRealtime() + DECODE_PROBE_TIMEOUT_MS
            var decoded = false

            while (!decoded && !outputEos &&
                android.os.SystemClock.elapsedRealtime() < deadline
            ) {
                if (!inputEos) {
                    val inputIndex = codec.dequeueInputBuffer(PROBE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inputIndex) ?: return false
                        inputBuffer.clear()
                        val size = extractor.readSampleData(inputBuffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(
                                inputIndex, 0, size, extractor.sampleTime, extractor.sampleFlags
                            )
                            extractor.advance()
                        }
                    }
                }

                val outputIndex = codec.dequeueOutputBuffer(info, PROBE_TIMEOUT_US)
                if (outputIndex >= 0) {
                    try {
                        decoded = info.size > 0
                        outputEos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally {
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // A format change is expected; continue until PCM or EOS.
                }
            }
            decoded
        } catch (error: Exception) {
            Log.i(TAG, "Playback preflight failed for ${track.filePath}: ${error.message}")
            false
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private const val DECODE_PROBE_TIMEOUT_MS = 3_000L
    private const val PROBE_TIMEOUT_US = 10_000L

    /**
     * Conservative heuristic: exclude well-known recorder folders and clearly
     * labelled recording files from archive moves. Ordinary music elsewhere is
     * left untouched; this does not change library scanning or playback.
     */
    private fun isLikelySystemRecording(pathValue: String): Boolean {
        val path = pathValue.replace('\\', '/').lowercase(Locale.ROOT)
        val segments = path.split('/').filter(String::isNotBlank)
        val recordingDirectories = setOf(
            "recordings", "recording", "recorder", "callrecordings", "call recordings",
            "callrecord", "call_recorder", "call recorder", "voicerecorder", "voice recorder",
            "voice_recordings", "sound_recorder", "soundrecorder", "sound recorder", "com.android.soundrecorder", "录音", "录音文件", "录音机", "通话录音", "电话录音"
        )
        if (segments.any { it in recordingDirectories }) return true

        val fileName = segments.lastOrNull().orEmpty()
        val searchableName = fileName
        val recordingNamePatterns = listOf(
            "通话录音", "电话录音", "录音文件", "录音机", "录音", "call_record",
            "call-record", "callrecord", "voice_record", "voice-record", "recorder"
        )
        return recordingNamePatterns.any(searchableName::contains)
    }

    private data class SourceDocument(
        val volume: String,
        val documentId: String,
        val parentDocumentId: String,
        val name: String
    )

    private fun sourceDocument(pathValue: String): SourceDocument? {
        val path = pathValue.replace('\\', '/').trimEnd('/')
        val volume: String
        val relative: String
        when {
            path.startsWith("/storage/emulated/0/", true) -> {
                volume = "primary"
                relative = path.removePrefix("/storage/emulated/0/")
            }
            path.startsWith("/sdcard/", true) -> {
                volume = "primary"
                relative = path.removePrefix("/sdcard/")
            }
            path.startsWith("/storage/") -> {
                val rest = path.removePrefix("/storage/")
                val slash = rest.indexOf('/')
                if (slash <= 0) return null
                volume = rest.substring(0, slash)
                relative = rest.substring(slash + 1)
            }
            else -> return null
        }
        if (relative.isBlank() || relative.split('/').any { it == ".." }) return null
        val name = relative.substringAfterLast('/')
        val parent = relative.substringBeforeLast('/', "")
        if (name.isBlank()) return null
        return SourceDocument(
            volume = volume,
            documentId = "$volume:$relative",
            parentDocumentId = "$volume:$parent",
            name = name
        )
    }

    private fun findOrCreateDirectory(
        resolver: ContentResolver,
        parent: Uri,
        name: String
    ): Uri {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            parent, DocumentsContract.getDocumentId(parent)
        )
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE),
            null, null, null
        )?.use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                if (cursor.getString(nameColumn).equals(name, true) &&
                    cursor.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR
                ) {
                    return DocumentsContract.buildDocumentUriUsingTree(
                        parent, cursor.getString(idColumn)
                    )
                }
            }
        }
        return DocumentsContract.createDocument(
            resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name
        ) ?: throw IllegalStateException("无法创建目录：$name")
    }

    private fun childNames(resolver: ContentResolver, directory: Uri): Set<String> {
        val names = linkedSetOf<String>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            directory, DocumentsContract.getDocumentId(directory)
        )
        resolver.query(
            childrenUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            while (cursor.moveToNext()) names += cursor.getString(nameColumn)
        }
        return names
    }

    private fun volumeOfDocumentId(documentId: String): String =
        documentId.substringBefore(':', "primary")

    private fun documentIdToPath(documentId: String): String? {
        val separator = documentId.indexOf(':')
        if (separator <= 0) return null
        val volume = documentId.substring(0, separator)
        val relative = documentId.substring(separator + 1)
        val root = if (volume.equals("primary", true)) "/storage/emulated/0" else "/storage/$volume"
        return "$root/$relative"
    }

    private const val TAG = "SonicMixArchive"
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
}
