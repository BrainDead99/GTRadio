package com.sc.gtradio.media.core

import com.sc.gtradio.media.artwork.AlbumHint
import com.sc.gtradio.media.artwork.AlbumHintRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PhaseR35CoreUnitTest {

    @After
    fun tearDown() {
        AlbumHintRepository.clearMemoryCache()
        RadioTelemetryBridge.clearSleepTimer()
    }

    @Test
    fun albumHintBufferedBinaryCacheRoundTripsFastAndAccurately() {
        val tempDir = Files.createTempDirectory("gtradio_r35_hint_speed").toFile()
        try {
            val cacheFile = File(tempDir, "album_hints_cache.bin")
            val fp = "v=200|album_hints_gen1.tsv:100|album_hints_rpf9.tsv:900"
            val hints = (1..2500).map { i ->
                AlbumHint(
                    station = "Station ${i % 24}",
                    artist = "Artist Name $i",
                    title = "Track Title $i (Radio Mix)",
                    officialAlbum = "Studio Album $i",
                    year = 1980 + (i % 40),
                    status = "EXACT",
                    hintArtist = if (i % 5 == 0) "Primary Artist $i" else "",
                    hintAlbum = ""
                )
            }

            assertTrue(AlbumHintRepository.buildIndexAndWriteBinaryCacheForTest(hints, cacheFile, fp))
            assertTrue(cacheFile.isFile && cacheFile.length() > 10_000L)

            val startNs = System.nanoTime()
            val loaded = AlbumHintRepository.readBinaryCacheFromFile(cacheFile, fp)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertNotNull("Expected fast buffered binary cache HIT", loaded)
            assertEquals(2500, loaded!!.hintCount)
            assertTrue("Buffered binary hydration should complete quickly (was ${elapsedMs}ms)", elapsedMs < 1500L)

            AlbumHintRepository.applyBinaryCacheForTest(loaded)
            val hit = AlbumHintRepository.findHintIfLoaded("Artist Name 1234", "Track Title 1234")
            assertEquals("Studio Album 1234", hit?.officialAlbum)
            assertEquals(1980 + (1234 % 40), hit?.year)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun libraryIndexBinaryCacheRoundTripsLargeLoosePackListQuickly() {
        val tempDir = Files.createTempDirectory("gtradio_r35_lib_cache").toFile()
        try {
            val cacheFile = File(tempDir, "library_index_cache.bin")
            val rootUri = "content://com.android.externalstorage.documents/tree/primary%3AGTRadio"
            val prefix = "content://com.android.externalstorage.documents/tree/primary%3AGTRadio/document/primary%3AGTRadio%2FAudio%2FGen4%2F"
            val packs = (1..4000).map { i ->
                LibraryIndexCache.CachedRpf9PackFile(
                    packName = "broadcast_stations",
                    uri = prefix + String.format("0x%08x.adat", i),
                    kindOrdinal = 1
                )
            }
            val group = LibraryIndexCache.CachedGroupDescriptor(
                groupId = "rpf9_deadbeef",
                groupName = "Series Four",
                folderUri = "content://doc/Audio/SeriesFour",
                formatType = "RPF9",
                generation = 4,
                sharedUris = mapOf("rpf9_modular" to "1", "rpf9_mode" to "2"),
                stations = listOf(
                    LibraryIndexCache.CachedStationDescriptor(
                        mediaId = "rpf9_deadbeef_00000001",
                        name = "Wave FM",
                        archiveKey = "00000001"
                    )
                ),
                seriesSubEra = "gen4_rpf9",
                rpf9PackFiles = packs
            )
            val index = LibraryIndexCache.CachedLibraryIndex(
                cacheVersion = LibraryIndexCache.CACHE_VERSION,
                rootUri = rootUri,
                audioDirUri = "content://doc/Audio",
                themeDirUri = "content://doc/DynamicTheme",
                keyFingerprint = "rpf3=unlocked|rpf7=unlocked",
                groups = listOf(group),
                topLevelFolders = listOf("series_four|uri")
            )

            assertTrue(LibraryIndexCache.writeToFile(cacheFile, index))

            val startNs = System.nanoTime()
            val loaded = LibraryIndexCache.readFromFile(cacheFile, rootUri, "rpf3=unlocked|rpf7=unlocked")
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertNotNull("Expected binary LibraryIndexCache HIT", loaded)
            assertEquals("content://doc/DynamicTheme", loaded!!.themeDirUri)
            assertEquals(1, loaded.groups.size)
            assertEquals("Series Four", loaded.groups[0].groupName)
            assertEquals("gen4_rpf9", loaded.groups[0].seriesSubEra)
            assertEquals(4000, loaded.groups[0].rpf9PackFiles.size)
            assertEquals("${prefix}0x00000001.adat", loaded.groups[0].rpf9PackFiles[0].uri)
            assertEquals("${prefix}0x00000fa0.adat", loaded.groups[0].rpf9PackFiles[3999].uri)
            assertTrue("Binary library hydration should be fast (was ${elapsedMs}ms)", elapsedMs < 1500L)

            // Mismatched key fingerprint -> clean miss
            assertNull(LibraryIndexCache.readFromFile(cacheFile, rootUri, "rpf3=locked|rpf7=unlocked"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun folderDisplayNameCleaningRemovesPlatformAndEngineSuffixesAcrossGenerations() {
        assertEquals(
            "Series Alpha",
            StationGroup.cleanFolderDisplayName("Series_Alpha_GTRadio_Gen3", "Gen3.1 Radio")
        )
        assertEquals(
            "Retro Classic",
            StationGroup.cleanFolderDisplayName("Retro Classic (PC)", "Gen1 Radio")
        )
        assertEquals(
            "Handheld Stories",
            StationGroup.cleanFolderDisplayName("Handheld_Stories (Handheld)", "Gen1 Radio")
        )
        assertEquals(
            "Cruiser Radio",
            StationGroup.cleanFolderDisplayName("Cruiser Radio (Mobile)", "Gen2 Radio")
        )
        assertEquals(
            "Modern Archive",
            StationGroup.cleanFolderDisplayName("Modern_Archive_RPF9", "Gen4 Radio")
        )
        // Generic container subfolder falls back cleanly
        assertEquals("Gen2 Radio", StationGroup.cleanFolderDisplayName("streams", "Gen2 Radio"))
        assertEquals("Gen3.1 Radio", StationGroup.cleanFolderDisplayName("audio", "Gen3.1 Radio"))
        assertEquals("Gen4 Radio", StationGroup.cleanFolderDisplayName("", "Gen4 Radio"))

        // Explicit sub-era lookup works even with neutral custom folder names
        StationInfoRepository.loadLinesForTest(
            sequenceOf(
                "station_key\tgenre\tdj_host\talt_schedule",
                "gen3_rpf3:station_alpha\tClassic Rock\tHost A\t",
                "gen2:station_alpha\tHard Rock\tHost B\t",
                "gen4_rpf9:wave_fm\tSynth Pop\tHost C\t"
            )
        )
        val rpf3Hit = StationInfoRepository.lookupLoaded(
            rawName = "Station Alpha",
            seriesHint = "My Custom Folder",
            subEraHint = "gen3_rpf3"
        )
        val gen2Hit = StationInfoRepository.lookupLoaded(
            rawName = "Station Alpha",
            seriesHint = "My Custom Folder",
            subEraHint = "gen2"
        )
        val rpf9Hit = StationInfoRepository.lookupLoaded(
            rawName = "Wave FM",
            seriesHint = "My Custom Folder",
            subEraHint = "gen4_rpf9"
        )
        assertEquals("Host A", rpf3Hit?.djHost)
        assertEquals("Host B", gen2Hit?.djHost)
        assertEquals("Host C", rpf9Hit?.djHost)
    }

    @Test
    fun sleepTimerFormattingPresetsFadeCurveAndEndOfTrackGuard() {
        assertEquals(15 * 60_000L, SleepTimerLogic.minutesToDurationMs(15))
        assertEquals(30 * 60_000L, SleepTimerLogic.minutesToDurationMs(30))
        assertEquals(45 * 60_000L, SleepTimerLogic.minutesToDurationMs(45))
        assertEquals(60 * 60_000L, SleepTimerLogic.minutesToDurationMs(60))
        assertEquals(0L, SleepTimerLogic.minutesToDurationMs(0))

        assertEquals("15:00", SleepTimerLogic.formatRemaining(15 * 60_000L))
        assertEquals("14:59", SleepTimerLogic.formatRemaining(14 * 60_000L + 58_100L))
        assertEquals("0:08", SleepTimerLogic.formatRemaining(8_000L))
        assertEquals("0:01", SleepTimerLogic.formatRemaining(250L))
        assertEquals("0:00", SleepTimerLogic.formatRemaining(0L))

        // Gentle fade-out curve over final 8 seconds: 1.0f -> 0.0f monotonically
        assertEquals(1.0f, SleepTimerLogic.computeFadeGain(12_000L), 0.0001f)
        assertEquals(1.0f, SleepTimerLogic.computeFadeGain(8_000L), 0.0001f)
        val midGain = SleepTimerLogic.computeFadeGain(4_000L)
        assertTrue("Expected mid-fade gain between 0 and 1, got $midGain", midGain in 0.1f..0.5f)
        val nearZero = SleepTimerLogic.computeFadeGain(1_000L)
        assertTrue("Fade curve must decrease monotonically", nearZero < midGain && nearZero > 0f)
        assertEquals(0.0f, SleepTimerLogic.computeFadeGain(0L), 0.0001f)
        assertEquals(0.0f, SleepTimerLogic.computeFadeGain(-500L), 0.0001f)

        // End of Track guard: Tracklist/Podcast only, disabled in Live Radio
        assertTrue(SleepTimerLogic.isEndOfTrackAvailable(isTracklistMode = true))
        assertFalse(SleepTimerLogic.isEndOfTrackAvailable(isTracklistMode = false))

        // State badges and summaries
        val offState = SleepTimerState()
        assertFalse(offState.isActive)
        assertEquals("Off", offState.formattedSummary())

        val timedState = SleepTimerState(
            mode = SleepTimerMode.DURATION,
            totalDurationMs = 900_000L,
            remainingMs = 892_000L
        )
        assertTrue(timedState.isActive)
        assertEquals("14:52", timedState.formattedBadge())
        assertEquals("14:52 remaining", timedState.formattedSummary())

        val eotState = SleepTimerState(mode = SleepTimerMode.END_OF_TRACK)
        assertTrue(eotState.isActive)
        assertEquals("End of Song", eotState.formattedBadge(isSpokenWord = false))
        assertEquals("End of Ep", eotState.formattedBadge(isSpokenWord = true))
    }
}
