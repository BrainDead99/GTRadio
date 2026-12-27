package com.sc.gtradio.media.rpf9

import android.content.Context
import android.graphics.Bitmap
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.TalkShowRepository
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

    /**
     * Resolves the clean display host for a gen4-rpf9 talk show segment.
     * Prioritizes bundled [TalkShowRepository] metadata by `rpf9_talk_<trackId>` and never
     * falls back to duplicating [showTitle] or [stationFallback] in the host/artist slot.
     */
    fun resolveTalkShowHost(
        trackId: Int,
        showTitle: String,
        rawArtist: String,
        stationFallback: String
    ): String {
        if (trackId > 1) {
            val show = TalkShowRepository.getCachedShowById(TalkShowRepository.rpf9TalkShowId(trackId))
            val repoHost = show?.host?.trim().orEmpty()
            if (repoHost.isNotEmpty()) return repoHost
        }
        val cleaned = rawArtist.trim()
        if (cleaned.isEmpty()) return ""
        if (showTitle.isNotBlank() && cleaned.equals(showTitle.trim(), ignoreCase = true)) return ""
        if (stationFallback.isNotBlank() && cleaned.equals(stationFallback.trim(), ignoreCase = true)) return ""
        return cleaned
    }

    /**
     * Returns true iff at least one podcast show with playable episodes is present.
     * Ensures the Podcasts Tracklist section stays strictly hidden on eras without podcasts.
     */
    fun shouldShowPodcastsSection(podcasts: List<Rpf9PodcastShowEntry>?): Boolean {
        if (podcasts.isNullOrEmpty()) return false
        return podcasts.any { it.episodes.isNotEmpty() }
    }

    /**
     * Resolves the effective TrackID for a podcast episode at [episodeIndex] inside [episodes].
     * Uses the clip's own `0xBD` `trackid` when present; otherwise infers it deterministically
     * from any tagged sibling in the same podcast show assuming a contiguous 1-based TrackID
     * block (`baseTrackId = siblingTid - (siblingIdx + 1)`), verified against [trackTitlesById].
     */
    fun resolvePodcastEpisodeTrackId(
        episodes: List<Rpf9ClipEntry>,
        episodeIndex: Int,
        trackTitlesById: Map<Int, String>
    ): Int {
        val clip = episodes.getOrNull(episodeIndex) ?: return -1
        val directTid = clip.primaryTrackId
        if (directTid > 1 && directTid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) {
            return directTid
        }
        for (siblingIdx in episodes.indices) {
            if (siblingIdx == episodeIndex) continue
            val siblingTid = episodes[siblingIdx].primaryTrackId
            if (siblingTid > 1 && siblingTid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) {
                val baseTrackId = siblingTid - (siblingIdx + 1)
                val inferredTid = baseTrackId + (episodeIndex + 1)
                if (inferredTid > 1 &&
                    inferredTid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID &&
                    trackTitlesById.containsKey(inferredTid)
                ) {
                    return inferredTid
                }
            }
        }
        return -1
    }

    /**
     * Resolves clean episode title and show/author metadata for a podcast episode, applying
     * positional TrackID recovery when an episode container lacks a `0xBD` chunk and falling
     * back to [showDisplayName] when `<id>A` is absent.
     */
    fun resolvePodcastEpisodeMeta(
        episodes: List<Rpf9ClipEntry>,
        showDisplayName: String,
        episodeIndex: Int,
        trackTitlesById: Map<Int, String>,
        trackArtistsById: Map<Int, String>
    ): Rpf9TrackDisplayMeta {
        val tid = resolvePodcastEpisodeTrackId(episodes, episodeIndex, trackTitlesById)
        val rawTitle = if (tid > 1) trackTitlesById[tid]?.trim().orEmpty() else ""
        val rawArtist = if (tid > 1) trackArtistsById[tid]?.trim().orEmpty() else ""
        val title = rawTitle.ifBlank { "Episode ${episodeIndex + 1}" }
        val artist = rawArtist.ifBlank { showDisplayName }
        return Rpf9TrackDisplayMeta(
            trackId = tid,
            title = title,
            artist = artist
        )
    }

    fun resolvePodcastEpisodeMeta(
        index: Rpf9SeriesIndex,
        show: Rpf9PodcastShowEntry,
        episodeIndex: Int
    ): Rpf9TrackDisplayMeta {
        return resolvePodcastEpisodeMeta(
            episodes = show.episodes,
            showDisplayName = show.displayName,
            episodeIndex = episodeIndex,
            trackTitlesById = index.trackTitlesById,
            trackArtistsById = index.trackArtistsById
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

    /**
     * Returns deduplicated `(artist, title)` pairs across all cached/loaded RPF9 music stations
     * (including discrete day/night pools and every distinct `0xBD` track marker on continuous mixes).
     * Returns an empty list if no RPF9 index is cached or loaded on this device.
     */
    fun getAllCachedMusicSongs(context: Context): List<Pair<String, String>> {
        val indices = Rpf9ArchiveScanner.getCachedIndicesForBulkScan(context)
        if (indices.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        for (index in indices) {
            for (pair in collectMusicSongs(index.stations, index.trackTitlesById, index.trackArtistsById)) {
                val key = "${pair.first}\u0000${pair.second}"
                if (seen.add(key)) out.add(pair)
            }
        }
        return out
    }

    internal fun collectMusicSongs(
        stations: List<Rpf9StationEntry>,
        trackTitlesById: Map<Int, String>,
        trackArtistsById: Map<Int, String>
    ): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()
        fun collectClip(clip: Rpf9ClipEntry, stationDisplayName: String) {
            val distinctTids = ArrayList<Int>(4)
            for (m in clip.trackMarkers) {
                val tid = m.trackId
                if (tid > 1 && tid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID && !distinctTids.contains(tid)) {
                    distinctTids.add(tid)
                }
            }
            if (distinctTids.isEmpty()) {
                val artist = formatAsciiHint(clip.artistHint)
                val title = formatAsciiHint(clip.asciiHint)
                if (artist.isNotBlank() && title.isNotBlank() && artist != stationDisplayName) {
                    val key = "$artist\u0000$title"
                    if (seen.add(key)) out.add(artist to title)
                }
            } else {
                for (tid in distinctTids) {
                    val rawTitle = trackTitlesById[tid]?.trim().orEmpty()
                    val rawArtist = trackArtistsById[tid]?.trim().orEmpty()
                    val title = rawTitle.ifBlank {
                        if (distinctTids.size == 1) formatAsciiHint(clip.asciiHint) else ""
                    }
                    val artist = rawArtist.ifBlank {
                        if (distinctTids.size == 1) formatAsciiHint(clip.artistHint) else ""
                    }
                    if (artist.isNotBlank() && title.isNotBlank() &&
                        artist != stationDisplayName && title != stationDisplayName
                    ) {
                        val key = "$artist\u0000$title"
                        if (seen.add(key)) out.add(artist to title)
                    }
                }
            }
        }
        for (st in stations) {
            if (st.isTalkStation) continue
            for (tl in st.trackLists) {
                if (tl.category != Rpf9RelParser.TrackCategory.MUSIC &&
                    tl.category != Rpf9RelParser.TrackCategory.MUSIC_NIGHT
                ) {
                    continue
                }
                for (clip in tl.clips) {
                    collectClip(clip, st.displayName)
                }
            }
            for (clip in st.unmixedTracklistClips) {
                collectClip(clip, st.displayName)
            }
        }
        return out
    }
}
