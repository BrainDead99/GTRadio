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

/**
 * Loads bundled `metadata/rpf9_venue_labels.tsv` and resolves human-readable Ambient & Venue
 * collection display labels by pack short name, `cid=16` station hash (`0xXXXXXXXX`), or
 * `0xBD` TrackID (`tid:<id>`), supporting intact, modular, and loose-file layouts identically.
 */
object Rpf9VenueLabelRepository {
    private const val ASSET_PATH = "metadata/rpf9_venue_labels.tsv"

    @Volatile
    private var loaded = false
    private val entries = HashMap<String, Rpf9VenueLabel>(96)

    @Synchronized
    fun ensureLoaded(context: Context) {
        if (loaded && entries.isNotEmpty()) return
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
