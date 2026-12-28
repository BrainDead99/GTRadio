package com.sc.gtradio.media.core

import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.GTRadioLogger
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

class ZeroSafBootCachesUnitTest {

    @After
    fun tearDown() {
        AlbumHintRepository.clearMemoryCache()
        TracklistCatalogCache.clearMemory()
        GTRadioLogger.resetVerboseForTest()
    }

    @Test
    fun albumHintBinaryCacheRoundTripsValidatesFingerprintAndHandlesCorruptFile() {
        val tempDir = Files.createTempDirectory("gtradio_hint_cache_test").toFile()
        try {
            val cacheFile = File(tempDir, "album_hints_cache.bin")
            val fp = "v=100|album_hints_gen1.tsv:1234|album_hints_rpf9.tsv:5678"
            val sampleHints = listOf(
                AlbumHint(
                    station = "Station Alpha",
                    artist = "Róisín Murphy",
                    title = "Overpowered",
                    officialAlbum = "Overpowered",
                    year = 2007,
                    status = "EXACT",
                    hintArtist = "",
                    hintAlbum = ""
                ),
                AlbumHint(
                    station = "Station Beta",
                    artist = "The Night Cruisers",
                    title = "Runnin' Free (Radio Edit)",
                    officialAlbum = "Midnight Drive",
                    year = 1986,
                    status = "EXACT",
                    hintArtist = "Night Cruisers",
                    hintAlbum = ""
                )
            )

            assertTrue(AlbumHintRepository.buildIndexAndWriteBinaryCacheForTest(sampleHints, cacheFile, fp))
            assertTrue(cacheFile.isFile && cacheFile.length() > 32L)

            // Exact fingerprint hit restores both exact keys and title buckets
            val loaded = AlbumHintRepository.readBinaryCacheFromFile(cacheFile, fp)
            assertNotNull("Expected binary cache HIT", loaded)
            assertEquals(2, loaded!!.hintCount)
            assertTrue(loaded.hints.isNotEmpty())
            assertTrue(loaded.buckets.isNotEmpty())

            AlbumHintRepository.applyBinaryCacheForTest(loaded)
            val hit1 = AlbumHintRepository.findHintIfLoaded("Roisin Murphy", "Overpowered")
            assertEquals("Overpowered", hit1?.officialAlbum)
            assertEquals(2007, hit1?.year)

            val hit2 = AlbumHintRepository.findHintIfLoaded("Night Cruisers", "Running Free")
            assertEquals("Midnight Drive", hit2?.effectiveAlbum)

            // Fingerprint mismatch -> clean miss
            assertNull(AlbumHintRepository.readBinaryCacheFromFile(cacheFile, "v=101|different"))

            // Corrupt file -> safe null fallback without throwing
            cacheFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05))
            assertNull(AlbumHintRepository.readBinaryCacheFromFile(cacheFile, fp))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun dynamicThemeManifestCacheRoundTripsAndInvalidatesOnRootUriMismatch() {
        val tempDir = Files.createTempDirectory("gtradio_theme_manifest_test").toFile()
        try {
            val manifestFile = File(tempDir, "dynamic_theme_cache.json")
            val libUri = "content://com.android.externalstorage.documents/tree/primary%3ARadioLib"
            val overrideUri = ""
            val entry = DynamicThemeManager.ManifestPackEntry(
                seriesName = "Series 5",
                headerTitle = "Series 5 Radio",
                bgIntervalMs = 8000L,
                bgFadeMs = 1000L,
                headerColor = -0x2F1D0E,
                labelColor = -0x917B65,
                activeTextColor = -0x47301A,
                volumeBarColor = -0x47301A,
                headerFontPath = "/cache/fonts/header.ttf",
                bodyFontPath = "/cache/fonts/body.ttf",
                metadataFontPath = "/cache/fonts/body.ttf",
                portraitBgUris = listOf("content://doc/bg_p1.jpg", "content://doc/bg_p2.jpg"),
                landscapeBgUris = listOf("content://doc/bg_l1.jpg"),
                groupLogoUri = "content://doc/logo.png",
                stationIconUris = mapOf("stationa" to "content://doc/icon_a.png"),
                stationOffIconUris = mapOf("stationa" to "content://doc/icon_a_off.png"),
                noiseSoundUris = listOf("content://doc/static.ogg"),
                layoutStyle = "wheel",
                hasThemeJson = true,
                bleedStatusBar = true,
                accentColor = -0x112233,
                metadataStrokeColor = -0x1000000,
                metadataStrokeWidthDp = 1.5f,
                sfxMode = "click",
                clickSoundUris = listOf("content://doc/click.wav"),
                autoArcAbove = 18,
                showSettingsPanel = true,
                hideArtOnNonSong = false,
                matchAliases = listOf("Series V")
            )
            val data = DynamicThemeManager.ManifestCacheData(
                version = DynamicThemeManager.MANIFEST_CACHE_VERSION,
                libraryRootUri = libUri,
                themeOverrideUri = overrideUri,
                resolvedThemeRootUri = "content://doc/DynamicTheme",
                packs = listOf(entry)
            )

            assertTrue(DynamicThemeManager.writeManifestCacheToFile(manifestFile, data))
            val readBack = DynamicThemeManager.readManifestCacheFromFile(manifestFile, libUri, overrideUri)
            assertNotNull("Expected manifest cache HIT", readBack)
            assertEquals("content://doc/DynamicTheme", readBack!!.resolvedThemeRootUri)
            assertEquals(1, readBack.packs.size)
            assertEquals(entry, readBack.packs[0])

            // Root URI or override URI change cleanly invalidates the manifest
            assertNull(DynamicThemeManager.readManifestCacheFromFile(manifestFile, "content://other/root", overrideUri))
            assertNull(DynamicThemeManager.readManifestCacheFromFile(manifestFile, libUri, "content://override/theme"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun libraryIndexCacheStructuralEqualityIgnoresOrderAndTransientArtWhileDetectingFolderChanges() {
        val st1 = LibraryIndexCache.CachedStationDescriptor(
            mediaId = "st_1",
            name = "Station One",
            fileUri = "content://doc/st1.rpf",
            iconUri = "content://theme/icon1.png"
        )
        val st2 = LibraryIndexCache.CachedStationDescriptor(
            mediaId = "st_2",
            name = "Station Two",
            fileUri = "content://doc/st2.rpf",
            iconUri = null
        )
        val grpA1 = LibraryIndexCache.CachedGroupDescriptor(
            groupId = "grp_old_uuid",
            groupName = "Series A",
            folderUri = "content://doc/Audio/SeriesA",
            formatType = "RPF7",
            generation = 3,
            logoUri = null,
            stations = listOf(st1, st2)
        )
        // Reordered stations + updated artwork URIs + regenerated groupId UUID must STILL be equal (no false changed=true!)
        val grpA2 = grpA1.copy(
            groupId = "grp_new_uuid",
            logoUri = "content://theme/series_a_logo.png",
            stations = listOf(st2.copy(iconUri = "content://theme/icon2.png"), st1.copy(iconUri = null))
        )
        val grpB = LibraryIndexCache.CachedGroupDescriptor(
            groupId = "grp_b",
            groupName = "Series B",
            folderUri = "content://doc/Audio/SeriesB",
            formatType = "RPF9",
            generation = 4,
            stations = listOf(st1)
        )

        assertTrue(
            "Identical libraries with reordered lists or updated artwork URIs must NOT report changed=true",
            LibraryIndexCache.areGroupsStructurallyEqual(listOf(grpA1, grpB), listOf(grpB, grpA2))
        )
        assertFalse(
            "Removing a station must be detected as a genuine structural change",
            LibraryIndexCache.areGroupsStructurallyEqual(
                listOf(grpA1),
                listOf(grpA1.copy(stations = listOf(st1)))
            )
        )

        // Top-level folder diff trigger
        assertFalse(
            LibraryIndexCache.didTopLevelFoldersChange(
                listOf("series_b|uriB", "series_a|uriA"),
                listOf("SERIES_A|uriA", "series_b|uriB")
            )
        )
        assertTrue(
            LibraryIndexCache.didTopLevelFoldersChange(
                listOf("series_a|uriA", "series_b|uriB"),
                listOf("series_a|uriA", "series_b|uriB", "series_c|uriC")
            )
        )
        assertTrue(
            LibraryIndexCache.didTopLevelFoldersChange(
                listOf("series_a|uriA", "series_b|uriB"),
                listOf("series_a|uriA", "series_renamed|uriB")
            )
        )
    }

    @Test
    fun tracklistCatalogCacheBinaryRoundTripAndInvalidation() {
        val tempDir = Files.createTempDirectory("gtradio_tracklist_catalog_test").toFile()
        try {
            val file = File(tempDir, "tracklist_catalog_test.bin")
            val fp = "v=1|id=grp_3|gen=3|n=2"
            val snapshot = TracklistCatalogCache.CatalogSnapshot(
                groupId = "grp_3",
                groupName = "Series 3",
                fingerprint = fp,
                stations = listOf(
                    TracklistCatalogCache.CachedCatalogStation(
                        mediaId = "st_pop",
                        stationName = "Pop Radio",
                        iconUri = "content://doc/pop.png",
                        tracks = listOf(
                            TracklistTrack("trk_01", "Electric Sky", "Synth Duo", "Pop Radio", 2013, skipAlbumArt = false),
                            TracklistTrack("trk_02", "Neon Runner", "Pulse Band", "Pop Radio", 2015, skipAlbumArt = true)
                        )
                    )
                ),
                talkShows = listOf(
                    TracklistCatalogCache.CachedCatalogTalkShow(
                        stationMediaId = "st_talk",
                        showId = "show_1",
                        showTitle = "Morning Debate",
                        host = "Host One",
                        stationLabel = "Talk FM",
                        description = "Daily discussion.",
                        iconUri = "content://doc/talk.png",
                        totalDurationSec = 1200,
                        episodes = listOf(
                            TracklistCatalogCache.CachedCatalogTalkEpisode(
                                audioKey = "ep_1",
                                episodeTitle = "Episode 1",
                                guests = "Guest A",
                                durationSec = 1200,
                                description = "Opening episode."
                            )
                        )
                    )
                ),
                podcastShows = listOf(
                    TracklistCatalogCache.CachedCatalogPodcastShow(
                        channelId = "pod_1",
                        displayName = "Night Pod",
                        host = "Pod Host",
                        description = "Late show.",
                        iconUri = null,
                        totalDurationSec = 900,
                        episodes = listOf(
                            TracklistCatalogCache.CachedCatalogPodcastEpisode(
                                episodeKey = "clip_1",
                                title = "Pilot",
                                effectiveArtist = "Pod Host",
                                guests = "",
                                durationSec = 900,
                                description = "First broadcast."
                            )
                        )
                    )
                ),
                virtualCollections = listOf(
                    TracklistCatalogCache.CachedCatalogVirtualCollection(
                        virtualMediaId = "rpf9_amb_grp_3|venue_1",
                        sectionKind = TracklistCatalogCache.VIRTUAL_KIND_AMBIENT,
                        displayName = "Lounge Venue",
                        subtitle = "1 track",
                        iconUri = null,
                        tracks = listOf(
                            TracklistTrack("amb_1", "Ambient Loop 1", "Lounge Venue", "Lounge Venue", 2026, skipAlbumArt = true)
                        )
                    )
                )
            )

            assertTrue(TracklistCatalogCache.writeToFile(file, snapshot))
            val readBack = TracklistCatalogCache.readFromFile(file, fp)
            assertNotNull("Expected catalog cache HIT", readBack)
            assertEquals(snapshot, readBack)

            // Fingerprint mismatch -> miss
            assertNull(TracklistCatalogCache.readFromFile(file, "v=1|id=grp_3|gen=3|n=3"))

            // Corrupt payload -> safe null fallback
            file.writeBytes(byteArrayOf(0x54, 0x4C, 0x43, 0x43, 0x00, 0x01))
            assertNull(TracklistCatalogCache.readFromFile(file, fp))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun gtRadioLoggerVerboseDefaultsToTrueAndRespectsExplicitFalseOverride() {
        GTRadioLogger.resetVerboseForTest()
        assertTrue("Verbose diagnostic logging must default to ON", GTRadioLogger.DEFAULT_VERBOSE_LOGGING)
        assertTrue("isVerboseEnabled() must return true by default", GTRadioLogger.isVerboseEnabled())

        GTRadioLogger.setVerboseEnabled(false)
        assertFalse("Explicitly disabling verbose logging must be respected", GTRadioLogger.isVerboseEnabled())

        GTRadioLogger.setVerboseEnabled(true)
        assertTrue("Re-enabling verbose logging must be respected", GTRadioLogger.isVerboseEnabled())
    }
}
