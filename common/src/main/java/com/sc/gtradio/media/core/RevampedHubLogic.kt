package com.sc.gtradio.media.core

import java.util.Random

/**
 * Pure, JVM-testable logic backing the GTRadio Revamped 3-tab hub:
 * - Default built-in UI skin resolution (`"revamped"`)
 * - Time-of-day greeting buckets for the Home header
 * - Deterministic offline discovery sampler spreading picks across all installed series
 * - Duration and count formatting helpers
 */
object RevampedHubLogic {

    const val DEFAULT_BUILT_IN_SKIN_VALUE = "revamped"
    const val SKIN_VALUE_REVAMPED = "revamped"
    const val SKIN_VALUE_MODERN_HEAD_UNIT = "modern_head_unit"
    const val SKIN_VALUE_CLASSIC = "classic"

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

    fun formatStationSubtitle(genre: String?, djHost: String?): String {
        val g = genre?.trim().orEmpty()
        val h = djHost?.trim().orEmpty()
        return when {
            g.isNotEmpty() && h.isNotEmpty() -> "$g • $h"
            g.isNotEmpty() -> g
            h.isNotEmpty() -> h
            else -> "Radio Station"
        }
    }

    fun formatMusicStationTrackSubtitle(genre: String?, trackCount: Int): String {
        val g = genre?.trim().orEmpty()
        val countLabel = if (trackCount == 1) "1 Track" else "$trackCount Tracks"
        return if (g.isNotEmpty()) "$g • $countLabel" else countLabel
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
}
