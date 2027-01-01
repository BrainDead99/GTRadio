package com.sc.gtradio.media.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.artwork.AlbumHintRepository
import java.io.ByteArrayOutputStream
import java.io.File

data class LiveSyncTrackHint(
    val title: String,
    val artist: String = "",
    val offsetMs: Long = 0L
)

interface RadioStation {
    val mediaId: String
    val mediaItem: MediaItem
    val stationGroupId: String

    val metadata: MediaMetadata
    var onMetadataChanged: ((MediaMetadata) -> Unit)?

    var stationName: String
    var adsEnabled: Boolean
    var weatherChatterEnabled: Boolean
    var newsReportsEnabled: Boolean

    fun play()
    fun stop()
    fun release() {
        stop()
    }

    val supportsSeamlessPrepare: Boolean get() = false
    fun prepareForSeamlessTakeOver(
        onReady: (commit: () -> Unit) -> Unit,
        onFailed: () -> Unit = {}
    ) {
        onReady { play() }
    }
    fun cancelSeamlessPrepare() {}

    val supportsNeighborPrewarm: Boolean get() = false
    suspend fun prewarmNeighborForFastSwitch() {}
    fun discardNeighborPrewarm() {}

    /**
     * Optional one-shot Sync-on-Tune hint passed when tapping a Home `Tune In Now` card showing
     * a specific live song so discrete-track stations start directly on that track.
     */
    fun setPendingLiveSyncHint(hint: LiveSyncTrackHint?) {}
}

object StationDispatchers {
    val ioDispatcher = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(4)
    val prewarmDispatcher = kotlinx.coroutines.Dispatchers.IO.limitedParallelism(2)
}

private var neutralRadioPlaceholderJpegBytes: ByteArray? = null

fun getNeutralRadioPlaceholderJpeg(): ByteArray {
    neutralRadioPlaceholderJpegBytes?.let { return it }
    val size = 96
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    canvas.drawColor(Color.parseColor("#222226"))
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88888E")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    // Radio chassis
    val radioRect = RectF(16f, 32f, 80f, 76f)
    canvas.drawRoundRect(radioRect, 6f, 6f, paint)
    // Speaker circle
    canvas.drawCircle(36f, 54f, 13f, paint)
    // Antenna
    canvas.drawLine(24f, 32f, 64f, 16f, paint)
    // Knobs / buttons
    paint.style = Paint.Style.FILL
    canvas.drawCircle(64f, 46f, 4f, paint)
    canvas.drawCircle(64f, 62f, 4f, paint)

    val baos = ByteArrayOutputStream()
    bmp.compress(Bitmap.CompressFormat.JPEG, 75, baos)
    val bytes = baos.toByteArray()
    bmp.recycle()
    neutralRadioPlaceholderJpegBytes = bytes
    return bytes
}

private val compressedArtworkCache =
    object : LinkedHashMap<Long, Pair<java.lang.ref.WeakReference<Bitmap>, ByteArray>>(32, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Long, Pair<java.lang.ref.WeakReference<Bitmap>, ByteArray>>?
        ): Boolean = size > 32
    }

const val MEDIA_SESSION_ART_MAX_DIM_PX = 512
const val MEDIA_SESSION_ART_JPEG_QUALITY = 88
private const val MEDIA_SESSION_ART_SOFT_CAP_BYTES = 160 * 1024
private const val MEDIA_SESSION_ART_HARD_CAP_BYTES = 240 * 1024

fun compressArtworkToJpeg(
    bitmap: Bitmap?,
    maxDim: Int = MEDIA_SESSION_ART_MAX_DIM_PX,
    quality: Int = MEDIA_SESSION_ART_JPEG_QUALITY
): ByteArray? {
    if (bitmap == null || bitmap.isRecycled) return null
    val cacheKey = (System.identityHashCode(bitmap).toLong() shl 32) xor
        ((maxDim.toLong() shl 16) xor quality.toLong())
    synchronized(compressedArtworkCache) {
        val hit = compressedArtworkCache[cacheKey]
        if (hit != null && hit.first.get() === bitmap) {
            return hit.second
        }
    }
    return try {
        val (targetW, targetH) = AlbumArtDownloader.computeScaledDimensions(bitmap.width, bitmap.height, maxDim)
        val scaled = if (targetW != bitmap.width || targetH != bitmap.height) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        var bytes = baos.toByteArray()
        if (bytes.size > MEDIA_SESSION_ART_SOFT_CAP_BYTES && quality > 75) {
            baos.reset()
            scaled.compress(Bitmap.CompressFormat.JPEG, 75, baos)
            bytes = baos.toByteArray()
        }
        if (bytes.size > MEDIA_SESSION_ART_HARD_CAP_BYTES && quality > 60) {
            baos.reset()
            scaled.compress(Bitmap.CompressFormat.JPEG, 60, baos)
            bytes = baos.toByteArray()
        }
        if (scaled != bitmap && !scaled.isRecycled) {
            scaled.recycle()
        }
        synchronized(compressedArtworkCache) {
            compressedArtworkCache[cacheKey] = java.lang.ref.WeakReference(bitmap) to bytes
        }
        bytes
    } catch (_: Exception) {
        null
    }
}

fun buildStationMediaMetadata(
    mediaId: String,
    title: String,
    subtitle: String,
    artist: String,
    albumArtist: String,
    stationTitle: String,
    groupTitle: String,
    art: Bitmap? = null,
    isSong: Boolean = false,
    durationMs: Long = -1L,
    extras: Bundle? = null,
    recordingYear: Int = 0,
    isTracklistMode: Boolean = false,
    artworkUri: Uri? = null
): MediaMetadata {
    val cleanArtist = artist.ifBlank { subtitle }
    var resolvedAlbum = ""
    var resolvedYear = recordingYear

    if (isSong && cleanArtist.isNotBlank() && title.isNotBlank()) {
        val ctx = AlbumArtDownloader.appContext
        val onMain = try {
            val my = Looper.myLooper()
            my != null && my == Looper.getMainLooper()
        } catch (_: Throwable) {
            false
        }
        val hint = if (onMain) {
            AlbumHintRepository.findHintIfLoaded(cleanArtist, title)
        } else {
            ctx?.let { AlbumHintRepository.findHint(it, cleanArtist, title) }
        }
        val cachedAlbum = if (onMain) {
            AlbumArtDownloader.getMemoryCachedAlbumName(cleanArtist, title)
        } else {
            ctx?.let { AlbumArtDownloader.getCachedAlbumName(it, cleanArtist, title) }
        }
        resolvedAlbum = albumArtist.takeIf {
            it.isNotBlank() &&
                !it.equals(groupTitle, ignoreCase = true) &&
                !it.equals(stationTitle, ignoreCase = true)
        } ?: hint?.effectiveAlbum?.takeIf { it.isNotBlank() }
            ?: cachedAlbum?.takeIf { it.isNotBlank() }
            ?: ""
        if (resolvedYear <= 0 && hint != null && hint.year > 0) {
            resolvedYear = hint.year
        }
    }

    val b = MediaMetadata.Builder()
        .setTitle(title)
        .setDisplayTitle(title)
        .setSubtitle(subtitle)
        .setArtist(cleanArtist)
        .setTrackNumber(if (isSong) 1 else 0)
        .setIsPlayable(true)
        .setIsBrowsable(false)

    if (resolvedAlbum.isNotBlank()) {
        b.setAlbumTitle(resolvedAlbum)
        b.setAlbumArtist(resolvedAlbum)
    }
    if (resolvedYear > 0) {
        b.setRecordingYear(resolvedYear)
    }
    if (!isTracklistMode) {
        if (stationTitle.isNotBlank()) {
            b.setStation(stationTitle)
            b.setWriter(stationTitle)
        }
        b.setDescription(if (groupTitle.isNotBlank()) "$stationTitle • $groupTitle" else stationTitle)
    }

    if (artworkUri != null) {
        b.setArtworkUri(artworkUri)
    }

    val compressedArt = compressArtworkToJpeg(art)
    val isPlaceholderArt = (compressedArt == null)
    if (compressedArt != null) {
        b.setArtworkData(compressedArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
    } else if (artworkUri == null) {
        b.setArtworkData(getNeutralRadioPlaceholderJpeg(), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
    }

    val finalExtras = Bundle(extras ?: Bundle())
    finalExtras.putString("media_id", mediaId)
    finalExtras.putString("station_name", stationTitle)
    finalExtras.putString("station_title", stationTitle)
    finalExtras.putString("group_name", groupTitle)
    finalExtras.putString("series_title", groupTitle)
    finalExtras.putBoolean("is_song", isSong)
    finalExtras.putBoolean("is_placeholder_art", isPlaceholderArt)
    if (durationMs > 0L) {
        finalExtras.putLong("duration_ms", durationMs)
    } else {
        finalExtras.remove("duration_ms")
    }
    b.setExtras(finalExtras)

    return b.build()
}

fun readAudioDurationMs(context: Context, uri: Uri): Long {
    var dur = 0L
    val retriever = android.media.MediaMetadataRetriever()
    try {
        val p = uri.path
        if (p != null && File(p).exists()) {
            retriever.setDataSource(p)
        } else {
            retriever.setDataSource(context, uri)
        }
        val dStr = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
        dur = dStr?.toLongOrNull() ?: 0L
    } catch (_: Exception) {
    } finally {
        try { retriever.release() } catch (_: Exception) {}
    }
    return dur
}
