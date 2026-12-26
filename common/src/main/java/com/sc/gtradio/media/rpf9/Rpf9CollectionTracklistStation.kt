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
                val resolved = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, mix.displayName)
                val title = when {
                    isLongMix && (mix.clips.size > 1 || mix.unmixedClips.isNotEmpty()) ->
                        "${mix.displayName} (Continuous Mix)"
                    isLongMix -> mix.displayName
                    resolved.title.isNotBlank() && resolved.title != mix.displayName -> resolved.title
                    mix.clips.size == 1 && mix.unmixedClips.isEmpty() -> mix.displayName
                    else -> {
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
                        maxYear = Rpf9MetadataRepository.ERA_MAX_YEAR
                    ) to clip
                )
            }

            // 2. Standalone unmixed *_hidden edition tracks (sorted cleanly by title)
            if (mix.unmixedClips.isNotEmpty()) {
                val unmixedPairs = ArrayList<Pair<TracklistTrack, Rpf9ClipEntry>>(mix.unmixedClips.size)
                for ((idx, clip) in mix.unmixedClips.withIndex()) {
                    val id = clip.clipTrackId()
                    if (!seenIds.add(id.lowercase(Locale.ROOT))) continue
                    val resolved = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, mix.displayName)
                    val title = resolved.title.takeIf { it.isNotBlank() && it != mix.displayName }
                        ?: "Track ${idx + 1}"
                    unmixedPairs.add(
                        TracklistTrack(
                            id = id,
                            title = title,
                            artist = resolved.artist,
                            stationName = mix.displayName,
                            maxYear = Rpf9MetadataRepository.ERA_MAX_YEAR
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
                val resolved = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, collection.displayName)
                val title = when {
                    resolved.title.isNotBlank() && resolved.title != collection.displayName -> resolved.title
                    collection.clips.size == 1 -> collection.displayName
                    else -> "${collection.displayName} — Track ${idx + 1}"
                }
                val artist = if (resolved.artist.isNotBlank() && resolved.artist != collection.displayName) {
                    resolved.artist
                } else {
                    "Ambient & Venue"
                }
                entries.add(
                    TracklistTrack(
                        id = id,
                        title = title,
                        artist = artist,
                        stationName = collection.displayName,
                        maxYear = Rpf9MetadataRepository.ERA_MAX_YEAR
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
