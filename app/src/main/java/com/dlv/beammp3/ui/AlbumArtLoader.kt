package com.dlv.beammp3.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import android.util.Size
import com.dlv.beammp3.model.AudioTrack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Collections

/**
 * Lightweight, memory-bounded async thumbnail loader for local MP3 album artwork.
 */
class AlbumArtLoader(private val appContext: Context) {

    private val cache = object : LruCache<String, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val missingIds: MutableSet<String> = Collections.synchronizedSet(HashSet())

    fun getCached(trackId: String): Bitmap? = cache.get(trackId)

    fun isKnownMissing(trackId: String): Boolean = missingIds.contains(trackId)

    suspend fun load(track: AudioTrack, targetPx: Int = DEFAULT_THUMB_PX): Bitmap? {
        cache.get(track.id)?.let { return it }
        if (missingIds.contains(track.id)) return null

        val bitmap = withContext(Dispatchers.IO) {
            decodeThumbnail(track, targetPx)
        }
        if (bitmap != null) {
            cache.put(track.id, bitmap)
        } else {
            if (missingIds.size > 2000) missingIds.clear()
            missingIds.add(track.id)
        }
        return bitmap
    }

    private fun decodeThumbnail(track: AudioTrack, targetPx: Int): Bitmap? {
        // 1) Fast OS thumbnail API on Android 10+ (API 29+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val thumb = appContext.contentResolver.loadThumbnail(
                    track.contentUri,
                    Size(targetPx, targetPx),
                    null
                )
                if (thumb != null) return thumb
            } catch (_: Exception) {
                // Fall through to embedded ID3 picture.
            }
        }

        // 2) Embedded ID3 artwork bytes
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(appContext, track.contentUri)
            val embedded = retriever.embeddedPicture
            if (embedded != null && embedded.isNotEmpty()) {
                return decodeSampledBytes(embedded, targetPx)
            }
        } catch (_: Exception) {
            // Fall through to albumArtUri.
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }

        // 3) Legacy MediaStore album art URI fallback
        val artUri = track.albumArtUri ?: return null
        return try {
            appContext.contentResolver.openInputStream(artUri)?.use { stream ->
                val bytes = stream.readBytes()
                if (bytes.isNotEmpty()) decodeSampledBytes(bytes, targetPx) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeSampledBytes(bytes: ByteArray, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        var sampleSize = 1
        while (width / (sampleSize * 2) >= targetPx && height / (sampleSize * 2) >= targetPx) {
            sampleSize *= 2
        }

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    companion object {
        private const val MAX_CACHE_BYTES = 4 * 1024 * 1024
        private const val DEFAULT_THUMB_PX = 160
    }
}
