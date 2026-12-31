package com.sc.gtradio.media.rpf9

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.sc.gtradio.media.GTRadioPlayer
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.TracklistCapableStation
import com.sc.gtradio.media.core.TracklistTrack
import java.util.Locale

/**
 * Lightweight, Tracklist-only [TracklistCapableStation] adapter for Gen4 Club / Venue Mixes
 * and optional Ambient & Venue collections.
 *
 * Intentionally kept OFF the live car Radio Wheel (`group.stationList`) so the wheel stays
 * strictly at broadcast stations while Tracklist Mode exposes every mix, unmixed tracklist,
 * and present ambient/venue pack with full zero-cache `rpf9://` playback and SeekBar scrubbing.
 */
@UnstableApi
class Rpf9CollectionTracklistStation private constructor(
    override val stationGroupId: String,
    override val mediaId: String,
    override var stationName: String,
    private val seriesIndex: Rpf9SeriesIndex,
    private val tracksWithClips: List<Pair<TracklistTrack, Rpf9ClipEntry>>,
    iconUri: Uri?
) : TracklistCapableStation {

    override var onMetadataChanged: ((MediaMetadata) -> Unit)? = null
    override var adsEnabled: Boolean = false
    override var weatherChatterEnabled: Boolean = false
    override var newsReportsEnabled: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    override val metadata: MediaMetadata = MediaMetadata.Builder()
        .setTitle(stationName)
        .setDisplayTitle(stationName)
        .apply { if (iconUri != null) setArtworkUri(iconUri) }
        .build()

    override val mediaItem: MediaItem = MediaItem.Builder()
        .setMediaId(mediaId)
        .setMediaMetadata(metadata)
        .build()

    private val trackItems: List<TracklistTrack> = tracksWithClips.map { it.first }
    private val clipById: Map<String, Pair<TracklistTrack, Rpf9ClipEntry>> =
        tracksWithClips.associateBy { it.first.id.lowercase(Locale.ROOT) }

    override fun play() {
        // Tracklist-only virtual collection; live wheel playback is not used.
    }

    override fun stop() {
        // Handled by stopCleanTrackPlayback() via GTRadioPlayer.
    }

    override fun release() {
        stopCleanTrackPlayback()
    }

    override fun supportsTracklist(): Boolean = trackItems.isNotEmpty()

    override fun getCleanTracks(): List<TracklistTrack> = trackItems

    override fun playCleanTrack(
        trackId: String,
        player: GTRadioPlayer,
        onTrackFinished: () -> Unit,
        onMetadataReady: (title: String, artist: String, album: String, maxYear: Int) -> Unit
    ) {
        val pair = clipById[trackId.lowercase(Locale.ROOT)] ?: tracksWithClips.firstOrNull() ?: return
        val (track, clip) = pair
        val uri = Rpf9StreamRegistry.buildStreamUri(
            archiveId = seriesIndex.archiveId,
            adatOffset = clip.adatOffset,
            seekMs = 0L,
            seekable = true,
            fileIndex = clip.fileIndex
        )
        onMetadataReady(track.title, track.artist, stationName, Rpf9MetadataRepository.ERA_MAX_YEAR)
        val startClean = {
            player.djVoiceOverlayPlayer?.stopOverlay()
            player.resetMusicDuckGain()
            player.resetStationTrimGain()
            RadioTelemetryBridge.updateAudioFormat(clip.channels, clip.sampleRate)
            val isAmbientOrSkip = track.skipAlbumArt ||
                track.artist.equals("Ambient & Venue", ignoreCase = true) ||
                track.artist.equals("Club Mix", ignoreCase = true)
            RadioTelemetryBridge.updateSongClock(
                seriesId = "gen4_rpf9",
                songDurationMs = clip.durationMs,
                positionMs = 0L,
                isRunning = true,
                isContinuousMix = clip.hasMultipleDistinctTracks() || track.artist.equals("Club Mix", ignoreCase = true),
                isAmbientOrVenue = track.artist.equals("Ambient & Venue", ignoreCase = true),
                skipAlbumArt = isAmbientOrSkip
            )
            player.playCleanQueue(
                uris = listOf(uri),
                segmentDurationsMs = listOf(clip.durationMs),
                onEnded = onTrackFinished
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startClean()
        } else {
            mainHandler.post(startClean)
        }
    }

    override fun stopCleanTrackPlayback() {
        Rpf9StreamingDataSource.clearSeekableCache()
    }

    companion object {
        /**
         * Returns true ONLY when [clip] carries genuine song + artist metadata (from `0xBD` TrackID
         * localization or `cid=12` + `cid=7` hints) rather than an untitled club mix, `Part N` /
         * `Track N` stem, or instrumental `Ambient & Venue` loop.
         */
        internal fun hasAuthenticCollectionSongMeta(
            seriesIndex: Rpf9SeriesIndex,
            clip: Rpf9ClipEntry,
            collectionDisplayName: String
        ): Boolean {
            if (clip.durationMs >= 20L * 60_000L) return false
            val tid = clip.primaryTrackId
            val locTitle = if (tid > 1 && tid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) {
                seriesIndex.trackTitlesById[tid]?.trim().orEmpty()
            } else ""
            val locArtist = if (tid > 1 && tid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) {
                seriesIndex.trackArtistsById[tid]?.trim().orEmpty()
            } else ""

            val effectiveTitle = locTitle.ifBlank {
                Rpf9MetadataRepository.formatAsciiHint(clip.asciiHint)
            }
            val effectiveArtist = locArtist.ifBlank {
                Rpf9MetadataRepository.formatAsciiHint(clip.artistHint)
            }
            if (effectiveTitle.isBlank() || effectiveArtist.isBlank()) return false
            if (effectiveTitle.equals(collectionDisplayName, ignoreCase = true) &&
                effectiveArtist.equals(collectionDisplayName, ignoreCase = true)
            ) {
                return false
            }
            return true
        }

        fun forClubMix(
            stationGroupId: String,
            virtualMediaId: String,
            seriesIndex: Rpf9SeriesIndex,
            mix: Rpf9MixEntry,
            iconUri: Uri?
        ): Rpf9CollectionTracklistStation {
            val entries = ArrayList<Pair<TracklistTrack, Rpf9ClipEntry>>(mix.clips.size + mix.unmixedClips.size)
            val seenIds = HashSet<String>()

            // 1. Continuous mix / primary club clips first
            var partCounter = 0
            for (clip in mix.clips) {
                val id = clip.clipTrackId()
                if (!seenIds.add(id.lowercase(Locale.ROOT))) continue
                val isLongMix = clip.durationMs >= 20L * 60_000L
                val hasAuthenticMeta = !isLongMix && hasAuthenticCollectionSongMeta(seriesIndex, clip, mix.displayName)
                val resolved = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, mix.displayName)
                val isUntitledPart: Boolean
                val title = when {
                    isLongMix && (mix.clips.size > 1 || mix.unmixedClips.isNotEmpty()) -> {
                        isUntitledPart = true
                        "${mix.displayName} (Continuous Mix)"
                    }
                    isLongMix -> {
                        isUntitledPart = true
                        mix.displayName
                    }
                    resolved.title.isNotBlank() && resolved.title != mix.displayName -> {
                        isUntitledPart = false
                        resolved.title
                    }
                    mix.clips.size == 1 && mix.unmixedClips.isEmpty() -> {
                        isUntitledPart = true
                        mix.displayName
                    }
                    else -> {
                        isUntitledPart = true
                        partCounter++
                        "${mix.displayName} — Part $partCounter"
                    }
                }
                val artist = if (isLongMix) {
                    "Club Mix"
                } else {
                    resolved.artist.takeIf { it.isNotBlank() } ?: mix.displayName
                }
                entries.add(
                    TracklistTrack(
                        id = id,
                        title = title,
                        artist = artist,
                        stationName = mix.displayName,
                        maxYear = Rpf9MetadataRepository.ERA_MAX_YEAR,
                        skipAlbumArt = isLongMix || isUntitledPart || !hasAuthenticMeta
                    ) to clip
                )
            }

            // 2. Standalone unmixed *_hidden edition tracks (sorted cleanly by title)
            if (mix.unmixedClips.isNotEmpty()) {
                val unmixedPairs = ArrayList<Pair<TracklistTrack, Rpf9ClipEntry>>(mix.unmixedClips.size)
                for ((idx, clip) in mix.unmixedClips.withIndex()) {
                    val id = clip.clipTrackId()
                    if (!seenIds.add(id.lowercase(Locale.ROOT))) continue
                    val hasAuthenticMeta = hasAuthenticCollectionSongMeta(seriesIndex, clip, mix.displayName)
                    val resolved = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, mix.displayName)
                    val realTitle = resolved.title.takeIf { it.isNotBlank() && it != mix.displayName }
                    val title = realTitle ?: "Track ${idx + 1}"
                    unmixedPairs.add(
                        TracklistTrack(
                            id = id,
                            title = title,
                            artist = resolved.artist,
                            stationName = mix.displayName,
                            maxYear = Rpf9MetadataRepository.ERA_MAX_YEAR,
                            skipAlbumArt = (realTitle == null) || !hasAuthenticMeta
                        ) to clip
                    )
                }
                unmixedPairs.sortWith(
                    compareBy<Pair<TracklistTrack, Rpf9ClipEntry>>(
                        { it.first.title.lowercase(Locale.ROOT) },
                        { it.first.artist.lowercase(Locale.ROOT) }
                    )
                )
                entries.addAll(unmixedPairs)
            }

            return Rpf9CollectionTracklistStation(
                stationGroupId = stationGroupId,
                mediaId = virtualMediaId,
                stationName = mix.displayName,
                seriesIndex = seriesIndex,
                tracksWithClips = entries,
                iconUri = iconUri
            )
        }

        fun forAmbientCollection(
            stationGroupId: String,
            virtualMediaId: String,
            seriesIndex: Rpf9SeriesIndex,
            collection: Rpf9AmbientCollectionEntry
        ): Rpf9CollectionTracklistStation {
            val entries = ArrayList<Pair<TracklistTrack, Rpf9ClipEntry>>(collection.clips.size)
            val seenIds = HashSet<String>()
            for ((idx, clip) in collection.clips.withIndex()) {
                val id = clip.clipTrackId()
                if (!seenIds.add(id.lowercase(Locale.ROOT))) continue
                val clipTrackIds = buildList {
                    if (clip.primaryTrackId > 1 && clip.primaryTrackId != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) {
                        add(clip.primaryTrackId)
                    }
                    for (m in clip.trackMarkers) {
                        if (m.trackId > 1 && m.trackId != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) {
                            add(m.trackId)
                        }
                    }
                }
                val venueOverride = Rpf9VenueLabelRepository.resolveTrackMeta(
                    trackIds = clipTrackIds,
                    containerHash29 = clip.containerHash29,
                    collectionId = collection.collectionId,
                    collectionDisplayName = collection.displayName,
                    clipNumber1Based = idx + 1
                )
                val resolved = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, collection.displayName)
                val hasRealTitle = resolved.title.isNotBlank() && resolved.title != collection.displayName
                val title = when {
                    venueOverride != null && venueOverride.title.isNotBlank() -> venueOverride.title
                    hasRealTitle -> resolved.title
                    collection.clips.size == 1 -> collection.displayName
                    else -> "${collection.displayName} — Track ${idx + 1}"
                }
                val hasRealArtist = resolved.artist.isNotBlank() && resolved.artist != collection.displayName
                val artist = when {
                    venueOverride != null && venueOverride.artist.isNotBlank() -> venueOverride.artist
                    hasRealArtist -> resolved.artist
                    else -> "Ambient & Venue"
                }
                entries.add(
                    TracklistTrack(
                        id = id,
                        title = title,
                        artist = artist,
                        stationName = collection.displayName,
                        maxYear = Rpf9MetadataRepository.ERA_MAX_YEAR,
                        skipAlbumArt = true
                    ) to clip
                )
            }

            return Rpf9CollectionTracklistStation(
                stationGroupId = stationGroupId,
                mediaId = virtualMediaId,
                stationName = collection.displayName,
                seriesIndex = seriesIndex,
                tracksWithClips = entries,
                iconUri = null
            )
        }

        fun totalTrackCountForMix(mix: Rpf9MixEntry): Int =
            mix.clips.size + mix.unmixedClips.size
    }
}
