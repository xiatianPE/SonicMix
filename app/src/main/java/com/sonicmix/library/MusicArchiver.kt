package com.sonicmix.library

import android.content.ContentResolver
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import java.util.Locale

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
        rootFolderName: String,
        excludeSystemRecordings: Boolean = true
    ): Result {
        require(Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            "当前 Android 版本不支持安全的文件移动归档"
        }
        val safeName = rootFolderName.trim()
        require(safeName.isNotEmpty()) { "总目录名称不能为空" }
        require(safeName !in setOf(".", "..") && safeName.none { it in "/\\:" }) {
            "总目录名称不能包含路径分隔符"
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
        val archiveRoot = findOrCreateDirectory(resolver, targetRoot, safeName)
        val musicDirectory = findOrCreateDirectory(resolver, archiveRoot, "Music")
        val unrecognizedDirectory = findOrCreateDirectory(resolver, archiveRoot, "未识别")
        val archiveRootPath = documentIdToPath(DocumentsContract.getDocumentId(archiveRoot))
        val existingNamesByDirectory = mutableMapOf(
            musicDirectory to childNames(resolver, musicDirectory).toMutableSet(),
            unrecognizedDirectory to childNames(resolver, unrecognizedDirectory).toMutableSet()
        )

        var moved = 0
        var skipped = 0
        val errors = mutableListOf<String>()
        val rescanPaths = mutableListOf<String>()

        tracks.forEach { track ->
            try {
                val classification = classifyTrack(track)
                if (classification == TrackClassification.SYSTEM_RECORDING && excludeSystemRecordings) {
                    skipped++
                    errors += "${track.title}：识别为系统录音，已排除归档"
                    return@forEach
                }
                val source = sourceDocument(track.filePath) ?: run {
                    skipped++
                    errors += "${track.title}：无法识别原文件位置"
                    return@forEach
                }
                if (source.volume != targetVolume) {
                    skipped++
                    errors += "${track.title}：来源与目标不在同一存储卷，无法无副本移动"
                    return@forEach
                }
                val targetDirectory = if (classification == TrackClassification.UNRECOGNIZED) {
                    unrecognizedDirectory
                } else {
                    musicDirectory
                }
                val existingNames = existingNamesByDirectory.getValue(targetDirectory)
                if (existingNames.any { it.equals(source.name, ignoreCase = true) }) {
                    skipped++
                    errors += "${track.title}：目标已有同名文件 ${source.name}"
                    return@forEach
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
            }
        }

        if (rescanPaths.isNotEmpty()) {
            MediaScannerConnection.scanFile(context, rescanPaths.toTypedArray(), null, null)
        }
        return Result(moved, skipped, errors.take(30), archiveRootPath)
    }

    private enum class TrackClassification {
        MUSIC,
        SYSTEM_RECORDING,
        UNRECOGNIZED
    }

    /**
     * Tracks with a known audio extension are treated as music unless their
     * path/name strongly resembles a system recording. Unknown extensions are
     * safely moved into the separate 未识别 folder instead of Music.
     */
    private fun classifyTrack(track: Track): TrackClassification {
        if (isLikelySystemRecording(track.filePath)) {
            return TrackClassification.SYSTEM_RECORDING
        }
        val extension = track.filePath.substringBefore('?')
            .substringAfterLast('.', "")
            .lowercase(Locale.ROOT)
        return if (extension in KNOWN_AUDIO_EXTENSIONS) {
            TrackClassification.MUSIC
        } else {
            TrackClassification.UNRECOGNIZED
        }
    }

    private val KNOWN_AUDIO_EXTENSIONS = setOf(
        "mp3", "flac", "wav", "wave", "m4a", "mp4", "aac", "ogg", "oga",
        "opus", "wma", "ape", "alac", "aiff", "aif", "dsf", "dff",
        "amr", "3gp", "mid", "midi"
    )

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
