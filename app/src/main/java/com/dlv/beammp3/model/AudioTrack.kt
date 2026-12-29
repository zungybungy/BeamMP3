package com.dlv.beammp3.model

import android.net.Uri

data class AudioTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val contentUri: Uri,
    val albumArtUri: Uri? = null,
    val mimeType: String = "audio/mpeg",
    val sizeBytes: Long = -1L
)
