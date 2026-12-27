package com.sc.gtradio.media.rpf9

import android.content.Context
import com.sc.gtradio.common.GTRadioLogger
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

data class Rpf9VenueLabel(
    val key: String,
    val displayTitle: String,
    val groupCategory: String
)

data class Rpf9VenueTrackMeta(
    val title: String,
    val artist: String
)

/**
 * Loads bundled `metadata/rpf9_venue_labels.tsv` and `metadata/rpf9_venue_tracks.tsv`, resolving:
 * - human-readable Ambient & Venue collection display labels by pack short name, `cid=16` station
 *   hash (`0xXXXXXXXX`), or `0xBD` TrackID (`tid:<id>`), and
 * - per-clip Ambient & Venue `(title, artist)` metadata by TrackID (`tid:<id>`), `h29` hex hash
 *   (`h29:0xXXXXXXXX`), or numbered collection template (`collection:<id>`).
 */
object Rpf9VenueLabelRepository {
    private const val ASSET_PATH = "metadata/rpf9_venue_labels.tsv"
    private const val TRACKS_ASSET_PATH = "metadata/rpf9_venue_tracks.tsv"

    @Volatile
    private var loaded = false
    private val entries = HashMap<String, Rpf9VenueLabel>(96)
    private val trackEntries = HashMap<String, Rpf9VenueTrackMeta>(64)

    @Synchronized
    fun ensureLoaded(context: Context) {
        if (loaded && entries.isNotEmpty() && trackEntries.isNotEmpty()) return
        loaded = true
        try {
            context.applicationContext.assets.open(ASSET_PATH).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.readLine() // skip header
                    while (true) {
                        val line = reader.readLine() ?: break
                        parseAndInsertLine(line)
                    }
                }
            }
        } catch (e: Exception) {
            GTRadioLogger.log("Rpf9VenueLabelRepository: Failed to load $ASSET_PATH", e)
        }
        try {
            context.applicationContext.assets.open(TRACKS_ASSET_PATH).use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.readLine() // skip header
                    while (true) {
                        val line = reader.readLine() ?: break
                        parseAndInsertTrackLine(line)
                    }
                }
            }
        } catch (e: Exception) {
            GTRadioLogger.log("Rpf9VenueLabelRepository: Failed to load $TRACKS_ASSET_PATH", e)
        }
    }

    @Synchronized
    internal fun loadLinesForTest(lines: Sequence<String>) {
        entries.clear()
        for (line in lines) {
            if (!line.startsWith("pack_or_station_key\t")) {
                parseAndInsertLine(line)
            }
        }
        loaded = true
    }

    @Synchronized
    internal fun loadTrackLinesForTest(lines: Sequence<String>) {
        trackEntries.clear()
        for (line in lines) {
            if (!line.startsWith("clip_key\t")) {
                parseAndInsertTrackLine(line)
            }
        }
        loaded = true
    }

    private fun parseAndInsertLine(line: String) {
        if (line.isBlank()) return
        val parts = line.split('\t')
        if (parts.size < 2) return
        val key = parts[0].trim().lowercase(Locale.ROOT)
        val title = parts[1].trim()
        val category = parts.getOrNull(2)?.trim().orEmpty().ifBlank { "venue" }
        if (key.isEmpty() || title.isEmpty()) return
        entries[key] = Rpf9VenueLabel(key, title, category)
    }

    private fun parseAndInsertTrackLine(line: String) {
        if (line.isBlank()) return
        val parts = line.split('\t')
        if (parts.size < 3) return
        val key = parts[0].trim().lowercase(Locale.ROOT)
        val title = parts[1].trim()
        val artist = parts[2].trim()
        if (key.isEmpty() || title.isEmpty()) return
        trackEntries[key] = Rpf9VenueTrackMeta(title = title, artist = artist)
    }

    fun resolveTrackByTrackId(trackId: Int): Rpf9VenueTrackMeta? {
        if (trackId <= 1 || trackId == Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) return null
        return trackEntries["tid:$trackId"]
    }

    fun resolveTrackByHash29(containerHash29: Int): Rpf9VenueTrackMeta? {
        val masked = containerHash29 and 0x1FFFFFFF
        val hexKey = String.format(Locale.ROOT, "h29:0x%08x", masked)
        return trackEntries[hexKey]
    }

    fun resolveTrackMeta(
        trackIds: Iterable<Int>,
        containerHash29: Int,
        collectionId: String?,
        collectionDisplayName: String?,
        clipNumber1Based: Int
    ): Rpf9VenueTrackMeta? {
        for (tid in trackIds) {
            resolveTrackByTrackId(tid)?.let { return it }
        }
        resolveTrackByHash29(containerHash29)?.let { return it }

        val colKeys = listOfNotNull(
            collectionId?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(".rpf")?.removePrefix("core.radiostation."),
            collectionDisplayName?.trim()?.lowercase(Locale.ROOT)
        )
        for (k in colKeys) {
            val tmpl = trackEntries["collection:$k"] ?: continue
            val formattedTitle = tmpl.title.replace("{n}", clipNumber1Based.toString())
            return Rpf9VenueTrackMeta(title = formattedTitle, artist = tmpl.artist)
        }
        return null
    }

    fun resolveByPackName(packName: String?): Rpf9VenueLabel? {
        if (packName.isNullOrBlank()) return null
        val shortName = packName.trim().lowercase(Locale.ROOT)
            .removeSuffix(".rpf")
            .removePrefix("core.radiostation.")
        return entries[shortName]
    }

    fun resolveByStationHash(stationHash: Int): Rpf9VenueLabel? {
        val hexKey = String.format(Locale.ROOT, "0x%08x", stationHash)
        return entries[hexKey]
    }

    fun resolveByTrackIds(trackIds: Iterable<Int>): Rpf9VenueLabel? {
        for (tid in trackIds) {
            if (tid > 1 && tid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) {
                entries["tid:$tid"]?.let { return it }
            }
        }
        return null
    }
}
