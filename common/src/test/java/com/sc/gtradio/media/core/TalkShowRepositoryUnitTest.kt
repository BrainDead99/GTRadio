package com.sc.gtradio.media.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class TalkShowRepositoryUnitTest {

    private fun resolveTalkShowsTsvFile(): File {
        val candidates = listOf(
            File("src/main/assets/metadata/talk_shows.tsv"),
            File("common/src/main/assets/metadata/talk_shows.tsv")
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate talk_shows.tsv from cwd=${File(".").absolutePath}")
    }

    @Before
    fun setUp() {
        TalkShowRepository.clearCacheForTest()
        val file = resolveTalkShowsTsvFile()
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            TalkShowRepository.loadForTest(reader)
        }
    }

    @After
    fun tearDown() {
        TalkShowRepository.clearCacheForTest()
    }

    @Test
    fun parsesAllGen4Rpf9TalkShowsAndPodcastsCleanly() {
        assertTrue(TalkShowRepository.isLoaded())
        val gen4Shows = TalkShowRepository.getCachedShowsForSeries(TalkShowRepository.SERIES_GEN4_RPF9)
        assertEquals("Expected 10 gen4_rpf9 shows (5 talk + 5 podcasts)", 10, gen4Shows.size)

        val talkShows = gen4Shows.filter { it.showId.startsWith("rpf9_talk_") }
        val podcastShows = gen4Shows.filter { it.showId.startsWith("rpf9_podcast_") }
        assertEquals(5, talkShows.size)
        assertEquals(5, podcastShows.size)
        assertEquals(15, talkShows.sumOf { it.episodes.size })
        assertEquals(20, podcastShows.sumOf { it.episodes.size })
        assertEquals(35, gen4Shows.sumOf { it.episodes.size })

        // Every gen4 show and episode must carry non-blank synopsis text
        for (show in gen4Shows) {
            assertTrue("Blank description for ${show.showId}", show.description.isNotBlank())
            for (ep in show.episodes) {
                assertTrue("Blank episode description for ${show.showId}/${ep.audioKey}", ep.description.isNotBlank())
                assertTrue("Expected positive durationSec for ${show.showId}/${ep.audioKey}", ep.durationSec > 0)
            }
        }
    }

    @Test
    fun lookupByShowIdAndEpisodeKeyIsO1AndHandlesPopulatedAndBlankHostsGuests() {
        // Populated hosts
        val bastion = TalkShowRepository.getShowById("rpf9_talk_3101")
        assertNotNull(bastion)
        assertEquals("Richard Bastion", bastion!!.host)
        assertEquals(2, bastion.episodes.size)
        assertNotNull(TalkShowRepository.findEpisode("rpf9_talk_3101", "ep_1"))
        assertNotNull(TalkShowRepository.findEpisode("rpf9_talk_3101", "EP_2"))

        val brick = TalkShowRepository.getShowById("rpf9_talk_3102")
        assertEquals("Dominic \"The Brick\" Brizzolato", brick?.host)

        val drNita = TalkShowRepository.getShowById("rpf9_talk_3401")
        assertEquals("Dr. Nita", drNita?.host)
        assertEquals(4, drNita?.episodes?.size)

        val assetsShow = TalkShowRepository.getShowById("rpf9_talk_3402")
        assertEquals("Tish", assetsShow?.host)
        assertEquals(4, assetsShow?.episodes?.size)

        val otroLado = TalkShowRepository.getShowById("rpf9_talk_3403")
        assertEquals("Enrique \"El Enigma\" Romero", otroLado?.host)
        assertEquals(3, otroLado?.episodes?.size)

        val safeTrap = TalkShowRepository.getShowById("rpf9_podcast_audio_podcast_the_safe_trap")
        assertEquals("Freddie", safeTrap?.host)
        assertEquals(3, safeTrap?.episodes?.size)

        val vcStories = TalkShowRepository.getShowById("rpf9_podcast_audio_podcast_vc_true_stories")
        assertEquals("Nancy Buchanan", vcStories?.host)
        assertEquals("Camila Fuentes", TalkShowRepository.findEpisode(vcStories!!.showId, "tid_11001")?.guests)
        assertEquals("", TalkShowRepository.findEpisode(vcStories.showId, "tid_11002")?.guests)

        val drunkKings = TalkShowRepository.getShowById("rpf9_podcast_audio_podcast_drunk_kings")
        assertEquals("N.O.R.E. & DJ EFN", drunkKings?.host)

        // Unconfirmed/blank podcast hosts remain blank so UI omits "Host: "
        assertEquals("", TalkShowRepository.getShowById("rpf9_podcast_audio_podcast_final_act")?.host)
        assertEquals("", TalkShowRepository.getShowById("rpf9_podcast_audio_podcast_fmm")?.host)

        // Podcast guests populated vs blank + trackId lookup & 1-based order fallback
        val ep403 = TalkShowRepository.findCachedPodcastEpisode("audio_podcast_drunk_kings", 10001, 1)
        assertEquals("The Real Dimez", ep403?.guests)
        val ep404 = TalkShowRepository.findCachedPodcastEpisode("audio_podcast_drunk_kings", 10002, 2)
        assertEquals("DWNPLY", ep404?.guests)
        val ep405 = TalkShowRepository.findCachedPodcastEpisode("audio_podcast_drunk_kings", 10003, 3)
        assertEquals("Wax", ep405?.guests)
        val ep402 = TalkShowRepository.findCachedPodcastEpisode("audio_podcast_drunk_kings", 10004, 4)
        assertEquals("", ep402?.guests)
        val ep406Fallback = TalkShowRepository.findCachedPodcastEpisode("audio_podcast_drunk_kings", -1, 5)
        assertEquals("Stevie J", ep406Fallback?.guests)

        // Dynamic talk showId -> enrichment showId derivation
        assertEquals("rpf9_talk_3101", TalkShowRepository.rpf9TalkShowIdFromDynamicId("rpf9_1a2b3c4d_show_3101"))
        assertEquals("rpf9_talk_3403", TalkShowRepository.rpf9TalkShowIdFromDynamicId("rpf9_deadbeef_show_3403"))
        assertEquals("rpf9_talk_3102", TalkShowRepository.rpf9TalkShowIdFromDynamicId("rpf9_talk_3102"))
        assertNull(TalkShowRepository.rpf9TalkShowIdFromDynamicId("rpf9_deadbeef_show_0"))
        assertNull(TalkShowRepository.rpf9TalkShowIdFromDynamicId("gen2_area_53"))
    }

    @Test
    fun isolatesGen4Rpf9StrictlyFromLegacySeriesLookups() {
        val legacySeries = listOf("gen2", "gen3_rpf3", "gen3_eflc", "gen3_rpf7")
        for (series in legacySeries) {
            val shows = TalkShowRepository.getCachedShowsForSeries(series)
            assertTrue("Expected non-empty legacy series $series", shows.isNotEmpty())
            assertTrue(
                "gen4_rpf9 leaked into $series",
                shows.none {
                    it.seriesKey.equals(TalkShowRepository.SERIES_GEN4_RPF9, ignoreCase = true) ||
                        it.showId.startsWith("rpf9_")
                }
            )
        }

        // Legacy WKTT lookup must never include gen4_rpf9 WKTT rows even though stationKey is radio_wktt
        val legacyWktt = TalkShowRepository.getCachedShowsForSeriesAndStation(
            seriesKeys = listOf("gen3_rpf3", "gen3_eflc"),
            stationKey = "radio_wktt"
        )
        assertTrue(legacyWktt.isNotEmpty())
        assertTrue(legacyWktt.none { it.seriesKey == TalkShowRepository.SERIES_GEN4_RPF9 })
        assertTrue(legacyWktt.none { it.showId.startsWith("rpf9_") })
    }

    @Test
    fun formatsShowMetaAndEpisodeGuestsCleanlyForPopulatedAndBlankValues() {
        assertEquals(
            "Host: Freddie • 3 Episodes • 35:13",
            TracklistContract.formatTalkShowMetaLine(
                host = "Freddie",
                stationLabel = "The Safe Trap",
                isPodcastShow = true,
                episodeCount = 3,
                formattedDuration = "35:13"
            )
        )
        assertEquals(
            "5 Episodes • 40:10",
            TracklistContract.formatTalkShowMetaLine(
                host = "",
                stationLabel = "Drunk Kings",
                isPodcastShow = true,
                episodeCount = 5,
                formattedDuration = "40:10"
            )
        )
        assertFalse(
            TracklistContract.formatTalkShowMetaLine("", "Drunk Kings", true, 5, "40:10").contains("Host:")
        )
        assertEquals(
            "The Wipe • 4 Episodes • 51:52",
            TracklistContract.formatTalkShowMetaLine(
                host = "   ",
                stationLabel = "The Wipe",
                isPodcastShow = false,
                episodeCount = 4,
                formattedDuration = "51:52"
            )
        )
        assertEquals(
            "Host: Richard Bastion • 2 Episodes • 43:31",
            TracklistContract.formatTalkShowMetaLine(
                host = "Richard Bastion",
                stationLabel = "WKTT",
                isPodcastShow = false,
                episodeCount = 2,
                formattedDuration = "43:31"
            )
        )

        assertEquals("Guests: The Real Dimez", TracklistContract.formatTalkEpisodeGuestsLine("The Real Dimez"))
        assertEquals("Guests: Camila Fuentes", TracklistContract.formatTalkEpisodeGuestsLine("Camila Fuentes"))
        assertEquals(
            "Host: Billy Dexter • Guest: Jack Howitzer",
            TracklistContract.formatTalkEpisodeGuestsLine("Host: Billy Dexter • Guest: Jack Howitzer")
        )
        assertEquals("", TracklistContract.formatTalkEpisodeGuestsLine(""))
        assertEquals("", TracklistContract.formatTalkEpisodeGuestsLine("   "))
    }

    @Test
    fun talkStationPerShowHostsNeverDuplicateShowTitle() {
        val stationInfoFile = listOf(
            File("src/main/assets/metadata/station_info.tsv"),
            File("common/src/main/assets/metadata/station_info.tsv")
        ).first { it.isFile }
        StationInfoRepository.loadLinesForTest(stationInfoFile.readLines(Charsets.UTF_8).asSequence())

        // The Wipe per-show host resolution (even if raw trackArtist mistakenly repeats show title)
        val wipeShows = listOf(
            Triple(3401, "ASK DR. NITA", "Dr. Nita"),
            Triple(3402, "SHE GOT ASSETS", "Tish"),
            Triple(3403, "EL OTRO LADO", "Enrique \"El Enigma\" Romero")
        )
        for ((tid, showTitle, expectedHost) in wipeShows) {
            val info = StationInfoRepository.lookupLoaded(
                rawName = "The Wipe",
                era = com.sc.gtradio.media.SeriesEra.GEN4_RPF9,
                currentTrackTitle = showTitle,
                currentTrackArtist = showTitle,
                isTalkStation = true
            )
            assertNotNull("Expected station_info row for The Wipe", info)
            assertEquals("Wrong host for $showTitle", expectedHost, info?.djHost)
            assertFalse("Host must never equal show title", info?.djHost.equals(showTitle, ignoreCase = true))

            val resolvedHost = com.sc.gtradio.media.rpf9.Rpf9MetadataRepository.resolveTalkShowHost(
                trackId = tid,
                showTitle = showTitle,
                rawArtist = showTitle,
                stationFallback = "The Wipe"
            )
            assertEquals("Wrong Rpf9MetadataRepository host for tid=$tid", expectedHost, resolvedHost)
        }

        // WKTT per-show hosts
        val bastionInfo = StationInfoRepository.lookupLoaded(
            rawName = "WKTT",
            era = com.sc.gtradio.media.SeriesEra.GEN4_RPF9,
            currentTrackTitle = "THE RICHARD BASTION SHOW",
            currentTrackArtist = "THE RICHARD BASTION SHOW",
            isTalkStation = true
        )
        assertEquals("Richard Bastion", bastionInfo?.djHost)

        val brickInfo = StationInfoRepository.lookupLoaded(
            rawName = "WKTT",
            era = com.sc.gtradio.media.SeriesEra.GEN4_RPF9,
            currentTrackTitle = "HIT THE BRICKS",
            currentTrackArtist = "HIT THE BRICKS",
            isTalkStation = true
        )
        assertEquals("Dominic \"The Brick\" Brizzolato", brickInfo?.djHost)

        // Unknown talk show where raw trackArtist == showTitle must NOT fall back to duplicating showTitle as host
        val unknownInfo = StationInfoRepository.lookupLoaded(
            rawName = "The Wipe",
            era = com.sc.gtradio.media.SeriesEra.GEN4_RPF9,
            currentTrackTitle = "MYSTERY SHOW",
            currentTrackArtist = "MYSTERY SHOW",
            isTalkStation = true
        )
        assertFalse(
            "Fallback must never repeat show title as host",
            unknownInfo?.djHost.equals("MYSTERY SHOW", ignoreCase = true)
        )
        assertEquals(
            "",
            com.sc.gtradio.media.rpf9.Rpf9MetadataRepository.resolveTalkShowHost(
                trackId = 99999,
                showTitle = "MYSTERY SHOW",
                rawArtist = "MYSTERY SHOW",
                stationFallback = "The Wipe"
            )
        )
    }
}
