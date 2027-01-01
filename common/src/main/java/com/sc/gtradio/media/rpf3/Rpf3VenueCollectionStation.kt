package com.sc.gtradio.media.rpf3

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

data class Rpf3VenueTrackDef(
    val collectionId: String,
    val collectionTitle: String,
    val collectionSubtitle: String,
    val archiveRole: String,
    val entryName: String,
    val artist: String,
    val title: String
)

data class Rpf3VenueCollectionDef(
    val collectionId: String,
    val collectionTitle: String,
    val collectionSubtitle: String,
    val tracks: List<Rpf3VenueTrackDef>
)

data class Rpf3ResolvedVenueTrack(
    val trackId: String,
    val archiveRole: String,
    val entryName: String,
    val title: String,
    val artist: String,
    val collectionTitle: String
)

/**
 * Loads Gen3.1 non-radio venue and score collection metadata strictly from
 * `assets/metadata/rpf3_venue_collections.tsv`.
 */
object Rpf3VenueCatalog {

    private const val ASSET_PATH = "metadata/rpf3_venue_collections.tsv"

    const val ROLE_AMBIENT_STREAMS = "ambient_streams"
    const val ROLE_LOADING = "loading"
    const val ROLE_EP1_SFX = "ep1_sfx"
    const val ROLE_EP2_SFX = "ep2_sfx"

    @Volatile
    private var loadedCollections: List<Rpf3VenueCollectionDef> = emptyList()

    @Synchronized
    fun ensureLoaded(context: Context): List<Rpf3VenueCollectionDef> {
        if (loadedCollections.isNotEmpty()) return loadedCollections
        try {
            context.assets.open(ASSET_PATH).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    loadedCollections = parseTsv(reader.lineSequence())
                }
            }
            GTRadioLogger.log("Rpf3VenueCatalog: Loaded ${loadedCollections.size} venue collection(s)")
        } catch (e: Exception) {
            GTRadioLogger.log("Rpf3VenueCatalog: Failed loading $ASSET_PATH", e)
        }
        return loadedCollections
    }

    fun getCollections(context: Context): List<Rpf3VenueCollectionDef> = ensureLoaded(context)

    fun getCollectionById(context: Context, collectionId: String): Rpf3VenueCollectionDef? =
        ensureLoaded(context).firstOrNull { it.collectionId.equals(collectionId, ignoreCase = true) }

    internal fun parseTsv(lines: Sequence<String>): List<Rpf3VenueCollectionDef> {
        val grouped = LinkedHashMap<String, MutableList<Rpf3VenueTrackDef>>()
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
            val role = parts[3].trim().lowercase(Locale.ROOT)
            val entryName = parts[4].trim().uppercase(Locale.ROOT)
            val artist = parts[5].trim()
            val title = parts[6].trim()
            if (colId.isEmpty() || role.isEmpty() || entryName.isEmpty()) continue
            headersByCol.putIfAbsent(colId, colTitle to colSub)
            grouped.getOrPut(colId) { ArrayList() }.add(
                Rpf3VenueTrackDef(
                    collectionId = colId,
                    collectionTitle = colTitle,
                    collectionSubtitle = colSub,
                    archiveRole = role,
                    entryName = entryName,
                    artist = artist,
                    title = title
                )
            )
        }
        return grouped.map { (colId, trackList) ->
            val (cTitle, cSub) = headersByCol[colId] ?: (colId to "")
            Rpf3VenueCollectionDef(
                collectionId = colId,
                collectionTitle = cTitle,
                collectionSubtitle = cSub,
                tracks = trackList
            )
        }
    }

    /**
     * Builds the deduplicated `::`-free track ID `archiveRole|entryName` for a Gen3.1 venue track.
     * Distinct archive roles (`loading`, `ep1_sfx`, `ep2_sfx`) preserve identically named entries
     * such as `MENU_STREAMED` or `LOADING_TUNE` across Base, Episode 1, and Episode 2, while
     * repeated entries within the same role (e.g., Base vs. Episodic `ambient_streams`) deduplicate cleanly.
     */
    fun buildVenueTrackId(archiveRole: String, entryName: String): String =
        "${archiveRole.trim().lowercase(Locale.ROOT)}|${entryName.trim().uppercase(Locale.ROOT)}"

    /**
     * Pure JVM-testable resolver that selects available tracks for a collection given a map of
     * `archiveRole -> Set<entryNameUpper>` (with Base archives taking priority over Episodic
     * duplicates for shared roles like `ambient_streams` and `loading`).
     */
    internal fun planAvailableTracks(
        collectionDef: Rpf3VenueCollectionDef,
        availableEntriesByRole: Map<String, Set<String>>
    ): List<Rpf3ResolvedVenueTrack> {
        val out = ArrayList<Rpf3ResolvedVenueTrack>()
        val seenCompositeKeys = HashSet<String>()
        for (def in collectionDef.tracks) {
            val roleKey = def.archiveRole.lowercase(Locale.ROOT)
            val entryUpper = def.entryName.uppercase(Locale.ROOT)
            val available = availableEntriesByRole[roleKey] ?: continue
            if (entryUpper !in available) continue
            val trackId = buildVenueTrackId(roleKey, entryUpper)
            if (!seenCompositeKeys.add(trackId)) continue
            out.add(
                Rpf3ResolvedVenueTrack(
                    trackId = trackId,
                    archiveRole = roleKey,
                    entryName = entryUpper,
                    title = def.title,
                    artist = def.artist,
                    collectionTitle = collectionDef.collectionTitle
                )
            )
        }
        return out
    }
}

/**
 * Lightweight, Tracklist-only [TracklistCapableStation] for Gen3.1 non-radio venue, club,
 * loading, and score collections. Kept strictly off the live car-radio dial.
 */
@UnstableApi
class Rpf3VenueCollectionStation private constructor(
    override val stationGroupId: String,
    override val mediaId: String,
    override var stationName: String,
    val collectionSubtitle: String,
    private val resolvedTracks: List<Triple<TracklistTrack, Rpf3Archive, String>>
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

    private val trackItems: List<TracklistTrack> = resolvedTracks.map { it.first }
    private val trackById: Map<String, Triple<TracklistTrack, Rpf3Archive, String>> =
        resolvedTracks.associateBy { it.first.id.lowercase(Locale.ROOT) }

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
        val triple = trackById[trackId.lowercase(Locale.ROOT)] ?: resolvedTracks.firstOrNull()
        if (triple == null) {
            mainHandler.post { onTrackFinished() }
            return
        }
        val (track, archive, entryName) = triple
        archive.ensureIndexed()
        val streamIdx = if (archive.isMultiChannelEntry(entryName)) {
            archive.getOrBuildStreamIndex(entryName)
        } else {
            null
        }
        val uri: Uri? = if (streamIdx != null) {
            archive.buildStreamUri(streamIdx.entryName)
        } else {
            archive.materializeAudioUri(entryName)
        }
        if (uri == null) {
            GTRadioLogger.log("Rpf3VenueCollectionStation[$stationName]: Failed opening '$entryName' in ${archive.rpfName}")
            mainHandler.post { onTrackFinished() }
            return
        }
        val durationMs = streamIdx?.durationMs ?: archive.getEntryDurationMs(entryName) ?: 0L
        val channels = streamIdx?.outChannels ?: 2
        val sampleRate = streamIdx?.sampleRate ?: 32000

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
        private const val ERA_MAX_YEAR = 2009

        fun buildForCollection(
            stationGroupId: String,
            virtualMediaId: String,
            collectionDef: Rpf3VenueCollectionDef,
            archivesByRole: Map<String, Rpf3Archive?>
        ): Rpf3VenueCollectionStation? {
            val availableByRole = HashMap<String, Set<String>>()
            val liveArchives = HashMap<String, Rpf3Archive>()
            for ((role, archive) in archivesByRole) {
                if (archive == null) continue
                val roleKey = role.lowercase(Locale.ROOT)
                archive.ensureIndexed()
                val names = archive.getFileEntries()
                    .filter { !it.isWaveBank }
                    .mapTo(HashSet()) { it.name.uppercase(Locale.ROOT) }
                if (names.isNotEmpty()) {
                    availableByRole[roleKey] = names
                    liveArchives[roleKey] = archive
                }
            }
            if (availableByRole.isEmpty()) return null

            val planned = Rpf3VenueCatalog.planAvailableTracks(collectionDef, availableByRole)
            if (planned.isEmpty()) return null

            val resolved = ArrayList<Triple<TracklistTrack, Rpf3Archive, String>>(planned.size)
            for (item in planned) {
                val arch = liveArchives[item.archiveRole] ?: continue
                val track = TracklistTrack(
                    id = item.trackId,
                    title = item.title,
                    artist = item.artist,
                    stationName = collectionDef.collectionTitle,
                    maxYear = ERA_MAX_YEAR,
                    skipAlbumArt = false
                )
                resolved.add(Triple(track, arch, item.entryName))
            }
            if (resolved.isEmpty()) return null

            return Rpf3VenueCollectionStation(
                stationGroupId = stationGroupId,
                mediaId = virtualMediaId,
                stationName = collectionDef.collectionTitle,
                collectionSubtitle = collectionDef.collectionSubtitle,
                resolvedTracks = resolved
            )
        }
    }
}
