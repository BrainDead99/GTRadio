package com.sc.gtradio.media.core

import com.sc.gtradio.media.rpf3.Rpf3Archive
import com.sc.gtradio.media.rpf3.Rpf3MetadataRepository
import com.sc.gtradio.media.rpf3.Rpf3VenueCatalog
import com.sc.gtradio.media.rpf7.Rpf7RadioStation
import com.sc.gtradio.media.rpf7.Rpf7VenueCatalog
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class Gen3VenueCollectionsUnitTest {

    private fun locateMetadataAsset(fileName: String): File {
        val file = listOf(
            File("src/main/assets/metadata/$fileName"),
            File("common/src/main/assets/metadata/$fileName")
        ).firstOrNull { it.isFile }
        assertNotNull("Expected metadata asset '$fileName' on disk", file)
        return file!!
    }

    @Test
    fun rpf7TrackIdsContainAddedEntriesAndPost2022MixRange() {
        val tsv = locateMetadataAsset("rpf7_trackids.tsv")
        val byId = HashMap<Int, Pair<String, String>>()
        tsv.useLines(Charsets.UTF_8) { lines ->
            for (raw in lines) {
                val line = raw.trimEnd('\r', '\n')
                if (line.isBlank() || line.startsWith("track_id\t", ignoreCase = true)) continue
                val parts = line.split('\t')
                if (parts.size < 3) continue
                val id = parts[0].trim().toIntOrNull() ?: continue
                byId[id] = parts[1].trim() to parts[2].trim()
            }
        }

        val tid1869 = byId[1869]
        assertNotNull("TrackID 1869 must be present in rpf7_trackids.tsv", tid1869)
        assertEquals("Bumper", tid1869!!.first)
        assertEquals("KEINEMUSIK FEAT. NOMI RUIZ", tid1869.second)

        val expectedScoreTitles = mapOf(
            1753 to "Bloodsport (World Domination)",
            1754 to "Risk Of Death",
            1755 to "War For The Blackened Earth",
            1756 to "THE WHEEL",
            1757 to "Slaves Of Fear (Arena War Remix)",
            1758 to "Knightriders",
            1759 to "Sunrise/Windshield",
            1760 to "No God In Thunderdome",
            1761 to "Arena War Theme"
        )
        for ((id, expectedTitle) in expectedScoreTitles) {
            val pair = byId[id]
            assertNotNull("TrackID $id must be present in rpf7_trackids.tsv", pair)
            assertEquals("Title mismatch for TrackID $id", expectedTitle, pair!!.first)
            assertEquals("Artist mismatch for TrackID $id", "HEALTH", pair.second)
        }

        for (id in 4173..4187) {
            val pair = byId[id]
            assertNotNull("Post-2022 mix TrackID $id must remain intact in rpf7_trackids.tsv", pair)
            assertTrue("TrackID $id title must be non-blank", pair!!.first.isNotBlank())
            assertTrue("TrackID $id artist must be non-blank", pair.second.isNotBlank())
        }
    }

    @Test
    fun rpf3TracksAssetAndRepositoryWireJonathanPetersExtraTrack() {
        val tsv = locateMetadataAsset("rpf3_tracks.tsv")
        var foundTitle: String? = null
        var foundArtist: String? = null
        tsv.useLines(Charsets.UTF_8) { lines ->
            for (raw in lines) {
                val line = raw.trimEnd('\r', '\n')
                if (line.isBlank() || line.startsWith("internal_name\t", ignoreCase = true)) continue
                val parts = line.split('\t')
                if (parts.size >= 3 && parts[0].trim().equals("JONATHAN_PETERS_MUSIC", ignoreCase = true)) {
                    foundTitle = parts[1].trim()
                    foundArtist = parts[2].trim()
                    break
                }
            }
        }

        assertEquals("Music", foundTitle)
        assertEquals("Jonathan Peters feat. Maya Azucena", foundArtist)
        assertTrue(
            "Episode 2 dance station track set must include JONATHAN_PETERS_MUSIC",
            "JONATHAN_PETERS_MUSIC" in Rpf3MetadataRepository.eflcVladivostokEp2Tracks
        )
    }

    @Test
    fun rpf7VenueCollectionsTsvParsesExpectedCountsWithoutDuplicates() {
        val tsv = locateMetadataAsset("rpf7_venue_collections.tsv")
        val collections = tsv.useLines(Charsets.UTF_8) { Rpf7VenueCatalog.parseTsv(it) }

        assertEquals(3, collections.size)
        val byId = collections.associateBy { it.collectionId }
        val arcade = byId["rpf7_venue_arcade"]
        val arena = byId["rpf7_venue_arena"]
        val themes = byId["rpf7_venue_themes"]

        assertNotNull(arcade)
        assertNotNull(arena)
        assertNotNull(themes)
        assertEquals(32, arcade!!.tracks.size)
        assertEquals(9, arena!!.tracks.size)
        assertEquals(6, themes!!.tracks.size)

        for (col in collections) {
            assertTrue(col.collectionTitle.isNotBlank())
            assertTrue(col.collectionSubtitle.isNotBlank())
            val seenStems = HashSet<String>()
            for (t in col.tracks) {
                assertTrue(t.subfolder.isNotBlank())
                assertTrue(t.stem.isNotBlank())
                assertTrue(t.artist.isNotBlank())
                assertTrue(t.title.isNotBlank())
                assertTrue(
                    "Duplicate stem '${t.stem}' in collection '${col.collectionId}'",
                    seenStems.add("${t.subfolder}/${t.stem}")
                )
            }
        }
    }

    @Test
    fun rpf3VenueCollectionsTsvParsesExpectedCountsWithoutDuplicates() {
        val tsv = locateMetadataAsset("rpf3_venue_collections.tsv")
        val collections = tsv.useLines(Charsets.UTF_8) { Rpf3VenueCatalog.parseTsv(it) }

        assertEquals(2, collections.size)
        val byId = collections.associateBy { it.collectionId }
        val clubs = byId["rpf3_venue_clubs"]
        val themes = byId["rpf3_venue_themes"]

        assertNotNull(clubs)
        assertNotNull(themes)
        assertEquals(15, clubs!!.tracks.size)
        assertEquals(10, themes!!.tracks.size)

        for (col in collections) {
            assertTrue(col.collectionTitle.isNotBlank())
            assertTrue(col.collectionSubtitle.isNotBlank())
            val seenKeys = HashSet<String>()
            for (t in col.tracks) {
                assertTrue(t.archiveRole.isNotBlank())
                assertTrue(t.entryName.isNotBlank())
                assertTrue(t.artist.isNotBlank())
                assertTrue(t.title.isNotBlank())
                val key = Rpf3VenueCatalog.buildVenueTrackId(t.archiveRole, t.entryName)
                assertTrue("Duplicate key '$key' in collection '${col.collectionId}'", seenKeys.add(key))
            }
        }
    }

    @Test
    fun rpf7CarRadioStemFilterStrictlyIsolatesVenueAndArcadeStems() {
        val excludedStems = listOf(
            "arcade_rc_afterburn",
            "arcade_wr_labrynths_of_decay.awc",
            "ARCADE_BL_TRACK_1",
            "arcade_sm_loop",
            "arcade_ch_title_track_1",
            "battle_mix_warmup",
            "battle_mix_warmup.awc",
            "health_01_bloodsport",
            "health_05_slaves_of_fear_aw_rmx",
            "casino_bossa",
            "td_loading_music",
            "mp_lndp_track_one",
            "mp_lndp_track_two",
            "mp_cr_co_track"
        )
        for (stem in excludedStems) {
            assertTrue("Expected '$stem' to be excluded from car-radio pools", Rpf7RadioStation.isExcludedNonRadioStem(stem))
            assertTrue("Expected '$stem' to be rejected as non-song stem", Rpf7RadioStation.isNonSongStem(stem.lowercase().removeSuffix(".awc")))
        }

        // Valid car-radio music stems must NOT be excluded
        val validRadioSongs = listOf(
            "ap_23_2_df_mix_1",
            "tuner_ap_mix_1",
            "id_rather_be_with_you",
            "act_up",
            "bamboleo"
        )
        for (stem in validRadioSongs) {
            assertFalse("Valid radio song '$stem' must not be flagged as excluded non-radio", Rpf7RadioStation.isExcludedNonRadioStem(stem))
            assertFalse("Valid radio song '$stem' must not be flagged as non-song", Rpf7RadioStation.isNonSongStem(stem))
        }

        // DJ solo / voice banks remain non-song stems without being misclassified as venue exclusions
        assertFalse(Rpf7RadioStation.isExcludedNonRadioStem("dj_mono_solo_dlc_23_2_01"))
        assertTrue(Rpf7RadioStation.isNonSongStem("dj_mono_solo_dlc_23_2_01"))
        assertFalse(Rpf7RadioStation.isExcludedNonRadioStem("intro_10y"))
        assertTrue(Rpf7RadioStation.isNonSongStem("intro_10y"))
    }

    @Test
    fun rpf3Pcm16AndMonoMultiCDetectionDecodingAndWavHeaderMath() {
        // PCM16 entries: wihSize=32 & numStates=0, or bytes >= samples*2
        assertFalse(Rpf3Archive.isMultiCEntryCompressed(wihSize = 32, numStates = 0, numSamplesInBytes = 256_000, numSamples16Bit = 128_000))
        assertFalse(Rpf3Archive.isMultiCEntryCompressed(wihSize = 64, numStates = 4, numSamplesInBytes = 256_000, numSamples16Bit = 128_000))
        // IMA ADPCM entries: wihSize>32, numStates>0, bytes ≈ samples/2
        assertTrue(Rpf3Archive.isMultiCEntryCompressed(wihSize = 136, numStates = 4, numSamplesInBytes = 64_000, numSamples16Bit = 128_000))

        // 1-channel mono PCM16 block copy
        val monoBlock = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x08)
        val monoOut = Rpf3Archive.decodePcm16MultiCBlock(
            blockBytes = monoBlock,
            bytesRead = monoBlock.size,
            ch0ByteOff = 2,
            ch1ByteOff = 2,
            samples = 3,
            outChannels = 1,
            expectedBytes = 6
        )
        assertArrayEquals(byteArrayOf(0x33, 0x44, 0x55, 0x66, 0x77, 0x08), monoOut)

        // 2-channel stereo PCM16 interleaving from planar channel chunks
        val stereoBlock = byteArrayOf(
            0x01, 0x10, 0x02, 0x20, // L0, L1 at offset 0
            0x03, 0x30, 0x04, 0x40  // R0, R1 at offset 4
        )
        val stereoOut = Rpf3Archive.decodePcm16MultiCBlock(
            blockBytes = stereoBlock,
            bytesRead = stereoBlock.size,
            ch0ByteOff = 0,
            ch1ByteOff = 4,
            samples = 2,
            outChannels = 2,
            expectedBytes = 8
        )
        assertArrayEquals(
            byteArrayOf(0x01, 0x10, 0x03, 0x30, 0x02, 0x20, 0x04, 0x40),
            stereoOut
        )

        // 1-channel 32 kHz WAV header + duration math (e.g. 22:43 = 1363s -> 43,616,000 samples -> 87,232,000 bytes)
        val samples = 43_616_000L
        val sampleRate = 32_000
        val pcmBytes = samples * 2L
        val header = Rpf3Archive.buildWavHeaderBytes(pcmDataBytes = pcmBytes, sampleRate = sampleRate, channels = 1)
        assertEquals(44, header.size)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, bb.getShort(22).toInt()) // channels = 1 (mono)
        assertEquals(32_000, bb.getInt(24))      // sampleRate = 32000 Hz
        assertEquals(64_000, bb.getInt(28))      // byteRate = 32000 * 1 * 2
        assertEquals(2, bb.getShort(32).toInt()) // blockAlign = 2
        assertEquals(16, bb.getShort(34).toInt()) // bitsPerSample = 16
        assertEquals(pcmBytes.toInt(), bb.getInt(40))
        assertEquals(1_363_000L, (samples * 1000L) / sampleRate)
    }

    @Test
    fun rpf3CombinedVenuePlanningPreservesDistinctRoleMenuThemesAndHandlesMissingArchives() {
        val tsv = locateMetadataAsset("rpf3_venue_collections.tsv")
        val collections = tsv.useLines(Charsets.UTF_8) { Rpf3VenueCatalog.parseTsv(it) }
        val byId = collections.associateBy { it.collectionId }
        val clubsDef = byId["rpf3_venue_clubs"]!!
        val themesDef = byId["rpf3_venue_themes"]!!

        // Full Combined Gen3.1 set: Base loading + ambient_streams + EP1 + EP2
        val fullEntries = mapOf(
            Rpf3VenueCatalog.ROLE_AMBIENT_STREAMS to setOf("LAP_DANCE_GOLDFRAPP", "IRISH_BARS", "BUSKER"),
            Rpf3VenueCatalog.ROLE_LOADING to setOf("END_CREDITS_THEME_TUNE", "LOADING_TUNE", "MENU_STREAMED"),
            Rpf3VenueCatalog.ROLE_EP1_SFX to setOf("STUBBS_GENTLEMANS_CLUB", "LOADINGTUNE_1", "MENU_STREAMED", "INTRO_MUSIC"),
            Rpf3VenueCatalog.ROLE_EP2_SFX to setOf("HERCULES_CLUB_MIX", "FINALE_JUMP_KELIS", "LOADING_TUNE", "MENU_STREAMED")
        )

        val plannedThemes = Rpf3VenueCatalog.planAvailableTracks(themesDef, fullEntries)
        val themeIds = plannedThemes.map { it.trackId }
        assertTrue("Base MENU_STREAMED must stay distinct", "loading|MENU_STREAMED" in themeIds)
        assertTrue("Episode 1 MENU_STREAMED must stay distinct", "ep1_sfx|MENU_STREAMED" in themeIds)
        assertTrue("Episode 2 MENU_STREAMED must stay distinct", "ep2_sfx|MENU_STREAMED" in themeIds)
        assertTrue("Base LOADING_TUNE must stay distinct", "loading|LOADING_TUNE" in themeIds)
        assertTrue("Episode 2 LOADING_TUNE must stay distinct", "ep2_sfx|LOADING_TUNE" in themeIds)
        assertEquals(themeIds.size, themeIds.toSet().size)

        val plannedClubs = Rpf3VenueCatalog.planAvailableTracks(clubsDef, fullEntries)
        assertEquals(
            listOf(
                "ambient_streams|LAP_DANCE_GOLDFRAPP",
                "ambient_streams|IRISH_BARS",
                "ambient_streams|BUSKER",
                "ep1_sfx|STUBBS_GENTLEMANS_CLUB",
                "ep2_sfx|HERCULES_CLUB_MIX"
            ),
            plannedClubs.map { it.trackId }
        )

        // Optional-archive absence: only EP1 present -> zero crashes, returns only EP1 tracks
        val ep1Only = mapOf(
            Rpf3VenueCatalog.ROLE_EP1_SFX to setOf("STUBBS_GENTLEMANS_CLUB", "MENU_STREAMED")
        )
        assertEquals(
            listOf("ep1_sfx|STUBBS_GENTLEMANS_CLUB"),
            Rpf3VenueCatalog.planAvailableTracks(clubsDef, ep1Only).map { it.trackId }
        )
        assertEquals(
            listOf("ep1_sfx|MENU_STREAMED"),
            Rpf3VenueCatalog.planAvailableTracks(themesDef, ep1Only).map { it.trackId }
        )
    }

    @Test
    fun virtualStationMediaIdsRoundTripWithCombinedPipeDelimitedGroupIds() {
        val combinedGroupId = "rpf3_combined_unified|group_base_01|group_ep_02"
        val rpf3VirtualId = "${TracklistContract.RPF3_AMBIENT_STATION_PREFIX}$combinedGroupId|rpf3_venue_themes"
        val parsedRpf3 = TracklistContract.parseVirtualStationGroupAndCollection(
            rpf3VirtualId,
            TracklistContract.RPF3_AMBIENT_STATION_PREFIX
        )
        assertEquals(combinedGroupId to "rpf3_venue_themes", parsedRpf3)

        // Song media ID round-trip with `::`-free composite track ID
        val songMediaId = TracklistContract.buildSongMediaId(rpf3VirtualId, "ep2_sfx|MENU_STREAMED")
        assertEquals(rpf3VirtualId to "ep2_sfx|MENU_STREAMED", TracklistContract.parseSongMediaId(songMediaId))

        val rpf7VirtualId = "${TracklistContract.RPF7_AMBIENT_STATION_PREFIX}group_rpf7_01|rpf7_venue_arcade"
        assertEquals(
            "group_rpf7_01" to "rpf7_venue_arcade",
            TracklistContract.parseVirtualStationGroupAndCollection(
                rpf7VirtualId,
                TracklistContract.RPF7_AMBIENT_STATION_PREFIX
            )
        )
    }

    @Test
    fun libraryIndexCacheV9AndTracklistCatalogCacheV2RoundTripVenueSources() {
        val tempDir = Files.createTempDirectory("gtradio_gen3_venue_cache_test").toFile()
        try {
            val libFile = File(tempDir, "library_index_cache.bin")
            val venueSource = LibraryIndexCache.CachedArchiveSource(
                rpfUri = "content://doc/dlc_vinewood",
                innerDirFilter = "x64/audio/sfx/dlc_vinewood",
                allowedEntryNames = listOf("health_01_bloodsport.awc", "casino_bossa.awc"),
                looseAwcFiles = listOf(
                    LibraryIndexCache.CachedSimpleFile(
                        uri = "content://doc/dlc_vinewood/health_01_bloodsport.awc",
                        name = "health_01_bloodsport.awc",
                        id = "doc_1",
                        isDirectory = false
                    )
                )
            )
            val index = LibraryIndexCache.CachedLibraryIndex(
                cacheVersion = LibraryIndexCache.CACHE_VERSION,
                rootUri = "content://doc/root",
                audioDirUri = "content://doc/root/Audio",
                themeDirUri = null,
                keyFingerprint = "rpf3=unlocked|rpf7=unlocked",
                groups = listOf(
                    LibraryIndexCache.CachedGroupDescriptor(
                        groupId = "grp_gen32",
                        groupName = "Series 3.2",
                        folderUri = "content://doc/root/Audio/Series32",
                        formatType = "RPF7",
                        generation = 3,
                        stations = emptyList(),
                        rpf7VenueSources = listOf(venueSource)
                    )
                ),
                topLevelFolders = listOf("series32|content://doc/root/Audio/Series32")
            )

            assertEquals(9, LibraryIndexCache.CACHE_VERSION)
            assertTrue(LibraryIndexCache.writeToFile(libFile, index))
            val readLib = LibraryIndexCache.readFromFile(libFile, index.rootUri, index.keyFingerprint)
            assertNotNull(readLib)
            assertEquals(1, readLib!!.groups.size)
            assertEquals(listOf(venueSource), readLib.groups[0].rpf7VenueSources)

            val catFile = File(tempDir, "tracklist_catalog_v2.bin")
            assertEquals(2, TracklistCatalogCache.CACHE_VERSION)
            val fp = "v=2|id=grp_gen32|gen=3|rpf7Venue=1"
            val snap = TracklistCatalogCache.CatalogSnapshot(
                groupId = "grp_gen32",
                groupName = "Series 3.2",
                fingerprint = fp,
                stations = emptyList(),
                talkShows = emptyList(),
                podcastShows = emptyList(),
                virtualCollections = listOf(
                    TracklistCatalogCache.CachedCatalogVirtualCollection(
                        virtualMediaId = "${TracklistContract.RPF7_AMBIENT_STATION_PREFIX}grp_gen32|rpf7_venue_arena",
                        sectionKind = TracklistCatalogCache.VIRTUAL_KIND_AMBIENT,
                        displayName = "Arena War Soundtrack",
                        subtitle = "Original Score by HEALTH",
                        iconUri = null,
                        tracks = listOf(
                            TracklistTrack("health_01_bloodsport", "Bloodsport (World Domination)", "HEALTH", "Arena War Soundtrack", 2023)
                        )
                    )
                )
            )
            assertTrue(TracklistCatalogCache.writeToFile(catFile, snap))
            assertEquals(snap, TracklistCatalogCache.readFromFile(catFile, fp))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
