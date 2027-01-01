package com.sc.gtradio.media.rpf7

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.GTRadioPlayer
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.TracklistCapableStation
import com.sc.gtradio.media.core.TracklistTrack
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

data class Rpf7VenueTrackDef(
    val collectionId: String,
    val collectionTitle: String,
    val collectionSubtitle: String,
    val subfolder: String,
    val stem: String,
    val artist: String,
    val title: String
)

data class Rpf7VenueCollectionDef(
    val collectionId: String,
    val collectionTitle: String,
    val collectionSubtitle: String,
    val tracks: List<Rpf7VenueTrackDef>
)

/**
 * Loads non-radio venue and bonus collection metadata strictly from
 * `assets/metadata/rpf7_venue_collections.tsv`.
 */
object Rpf7VenueCatalog {

    private const val ASSET_PATH = "metadata/rpf7_venue_collections.tsv"

    @Volatile
    private var loadedCollections: List<Rpf7VenueCollectionDef> = emptyList()

    @Synchronized
    fun ensureLoaded(context: Context): List<Rpf7VenueCollectionDef> {
        if (loadedCollections.isNotEmpty()) return loadedCollections
        try {
            context.assets.open(ASSET_PATH).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    loadedCollections = parseTsv(reader.lineSequence())
                }
            }
            GTRadioLogger.log("Rpf7VenueCatalog: Loaded ${loadedCollections.size} venue collection(s)")
        } catch (e: Exception) {
            GTRadioLogger.log("Rpf7VenueCatalog: Failed loading $ASSET_PATH", e)
        }
        return loadedCollections
    }

    fun getCollections(context: Context): List<Rpf7VenueCollectionDef> = ensureLoaded(context)

    fun getCollectionById(context: Context, collectionId: String): Rpf7VenueCollectionDef? =
        ensureLoaded(context).firstOrNull { it.collectionId.equals(collectionId, ignoreCase = true) }

    fun getAllowedStemsBySubfolder(context: Context): Map<String, Set<String>> {
        val map = LinkedHashMap<String, MutableSet<String>>()
        for (col in ensureLoaded(context)) {
            for (t in col.tracks) {
                val sf = t.subfolder.lowercase(Locale.ROOT)
                val set = map.getOrPut(sf) { LinkedHashSet() }
                set.add("${t.stem.lowercase(Locale.ROOT)}.awc")
            }
        }
        return map
    }

    internal fun parseTsv(lines: Sequence<String>): List<Rpf7VenueCollectionDef> {
        val grouped = LinkedHashMap<String, MutableList<Rpf7VenueTrackDef>>()
        val headersByCol = LinkedHashMap<String, Pair<String, String>>()
        var isFirst = true
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r', '\n')
            if (isFirst) {
                isFirst = false
                if (line.startsWith("collection_id\t", ignoreCase = true)) continue
            }
            if (line.isBlank()) continue
            val parts = line.split('\t')
            if (parts.size < 7) continue
            val colId = parts[0].trim()
            val colTitle = parts[1].trim()
            val colSub = parts[2].trim()
            val subfolder = parts[3].trim().lowercase(Locale.ROOT)
            val stem = parts[4].trim().lowercase(Locale.ROOT).removeSuffix(".awc")
            val artist = parts[5].trim()
            val title = parts[6].trim()
            if (colId.isEmpty() || subfolder.isEmpty() || stem.isEmpty()) continue
            headersByCol.putIfAbsent(colId, colTitle to colSub)
            grouped.getOrPut(colId) { ArrayList() }.add(
                Rpf7VenueTrackDef(
                    collectionId = colId,
                    collectionTitle = colTitle,
                    collectionSubtitle = colSub,
                    subfolder = subfolder,
                    stem = stem,
                    artist = artist,
                    title = title
                )
            )
        }
        return grouped.map { (colId, trackList) ->
            val (cTitle, cSub) = headersByCol[colId] ?: (colId to "")
            Rpf7VenueCollectionDef(
                collectionId = colId,
                collectionTitle = cTitle,
                collectionSubtitle = cSub,
                tracks = trackList
            )
        }
    }
}

/**
 * Lightweight, Tracklist-only [TracklistCapableStation] for Gen3.2/3.3 non-radio venue,
 * theme, and bonus audio collections. Kept strictly off the live car-radio dial.
 */
@UnstableApi
class Rpf7VenueCollectionStation private constructor(
    override val stationGroupId: String,
    override val mediaId: String,
    override var stationName: String,
    val collectionSubtitle: String,
    private val archive: Rpf7Archive,
    private val tracksWithEntries: List<Pair<TracklistTrack, String>>
) : TracklistCapableStation {

    override var onMetadataChanged: ((MediaMetadata) -> Unit)? = null
    override var adsEnabled: Boolean = false
    override var weatherChatterEnabled: Boolean = false
    override var newsReportsEnabled: Boolean = false

    private val mainHandler = Handler(Looper.getMainLooper())

    override val metadata: MediaMetadata = MediaMetadata.Builder()
        .setTitle(stationName)
        .setDisplayTitle(stationName)
        .setSubtitle(collectionSubtitle)
        .build()

    override val mediaItem: MediaItem = MediaItem.Builder()
        .setMediaId(mediaId)
        .setMediaMetadata(metadata)
        .build()

    private val trackItems: List<TracklistTrack> = tracksWithEntries.map { it.first }
    private val entryByTrackId: Map<String, Pair<TracklistTrack, String>> =
        tracksWithEntries.associateBy { it.first.id.lowercase(Locale.ROOT) }

    override fun play() {
        // Tracklist-only virtual collection; live car-radio dial playback is not used.
    }

    override fun stop() {
        stopCleanTrackPlayback()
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
        val pair = entryByTrackId[trackId.lowercase(Locale.ROOT)] ?: tracksWithEntries.firstOrNull()
        if (pair == null) {
            mainHandler.post { onTrackFinished() }
            return
        }
        val (track, entryName) = pair
        archive.ensureIndexed()
        val streamIdx = archive.getOrBuildStreamIndex(entryName)
        val uri: Uri? = if (streamIdx != null) {
            archive.buildStreamUri(streamIdx.entryName)
        } else {
            archive.materializeAudioUri(entryName)
        }
        if (uri == null) {
            GTRadioLogger.log("Rpf7VenueCollectionStation[$stationName]: Failed opening '$entryName'")
            mainHandler.post { onTrackFinished() }
            return
        }
        val durationMs = streamIdx?.durationMs ?: archive.getEntryDurationMs(entryName) ?: 0L
        val channels = streamIdx?.channels ?: 2
        val sampleRate = streamIdx?.sampleRate ?: 48000

        onMetadataReady(track.title, track.artist, stationName, track.maxYear)
        val startPlay = {
            player.djVoiceOverlayPlayer?.stopOverlay()
            player.resetMusicDuckGain()
            player.resetStationTrimGain()
            RadioTelemetryBridge.updateAudioFormat(channels, sampleRate)
            player.playCleanQueue(
                uris = listOf(uri),
                segmentDurationsMs = listOf(durationMs),
                onEnded = onTrackFinished
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startPlay()
        } else {
            mainHandler.post(startPlay)
        }
    }

    override fun stopCleanTrackPlayback() {
        // Queue cleanup handled by GTRadioPlayer.stopCleanQueue()
    }

    companion object {
        private const val ERA_MAX_YEAR = 2023

        fun buildForCollection(
            context: Context,
            stationGroupId: String,
            virtualMediaId: String,
            collectionDef: Rpf7VenueCollectionDef,
            venueArchive: Rpf7Archive
        ): Rpf7VenueCollectionStation? {
            venueArchive.ensureIndexed()
            val resolved = ArrayList<Pair<TracklistTrack, String>>()
            val seenStems = HashSet<String>()

            for (def in collectionDef.tracks) {
                val entryName = "${def.stem}.awc"
                val entry = venueArchive.getEntry(entryName) ?: continue
                if (!entry.isMultiChannel) continue
                val keyLower = entry.name.lowercase(Locale.ROOT)
                if (!seenStems.add(keyLower)) continue

                // Prefer authentic 0xBD TrackID metadata when available, falling back to TSV metadata
                var resolvedTitle = def.title
                var resolvedArtist = def.artist
                val markers = venueArchive.readTrackMarkers(entry.name)
                for (m in markers) {
                    val tidMeta = Rpf7MetadataRepository.getTrackById(m.trackId, context)
                    if (tidMeta != null) {
                        if (tidMeta.title.isNotBlank()) resolvedTitle = tidMeta.title
                        if (tidMeta.artist.isNotBlank()) resolvedArtist = tidMeta.artist
                        break
                    }
                }

                val track = TracklistTrack(
                    id = def.stem,
                    title = resolvedTitle,
                    artist = resolvedArtist,
                    stationName = collectionDef.collectionTitle,
                    maxYear = ERA_MAX_YEAR,
                    skipAlbumArt = false
                )
                resolved.add(track to entry.name)
            }

            if (resolved.isEmpty()) return null
            return Rpf7VenueCollectionStation(
                stationGroupId = stationGroupId,
                mediaId = virtualMediaId,
                stationName = collectionDef.collectionTitle,
                collectionSubtitle = collectionDef.collectionSubtitle,
                archive = venueArchive,
                tracksWithEntries = resolved
            )
        }
    }
}
