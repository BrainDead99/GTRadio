package com.sc.gtradio.media.core

import java.io.File
import java.util.Random

data class OfflineStorageStats(
    val albumArtBytes: Long,
    val gen4IconsBytes: Long,
    val decodedAndIndexBytes: Long
) {
    val totalBytes: Long
        get() = albumArtBytes + gen4IconsBytes + decodedAndIndexBytes
}

data class LiveOnAirTrackSlot(
    val title: String,
    val artistOrHost: String
)

data class LiveOnAirBadgeState(
    val isLiveProgramContent: Boolean,
    val primaryLine: String = "",
    val secondaryLine: String = "",
    val offsetMs: Long = 0L
) {
    val isExpanded: Boolean
        get() = isLiveProgramContent && primaryLine.isNotBlank()
}

/**
 * Pure, JVM-testable logic backing the GTRadio Revamped 3-tab hub:
 * - Default built-in UI skin resolution (`"revamped"`)
 * - Time-of-day greeting buckets for the Home header
 * - Deterministic offline discovery sampler spreading picks across all installed series
 * - Balanced 2x2 Featured Shows & Podcasts selector (2 Talk + 2 Podcasts with graceful fill)
 * - Deterministic zero-IO live broadcast clock for 3-line Tune In Now `On Air` badges
 * - Offline storage breakdown accounting matching `GTRadioLogger` Diagnostic Report
 * - Duration and count formatting helpers
 */
object RevampedHubLogic {

    const val DEFAULT_BUILT_IN_SKIN_VALUE = "revamped"
    const val SKIN_VALUE_REVAMPED = "revamped"
    const val SKIN_VALUE_MODERN_HEAD_UNIT = "modern_head_unit"
    const val SKIN_VALUE_CLASSIC = "classic"

    const val HEADER_GREETING_DURATION_MS = 6_500L
    const val HEADER_BRAND_DURATION_MS = 5_500L
    const val HEADER_TRANSITION_MS = 450L

    private val EPISODIC_SUFFIX_REGEX = Regex("""\s*\(episodic\)\s*$""", RegexOption.IGNORE_CASE)
    private val SERIES_MODE_TAG_REGEX = Regex("""\s*\((complete|unified|smart\s+split)\)\s*$""", RegexOption.IGNORE_CASE)
    private val SYNC_NON_ALNUM_REGEX = Regex("""[^a-z0-9]+""")

    /**
     * Strips trailing `(Episodic)` suffixes from Smart-Split station/show titles so the clean
     * display name fits cleanly on tall 2-column cards while returning `isEpisodic = true` for
     * the top-left `EPISODIC` corner pill.
     */
    fun parseEpisodicStationTitle(rawTitle: String): Pair<String, Boolean> {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) return "" to false
        val isEpisodic = EPISODIC_SUFFIX_REGEX.containsMatchIn(trimmed)
        val clean = if (isEpisodic) {
            EPISODIC_SUFFIX_REGEX.replace(trimmed, "").trim()
        } else {
            trimmed
        }
        return (clean.ifEmpty { trimmed }) to isEpisodic
    }

    /**
     * Extracts trailing series mode tags like `(Complete)` or `(Unified)` out of a Series
     * Drill-Down title so the header line never clips and the tag displays cleanly in the subtitle.
     */
    fun parseSeriesHeaderTitleAndTag(rawTitle: String): Pair<String, String> {
        val trimmed = rawTitle.trim()
        if (trimmed.isEmpty()) return "" to ""
        val match = SERIES_MODE_TAG_REGEX.find(trimmed) ?: return trimmed to ""
        val tagRaw = match.groupValues.getOrNull(1)?.trim().orEmpty()
        val cleanTitle = trimmed.substring(0, match.range.first).trim().ifEmpty { trimmed }
        val formattedTag = formatGenreTitleCase(tagRaw)
        return cleanTitle to formattedTag
    }

    private fun normalizeSyncToken(raw: String?): String {
        val s = raw?.trim()?.lowercase(java.util.Locale.ROOT).orEmpty()
        if (s.isEmpty()) return ""
        return SYNC_NON_ALNUM_REGEX.replace(s, "")
    }

    /**
     * Matches a live station's discrete track against a `Tune In Now` Sync-on-Tune hint.
     */
    fun matchesSyncTrackHint(
        candidateTitle: String?,
        candidateArtist: String?,
        hintTitle: String?,
        hintArtist: String?
    ): Boolean {
        val normHintTitle = normalizeSyncToken(hintTitle)
        if (normHintTitle.isEmpty()) return false
        val normCandTitle = normalizeSyncToken(candidateTitle)
        if (normCandTitle.isEmpty()) return false
        val titleMatches = normCandTitle == normHintTitle ||
            (normHintTitle.length >= 4 && normCandTitle.contains(normHintTitle)) ||
            (normCandTitle.length >= 4 && normHintTitle.contains(normCandTitle))
        if (!titleMatches) return false

        val normHintArtist = normalizeSyncToken(hintArtist)
        val normCandArtist = normalizeSyncToken(candidateArtist)
        if (normHintArtist.isEmpty() || normCandArtist.isEmpty()) return true
        return normCandArtist == normHintArtist ||
            normCandArtist.contains(normHintArtist) ||
            normHintArtist.contains(normCandArtist)
    }

    /**
     * Clamps a Sync-on-Tune playback offset safely within [trackDurationMs] so a tapped live
     * card never starts at the final seconds of a track or beyond its duration.
     */
    fun clampSyncOffsetMs(requestedOffsetMs: Long, trackDurationMs: Long): Long {
        if (requestedOffsetMs < 1_000L || trackDurationMs <= 20_000L) return 0L
        val maxSafe = (trackDurationMs - 15_000L).coerceAtLeast(0L)
        return requestedOffsetMs.coerceAtMost(maxSafe)
    }

    fun resolveSkinPrefValue(rawPref: String?): String {
        return when (rawPref) {
            SKIN_VALUE_REVAMPED,
            SKIN_VALUE_MODERN_HEAD_UNIT,
            SKIN_VALUE_CLASSIC -> rawPref
            else -> DEFAULT_BUILT_IN_SKIN_VALUE
        }
    }

    fun greetingForHourOfDay(hour24: Int): String {
        val h = ((hour24 % 24) + 24) % 24
        return when (h) {
            in 5..11 -> "Good morning"
            in 12..16 -> "Good afternoon"
            in 17..20 -> "Good evening"
            else -> "Good night"
        }
    }

    /**
     * Deterministically samples up to [count] distinct items across [buckets] (e.g., stations or
     * shows grouped by installed series), spreading picks round-robin across non-empty series
     * before drawing additional entries from larger series.
     */
    fun <T> sampleAcrossSeries(
        buckets: List<List<T>>,
        count: Int,
        seed: Long,
        keySelector: (T) -> String
    ): List<T> {
        if (count <= 0 || buckets.isEmpty()) return emptyList()
        val rng = Random(seed)

        val shuffledBuckets = buckets
            .mapNotNull { list ->
                if (list.isEmpty()) {
                    null
                } else {
                    val copy = ArrayList<T>(list.size)
                    copy.addAll(list)
                    shuffleWith(copy, rng)
                    copy
                }
            }
            .toMutableList()

        if (shuffledBuckets.isEmpty()) return emptyList()
        shuffleWith(shuffledBuckets, rng)

        val result = ArrayList<T>(count)
        val seenKeys = HashSet<String>(count * 2)
        val cursors = IntArray(shuffledBuckets.size)

        var progressed = true
        while (result.size < count && progressed) {
            progressed = false
            for (bIdx in shuffledBuckets.indices) {
                if (result.size >= count) break
                val bucket = shuffledBuckets[bIdx]
                var c = cursors[bIdx]
                while (c < bucket.size) {
                    val candidate = bucket[c++]
                    val key = keySelector(candidate)
                    if (seenKeys.add(key)) {
                        result.add(candidate)
                        progressed = true
                        break
                    }
                }
                cursors[bIdx] = c
            }
        }
        return result
    }

    private fun <T> shuffleWith(list: MutableList<T>, rng: Random) {
        for (i in list.size - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = list[i]
            list[i] = list[j]
            list[j] = tmp
        }
    }

    private val UPPERCASE_ACRONYMS = setOf(
        "DJ", "FM", "AM", "UK", "US", "EDM", "IDM", "AOR", "MP3", "R&B", "D&B", "NYC"
    )
    private val LOWERCASE_JOINERS = setOf("and", "of", "the", "in", "on", "to", "for", "a", "an")

    /**
     * Converts raw ALL-CAPS or slash-separated genre metadata (e.g. `RARE GROOVE / FUNK`,
     * `HIP-HOP / R&B`, `UK GARAGE / EDM`) into crisp editorial Title Case (`Rare Groove • Funk`,
     * `Hip-Hop • R&B`, `UK Garage • EDM`).
     */
    fun formatGenreTitleCase(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val segments = trimmed.split('/', '|', '•')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (segments.isEmpty()) return ""

        val formatted = segments.map { seg ->
            val words = seg.split(Regex("""\s+""")).filter { it.isNotEmpty() }
            words.mapIndexed { wordIdx, word ->
                formatTitleCaseWord(word, isFirstWord = (wordIdx == 0))
            }.joinToString(" ")
        }
        return formatted.joinToString(" • ")
    }

    private fun formatTitleCaseWord(rawWord: String, isFirstWord: Boolean): String {
        val upper = rawWord.uppercase(java.util.Locale.ROOT)
        if (upper in UPPERCASE_ACRONYMS) return upper
        if (rawWord.contains('-')) {
            return rawWord.split('-').mapIndexed { idx, part ->
                if (part.isEmpty()) "" else formatTitleCaseWord(part, isFirstWord = (idx == 0 && isFirstWord) || idx > 0)
            }.joinToString("-")
        }
        if (rawWord.contains('&')) {
            val upperAmp = rawWord.uppercase(java.util.Locale.ROOT)
            if (upperAmp in UPPERCASE_ACRONYMS) return upperAmp
            return rawWord.split('&').joinToString("&") { part ->
                if (part.isEmpty()) "" else formatTitleCaseWord(part, isFirstWord = true)
            }
        }
        // Preserve decade tokens like 70s, 80s, 90s, 2000s
        if (Regex("""^\d{2,4}[sS]$""").matches(rawWord)) {
            return rawWord.lowercase(java.util.Locale.ROOT)
        }
        val lower = rawWord.lowercase(java.util.Locale.ROOT)
        if (!isFirstWord && lower in LOWERCASE_JOINERS) {
            return lower
        }
        val firstAlphaIdx = lower.indexOfFirst { it.isLetter() }
        if (firstAlphaIdx < 0) return lower
        return lower.substring(0, firstAlphaIdx) +
            lower[firstAlphaIdx].uppercaseChar() +
            lower.substring(firstAlphaIdx + 1)
    }

    fun formatHostLine(djHost: String?, isTalkStation: Boolean = false): String {
        val clean = djHost?.trim().orEmpty()
        if (clean.isEmpty()) {
            return if (isTalkStation) "Talk • On Air" else "Hosted • Live Mix"
        }
        val lower = clean.lowercase(java.util.Locale.ROOT)
        if (lower.startsWith("dj ") ||
            lower.startsWith("dj•") ||
            lower.startsWith("dj •") ||
            lower.startsWith("host:") ||
            lower.startsWith("host•") ||
            lower.startsWith("host •") ||
            lower.startsWith("hosted •")
        ) {
            return clean
        }
        val prefix = if (isTalkStation) "Host" else "DJ"
        return "$prefix • $clean"
    }

    fun formatStationSubtitle(genre: String?, djHost: String?): String {
        val g = formatGenreTitleCase(genre)
        val h = djHost?.trim().orEmpty()
        return when {
            g.isNotEmpty() && h.isNotEmpty() -> "$g • $h"
            g.isNotEmpty() -> g
            h.isNotEmpty() -> h
            else -> "Radio Station"
        }
    }

    fun formatMusicStationTrackSubtitle(genre: String?, trackCount: Int): String {
        val g = formatGenreTitleCase(genre)
        val countLabel = if (trackCount == 1) "1 Track" else "$trackCount Tracks"
        return if (g.isNotEmpty()) "$g • $countLabel" else countLabel
    }

    /**
     * Formats the Tracklist Music series header count strictly from [musicStationCount]
     * (excluding virtual ambient/venue/mix collections). Falls back to a `Collection(s)` label
     * only if a series contains virtual collections with zero music stations.
     */
    fun formatTracklistMusicStationCountLabel(
        musicStationCount: Int,
        collectionCount: Int = 0
    ): String {
        val safeStations = musicStationCount.coerceAtLeast(0)
        val safeCollections = collectionCount.coerceAtLeast(0)
        return when {
            safeStations > 0 -> if (safeStations == 1) "1 Station" else "$safeStations Stations"
            safeCollections > 0 -> if (safeCollections == 1) "1 Collection" else "$safeCollections Collections"
            else -> "0 Stations"
        }
    }

    /**
     * Formats the Tracklist Music Series Drill-Down subtitle keeping music stations strictly
     * separate from virtual club mix / ambient / venue collections.
     */
    fun formatTracklistMusicDrillDownSubtitle(
        tagPrefix: String,
        musicStationCount: Int,
        collectionCount: Int
    ): String {
        val safeStations = musicStationCount.coerceAtLeast(0)
        val safeCollections = collectionCount.coerceAtLeast(0)
        val parts = ArrayList<String>(3)
        parts.add("${tagPrefix}Tracklist")
        if (safeStations > 0) {
            parts.add(if (safeStations == 1) "1 Station" else "$safeStations Stations")
        }
        if (safeCollections > 0) {
            parts.add(if (safeCollections == 1) "1 Collection" else "$safeCollections Collections")
        }
        if (safeStations == 0 && safeCollections == 0) {
            parts.add("0 Stations")
        }
        return parts.joinToString(" • ")
    }

    fun formatShowCardSubtitle(
        isPodcast: Boolean,
        networkLabel: String?,
        episodeCount: Int,
        totalDurationSec: Int = 0,
        includeRuntime: Boolean = false
    ): String {
        val epLabel = if (episodeCount == 1) "1 Ep" else "$episodeCount Eps"
        if (includeRuntime && totalDurationSec > 0) {
            val mins = ((totalDurationSec + 30) / 60).coerceAtLeast(1)
            return "$epLabel • ${mins}m"
        }
        val prefix = if (isPodcast) {
            "Podcast"
        } else {
            networkLabel?.trim()?.takeIf { it.isNotEmpty() } ?: "Talk Radio"
        }
        return "$prefix • $epLabel"
    }

    /**
     * Formats the Revamped Mini-Player subtitle:
     * - Live Radio: `<Station Name> • On Air` (unchanged)
     * - Tracklist Music: `<Artist> • Tracklist` (falls back to station name if artist is blank)
     * - Tracklist Talk Radio / Podcast: `<Host> • Tracklist` (falls back to show/station name if host is blank)
     */
    fun formatMiniPlayerSubtitle(
        isTracklist: Boolean,
        isTalkOrPodcast: Boolean,
        artist: String?,
        host: String?,
        showTitle: String?,
        stationName: String?
    ): String {
        val cleanStation = stationName?.trim().orEmpty()
        if (!isTracklist) {
            return if (cleanStation.isNotEmpty()) "$cleanStation • On Air" else "On Air"
        }
        val primary = if (isTalkOrPodcast) {
            host?.trim()?.takeIf { it.isNotEmpty() }
                ?: artist?.trim()?.takeIf { it.isNotEmpty() && !it.equals(cleanStation, ignoreCase = true) }
                ?: showTitle?.trim()?.takeIf { it.isNotEmpty() }
                ?: cleanStation
        } else {
            artist?.trim()?.takeIf { it.isNotEmpty() }
                ?: cleanStation
        }
        return if (primary.isNotEmpty()) "$primary • Tracklist" else "Tracklist"
    }

    fun formatDurationMmSs(durationMs: Long): String {
        if (durationMs <= 0L) return "0:00"
        val totalSec = durationMs / 1000L
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return "$mins:${secs.toString().padStart(2, '0')}"
    }

    fun formatTotalRuntimeMinutes(totalDurationSec: Int): String {
        if (totalDurationSec <= 0) return ""
        val totalMins = ((totalDurationSec + 30) / 60).coerceAtLeast(1)
        val hours = totalMins / 60
        val remMins = totalMins % 60
        return when {
            hours > 0 && remMins > 0 -> "${hours}h ${remMins}m"
            hours > 0 -> "${hours}h"
            else -> "${totalMins}m"
        }
    }

    /**
     * Selects up to [targetCount] featured shows (default 4 for Home's 2x2 grid), aiming for
     * 2 Talk Radio + 2 Podcasts when available and gracefully filling remaining slots from the
     * other category if one type is sparse or absent.
     */
    fun <T> selectFeaturedShowsGrid(
        talkShowBuckets: List<List<T>>,
        podcastBuckets: List<List<T>>,
        targetCount: Int = 4,
        seed: Long,
        keySelector: (T) -> String
    ): List<T> {
        if (targetCount <= 0) return emptyList()
        val half = targetCount / 2
        val talkAll = sampleAcrossSeries(talkShowBuckets, targetCount, seed xor 0x13579BDF1L, keySelector)
        val podAll = sampleAcrossSeries(podcastBuckets, targetCount, seed xor 0x2468ACE02L, keySelector)

        val pickedTalk = talkAll.take(half).toMutableList()
        val pickedPod = podAll.take(targetCount - half).toMutableList()

        // Gracefully fill shortages from the other category
        val seen = HashSet<String>(targetCount * 2)
        pickedTalk.forEach { seen.add(keySelector(it)) }
        pickedPod.forEach { seen.add(keySelector(it)) }

        if (pickedTalk.size + pickedPod.size < targetCount) {
            for (cand in podAll.drop(pickedPod.size)) {
                if (pickedTalk.size + pickedPod.size >= targetCount) break
                if (seen.add(keySelector(cand))) pickedPod.add(cand)
            }
        }
        if (pickedTalk.size + pickedPod.size < targetCount) {
            for (cand in talkAll.drop(pickedTalk.size)) {
                if (pickedTalk.size + pickedPod.size >= targetCount) break
                if (seen.add(keySelector(cand))) pickedTalk.add(cand)
            }
        }

        // Interleave Talk + Podcast so Row 1 and Row 2 showcase variety when both exist
        val out = ArrayList<T>(targetCount)
        var ti = 0
        var pi = 0
        while (out.size < targetCount && (ti < pickedTalk.size || pi < pickedPod.size)) {
            if (ti < pickedTalk.size) out.add(pickedTalk[ti++])
            if (out.size < targetCount && pi < pickedPod.size) out.add(pickedPod[pi++])
        }
        return out
    }

    /**
     * Zero-IO deterministic live broadcast clock for `Tune In Now` 3-line `On Air` pills.
     * Simulates realistic song/show slots (~195s music / ~420s talk) interleaved with periodic
     * ~26s breaks (ads/DJ/IDs) where the pill cleanly collapses back to 1-line `(Icon) On Air`.
     */
    fun computeDeterministicOnAirState(
        stationId: String,
        catalog: List<LiveOnAirTrackSlot>,
        epochMs: Long,
        isTalkStation: Boolean = false
    ): LiveOnAirBadgeState {
        if (catalog.isEmpty()) return LiveOnAirBadgeState(isLiveProgramContent = false)
        val programMs = if (isTalkStation) 420_000L else 195_000L
        val breakMs = 26_000L
        val blockMs = programMs + breakMs

        // Per-station phase offset so all 4 cards transition at staggered, realistic moments
        val stationHash = splitMix64(stationId.hashCode().toLong() * -0x61C8864680B583EBL)
        val phaseOffsetMs = Math.floorMod(stationHash, blockMs)
        val shifted = (epochMs.coerceAtLeast(0L) + phaseOffsetMs)
        val slotIndex = shifted / blockMs
        val posInBlock = shifted % blockMs

        // Every 2nd slot ends with a ~26s DJ/Ad/ID break where the badge collapses to 1-line On Air
        val hasBreakThisSlot = (Math.floorMod(slotIndex + stationHash, 2L) == 0L)
        if (hasBreakThisSlot && posInBlock >= programMs) {
            return LiveOnAirBadgeState(isLiveProgramContent = false)
        }

        val pickHash = splitMix64(stationHash xor (slotIndex * -0x40A7B892E31B1A47L))
        val idx = Math.floorMod(pickHash, catalog.size.toLong()).toInt()
        val chosen = catalog[idx]
        if (chosen.title.isBlank()) {
            return LiveOnAirBadgeState(isLiveProgramContent = false)
        }
        val offsetMs = posInBlock.coerceIn(0L, (programMs - 15_000L).coerceAtLeast(0L))
        return LiveOnAirBadgeState(
            isLiveProgramContent = true,
            primaryLine = chosen.title.trim(),
            secondaryLine = chosen.artistOrHost.trim(),
            offsetMs = offsetMs
        )
    }

    private fun splitMix64(zIn: Long): Long {
        var z = zIn + -0x61c8864680b583ebL
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644f55e5cbfL
        return z xor (z ushr 31)
    }

    /**
     * Accurately computes Revamped Settings offline storage breakdown, matching `GTRadioLogger`'s
     * Diagnostic Report (`era_album_art`, all `filesDir/rpf9_icons_*` directories, and decoded
     * audio/index caches).
     */
    fun computeOfflineStorageStats(filesDir: File, cacheDir: File): OfflineStorageStats {
        val artBytes = folderSizeBytes(File(filesDir, "era_album_art"))

        // Tally all `rpf9_icons_*` directories in filesDir (matching Rpf9TtpfIconLoader.getCacheStats)
        // plus any legacy `cacheDir/rpf9_icons` directory if present.
        var iconBytes = 0L
        if (filesDir.isDirectory) {
            filesDir.listFiles { f -> f.isDirectory && f.name.startsWith("rpf9_icons_") }?.forEach { dir ->
                iconBytes += folderSizeBytes(dir)
            }
        }
        val legacyCacheIconDir = File(cacheDir, "rpf9_icons")
        val legacyCacheIconBytes = folderSizeBytes(legacyCacheIconDir)
        iconBytes += legacyCacheIconBytes

        // Decoded audio streams live under cacheDir; binary index/catalog caches live under filesDir.
        val cacheTotal = folderSizeBytes(cacheDir)
        var indexFilesBytes = fileBytes(File(filesDir, "album_hints_cache.bin")) +
            fileBytes(File(filesDir, "library_index_cache.bin")) +
            fileBytes(File(filesDir, "dynamic_theme_cache.json"))
        if (filesDir.isDirectory) {
            filesDir.listFiles { f ->
                f.isFile && f.name.startsWith("tracklist_catalog_") && f.name.endsWith(".bin")
            }?.forEach { f ->
                indexFilesBytes += f.length()
            }
        }
        val decodedBytes = (cacheTotal - legacyCacheIconBytes).coerceAtLeast(0L) + indexFilesBytes

        return OfflineStorageStats(
            albumArtBytes = artBytes,
            gen4IconsBytes = iconBytes,
            decodedAndIndexBytes = decodedBytes
        )
    }

    private fun folderSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = cur.listFiles() ?: continue
            for (c in children) {
                if (c.isDirectory) stack.add(c) else sum += c.length()
            }
        }
        return sum
    }

    private fun fileBytes(f: File): Long = if (f.isFile) f.length() else 0L
}
