package com.sonicmix.library

import android.content.ContentResolver
import android.content.Context
import org.json.JSONArray
import android.media.MediaScannerConnection
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import java.io.File
import android.provider.DocumentsContract
import android.util.Log
import java.util.Locale
import com.sonicmix.playback.DecoderCatalog

/**
 * Moves existing audio documents into one user-selected archive directory.
 * With "All files access" (Android 11+) it renames files within one volume,
 * otherwise it falls back to the Storage Access Framework move (which only
 * works for sources the app holds a grant for). Neither creates a second copy.
 */
object MusicArchiver {
    data class Result(val moved: Int, val skipped: Int, val errors: List<String>, val destinationPath: String?,
        val alreadyInPlace: Int = 0, val renamed: Int = 0,
        /** Dry run only: "title → folder" for every song that would move. */
        val planned: List<String> = emptyList())

    fun archive(
        context: Context,
        tracks: List<Track>,
        destinationTreeUri: Uri,
        excludeSystemRecordings: Boolean = true,
        categoryMode: String = CATEGORY_GENRE,
        onProgress: (completed: Int, total: Int) -> Unit = { _, _ -> },
        dryRun: Boolean = false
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
        // Created on first use, and never when subfolders are turned off.
        val unrecognizedDirectory by lazy { findOrCreateDirectory(resolver, archiveRoot, "未识别") }
        val archiveRootPath = documentIdToPath(DocumentsContract.getDocumentId(archiveRoot))
        val existingNamesByDirectory = mutableMapOf<String, MutableSet<String>>()

        val directAccess = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            Environment.isExternalStorageManager()
        var moved = 0
        var skipped = 0
        var alreadyInPlace = 0
        var renamed = 0
        val errors = mutableListOf<String>()
        val rescanPaths = mutableListOf<String>()

        val rootId = DocumentsContract.getDocumentId(archiveRoot)
        val planned = mutableListOf<String>()
        // The journal of the previous run is replaced only once this run moves something.
        var journalStarted = false
        val record: (File, File) -> Unit = { from, to ->
            if (!journalStarted) journalFile(context).delete()
            journalStarted = true
            val line = JSONArray(listOf(from.path, to.path, archiveRootPath.orEmpty())).toString()
            journalFile(context).appendText(line + "\n")
        }

        tracks.forEachIndexed { index, track ->
            try {
                // The decode probe is by far the slowest step, so the preview skips it.
                val classification = if (!dryRun) classifyTrack(context, track)
                    else if (isLikelySystemRecording(track.filePath)) TrackClassification.SYSTEM_RECORDING
                    else TrackClassification.MUSIC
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
                val folderName = when {
                    categoryMode == CATEGORY_NONE -> null
                    classification == TrackClassification.UNRECOGNIZED -> "未识别"
                    else -> categoryFolderName(context, track, categoryMode)
                }
                // A dry run only computes the folder; nothing is created.
                val targetDirectory = if (dryRun) null else when {
                    folderName == null -> archiveRoot
                    classification == TrackClassification.UNRECOGNIZED -> unrecognizedDirectory
                    else -> findOrCreateDirectory(resolver, archiveRoot, folderName)
                }
                val targetDirectoryId = targetDirectory?.let { DocumentsContract.getDocumentId(it) }
                    ?: folderName?.let { childId(rootId, it) } ?: rootId
                // Re-running the archive must not treat archived songs as name clashes.
                // A song with lyrics belongs in its own folder: <target>/<song name>/.
                val hasLyrics = directAccess && sidecarsOf(File(track.filePath)).isNotEmpty()
                val expectedParentId = if (!hasLyrics) targetDirectoryId else {
                    childId(targetDirectoryId, File(source.name).nameWithoutExtension)
                }
                if (source.parentDocumentId.equals(expectedParentId, ignoreCase = true)) {
                    alreadyInPlace++
                    return@forEachIndexed
                }
                if (dryRun || targetDirectory == null) {
                    val shown = documentIdToPath(expectedParentId).orEmpty()
                        .removePrefix(archiveRootPath.orEmpty()).trim('/')
                    planned += "${track.title} → ${shown.ifBlank { "归档文件夹" }}"
                    return@forEachIndexed
                }
                if (directAccess) {
                    val targetPath = documentIdToPath(targetDirectoryId)
                        ?: throw IllegalStateException("无法解析目标目录")
                    val sourceFile = File(track.filePath)
                    val result = moveWithSidecars(sourceFile, File(targetPath), record)
                    if (result == null) {
                        skipped++
                        errors += "${track.title}：移动失败，原文件已保留"
                    } else {
                        moved++
                        if (result.first.name != sourceFile.name) renamed++
                        // Scan old and new paths so MediaStore drops stale entries.
                        rescanPaths += sourceFile.path
                        rescanPaths += result.first.path
                        if (result.second > 0) {
                            errors += "${track.title}：歌曲已移动，但 ${result.second} 个歌词文件留在原处"
                        }
                    }
                    return@forEachIndexed
                }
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

        if (!dryRun && directAccess && archiveRootPath != null) {
            deleteEmptyFolders(File(archiveRootPath), rescanPaths)
        }

        if (rescanPaths.isNotEmpty()) {
            MediaScannerConnection.scanFile(context, rescanPaths.toTypedArray(), null, null)
        }
        return Result(moved, skipped, errors.take(30), archiveRootPath, alreadyInPlace, renamed, planned)
    }

    private fun childId(parentId: String, name: String): String =
        if (parentId.endsWith(':')) parentId + name else "$parentId/$name"

    private fun journalFile(context: Context) = File(context.filesDir, "archive_journal.jsonl")

    /** Number of files the last archive run moved and that can still be moved back. */
    fun undoableCount(context: Context): Int =
        journalFile(context).takeIf { it.isFile }?.readLines()?.count { it.isNotBlank() } ?: 0

    /**
     * Moves the files of the last archive run back, newest first, never overwriting.
     * Entries that cannot be restored stay in the journal for another try.
     */
    fun undo(context: Context): Pair<Int, Int> {
        val journal = journalFile(context)
        if (!journal.isFile) return 0 to 0
        var restored = 0
        val failed = mutableListOf<String>()
        val rescanPaths = mutableListOf<String>()
        journal.readLines().filter { it.isNotBlank() }.asReversed().forEach { line ->
            val moved = runCatching {
                val entry = JSONArray(line)
                val from = File(entry.getString(0))
                val to = File(entry.getString(1))
                val root = entry.getString(2).trimEnd('/') + "/"
                from.parentFile?.mkdirs()
                if (!to.isFile || from.exists() || !to.renameTo(from)) return@runCatching false
                rescanPaths += from.path
                rescanPaths += to.path
                var folder = to.parentFile
                while (folder != null && folder.path.startsWith(root, ignoreCase = true) && folder.delete()) {
                    folder = folder.parentFile
                }
                true
            }.getOrDefault(false)
            if (moved) restored++ else failed += line
        }
        if (failed.isEmpty()) journal.delete()
        else journal.writeText(failed.asReversed().joinToString("\n", postfix = "\n"))
        if (rescanPaths.isNotEmpty()) {
            MediaScannerConnection.scanFile(context, rescanPaths.toTypedArray(), null, null)
        }
        return restored to failed.size
    }

    private val OLD_GENRE_FOLDERS = listOf(
        "ACG", "R&B", "嘻哈", "古典", "爵士", "金属", "乡村", "蓝调", "雷鬼", "原声", "未分类"
    )

    /**
     * Removes folders inside [root] that this run emptied, plus empty folders
     * left by the old genre names. File.delete() refuses non-empty directories,
     * so nothing that still holds a file is ever removed, and [root] stays.
     */
    private fun deleteEmptyFolders(root: File, movedPaths: List<String>) {
        val prefix = root.path.trimEnd('/') + "/"
        movedPaths.forEach { path ->
            var folder = File(path).parentFile
            while (folder != null && folder.path.startsWith(prefix, ignoreCase = true) &&
                folder.delete()
            ) {
                folder = folder.parentFile
            }
        }
        OLD_GENRE_FOLDERS.forEach { name ->
            val folder = File(root, name)
            if (folder.isDirectory) folder.delete()
        }
    }

    private val SIDECAR_SUFFIXES = listOf(
        ".lrc", ".ttml", ".trans.lrc", ".tr.lrc", ".zh.lrc", ".cn.lrc", ".chs.lrc",
        "_trans.lrc", "_tr.lrc", ".translation.lrc", ".tlrc"
    )

    private fun sidecarsOf(source: File): List<Pair<File, String>> {
        val base = source.nameWithoutExtension
        return source.parentFile?.listFiles().orEmpty().mapNotNull { file ->
            SIDECAR_SUFFIXES.firstOrNull { file.isFile && file.name.equals(base + it, true) }
                ?.let { file to file.name.substring(base.length) }
        }
    }

    /**
     * Renames [source] into [directory] without overwriting anything. A song with
     * lyrics files gets its own folder there, holding the song and the lyrics.
     * Clashes get a " (2)" style name. Returns the new audio file and the number
     * of lyrics files left behind, or null when the audio could not be moved.
     */
    private fun moveWithSidecars(
        source: File,
        directory: File,
        onMoved: (File, File) -> Unit
    ): Pair<File, Int>? {
        if (!source.isFile || !directory.isDirectory) return null
        val base = source.nameWithoutExtension
        val extension = source.name.removePrefix(base)
        val sidecars = sidecarsOf(source)
        // File.renameTo silently replaces existing files, so pick an unused name.
        val newBase = (1..999).asSequence()
            .map { if (it == 1) base else "$base ($it)" }
            .firstOrNull { candidate ->
                if (sidecars.isEmpty()) !File(directory, candidate + extension).exists()
                else !File(directory, candidate).exists()
            } ?: return null
        val folder = if (sidecars.isEmpty()) directory else File(directory, newBase)
        if (sidecars.isNotEmpty() && !folder.mkdir()) return null
        val target = File(folder, newBase + extension)
        if (!source.renameTo(target)) {
            if (folder != directory) folder.delete() // only succeeds while empty
            return null
        }
        onMoved(source, target)
        val leftBehind = sidecars.count { (file, suffix) ->
            val destination = File(folder, newBase + suffix)
            val ok = file.renameTo(destination)
            if (ok) onMoved(file, destination)
            !ok
        }
        return target to leftBehind
    }

    const val CATEGORY_NONE = "none"
    const val CATEGORY_GENRE = "genre"
    const val CATEGORY_ALBUM = "album"
    const val CATEGORY_LANGUAGE = "language"

    private fun categoryFolderName(context: Context, track: Track, mode: String): String =
        // Keep the archive flat: the selected category itself is the only
        // directory below the archive root. Never create category/subcategory.
        when (mode) {
            CATEGORY_ALBUM -> {
                val album = track.album.takeIf { it.isNotBlank() } ?: "未分类专辑"
                val artist = track.artist.takeIf { it.isNotBlank() && it != "<unknown>" }
                safeFolderName(if (artist == null) album else "$artist - $album")
            }
            CATEGORY_LANGUAGE -> languageFolder(context, track)
            else -> genreFolder(context, track)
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
        // Order matters: the first match wins, so a song lands in exactly one folder.
        fun has(vararg keys: String) = keys.any { genre.contains(it) }
        return when {
            has("acg", "anime", "game", "动漫", "游戏", "二次元", "soundtrack", "原声", "影视") -> "ACG与影视"
            // Before the folk/blues group, because "rhythm and blues" contains "blues".
            has("r&b", "rnb", "rhythm and blues", "节奏布鲁斯", "灵魂乐") -> "流行"
            has("hip hop", "rap", "嘻哈", "说唱") -> "说唱"
            has("classical", "古典", "交响", "jazz", "爵士") -> "古典与爵士"
            has("metal", "金属", "rock", "摇滚") -> "摇滚"
            has("electronic", "edm", "dance", "house", "techno", "trance", "电子", "舞曲") -> "电子"
            has("folk", "民谣", "country", "乡村", "blues", "蓝调") -> "民谣"
            has("pop", "soul", "流行") -> "流行"
            else -> "其他"
        }
    }

    private fun languageFolder(context: Context, track: Track): String {
        // What is actually sung beats tags and titles, which are often wrong.
        languageFromLyrics(context, track)?.let { return it }

        // Without usable lyrics: prefer the language tag stored in the audio stream/container. Many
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

    /**
     * Majority vote over the whole lyrics (translations are not counted).
     * Returns null when there are no lyrics or too few lines to judge.
     */
    private fun languageFromLyrics(context: Context, track: Track): String? {
        val lyrics = runCatching {
            EmbeddedLyricsParser.findSibling(File(track.filePath), listOf("ttml", "lrc"))
                ?.takeIf { it.length() in 1..5_000_000L }
                ?.let { EmbeddedLyricsParser.parse(it.readText(Charsets.UTF_8), "同名歌词") }
                ?: EmbeddedLyricsParser.read(context, track)
        }.getOrNull() ?: return null
        // Drop credits ("作词：…") and placeholders, which are Chinese even for foreign songs.
        val lines = lyrics.lines.map { it.originalText.trim() }.filter {
            it.isNotEmpty() && ':' !in it && '：' !in it && "纯音乐" !in it
        }
        if (lines.size < 4) return null

        val kana = lines.count { line -> line.any { it in '\u3040'..'\u30FF' } }
        val hangul = lines.count { line -> line.any { it in '\uAC00'..'\uD7AF' } }
        // Japanese lyrics have many kanji-only lines, so a quarter with kana is enough.
        if (kana * 4 >= lines.size) return "日文"
        if (hangul * 4 >= lines.size) return "韩文"
        val chinese = lines.count { line -> line.count { it in '\u4E00'..'\u9FFF' } >= 2 }
        if (chinese * 2 >= lines.size) return "中文"

        val words = Regex("[a-zà-ÿ]+").findAll(lines.joinToString(" ").lowercase(Locale.ROOT))
            .map { it.value }.toList()
        val hints = mapOf(
            "英文" to setOf("the", "you", "and", "my", "to", "it", "is", "of", "i", "me"),
            "法文" to setOf("je", "le", "les", "et", "est", "pas", "des", "une", "moi", "toi"),
            "德文" to setOf("ich", "und", "der", "nicht", "du", "ist", "ein", "mich", "das", "wir"),
            "西班牙文" to setOf("que", "el", "los", "y", "yo", "por", "una", "pero", "mi", "quiero"),
        )
        val best = hints.mapValues { (_, set) -> words.count { it in set } }
            .maxByOrNull { it.value } ?: return null
        return best.key.takeIf { best.value >= 3 }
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
