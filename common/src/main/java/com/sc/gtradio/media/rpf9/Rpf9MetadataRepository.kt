package com.sc.gtradio.media.rpf9

import android.content.Context
import android.graphics.Bitmap
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import java.util.Locale

data class Rpf9TrackDisplayMeta(
    val trackId: Int,
    val title: String,
    val artist: String
)

/**
 * Clean-room metadata resolver for gen4-rpf9 tracks.
 * Resolves official titles and artists from the parsed `0DRP` TrackID table when `data.rpf`
 * is present, and gracefully falls back to formatted `music_common` `cid=12`/`cid=7` ASCII
 * container/artist hints when `data.rpf` is absent.
 */
object Rpf9MetadataRepository {

    const val ERA_MAX_YEAR = 2026

    fun resolveTrackMeta(
        index: Rpf9SeriesIndex,
        trackId: Int,
        fallbackAsciiHint: String = "",
        fallbackArtistHint: String = "",
        stationFallback: String = ""
    ): Rpf9TrackDisplayMeta {
        val rawTitle = if (trackId > 1) index.trackTitlesById[trackId]?.trim().orEmpty() else ""
        val rawArtist = if (trackId > 1) index.trackArtistsById[trackId]?.trim().orEmpty() else ""

        val title = when {
            rawTitle.isNotBlank() -> rawTitle
            fallbackAsciiHint.isNotBlank() -> formatAsciiHint(fallbackAsciiHint)
            rawArtist.isNotBlank() -> rawArtist
            else -> stationFallback
        }
        val artist = when {
            rawArtist.isNotBlank() -> rawArtist
            fallbackArtistHint.isNotBlank() -> formatAsciiHint(fallbackArtistHint)
            else -> stationFallback
        }
        return Rpf9TrackDisplayMeta(
            trackId = trackId,
            title = title,
            artist = artist
        )
    }

    fun resolveClipMeta(
        index: Rpf9SeriesIndex,
        clip: Rpf9ClipEntry,
        stationFallback: String
    ): Rpf9TrackDisplayMeta {
        return resolveTrackMeta(
            index = index,
            trackId = clip.primaryTrackId,
            fallbackAsciiHint = clip.asciiHint,
            fallbackArtistHint = clip.artistHint,
            stationFallback = stationFallback
        )
    }

    fun formatAsciiHint(raw: String): String {
        val cleaned = raw.trim()
            .removeSuffix("_DSC")
            .replace('_', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isEmpty()) return ""
        return cleaned.split(' ').joinToString(" ") { word ->
            if (word.length <= 1) {
                word.uppercase(Locale.ROOT)
            } else {
                word.substring(0, 1).uppercase(Locale.ROOT) + word.substring(1).lowercase(Locale.ROOT)
            }
        }
    }

    fun getMemoryCachedAlbumArt(artist: String, title: String): Bitmap? {
        if (artist.isBlank() || title.isBlank()) return null
        return AlbumArtDownloader.getMemoryCachedAlbumArt(artist, title)
    }

    fun getMemoryCachedAlbumName(artist: String, title: String): String? {
        if (artist.isBlank() || title.isBlank()) return null
        return AlbumArtDownloader.getMemoryCachedAlbumName(artist, title)
    }

    fun getCachedAlbumArt(context: Context, artist: String, title: String): Bitmap? {
        if (artist.isBlank() || title.isBlank()) return null
        return AlbumArtDownloader.getCachedAlbumArt(context, artist, title)
    }

    fun getCachedAlbumName(context: Context, artist: String, title: String): String? {
        if (artist.isBlank() || title.isBlank()) return null
        return AlbumArtDownloader.getCachedAlbumName(context, artist, title)
    }

    fun fetchAlbumArtAsync(
        context: Context,
        artist: String,
        title: String,
        onReady: () -> Unit
    ) {
        if (artist.isBlank() || title.isBlank()) return
        AlbumArtDownloader.fetchEraAccurateArtAsync(
            context = context,
            artist = artist,
            songTitle = title,
            preferredYear = ERA_MAX_YEAR,
            maxYear = ERA_MAX_YEAR,
            onDone = { onReady() }
        )
    }
}
