package com.sc.gtradio.media.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseR2HubLogicUnitTest {

    @Test
    fun defaultBuiltInSkinResolvesToRevampedWhilePreservingLegacySkins() {
        assertEquals("revamped", RevampedHubLogic.DEFAULT_BUILT_IN_SKIN_VALUE)
        assertEquals("revamped", RevampedHubLogic.resolveSkinPrefValue(null))
        assertEquals("revamped", RevampedHubLogic.resolveSkinPrefValue(""))
        assertEquals("revamped", RevampedHubLogic.resolveSkinPrefValue("unknown_value"))
        assertEquals("revamped", RevampedHubLogic.resolveSkinPrefValue("revamped"))
        assertEquals("modern_head_unit", RevampedHubLogic.resolveSkinPrefValue("modern_head_unit"))
        assertEquals("classic", RevampedHubLogic.resolveSkinPrefValue("classic"))
    }

    @Test
    fun greetingBucketsCoverAll24HoursCleanly() {
        for (h in 5..11) {
            assertEquals("Hour $h", "Good morning", RevampedHubLogic.greetingForHourOfDay(h))
        }
        for (h in 12..16) {
            assertEquals("Hour $h", "Good afternoon", RevampedHubLogic.greetingForHourOfDay(h))
        }
        for (h in 17..20) {
            assertEquals("Hour $h", "Good evening", RevampedHubLogic.greetingForHourOfDay(h))
        }
        for (h in listOf(21, 22, 23, 0, 1, 2, 3, 4)) {
            assertEquals("Hour $h", "Good night", RevampedHubLogic.greetingForHourOfDay(h))
        }
        // Negative / wrap-around safety
        assertEquals("Good night", RevampedHubLogic.greetingForHourOfDay(-1))
        assertEquals("Good morning", RevampedHubLogic.greetingForHourOfDay(29))
    }

    @Test
    fun offlineDiscoverySamplerSpreadsAcrossSeriesDeterministicallyWithZeroDuplicates() {
        val buckets = listOf(
            listOf("s1_a", "s1_b", "s1_c", "s1_d"),
            listOf("s2_a", "s2_b"),
            listOf("s3_a", "s3_b", "s3_c"),
            listOf("s4_a")
        )

        val run1 = RevampedHubLogic.sampleAcrossSeries(buckets, count = 4, seed = 42L) { it }
        val run2 = RevampedHubLogic.sampleAcrossSeries(buckets, count = 4, seed = 42L) { it }
        assertEquals("Sampler must be deterministic for a fixed seed", run1, run2)
        assertEquals(4, run1.size)
        assertEquals("All sampled entries must be distinct", 4, run1.toSet().size)

        // All 4 series buckets must be represented in a 4-item draw across 4 non-empty series
        val representedPrefixes = run1.map { it.substringBefore('_') }.toSet()
        assertEquals(setOf("s1", "s2", "s3", "s4"), representedPrefixes)

        // Deduplicates items sharing keys across buckets
        val dupBuckets = listOf(
            listOf("shared", "only_a"),
            listOf("shared", "only_b")
        )
        val deduped = RevampedHubLogic.sampleAcrossSeries(dupBuckets, count = 4, seed = 99L) { it }
        assertEquals(3, deduped.size)
        assertEquals(setOf("shared", "only_a", "only_b"), deduped.toSet())

        // Empty & zero-count safety
        assertTrue(RevampedHubLogic.sampleAcrossSeries(emptyList<List<String>>(), 4, 1L) { it }.isEmpty())
        assertTrue(RevampedHubLogic.sampleAcrossSeries(listOf(emptyList<String>(), emptyList()), 4, 1L) { it }.isEmpty())
        assertTrue(RevampedHubLogic.sampleAcrossSeries(buckets, 0, 1L) { it }.isEmpty())
    }

    @Test
    fun subtitleAndDurationFormattingHandlesBlankHostsAndSingularCounts() {
        assertEquals("Classic Rock • DJ Alpha", RevampedHubLogic.formatStationSubtitle("Classic Rock", "DJ Alpha"))
        assertEquals("Funk", RevampedHubLogic.formatStationSubtitle("Funk", ""))
        assertEquals("DJ Solo", RevampedHubLogic.formatStationSubtitle(null, "DJ Solo"))
        assertEquals("Radio Station", RevampedHubLogic.formatStationSubtitle("", ""))

        assertEquals("Synth Pop • 1 Track", RevampedHubLogic.formatMusicStationTrackSubtitle("Synth Pop", 1))
        assertEquals("Classic Rock • 17 Tracks", RevampedHubLogic.formatMusicStationTrackSubtitle("Classic Rock", 17))
        assertEquals("12 Tracks", RevampedHubLogic.formatMusicStationTrackSubtitle("", 12))

        assertEquals("Podcast • 5 Eps", RevampedHubLogic.formatShowCardSubtitle(true, "", 5))
        assertEquals("Talk Network • 1 Ep", RevampedHubLogic.formatShowCardSubtitle(false, "Talk Network", 1))
        assertEquals("5 Eps • 40m", RevampedHubLogic.formatShowCardSubtitle(true, "", 5, totalDurationSec = 2400, includeRuntime = true))

        assertEquals("0:00", RevampedHubLogic.formatDurationMmSs(0L))
        assertEquals("1:42", RevampedHubLogic.formatDurationMmSs(102_000L))
        assertEquals("12:05", RevampedHubLogic.formatDurationMmSs(725_000L))
        assertEquals("1h 5m", RevampedHubLogic.formatTotalRuntimeMinutes(3900))
        assertEquals("40m", RevampedHubLogic.formatTotalRuntimeMinutes(2400))
    }
}
