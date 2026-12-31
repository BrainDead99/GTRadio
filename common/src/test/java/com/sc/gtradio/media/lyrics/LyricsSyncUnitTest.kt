package com.sc.gtradio.media.lyrics

import com.sc.gtradio.media.core.RadioSegmentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Pure JVM unit tests for Batch 4 (`LYRICS-SYNC-1`):
 * - LRC parsing (`[mm:ss.xx]`, `[mm:ss.xxx]`, multi-timestamp lines, `[offset:±ms]`, Enhanced LRC
 *   inline word tag stripping, metadata header ignoring).
 * - Binary search active-line resolution with positive, zero, and negative offsets.
 * - `shouldUseSyncedMode` duration-mismatch fallback, continuous-mix plain enforcement,
 *   instrumental handling, and manual-offset override.
 * - Strict `gen4_rpf9` pilot gating and non-music / opt-in OFF rejection in `isEligibleForLyrics`.
 * - `lyrics_offsets.tsv` atomic round-trip persistence.
 */
class LyricsSyncUnitTest {

    @Test
    fun parseLrc_handlesCentisMillisMultiTagsOffsetAndStripsEnhancedWordTags() {
        val sampleLrc = """
            [ar:Synthetic Artist]
            [ti:Synthetic Track]
            [al:Synthetic Album]
            [by:Unit Test]
            [length:02:15]
            [offset:+200]
            [00:10.50]First sample line
            [00:20.125]<00:20.12>Second <00:20.50>enhanced <00:21.00>line
            [00:12.00][01:05.50]Repeated refrain line
            [00:15.00]
        """.trimIndent()

        val doc = LrcParser.parseLrc(
            syncedLrc = sampleLrc,
            plainLyrics = null,
            instrumental = false,
            sourceDurationSec = 135.0
        )

        assertFalse(doc.instrumental)
        assertEquals(135.0, doc.sourceDurationSec!!, 0.001)
        assertEquals(4, doc.syncedLines.size)

        // Sorted ascending with [offset:+200] applied (-200ms shift)
        assertEquals(10_300L, doc.syncedLines[0].timeMs)
        assertEquals("First sample line", doc.syncedLines[0].text)

        assertEquals(11_800L, doc.syncedLines[1].timeMs)
        assertEquals("Repeated refrain line", doc.syncedLines[1].text)

        assertEquals(19_925L, doc.syncedLines[2].timeMs)
        assertEquals("Second enhanced line", doc.syncedLines[2].text)

        assertEquals(65_300L, doc.syncedLines[3].timeMs)
        assertEquals("Repeated refrain line", doc.syncedLines[3].text)

        // Plain lines cleanly derived with no word tags or metadata headers
        assertEquals(4, doc.plainLines.size)
        assertFalse(doc.plainLines.any { it.contains("<") || it.contains("[ar:") })
    }

    @Test
    fun findActiveLineIndex_binarySearchHandlesZeroPositiveNegativeOffsetsAndBoundaries() {
        val lines = listOf(
            LyricLine(5_000L, "Line zero"),
            LyricLine(12_000L, "Line one"),
            LyricLine(25_500L, "Line two"),
            LyricLine(40_000L, "Line three")
        )

        // Empty list
        assertEquals(-1, LrcParser.findActiveLineIndex(emptyList(), 10_000L, 0L))

        // Before first line
        assertEquals(-1, LrcParser.findActiveLineIndex(lines, 0L, 0L))
        assertEquals(-1, LrcParser.findActiveLineIndex(lines, 4_999L, 0L))

        // Exact boundaries and midpoints (zero offset)
        assertEquals(0, LrcParser.findActiveLineIndex(lines, 5_000L, 0L))
        assertEquals(0, LrcParser.findActiveLineIndex(lines, 11_999L, 0L))
        assertEquals(1, LrcParser.findActiveLineIndex(lines, 12_000L, 0L))
        assertEquals(2, LrcParser.findActiveLineIndex(lines, 30_000L, 0L))
        assertEquals(3, LrcParser.findActiveLineIndex(lines, 99_000L, 0L))

        // Positive offset (+1500ms advances effective position)
        assertEquals(0, LrcParser.findActiveLineIndex(lines, 3_500L, +1_500L))
        assertEquals(1, LrcParser.findActiveLineIndex(lines, 10_600L, +1_500L))

        // Negative offset (-2000ms delays effective position)
        assertEquals(-1, LrcParser.findActiveLineIndex(lines, 6_500L, -2_000L))
        assertEquals(0, LrcParser.findActiveLineIndex(lines, 13_500L, -2_000L))
        assertEquals(2, LrcParser.findActiveLineIndex(lines, 41_000L, -2_000L))
    }

    @Test
    fun shouldUseSyncedMode_enforcesDurationToleranceContinuousMixInstrumentalAndManualOverride() {
        val syncedDoc = LyricsDocument(
            syncedLines = listOf(LyricLine(1_000L, "Alpha"), LyricLine(5_000L, "Beta")),
            plainLines = listOf("Alpha", "Beta"),
            instrumental = false,
            sourceDurationSec = 180.0
        )

        // Exact / within 5.0s tolerance -> Synced ON
        assertTrue(
            LrcParser.shouldUseSyncedMode(
                doc = syncedDoc,
                actualDurationMs = 180_000L,
                isContinuousMix = false,
                userForcedPlain = false,
                hasManualOffset = false
            )
        )
        assertTrue(
            LrcParser.shouldUseSyncedMode(
                doc = syncedDoc,
                actualDurationMs = 184_900L,
                isContinuousMix = false,
                userForcedPlain = false,
                hasManualOffset = false
            )
        )

        // Trimmed radio cut (> 5.0s diff) with no manual offset -> graceful Plain fallback
        assertFalse(
            LrcParser.shouldUseSyncedMode(
                doc = syncedDoc,
                actualDurationMs = 172_000L,
                isContinuousMix = false,
                userForcedPlain = false,
                hasManualOffset = false
            )
        )

        // Same duration diff, but user explicitly set manual offset / enabled sync -> Synced ON
        assertTrue(
            LrcParser.shouldUseSyncedMode(
                doc = syncedDoc,
                actualDurationMs = 172_000L,
                isContinuousMix = false,
                userForcedPlain = false,
                hasManualOffset = true
            )
        )

        // Continuous mix is ALWAYS Plain-only even if manual offset exists
        assertFalse(
            LrcParser.shouldUseSyncedMode(
                doc = syncedDoc,
                actualDurationMs = 180_000L,
                isContinuousMix = true,
                userForcedPlain = false,
                hasManualOffset = true
            )
        )

        // User forced Plain -> ALWAYS Plain
        assertFalse(
            LrcParser.shouldUseSyncedMode(
                doc = syncedDoc,
                actualDurationMs = 180_000L,
                isContinuousMix = false,
                userForcedPlain = true,
                hasManualOffset = true
            )
        )

        // Instrumental -> ALWAYS false
        val instDoc = syncedDoc.copy(instrumental = true)
        assertFalse(
            LrcParser.shouldUseSyncedMode(
                doc = instDoc,
                actualDurationMs = 180_000L,
                isContinuousMix = false,
                userForcedPlain = false,
                hasManualOffset = true
            )
        )

        // Plain-only doc (empty syncedLines) -> ALWAYS false
        val plainOnlyDoc = syncedDoc.copy(syncedLines = emptyList())
        assertFalse(
            LrcParser.shouldUseSyncedMode(
                doc = plainOnlyDoc,
                actualDurationMs = 180_000L,
                isContinuousMix = false,
                userForcedPlain = false,
                hasManualOffset = false
            )
        )
    }

    @Test
    fun isEligibleForLyrics_strictlyGatesToOptInGen4MusicSongsOnly() {
        // Eligible Gen4 song with opt-in ON
        assertTrue(
            LyricsRepository.isEligibleForLyrics(
                lyricsEnabled = true,
                seriesId = "gen4_rpf9",
                segmentType = RadioSegmentType.Song,
                isTalkStation = false,
                isTalkOrPodcastEpisode = false,
                isAmbientOrVenue = false,
                skipAlbumArt = false,
                artist = "Sample Artist",
                title = "Sample Song"
            )
        )

        // Opt-in OFF -> strictly blocked
        assertFalse(
            LyricsRepository.isEligibleForLyrics(
                lyricsEnabled = false,
                seriesId = "gen4_rpf9",
                segmentType = RadioSegmentType.Song,
                isTalkStation = false,
                isTalkOrPodcastEpisode = false,
                isAmbientOrVenue = false,
                skipAlbumArt = false,
                artist = "Sample Artist",
                title = "Sample Song"
            )
        )

        // Non-Gen4 series -> strictly blocked
        for (otherSeries in listOf("gen1_1", "gen1_2", "gen2", "gen3_rpf3", "gen3_eflc", "gen3_rpf7", null, "")) {
            assertFalse(
                "Expected false for seriesId=$otherSeries",
                LyricsRepository.isEligibleForLyrics(
                    lyricsEnabled = true,
                    seriesId = otherSeries,
                    segmentType = RadioSegmentType.Song,
                    isTalkStation = false,
                    isTalkOrPodcastEpisode = false,
                    isAmbientOrVenue = false,
                    skipAlbumArt = false,
                    artist = "Sample Artist",
                    title = "Sample Song"
                )
            )
        }

        // Non-song broadcast segments -> strictly blocked
        for (seg in listOf(
            RadioSegmentType.None,
            RadioSegmentType.Commercial,
            RadioSegmentType.Announcer,
            RadioSegmentType.DJChatter,
            RadioSegmentType.NewsReport,
            RadioSegmentType.WeatherReport
        )) {
            assertFalse(
                "Expected false for segment=$seg",
                LyricsRepository.isEligibleForLyrics(
                    lyricsEnabled = true,
                    seriesId = "gen4_rpf9",
                    segmentType = seg,
                    isTalkStation = false,
                    isTalkOrPodcastEpisode = false,
                    isAmbientOrVenue = false,
                    skipAlbumArt = false,
                    artist = "Sample Artist",
                    title = "Sample Song"
                )
            )
        }

        // Talk station, podcast/talk episode, ambient/venue, skipAlbumArt, blank artist/title -> blocked
        assertFalse(
            LyricsRepository.isEligibleForLyrics(
                lyricsEnabled = true,
                seriesId = "gen4_rpf9",
                segmentType = RadioSegmentType.Song,
                isTalkStation = true,
                isTalkOrPodcastEpisode = false,
                isAmbientOrVenue = false,
                skipAlbumArt = false,
                artist = "Host",
                title = "Talk Show"
            )
        )
        assertFalse(
            LyricsRepository.isEligibleForLyrics(
                lyricsEnabled = true,
                seriesId = "gen4_rpf9",
                segmentType = RadioSegmentType.Song,
                isTalkStation = false,
                isTalkOrPodcastEpisode = true,
                isAmbientOrVenue = false,
                skipAlbumArt = false,
                artist = "Podcaster",
                title = "Episode One"
            )
        )
        assertFalse(
            LyricsRepository.isEligibleForLyrics(
                lyricsEnabled = true,
                seriesId = "gen4_rpf9",
                segmentType = RadioSegmentType.Song,
                isTalkStation = false,
                isTalkOrPodcastEpisode = false,
                isAmbientOrVenue = true,
                skipAlbumArt = false,
                artist = "Venue Synth",
                title = "Night Loop"
            )
        )
        assertFalse(
            LyricsRepository.isEligibleForLyrics(
                lyricsEnabled = true,
                seriesId = "gen4_rpf9",
                segmentType = RadioSegmentType.Song,
                isTalkStation = false,
                isTalkOrPodcastEpisode = false,
                isAmbientOrVenue = false,
                skipAlbumArt = true,
                artist = "Sample Artist",
                title = "Sample Song"
            )
        )
        assertFalse(
            LyricsRepository.isEligibleForLyrics(
                lyricsEnabled = true,
                seriesId = "gen4_rpf9",
                segmentType = RadioSegmentType.Song,
                isTalkStation = false,
                isTalkOrPodcastEpisode = false,
                isAmbientOrVenue = false,
                skipAlbumArt = false,
                artist = "",
                title = "Sample Song"
            )
        )
    }

    @Test
    fun offsetsTsvPersistenceAndNormalization_roundTripCleanly() {
        // Normalization strips feat./ft. and edition tags deterministically
        val keyA = LyricsRepository.trackCacheKey("Artist One feat. Guest", "Track Name (Radio Edit)")
        val keyB = LyricsRepository.trackCacheKey("Artist One", "Track Name")
        assertEquals(keyA, keyB)
        assertEquals(16, keyA.length)

        val tempDir = Files.createTempDirectory("lyrics_offsets_test").toFile()
        try {
            val offsetsFile = File(tempDir, LyricsRepository.OFFSETS_FILE_NAME)
            val original = linkedMapOf(
                keyA to 400L,
                "abcdef0123456789" to -1200L,
                "zero_should_omit" to 0L
            )
            LyricsRepository.saveOffsetsFileDirectly(offsetsFile, original)
            assertTrue(offsetsFile.isFile)

            val loaded = LyricsRepository.loadOffsetsFileDirectly(offsetsFile)
            assertEquals(2, loaded.size)
            assertEquals(400L, loaded[keyA])
            assertEquals(-1200L, loaded["abcdef0123456789"])
            assertFalse(loaded.containsKey("zero_should_omit"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
