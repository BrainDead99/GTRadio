package com.sc.gtradio.media.core

import android.content.Context
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.TimeOfDayBucket
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale

data class StationInfoEntry(
    val stationKey: String,
    val genre: String,
    val djHost: String,
    val altSchedule: Map<String, String>
)

data class ResolvedStationInfo(
    val genre: String,
    val djHost: String
)

/**
 * Loads bundled `metadata/station_info.tsv` and resolves concise Genre + DJ/Host metadata
 * with case-insensitive normalized key matching and show/time-of-day schedule resolution.
 */
object StationInfoRepository {
    private const val ASSET_PATH = "metadata/station_info.tsv"

    @Volatile
    private var loaded = false
    private val entries = HashMap<String, StationInfoEntry>(192)
    private val strippedEntries = HashMap<String, StationInfoEntry>(192)

    private val frequencyStripRegex = Regex("""\b\d+(?:\.\d+)?\b""")
    private val nonAlnumRegex = Regex("""[^a-z0-9]+""")
    private val sepWordsRegex = Regex("""(?:\bfm\b|\bam\b|\bradio\b)""")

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
            GTRadioLogger.log("StationInfoRepository: Failed to load $ASSET_PATH", e)
        }
    }

    private fun parseAndInsertLine(line: String) {
        if (line.isBlank()) return
        val parts = line.split('\t')
        if (parts.size < 3) return
        val rawKey = parts[0].trim()
        val genre = parts[1].trim()
        val djHost = parts[2].trim()
        val rawSchedule = parts.getOrNull(3)?.trim().orEmpty()
        if (rawKey.isEmpty() || genre.isEmpty()) return

        val scheduleMap = parseSchedule(rawSchedule)
        val entry = StationInfoEntry(rawKey, genre, djHost, scheduleMap)

        val colonIdx = rawKey.indexOf(':')
        if (colonIdx > 0) {
            val prefix = rawKey.substring(0, colonIdx).lowercase(Locale.ROOT)
            val body = rawKey.substring(colonIdx + 1)
            val normBody = normalizeKey(body)
            entries["$prefix:$normBody"] = entry
            val strippedBody = stripFrequencyKey(body)
            if (strippedBody.isNotEmpty()) {
                strippedEntries.putIfAbsent("$prefix:$strippedBody", entry)
            }
        } else {
            val norm = normalizeKey(rawKey)
            entries[norm] = entry
            val noExt = rawKey.substringBeforeLast('.')
            if (noExt != rawKey) {
                entries.putIfAbsent(normalizeKey(noExt), entry)
            }
            val stripped = stripFrequencyKey(rawKey)
            if (stripped.isNotEmpty()) {
                strippedEntries.putIfAbsent(stripped, entry)
            }
        }
    }

    @Synchronized
    internal fun loadLinesForTest(lines: Sequence<String>) {
        entries.clear()
        strippedEntries.clear()
        for (line in lines) {
            if (!line.startsWith("station_key\t")) {
                parseAndInsertLine(line)
            }
        }
        loaded = true
    }

    fun lookup(
        context: Context,
        stationName: String?,
        era: SeriesEra? = null,
        seriesHint: String? = null,
        currentTrackTitle: String? = null,
        currentTrackArtist: String? = null,
        timeBucket: TimeOfDayBucket? = null,
        isTalkStation: Boolean = false,
        stationMediaId: String? = null,
        subEraHint: String? = null
    ): ResolvedStationInfo? {
        val rawName = stationName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        ensureLoaded(context)
        return lookupLoaded(
            rawName = rawName,
            era = era,
            seriesHint = seriesHint,
            currentTrackTitle = currentTrackTitle,
            currentTrackArtist = currentTrackArtist,
            timeBucket = timeBucket,
            isTalkStation = isTalkStation,
            stationMediaId = stationMediaId,
            subEraHint = subEraHint
        )
    }

    internal fun lookupLoaded(
        rawName: String,
        era: SeriesEra? = null,
        seriesHint: String? = null,
        currentTrackTitle: String? = null,
        currentTrackArtist: String? = null,
        timeBucket: TimeOfDayBucket? = null,
        isTalkStation: Boolean = false,
        stationMediaId: String? = null,
        subEraHint: String? = null
    ): ResolvedStationInfo? {
        val normName = normalizeKey(rawName)
        val strippedName = stripFrequencyKey(rawName)
        val strictRpf9 = isStrictRpf9Series(era, seriesHint, stationMediaId, subEraHint)
        val prefixes = if (strictRpf9) listOf("gen4_rpf9") else resolvePrefixes(era, seriesHint, subEraHint)

        val entry = findEntry(
            prefixes = prefixes,
            normName = normName,
            strippedName = strippedName,
            allowUnscopedFallback = !strictRpf9
        ) ?: return null
        val host = resolveHost(entry, currentTrackTitle, currentTrackArtist, timeBucket, isTalkStation)
        return ResolvedStationInfo(genre = entry.genre, djHost = host)
    }

    private fun isStrictRpf9Series(
        era: SeriesEra?,
        seriesHint: String?,
        stationMediaId: String?,
        subEraHint: String? = null
    ): Boolean {
        if (era == SeriesEra.GEN4_RPF9) return true
        if (subEraHint.equals("gen4_rpf9", ignoreCase = true)) return true
        if (stationMediaId != null && stationMediaId.startsWith("rpf9_", ignoreCase = true)) return true
        val hint = seriesHint?.uppercase(Locale.ROOT).orEmpty()
        if (hint.isNotEmpty()) {
            val tokens = nonAlnumRegex.split(hint.lowercase(Locale.ROOT))
            if (tokens.any { it == "rpf9" || it == "gen4" }) return true
        }
        return false
    }

    private fun findEntry(
        prefixes: List<String>,
        normName: String,
        strippedName: String,
        allowUnscopedFallback: Boolean
    ): StationInfoEntry? {
        for (prefix in prefixes) {
            entries["$prefix:$normName"]?.let { return it }
            if (strippedName.isNotEmpty()) {
                entries["$prefix:$strippedName"]?.let { return it }
                strippedEntries["$prefix:$strippedName"]?.let { return it }
            }
        }
        if (!allowUnscopedFallback) return null
        entries[normName]?.let { return it }
        if (strippedName.isNotEmpty()) {
            entries[strippedName]?.let { return it }
            strippedEntries[strippedName]?.let { return it }
        }
        return null
    }

    private fun resolveHost(
        entry: StationInfoEntry,
        trackTitle: String?,
        trackArtist: String?,
        timeBucket: TimeOfDayBucket?,
        isTalkStation: Boolean
    ): String {
        val schedule = entry.altSchedule
        if (schedule.isEmpty()) return entry.djHost

        val titleUpper = trackTitle?.uppercase(Locale.ROOT).orEmpty()
        val artistUpper = trackArtist?.uppercase(Locale.ROOT).orEmpty()
        if (titleUpper.isNotEmpty() || artistUpper.isNotEmpty()) {
            for ((token, host) in schedule) {
                if (isBucketKey(token)) continue
                if (titleUpper.contains(token) || artistUpper.contains(token)) {
                    return host
                }
            }
        }

        if (timeBucket != null) {
            schedule[timeBucket.name]?.let { return it }
        }
        if (isTalkStation && !trackArtist.isNullOrBlank()) {
            val cleaned = trackArtist.trim()
            val matchesTitle = !trackTitle.isNullOrBlank() && cleaned.equals(trackTitle.trim(), ignoreCase = true)
            val stationBody = entry.stationKey.substringAfter(':').replace('_', ' ').trim()
            val matchesStation = stationBody.isNotEmpty() && cleaned.equals(stationBody, ignoreCase = true)
            if (!matchesTitle && !matchesStation &&
                !cleaned.equals("WCTR", ignoreCase = true) &&
                !cleaned.equals("WCTR Talk Radio", ignoreCase = true)
            ) {
                return cleaned
            }
        }
        return entry.djHost
    }

    private fun isBucketKey(token: String): Boolean {
        return token == "MORNING" || token == "AFTERNOON" || token == "EVENING" || token == "NIGHT" || token == "GENERAL"
    }

    private fun parseSchedule(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in raw.split('|')) {
            val trimmed = pair.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) {
                // Support shorthand bare alternate host name (defaults to evening/night shift)
                map.putIfAbsent("EVENING", trimmed)
                map.putIfAbsent("NIGHT", trimmed)
                continue
            }
            val k = trimmed.substring(0, eq).trim().uppercase(Locale.ROOT)
            val v = trimmed.substring(eq + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                map[k] = v
            }
        }
        return map
    }

    private fun resolvePrefixes(era: SeriesEra?, seriesHint: String?, subEraHint: String? = null): List<String> {
        when (subEraHint?.trim()?.lowercase(Locale.ROOT)) {
            "gen1_2" -> return listOf("gen1_iii")
            "gen1_3" -> return listOf("gen1_lcs")
            "gen1_4" -> return listOf("gen1_vcs")
            "gen1_1" -> return emptyList()
            "gen2" -> return listOf("gen2")
            "gen3_rpf3_exp" -> return resolvePrefixes(SeriesEra.GEN3_RPF3, "EPISODES", null)
            "gen3_rpf3" -> return listOf("gen3_rpf3")
            "gen3_rpf7" -> return listOf("gen3_rpf7")
            "gen4_rpf9" -> return listOf("gen4_rpf9")
        }
        val hint = seriesHint?.uppercase(Locale.ROOT).orEmpty()
        return when (era) {
            SeriesEra.GEN2 -> listOf("gen2")
            SeriesEra.GEN3_RPF7 -> listOf("gen3_rpf7")
            SeriesEra.GEN4_RPF9 -> listOf("gen4_rpf9")
            SeriesEra.GEN3_RPF3 -> {
                val isEflc = hint.contains("EPISODES") ||
                    hint.contains("EFLC") ||
                    hint.contains("TLAD") ||
                    hint.contains("TBOGT")
                if (isEflc) listOf("gen3_eflc", "gen3_rpf3") else listOf("gen3_rpf3")
            }
            null -> {
                when {
                    hint.contains("VICE CITY STORIES") || hint.contains("VCS") -> listOf("gen1_vcs")
                    hint.contains("LIBERTY CITY STORIES") || hint.contains("LCS") -> listOf("gen1_lcs")
                    hint.contains("III") || hint.contains("3") -> listOf("gen1_iii")
                    else -> emptyList()
                }
            }
        }
    }

    private fun normalizeKey(raw: String): String {
        return nonAlnumRegex.replace(raw.lowercase(Locale.ROOT), "_").trim('_')
    }

    private fun stripFrequencyKey(raw: String): String {
        val noFreq = frequencyStripRegex.replace(raw.lowercase(Locale.ROOT), " ")
        val noTag = sepWordsRegex.replace(noFreq, " ")
        return nonAlnumRegex.replace(noTag, "_").trim('_')
    }
}
