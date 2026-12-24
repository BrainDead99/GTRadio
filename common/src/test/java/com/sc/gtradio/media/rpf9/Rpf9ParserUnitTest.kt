package com.sc.gtradio.media.rpf9

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.core.DjMarkerWindow
import com.sc.gtradio.media.core.StationInfoRepository
import com.sc.gtradio.media.core.TracklistContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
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
}
