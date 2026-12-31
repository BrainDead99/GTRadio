package com.sc.gtradio.media.core

import com.sc.gtradio.media.artwork.AlbumHint
import com.sc.gtradio.media.artwork.AlbumHintRepository
import com.sc.gtradio.media.rpf9.Rpf9TtpfIconLoader
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory

class PhaseR36ARevampedPolishUnitTest {

    @After
    fun tearDown() {
        Rpf9TtpfIconLoader.invalidateMemoryCache()
        AlbumHintRepository.clearMemoryCache()
    }

    @Test
    fun rpf9IconResolutionIsStrictlyIsolatedToGen4Rpf9EvenOnIdenticalStationNames() {
        val tempDir = createTempDirectory("rpf9_isolation_test").toFile()
        try {
            val iconDir = File(tempDir, "rpf9_icons_archive01").apply { mkdirs() }
            val fakeIcon = File(iconDir, "radio_flash_fm.png").apply {
                writeBytes(ByteArray(128) { 0x42 })
            }
            File(iconDir, "manifest.tsv").writeText("radio_flash_fm\tFlash FM\n", Charsets.UTF_8)

            val loadedMap = Rpf9TtpfIconLoader.loadCachedIconsFromDir(iconDir)
            Rpf9TtpfIconLoader.putArchiveMapForTest("archive01", loadedMap)

            // Gen4 RPF9 resolves cleanly by seriesSubEra, seriesFormat, or rpf9_ mediaId
            val gen4Hit = Rpf9TtpfIconLoader.resolveScopedCachedIconFile(
                seriesSubEra = "gen4_rpf9",
                seriesName = "Series Six",
                keys = arrayOf("Flash FM")
            )
            assertEquals(fakeIcon.canonicalPath, gen4Hit?.canonicalPath)

            val gen4ByMediaId = Rpf9TtpfIconLoader.resolveScopedCachedIconFile(
                mediaId = "rpf9_archive01_89290e4e",
                seriesName = "Series Six",
                keys = arrayOf("Flash FM")
            )
            assertEquals(fakeIcon.canonicalPath, gen4ByMediaId?.canonicalPath)

            // Non-Gen4 series MUST return null even on the exact same station name
            assertNull(
                Rpf9TtpfIconLoader.resolveScopedCachedIconFile(
                    seriesSubEra = "gen1_1",
                    seriesFormat = "gen1_raw",
                    seriesName = "Series One",
                    keys = arrayOf("Flash FM")
                )
            )
            assertNull(
                Rpf9TtpfIconLoader.resolveScopedCachedIconFile(
                    seriesSubEra = "gen2",
                    seriesFormat = "gen2_raw",
                    mediaId = "content://doc#SA_RAW#CH",
                    seriesName = "Series Two",
                    keys = arrayOf("Flash FM")
                )
            )
            assertNull(
                Rpf9TtpfIconLoader.resolveScopedCachedIconFile(
                    seriesSubEra = "gen3_rpf3",
                    seriesFormat = "rpf3",
                    seriesName = "Series Three",
                    keys = arrayOf("Flash FM")
                )
            )
            assertNull(
                Rpf9TtpfIconLoader.resolveScopedCachedIconFile(
                    seriesSubEra = "gen3_rpf7",
                    seriesFormat = "rpf7",
                    seriesName = "Series Five",
                    keys = arrayOf("Flash FM")
                )
            )
            assertNull(
                Rpf9TtpfIconLoader.resolveScopedCachedIconFile(
                    seriesName = "Classic Radio Pack",
                    keys = arrayOf("Flash FM")
                )
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun offlineStorageStatsAccuratelySumsMultipleRpf9IconDirsAndCaches() {
        val root = createTempDirectory("storage_stats_test").toFile()
        try {
            val filesDir = File(root, "files").apply { mkdirs() }
            val cacheDir = File(root, "cache").apply { mkdirs() }

            // Album art files under filesDir/era_album_art
            val artDir = File(filesDir, "era_album_art").apply { mkdirs() }
            File(artDir, "cover_1.jpg").writeBytes(ByteArray(4_096))
            File(artDir, "cover_2.txt").writeBytes(ByteArray(512))

            // Multiple rpf9_icons_* directories under filesDir (matching Rpf9TtpfIconLoader)
            val iconDirA = File(filesDir, "rpf9_icons_archA").apply { mkdirs() }
            val iconDirB = File(filesDir, "rpf9_icons_archB").apply { mkdirs() }
            File(iconDirA, "radio_one.png").writeBytes(ByteArray(12_000))
            File(iconDirA, "manifest.tsv").writeBytes(ByteArray(200))
            File(iconDirB, "radio_two.png").writeBytes(ByteArray(18_500))

            // Decoded audio & index binary caches
            val decodedDir = File(cacheDir, "rpf3_tracks").apply { mkdirs() }
            File(decodedDir, "track_01.wav").writeBytes(ByteArray(65_536))
            File(filesDir, "album_hints_cache.bin").writeBytes(ByteArray(10_000))
            File(filesDir, "library_index_cache.bin").writeBytes(ByteArray(3_000))
            File(filesDir, "tracklist_catalog_1234.bin").writeBytes(ByteArray(2_000))

            val stats = RevampedHubLogic.computeOfflineStorageStats(filesDir, cacheDir)
            assertEquals(4_608L, stats.albumArtBytes)
            assertEquals(30_700L, stats.gen4IconsBytes)
            assertEquals(80_536L, stats.decodedAndIndexBytes)
            assertEquals(4_608L + 30_700L + 80_536L, stats.totalBytes)

            val (imgCount, imgBytes) = Rpf9TtpfIconLoader.computeCacheStatsInRootDir(filesDir)
            assertEquals(2, imgCount)
            assertEquals(30_500L, imgBytes)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun albumHintRepositoryFastByteBufferBinaryCacheRoundTripPassesAndRunsFast() {
        val tempDir = createTempDirectory("ahbc_roundtrip_test").toFile()
        try {
            val cacheFile = File(tempDir, "album_hints_cache.bin")
            val fingerprint = "v=34010102|test_fp"
            val hints = ArrayList<AlbumHint>(1_500)
            hints.add(
                AlbumHint(
                    station = "Station One",
                    artist = "Beyoncé",
                    title = "Crazy in Love (Radio Edit)",
                    officialAlbum = "Dangerously in Love",
                    year = 2003,
                    status = "STUDIO_LP",
                    hintArtist = "Beyonce",
                    hintAlbum = "Dangerously in Love"
                )
            )
            hints.add(
                AlbumHint(
                    station = "Station Two",
                    artist = "Daryl Hall & John Oates",
                    title = "Out of Touch",
                    officialAlbum = "Big Bam Boom",
                    year = 1984,
                    status = "STUDIO_LP",
                    hintArtist = "Hall & Oates",
                    hintAlbum = "Big Bam Boom"
                )
            )
            for (i in 0 until 1_498) {
                hints.add(
                    AlbumHint(
                        station = "Station ${i % 15}",
                        artist = "Synth Artist $i",
                        title = "Track Number $i",
                        officialAlbum = "Album Release $i",
                        year = 1980 + (i % 45),
                        status = "STUDIO_LP",
                        hintArtist = "",
                        hintAlbum = ""
                    )
                )
            }

            assertTrue(AlbumHintRepository.buildIndexAndWriteBinaryCacheForTest(hints, cacheFile, fingerprint))
            assertTrue(cacheFile.isFile && cacheFile.length() > 1024L)

            // Mismatched fingerprint cleanly returns null
            assertNull(AlbumHintRepository.readBinaryCacheFromFile(cacheFile, "v=mismatch"))

            // Warm up ByteBuffer path once, then measure steady-state single-read hydration
            assertNotNull(AlbumHintRepository.readBinaryCacheFromFile(cacheFile, fingerprint))
            val t0 = System.nanoTime()
            val loaded = AlbumHintRepository.readBinaryCacheFromFile(cacheFile, fingerprint)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertNotNull(loaded)
            assertEquals(1_500, loaded!!.hintCount)
            assertTrue("Expected fast ByteBuffer cache read (<500ms on CI), took ${elapsedMs}ms", elapsedMs < 500L)

            AlbumHintRepository.applyBinaryCacheForTest(loaded)
            val hitUnicode = AlbumHintRepository.findHintIfLoaded("Beyonce", "Crazy in Love")
            assertNotNull(hitUnicode)
            assertEquals("Dangerously in Love", hitUnicode?.effectiveAlbum)

            val hitAscii = AlbumHintRepository.findHintIfLoaded("Hall & Oates", "Out of Touch")
            assertNotNull(hitAscii)
            assertEquals("Big Bam Boom", hitAscii?.effectiveAlbum)

            val hitSynth = AlbumHintRepository.findHintIfLoaded("Synth Artist 777", "Track Number 777")
            assertNotNull(hitSynth)
            assertEquals("Album Release 777", hitSynth?.effectiveAlbum)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun featuredShowsGridBalancesTwoTalkAndTwoPodcastsAndFillsGracefully() {
        val talks = listOf(listOf("T1", "T2", "T3"))
        val pods = listOf(listOf("P1", "P2", "P3"))

        val balanced = RevampedHubLogic.selectFeaturedShowsGrid(
            talkShowBuckets = talks,
            podcastBuckets = pods,
            targetCount = 4,
            seed = 99L,
            keySelector = { it }
        )
        assertEquals(4, balanced.size)
        assertEquals(2, balanced.count { it.startsWith("T") })
        assertEquals(2, balanced.count { it.startsWith("P") })

        // When podcasts are absent, gracefully fills all 4 slots from Talk Radio
        val talkOnly = RevampedHubLogic.selectFeaturedShowsGrid(
            talkShowBuckets = listOf(listOf("T1", "T2", "T3", "T4", "T5")),
            podcastBuckets = emptyList(),
            targetCount = 4,
            seed = 99L,
            keySelector = { it }
        )
        assertEquals(4, talkOnly.size)
        assertTrue(talkOnly.all { it.startsWith("T") })
    }

    @Test
    fun deterministicOnAirClockProducesLiveContentAndCollapsesDuringBreaks() {
        val catalog = listOf(
            LiveOnAirTrackSlot("Song Alpha", "Artist One"),
            LiveOnAirTrackSlot("Song Beta", "Artist Two"),
            LiveOnAirTrackSlot("Song Gamma", "Artist Three")
        )
        var sawExpanded = false
        var sawBreakCollapse = false
        val baseEpoch = 1_700_000_000_000L
        // Step every 10 seconds across 12 minutes to observe both program and break windows
        for (step in 0 until 72) {
            val state = RevampedHubLogic.computeDeterministicOnAirState(
                stationId = "station_demo_01",
                catalog = catalog,
                epochMs = baseEpoch + step * 10_000L,
                isTalkStation = false
            )
            if (state.isExpanded) {
                sawExpanded = true
                assertTrue(state.primaryLine.startsWith("Song "))
                assertTrue(state.secondaryLine.startsWith("Artist "))
            } else {
                sawBreakCollapse = true
            }
        }
        assertTrue("Expected live expanded 3-line song badge", sawExpanded)
        assertTrue("Expected clean 1-line collapse during periodic break windows", sawBreakCollapse)

        // Empty catalog always collapses cleanly to 1-line On Air
        val emptyState = RevampedHubLogic.computeDeterministicOnAirState("st_empty", emptyList(), baseEpoch)
        assertFalse(emptyState.isExpanded)
    }
}
