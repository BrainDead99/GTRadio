package com.sc.gtradio.media.rpf9

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.DjMarkerWindow
import com.sc.gtradio.media.core.RadioSegmentType
import com.sc.gtradio.media.core.StationInfoRepository
import com.sc.gtradio.media.core.TracklistContract
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.Random

@UnstableApi
class Rpf9ParserUnitTest {

    @Test
    fun joaatMatchesKnownHashes() {
        assertEquals(0x89290E4E.toInt(), Rpf9TextTableParser.joaat("radio_flash_fm"))
        assertEquals(0x53376414, Rpf9TextTableParser.joaat("1302s"))
        assertEquals(0x9DE6F986.toInt(), Rpf9TextTableParser.joaat("1302a"))
        assertEquals(Rpf9AdatParser.MARKER_TYPE_TRACKID, Rpf9TextTableParser.joaat("trackid"))
        assertEquals(Rpf9AdatParser.MARKER_TYPE_DJ, Rpf9TextTableParser.joaat("dj"))
        assertEquals(Rpf9AdatParser.DJ_VAL_INTRO_START, Rpf9TextTableParser.joaat("intro_start"))
        assertEquals(Rpf9AdatParser.DJ_VAL_INTRO_END, Rpf9TextTableParser.joaat("intro_end"))
        assertEquals(Rpf9AdatParser.DJ_VAL_OUTRO_START, Rpf9TextTableParser.joaat("outro_start"))
        assertEquals(Rpf9AdatParser.DJ_VAL_OUTRO_END, Rpf9TextTableParser.joaat("outro_end"))
    }

    @Test
    fun parseChannelRosterFiltersFeedback() {
        val raw = "RBF0\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000" +
            "radio_flash_fm\u0000radio_menu_feedback\u0000audio_mix_haitian\u0000audio_podcast_fmm\u0000"
        val ids = Rpf9TextTableParser.parseChannelRosterRbf0(raw.toByteArray(StandardCharsets.ISO_8859_1))
        assertEquals(listOf("audio_mix_haitian", "audio_podcast_fmm", "radio_flash_fm"), ids)
    }

    @Test
    fun opusPacketDurationMatchesStandardTocBytes() {
        // 0xFC = CELT FB 20 ms stereo, single frame (960 @ 48 kHz)
        assertEquals(960, Rpf9AdatParser.opusPacketFrames48k(byteArrayOf(0xFC.toByte(), 0x00), 0, 2))
        // 0xF8 = CELT FB 20 ms mono, single frame (960 @ 48 kHz)
        assertEquals(960, Rpf9AdatParser.opusPacketFrames48k(byteArrayOf(0xF8.toByte(), 0x00), 0, 2))
    }

    @Test
    fun oggOpusHeadersAndCrcAreWellFormed() {
        val head = Rpf9StreamingDataSource.buildOpusHead(channels = 2, inputSampleRate = 48_000)
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head, 0, 8, StandardCharsets.US_ASCII))
        assertEquals(1, head[8].toInt())
        assertEquals(2, head[9].toInt())
        val bb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(312, bb.getShort(10).toInt() and 0xFFFF)
        assertEquals(48_000, bb.getInt(12))

        val out = ByteArrayOutputStream()
        Rpf9StreamingDataSource.writeOggPage(
            out = out,
            headerType = 0x02,
            granulePos = 0L,
            serial = 0x52504639,
            pageSeq = 0,
            packets = listOf(head)
        )
        val page = out.toByteArray()
        assertEquals("OggS", String(page, 0, 4, StandardCharsets.US_ASCII))
        assertEquals(1, page[26].toInt() and 0xFF)
        assertEquals(19, page[27].toInt() and 0xFF)
        val storedCrc = ByteBuffer.wrap(page, 22, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertNotEquals(0, storedCrc)
        val zeroed = page.copyOf()
        zeroed[22] = 0; zeroed[23] = 0; zeroed[24] = 0; zeroed[25] = 0
        assertEquals(storedCrc, Rpf9StreamingDataSource.computeOggCrc32(zeroed))
    }

    @Test
    fun historyPickerAvoidsImmediateRepeats() {
        val picker = Rpf9HistoryPicker<Int>(maxHistory = 10, rng = Random(42L))
        picker.reset(listOf(1, 2, 3, 4))
        var prev = -1
        repeat(20) {
            val cur = picker.next()
            assertTrue("Expected non-repeat on 4-item pool", cur != prev)
            prev = cur
        }
    }

    @Test
    fun resolveActiveTrackIdHandlesSingleSongsAndContinuousMixes() {
        val singleClip = Rpf9ClipEntry(
            soundHash = 1,
            containerHash29 = 2,
            adatOffset = 0x1000L,
            adatSize = 0x2000,
            durationMs = 210_000L,
            channels = 2,
            sampleRate = 48_000,
            stemCount = 1,
            asciiHint = "TEST_SONG",
            artistHint = "TEST_ARTIST",
            trackMarkers = listOf(
                Rpf9AdatParser.TrackIdMarker(trackId = 6666, frameOffset = 0L, timeMs = 0L),
                Rpf9AdatParser.TrackIdMarker(trackId = 1302, frameOffset = 120_000L, timeMs = 2_500L),
                Rpf9AdatParser.TrackIdMarker(trackId = 6666, frameOffset = 8_640_000L, timeMs = 180_000L)
            ),
            djWindow = DjMarkerWindow()
        )
        assertEquals(1302, singleClip.primaryTrackId)
        assertFalse(singleClip.hasMultipleDistinctTracks())
        assertEquals(1302, singleClip.resolveActiveTrackId(0L, isContinuousMix = false))

        val mixClip = singleClip.copy(
            durationMs = 3_600_000L,
            trackMarkers = listOf(
                Rpf9AdatParser.TrackIdMarker(trackId = 1302, frameOffset = 48_000L, timeMs = 1_000L),
                Rpf9AdatParser.TrackIdMarker(trackId = 6666, frameOffset = 8_640_000L, timeMs = 180_000L),
                Rpf9AdatParser.TrackIdMarker(trackId = 1305, frameOffset = 9_360_000L, timeMs = 195_000L)
            )
        )
        assertTrue(mixClip.hasMultipleDistinctTracks())
        assertEquals(1302, mixClip.resolveActiveTrackId(0L, isContinuousMix = true))
        assertEquals(1302, mixClip.resolveActiveTrackId(60_000L, isContinuousMix = true))
        assertEquals(6666, mixClip.resolveActiveTrackId(185_000L, isContinuousMix = true))
        assertEquals(1305, mixClip.resolveActiveTrackId(200_000L, isContinuousMix = true))
    }

    @Test
    fun stationInfoStrictRpf9ScopingBlocksUnscopedFallback() {
        StationInfoRepository.loadLinesForTest(
            sequenceOf(
                "station_key\tgenre\tdj_host\talt_schedule",
                "flash_fm\t80s POP\tLegacy Host\t",
                "emotion_98_3\tPOWER BALLADS\tLegacy Ballad Host\t",
                "worldwide_fm\tECLECTIC\tLegacy Eclectic Host\t",
                "gen4_rpf9:neon_pulse\tSYNTHWAVE\tGen4 Host\t"
            )
        )

        // gen4-rpf9 must never fall back to unscoped legacy rows
        assertNull(StationInfoRepository.lookupLoaded("Flash FM", era = SeriesEra.GEN4_RPF9))
        assertNull(StationInfoRepository.lookupLoaded("Emotion 98.3", era = SeriesEra.GEN4_RPF9))
        assertNull(
            StationInfoRepository.lookupLoaded(
                rawName = "Worldwide FM",
                era = null,
                stationMediaId = "rpf9_deadbeef_12345678"
            )
        )

        // Explicit gen4_rpf9: rows still match
        val scoped = StationInfoRepository.lookupLoaded("Neon Pulse", era = SeriesEra.GEN4_RPF9)
        assertNotNull(scoped)
        assertEquals("SYNTHWAVE", scoped?.genre)
        assertEquals("Gen4 Host", scoped?.djHost)

        // Legacy unscoped series keep existing lookup behavior
        val legacy = StationInfoRepository.lookupLoaded("Flash FM", era = null)
        assertNotNull(legacy)
        assertEquals("Legacy Host", legacy?.djHost)
    }

    @Test
    fun dynamicThemeSiblingIconFamilyLockedStrictlyToRpf3() {
        val baseRpf3 = DynamicThemeManager.resolveSiblingIconFamily("Radio Series IV")
        val episodesRpf3 = DynamicThemeManager.resolveSiblingIconFamily("Radio Series Episodes")
        assertNotNull(baseRpf3)
        assertEquals(baseRpf3, episodesRpf3)

        assertNull(DynamicThemeManager.resolveSiblingIconFamily("RPF9 Radio"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Gen4 Audio"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Radio Series VI"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Radio Series III"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Radio Series V"))
    }

    private fun testClip(
        adatOffset: Long,
        durationMs: Long,
        trackId: Int = -1
    ): Rpf9ClipEntry {
        val markers = if (trackId > 0) {
            listOf(Rpf9AdatParser.TrackIdMarker(trackId = trackId, frameOffset = 0L, timeMs = 0L))
        } else {
            emptyList()
        }
        return Rpf9ClipEntry(
            soundHash = adatOffset.toInt(),
            containerHash29 = (adatOffset and 0x1FFFFFFFL).toInt(),
            adatOffset = adatOffset,
            adatSize = 0x4000,
            durationMs = durationMs,
            channels = 2,
            sampleRate = 48_000,
            stemCount = 1,
            asciiHint = "",
            artistHint = "",
            trackMarkers = markers,
            djWindow = DjMarkerWindow()
        )
    }

    @Test
    fun podcastPositionalTrackIdRecoveryAndMissingArtistFallback() {
        // 6-episode podcast where episodes 1 (idx 0) and 4 (idx 3) lack 0xBD chunks
        val sixEpisodes = listOf(
            testClip(0x1000L, 665_000L, trackId = -1),
            testClip(0x2000L, 734_000L, trackId = 14002),
            testClip(0x3000L, 640_000L, trackId = 14003),
            testClip(0x4000L, 623_000L, trackId = -1),
            testClip(0x5000L, 642_000L, trackId = 14005),
            testClip(0x6000L, 631_000L, trackId = 14006)
        )
        val titles = mapOf(
            14001 to "Episode Alpha",
            14002 to "Episode Beta",
            14003 to "Episode Gamma",
            14004 to "Episode Delta",
            14005 to "Episode Epsilon",
            14006 to "Episode Zeta",
            12001 to "Act One",
            12002 to "Act Two",
            12003 to "Act Three",
            12004 to "Act Four"
        )
        val artists = mapOf(
            14001 to "Podcast Six",
            14002 to "Podcast Six",
            14003 to "Podcast Six",
            14004 to "Podcast Six",
            14005 to "Podcast Six",
            14006 to "Podcast Six",
            12001 to "Podcast Four",
            12002 to "Podcast Four",
            // 12003 intentionally absent to verify show displayName fallback
            12004 to "Podcast Four"
        )

        assertEquals(14001, Rpf9MetadataRepository.resolvePodcastEpisodeTrackId(sixEpisodes, 0, titles))
        assertEquals(14002, Rpf9MetadataRepository.resolvePodcastEpisodeTrackId(sixEpisodes, 1, titles))
        assertEquals(14004, Rpf9MetadataRepository.resolvePodcastEpisodeTrackId(sixEpisodes, 3, titles))

        val ep1Meta = Rpf9MetadataRepository.resolvePodcastEpisodeMeta(sixEpisodes, "Podcast Six", 0, titles, artists)
        assertEquals(14001, ep1Meta.trackId)
        assertEquals("Episode Alpha", ep1Meta.title)
        assertEquals("Podcast Six", ep1Meta.artist)

        val ep4Meta = Rpf9MetadataRepository.resolvePodcastEpisodeMeta(sixEpisodes, "Podcast Six", 3, titles, artists)
        assertEquals(14004, ep4Meta.trackId)
        assertEquals("Episode Delta", ep4Meta.title)
        assertEquals("Podcast Six", ep4Meta.artist)

        // When text tables are absent, positional inference does not fabricate an unverified ID
        assertEquals(-1, Rpf9MetadataRepository.resolvePodcastEpisodeTrackId(sixEpisodes, 0, emptyMap()))
        val fallbackMeta = Rpf9MetadataRepository.resolvePodcastEpisodeMeta(sixEpisodes, "Podcast Six", 0, emptyMap(), emptyMap())
        assertEquals("Episode 1", fallbackMeta.title)
        assertEquals("Podcast Six", fallbackMeta.artist)

        // Missing <id>A (12003) falls back cleanly to show displayName
        val fourEpisodes = listOf(
            testClip(0xA000L, 797_000L, trackId = 12001),
            testClip(0xB000L, 652_000L, trackId = 12002),
            testClip(0xC000L, 758_000L, trackId = 12003),
            testClip(0xD000L, 850_000L, trackId = 12004)
        )
        val missingArtistMeta = Rpf9MetadataRepository.resolvePodcastEpisodeMeta(fourEpisodes, "Podcast Four", 2, titles, artists)
        assertEquals(12003, missingArtistMeta.trackId)
        assertEquals("Act Three", missingArtistMeta.title)
        assertEquals("Podcast Four", missingArtistMeta.artist)
    }

    @Test
    fun extractTalkShowsGroupsOrderedMultiPartEpisodesAndFiltersShortBumpers() {
        val sharedAdvert1 = testClip(0x90000L, 42_000L, trackId = -1)
        val sharedAdvert2 = testClip(0x91000L, 75_000L, trackId = -1)
        val sharedOffsets = setOf(sharedAdvert1.adatOffset, sharedAdvert2.adatOffset)

        val bumper1 = testClip(0x10000L, 14_000L, trackId = -1)
        val bumper2 = testClip(0x11000L, 34_000L, trackId = -1)

        val show1Ep1Part1 = testClip(0x20000L, 120_000L, trackId = 3101)
        val show1Ep1Part2 = testClip(0x21000L, 240_000L, trackId = 3101)
        val show1Ep1Part3 = testClip(0x22000L, 180_000L, trackId = 3101)

        val show1Ep2Part1 = testClip(0x23000L, 95_000L, trackId = 3101)
        val show1Ep2Part2 = testClip(0x24000L, 310_000L, trackId = 3101)

        val show2Ep1Part1 = testClip(0x30000L, 270_000L, trackId = 3102)
        val show2Ep1Part2 = testClip(0x31000L, 320_000L, trackId = 3102)

        val trackLists = listOf(
            // Bumper list containing one leaked shared advert clip
            Rpf9TrackListEntry(0x01, Rpf9RelParser.TrackCategory.OTHER, listOf(bumper1, sharedAdvert1)),
            // Pure shared advert pool
            Rpf9TrackListEntry(0x02, Rpf9RelParser.TrackCategory.OTHER, listOf(sharedAdvert1, sharedAdvert2)),
            // Show 1 Episode 1 (3 ordered parts)
            Rpf9TrackListEntry(0x03, Rpf9RelParser.TrackCategory.OTHER, listOf(show1Ep1Part1, show1Ep1Part2, show1Ep1Part3)),
            // Short native bumper pool (< 60s, no trackId)
            Rpf9TrackListEntry(0x04, Rpf9RelParser.TrackCategory.OTHER, listOf(bumper2)),
            // Show 1 Episode 2 (2 ordered parts)
            Rpf9TrackListEntry(0x05, Rpf9RelParser.TrackCategory.OTHER, listOf(show1Ep2Part1, show1Ep2Part2)),
            // Show 2 Episode 1 (2 ordered parts)
            Rpf9TrackListEntry(0x06, Rpf9RelParser.TrackCategory.OTHER, listOf(show2Ep1Part1, show2Ep1Part2)),
            // Duplicate TrackList referencing same Show 2 Episode 1 parts (must be deduplicated)
            Rpf9TrackListEntry(0x07, Rpf9RelParser.TrackCategory.OTHER, listOf(show2Ep1Part1, show2Ep1Part2))
        )

        val shows = Rpf9ArchiveScanner.extractTalkShows(
            stationHash = 0x12345678,
            trackLists = trackLists,
            sharedNonNativeOffsets = sharedOffsets,
            trackArtistsById = mapOf(3101 to "Talk Show One", 3102 to "Talk Show Two"),
            trackTitlesById = emptyMap(),
            stationFallbackName = "Talk Station"
        )

        assertEquals(2, shows.size)

        val firstShow = shows[0]
        assertEquals(3101, firstShow.showTrackId)
        assertEquals("Talk Show One", firstShow.showTitle)
        assertEquals(2, firstShow.episodes.size)
        assertEquals(1, firstShow.episodes[0].episodeNumber)
        assertEquals(listOf(0x20000L, 0x21000L, 0x22000L), firstShow.episodes[0].parts.map { it.adatOffset })
        assertEquals(540_000L, firstShow.episodes[0].totalDurationMs)
        assertEquals(2, firstShow.episodes[1].episodeNumber)
        assertEquals(listOf(0x23000L, 0x24000L), firstShow.episodes[1].parts.map { it.adatOffset })
        assertEquals(405_000L, firstShow.episodes[1].totalDurationMs)

        val secondShow = shows[1]
        assertEquals(3102, secondShow.showTrackId)
        assertEquals("Talk Show Two", secondShow.showTitle)
        assertEquals(1, secondShow.episodes.size)
        assertEquals(listOf(0x30000L, 0x31000L), secondShow.episodes[0].parts.map { it.adatOffset })
        assertEquals(590_000L, secondShow.episodes[0].totalDurationMs)
    }

    @Test
    fun podcastVisibilityGuardHidesEmptyOrAbsentPodcasts() {
        assertFalse(Rpf9MetadataRepository.shouldShowPodcastsSection(null))
        assertFalse(Rpf9MetadataRepository.shouldShowPodcastsSection(emptyList()))
        assertFalse(
            Rpf9MetadataRepository.shouldShowPodcastsSection(
                listOf(Rpf9PodcastShowEntry("audio_podcast_empty", "Empty Podcast", emptyList()))
            )
        )
        assertTrue(
            Rpf9MetadataRepository.shouldShowPodcastsSection(
                listOf(
                    Rpf9PodcastShowEntry(
                        channelId = "audio_podcast_sample",
                        displayName = "Sample Podcast",
                        episodes = listOf(testClip(0x50000L, 600_000L, trackId = 10001))
                    )
                )
            )
        )
    }

    @Test
    fun synthesizeFullOggOpusPreservesFullDurationAndMonotonicEosGranule() {
        val blockSize = 4096 // 2 blocks per ADAT page (block 0 sentinel header + block 1 packets)
        val totalPages = 4
        val packetsPerPage = 30
        val totalPackets = totalPages * packetsPerPage // 120 packets * 960 = 115,200 frames (2.400s)
        val totalFramesExpected = (totalPackets * 960L) - 480L // trimmed by 480 frames at tail

        val rawData = ByteArray(totalPages * blockSize)
        for (p in 0 until totalPages) {
            val pageStart = p * blockSize
            val bb = ByteBuffer.wrap(rawData, pageStart, blockSize).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, -1) // sentinel
            bb.putInt(4, 1)  // 1 Stem-0 block (block 1)
            var bp = pageStart + Rpf9AdatParser.PAGE_BLOCK_BYTES
            for (k in 0 until packetsPerPage) {
                val pktLen = 16
                rawData[bp] = (pktLen and 0xFF).toByte()
                rawData[bp + 1] = ((pktLen ushr 8) and 0xFF).toByte()
                rawData[bp + 2] = 0xFC.toByte() // 20ms stereo CELT FB (960 frames @ 48 kHz)
                bp += 2 + pktLen
            }
            rawData[bp] = 0xFF.toByte()
            rawData[bp + 1] = 0xFF.toByte()
        }

        val tmp = File.createTempFile("rpf9_synth_test", ".bin")
        try {
            tmp.writeBytes(rawData)
            val oggBytes = RandomAccessFile(tmp, "r").use { raf ->
                val hdr = Rpf9AdatParser.AdatStreamHeader(
                    adatOffset = 0L,
                    dataAbsOffset = 0L,
                    dataSize = rawData.size,
                    blockCount = totalPages,
                    blockSize = blockSize,
                    stemCount = 1,
                    sampleRate = 48_000,
                    channels = 2,
                    codec = Rpf9AdatParser.CODEC_OPUS,
                    totalInterleavedSamples = totalFramesExpected * 2L,
                    totalFrames = totalFramesExpected,
                    seekInterleaved = LongArray(0)
                )
                Rpf9StreamingDataSource.synthesizeFullOggOpus(raf.channel, hdr, serial = 0x12345678)
            }

            var pos = 0
            var pageCount = 0
            var prevGranule = -1L
            var lastHeaderType = 0
            var lastGranule = 0L
            while (pos < oggBytes.size) {
                assertEquals("OggS", String(oggBytes, pos, 4, StandardCharsets.US_ASCII))
                val headerType = oggBytes[pos + 5].toInt() and 0xFF
                val bb = ByteBuffer.wrap(oggBytes, pos, 27).slice().order(ByteOrder.LITTLE_ENDIAN)
                val granule = bb.getLong(6)
                val numSegs = oggBytes[pos + 26].toInt() and 0xFF
                var bodyLen = 0
                for (s in 0 until numSegs) {
                    bodyLen += oggBytes[pos + 27 + s].toInt() and 0xFF
                }
                val pageLen = 27 + numSegs + bodyLen
                val pageCopy = oggBytes.copyOfRange(pos, pos + pageLen)
                val storedCrc = ByteBuffer.wrap(pageCopy, 22, 4).order(ByteOrder.LITTLE_ENDIAN).int
                pageCopy[22] = 0; pageCopy[23] = 0; pageCopy[24] = 0; pageCopy[25] = 0
                assertEquals("Valid Ogg CRC on page $pageCount", storedCrc, Rpf9StreamingDataSource.computeOggCrc32(pageCopy))

                if (pageCount == 0) {
                    assertEquals(0x02, headerType and 0x02)
                }
                assertTrue("Granule must be monotonic on page $pageCount", granule >= prevGranule)
                prevGranule = granule
                lastHeaderType = headerType
                lastGranule = granule
                pos += pageLen
                pageCount++
            }
            assertEquals(oggBytes.size, pos)
            assertTrue("Expected EOS flag on final Ogg page", (lastHeaderType and 0x04) != 0)
            assertEquals(totalFramesExpected + 312L, lastGranule)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun resolveEffectiveDurationMsPrefersAuthoritativeMetadataOverTruncatedPlayerDuration() {
        // Regression for 5:47 podcast episode (346,941 ms) showing truncated 0:46 player duration
        assertEquals(
            346_941L,
            TracklistContract.resolveEffectiveDurationMs(
                playerDurationMs = 46_000L,
                sessionDurationMs = 346_941L,
                metadataDurationMs = 346_941L,
                currentPositionMs = 47_500L
            )
        )
        // Stale longer player timeline from a previous episode before timeline settles
        assertEquals(
            346_941L,
            TracklistContract.resolveEffectiveDurationMs(
                playerDurationMs = 703_813L,
                sessionDurationMs = 346_941L,
                metadataDurationMs = 346_941L,
                currentPositionMs = 0L
            )
        )
        // Standard music track where metadata duration is initially 0
        assertEquals(
            215_000L,
            TracklistContract.resolveEffectiveDurationMs(
                playerDurationMs = 215_000L,
                sessionDurationMs = 0L,
                metadataDurationMs = 0L,
                currentPositionMs = 12_000L
            )
        )
        // Unset player duration falls back cleanly to metadata duration
        assertEquals(
            346_941L,
            TracklistContract.resolveEffectiveDurationMs(
                playerDurationMs = C.TIME_UNSET,
                sessionDurationMs = 0L,
                metadataDurationMs = 346_941L,
                currentPositionMs = 0L
            )
        )
    }

    @Test
    fun resolveSpokenWordFlagsPreservesTalkControlsAcrossPodcastToTalkTransitions() {
        // Switching from Podcast to multi-part Talk Radio while stale sessionExtras still has podcast=true
        assertEquals(
            true to false,
            TracklistContract.resolveSpokenWordFlags(
                nowPlayingMediaId = "${TracklistContract.TALK_EPISODE_PREFIX}st1::show1::tl_1234",
                nowPlayingIsTalk = true,
                nowPlayingIsPodcast = false,
                sessionIsTalk = true,
                sessionIsPodcast = true,
                stateIsTalk = true,
                stateIsPodcast = true
            )
        )
        // Switching from Podcast to Talk Radio even if sessionExtras transiently dropped talk flag
        assertEquals(
            true to false,
            TracklistContract.resolveSpokenWordFlags(
                nowPlayingMediaId = "${TracklistContract.TALK_EPISODE_PREFIX}st1::show2::tl_5678",
                nowPlayingIsTalk = true,
                nowPlayingIsPodcast = false,
                sessionIsTalk = false,
                sessionIsPodcast = false,
                stateIsTalk = false,
                stateIsPodcast = false
            )
        )
        // Podcast episode reports both talk=true and podcast=true
        assertEquals(
            true to true,
            TracklistContract.resolveSpokenWordFlags(
                nowPlayingMediaId = "${TracklistContract.PODCAST_EPISODE_PREFIX}grp1::pod1::1d3727000",
                nowPlayingIsTalk = true,
                nowPlayingIsPodcast = true,
                sessionIsTalk = false,
                sessionIsPodcast = false,
                stateIsTalk = false,
                stateIsPodcast = false
            )
        )
        // Switching from Talk Radio / Podcast to a regular music song clears spoken-word controls immediately
        assertEquals(
            false to false,
            TracklistContract.resolveSpokenWordFlags(
                nowPlayingMediaId = "${TracklistContract.SONG_PREFIX}st2::track_01",
                nowPlayingIsTalk = false,
                nowPlayingIsPodcast = false,
                sessionIsTalk = true,
                sessionIsPodcast = true,
                stateIsTalk = true,
                stateIsPodcast = true
            )
        )
        // Fallback to sessionExtras when nowPlaying has not bound a mediaId yet
        assertEquals(
            true to false,
            TracklistContract.resolveSpokenWordFlags(
                nowPlayingMediaId = null,
                nowPlayingIsTalk = null,
                nowPlayingIsPodcast = null,
                sessionIsTalk = true,
                sessionIsPodcast = false,
                stateIsTalk = false,
                stateIsPodcast = false
            )
        )
    }

    @Test
    fun mergeMissingTrackIdEntriesFillsGapsWithoutOverridingPrimaryPool() {
        val primaryTitles = mapOf(
            1001 to "Primary Song",
            12003 to "Primary Episode Title"
        )
        val primaryArtists = mapOf(
            1001 to "Primary Artist",
            1128 to "Primary Only Artist"
        )
        val fallbackTable = mapOf(
            Rpf9TextTableParser.joaat("1001s") to "Should Not Override Title",
            Rpf9TextTableParser.joaat("1001a") to "Should Not Override Artist",
            Rpf9TextTableParser.joaat("1128s") to "Recovered Title",
            Rpf9TextTableParser.joaat("2041a") to "Recovered Full Artist",
            Rpf9TextTableParser.joaat("2041s") to "Recovered Full Title",
            Rpf9TextTableParser.joaat("12003a") to "Recovered Show Host"
        )

        val (mergedTitles, mergedArtists) = Rpf9TextTableParser.mergeMissingTrackIdEntries(
            primaryTitles = primaryTitles,
            primaryArtists = primaryArtists,
            fallbackTable = fallbackTable
        )

        // Existing primary entries must never be overwritten
        assertEquals("Primary Song", mergedTitles[1001])
        assertEquals("Primary Artist", mergedArtists[1001])

        // Missing-title-only, missing-artist-only, and missing-both IDs are dynamically recovered
        assertEquals("Primary Only Artist", mergedArtists[1128])
        assertEquals("Recovered Title", mergedTitles[1128])
        assertEquals("Recovered Full Artist", mergedArtists[2041])
        assertEquals("Recovered Full Title", mergedTitles[2041])
        assertEquals("Recovered Show Host", mergedArtists[12003])
        assertEquals("Primary Episode Title", mergedTitles[12003])
    }

    @Test
    fun classifyCategoryMapsSecondaryMode2PoolToMusic() {
        assertEquals(Rpf9RelParser.TrackCategory.MUSIC, Rpf9RelParser.classifyCategory(Rpf9RelParser.CAT_MUSIC))
        assertEquals(Rpf9RelParser.TrackCategory.MUSIC_NIGHT, Rpf9RelParser.classifyCategory(Rpf9RelParser.CAT_MUSIC_NIGHT))
        assertEquals(Rpf9RelParser.TrackCategory.MUSIC, Rpf9RelParser.classifyCategory(0x59AFA5B6))
        assertEquals(Rpf9RelParser.TrackCategory.MUSIC, Rpf9RelParser.classifyCategory(Rpf9RelParser.CAT_MUSIC_SECONDARY))
    }

    @Test
    fun collectMusicSongsIncludesDayNightAndContinuousMixMarkersAndSkipsTalk() {
        val discreteDay = testClip(0x1000L, 210_000L, trackId = 1001)
        val discreteNight = testClip(0x2000L, 220_000L, trackId = 1002)
        val mixClip = testClip(0x3000L, 3_600_000L, trackId = -1).copy(
            trackMarkers = listOf(
                Rpf9AdatParser.TrackIdMarker(trackId = 6666, frameOffset = 0L, timeMs = 0L),
                Rpf9AdatParser.TrackIdMarker(trackId = 1003, frameOffset = 48_000L, timeMs = 1_000L),
                Rpf9AdatParser.TrackIdMarker(trackId = 1001, frameOffset = 4_800_000L, timeMs = 100_000L), // shared duplicate
                Rpf9AdatParser.TrackIdMarker(trackId = 1004, frameOffset = 9_600_000L, timeMs = 200_000L)
            )
        )
        val talkClip = testClip(0x4000L, 300_000L, trackId = 3101)

        val stations = listOf(
            Rpf9StationEntry(
                stationHash = 1,
                displayNameHash = 1,
                displayName = "Music Station",
                wheelPosition = 1000,
                volumeOffsetDb = 0f,
                isTalkStation = false,
                isContinuousMix = false,
                trackLists = listOf(
                    Rpf9TrackListEntry(10, Rpf9RelParser.TrackCategory.MUSIC, listOf(discreteDay)),
                    Rpf9TrackListEntry(11, Rpf9RelParser.TrackCategory.MUSIC_NIGHT, listOf(discreteNight))
                )
            ),
            Rpf9StationEntry(
                stationHash = 2,
                displayNameHash = 2,
                displayName = "Mix Station",
                wheelPosition = 2000,
                volumeOffsetDb = 0f,
                isTalkStation = false,
                isContinuousMix = true,
                trackLists = listOf(
                    Rpf9TrackListEntry(20, Rpf9RelParser.TrackCategory.MUSIC, listOf(mixClip))
                )
            ),
            Rpf9StationEntry(
                stationHash = 3,
                displayNameHash = 3,
                displayName = "Talk Station",
                wheelPosition = 3000,
                volumeOffsetDb = 0f,
                isTalkStation = true,
                isContinuousMix = false,
                trackLists = listOf(
                    Rpf9TrackListEntry(30, Rpf9RelParser.TrackCategory.MUSIC, listOf(talkClip))
                )
            )
        )
        val titles = mapOf(1001 to "Song One", 1002 to "Song Two", 1003 to "Mix Alpha", 1004 to "Mix Beta", 3101 to "Talk Show")
        val artists = mapOf(1001 to "Artist One", 1002 to "Artist Two", 1003 to "Artist Three", 1004 to "Artist Four", 3101 to "Host")

        val songs = Rpf9MetadataRepository.collectMusicSongs(stations, titles, artists)
        assertEquals(
            listOf(
                "Artist One" to "Song One",
                "Artist Two" to "Song Two",
                "Artist Three" to "Mix Alpha",
                "Artist Four" to "Mix Beta"
            ),
            songs
        )
    }

    @Test
    fun murmurHash3X64_128H1MatchesGoldenHashesAndUnsignedBinarySearch() {
        val hSymphony = Rpf9TtpfIconLoader.murmurHash3X64_128H1("radio_symphony_fm")
        val hFlash = Rpf9TtpfIconLoader.murmurHash3X64_128H1("radio_flash_fm")
        val hVault = Rpf9TtpfIconLoader.murmurHash3X64_128H1("audio_mix_the_vault")

        assertEquals(-0x6673183508649489L, hSymphony) // 0x998CE7CAF79B6B77u
        assertEquals(0x3DEBA55F48DFF63CL, hFlash)
        assertEquals(0x718DC4E912037335L, hVault)

        // Unsigned sort order: 0x3DEB... < 0x718D... < 0x998C... (high bit set => negative signed Long)
        val sorted = longArrayOf(hFlash, hVault, hSymphony)
        assertEquals(0, Rpf9TtpfIconLoader.binarySearchUnsignedHash(sorted, hFlash))
        assertEquals(1, Rpf9TtpfIconLoader.binarySearchUnsignedHash(sorted, hVault))
        assertEquals(2, Rpf9TtpfIconLoader.binarySearchUnsignedHash(sorted, hSymphony))
        assertEquals(-1, Rpf9TtpfIconLoader.binarySearchUnsignedHash(sorted, 0x123456789ABCDEF0L))
    }

    @Test
    fun sw4kbDeswizzleIsBijectiveForBc1AndBc7Surfaces() {
        // 256x256 => 64x64 = 4,096 blocks
        val totalBlocks = 64 * 64

        // 1) BC1 (8 B/block, 32x16 micro-tiles)
        val rawBc1 = ByteArray(totalBlocks * 8)
        for (i in 0 until totalBlocks) {
            ByteBuffer.wrap(rawBc1, i * 8, 8).order(ByteOrder.LITTLE_ENDIAN).putInt(i).putInt(i xor 0x5A5A)
        }
        val linBc1 = Rpf9TtpfIconLoader.deswizzleBc1Sw4kb(rawBc1, 256, 256)
        assertNotNull(linBc1)
        val seenBc1 = HashSet<Int>(totalBlocks * 2)
        for (dst in 0 until totalBlocks) {
            val bb = ByteBuffer.wrap(linBc1!!, dst * 8, 8).order(ByteOrder.LITTLE_ENDIAN)
            val id = bb.int
            val tag = bb.int
            assertEquals(id xor 0x5A5A, tag)
            assertTrue("BC1 block $id out of bounds", id in 0 until totalBlocks)
            assertTrue("Duplicate BC1 block $id", seenBc1.add(id))
        }
        assertEquals(totalBlocks, seenBc1.size)

        // Spot-check BC1 bit order (LSB->MSB): x0, y0, y1, x1, x2, y2, x3, y3, x4
        // (bx=1, by=0) -> src=1; (bx=0, by=1) -> src=2; (bx=0, by=2) -> src=4; (bx=2, by=0) -> src=8
        assertEquals(1, ByteBuffer.wrap(linBc1!!, 1 * 8, 4).order(ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(2, ByteBuffer.wrap(linBc1, 64 * 8, 4).order(ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(4, ByteBuffer.wrap(linBc1, 128 * 8, 4).order(ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(8, ByteBuffer.wrap(linBc1, 2 * 8, 4).order(ByteOrder.LITTLE_ENDIAN).int)

        // 2) BC7 / BC3 (16 B/block, 16x16 micro-tiles)
        val rawBc7 = ByteArray(totalBlocks * 16)
        for (i in 0 until totalBlocks) {
            ByteBuffer.wrap(rawBc7, i * 16, 16).order(ByteOrder.LITTLE_ENDIAN).putInt(i).putInt(i xor 0x3C3C)
        }
        val linBc7 = Rpf9TtpfIconLoader.deswizzle16ByteSw4kb(rawBc7, 256, 256)
        assertNotNull(linBc7)
        val seenBc7 = HashSet<Int>(totalBlocks * 2)
        for (dst in 0 until totalBlocks) {
            val bb = ByteBuffer.wrap(linBc7!!, dst * 16, 16).order(ByteOrder.LITTLE_ENDIAN)
            val id = bb.int
            val tag = bb.int
            assertEquals(id xor 0x3C3C, tag)
            assertTrue("BC7 block $id out of bounds", id in 0 until totalBlocks)
            assertTrue("Duplicate BC7 block $id", seenBc7.add(id))
        }
        assertEquals(totalBlocks, seenBc7.size)

        // Spot-check BC7 bit order (LSB->MSB): y0, y1, x0, x1, y2, x2, y3, x3
        // (bx=0, by=1) -> src=1; (bx=0, by=2) -> src=2; (bx=1, by=0) -> src=4; (bx=2, by=0) -> src=8
        assertEquals(1, ByteBuffer.wrap(linBc7!!, 64 * 16, 4).order(ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(2, ByteBuffer.wrap(linBc7, 128 * 16, 4).order(ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(4, ByteBuffer.wrap(linBc7, 1 * 16, 4).order(ByteOrder.LITTLE_ENDIAN).int)
        assertEquals(8, ByteBuffer.wrap(linBc7, 2 * 16, 4).order(ByteOrder.LITTLE_ENDIAN).int)
    }

    @Test
    fun parsesSyntheticRds5EtpfExtractsZlibAndSkipsNonZlibGracefully() {
        fun zlibCompress(input: ByteArray): ByteArray {
            val def = java.util.zip.Deflater()
            def.setInput(input)
            def.finish()
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            def.end()
            return out.toByteArray()
        }

        // Build synthetic RDS5 + ETPF file with 2 textures:
        //  - tex 0 ("radio_flash_fm", 256x256 BC1, codec=0x20 zlib, vpage=0x10)
        //  - tex 1 ("audio_mix_the_vault", 256x256 BC7, codec=0x1C non-zlib, vpage=0x18)
        val idZlib = "radio_flash_fm"
        val idNonZlib = "audio_mix_the_vault"
        val h0 = Rpf9TtpfIconLoader.murmurHash3X64_128H1(idZlib)
        val h1 = Rpf9TtpfIconLoader.murmurHash3X64_128H1(idNonZlib)
        assertTrue(Rpf9TtpfIconLoader.unsignedCompareLong(h0, h1) < 0)

        val bc1Raw = ByteArray(32_768)
        for (i in 0 until 4096) {
            ByteBuffer.wrap(bc1Raw, i * 8, 8).order(ByteOrder.LITTLE_ENDIAN).putInt(0x10000 + i)
        }
        val zPayload = zlibCompress(bc1Raw)
        val zAlignedLen = ((zPayload.size + 255) / 256) * 256
        val zTailPad = zAlignedLen - zPayload.size

        val nonZlibPayload = ByteArray(200) { (it and 0xFF).toByte() }
        val nonZlibAlignedLen = 256
        val nonZlibTailPad = nonZlibAlignedLen - nonZlibPayload.size

        val etpfOff = 0x100
        val chunk0Off = 0x200
        val chunk1Off = chunk0Off + zAlignedLen
        val endOff = chunk1Off + nonZlibAlignedLen
        val fileBytes = ByteArray(endOff)
        val bb = ByteBuffer.wrap(fileBytes).order(ByteOrder.LITTLE_ENDIAN)

        // RDS5 header (24 bytes): numChunks=4 (chunk0, chunk1, end sentinel, trailing 0 row)
        bb.putInt(0, Rpf9TtpfIconLoader.MAGIC_RDS5)
        bb.putInt(4, 4)
        bb.putInt(8, 0x28000)
        bb.putInt(12, 0)
        bb.putInt(16, etpfOff ushr 8)
        bb.putInt(20, 0)

        // Chunk 0 (vpage = 0x11 -> low2 = 1, hi20 = 4; codec = 0x20)
        val vpage0 = 0x11
        val w0_0 = (chunk0Off ushr 8) or (0x20 shl 24) or ((vpage0 and 3) shl 30)
        val w1_0 = (vpage0 ushr 2) or (zTailPad shl 20)
        bb.putInt(24, w0_0)
        bb.putInt(28, w1_0)

        // Chunk 1 (vpage = 0x19 -> low2 = 1, hi20 = 6; codec = 0x1C)
        val vpage1 = 0x19
        val w0_1 = (chunk1Off ushr 8) or (0x1C shl 24) or ((vpage1 and 3) shl 30)
        val w1_1 = (vpage1 ushr 2) or (nonZlibTailPad shl 20)
        bb.putInt(32, w0_1)
        bb.putInt(36, w1_1)

        // End sentinel row
        val vpageEnd = 0x29
        bb.putInt(40, (endOff ushr 8) or ((vpageEnd and 3) shl 30))
        bb.putInt(44, vpageEnd ushr 2)
        // Row 3 remains all zeros

        // ETPF header at 0x100
        bb.putInt(etpfOff, Rpf9TtpfIconLoader.MAGIC_ETPF)
        bb.putInt(etpfOff + 4, 1)
        bb.putInt(etpfOff + 8, 2)
        bb.putInt(etpfOff + 12, 0)

        // Descriptor 0: 256x256, dxgi=71 (BC1), tileMode=1, vpage=vpage0
        val d0_256 = 255 or (255 shl 14) or (1 shl 28)
        bb.putInt(etpfOff + 16, d0_256)
        bb.putInt(etpfOff + 20, (Rpf9TtpfIconLoader.DXGI_BC1_UNORM shl 3) or (1 shl 24))
        bb.putInt(etpfOff + 24, vpage0)
        bb.putInt(etpfOff + 28, 0)

        // Descriptor 1: 256x256, dxgi=98 (BC7), tileMode=1, vpage=vpage1
        bb.putInt(etpfOff + 32, d0_256)
        bb.putInt(etpfOff + 36, (Rpf9TtpfIconLoader.DXGI_BC7_UNORM shl 3) or (1 shl 24))
        bb.putInt(etpfOff + 40, vpage1)
        bb.putInt(etpfOff + 44, 0)

        // Sorted 64-bit hashes at etpfOff + 16 + 2*16
        bb.putLong(etpfOff + 48, h0)
        bb.putLong(etpfOff + 56, h1)

        System.arraycopy(zPayload, 0, fileBytes, chunk0Off, zPayload.size)
        System.arraycopy(nonZlibPayload, 0, fileBytes, chunk1Off, nonZlibPayload.size)

        val tmp = File.createTempFile("rpf9_ttpf_test", ".ttpf")
        try {
            tmp.writeBytes(fileBytes)
            RandomAccessFile(tmp, "r").use { raf ->
                val parsed = Rpf9TtpfIconLoader.parseTtpfIndex(raf.channel)
                assertNotNull(parsed)
                assertEquals(2, parsed!!.chunks.size)
                assertEquals(2, parsed.textures.size)

                val res0 = Rpf9TtpfIconLoader.extractLinearBcSurface(raf.channel, parsed, idZlib)
                assertTrue(res0 is Rpf9TtpfIconLoader.ExtractSurfaceResult.Decoded)
                val dec = res0 as Rpf9TtpfIconLoader.ExtractSurfaceResult.Decoded
                assertEquals(256, dec.texture.width)
                assertEquals(256, dec.texture.height)
                assertEquals(Rpf9TtpfIconLoader.DXGI_BC1_UNORM, dec.texture.dxgiFormat)
                assertEquals(32_768, dec.linearBlocks.size)
                // (bx=1, by=0) in linear output came from swizzled block 1 (0x10001)
                assertEquals(0x10001, ByteBuffer.wrap(dec.linearBlocks, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int)

                val res1 = Rpf9TtpfIconLoader.extractLinearBcSurface(raf.channel, parsed, idNonZlib)
                assertTrue(res1 is Rpf9TtpfIconLoader.ExtractSurfaceResult.SkippedNonZlib)
                val skip = res1 as Rpf9TtpfIconLoader.ExtractSurfaceResult.SkippedNonZlib
                assertEquals(0x1C, skip.codec)
                assertEquals(nonZlibPayload.size, skip.compSize)

                val resMissing = Rpf9TtpfIconLoader.extractLinearBcSurface(raf.channel, parsed, "radio_does_not_exist")
                assertTrue(resMissing is Rpf9TtpfIconLoader.ExtractSurfaceResult.NotFound)
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun cachedIconDirectoryResolvesAfterSourceArchiveDeletion() {
        val tempDir = File(System.getProperty("java.io.tmpdir"), "rpf9_icon_cache_test_${System.nanoTime()}")
        assertTrue(tempDir.mkdirs())
        try {
            val fakePng = ByteArray(128) { 0x42 }
            val flashFile = File(tempDir, "radio_flash_fm.png").apply { writeBytes(fakePng) }
            val podFile = File(tempDir, "audio_podcast_drunk_kings.png").apply { writeBytes(fakePng) }
            val vaultOverride = File(tempDir, "the_vault_radio.png").apply { writeBytes(fakePng) }
            File(tempDir, "manifest.tsv").writeText(
                "radio_flash_fm\tFlash FM\n" +
                    "audio_podcast_drunk_kings\tDrunk Kings\n"
            )

            // Hydrate strictly from cache directory (simulating warm boot after ttdb_ui.ttpf is deleted)
            val lookup = Rpf9TtpfIconLoader.loadCachedIconsFromDir(tempDir)
            assertEquals(flashFile.name, Rpf9TtpfIconLoader.resolveFromLookupMap(lookup, "Flash FM")?.name)
            assertEquals(flashFile.name, Rpf9TtpfIconLoader.resolveFromLookupMap(lookup, "radio_flash_fm")?.name)
            assertEquals(podFile.name, Rpf9TtpfIconLoader.resolveFromLookupMap(lookup, "Drunk Kings")?.name)
            assertEquals(podFile.name, Rpf9TtpfIconLoader.resolveFromLookupMap(lookup, "audio_podcast_drunk_kings")?.name)
            // User-dropped icons/ override resolves both "The Vault Radio" and "The Vault"
            assertEquals(vaultOverride.name, Rpf9TtpfIconLoader.resolveFromLookupMap(lookup, "The Vault Radio")?.name)
            assertEquals(vaultOverride.name, Rpf9TtpfIconLoader.resolveFromLookupMap(lookup, "The Vault")?.name)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ── Stage 4B (Dual-Mode, Cache v5, Speech Banks, cid=7, Unmixed Resolution) Tests ──

    @Test
    fun speech2CommonV18VoiceParsingAndWaveClassification() {
        // Verify joaatPartial + joaatFinalize equivalence with full joaat
        val pIntro = Rpf9SpeechParser.PARTIAL_DJ_INTRO
        assertEquals(0x166B08EF, pIntro)
        assertEquals(
            Rpf9TextTableParser.joaat("dj_intro_01") and 0x1FFFFFFF,
            Rpf9SpeechParser.expandContextWaveHashes29(pIntro, 1)[0]
        )
        assertEquals(
            Rpf9TextTableParser.joaat("dj_to_news_02") and 0x1FFFFFFF,
            Rpf9SpeechParser.expandContextWaveHashes29(Rpf9SpeechParser.PARTIAL_DJ_TO_NEWS, 2)[1]
        )

        // Build synthetic speech2_common v18 binary REL container (terminates after object table)
        val voiceHash = 0x1234ABCD
        val pTrackIntro = Rpf9TextTableParser.joaatPartial("dj_intro_SAMPLE_TRACK")
        val contexts = listOf(
            Triple(Rpf9SpeechParser.PARTIAL_DJ_INTRO, 4, 2),
            Triple(Rpf9SpeechParser.PARTIAL_DJ_TO_NEWS, 4, 1),
            Triple(Rpf9SpeechParser.PARTIAL_DJ_TOD_MORNING, 4, 1),
            Triple(Rpf9SpeechParser.PARTIAL_DJ_WEATHER_BAD, 4, 1),
            Triple(pTrackIntro, 4, 1)
        )
        val objSize = 4 + contexts.size * 8
        val dataSize = 4 + objSize // 4-byte changelist + 1 voice object
        val relBytes = ByteArray(8 + dataSize + 4 + 4 + 4 + 8)
        val bb = ByteBuffer.wrap(relBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, Rpf9SpeechParser.REL_VERSION_SPEECH2)
        bb.putInt(4, dataSize)
        bb.putInt(8, 0x045A88EA) // changelist
        val objAbs = 12
        bb.putInt(objAbs, contexts.size)
        for ((idx, triple) in contexts.withIndex()) {
            val eOff = objAbs + 4 + idx * 8
            bb.putInt(eOff, triple.first)
            bb.putShort(eOff + 4, triple.second.toShort())
            bb.putShort(eOff + 6, triple.third.toShort())
        }
        var p = 8 + dataSize
        bb.putInt(p, 0); p += 4 // sec1Len
        bb.putInt(p, 0); p += 4 // sec2Len
        bb.putInt(p, 1); p += 4 // numObjs
        bb.putInt(p, voiceHash)
        bb.putInt(p + 4, 4) // relOffset inside data section (after changelist)

        val parsed = Rpf9SpeechParser.parseSpeech2Rel(relBytes, radioBanksOnly = true)
        assertEquals(1, parsed.size)
        val voice = parsed[voiceHash]
        assertNotNull(voice)
        assertEquals(4, voice!!.bankIndex)
        assertEquals(5, voice.contexts.size)

        // Also include an unregistered track outro wave (verifying direct cid=12 hash recovery)
        val unregisteredOutroH29 = Rpf9TextTableParser.joaat("dj_outro_SAMPLE_TRACK_01") and 0x1FFFFFFF
        val bankWaves = listOf(
            Rpf9AdatParser.BankWaveHeader(0, Rpf9TextTableParser.joaat("dj_intro_01") and 0x1FFFFFFF, 0x200, 1024, 48_000L, 48_000, 1, 0x0B),
            Rpf9AdatParser.BankWaveHeader(1, Rpf9TextTableParser.joaat("dj_to_news_01") and 0x1FFFFFFF, 0x600, 1024, 48_000L, 48_000, 1, 0x0B),
            Rpf9AdatParser.BankWaveHeader(2, Rpf9TextTableParser.joaat("dj_tod_morning_01") and 0x1FFFFFFF, 0xA00, 1024, 48_000L, 48_000, 1, 0x0B),
            Rpf9AdatParser.BankWaveHeader(3, Rpf9TextTableParser.joaat("dj_weather_bad_01") and 0x1FFFFFFF, 0xE00, 1024, 48_000L, 48_000, 1, 0x0B),
            Rpf9AdatParser.BankWaveHeader(4, Rpf9TextTableParser.joaat("dj_intro_SAMPLE_TRACK_01") and 0x1FFFFFFF, 0x1200, 1024, 48_000L, 48_000, 1, 0x0B),
            Rpf9AdatParser.BankWaveHeader(5, unregisteredOutroH29, 0x1600, 1024, 48_000L, 48_000, 2, 0x0B)
        )
        val sampleTrack = testClip(0x5000L, 180_000L, trackId = 7001).copy(asciiHint = "SAMPLE_TRACK")
        val classified = Rpf9SpeechParser.classifyBankWaves(
            fileIndex = 2,
            adatOffset = 0x4000L,
            bankWaves = bankWaves,
            voiceTable = voice,
            stationMusicClips = listOf(sampleTrack),
            trackTitlesById = mapOf(7001 to "Sample Track")
        )
        assertEquals(6, classified.size)
        assertEquals(Rpf9SpeechCategory.GENERIC_INTRO, classified[0].category)
        assertEquals(Rpf9SpeechCategory.TO_NEWS, classified[1].category)
        assertEquals(Rpf9SpeechCategory.TOD_MORNING, classified[2].category)
        assertEquals(Rpf9SpeechCategory.WEATHER_BAD, classified[3].category)
        assertEquals(Rpf9SpeechCategory.TRACK_INTRO, classified[4].category)
        assertEquals(Rpf9SpeechParser.speechTrackKey(sampleTrack), classified[4].targetTrackKey)
        assertEquals(Rpf9SpeechCategory.TRACK_OUTRO, classified[5].category)
        assertEquals(Rpf9SpeechParser.speechTrackKey(sampleTrack), classified[5].targetTrackKey)
        assertEquals(2, classified[5].channels)
        assertEquals(2, classified[5].fileIndex)
    }

    @Test
    fun nonStreamed0x76BankParsingAndMonoStereoOggOpusFraming() {
        // Build synthetic non-streamed 0x76 wave-bank ADAT with 2 waves:
        // - Wave 0: 1ch mono (TOC 0xF8), 3 packets, partial block (< 2048 B)
        // - Wave 1: 2ch stereo (TOC 0xFC), 4 packets, 2048 B block
        val w0Payload = ByteArray(100)
        var bp = 0
        repeat(3) {
            w0Payload[bp] = 16; w0Payload[bp + 1] = 0
            w0Payload[bp + 2] = 0xF8.toByte() // 20ms mono CELT FB (960 frames)
            bp += 18
        }
        w0Payload[bp] = 0xFF.toByte(); w0Payload[bp + 1] = 0xFF.toByte()

        val w1Payload = ByteArray(2048)
        bp = 0
        repeat(4) {
            w1Payload[bp] = 20; w1Payload[bp + 1] = 0
            w1Payload[bp + 2] = 0xFC.toByte() // 20ms stereo CELT FB (960 frames)
            bp += 22
        }
        w1Payload[bp] = 0xFF.toByte(); w1Payload[bp + 1] = 0xFF.toByte()

        val hdrSize = 16 + 8 + 4 * 8 // magic/flags/count/hdrSize + 2*si + 4*chunkDesc (2 chunks per wave: 0x76 + 0x55)
        val w0FmtOff = hdrSize
        val w1FmtOff = w0FmtOff + 32
        val w0DataOff = w1FmtOff + 32
        val w1DataOff = w0DataOff + w0Payload.size
        val totalSize = w1DataOff + w1Payload.size
        val adat = ByteArray(totalSize)
        val bb = ByteBuffer.wrap(adat).order(ByteOrder.LITTLE_ENDIAN)

        bb.putInt(0, Rpf9AdatParser.MAGIC_ADAT)
        bb.putInt(4, 0x00000001) // non-streamed (FLAG_IS_STREAMED unset)
        bb.putInt(8, 2) // 2 waves
        bb.putInt(12, hdrSize)

        val h0 = 0x01234567
        val h1 = 0x07654321
        bb.putInt(16, (2 shl 29) or h0)
        bb.putInt(20, (2 shl 29) or h1)

        fun packDesc(tag: Int, off: Int, sz: Int): Long =
            (off.toLong() and 0x0FFFFFFFL) or ((sz.toLong() and 0x0FFFFFFFL) shl 28) or ((tag.toLong() and 0xFFL) shl 56)

        bb.putLong(24, packDesc(Rpf9AdatParser.CHUNK_TAG_WAVE_FORMAT, w0FmtOff, 32))
        bb.putLong(32, packDesc(Rpf9AdatParser.CHUNK_TAG_AUDIO_DATA, w0DataOff, w0Payload.size))
        bb.putLong(40, packDesc(Rpf9AdatParser.CHUNK_TAG_WAVE_FORMAT, w1FmtOff, 32))
        bb.putLong(48, packDesc(Rpf9AdatParser.CHUNK_TAG_AUDIO_DATA, w1DataOff, w1Payload.size))

        // 0x76 format chunk 0 (mono, 2880 interleaved samples = 2880 frames)
        bb.putInt(w0FmtOff, 2880)
        bb.putShort(w0FmtOff + 8, 48_000.toShort())
        adat[w0FmtOff + 0x1C] = Rpf9AdatParser.CODEC_OPUS.toByte()
        adat[w0FmtOff + 0x1D] = 1

        // 0x76 format chunk 1 (stereo, 7680 interleaved samples = 3840 frames)
        bb.putInt(w1FmtOff, 7680)
        bb.putShort(w1FmtOff + 8, 48_000.toShort())
        adat[w1FmtOff + 0x1C] = Rpf9AdatParser.CODEC_OPUS.toByte()
        adat[w1FmtOff + 0x1D] = 2

        System.arraycopy(w0Payload, 0, adat, w0DataOff, w0Payload.size)
        System.arraycopy(w1Payload, 0, adat, w1DataOff, w1Payload.size)

        val tmp = File.createTempFile("rpf9_bank_test", ".adat")
        try {
            tmp.writeBytes(adat)
            RandomAccessFile(tmp, "r").use { raf ->
                val summary = Rpf9AdatParser.parseHeaderForScan(
                    channel = raf.channel,
                    adatOffset = 0L,
                    initialPage = adat.copyOf(minOf(4096, adat.size)),
                    rpfIndex = 5,
                    rpfOffset = 0L,
                    fileIndex = 3,
                    parseBankWaves = true
                )
                assertNotNull(summary)
                assertFalse(summary!!.isStreamed)
                assertEquals(3, summary.fileIndex)
                assertEquals(2, summary.bankWaves.size)

                val bw0 = summary.bankWaves[0]
                assertEquals(h0, bw0.hash29)
                assertEquals(1, bw0.channels)
                assertEquals(48_000, bw0.sampleRate)
                assertEquals(2880L, bw0.totalFrames)
                assertEquals(w0DataOff, bw0.dataRelOffset)
                assertEquals(w0Payload.size, bw0.dataSize)

                val bw1 = summary.bankWaves[1]
                assertEquals(h1, bw1.hash29)
                assertEquals(2, bw1.channels)
                assertEquals(48_000, bw1.sampleRate)
                assertEquals(3840L, bw1.totalFrames)

                // Verify Ogg Opus synthesis for both mono (ch=1) and stereo (ch=2)
                for ((wave, payload, expectedCh) in listOf(
                    Triple(bw0, w0Payload, 1),
                    Triple(bw1, w1Payload, 2)
                )) {
                    val ogg = Rpf9StreamingDataSource.synthesizeBankWaveOggOpus(
                        c55Bytes = payload,
                        channels = wave.channels,
                        sampleRate = wave.sampleRate,
                        totalFrames = wave.totalFrames,
                        serial = 0x11223344 + expectedCh
                    )
                    assertEquals("OggS", String(ogg, 0, 4, StandardCharsets.US_ASCII))
                    // OpusHead starts right after 28-byte BOS Ogg header (27 + 1 segment byte)
                    assertEquals("OpusHead", String(ogg, 28, 8, StandardCharsets.US_ASCII))
                    assertEquals(expectedCh, ogg[28 + 9].toInt() and 0xFF)

                    var pos = 0
                    var lastFlags = 0
                    while (pos < ogg.size) {
                        assertEquals("OggS", String(ogg, pos, 4, StandardCharsets.US_ASCII))
                        lastFlags = ogg[pos + 5].toInt() and 0xFF
                        val segs = ogg[pos + 26].toInt() and 0xFF
                        var body = 0
                        for (s in 0 until segs) body += ogg[pos + 27 + s].toInt() and 0xFF
                        val len = 27 + segs + body
                        val copy = ogg.copyOfRange(pos, pos + len)
                        val crc = ByteBuffer.wrap(copy, 22, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        copy[22] = 0; copy[23] = 0; copy[24] = 0; copy[25] = 0
                        assertEquals(crc, Rpf9StreamingDataSource.computeOggCrc32(copy))
                        pos += len
                    }
                    assertEquals(ogg.size, pos)
                    assertTrue("Expected EOS flag on bank wave ch=$expectedCh", (lastFlags and 0x04) != 0)
                }
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun musicCommonCid7ParsesArtistAtOffset0x04AndDualDjVoicesFromCid31() {
        fun buildRel(
            version: Int,
            objects: List<Pair<Int, ByteArray>>,
            exts: List<Pair<Int, Int>>,
            patches: List<Int>
        ): ByteArray {
            val dataOut = ByteArrayOutputStream()
            val clBuf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0x045A88EA).array()
            dataOut.write(clBuf)
            val objEntries = ArrayList<Pair<Int, Int>>(objects.size)
            for ((nh, body) in objects) {
                objEntries.add(nh to dataOut.size())
                dataOut.write(body)
            }
            val dataBytes = dataOut.toByteArray()
            val out = ByteArrayOutputStream()
            fun putI(v: Int) {
                val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
                out.write(b)
            }
            putI(version)
            putI(dataBytes.size)
            out.write(dataBytes)
            putI(0) // sec1
            putI(0) // sec2
            putI(objEntries.size)
            for ((nh, relOff) in objEntries) {
                putI(nh); putI(relOff)
            }
            putI(0); putI(0); putI(0) // T0, T1, T2
            putI(exts.size)
            for ((eh, ef) in exts) {
                putI(eh); putI(ef)
            }
            putI(patches.size)
            for (pOff in patches) putI(pOff)
            return out.toByteArray()
        }

        // Sounds REL: 1 StreamingSound (cid=8) -> 1 StreamContainer (cid=12)
        val soundHash = 0x10000001
        val streamContHash = 0x10000002
        val sndObj = ByteArray(25).apply {
            this[0] = 8
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x0F, 180_000)
                put(0x14, 1)
                putInt(0x15, 0) // ext[0] -> streamContHash
            }
        }
        val contObj = ByteArray(16).apply {
            this[0] = 12
            this[1] = 0x00
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(2, 0x22222222)
                putInt(6, 0x03334444)
                put(12, 2)
            }
        }
        val soundsRelBytes = buildRel(
            version = Rpf9RelParser.REL_VERSION_SOUNDS,
            objects = listOf(soundHash to sndObj, streamContHash to contObj),
            exts = listOf(streamContHash to Rpf9RelParser.EXT_FLAG_SOUNDS),
            patches = listOf(8 + 4 + 0x15) // absOffset of ext ref inside sndObj
        )

        // Music REL: cid=7 Artist (ASCII at +0x04!), cid=12 TrackMeta, cid=15 TrackSettings,
        // cid=17 TrackList, 2x cid=56 Voices, cid=31 Dual-DJ Selector, cid=16 StationSettings
        val hArtist = 0x20000001
        val hMeta = 0x20000002
        val hTrack = 0x20000003
        val hTl = 0x20000004
        val hVoice1Obj = 0x20000005
        val hVoice2Obj = 0x20000006
        val hSelector = 0x20000007
        val hStation = 0x20000008
        val gameVoice1 = 0x77770001
        val gameVoice2 = 0x77770002

        // Real cid=7 layout verified across 863/863 objects: +0x00=7, +0x01..+0x04=0xAAAAAAAA, +0x05=ASCII artist
        val artistBytes = ByteArray(0x4C).apply {
            this[0] = 7
            this[1] = 0xAA.toByte(); this[2] = 0xAA.toByte(); this[3] = 0xAA.toByte(); this[4] = 0xAA.toByte()
            "SYNTHETIC_ARTIST".toByteArray(StandardCharsets.US_ASCII).copyInto(this, 0x05)
        }
        val metaBytes = ByteArray(0x78).apply {
            this[0] = 12
            "SYNTHETIC_TITLE".toByteArray(StandardCharsets.US_ASCII).copyInto(this, 0x0C)
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(0x64, 0) // ext[0] -> hArtist
        }
        val trackBytes = ByteArray(20).apply {
            this[0] = 15
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x0C, 1) // ext[1] -> soundHash
                putInt(0x10, 2) // ext[2] -> hMeta
            }
        }
        val tlBytes = ByteArray(0x50).apply {
            this[0] = 17
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x08, 3) // ext[3] -> CAT_MUSIC
                putInt(0x48, 1) // inlineCnt = 1
                putInt(0x4C, 4) // ext[4] -> hTrack
            }
        }
        val v1Bytes = ByteArray(16).apply {
            this[0] = 56
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(0x08, 5) // ext[5] -> gameVoice1
        }
        val v2Bytes = ByteArray(16).apply {
            this[0] = 56
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(0x08, 6) // ext[6] -> gameVoice2
        }
        val selBytes = ByteArray(24).apply {
            this[0] = 31
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x08, 7) // ext[7] -> hVoice1Obj
                putInt(0x14, 8) // ext[8] -> hVoice2Obj
            }
        }
        val stBytes = ByteArray(0x4C).apply {
            this[0] = 16
            this[1] = 0x00 // visible
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0x08, Rpf9TextTableParser.joaat("radio_synth_test"))
                putInt(0x0C, 1000) // wheelPosition
                putFloat(0x10, -2.0f)
                putInt(0x1C, 9) // ext[9] -> hSelector
                putInt(0x3C, 1) // numTrackLists = 1
                putInt(0x40, 10) // ext[10] -> hTl
            }
        }

        val objs = listOf(
            hArtist to artistBytes,
            hMeta to metaBytes,
            hTrack to trackBytes,
            hTl to tlBytes,
            hVoice1Obj to v1Bytes,
            hVoice2Obj to v2Bytes,
            hSelector to selBytes,
            hStation to stBytes
        )
        // Compute absOffsets (8 + 4 + cumulative size)
        val absOffs = HashMap<Int, Int>()
        var cur = 12
        for ((nh, b) in objs) {
            absOffs[nh] = cur
            cur += b.size
        }
        val exts = listOf(
            hArtist to Rpf9RelParser.EXT_FLAG_MUSIC,
            soundHash to Rpf9RelParser.EXT_FLAG_SOUNDS,
            hMeta to Rpf9RelParser.EXT_FLAG_MUSIC,
            Rpf9RelParser.CAT_MUSIC to Rpf9RelParser.EXT_FLAG_MUSIC,
            hTrack to Rpf9RelParser.EXT_FLAG_MUSIC,
            gameVoice1 to Rpf9RelParser.EXT_FLAG_GAME,
            gameVoice2 to Rpf9RelParser.EXT_FLAG_GAME,
            hVoice1Obj to Rpf9RelParser.EXT_FLAG_MUSIC,
            hVoice2Obj to Rpf9RelParser.EXT_FLAG_MUSIC,
            hSelector to Rpf9RelParser.EXT_FLAG_MUSIC,
            hTl to Rpf9RelParser.EXT_FLAG_MUSIC
        )
        val patches = listOf(
            absOffs[hMeta]!! + 0x64,
            absOffs[hTrack]!! + 0x0C,
            absOffs[hTrack]!! + 0x10,
            absOffs[hTl]!! + 0x08,
            absOffs[hTl]!! + 0x4C,
            absOffs[hVoice1Obj]!! + 0x08,
            absOffs[hVoice2Obj]!! + 0x08,
            absOffs[hSelector]!! + 0x08,
            absOffs[hSelector]!! + 0x14,
            absOffs[hStation]!! + 0x1C,
            absOffs[hStation]!! + 0x40
        )
        val musicRelBytes = buildRel(Rpf9RelParser.REL_VERSION_MUSIC, objs, exts, patches)

        val musicRel = Rpf9RelParser.parseRelContainer(musicRelBytes)
        val soundsRel = Rpf9RelParser.parseRelContainer(soundsRelBytes)
        assertNotNull(musicRel)
        assertNotNull(soundsRel)

        val graph = Rpf9RelParser.buildMusicGraph(musicRel!!, soundsRel!!, Rpf9TextBundle())
        assertEquals(1, graph.broadcastStations.size)
        val st = graph.broadcastStations[0]
        assertEquals(listOf(gameVoice1, gameVoice2), st.djVoiceHashes)
        val parsedTrack = st.trackLists[0].tracks[0]
        assertEquals("SYNTHETIC_TITLE", parsedTrack.asciiHint)
        // Verifies fix at Rpf9RelParser.kt: reads cid=7 from +0x04 without truncating first 8 chars
        assertEquals("SYNTHETIC_ARTIST", parsedTrack.artistHint)
        assertEquals(1, graph.allMusicTrackSettings.size)
    }

    @Test
    fun offsetZeroConfigBootstrapAndCacheV5MultiFileRoundTrip() {
        fun zlibCompressChunks(payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            var pos = 0
            while (pos < payload.size) {
                val end = minOf(pos + 65_536, payload.size)
                val def = java.util.zip.Deflater()
                def.setInput(payload, pos, end - pos)
                def.finish()
                val tmp = ByteArray(8192)
                while (!def.finished()) {
                    val n = def.deflate(tmp)
                    if (n > 0) out.write(tmp, 0, n)
                }
                def.end()
                while (out.size() % 16 != 0) out.write(0)
                pos = end
            }
            while (out.size() % 2048 != 0) out.write(0)
            return out.toByteArray()
        }

        // Build synthetic standalone audio_config.rpf starting directly at offset 0 (Mode 2)
        val musicStub = ByteArray(128).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9RelParser.REL_VERSION_MUSIC)
                putInt(4, 64)
                putInt(8, 0x045A88EA)
            }
        }
        val soundsStub = ByteArray(128).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9RelParser.REL_VERSION_SOUNDS)
                putInt(4, 64)
                putInt(8, 0x045A88EA)
            }
        }
        val speech2Stub = ByteArray(1_100_000).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9SpeechParser.REL_VERSION_SPEECH2)
                putInt(4, 1_000_000)
                putInt(8, 0x045A88EA)
            }
        }
        val packlistBytes = ("Core.RadioStation.station_a\nCore.RadioStation.station_b\n" +
            "Core.RadioStation.shared\n".repeat(16)).toByteArray(StandardCharsets.US_ASCII)

        val rpfHdr = ByteArray(0x3000).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9AdatParser.MAGIC_RPF9)
                putInt(4, 0x2090) // tocEnd -> dataStart = 0x3000
                putInt(32, 0x10002)
                putInt(36, 18) // 18-entry config archive
            }
        }
        val configFileBytes = ByteArrayOutputStream().apply {
            write(rpfHdr)
            write(zlibCompressChunks(musicStub))
            write(zlibCompressChunks(soundsStub))
            write(zlibCompressChunks(speech2Stub))
            write(zlibCompressChunks(packlistBytes))
        }.toByteArray()

        val cfgTmp = File.createTempFile("rpf9_audio_config_mode2", ".rpf")
        val cacheTmp = File.createTempFile("rpf9_cache_v5_test", ".bin")
        try {
            cfgTmp.writeBytes(configFileBytes)
            RandomAccessFile(cfgTmp, "r").use { raf ->
                val stepA = Rpf9ArchiveScanner.runStepAConfigBootstrap(raf.channel, raf.length())
                assertNotNull("Expected offset-0 audio_config.rpf bootstrap to succeed", stepA)
                assertEquals(0L, stepA!!.configRpfOffset)
                assertEquals(musicStub.size, stepA.musicRelBytes.size)
                assertEquals(soundsStub.size, stepA.soundsRelBytes.size)
                assertNotNull(stepA.speech2RelBytes)
                assertEquals(speech2Stub.size, stepA.speech2RelBytes!!.size)
                assertTrue(stepA.packList.contains("Core.RadioStation.station_a"))
            }

            // Cache v5 round-trip with multiple sourceFiles, fileIndex, speechWaves, unmixedClips, ambientCollections
            val waveMono = Rpf9SpeechWaveEntry(
                fileIndex = 1, adatOffset = 0x3000L, waveIndex = 0, hash29 = 0x111111,
                dataRelOffset = 0x400, dataSize = 4096, totalFrames = 96_000L, sampleRate = 48_000,
                channels = 1, category = Rpf9SpeechCategory.TRACK_INTRO, targetTrackKey = 999
            )
            val waveStereo = Rpf9SpeechWaveEntry(
                fileIndex = 2, adatOffset = 0x3000L, waveIndex = 3, hash29 = 0x222222,
                dataRelOffset = 0x800, dataSize = 8192, totalFrames = 48_000L, sampleRate = 48_000,
                channels = 2, category = Rpf9SpeechCategory.GENERIC_OUTRO, targetTrackKey = 0
            )
            val clipF1 = testClip(0x3000L, 180_000L, trackId = 5001).copy(fileIndex = 1)
            val clipF2 = testClip(0x3000L, 210_000L, trackId = 5002).copy(fileIndex = 2)
            assertNotEquals("Same adatOffset in different files must have distinct track IDs", clipF1.clipTrackId(), clipF2.clipTrackId())

            val original = Rpf9SeriesIndex(
                archiveId = "deadbeef",
                audioRpfUri = null,
                dataRpfUri = null,
                stations = listOf(
                    Rpf9StationEntry(
                        stationHash = 0x11223344,
                        displayNameHash = 0x55667788,
                        displayName = "Station Alpha",
                        wheelPosition = 1000,
                        volumeOffsetDb = -1.5f,
                        isTalkStation = false,
                        isContinuousMix = true,
                        trackLists = listOf(Rpf9TrackListEntry(0x99, Rpf9RelParser.TrackCategory.MUSIC, listOf(clipF1))),
                        speechWaves = listOf(waveMono, waveStereo),
                        unmixedTracklistClips = listOf(clipF2)
                    )
                ),
                sharedAdverts = listOf(clipF1),
                sharedNews = listOf(clipF2),
                podcasts = listOf(Rpf9PodcastShowEntry("audio_podcast_demo", "Demo Podcast", listOf(clipF2))),
                mixes = listOf(Rpf9MixEntry("audio_mix_demo", "Demo Mix", listOf(clipF1), listOf(clipF2))),
                trackTitlesById = mapOf(5001 to "Track One", 5002 to "Track Two"),
                trackArtistsById = mapOf(5001 to "Artist One", 5002 to "Artist Two"),
                channelRosterIds = listOf("radio_alpha", "audio_mix_demo"),
                sourceFiles = listOf("content://doc/pack0", "content://doc/pack1", "content://doc/pack2"),
                ambientCollections = listOf(Rpf9AmbientCollectionEntry("core.radiostation.ambient_demo", "Ambient Demo", listOf(clipF2)))
            )

            Rpf9ArchiveScanner.writeBinaryCacheToFile(cacheTmp, "key_v5_test", original)
            val hydrated = Rpf9ArchiveScanner.readBinaryCacheFromFile(
                file = cacheTmp,
                archiveId = "deadbeef",
                audioRpfUri = null,
                dataRpfUri = null,
                expectedCacheKey = "key_v5_test"
            )
            assertNotNull(hydrated)
            assertEquals(original.sourceFiles, hydrated!!.sourceFiles)
            assertEquals(1, hydrated.stations.size)
            assertEquals(1, hydrated.stations[0].trackLists[0].clips[0].fileIndex)
            assertEquals(listOf(waveMono, waveStereo), hydrated.stations[0].speechWaves)
            assertEquals(1, hydrated.stations[0].unmixedTracklistClips.size)
            assertEquals(2, hydrated.stations[0].unmixedTracklistClips[0].fileIndex)
            assertEquals(1, hydrated.mixes[0].unmixedClips.size)
            assertEquals(2, hydrated.mixes[0].unmixedClips[0].fileIndex)
            assertEquals(1, hydrated.ambientCollections.size)
            assertEquals("Ambient Demo", hydrated.ambientCollections[0].displayName)
            assertEquals(2, hydrated.ambientCollections[0].clips[0].fileIndex)

            // Cache key mismatch invalidates cleanly
            val mismatch = Rpf9ArchiveScanner.readBinaryCacheFromFile(
                file = cacheTmp,
                archiveId = "deadbeef",
                audioRpfUri = null,
                dataRpfUri = null,
                expectedCacheKey = "different_key"
            )
            assertNull(mismatch)
        } finally {
            cfgTmp.delete()
            cacheTmp.delete()
        }
    }

    @Test
    fun unmixedHiddenTrackEnrichmentResolvesMissing0xBdAndFallbackTitles() {
        val continuousMix = testClip(0x10000L, 3_600_000L, trackId = -1).copy(
            trackMarkers = listOf(
                Rpf9AdatParser.TrackIdMarker(2001, 48_000L, 1_000L),
                Rpf9AdatParser.TrackIdMarker(2002, 4_800_000L, 100_000L),
                Rpf9AdatParser.TrackIdMarker(2003, 9_600_000L, 200_000L)
            )
        )
        val rawUnmixed = listOf(
            // Track 1: already has 0xBD TrackID
            testClip(0x1000L, 180_000L, trackId = 2001).copy(fileIndex = 1, asciiHint = "FIRST_SONG"),
            // Track 2: missing 0xBD, has cid=12 ASCII hint matching mix TrackID 2002
            testClip(0x2000L, 190_000L, trackId = -1).copy(fileIndex = 1, asciiHint = "SECOND_SONG", artistHint = "ARTIST_TWO"),
            // Track 3: missing both 0xBD and cid=12 hint; unique remaining mix TrackID 2003
            testClip(0x3000L, 150_000L, trackId = -1).copy(fileIndex = 1, asciiHint = "", artistHint = "")
        )
        val titles = mapOf(2001 to "First Song", 2002 to "Second Song", 2003 to "Third Song")
        val artists = mapOf(2001 to "Artist One", 2002 to "Artist Two", 2003 to "Artist Three")

        val enriched = Rpf9ArchiveScanner.enrichUnmixedClipsFromMix(
            unmixedClips = rawUnmixed,
            continuousMixClips = listOf(continuousMix),
            trackTitlesById = titles,
            trackArtistsById = artists
        )
        assertEquals(3, enriched.size)
        assertEquals(2001, enriched[0].primaryTrackId)
        assertEquals(2002, enriched[1].primaryTrackId)
        assertEquals(2003, enriched[2].primaryTrackId)

        // Verify Title-Case fallback when TrackID has no localized string (e.g. skipped unlockable tracks)
        val idx = Rpf9SeriesIndex(
            archiveId = "test",
            audioRpfUri = null,
            dataRpfUri = null,
            stations = emptyList(),
            sharedAdverts = emptyList(),
            sharedNews = emptyList(),
            podcasts = emptyList(),
            mixes = emptyList(),
            trackTitlesById = titles,
            trackArtistsById = artists
        )
        val missingLocClip = testClip(0x4000L, 120_000L, trackId = 9999)
            .copy(asciiHint = "BONUS_TRACK_NAME", artistHint = "BONUS_ARTIST")
        val meta = Rpf9MetadataRepository.resolveClipMeta(idx, missingLocClip, "Station Fallback")
        assertEquals("Bonus Track Name", meta.title)
        assertEquals("Bonus Artist", meta.artist)
    }

    // ── Stage 4C (Universal Modding-Tool-Agnostic Modes 1/2/3 & RPF7 Isolation) Tests ──

    private fun buildSyntheticStreamedAdat(
        streamHash29: Int,
        codec: Int,
        sampleRate: Int = 48_000,
        channels: Int = 2,
        totalFrames: Long = 48_000L * 180L,
        trackIds: List<Pair<Int, Long>> = emptyList()
    ): ByteArray {
        val hasBd = trackIds.isNotEmpty()
        val chunkCount = if (hasBd) 3 else 2
        val hdrSize = 16 + 8 + chunkCount * 8 // 16B header + 2 streams (container + stream0) + chunks
        val c48Off = hdrSize
        val c48Size = 28
        val bdSize = if (hasBd) trackIds.size * 16 else 0
        val bdOff = c48Off + c48Size
        val dataOff = bdOff + bdSize
        val dataSize = 128
        val out = ByteArray(dataOff + dataSize)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        bb.putInt(0, Rpf9AdatParser.MAGIC_ADAT)
        bb.putInt(4, Rpf9AdatParser.FLAG_IS_STREAMED or 0x00000001)
        bb.putInt(8, 2) // container stream + 1 audio stem
        bb.putInt(12, hdrSize)

        // si[0]: container stream holds 0x48 + 0x55 (2 chunks), si[1]: stem0 holds optional 0xBD (0 or 1 chunk)
        bb.putInt(16, (2 shl 29) or 0)
        bb.putInt(20, ((if (hasBd) 1 else 0) shl 29) or (streamHash29 and 0x1FFFFFFF))

        fun packDesc(tag: Int, off: Int, sz: Int): Long =
            (off.toLong() and 0x0FFFFFFFL) or ((sz.toLong() and 0x0FFFFFFFL) shl 28) or ((tag.toLong() and 0xFFL) shl 56)

        bb.putLong(24, packDesc(Rpf9AdatParser.CHUNK_TAG_STREAM_FORMAT, c48Off, c48Size))
        bb.putLong(32, packDesc(Rpf9AdatParser.CHUNK_TAG_AUDIO_DATA, dataOff, dataSize))
        if (hasBd) {
            bb.putLong(40, packDesc(Rpf9AdatParser.CHUNK_TAG_MARKERS, bdOff, bdSize))
        }

        // 0x48 StreamFormat header (28 bytes)
        bb.putInt(c48Off + 0, 1) // blockCount
        bb.putInt(c48Off + 4, 524_288) // blockSize
        bb.putInt(c48Off + 8, 1) // stemCount
        bb.putInt(c48Off + 12, streamHash29 and 0x1FFFFFFF)
        bb.putInt(c48Off + 16, (totalFrames * channels.toLong()).toInt())
        bb.putInt(c48Off + 20, (sampleRate and 0xFFFF) shl 16)
        bb.putInt(c48Off + 24, (codec and 0xFF) or ((channels and 0xFF) shl 8))

        if (hasBd) {
            for ((idx, pair) in trackIds.withIndex()) {
                val mOff = bdOff + idx * 16
                bb.putInt(mOff, Rpf9AdatParser.MARKER_TYPE_TRACKID)
                bb.putInt(mOff + 4, java.lang.Float.floatToRawIntBits(pair.first.toFloat()))
                bb.putInt(mOff + 8, pair.second.toInt())
                bb.putInt(mOff + 12, 0)
            }
        }
        return out
    }

    private fun buildSyntheticBankAdat(
        waves: List<Triple<Int, Int, Int>>, // (hash29, codec, channels)
        sampleRate: Int = 48_000
    ): ByteArray {
        val count = waves.size
        val hdrSize = 16 + count * 4 + count * 2 * 8
        val fmtsStart = hdrSize
        val dataStart = fmtsStart + count * 32
        val wavePayloadLen = 64
        val out = ByteArray(dataStart + count * wavePayloadLen)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        bb.putInt(0, Rpf9AdatParser.MAGIC_ADAT)
        bb.putInt(4, 0x00000001) // non-streamed wave bank
        bb.putInt(8, count)
        bb.putInt(12, hdrSize)

        fun packDesc(tag: Int, off: Int, sz: Int): Long =
            (off.toLong() and 0x0FFFFFFFL) or ((sz.toLong() and 0x0FFFFFFFL) shl 28) or ((tag.toLong() and 0xFFL) shl 56)

        val chTableStart = 16 + count * 4
        for ((i, w) in waves.withIndex()) {
            val (h29, codec, ch) = w
            bb.putInt(16 + i * 4, (2 shl 29) or (h29 and 0x1FFFFFFF))
            val fmtOff = fmtsStart + i * 32
            val dOff = dataStart + i * wavePayloadLen
            bb.putLong(chTableStart + i * 16, packDesc(Rpf9AdatParser.CHUNK_TAG_WAVE_FORMAT, fmtOff, 32))
            bb.putLong(chTableStart + i * 16 + 8, packDesc(Rpf9AdatParser.CHUNK_TAG_AUDIO_DATA, dOff, wavePayloadLen))

            bb.putInt(fmtOff, 48_000 * ch) // 1 second interleaved samples
            bb.putShort(fmtOff + 8, sampleRate.toShort())
            out[fmtOff + 0x1C] = codec.toByte()
            out[fmtOff + 0x1D] = ch.toByte()
        }
        return out
    }

    @Test
    fun discriminatesGen4OpusAdatFromLegacyRpf7AdpcmMp3AndRpfHeaders() {
        val gen4Stream = buildSyntheticStreamedAdat(0x01112222, Rpf9AdatParser.CODEC_OPUS)
        val gen4Bank = buildSyntheticBankAdat(listOf(Triple(0x03334444, Rpf9AdatParser.CODEC_OPUS, 1)))
        val rpf7AdpcmStream = buildSyntheticStreamedAdat(0x01112222, 0x04) // IMA ADPCM
        val rpf7Mp3Stream = buildSyntheticStreamedAdat(0x01112222, 0x07) // MP3
        val rpf7AdpcmBank = buildSyntheticBankAdat(listOf(Triple(0x03334444, 0x04, 1)))
        val rpf7Header = ByteArray(64).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(0, Rpf9AdatParser.MAGIC_RPF7)
        }
        val rpf3Header = ByteArray(64).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).putInt(0, Rpf9AdatParser.MAGIC_RPF3)
        }

        fun checkBytes(bytes: ByteArray): Pair<Boolean, Rpf9ArchiveScanner.Rpf9FileRole> {
            val tmp = File.createTempFile("rpf9_disc_", ".bin")
            return try {
                tmp.writeBytes(bytes)
                RandomAccessFile(tmp, "r").use { raf ->
                    Rpf9AdatParser.isGen4OpusAdat(raf.channel, 0L) to
                        Rpf9ArchiveScanner.probeRpf9ChannelRole(raf.channel, raf.length())
                }
            } finally {
                tmp.delete()
            }
        }

        assertEquals(true to Rpf9ArchiveScanner.Rpf9FileRole.GEN4_ADAT, checkBytes(gen4Stream))
        assertEquals(true to Rpf9ArchiveScanner.Rpf9FileRole.GEN4_ADAT, checkBytes(gen4Bank))
        assertEquals(false to Rpf9ArchiveScanner.Rpf9FileRole.NONE, checkBytes(rpf7AdpcmStream))
        assertEquals(false to Rpf9ArchiveScanner.Rpf9FileRole.NONE, checkBytes(rpf7Mp3Stream))
        assertEquals(false to Rpf9ArchiveScanner.Rpf9FileRole.NONE, checkBytes(rpf7AdpcmBank))
        assertEquals(false to Rpf9ArchiveScanner.Rpf9FileRole.LEGACY_RPF, checkBytes(rpf7Header))
        assertEquals(false to Rpf9ArchiveScanner.Rpf9FileRole.LEGACY_RPF, checkBytes(rpf3Header))
    }

    @Test
    fun probesHexNamedRpf9RolesAndLooseRelTextHeadersFilenameAgnostically() {
        fun zlibOne(data: ByteArray): ByteArray {
            val def = java.util.zip.Deflater()
            def.setInput(data)
            def.finish()
            val out = ByteArrayOutputStream()
            val tmp = ByteArray(4096)
            while (!def.finished()) {
                val n = def.deflate(tmp)
                if (n > 0) out.write(tmp, 0, n)
            }
            def.end()
            while (out.size() % 2048 != 0) out.write(0)
            return out.toByteArray()
        }

        // 1. Standalone 18-entry 9FPR config renamed to arbitrary hex filename (`0xDEADBEEF12345678.rpf`)
        val standaloneCfg = ByteArray(0x3000 + 2048).apply {
            val bb = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, Rpf9AdatParser.MAGIC_RPF9)
            bb.putInt(4, 0x2090)
            bb.putInt(32, 0x10002)
            bb.putInt(36, 18)
            val z = zlibOne(ByteArray(128) { 0x41 })
            System.arraycopy(z, 0, this, 0x3000, minOf(z.size, 2048))
        }

        // 2. Outer intact 9FPR hosting nested 18-entry config at 0x2000
        val outerIntact = ByteArray(0x2000 + standaloneCfg.size).apply {
            val bb = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, Rpf9AdatParser.MAGIC_RPF9)
            bb.putInt(4, 0x1800)
            bb.putInt(32, 0x10002)
            bb.putInt(36, 80)
            System.arraycopy(standaloneCfg, 0, this, 0x2000, standaloneCfg.size)
        }

        // 3. Modular hex-named audio pack 9FPR (`0x82FB541CF57147C6.rpf`) containing ADAT at dataStart
        val audioPack = ByteArray(0x2000 + 512).apply {
            val bb = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, Rpf9AdatParser.MAGIC_RPF9)
            bb.putInt(4, 0x1800)
            bb.putInt(32, 0x10002)
            bb.putInt(36, 42)
            val adat = buildSyntheticStreamedAdat(0x05556666, Rpf9AdatParser.CODEC_OPUS)
            System.arraycopy(adat, 0, this, 0x2000, adat.size)
        }

        // 4. Non-ADAT 9FPR (`0xCAFEBABE.rpf` -> DATA_RPF9)
        val dataArchive = ByteArray(0x2000 + 512).apply {
            val bb = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
            bb.putInt(0, Rpf9AdatParser.MAGIC_RPF9)
            bb.putInt(4, 0x1800)
            bb.putInt(32, 0x10002)
            bb.putInt(36, 120)
        }

        fun probeBytes(prefix: String, bytes: ByteArray): Rpf9ArchiveScanner.Rpf9FileRole {
            val tmp = File.createTempFile(prefix, ".rpf")
            return try {
                tmp.writeBytes(bytes)
                RandomAccessFile(tmp, "r").use { raf ->
                    Rpf9ArchiveScanner.probeRpf9ChannelRole(raf.channel, raf.length())
                }
            } finally {
                tmp.delete()
            }
        }

        assertEquals(Rpf9ArchiveScanner.Rpf9FileRole.STANDALONE_CONFIG_RPF9, probeBytes("0xDEADBEEF12345678_", standaloneCfg))
        assertEquals(Rpf9ArchiveScanner.Rpf9FileRole.OUTER_INTACT_RPF9, probeBytes("0x1111222233334444_", outerIntact))
        assertEquals(Rpf9ArchiveScanner.Rpf9FileRole.AUDIO_PACK_RPF9, probeBytes("0x82FB541CF57147C6_", audioPack))
        assertEquals(Rpf9ArchiveScanner.Rpf9FileRole.DATA_RPF9, probeBytes("0xCAFEBABE_", dataArchive))

        // 5. Loose `audio_rel` binary header classification (strictly ignoring tiny stubs)
        val musicRel = ByteArray(8_192).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9RelParser.REL_VERSION_MUSIC)
                putInt(4, 4_096)
                putInt(8, 0x045A88EA)
            }
        }
        val soundsRel = ByteArray(8_192).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9RelParser.REL_VERSION_SOUNDS)
                putInt(4, 4_096)
                putInt(8, 0x045A88EA)
            }
        }
        val tinySoundsStub = ByteArray(52).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9RelParser.REL_VERSION_SOUNDS)
                putInt(4, 32)
                putInt(8, 0x045A88EA)
            }
        }
        val speech2Rel = ByteArray(1_100_000).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9SpeechParser.REL_VERSION_SPEECH2)
                putInt(4, 900_000)
                putInt(8, 0x045A88EA)
            }
        }
        val tinySpeechStub = ByteArray(71).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9SpeechParser.REL_VERSION_SPEECH2)
                putInt(4, 32)
                putInt(8, 0x045A88EA)
            }
        }
        val packList = ("Core.RadioStation.station_alpha\nCore.RadioStation.shared\n".repeat(8))
            .toByteArray(StandardCharsets.US_ASCII)

        assertEquals(Rpf9ArchiveScanner.LooseConfigKind.MUSIC_REL, Rpf9ArchiveScanner.classifyLooseConfigHeader(musicRel, musicRel.size.toLong()))
        assertEquals(Rpf9ArchiveScanner.LooseConfigKind.SOUNDS_REL, Rpf9ArchiveScanner.classifyLooseConfigHeader(soundsRel, soundsRel.size.toLong()))
        assertEquals(Rpf9ArchiveScanner.LooseConfigKind.NONE, Rpf9ArchiveScanner.classifyLooseConfigHeader(tinySoundsStub, tinySoundsStub.size.toLong()))
        assertEquals(Rpf9ArchiveScanner.LooseConfigKind.SPEECH2_REL, Rpf9ArchiveScanner.classifyLooseConfigHeader(speech2Rel, speech2Rel.size.toLong()))
        assertEquals(Rpf9ArchiveScanner.LooseConfigKind.NONE, Rpf9ArchiveScanner.classifyLooseConfigHeader(tinySpeechStub, tinySpeechStub.size.toLong()))
        assertEquals(Rpf9ArchiveScanner.LooseConfigKind.PACKLIST, Rpf9ArchiveScanner.classifyLooseConfigHeader(packList, packList.size.toLong()))

        val builtStepA = Rpf9ArchiveScanner.buildStepAFromLooseBytes(musicRel, soundsRel, speech2Rel, packList)
        assertNotNull(builtStepA)
        assertEquals(musicRel.size, builtStepA!!.musicRelBytes.size)
        assertEquals(soundsRel.size, builtStepA.soundsRelBytes.size)
        assertEquals(speech2Rel.size, builtStepA.speech2RelBytes!!.size)
        assertTrue(builtStepA.packList.contains("Core.RadioStation.station_alpha"))

        // 6. Loose text file binary header classification (completely independent of filenames)
        val rbf0Head = ByteArray(64).apply { "RBF0".toByteArray(StandardCharsets.US_ASCII).copyInto(this, 0) }
        val odrpHead = ByteArray(64).apply { "0DRP".toByteArray(StandardCharsets.US_ASCII).copyInto(this, 16) }
        val strPoolHead = ("First Track\u0000Second Track\u0000Third Artist\u0000Fourth Artist\u0000")
            .toByteArray(StandardCharsets.US_ASCII)

        assertEquals(
            Rpf9TextTableParser.LooseTextFileKind.CHANNEL_ROSTER_RBF0,
            Rpf9TextTableParser.classifyLooseTextHeader(rbf0Head, 14_000L, "0x11111111.bin")
        )
        assertEquals(
            Rpf9TextTableParser.LooseTextFileKind.ENGLISH_MAIN_0DRP,
            Rpf9TextTableParser.classifyLooseTextHeader(odrpHead, 3_400_000L, "0x22222222.bin")
        )
        assertEquals(
            Rpf9TextTableParser.LooseTextFileKind.TRACKID_INDEX_0DRP,
            Rpf9TextTableParser.classifyLooseTextHeader(odrpHead, 180_000L, "0x33333333.bin")
        )
        assertEquals(
            Rpf9TextTableParser.LooseTextFileKind.TRACKID_STRINGS_CANDIDATE,
            Rpf9TextTableParser.classifyLooseTextHeader(strPoolHead, 220_000L, "0x44444444.bin")
        )
    }

    @Test
    fun looseAdatZeroFilenameAssemblyAndCacheV6RoundTrip() {
        // Verify pack-hint normalization drops hex names and category folders cleanly
        assertNull(Rpf9ArchiveScanner.normalizeOptionalPackHint("0x82FB541CF57147C6.rpf"))
        assertNull(Rpf9ArchiveScanner.normalizeOptionalPackHint("82fb541cf57147c6"))
        assertNull(Rpf9ArchiveScanner.normalizeOptionalPackHint("broadcast_stations"))
        assertNull(Rpf9ArchiveScanner.normalizeOptionalPackHint(""))
        assertEquals("core.radiostation.station_alpha", Rpf9ArchiveScanner.normalizeOptionalPackHint("station_alpha"))

        val h29Main1 = 0x01001001
        val h29Main2 = 0x01001002
        val h29Main3 = 0x01001003
        val h29SkippedSong = 0x01001004
        val h29MixClip = 0x01001005
        val durMainMs = 180_000
        val durSkippedMs = 210_000
        val durMixMs = 600_000

        val baseDjVoiceHash = 0x55AA1122
        val baseIntroH29 = Rpf9TextTableParser.joaat("dj_intro_01") and 0x1FFFFFFF
        val baseToNewsH29 = Rpf9TextTableParser.joaat("dj_to_news_01") and 0x1FFFFFFF
        val unlockTrackIntroH29 = Rpf9TextTableParser.joaat("dj_intro_SYNTH_SKIPPED_01") and 0x1FFFFFFF

        // Build 7 loose ADAT files (5 streamed + 2 resident 0x76 speech banks) and scan with ZERO pack names
        val looseFiles = listOf(
            buildSyntheticStreamedAdat(h29Main1, Rpf9AdatParser.CODEC_OPUS, totalFrames = 48_000L * 180L, trackIds = listOf(3001 to 0L)),
            buildSyntheticStreamedAdat(h29Main2, Rpf9AdatParser.CODEC_OPUS, totalFrames = 48_000L * 180L, trackIds = listOf(3002 to 0L)),
            buildSyntheticStreamedAdat(h29Main3, Rpf9AdatParser.CODEC_OPUS, totalFrames = 48_000L * 180L, trackIds = listOf(3003 to 0L)),
            buildSyntheticStreamedAdat(h29SkippedSong, Rpf9AdatParser.CODEC_OPUS, totalFrames = 48_000L * 210L, trackIds = listOf(3004 to 0L)),
            buildSyntheticStreamedAdat(h29MixClip, Rpf9AdatParser.CODEC_OPUS, totalFrames = 48_000L * 600L, trackIds = listOf(3005 to 0L)),
            buildSyntheticBankAdat(listOf(Triple(baseIntroH29, Rpf9AdatParser.CODEC_OPUS, 1), Triple(baseToNewsH29, Rpf9AdatParser.CODEC_OPUS, 1))),
            buildSyntheticBankAdat(listOf(Triple(unlockTrackIntroH29, Rpf9AdatParser.CODEC_OPUS, 2)))
        )

        val streamedOut = ArrayList<Rpf9AdatParser.AdatSummary>()
        val bankOut = ArrayList<Rpf9AdatParser.AdatSummary>()
        val tmpFiles = looseFiles.mapIndexed { idx, bytes ->
            File.createTempFile("0x${(0xABCD0000L + idx).toString(16)}_", "").apply { writeBytes(bytes) }
        }
        val cacheTmp = File.createTempFile("rpf9_cache_v6_test", ".bin")
        try {
            tmpFiles.forEachIndexed { idx, f ->
                RandomAccessFile(f, "r").use { raf ->
                    Rpf9ArchiveScanner.scanLooseAdatChannel(
                        channel = raf.channel,
                        fileIndex = idx,
                        logicalRpfIdx = 1000 + idx,
                        streamedOut = streamedOut,
                        bankOut = bankOut
                    )
                }
            }
            assertEquals(5, streamedOut.size)
            assertEquals(2, bankOut.size)

            val trackMain1 = Rpf9RelParser.ParsedTrack(
                trackSettingsHash = 0x101,
                soundHash = 0x201,
                durationMs = durMainMs,
                stemCount = 1,
                stems = listOf(Rpf9RelParser.StreamStemRef(0x1, h29Main1, h29Main1, 2)),
                asciiHint = "SYNTH_MAIN_ONE",
                artistHint = "SYNTH_ARTIST"
            )
            val trackMain2 = Rpf9RelParser.ParsedTrack(
                trackSettingsHash = 0x102,
                soundHash = 0x202,
                durationMs = durMainMs,
                stemCount = 1,
                stems = listOf(Rpf9RelParser.StreamStemRef(0x1, h29Main2, h29Main2, 2)),
                asciiHint = "SYNTH_MAIN_TWO",
                artistHint = "SYNTH_ARTIST"
            )
            val trackMain3 = Rpf9RelParser.ParsedTrack(
                trackSettingsHash = 0x103,
                soundHash = 0x203,
                durationMs = durMainMs,
                stemCount = 1,
                stems = listOf(Rpf9RelParser.StreamStemRef(0x1, h29Main3, h29Main3, 2)),
                asciiHint = "SYNTH_MAIN_THREE",
                artistHint = "SYNTH_ARTIST"
            )
            val trackSkipped = Rpf9RelParser.ParsedTrack(
                trackSettingsHash = 0x104,
                soundHash = 0x204,
                durationMs = durSkippedMs,
                stemCount = 1,
                stems = listOf(Rpf9RelParser.StreamStemRef(0x1, h29SkippedSong, h29SkippedSong, 2)),
                asciiHint = "SYNTH_SKIPPED",
                artistHint = "SYNTH_ARTIST_TWO"
            )
            val trackMix = Rpf9RelParser.ParsedTrack(
                trackSettingsHash = 0x105,
                soundHash = 0x205,
                durationMs = durMixMs,
                stemCount = 1,
                stems = listOf(Rpf9RelParser.StreamStemRef(0x1, h29MixClip, h29MixClip, 2)),
                asciiHint = "SYNTH_CLUB_MIX",
                artistHint = "SYNTH_DJ"
            )

            val tlMain = Rpf9RelParser.ParsedTrackList(
                0x501,
                Rpf9RelParser.CAT_MUSIC,
                Rpf9RelParser.TrackCategory.MUSIC,
                listOf(trackMain1, trackMain2, trackMain3)
            )
            // Orphaned MUSIC TrackList overlapping >= 3 station tracks + 1 skipped track (mirrors real unlockable pool)
            val tlSkipped = Rpf9RelParser.ParsedTrackList(
                0xF00FF49C.toInt(),
                Rpf9RelParser.CAT_MUSIC,
                Rpf9RelParser.TrackCategory.MUSIC,
                listOf(trackMain1, trackMain2, trackMain3, trackSkipped)
            )
            val tlMix = Rpf9RelParser.ParsedTrackList(
                Rpf9RelParser.CLUB_MIX_THE_VAULT_TL_HASH,
                Rpf9RelParser.CAT_MUSIC,
                Rpf9RelParser.TrackCategory.MUSIC,
                listOf(trackMix)
            )

            val stationHash = 0x33445566
            val stationDisplayHash = Rpf9TextTableParser.joaat("radio_synth_alpha")
            val station = Rpf9RelParser.ParsedStation(
                stationHash = stationHash,
                displayNameHash = stationDisplayHash,
                wheelPosition = 1000,
                volumeOffsetDb = -1.0f,
                flags = 0,
                trackLists = listOf(tlMain),
                djVoiceHashes = listOf(baseDjVoiceHash)
            )

            val graph = Rpf9RelParser.ParsedMusicGraph(
                broadcastStations = listOf(station),
                sharedAdverts = emptyList(),
                sharedNews = emptyList(),
                podcastShows = emptyList(),
                standaloneMixTracks = emptyList(),
                allSoundStreamsByHash = mapOf(
                    trackMain1.soundHash to trackMain1,
                    trackMain2.soundHash to trackMain2,
                    trackMain3.soundHash to trackMain3,
                    trackSkipped.soundHash to trackSkipped,
                    trackMix.soundHash to trackMix
                ),
                allMusicTrackSettings = listOf(trackMain1, trackMain2, trackMain3, trackSkipped, trackMix),
                hiddenStations = emptyList(),
                allMusicTrackLists = listOf(tlMain, tlSkipped, tlMix),
                trackListsByHash = mapOf(
                    tlMain.trackListHash to tlMain,
                    tlSkipped.trackListHash to tlSkipped,
                    tlMix.trackListHash to tlMix
                )
            )

            val voiceTable = Rpf9SpeechParser.SpeechVoiceTable(
                voiceHash = baseDjVoiceHash,
                bankIndex = 1,
                contexts = listOf(
                    Rpf9SpeechParser.SpeechContextEntry(Rpf9SpeechParser.PARTIAL_DJ_INTRO, 1, 1),
                    Rpf9SpeechParser.SpeechContextEntry(Rpf9SpeechParser.PARTIAL_DJ_TO_NEWS, 1, 1)
                )
            )
            val speechVoices = mapOf(baseDjVoiceHash to voiceTable)
            val voiceWaveSets = mapOf(baseDjVoiceHash to voiceTable.expandAllWaveHashes29())

            val textBundle = Rpf9TextBundle(
                channelRosterIds = listOf("radio_synth_alpha", "audio_mix_the_vault"),
                displayNamesByHash = mapOf(
                    stationDisplayHash to "Station Alpha",
                    Rpf9TextTableParser.joaat("audio_mix_the_vault") to "Vault Mix"
                ),
                trackTitlesById = mapOf(
                    3001 to "Main One",
                    3002 to "Main Two",
                    3003 to "Main Three",
                    3004 to "Skipped Track",
                    3005 to "Vault Session"
                ),
                trackArtistsById = mapOf(
                    3001 to "Artist A",
                    3002 to "Artist A",
                    3003 to "Artist A",
                    3004 to "Artist B",
                    3005 to "Club DJ"
                )
            )

            // Assemble with EMPTY packToRpfIdx and EMPTY rpfIdxToPackName (100% filename-agnostic!)
            val assembled = Rpf9ArchiveScanner.assembleSeriesIndex(
                archiveId = "loose123",
                audioRpfUri = null,
                dataRpfUri = null,
                sourceFiles = tmpFiles.map { it.toURI().toString() },
                sourceMode = Rpf9SourceMode.LOOSE_ADAT,
                graph = graph,
                textBundle = textBundle,
                speechVoices = speechVoices,
                voiceWaveSets = voiceWaveSets,
                streamedAdats = streamedOut,
                bankAdats = bankOut,
                packToRpfIdx = emptyMap(),
                rpfIdxToPackName = emptyMap()
            )

            assertEquals(Rpf9SourceMode.LOOSE_ADAT, assembled.sourceMode)
            assertEquals(1, assembled.stations.size)
            val st = assembled.stations[0]
            assertEquals("Station Alpha", st.displayName)
            // 3 primary tracks + 1 recovered skipped track (via allMusicTrackLists overlap, zero filename hints!)
            val allMusicClips = st.trackLists.flatMap { it.clips }
            assertEquals(4, allMusicClips.size)
            assertEquals(setOf(3001, 3002, 3003, 3004), allMusicClips.map { it.primaryTrackId }.toSet())
            assertEquals(setOf(0, 1, 2, 3), allMusicClips.map { it.fileIndex }.toSet())
            // BOTH 0x76 speech banks (base via djVoiceHashes + unlockable via track-specific h29) bound cleanly!
            assertEquals(3, st.speechWaves.size)
            assertEquals(setOf(5, 6), st.speechWaves.map { it.fileIndex }.toSet())
            assertTrue(st.speechWaves.any { it.category == Rpf9SpeechCategory.TRACK_INTRO && it.channels == 2 })
            // Club mix resolved purely via CLUB_MIX_THE_VAULT_TL_HASH with zero filename hints!
            assertEquals(1, assembled.mixes.size)
            assertEquals("audio_mix_the_vault", assembled.mixes[0].channelId)
            assertEquals("Vault Mix", assembled.mixes[0].displayName)
            assertEquals(4, assembled.mixes[0].clips[0].fileIndex)

            // Binary Cache v6 round-trip preserving sourceMode = LOOSE_ADAT and multi-file indices
            Rpf9ArchiveScanner.writeBinaryCacheToFile(cacheTmp, "loose_v6_key", assembled)
            val restored = Rpf9ArchiveScanner.readBinaryCacheFromFile(
                file = cacheTmp,
                archiveId = "loose123",
                audioRpfUri = null,
                dataRpfUri = null,
                expectedCacheKey = "loose_v6_key"
            )
            assertNotNull(restored)
            assertEquals(Rpf9SourceMode.LOOSE_ADAT, restored!!.sourceMode)
            assertEquals(7, restored.sourceFiles.size)
            assertEquals(3, restored.stations[0].speechWaves.size)
            assertEquals(1, restored.mixes.size)
            assertEquals(4, restored.mixes[0].clips[0].fileIndex)
        } finally {
            tmpFiles.forEach { it.delete() }
            cacheTmp.delete()
        }
    }

    @Test
    fun boundedLruFdPoolNeverExceedsMaxOpenAndProtectsActiveLeases() {
        class FakeFd(val id: Int) : AutoCloseable {
            var open: Boolean = true
                private set
            override fun close() {
                open = false
            }
        }

        val created = ArrayList<FakeFd>()
        val pool = Rpf9BoundedLruPool<FakeFd>(maxOpen = Rpf9StreamRegistry.MAX_OPEN_FDS)

        // 1. Sequential access across 20 distinct loose ADAT files -> never exceeds 6 open FDs
        for (fileIdx in 0 until 20) {
            val lease = pool.acquire(
                key = fileIdx,
                isAlive = { it.open },
                opener = { FakeFd(fileIdx).also { created.add(it) } }
            )
            assertNotNull(lease)
            assertTrue("Resource must be open while leased", lease!!.resource.open)
            lease.close()
            assertTrue("Resident count must stay <= 6", pool.residentCount() <= 6)
            assertTrue("Total open count must stay <= 6", pool.totalOpenCount() <= 6)
        }
        assertEquals(20, created.size)
        assertEquals(6, pool.residentCount())
        assertEquals(6, created.count { it.open })
        assertEquals(14, created.count { !it.open })

        // Re-acquiring a hot resident key (key=19) must reuse existing open handle (no new opener call)
        val reused = pool.acquire(
            key = 19,
            isAlive = { it.open },
            opener = { FakeFd(19).also { created.add(it) } }
        )!!
        assertEquals(20, created.size)
        reused.close()

        // 2. Concurrent active leases must NEVER be closed prematurely when evicted by newer keys
        val activeLeases = (100 until 104).map { k ->
            pool.acquire(
                key = k,
                isAlive = { it.open },
                opener = { FakeFd(k).also { created.add(it) } }
            )!!
        }
        for (k in 200 until 208) {
            pool.acquire(
                key = k,
                isAlive = { it.open },
                opener = { FakeFd(k).also { created.add(it) } }
            )!!.close()
        }
        assertTrue("Active leases must stay open even after LRU eviction", activeLeases.all { it.resource.open })
        assertEquals(6, pool.residentCount())

        // Releasing evicted active leases closes them immediately
        activeLeases.forEach { it.close() }
        assertEquals(6, pool.residentCount())
        assertEquals(6, pool.totalOpenCount())
        assertEquals(6, created.count { it.open })

        // 3. closeAll() closes every remaining open resource cleanly
        pool.closeAll()
        assertEquals(0, pool.residentCount())
        assertEquals(0, pool.totalOpenCount())
        assertEquals(0, created.count { it.open })
    }

    // ── Stage 4D Regression Tests (data.rpf Step B, cid=7 +0x05, Art-Skip & Title Polish) ──

    /**
     * Builds a valid `0DRP` SIMD SwissTable binary (optionally splitting the UTF-8 string pool
     * into a separate trailing byte array so `needsTrailingStringPool == true`).
     */
    private fun buildSynthetic0drpTable(
        entries: List<Pair<Int, String>>,
        minSelfContainedBytes: Int = 0,
        splitTrailingStringPool: Boolean = false
    ): Pair<ByteArray, ByteArray?> {
        // Section 1: SwissSlots (0x101), Section 2: ValueNodes (16B each), Section 3: UTF-8 StringPool
        val numGroups = ((entries.size + 15) / 16).coerceAtLeast(1)
        val slotSize = numGroups * 0x110
        val valNodeSize = entries.size * 16

        val strOut = ByteArrayOutputStream()
        val strRelOffsets = IntArray(entries.size)
        for ((idx, pair) in entries.withIndex()) {
            strRelOffsets[idx] = strOut.size()
            strOut.write(pair.second.toByteArray(StandardCharsets.UTF_8))
            strOut.write(0)
        }
        while (strOut.size() % 16 != 0) strOut.write(0)
        val stringPoolBytes = strOut.toByteArray()

        val hdrAndSecTblSize = 0x40 + 3 * 16 // 0x40 header + 3 section descriptors (0x70)
        val slotBase = 0x80
        val valBase = slotBase + slotSize
        val rawStrBase = valBase + valNodeSize
        val strBase = if (!splitTrailingStringPool && minSelfContainedBytes > rawStrBase + stringPoolBytes.size) {
            minSelfContainedBytes - stringPoolBytes.size
        } else {
            rawStrBase
        }

        val indexBufSize = if (splitTrailingStringPool) rawStrBase else (strBase + stringPoolBytes.size)
        val indexBytes = ByteArray(indexBufSize)
        val bb = ByteBuffer.wrap(indexBytes).order(ByteOrder.LITTLE_ENDIAN)

        // 0DRP header: +0x08 secEndOff, +0x10 "0DRP", +0x38 secTblOff
        bb.putLong(0x08, 0x50000000L or hdrAndSecTblSize.toLong())
        "0DRP".toByteArray(StandardCharsets.US_ASCII).copyInto(indexBytes, 0x10)
        bb.putLong(0x38, 0x50000000L or 0x40L)

        // Section 1: SwissSlots (type = 0x101)
        bb.putInt(0x40, 0x00000101)
        bb.putInt(0x44, slotSize)
        bb.putLong(0x48, 0x50000000L or slotBase.toLong())

        // Section 2: ValueNodes (type = 0x00000002)
        bb.putInt(0x50, 0x00000002)
        bb.putInt(0x54, valNodeSize)
        bb.putLong(0x58, 0x50000000L or valBase.toLong())

        // Section 3: StringPool (type = 0x00000003) — points at/past indexBytes.size when split!
        bb.putInt(0x60, 0x00000003)
        bb.putInt(0x64, stringPoolBytes.size)
        bb.putLong(0x68, 0x50000000L or strBase.toLong())

        // Initialize all control bytes to 0x80 (empty)
        for (g in 0 until numGroups) {
            val gOff = slotBase + g * 0x110
            for (k in 0 until 16) indexBytes[gOff + k] = 0x80.toByte()
        }

        fun packPtr(secId: Int, byteOff: Int): Long =
            (secId.toLong() and 0xFFFFFL) or (byteOff.toLong() shl 20)

        for ((idx, pair) in entries.withIndex()) {
            val g = idx / 16
            val k = idx % 16
            val gOff = slotBase + g * 0x110
            indexBytes[gOff + k] = 0x01 // occupied slot (< 0x80)
            val slotOff = gOff + 16 + k * 16
            bb.putInt(slotOff, pair.first)
            bb.putInt(slotOff + 4, 0)
            bb.putLong(slotOff + 8, packPtr(2, idx * 16))

            val valOff = valBase + idx * 16
            bb.putLong(valOff, 0L)
            bb.putLong(valOff + 8, packPtr(3, strRelOffsets[idx]))
        }

        return if (splitTrailingStringPool) {
            indexBytes to stringPoolBytes
        } else {
            System.arraycopy(stringPoolBytes, 0, indexBytes, strBase, stringPoolBytes.size)
            indexBytes to null
        }
    }

    @Test
    fun intactDataRpfCandidateRankingAndZlibTextExtraction() {
        // 1. Verify DATA_RPF9 ranking NEVER picks tiny appdata0.rpf (8.8 KB) or common.rpf (6.6 MB) over data.rpf (481.5 MB)
        val namedRootCandidates = listOf(
            "appdata0.rpf" to 8_880L,
            "common.rpf" to 6_642_192L,
            "data.rpf" to 481_544_304L,
            "world_assets.rpf" to 25_000_000_000L
        )
        assertEquals(2, Rpf9ArchiveScanner.selectBestDataRpfCandidate(namedRootCandidates))

        // Verify filename-agnostic hex-renamed dump also ranks the ~481.5 MB data archive #1!
        val hexRootCandidates = listOf(
            "0x0001AAAA.rpf" to 8_880L,
            "0x0002BBBB.rpf" to 6_642_192L,
            "0x0003CCCC.rpf" to 481_544_304L,
            "0x0004DDDD.rpf" to 25_000_000_000L
        )
        assertEquals(2, Rpf9ArchiveScanner.selectBestDataRpfCandidate(hexRootCandidates))

        // 2. Build a synthetic intact 9FPR data.rpf containing zlib-compressed:
        //    - RBF0 channel roster (2048B-aligned)
        //    - english_main 0DRP (> 1 MB uncompressed, 2048B + 0x10 aligned)
        //    - trackid_index 0DRP (< 1 MB) + 16B-aligned trailing trackid_strings zlib stream
        fun zlibStream(raw: ByteArray): ByteArray {
            val def = java.util.zip.Deflater()
            def.setInput(raw)
            def.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
            def.end()
            return out.toByteArray()
        }

        val rbf0Raw = (
            "RBF0\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000" +
                "radio_flash_fm\u0000radio_menu_feedback\u0000audio_mix_haitian\u0000audio_podcast_drunk_kings\u0000"
            ).toByteArray(StandardCharsets.ISO_8859_1)

        val (englishRaw, _) = buildSynthetic0drpTable(
            entries = listOf(
                Rpf9TextTableParser.joaat("radio_flash_fm") to "Flash FM",
                Rpf9TextTableParser.joaat("audio_mix_haitian") to "The Sniper of La Perle",
                Rpf9TextTableParser.joaat("audio_podcast_drunk_kings") to "Drunk Kings",
                Rpf9TextTableParser.joaat("9001s") to "Fallback Main Song",
                Rpf9TextTableParser.joaat("9001a") to "Fallback Main Artist"
            ),
            minSelfContainedBytes = 1_100_000,
            splitTrailingStringPool = false
        )

        val (trackIdxRaw, trackStrRaw) = buildSynthetic0drpTable(
            entries = listOf(
                Rpf9TextTableParser.joaat("1302s") to "Symphony Movement",
                Rpf9TextTableParser.joaat("1302a") to "Classical Ensemble",
                Rpf9TextTableParser.joaat("7001s") to "Midnight Drive",
                Rpf9TextTableParser.joaat("7001a") to "Synth Runner"
            ),
            splitTrailingStringPool = true
        )
        assertTrue(Rpf9TextTableParser.needsTrailingStringPool(trackIdxRaw))

        val zRbf0 = zlibStream(rbf0Raw)
        val zEng = zlibStream(englishRaw)
        val zTrkIdx = zlibStream(trackIdxRaw)
        val zTrkStr = zlibStream(trackStrRaw!!)

        val archiveOut = ByteArrayOutputStream()
        // Outer 9FPR header (sector 0: 0..2047)
        val rpfHdr = ByteArray(2048).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(0, Rpf9AdatParser.MAGIC_RPF9)
                putInt(4, 0x1000)
                putInt(32, 0x10007)
                putInt(36, 699)
            }
        }
        archiveOut.write(rpfHdr)

        fun padTo(align: Int) {
            while (archiveOut.size() % align != 0) archiveOut.write(0)
        }

        // Write english_main at 2048B + 0x10 alignment (matching real data.rpf @ 0x19BE010)
        padTo(2048)
        archiveOut.write(ByteArray(0x10))
        archiveOut.write(zEng)

        // Write trackid_index at 2048B + 0x10 alignment + trackid_strings at next 16B alignment (matching 0x1C1C010 + 0x1C20800)
        padTo(2048)
        archiveOut.write(ByteArray(0x10))
        archiveOut.write(zTrkIdx)
        padTo(16)
        archiveOut.write(zTrkStr)

        // Write RBF0 at 2048B alignment (matching real data.rpf @ 0x11E93000)
        padTo(2048)
        archiveOut.write(zRbf0)
        padTo(2048)

        val tmpDataRpf = File.createTempFile("rpf9_synth_data_", ".rpf")
        try {
            tmpDataRpf.writeBytes(archiveOut.toByteArray())
            RandomAccessFile(tmpDataRpf, "r").use { raf ->
                val bundle = Rpf9ArchiveScanner.scanDataRpfChannelForText(raf.channel, raf.length())
                assertEquals(
                    listOf("audio_mix_haitian", "audio_podcast_drunk_kings", "radio_flash_fm"),
                    bundle.channelRosterIds
                )
                assertEquals("Flash FM", bundle.resolveDisplayName(Rpf9TextTableParser.joaat("radio_flash_fm")))
                assertEquals("Drunk Kings", bundle.resolveDisplayName(Rpf9TextTableParser.joaat("audio_podcast_drunk_kings")))
                assertEquals("Symphony Movement", bundle.resolveTrackTitle(1302))
                assertEquals("Classical Ensemble", bundle.resolveTrackArtist(1302))
                assertEquals("Midnight Drive", bundle.resolveTrackTitle(7001))
                assertEquals("Synth Runner", bundle.resolveTrackArtist(7001))
                // Merged fallback from english_main
                assertEquals("Fallback Main Song", bundle.resolveTrackTitle(9001))
                assertEquals("Fallback Main Artist", bundle.resolveTrackArtist(9001))
            }
        } finally {
            tmpDataRpf.delete()
        }
    }

    @Test
    fun cid7ExactFiveByteHeaderAndAsciiSanitizationPreventsLeadingGarbage() {
        // Verify sanitizeRelAscii strips 0xAA (U+00AA), UTF-8 replacement (U+FFFD), and control bytes
        assertEquals("ELTONJOHN", Rpf9RelParser.sanitizeRelAscii("\u00AAELTONJOHN"))
        assertEquals("KODAKBLACK", Rpf9RelParser.sanitizeRelAscii("\uFFFDKODAKBLACK\u0000\u0007"))
        assertEquals("PAWSA", Rpf9RelParser.sanitizeRelAscii("  \u00AA\uFFFDP\u0000AWSA  "))

        // Verify exact binary cid=7 object header: [0x07, 0xAA, 0xAA, 0xAA, 0xAA, 'B','B','T','R','I','C','K','Z', 0x00...]
        val rawCid7 = ByteArray(76).apply {
            this[0] = 0x07
            this[1] = 0xAA.toByte()
            this[2] = 0xAA.toByte()
            this[3] = 0xAA.toByte()
            this[4] = 0xAA.toByte()
            "BBTRICKZ".toByteArray(StandardCharsets.US_ASCII).copyInto(this, 5)
        }
        val relData = ByteArray(12 + rawCid7.size).apply {
            System.arraycopy(rawCid7, 0, this, 12, rawCid7.size)
        }
        val cont = Rpf9RelParser.RelContainer(
            version = Rpf9RelParser.REL_VERSION_MUSIC,
            dataSize = 4 + rawCid7.size,
            changelist = 0x045A88EA,
            data = relData,
            objOffsets = hashMapOf(0x1234 to ((12L shl 32) or rawCid7.size.toLong())),
            extTargetHashes = IntArray(0),
            extTargetFlags = IntArray(0),
            patchOffsets = HashSet()
        )
        val parsed = Rpf9RelParser.sanitizeRelAscii(cont.readNullTerminatedAscii(12 + 0x05, 64))
        assertEquals("BBTRICKZ", parsed)
        assertFalse(parsed.contains('\uFFFD'))
        assertFalse(parsed.contains('\u00AA'))
    }

    @Test
    fun untitledCollectionTracksSkipAlbumArtAndPossessiveMixTitlePolished() {
        // 1. Neutral possessive formatting for apartment/venue mix fallback label
        assertEquals(
            "Giorgio's Apartment",
            Rpf9ArchiveScanner.formatMixFallbackTitle("core.radiostation.dj_mixes_giorgios_apartment")
        )

        val index = Rpf9SeriesIndex(
            archiveId = "artskip",
            audioRpfUri = null,
            dataRpfUri = null,
            stations = emptyList(),
            sharedAdverts = emptyList(),
            sharedNews = emptyList(),
            podcasts = emptyList(),
            mixes = emptyList(),
            trackTitlesById = mapOf(8101 to "Real Jukebox Song", 8102 to "Unmixed Club Anthem"),
            trackArtistsById = mapOf(8101 to "Jukebox Band", 8102 to "Resident Producer")
        )

        // 2. Ambient & Venue collection: 2 untitled loops + 1 titled jukebox song
        val ambLoop1 = testClip(0x1000L, 90_000L, trackId = -1).copy(asciiHint = "", artistHint = "")
        val ambLoop2 = testClip(0x2000L, 95_000L, trackId = -1).copy(asciiHint = "ELEVATOR_LOOP_02", artistHint = "")
        val ambRealSong = testClip(0x3000L, 195_000L, trackId = 8101)

        val ambStation = Rpf9CollectionTracklistStation.forAmbientCollection(
            stationGroupId = "grp1",
            virtualMediaId = "rpf9_ambient|grp1|ambient_demo",
            seriesIndex = index,
            collection = Rpf9AmbientCollectionEntry("ambient_demo", "Hotel Lobby", listOf(ambLoop1, ambLoop2, ambRealSong))
        )
        val ambTracks = ambStation.getCleanTracks()
        assertEquals(3, ambTracks.size)
        // Both untitled / artistless ambient loops MUST instant-skip online album art
        assertTrue(ambTracks[0].skipAlbumArt)
        assertTrue(AlbumArtDownloader.shouldSkip(ambTracks[0].artist, ambTracks[0].title))
        assertTrue(ambTracks[1].skipAlbumArt)
        assertTrue(AlbumArtDownloader.shouldSkip(ambTracks[1].artist, ambTracks[1].title))
        // All Ambient & Venue tracks keep skipAlbumArt = true (no online lookups for venue/cover/stem clips)
        assertTrue(ambTracks[2].skipAlbumArt)

        // 3. Club Mix collection: 2 untitled apartment stems + 1 untitled unmixed Track N + 1 titled unmixed song
        val mixPart1 = testClip(0x4000L, 300_000L, trackId = -1).copy(asciiHint = "", artistHint = "")
        val mixPart2 = testClip(0x5000L, 320_000L, trackId = -1).copy(asciiHint = "", artistHint = "")
        val unmixedUntitled = testClip(0x6000L, 210_000L, trackId = -1).copy(asciiHint = "", artistHint = "")
        val unmixedTitled = testClip(0x7000L, 225_000L, trackId = 8102)

        val mixStation = Rpf9CollectionTracklistStation.forClubMix(
            stationGroupId = "grp1",
            virtualMediaId = "rpf9_mix|grp1|audio_mix_giorgios_apartment",
            seriesIndex = index,
            mix = Rpf9MixEntry(
                channelId = "audio_mix_giorgios_apartment",
                displayName = "Giorgio's Apartment",
                clips = listOf(mixPart1, mixPart2),
                unmixedClips = listOf(unmixedUntitled, unmixedTitled)
            ),
            iconUri = null
        )
        val mixTracks = mixStation.getCleanTracks()
        assertEquals(4, mixTracks.size)

        val part1 = mixTracks.first { it.title.contains("Part 1") }
        val part2 = mixTracks.first { it.title.contains("Part 2") }
        val untitledUnmixed = mixTracks.first { it.title == "Track 1" }
        val titledUnmixed = mixTracks.first { it.title == "Unmixed Club Anthem" }

        assertTrue(part1.skipAlbumArt && AlbumArtDownloader.shouldSkip(part1.artist, part1.title))
        assertTrue(part2.skipAlbumArt && AlbumArtDownloader.shouldSkip(part2.artist, part2.title))
        assertTrue(untitledUnmixed.skipAlbumArt && AlbumArtDownloader.shouldSkip(untitledUnmixed.artist, untitledUnmixed.title))
        assertFalse(titledUnmixed.skipAlbumArt)
        assertFalse(AlbumArtDownloader.shouldSkip(titledUnmixed.artist, titledUnmixed.title))

        // Self-titled real studio songs must NEVER be false-positively skipped
        assertFalse(AlbumArtDownloader.shouldSkip("Black Sabbath", "Black Sabbath"))
    }

    @Test
    fun liveTimelineResumesMidSongAndAdvancesAcrossSwitches() {
        val song1 = testClip(0x1000L, 180_000L, trackId = 901)
        val song2 = testClip(0x2000L, 200_000L, trackId = 902)
        val song3 = testClip(0x3000L, 150_000L, trackId = 903)
        val speechWave = Rpf9SpeechWaveEntry(
            fileIndex = 0,
            adatOffset = 0x5000L,
            waveIndex = 0,
            hash29 = 0x123456,
            dataRelOffset = 0x100,
            dataSize = 1024,
            totalFrames = 48_000L * 8L,
            sampleRate = 48_000,
            channels = 1,
            category = Rpf9SpeechCategory.GENERIC_INTRO
        )

        val script = ArrayDeque(
            listOf(
                Rpf9BroadcastStep(clip = song1, segmentType = RadioSegmentType.Song, startOffsetMs = 30_000L),
                Rpf9BroadcastStep(standaloneSpeechWave = speechWave, segmentType = RadioSegmentType.DJChatter),
                Rpf9BroadcastStep(clip = song2, segmentType = RadioSegmentType.Song, startOffsetMs = 0L),
                Rpf9BroadcastStep(clip = song3, segmentType = RadioSegmentType.Song, startOffsetMs = 0L)
            )
        )
        val timeline = Rpf9LiveTimeline()

        // 1. Initial tune-in at t=10_000ms starts song1 at 30_000ms drop-in
        val initial = timeline.resolveForTuneIn(nowElapsedMs = 10_000L, nowWallMs = 1_000_000L) { _, _ ->
            script.removeFirstOrNull()
        }
        assertNotNull(initial)
        assertEquals(song1, initial!!.clip)
        assertEquals(30_000L, initial.startOffsetMs)

        // 2. User tunes away and returns 25s later (t=35_000ms): MUST resume SAME song1 at 55_000ms
        val midResume = timeline.resolveForTuneIn(nowElapsedMs = 35_000L, nowWallMs = 1_025_000L) { _, _ ->
            fail("Must not draw a new clip while current song is still airing")
            null
        }
        assertNotNull(midResume)
        assertEquals(song1, midResume!!.clip)
        assertEquals(55_000L, midResume.startOffsetMs)

        // 3. User tunes away for 170s (t=205_000ms): song1 (180s total, 150s left from initial) +
        //    8s speech wave finished, landing cleanly 37s into song2!
        //    anchorElapsed = 10_000 - 30_000 = -20_000; elapsed = 205_000 - (-20_000) = 225_000
        //    remaining after song1 (180_000) = 45_000; after 8_000 speechWave = 37_000 inside song2 (200_000)
        val advanced = timeline.resolveForTuneIn(nowElapsedMs = 205_000L, nowWallMs = 1_195_000L) { _, _ ->
            script.removeFirstOrNull()
        }
        assertNotNull(advanced)
        assertEquals(song2, advanced!!.clip)
        assertEquals(37_000L, advanced.startOffsetMs)

        // 4. Returning 10s later (t=215_000ms) resumes song2 at 47_000ms
        val resumedSong2 = timeline.resolveForTuneIn(nowElapsedMs = 215_000L, nowWallMs = 1_205_000L) { _, _ ->
            fail("Should resume song2 without advancing")
            null
        }
        assertNotNull(resumedSong2)
        assertEquals(song2, resumedSong2!!.clip)
        assertEquals(47_000L, resumedSong2.startOffsetMs)
    }

    @Test
    fun virtualSeekableOggMatchesFullSynthesisAndServesArbitraryMidFileSeeks() {
        // Build a synthetic 4-page 0x48 streamed ADAT (blockSize = 4096 B, 2 blocks/page: blk0 sentinel + blk1 Opus pkts)
        val blockSize = 4096
        val numPages = 4
        val packetsPerPage = 30 // > PACKETS_PER_OGG_PAGE (25) so each ADAT page emits multiple Ogg pages
        val opusPkt = ByteArray(48) { idx -> if (idx == 0) 0xF8.toByte() else ((idx * 37) and 0xFF).toByte() } // 20ms (960 frames)
        val dataSize = blockSize * numPages

        val tmp = File.createTempFile("rpf9_virtual_seek_", ".bin")
        try {
            FileOutputStream(tmp).use { fos ->
                for (p in 0 until numPages) {
                    val page = ByteArray(blockSize)
                    val bb = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
                    bb.putInt(0, -1) // 0xFFFFFFFF streamed page sentinel
                    bb.putInt(4, 1)  // stem0 occupies block 1
                    var off = Rpf9AdatParser.PAGE_BLOCK_BYTES
                    for (k in 0 until packetsPerPage) {
                        page[off] = (opusPkt.size and 0xFF).toByte()
                        page[off + 1] = ((opusPkt.size ushr 8) and 0xFF).toByte()
                        System.arraycopy(opusPkt, 0, page, off + 2, opusPkt.size)
                        off += 2 + opusPkt.size
                    }
                    fos.write(page)
                }
            }

            val totalFrames = (numPages * packetsPerPage * 960).toLong()
            val hdr = Rpf9AdatParser.AdatStreamHeader(
                adatOffset = 0L,
                dataAbsOffset = 0L,
                dataSize = dataSize,
                blockCount = numPages,
                blockSize = blockSize,
                stemCount = 1,
                sampleRate = 48_000,
                channels = 2,
                codec = Rpf9AdatParser.CODEC_OPUS,
                totalInterleavedSamples = totalFrames * 2L,
                totalFrames = totalFrames,
                seekInterleaved = LongArray(numPages) { it.toLong() * packetsPerPage * 960L * 2L }
            )
            val serial = 0x13579BDF

            FileInputStream(tmp).use { fis ->
                val ch = fis.channel
                val fullOgg = Rpf9StreamingDataSource.synthesizeFullOggOpus(ch, hdr, serial)
                val vIndex = Rpf9StreamingDataSource.buildVirtualOggIndex(ch, hdr, serial)

                assertEquals(fullOgg.size.toLong(), vIndex.totalVirtualBytes)

                // 1. Full sequential virtual read MUST be 100% byte-for-byte identical to synthesizeFullOggOpus
                val virtualFull = Rpf9StreamingDataSource.readVirtualRange(ch, vIndex, 0L, fullOgg.size)
                assertArrayEquals(fullOgg, virtualFull)

                // 2. Arbitrary mid-file seek offsets (crossing header->page0, mid-page1->page2, and EOS tail)
                val probeOffsets = longArrayOf(
                    13L,
                    vIndex.pageOggStartOffset[1],
                    vIndex.pageOggStartOffset[2] + 37L,
                    vIndex.totalVirtualBytes - 512L
                )
                for (pos in probeOffsets) {
                    val len = minOf(600, (vIndex.totalVirtualBytes - pos).toInt())
                    val slice = Rpf9StreamingDataSource.readVirtualRange(ch, vIndex, pos, len)
                    assertArrayEquals(
                        "Mismatch at virtual byte offset $pos",
                        fullOgg.copyOfRange(pos.toInt(), pos.toInt() + len),
                        slice
                    )
                }

                // 3. Verify every indexed ADAT page starts on a valid 'OggS' capture with monotonic granule & valid CRC-32
                var prevGranule = -1L
                for (p in 0 until numPages) {
                    val pageStart = vIndex.pageOggStartOffset[p]
                    val pageLen = (vIndex.pageOggStartOffset[p + 1] - pageStart).toInt()
                    val rendered = Rpf9StreamingDataSource.readVirtualRange(ch, vIndex, pageStart, pageLen)
                    assertTrue(rendered.size >= 27)
                    assertEquals('O'.code.toByte(), rendered[0])
                    assertEquals('g'.code.toByte(), rendered[1])
                    assertEquals('g'.code.toByte(), rendered[2])
                    assertEquals('S'.code.toByte(), rendered[3])

                    // Walk every Ogg page inside this ADAT page slice and verify CRC-32 + monotonic granules
                    var cur = 0
                    while (cur + 27 <= rendered.size) {
                        assertEquals('O'.code.toByte(), rendered[cur])
                        assertEquals('g'.code.toByte(), rendered[cur + 1])
                        assertEquals('g'.code.toByte(), rendered[cur + 2])
                        assertEquals('S'.code.toByte(), rendered[cur + 3])
                        val bb = ByteBuffer.wrap(rendered).order(ByteOrder.LITTLE_ENDIAN)
                        val hdrType = rendered[cur + 5].toInt() and 0xFF
                        val granule = bb.getLong(cur + 6)
                        val storedCrc = bb.getInt(cur + 22)
                        val segs = rendered[cur + 26].toInt() and 0xFF
                        var bodyLen = 0
                        for (s in 0 until segs) bodyLen += rendered[cur + 27 + s].toInt() and 0xFF
                        val totalOggPageLen = 27 + segs + bodyLen
                        val copyForCrc = rendered.copyOfRange(cur, cur + totalOggPageLen)
                        copyForCrc[22] = 0; copyForCrc[23] = 0; copyForCrc[24] = 0; copyForCrc[25] = 0
                        assertEquals(storedCrc, Rpf9StreamingDataSource.computeOggCrc32(copyForCrc))
                        assertTrue("Granule must be monotonic", granule >= prevGranule)
                        prevGranule = granule
                        if (p == numPages - 1 && cur + totalOggPageLen == rendered.size) {
                            assertTrue("Final page must carry EOS flag", (hdrType and 0x04) != 0)
                        }
                        cur += totalOggPageLen
                    }
                    assertEquals(rendered.size, cur)
                }
            }
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun frozenSnapshotRecoveryPreventsCascadeWhilePreservingOrphanAndMirrorTracks() {
        fun makeTrack(id: Int, durMs: Int = 180_000): Rpf9RelParser.ParsedTrack {
            val h29 = 0x100000 + id
            return Rpf9RelParser.ParsedTrack(
                trackSettingsHash = 0x200000 + id,
                soundHash = 0x300000 + id,
                durationMs = durMs,
                stemCount = 1,
                stems = listOf(Rpf9RelParser.StreamStemRef(0, h29, h29, 2)),
                asciiHint = "TRACK_$id",
                artistHint = "ARTIST_$id"
            )
        }

        fun makeAdat(id: Int, durMs: Int = 180_000, rpfIdx: Int = 2, tid: Int = 0): Rpf9AdatParser.AdatSummary {
            val h29 = 0x100000 + id
            val markers = if (tid > 0) listOf(Rpf9AdatParser.TrackIdMarker(tid, 0L, 0L)) else emptyList()
            return Rpf9AdatParser.AdatSummary(
                rpfIndex = rpfIdx,
                rpfOffset = 0L,
                adatOffset = id.toLong() * 0x10000L,
                adatSize = 0x8000,
                flags = Rpf9AdatParser.FLAG_IS_STREAMED,
                isStreamed = true,
                channels = 2,
                sampleRate = 48_000,
                codec = Rpf9AdatParser.CODEC_OPUS,
                stemCount = 1,
                totalFrames = (durMs.toLong() * 48L),
                durationMs = durMs.toDouble(),
                streamHashes29 = intArrayOf(h29),
                dataChunkRelOffset = 0x1000,
                dataChunkSize = 0x7000,
                blockSize = 524_288,
                blockCount = 1,
                trackMarkers = markers,
                djWindow = DjMarkerWindow(),
                fileIndex = 0
            )
        }

        // Station A (4 base tracks: 1..4), Station B (4 base tracks: 11..14), Station C (4 base tracks: 21..24)
        val stATracks = (1..4).map { makeTrack(it) }
        val stBTracks = (11..14).map { makeTrack(it) }
        val stCTracks = (21..24).map { makeTrack(it) }
        // Extra tracks: 31..32 genuine orphan unlockables for Station C; 33 genuine hidden TrackID track for Station C
        val stCOrphanExtras = (31..32).map { makeTrack(it) }
        val stCHiddenExtra = makeTrack(33)
        // Club mix track (41) + hidden unmixed tracks (51..58) + ambient gang track (61)
        val clubTrack = makeTrack(41)
        val hiddenUnmixedTracks = (51..58).map { makeTrack(it) }
        val ambientGangTrack = makeTrack(61)

        // Multi-station ambient mix TrackList (3 from A + 1 from B + 2 from hiddenUnmixed) — MUST NOT leak into A!
        val multiStationPlaylistTl = Rpf9RelParser.ParsedTrackList(
            trackListHash = 0x61D65226,
            categoryHash = Rpf9RelParser.CAT_MUSIC,
            category = Rpf9RelParser.TrackCategory.MUSIC,
            tracks = listOf(stATracks[0], stATracks[1], stATracks[2], stBTracks[0], hiddenUnmixedTracks[0], hiddenUnmixedTracks[1])
        )
        // Hidden unmixed TrackList (8 tracks, owned by hidden station) — MUST NOT cascade into A!
        val hiddenUnmixedTl = Rpf9RelParser.ParsedTrackList(
            trackListHash = 0x71000001,
            categoryHash = Rpf9RelParser.CAT_MUSIC,
            category = Rpf9RelParser.TrackCategory.MUSIC,
            tracks = hiddenUnmixedTracks
        )
        // Hidden gang venue station mixing 3 Station B + 1 Station A + 1 untitled gang track — MUST NOT leak into B!
        val gangVenueTl = Rpf9RelParser.ParsedTrackList(
            trackListHash = 0x71000002,
            categoryHash = Rpf9RelParser.CAT_MUSIC,
            category = Rpf9RelParser.TrackCategory.MUSIC,
            tracks = listOf(stBTracks[0], stBTracks[1], stBTracks[2], stATracks[0], ambientGangTrack)
        )
        // Genuine orphan unlockables TrackList for Station C (3 from C + 2 unlockables, NOT owned by any cid=16)
        val genuineOrphanTl = Rpf9RelParser.ParsedTrackList(
            trackListHash = 0x71000003,
            categoryHash = Rpf9RelParser.CAT_MUSIC,
            category = Rpf9RelParser.TrackCategory.MUSIC,
            tracks = listOf(stCTracks[0], stCTracks[1], stCTracks[2], stCOrphanExtras[0], stCOrphanExtras[1])
        )
        // Hidden mirror station for Station C (all 4 C tracks + 1 TrackID-tagged hidden track + 1 club track)
        val stCMirrorTl = Rpf9RelParser.ParsedTrackList(
            trackListHash = 0x71000004,
            categoryHash = Rpf9RelParser.CAT_MUSIC,
            category = Rpf9RelParser.TrackCategory.MUSIC,
            tracks = stCTracks + listOf(stCHiddenExtra, clubTrack)
        )
        val clubMixTl = Rpf9RelParser.ParsedTrackList(
            trackListHash = Rpf9RelParser.CLUB_MIX_JOH_TRACKS_TL_HASH,
            categoryHash = Rpf9RelParser.CAT_MUSIC,
            category = Rpf9RelParser.TrackCategory.MUSIC,
            tracks = listOf(clubTrack)
        )

        val stA = Rpf9RelParser.ParsedStation(0xA001, 0xA001, 1000, 0f, 0, listOf(
            Rpf9RelParser.ParsedTrackList(0x1001, Rpf9RelParser.CAT_MUSIC, Rpf9RelParser.TrackCategory.MUSIC, stATracks)
        ))
        val stB = Rpf9RelParser.ParsedStation(0xB001, 0xB001, 2000, 0f, 0, listOf(
            Rpf9RelParser.ParsedTrackList(0x1002, Rpf9RelParser.CAT_MUSIC, Rpf9RelParser.TrackCategory.MUSIC, stBTracks)
        ))
        val stC = Rpf9RelParser.ParsedStation(0xC001, 0xC001, 3000, 0f, 0, listOf(
            Rpf9RelParser.ParsedTrackList(0x1003, Rpf9RelParser.CAT_MUSIC, Rpf9RelParser.TrackCategory.MUSIC, stCTracks)
        ))
        val hiddenUnmixedHost = Rpf9RelParser.ParsedStation(0xD001, 0xD001, 21000, 0f, 0x10, listOf(hiddenUnmixedTl))
        val hiddenGangHost = Rpf9RelParser.ParsedStation(0xD002, 0xD002, 21000, 0f, 0x10, listOf(gangVenueTl))
        val hiddenStCMirror = Rpf9RelParser.ParsedStation(0xD003, 0xD003, 21000, 0f, 0x10, listOf(stCMirrorTl))

        val graph = Rpf9RelParser.ParsedMusicGraph(
            broadcastStations = listOf(stA, stB, stC),
            sharedAdverts = emptyList(),
            sharedNews = emptyList(),
            podcastShows = emptyList(),
            standaloneMixTracks = emptyList(),
            allSoundStreamsByHash = emptyMap(),
            hiddenStations = listOf(hiddenUnmixedHost, hiddenGangHost, hiddenStCMirror),
            allMusicTrackLists = listOf(
                multiStationPlaylistTl,
                hiddenUnmixedTl,
                gangVenueTl,
                genuineOrphanTl,
                stCMirrorTl,
                clubMixTl
            ),
            trackListsByHash = mapOf(clubMixTl.trackListHash to clubMixTl)
        )

        val adats = buildList {
            for (id in 1..4) add(makeAdat(id, tid = 1000 + id))
            for (id in 11..14) add(makeAdat(id, tid = 1100 + id))
            for (id in 21..24) add(makeAdat(id, tid = 1200 + id))
            for (id in 31..32) add(makeAdat(id, tid = 1520 + (id - 31)))
            add(makeAdat(33, tid = 1578))
            add(makeAdat(41, tid = 0))
            for (id in 51..58) add(makeAdat(id, tid = 2200 + (id - 51)))
            add(makeAdat(61, tid = 0))
        }

        val textBundle = Rpf9TextBundle(
            displayNamesByHash = mapOf(
                0xA001 to "Station Alpha",
                0xB001 to "Station Beta",
                0xC001 to "Station Gamma"
            )
        )

        val idx = Rpf9ArchiveScanner.assembleSeriesIndex(
            archiveId = "cascade_test",
            audioRpfUri = null,
            dataRpfUri = null,
            sourceFiles = listOf("mem://test"),
            sourceMode = Rpf9SourceMode.LOOSE_ADAT,
            graph = graph,
            textBundle = textBundle,
            speechVoices = emptyMap(),
            voiceWaveSets = emptyMap(),
            streamedAdats = adats,
            bankAdats = emptyList(),
            packToRpfIdx = emptyMap(),
            rpfIdxToPackName = emptyMap()
        )

        val resA = idx.getStationByHash(0xA001)!!
        val resB = idx.getStationByHash(0xB001)!!
        val resC = idx.getStationByHash(0xC001)!!

        // Zero cascade into Station Alpha & Station Beta!
        assertEquals(4, resA.trackLists.flatMap { it.clips }.distinctBy { it.locationKey }.size)
        assertEquals(4, resB.trackLists.flatMap { it.clips }.distinctBy { it.locationKey }.size)
        // Station Gamma recovers strictly 2 orphan + 1 TrackID-tagged hidden = 7 (zero club track leakage!)
        val cClips = resC.trackLists.flatMap { it.clips }.distinctBy { it.locationKey }
        assertEquals(7, cClips.size)
        assertFalse("Club mix track must never leak into broadcast station", cClips.any { it.adatOffset == 41L * 0x10000L })
        assertTrue(cClips.any { it.primaryTrackId == 1520 })
        assertTrue(cClips.any { it.primaryTrackId == 1521 })
        assertTrue(cClips.any { it.primaryTrackId == 1578 })
    }

    @Test
    fun stationInfoGen4PrefixIsolationAndBlankDjHostSupport() {
        StationInfoRepository.loadLinesForTest(
            sequenceOf(
                "station_key\tgenre\tdj_host\talt_schedule",
                "flash_fm\t80s POP / NEW WAVE\tToni\t",
                "gen4_rpf9:flash_fm\tPop\tRobyn\t",
                "gen4_rpf9:symphony_fm\tClassical\t\t",
                "gen4_rpf9:jazz_demo\tSmooth & Modern Jazz\tHost Day\tNIGHT=Host Night"
            )
        )

        // Gen4 gets Gen4 host; legacy Gen1 keeps legacy host with zero collision
        val gen4Flash = StationInfoRepository.lookupLoaded("Flash FM", era = SeriesEra.GEN4_RPF9)
        assertNotNull(gen4Flash)
        assertEquals("Pop", gen4Flash!!.genre)
        assertEquals("Robyn", gen4Flash.djHost)

        val legacyFlash = StationInfoRepository.lookupLoaded("Flash FM", era = null)
        assertNotNull(legacyFlash)
        assertEquals("Toni", legacyFlash!!.djHost)

        // Uncredited Gen4 voice (blank dj_host) MUST still load its genre cleanly with empty djHost
        val gen4Sym = StationInfoRepository.lookupLoaded("Symphony FM", era = SeriesEra.GEN4_RPF9)
        assertNotNull(gen4Sym)
        assertEquals("Classical", gen4Sym!!.genre)
        assertEquals("", gen4Sym.djHost)

        // Dual-DJ schedule switches cleanly at night
        val dayJazz = StationInfoRepository.lookupLoaded(
            rawName = "Jazz Demo",
            era = SeriesEra.GEN4_RPF9,
            timeBucket = com.sc.gtradio.media.TimeOfDayBucket.AFTERNOON
        )
        val nightJazz = StationInfoRepository.lookupLoaded(
            rawName = "Jazz Demo",
            era = SeriesEra.GEN4_RPF9,
            timeBucket = com.sc.gtradio.media.TimeOfDayBucket.NIGHT
        )
        assertEquals("Host Day", dayJazz?.djHost)
        assertEquals("Host Night", nightJazz?.djHost)

        // Verify the real bundled station_info.tsv loads all 24 gen4_rpf9: rows without dropping blank-DJ stations
        val tsvFile = listOf(
            File("src/main/assets/metadata/station_info.tsv"),
            File("common/src/main/assets/metadata/station_info.tsv")
        ).firstOrNull { it.isFile }
        assertNotNull("Bundled station_info.tsv must exist", tsvFile)
        val lines = tsvFile!!.readLines()
        val gen4RowCount = lines.count { it.startsWith("gen4_rpf9:") }
        assertEquals(24, gen4RowCount)
        StationInfoRepository.loadLinesForTest(lines.asSequence())
        for (line in lines.filter { it.startsWith("gen4_rpf9:") }) {
            val cols = line.split('\t')
            val keyBody = cols[0].removePrefix("gen4_rpf9:").replace('_', ' ')
            val resolved = StationInfoRepository.lookupLoaded(keyBody, era = SeriesEra.GEN4_RPF9)
            assertNotNull("Missing gen4_rpf9 row for '$keyBody'", resolved)
            assertEquals(cols[1].trim(), resolved!!.genre)
        }
    }

    @Test
    fun venueLabelRepositoryLookupAndDualChannelIconAliasBinding() {
        // 1. Venue label resolution by pack name, cid=16 hex hash, and TrackID
        Rpf9VenueLabelRepository.loadLinesForTest(
            sequenceOf(
                "pack_or_station_key\tdisplay_title\tgroup_category",
                "sample_lobby\tSample Hotel Lobby\tvenue",
                "0x1234abcd\tSample Hotel Lobby\tvenue",
                "tid:4173\tSample Bar Jukebox\tvenue"
            )
        )
        assertEquals("Sample Hotel Lobby", Rpf9VenueLabelRepository.resolveByPackName("core.radiostation.sample_lobby")?.displayTitle)
        assertEquals("Sample Hotel Lobby", Rpf9VenueLabelRepository.resolveByStationHash(0x1234ABCD)?.displayTitle)
        assertEquals("Sample Bar Jukebox", Rpf9VenueLabelRepository.resolveByTrackIds(listOf(4173))?.displayTitle)

        // Verify the real bundled rpf9_venue_labels.tsv parses cleanly with all 27 ambient venue labels
        val venueTsv = listOf(
            File("src/main/assets/metadata/rpf9_venue_labels.tsv"),
            File("common/src/main/assets/metadata/rpf9_venue_labels.tsv")
        ).firstOrNull { it.isFile }
        assertNotNull("Bundled rpf9_venue_labels.tsv must exist", venueTsv)
        val venueLines = venueTsv!!.readLines()
        val distinctTitles = venueLines.drop(1).mapNotNull { it.split('\t').getOrNull(1)?.trim()?.takeIf { t -> t.isNotEmpty() } }.toSet()
        assertEquals(27, distinctTitles.size)

        // 2. Dual icon alias binding: a single `<stem>_radio.png` OR `audio_mix_<stem>.png` binds BOTH station & mix
        val tmpDir1 = File.createTempFile("rpf9_icon_alias1_", "").apply { delete(); mkdirs() }
        val tmpDir2 = File.createTempFile("rpf9_icon_alias2_", "").apply { delete(); mkdirs() }
        try {
            val manifest = "radio_signal_club\tSignal Club Radio\naudio_mix_signal_club\tSignal Club\n"
            val dummyPng = ByteArray(128) { 0x42 }

            // Case A: user drops `signal_club_radio.png`
            File(tmpDir1, "manifest.tsv").writeText(manifest)
            val png1 = File(tmpDir1, "signal_club_radio.png").apply { writeBytes(dummyPng) }
            val map1 = Rpf9TtpfIconLoader.loadCachedIconsFromDir(tmpDir1)
            assertEquals(png1, Rpf9TtpfIconLoader.resolveFromLookupMap(map1, "Signal Club Radio"))
            assertEquals(png1, Rpf9TtpfIconLoader.resolveFromLookupMap(map1, "Signal Club"))
            assertEquals(png1, Rpf9TtpfIconLoader.resolveFromLookupMap(map1, "radio_signal_club"))
            assertEquals(png1, Rpf9TtpfIconLoader.resolveFromLookupMap(map1, "audio_mix_signal_club"))

            // Case B: user drops `audio_mix_signal_club.png`
            File(tmpDir2, "manifest.tsv").writeText(manifest)
            val png2 = File(tmpDir2, "audio_mix_signal_club.png").apply { writeBytes(dummyPng) }
            val map2 = Rpf9TtpfIconLoader.loadCachedIconsFromDir(tmpDir2)
            assertEquals(png2, Rpf9TtpfIconLoader.resolveFromLookupMap(map2, "Signal Club Radio"))
            assertEquals(png2, Rpf9TtpfIconLoader.resolveFromLookupMap(map2, "Signal Club"))
            assertEquals(png2, Rpf9TtpfIconLoader.resolveFromLookupMap(map2, "radio_signal_club"))
            assertEquals(png2, Rpf9TtpfIconLoader.resolveFromLookupMap(map2, "audio_mix_signal_club"))
        } finally {
            tmpDir1.deleteRecursively()
            tmpDir2.deleteRecursively()
        }
    }

    @Test
    fun stationInfoBundledGen4RosterHas24StationsAndLegacyIsolation() {
        val tsvFile = listOf(
            File("src/main/assets/metadata/station_info.tsv"),
            File("common/src/main/assets/metadata/station_info.tsv")
        ).firstOrNull { it.isFile }
        assertNotNull("Bundled station_info.tsv must exist", tsvFile)

        val lines = tsvFile!!.readLines(StandardCharsets.UTF_8)
        val gen4Lines = lines.filter { it.startsWith("gen4_rpf9:") }
        assertEquals(24, gen4Lines.size)

        StationInfoRepository.loadLinesForTest(lines.asSequence())

        val blankHostRows = gen4Lines.filter { it.split('\t').getOrNull(2)?.trim().isNullOrEmpty() }
        assertEquals("Expected exactly 1 intentionally unhosted gen4 station", 1, blankHostRows.size)

        val legacyRowsByKey = lines.drop(1)
            .filter { !it.startsWith("gen4_rpf9:") && !it.contains(':') }
            .map { it.split('\t') }
            .filter { it.size >= 3 }
            .associate { it[0].trim() to (it[1].trim() to it[2].trim()) }

        var dualShiftChecked = 0
        var isolatedCrossGenChecked = 0
        for (rawLine in gen4Lines) {
            val cols = rawLine.split('\t')
            val keyBody = cols[0].removePrefix("gen4_rpf9:").trim()
            val expectedGenre = cols[1].trim()
            val expectedHost = cols[2].trim()
            val rawSched = cols.getOrNull(3)?.trim().orEmpty()
            val queryName = keyBody.replace('_', ' ')

            val dayResolved = StationInfoRepository.lookupLoaded(
                rawName = queryName,
                era = SeriesEra.GEN4_RPF9,
                timeBucket = com.sc.gtradio.media.TimeOfDayBucket.AFTERNOON
            )
            assertNotNull("Missing gen4_rpf9 row for '$keyBody'", dayResolved)
            assertEquals(expectedGenre, dayResolved!!.genre)
            assertEquals(expectedHost, dayResolved.djHost)

            if (rawSched.contains("NIGHT=")) {
                val expectedNight = rawSched.split('|').first { it.startsWith("NIGHT=") }.substringAfter("NIGHT=").trim()
                val nightResolved = StationInfoRepository.lookupLoaded(
                    rawName = queryName,
                    era = SeriesEra.GEN4_RPF9,
                    timeBucket = com.sc.gtradio.media.TimeOfDayBucket.NIGHT
                )
                assertEquals(expectedNight, nightResolved?.djHost)
                dualShiftChecked++
            }

            val legacyPair = legacyRowsByKey[keyBody]
            if (legacyPair != null && legacyPair.second.isNotBlank() && legacyPair.second != expectedHost) {
                val legacyResolved = StationInfoRepository.lookupLoaded(queryName, era = null)
                assertEquals(legacyPair.second, legacyResolved?.djHost)
                isolatedCrossGenChecked++
            }
        }
        assertTrue("Expected at least 2 dual-shift gen4 schedules verified", dualShiftChecked >= 2)
        assertTrue("Expected cross-gen prefix isolation verified on shared station keys", isolatedCrossGenChecked >= 2)
    }

    @Test
    fun venueTrackRepositoryResolvesJukeboxStudioStemsAndArcadePatterns() {
        val tracksFile = listOf(
            File("src/main/assets/metadata/rpf9_venue_tracks.tsv"),
            File("common/src/main/assets/metadata/rpf9_venue_tracks.tsv")
        ).firstOrNull { it.isFile }
        assertNotNull("Bundled rpf9_venue_tracks.tsv must exist", tracksFile)

        val rawLines = tracksFile!!.readLines(StandardCharsets.UTF_8)
        val parsedByKey = rawLines.drop(1)
            .map { it.split('\t') }
            .filter { it.size >= 3 }
            .associate { it[0].trim().lowercase(Locale.ROOT) to Rpf9VenueTrackMeta(it[1].trim(), it[2].trim()) }

        Rpf9VenueLabelRepository.loadTrackLinesForTest(rawLines.asSequence())

        // 1. Jukebox TrackIDs 4173..4177 and matching h29 hashes resolve identically to bundled TSV
        val expectedJukeboxIds = listOf(
            4173 to 0x1E5FC2F7,
            4174 to 0x14159700,
            4175 to 0x0D7C2489,
            4176 to 0x1E890DB3,
            4177 to 0x01001F63
        )
        for ((tid, h29) in expectedJukeboxIds) {
            val expected = parsedByKey["tid:$tid"]
            assertNotNull("Expected bundled TSV row for tid:$tid", expected)
            val byTid = Rpf9VenueLabelRepository.resolveTrackByTrackId(tid)
            val byH29 = Rpf9VenueLabelRepository.resolveTrackByHash29(h29)
            assertEquals(expected, byTid)
            assertEquals(expected, byH29)
            assertTrue(byTid!!.title.isNotBlank() && byTid.artist.isNotBlank())
        }

        // 2. All 11 studio bar-locked stems resolve by h29 hash cleanly
        val studioHashes = listOf(
            0x101315EA, 0x0CCE6245, 0x004B3075, 0x0F98BBB5, 0x04AA5E8B,
            0x06B6DA9B, 0x01E35784, 0x0D3D0FC8, 0x19B8E450, 0x171A10F8, 0x05FE3E55
        )
        val studioArtists = HashSet<String>()
        for (h29 in studioHashes) {
            val hexKey = String.format(Locale.ROOT, "h29:0x%08x", h29)
            val expected = parsedByKey[hexKey]
            assertNotNull("Expected bundled TSV row for $hexKey", expected)
            val resolved = Rpf9VenueLabelRepository.resolveTrackByHash29(h29)
            assertEquals(expected, resolved)
            studioArtists.add(resolved!!.artist)
        }
        assertEquals("All 11 studio stems should credit the same studio artist", 1, studioArtists.size)

        // 3. Collection pattern formats 24 numbered clips cleanly
        val arcTemplate = parsedByKey["collection:hidden_radio_arcade_themes"]
        assertNotNull("Expected bundled arcade collection pattern", arcTemplate)
        val arc1 = Rpf9VenueLabelRepository.resolveTrackMeta(
            trackIds = emptyList(),
            containerHash29 = 0x01020304,
            collectionId = "hidden_radio_arcade_themes",
            collectionDisplayName = "Collection A",
            clipNumber1Based = 1
        )
        val arc24 = Rpf9VenueLabelRepository.resolveTrackMeta(
            trackIds = emptyList(),
            containerHash29 = 0x05060708,
            collectionId = "hidden_radio_arcade_themes",
            collectionDisplayName = "Collection A",
            clipNumber1Based = 24
        )
        assertEquals(arcTemplate!!.title.replace("{n}", "1"), arc1?.title)
        assertEquals(arcTemplate.artist, arc1?.artist)
        assertEquals(arcTemplate.title.replace("{n}", "24"), arc24?.title)
        assertEquals(arcTemplate.artist, arc24?.artist)

        // 4. Rpf9CollectionTracklistStation.forAmbientCollection applies TSV metadata and keeps skipAlbumArt = true
        val emptyIndex = Rpf9SeriesIndex(
            archiveId = "test_amb",
            audioRpfUri = null,
            dataRpfUri = null,
            stations = emptyList(),
            sharedAdverts = emptyList(),
            sharedNews = emptyList(),
            podcasts = emptyList(),
            mixes = emptyList(),
            trackTitlesById = emptyMap(),
            trackArtistsById = emptyMap(),
            channelRosterIds = emptyList()
        )
        val jukeboxClips = expectedJukeboxIds.mapIndexed { idx, (tid, h29) ->
            Rpf9ClipEntry(
                soundHash = 0x1000 + idx,
                containerHash29 = h29,
                adatOffset = (idx * 4096).toLong(),
                adatSize = 2048,
                durationMs = 180_000L,
                channels = 2,
                sampleRate = 48_000,
                stemCount = 1,
                asciiHint = "",
                artistHint = "",
                trackMarkers = listOf(Rpf9AdatParser.TrackIdMarker(trackId = tid, frameOffset = 0L, timeMs = 0L)),
                djWindow = DjMarkerWindow()
            )
        }
        val ambStation = Rpf9CollectionTracklistStation.forAmbientCollection(
            stationGroupId = "grp_test",
            virtualMediaId = "rpf9_amb_grp_test|collection_jukebox",
            seriesIndex = emptyIndex,
            collection = Rpf9AmbientCollectionEntry(
                collectionId = "collection_jukebox",
                displayName = "Venue Jukebox",
                clips = jukeboxClips
            )
        )
        val tracks = ambStation.getCleanTracks()
        assertEquals(5, tracks.size)
        val expectedFirst = parsedByKey["tid:4173"]!!
        assertEquals(expectedFirst.title, tracks[0].title)
        assertEquals(expectedFirst.artist, tracks[0].artist)
        assertTrue("Ambient & Venue tracks MUST keep skipAlbumArt=true", tracks.all { it.skipAlbumArt })
    }

    @Test
    fun gaplessQueueControllerPreventsDoubleStartAndAllocatesDistinctOggSerialsAndMonotonicEos() {
        val controller = Rpf9GaplessQueueController()
        controller.reset(activeId = 10L, lookaheadId = 11L)
        assertEquals(10L, controller.currentActiveStepId())
        assertEquals(2, controller.queuedCount())

        // Initial playlist-changed callback for already-active step must NOT re-trigger activation
        assertFalse(controller.tryActivateTransition(10L))
        // Unrelated/stale step IDs must NOT activate
        assertFalse(controller.tryActivateTransition(999L))

        // Auto transition to queued lookahead step activates exactly once
        assertTrue(controller.tryActivateTransition(11L))
        assertEquals(11L, controller.currentActiveStepId())
        // Re-firing for the same stepId is blocked
        assertFalse(controller.tryActivateTransition(11L))

        // Trimming consumed item and queueing next lookahead step advances cleanly
        controller.removeQueued(10L)
        controller.enqueueLookahead(12L)
        assertEquals(2, controller.queuedCount())
        assertTrue(controller.tryActivateTransition(12L))
        assertEquals(12L, controller.currentActiveStepId())

        // Distinct non-colliding OggS bitstream serials per stream open
        val serials = HashSet<Int>()
        repeat(64) {
            serials.add(Rpf9StreamingDataSource.allocateUniqueOggSerial())
        }
        assertEquals("Expected 64 distinct OggS serial numbers", 64, serials.size)

        // Monotonic EOS granule clamping (never exceeds totalFrames + preSkip and never regresses)
        assertEquals(
            48_312L,
            Rpf9StreamingDataSource.computeMonotonicEosGranule(
                granule = 49_920L,
                totalFrames = 48_000L,
                lastWrittenGranule = 24_000L,
                startFrameOffset = 0L
            )
        )
        assertEquals(
            48_500L,
            Rpf9StreamingDataSource.computeMonotonicEosGranule(
                granule = 49_920L,
                totalFrames = 48_000L,
                lastWrittenGranule = 48_500L,
                startFrameOffset = 0L
            )
        )
        assertEquals(
            24_312L,
            Rpf9StreamingDataSource.computeMonotonicEosGranule(
                granule = 26_880L,
                totalFrames = 48_000L,
                lastWrittenGranule = 12_000L,
                startFrameOffset = 24_000L
            )
        )
    }

    @Test
    fun broadcastAtmosphereClockResolvesGen4ShortRegionHeaderFromNeutralAsset() {
        val regionFile = listOf(
            File("src/main/assets/metadata/era_regions.tsv"),
            File("common/src/main/assets/metadata/era_regions.tsv")
        ).firstOrNull { it.isFile }
        assertNotNull("Expected bundled era_regions.tsv", regionFile)

        val expectedByEra = HashMap<String, String>()
        regionFile!!.readLines(Charsets.UTF_8).forEach { raw ->
            val line = raw.trim()
            if (line.isNotEmpty() && !line.startsWith("#") && !line.startsWith("era_key\t")) {
                val cols = line.split('\t')
                if (cols.size >= 2) expectedByEra[cols[0].trim()] = cols[1].trim()
            }
        }
        val expectedGen4Region = expectedByEra["gen4_rpf9"]
        assertNotNull("Expected gen4_rpf9 row in era_regions.tsv", expectedGen4Region)
        assertTrue(expectedGen4Region!!.isNotBlank() && expectedGen4Region.length <= 12)

        regionFile.bufferedReader(Charsets.UTF_8).use { reader ->
            com.sc.gtradio.media.BroadcastAtmosphereClock.loadEraRegionsForTest(reader)
        }
        try {
            // Portrait simulated mode -> short region name without "WEATHER IN " prefix
            assertEquals(
                expectedGen4Region,
                com.sc.gtradio.media.BroadcastAtmosphereClock.formatWeatherHeader(
                    context = null,
                    era = SeriesEra.GEN4_RPF9,
                    isLandscape = false,
                    isSimulated = true
                )
            )
            // Landscape simulated mode -> "WEATHER IN <region>"
            assertEquals(
                "WEATHER IN $expectedGen4Region",
                com.sc.gtradio.media.BroadcastAtmosphereClock.formatWeatherHeader(
                    context = null,
                    era = SeriesEra.GEN4_RPF9,
                    isLandscape = true,
                    isSimulated = true
                )
            )
            // Device-local mode keeps LOCAL / LOCAL WEATHER cleanly
            assertEquals(
                "LOCAL",
                com.sc.gtradio.media.BroadcastAtmosphereClock.formatWeatherHeader(
                    context = null,
                    era = SeriesEra.GEN4_RPF9,
                    isLandscape = false,
                    isSimulated = false
                )
            )
            assertEquals(
                "LOCAL WEATHER",
                com.sc.gtradio.media.BroadcastAtmosphereClock.formatWeatherHeader(
                    context = null,
                    era = SeriesEra.GEN4_RPF9,
                    isLandscape = true,
                    isSimulated = false
                )
            )
        } finally {
            com.sc.gtradio.media.BroadcastAtmosphereClock.clearEraRegionsForTest()
        }
    }
}
