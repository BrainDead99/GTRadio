package com.sc.gtradio.media.core

import androidx.media3.common.Player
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
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class BatchR38AStabilityUnitTest {

    @After
    fun tearDown() {
        AlbumHintRepository.clearMemoryCache()
    }

    // ── 1. Tracklist Repeat Mode (Repeat One / Repeat All / Repeat Off) ──

    @Test
    fun repeatOneLoopsIndefinitelyAcrossTenConsecutiveCompletions() {
        val played = mutableListOf(2)
        var activeIndex = 2
        val queueSize = 5

        repeat(10) { cycle ->
            val decision = TracklistRepeatController.resolveOnTrackEnded(
                repeatMode = TracklistContract.REPEAT_MODE_ONE,
                currentIndex = activeIndex,
                itemCount = queueSize,
                shuffleEnabled = false,
                playedIndices = played
            )
            assertEquals(
                "Repeat One must keep looping on completion #${cycle + 1}",
                TracklistQueueDecision.RepeatCurrent(2),
                decision
            )
            activeIndex = (decision as TracklistQueueDecision.RepeatCurrent).index
        }
    }

    @Test
    fun repeatOneLoopsSingleItemTalkOrPodcastQueueIndefinitely() {
        val played = mutableListOf(0)
        repeat(8) { cycle ->
            val decision = TracklistRepeatController.resolveOnTrackEnded(
                repeatMode = TracklistContract.REPEAT_MODE_ONE,
                currentIndex = 0,
                itemCount = 1,
                shuffleEnabled = false,
                playedIndices = played
            )
            assertEquals(
                "Single-episode Repeat One must loop on completion #${cycle + 1}",
                TracklistQueueDecision.RepeatCurrent(0),
                decision
            )
        }
    }

    @Test
    fun repeatAllWrapsLastIndexToZeroAcrossThreeFullQueueCycles() {
        val queueSize = 4
        val played = mutableListOf(0)
        var activeIndex = 0
        val visited = ArrayList<Int>()
        visited.add(activeIndex)

        // 3 full cycles = 12 transitions across 4 items
        repeat(queueSize * 3) {
            val decision = TracklistRepeatController.resolveOnTrackEnded(
                repeatMode = TracklistContract.REPEAT_MODE_ALL,
                currentIndex = activeIndex,
                itemCount = queueSize,
                shuffleEnabled = false,
                playedIndices = played
            )
            assertTrue("Repeat All must never stop queue", decision is TracklistQueueDecision.AdvanceTo)
            activeIndex = (decision as TracklistQueueDecision.AdvanceTo).index
            visited.add(activeIndex)
        }

        assertEquals(
            listOf(0, 1, 2, 3, 0, 1, 2, 3, 0, 1, 2, 3, 0),
            visited
        )
    }

    @Test
    fun repeatAllWithShuffleLoopsAcrossMultipleFullCycles() {
        val queueSize = 3
        val played = mutableListOf(0)
        var activeIndex = 0
        val transitions = ArrayList<Int>()

        repeat(queueSize * 4) {
            val decision = TracklistRepeatController.resolveOnTrackEnded(
                repeatMode = TracklistContract.REPEAT_MODE_ALL,
                currentIndex = activeIndex,
                itemCount = queueSize,
                shuffleEnabled = true,
                playedIndices = played,
                randomPicker = { candidates -> candidates.first() }
            )
            assertTrue("Repeat All + Shuffle must never stop", decision is TracklistQueueDecision.AdvanceTo)
            activeIndex = (decision as TracklistQueueDecision.AdvanceTo).index
            if (activeIndex !in played) played.add(activeIndex)
            transitions.add(activeIndex)
        }

        assertEquals(12, transitions.size)
        assertTrue("All indices should be visited repeatedly", transitions.toSet() == setOf(0, 1, 2))
    }

    @Test
    fun repeatOffAdvancesOnceAndStopsCleanlyAfterLastIndex() {
        val queueSize = 3
        val played = mutableListOf(0)
        var activeIndex = 0

        val d1 = TracklistRepeatController.resolveOnTrackEnded(
            repeatMode = TracklistContract.REPEAT_MODE_NONE,
            currentIndex = activeIndex,
            itemCount = queueSize,
            shuffleEnabled = false,
            playedIndices = played
        )
        assertEquals(TracklistQueueDecision.AdvanceTo(1), d1)
        activeIndex = 1

        val d2 = TracklistRepeatController.resolveOnTrackEnded(
            repeatMode = TracklistContract.REPEAT_MODE_NONE,
            currentIndex = activeIndex,
            itemCount = queueSize,
            shuffleEnabled = false,
            playedIndices = played
        )
        assertEquals(TracklistQueueDecision.AdvanceTo(2), d2)
        activeIndex = 2

        val d3 = TracklistRepeatController.resolveOnTrackEnded(
            repeatMode = TracklistContract.REPEAT_MODE_NONE,
            currentIndex = activeIndex,
            itemCount = queueSize,
            shuffleEnabled = false,
            playedIndices = played
        )
        assertEquals(TracklistQueueDecision.StopQueue, d3)
    }

    @Test
    fun midTrackRepeatToggleAndManualSkipsPreserveActiveRepeatMode() {
        // Cycle NONE -> ALL -> ONE -> NONE
        var mode = TracklistContract.REPEAT_MODE_NONE
        mode = TracklistContract.cycleRepeatMode(mode)
        assertEquals(TracklistContract.REPEAT_MODE_ALL, mode)
        assertEquals(Player.REPEAT_MODE_ALL, TracklistContract.toPlayerRepeatMode(mode))
        assertEquals(mode, TracklistContract.fromPlayerRepeatMode(Player.REPEAT_MODE_ALL))

        mode = TracklistContract.cycleRepeatMode(mode)
        assertEquals(TracklistContract.REPEAT_MODE_ONE, mode)
        assertEquals(Player.REPEAT_MODE_ONE, TracklistContract.toPlayerRepeatMode(mode))
        assertEquals(mode, TracklistContract.fromPlayerRepeatMode(Player.REPEAT_MODE_ONE))

        // Manual Next under Repeat One advances to next track, and Repeat One remains active
        val played = mutableListOf(1)
        val skippedNext = TracklistRepeatController.resolveOnManualNext(
            repeatMode = mode,
            currentIndex = 1,
            itemCount = 4,
            shuffleEnabled = false,
            playedIndices = played
        )
        assertEquals(2, skippedNext)

        // End of track 2 immediately obeys active Repeat One
        val afterSkipEnd = TracklistRepeatController.resolveOnTrackEnded(
            repeatMode = mode,
            currentIndex = 2,
            itemCount = 4,
            shuffleEnabled = false,
            playedIndices = played
        )
        assertEquals(TracklistQueueDecision.RepeatCurrent(2), afterSkipEnd)

        // Manual Previous past 3s returns null (seek to 00:00); under 3s steps back
        assertNull(
            TracklistRepeatController.resolveOnManualPrevious(
                repeatMode = mode,
                currentIndex = 2,
                itemCount = 4,
                positionMs = 4_500L,
                shuffleEnabled = false,
                playedIndices = played
            )
        )
        assertEquals(
            1,
            TracklistRepeatController.resolveOnManualPrevious(
                repeatMode = mode,
                currentIndex = 2,
                itemCount = 4,
                positionMs = 1_200L,
                shuffleEnabled = false,
                playedIndices = played
            )
        )

        // Mid-track toggle back to NONE takes effect immediately at end of track
        mode = TracklistContract.cycleRepeatMode(mode)
        assertEquals(TracklistContract.REPEAT_MODE_NONE, mode)
        assertEquals(
            TracklistQueueDecision.StopQueue,
            TracklistRepeatController.resolveOnTrackEnded(
                repeatMode = mode,
                currentIndex = 3,
                itemCount = 4,
                shuffleEnabled = false,
                playedIndices = played
            )
        )
    }

    // ── 2. Tracklist Header Stations Count (Excludes Virtual Collections) ──

    @Test
    fun tracklistHeaderStationsCountExcludesVirtualCollections() {
        // Gen4 RPF9: 22 music stations + 32 ambient/mix collections -> 22 Stations (not 54)
        assertEquals(
            "22 Stations",
            RevampedHubLogic.formatTracklistMusicStationCountLabel(musicStationCount = 22, collectionCount = 32)
        )
        // Gen3 RPF7: 15 music stations + 3 venue collections -> 15 Stations (not 18)
        assertEquals(
            "15 Stations",
            RevampedHubLogic.formatTracklistMusicStationCountLabel(musicStationCount = 15, collectionCount = 3)
        )
        // Gen3 RPF3 Base: 15 music stations + 1 venue collection -> 15 Stations (not 16)
        assertEquals(
            "15 Stations",
            RevampedHubLogic.formatTracklistMusicStationCountLabel(musicStationCount = 15, collectionCount = 1)
        )
        // Gen3 RPF3 Episodic: 11 music stations + 2 venue collections -> 11 Stations (not 13)
        assertEquals(
            "11 Stations",
            RevampedHubLogic.formatTracklistMusicStationCountLabel(musicStationCount = 11, collectionCount = 2)
        )
        // Singular & collection-only fallback
        assertEquals(
            "1 Station",
            RevampedHubLogic.formatTracklistMusicStationCountLabel(musicStationCount = 1, collectionCount = 4)
        )
        assertEquals(
            "2 Collections",
            RevampedHubLogic.formatTracklistMusicStationCountLabel(musicStationCount = 0, collectionCount = 2)
        )
        // Drill-down subtitle separates Stations and Collections explicitly
        assertEquals(
            "Tracklist • 22 Stations • 32 Collections",
            RevampedHubLogic.formatTracklistMusicDrillDownSubtitle("", musicStationCount = 22, collectionCount = 32)
        )
        assertEquals(
            "Complete • Tracklist • 15 Stations • 2 Collections",
            RevampedHubLogic.formatTracklistMusicDrillDownSubtitle("Complete • ", musicStationCount = 15, collectionCount = 2)
        )
        assertEquals(
            "Tracklist • 11 Stations",
            RevampedHubLogic.formatTracklistMusicDrillDownSubtitle("", musicStationCount = 11, collectionCount = 0)
        )
    }

    // ── 3. Orphaned rpf9_icons_* Cache Directory Pruning ──

    @Test
    fun orphanedRpf9IconsPruningRetainsActiveAndUnrelatedFiles() {
        val rootDir = Files.createTempDirectory("gtradio_rpf9_prune_test").toFile()
        try {
            val activeDir1 = File(rootDir, "rpf9_icons_active_aaa").apply { mkdirs() }
            val activeIcon = File(activeDir1, "radio_alpha.png").apply { writeBytes(ByteArray(128) { 1 }) }

            val activeDir2 = File(rootDir, "rpf9_icons_active_bbb").apply { mkdirs() }
            File(activeDir2, "radio_beta.png").apply { writeBytes(ByteArray(128) { 2 }) }

            val staleDir1 = File(rootDir, "rpf9_icons_stale_111").apply { mkdirs() }
            File(staleDir1, "old_icon.png").apply { writeBytes(ByteArray(128) { 3 }) }

            val staleDir2 = File(rootDir, "rpf9_icons_stale_222").apply { mkdirs() }
            File(staleDir2, "old_manifest.tsv").writeText("ch\tName\n")

            // Unrelated cache folders & files must NEVER be touched
            val albumArtDir = File(rootDir, "era_album_art").apply { mkdirs() }
            val albumArtFile = File(albumArtDir, "cover.jpg").apply { writeBytes(ByteArray(64) { 4 }) }
            val libCacheFile = File(rootDir, "library_index_cache.bin").apply { writeBytes(ByteArray(32) { 5 }) }

            val prunedCount = Rpf9TtpfIconLoader.pruneOrphanedIconCachesInRootDir(
                rootDir = rootDir,
                activeArchiveIds = setOf("active_aaa", "active_bbb")
            )

            assertEquals("Expected exactly 2 orphaned icon directories pruned", 2, prunedCount)
            assertTrue("Active dir 1 must remain", activeDir1.isDirectory)
            assertTrue("Active icon file must remain", activeIcon.isFile)
            assertTrue("Active dir 2 must remain", activeDir2.isDirectory)
            assertFalse("Stale dir 1 must be deleted", staleDir1.exists())
            assertFalse("Stale dir 2 must be deleted", staleDir2.exists())
            assertTrue("Unrelated era_album_art dir must remain", albumArtDir.isDirectory)
            assertTrue("Unrelated album art file must remain", albumArtFile.isFile)
            assertTrue("Unrelated library cache file must remain", libCacheFile.isFile)
        } finally {
            rootDir.deleteRecursively()
        }
    }

    // ── 4. Official Venue Album Art Hints & Binary Cache Version Invalidation ──

    @Test
    fun venueAlbumHintsParseAndResolveAcrossRpf7AndRpf3Assets() {
        fun locateAsset(name: String): File {
            return listOf(
                File("src/main/assets/$name"),
                File("common/src/main/assets/$name")
            ).firstOrNull { it.isFile }
                ?: error("Expected bundled asset $name on disk")
        }

        val validStatuses = setOf("STUDIO_LP", "SINGLE_EP", "CANONICAL_OST_COMP", "NO_ART")
        val loaded = ArrayList<AlbumHint>(1400)
        var malformed = 0

        for (assetName in listOf("album_hints_rpf7.tsv", "album_hints_rpf3.tsv")) {
            locateAsset(assetName).useLines(Charsets.UTF_8) { seq ->
                seq.forEach { rawLine ->
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("station|")) {
                        return@forEach
                    }
                    val cols = rawLine.split('|')
                    val hint = AlbumHintRepository.parsePipeLine(rawLine)
                    if (cols.size != 8 || hint == null || hint.status !in validStatuses || hint.year !in 1900..2026) {
                        malformed++
                    } else {
                        loaded.add(hint)
                    }
                }
            }
        }

        assertEquals("Expected zero malformed lines in RPF7 & RPF3 album hint TSVs", 0, malformed)
        AlbumHintRepository.loadHintsForTest(loaded)

        // All 9 HEALTH Arena War tracks
        val arenaWarTracks = listOf(
            "Bloodsport (World Domination)",
            "Risk Of Death",
            "War For The Blackened Earth",
            "THE WHEEL",
            "Slaves Of Fear (Arena War Remix)",
            "Knightriders",
            "Sunrise/Windshield",
            "No God In Thunderdome",
            "Arena War Theme"
        )
        for (title in arenaWarTracks) {
            val hit = AlbumHintRepository.findHintIfLoaded("HEALTH", title)
            assertNotNull("Expected official album hint for HEALTH - $title", hit)
            assertEquals("HEALTH", hit?.effectiveArtist)
            assertEquals(2019, hit?.year)
            assertEquals("CANONICAL_OST_COMP", hit?.status)
            assertTrue("Expected Arena War soundtrack album for $title", hit!!.officialAlbum.contains("Arena War"))
        }

        // Verified RPF3 venue licensed tracks
        val goldfrapp = AlbumHintRepository.findHintIfLoaded("Goldfrapp", "Ooh La La")
        assertNotNull(goldfrapp)
        assertEquals("Supernature", goldfrapp?.effectiveAlbum)
        assertEquals(2005, goldfrapp?.year)

        val mystikal = AlbumHintRepository.findHintIfLoaded("Mystikal", "Shake Ya Ass")
        assertNotNull(mystikal)
        assertEquals("Let's Get Ready", mystikal?.effectiveAlbum)
        assertEquals(2000, mystikal?.year)

        val rickJames = AlbumHintRepository.findHintIfLoaded("Rick James", "Come Into My Life")
        assertNotNull(rickJames)
        assertEquals("Fire It Up", rickJames?.effectiveAlbum)
        assertEquals(1979, rickJames?.year)

        val themeFull = AlbumHintRepository.findHintIfLoaded("Michael Hunter", "Soviet Connection (Full Theme)")
        assertNotNull(themeFull)
        assertEquals("Michael Hunter", themeFull?.effectiveArtist)
        assertEquals(2008, themeFull?.year)
        assertTrue(themeFull!!.officialAlbum.isNotBlank())

        val themeLoad = AlbumHintRepository.findHintIfLoaded("Michael Hunter", "Soviet Connection (Loading Theme)")
        assertNotNull(themeLoad)
        assertEquals("Michael Hunter", themeLoad?.effectiveArtist)
        assertEquals(2008, themeLoad?.year)

        // Unreleased score-only cues must NOT have fabricated album hints
        assertNull(AlbumHintRepository.findHintIfLoaded("Crookers feat. Kelis", "Departure Time (Finale Mix)"))
        assertNull(AlbumHintRepository.findHintIfLoaded("Casino Lounge", "Casino Bossa"))
        assertNull(AlbumHintRepository.findHintIfLoaded("Race and Chase", "Afterburn"))
    }

    @Test
    fun albumHintBinaryCacheVersionInvalidatesLegacyV2Files() {
        assertEquals(3, AlbumHintRepository.BINARY_CACHE_VERSION)
        val tmpDir = Files.createTempDirectory("gtradio_hint_cache_ver_test").toFile()
        try {
            val cacheFile = File(tmpDir, "album_hints_cache.bin")
            val fp = "cv=3|v=34010102|test=1"
            val sample = listOf(
                AlbumHint(
                    station = "Venues & Clubs",
                    artist = "Goldfrapp",
                    title = "Ooh La La",
                    officialAlbum = "Supernature",
                    year = 2005,
                    status = "STUDIO_LP",
                    hintArtist = "",
                    hintAlbum = ""
                )
            )
            assertTrue(AlbumHintRepository.buildIndexAndWriteBinaryCacheForTest(sample, cacheFile, fp))

            // Valid v3 cache reads cleanly
            val hit = AlbumHintRepository.readBinaryCacheFromFile(cacheFile, fp)
            assertNotNull(hit)
            assertEquals(1, hit?.hintCount)

            // Changed asset fingerprint invalidates cache immediately
            assertNull(AlbumHintRepository.readBinaryCacheFromFile(cacheFile, "cv=3|v=34010102|test=2"))

            // Downgrading header version byte from 3 -> 2 simulates a pre-R3.8A install and must miss
            RandomAccessFile(cacheFile, "rw").use { raf ->
                raf.seek(4L)
                val v2Bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(2).array()
                raf.write(v2Bytes)
            }
            assertNull(
                "Legacy v2 album_hints_cache.bin must be rejected so installs silently rebuild",
                AlbumHintRepository.readBinaryCacheFromFile(cacheFile, fp)
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
