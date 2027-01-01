package com.sc.gtradio.media

import com.sc.gtradio.media.artwork.AlbumHint
import com.sc.gtradio.media.artwork.AlbumHintRepository
import com.sc.gtradio.media.core.LibraryIndexCache
import com.sc.gtradio.media.core.LiveOnAirTrackSlot
import com.sc.gtradio.media.core.RevampedHubLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Pure JVM unit tests for Batch R3.7B deliverables:
 * - Sync-on-Tune track matching, offset clamping & deterministic On Air clock offsets
 * - Home header Greeting <-> Brand alternator cadence constants
 * - Tall 2-column card episodic suffix stripping & Series Drill-Down header tag extraction
 * - Buffered binary cache round-trips for AlbumHintRepository & LibraryIndexCache (v8 untouched)
 */
class PhaseR37BBatchUnitTest {

    @Test
    fun syncOnTuneMatchesNormalizedTitlesAndArtists() {
        assertTrue(
            RevampedHubLogic.matchesSyncTrackHint(
                candidateTitle = "Night Drive (Remix)",
                candidateArtist = "The Pulse",
                hintTitle = "night drive remix",
                hintArtist = "The Pulse"
            )
        )
        assertTrue(
            RevampedHubLogic.matchesSyncTrackHint(
                candidateTitle = "Midnight Signal",
                candidateArtist = "Studio One",
                hintTitle = "Midnight Signal",
                hintArtist = ""
            )
        )
        assertFalse(
            RevampedHubLogic.matchesSyncTrackHint(
                candidateTitle = "Midnight Signal",
                candidateArtist = "Artist Alpha",
                hintTitle = "Midnight Signal",
                hintArtist = "Artist Beta"
            )
        )
        assertFalse(
            RevampedHubLogic.matchesSyncTrackHint(
                candidateTitle = "Completely Different Song",
                candidateArtist = "The Pulse",
                hintTitle = "Night Drive",
                hintArtist = "The Pulse"
            )
        )
    }

    @Test
    fun syncOnTuneClampsOffsetSafelyWithinTrackDuration() {
        assertEquals(0L, RevampedHubLogic.clampSyncOffsetMs(500L, 180_000L))
        assertEquals(42_000L, RevampedHubLogic.clampSyncOffsetMs(42_000L, 180_000L))
        // Never start within final 15 seconds of a track
        assertEquals(165_000L, RevampedHubLogic.clampSyncOffsetMs(178_000L, 180_000L))
        // Short clip falls back to start
        assertEquals(0L, RevampedHubLogic.clampSyncOffsetMs(10_000L, 15_000L))
    }

    @Test
    fun deterministicOnAirClockPopulatesValidSyncOffset() {
        val catalog = listOf(
            LiveOnAirTrackSlot("Solar Flare", "Neon Horizon"),
            LiveOnAirTrackSlot("Velvet Highway", "Analog Drift"),
            LiveOnAirTrackSlot("Static Bloom", "Echo Chamber")
        )
        var foundExpanded = false
        for (sec in 0L..600L step 15L) {
            val state = RevampedHubLogic.computeDeterministicOnAirState(
                stationId = "station_test_01",
                catalog = catalog,
                epochMs = 1_700_000_000_000L + sec * 1000L,
                isTalkStation = false
            )
            if (state.isExpanded) {
                foundExpanded = true
                assertTrue(state.offsetMs in 0L..180_000L)
            } else {
                assertEquals(0L, state.offsetMs)
            }
        }
        assertTrue("Expected at least one live program slot in 10-minute window", foundExpanded)
    }

    @Test
    fun headerAlternatorCadenceMatchesSpec() {
        assertTrue(RevampedHubLogic.HEADER_GREETING_DURATION_MS in 6_000L..7_000L)
        assertTrue(RevampedHubLogic.HEADER_BRAND_DURATION_MS in 5_000L..6_000L)
        assertTrue(RevampedHubLogic.HEADER_TRANSITION_MS in 350L..550L)
    }

    @Test
    fun episodicTitleStrippingAndSeriesHeaderTagExtraction() {
        val (cleanEp, isEp) = RevampedHubLogic.parseEpisodicStationTitle("Station One (Episodic)")
        assertEquals("Station One", cleanEp)
        assertTrue(isEp)

        val (cleanNormal, isNotEp) = RevampedHubLogic.parseEpisodicStationTitle("Station Two")
        assertEquals("Station Two", cleanNormal)
        assertFalse(isNotEp)

        val (cleanSeries, tagComplete) = RevampedHubLogic.parseSeriesHeaderTitleAndTag("Series Four (Complete)")
        assertEquals("Series Four", cleanSeries)
        assertEquals("Complete", tagComplete)

        val (cleanUnified, tagUnified) = RevampedHubLogic.parseSeriesHeaderTitleAndTag("Series Four (Unified)")
        assertEquals("Series Four", cleanUnified)
        assertEquals("Unified", tagUnified)

        val (plainSeries, noTag) = RevampedHubLogic.parseSeriesHeaderTitleAndTag("Series Two")
        assertEquals("Series Two", plainSeries)
        assertEquals("", noTag)
    }

    @Test
    fun bufferedAlbumHintBinaryCacheRoundTrip() {
        val tmpDir = Files.createTempDirectory("r37b_hints_test").toFile()
        try {
            val cacheFile = File(tmpDir, "album_hints_cache.bin")
            val hints = listOf(
                AlbumHint(
                    station = "Station Alpha",
                    artist = "Synth Collective",
                    title = "Aurora Pulse",
                    officialAlbum = "Night Tapes",
                    year = 1988,
                    status = "OK",
                    hintArtist = "Synth Collective",
                    hintAlbum = "Night Tapes"
                ),
                AlbumHint(
                    station = "Station Beta",
                    artist = "Velvet Line",
                    title = "Glass Echoes",
                    officialAlbum = "Mirage",
                    year = 1994,
                    status = "OK",
                    hintArtist = "",
                    hintAlbum = ""
                )
            )
            assertTrue(AlbumHintRepository.buildIndexAndWriteBinaryCacheForTest(hints, cacheFile, "fp_r37b"))
            val readBack = AlbumHintRepository.readBinaryCacheFromFile(cacheFile, "fp_r37b")
            assertNotNull(readBack)
            assertEquals(2, readBack!!.hintCount)
            assertTrue(readBack.hints.isNotEmpty())
            assertTrue(readBack.buckets.isNotEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun bufferedLibraryIndexCacheRoundTripKeepsCurrentVersion() {
        assertEquals(9, LibraryIndexCache.CACHE_VERSION)
        val tmpDir = Files.createTempDirectory("r37b_lib_test").toFile()
        try {
            val cacheFile = File(tmpDir, "library_index_cache.bin")
            val index = LibraryIndexCache.CachedLibraryIndex(
                cacheVersion = LibraryIndexCache.CACHE_VERSION,
                rootUri = "content://test.provider/tree/root",
                audioDirUri = "content://test.provider/tree/root/document/Audio",
                themeDirUri = null,
                keyFingerprint = "rpf3=unlocked|rpf7=unlocked",
                topLevelFolders = listOf("SeriesA", "SeriesB"),
                groups = listOf(
                    LibraryIndexCache.CachedGroupDescriptor(
                        groupId = "rpf9_deadbeef",
                        groupName = "Series Four",
                        folderUri = "content://test.provider/tree/root/document/SeriesFour",
                        formatType = "RPF9",
                        generation = 4,
                        stations = listOf(
                            LibraryIndexCache.CachedStationDescriptor(
                                mediaId = "rpf9_deadbeef_00000001",
                                name = "Signal FM"
                            )
                        )
                    )
                )
            )
            assertTrue(LibraryIndexCache.writeToFile(cacheFile, index))
            val readBack = LibraryIndexCache.readFromFile(
                file = cacheFile,
                expectedRootUri = index.rootUri,
                expectedKeyFingerprint = index.keyFingerprint
            )
            assertNotNull(readBack)
            assertEquals(LibraryIndexCache.CACHE_VERSION, readBack!!.cacheVersion)
            assertEquals(1, readBack.groups.size)
            assertEquals("Signal FM", readBack.groups[0].stations[0].name)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
