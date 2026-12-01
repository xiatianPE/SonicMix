package com.sonicmix.library

import android.net.Uri

data class Track(
    val id: Long,
    val title: String,
    val artist: String,
    val uri: Uri,
    val durationMs: Long
) {
    override fun toString(): String =
        "$title  ·  $artist"
}
