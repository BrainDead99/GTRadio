package com.sc.gtradio.media.core

import com.sc.gtradio.media.rpf3.Rpf3CombineMode
import com.sc.gtradio.media.rpf3.Rpf3ContentOrigin
import com.sc.gtradio.media.rpf3.Rpf3LibraryCombineMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for Batch R3.7A:
 * - Combined Gen3.1 `::`-free virtual group & station IDs + Tracklist/Talk/Podcast round-trip parsing
 * - Combined Gen3.1 physical-folder `radioconf.ini` ownership routing
 * - 3-tier [RadioIconAutoMatcher] (Tier 1 exact key, Tier 2 FM decimals & frequency-stripped display name,
 *   Tier 3 fan-pack prefix/suffix cleanup, blank-only preservation, non-image rejection, mixed-folder guard)
 * - Duplicate-file SHA-256 detection helper preventing `_1.png` self-duplication + batch INI updates
 * - Tracklist Mini-Player subtitle formatting (Music artist, Talk/Podcast host, Live Radio unchanged)
 */
class PhaseR37ABatchUnitTest {

    @Test
    fun combinedVirtualIdsContainZeroDoubleColonCollisionsAndRoundTripTracklistAndTalk() {
        val unifiedGroupId = Rpf3CombineMode.buildCombinedGroupId(
            mode = Rpf3LibraryCombineMode.COMBINED_UNIFIED,
            baseGroupId = "content://tree/base_doc",
            episodicGroupId = "content://tree/ep_doc"
        )
        val splitGroupId = Rpf3CombineMode.buildCombinedGroupId(
            mode = Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT,
            baseGroupId = "content://tree/base_doc",
            episodicGroupId = "content://tree/ep_doc"
        )

        assertFalse("Unified combined groupId must not contain '::'", unifiedGroupId.contains("::"))
        assertFalse("Split combined groupId must not contain '::'", splitGroupId.contains("::"))
        assertTrue(Rpf3CombineMode.isCombinedGroupId(unifiedGroupId))
        assertTrue(Rpf3CombineMode.isCombinedGroupId(splitGroupId))

        // Virtual station IDs (both merged and split episodic channels) contain zero "::"
        val mergedStationId = Rpf3CombineMode.buildCombinedStationMediaId(
            combinedGroupId = splitGroupId,
            canonicalKey = "radio_wktt",
            isEpisodicSplitChannel = false
        )
        val splitEpStationId = Rpf3CombineMode.buildCombinedStationMediaId(
            combinedGroupId = splitGroupId,
            canonicalKey = "radio_beat_95",
            isEpisodicSplitChannel = true
        )
        assertFalse(mergedStationId.contains("::"))
        assertFalse(splitEpStationId.contains("::"))

        // Tracklist song ID round-trips cleanly with combined station IDs
        val songMediaId = TracklistContract.buildSongMediaId(splitEpStationId, "TRACK_01_ALPHA")
        val parsedSong = TracklistContract.parseSongMediaId(songMediaId)
        assertNotNull(parsedSong)
        assertEquals(splitEpStationId, parsedSong!!.first)
        assertEquals("TRACK_01_ALPHA", parsedSong.second)

        // Talk Radio show browse ID & episode media ID round-trip cleanly (Base + Episodic shows)
        val talkShowId = TracklistContract.buildTalkShowBrowseId(mergedStationId, "eflc_martin_serious")
        val parsedTalkShow = TracklistContract.parseTalkShowBrowseId(talkShowId)
        assertNotNull(parsedTalkShow)
        assertEquals(mergedStationId, parsedTalkShow!!.first)
        assertEquals("eflc_martin_serious", parsedTalkShow.second)

        val talkEpId = TracklistContract.buildTalkEpisodeMediaId(mergedStationId, "eflc_integrity", "EP2_TALK_01")
        val parsedTalkEp = TracklistContract.parseTalkEpisodeMediaId(talkEpId)
        assertNotNull(parsedTalkEp)
        assertEquals(mergedStationId, parsedTalkEp!!.first)
        assertEquals("eflc_integrity", parsedTalkEp.second)
        assertEquals("EP2_TALK_01", parsedTalkEp.third)

        // Podcast show & episode IDs round-trip cleanly
        val podShowId = TracklistContract.buildPodcastShowBrowseId("group_gen4_01", "audio_podcast_alpha")
        assertEquals("group_gen4_01" to "audio_podcast_alpha", TracklistContract.parsePodcastShowBrowseId(podShowId))
        val podEpId = TracklistContract.buildPodcastEpisodeMediaId("group_gen4_01", "audio_podcast_alpha", "clip_03")
        assertEquals(Triple("group_gen4_01", "audio_podcast_alpha", "clip_03"), TracklistContract.parsePodcastEpisodeMediaId(podEpId))
    }

    @Test
    fun combinedEntryKeyOwnership_routesEpisodicKeysStrictlyToEpisodicFolder() {
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEntryKey("eflc_integrity"))
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEntryKey("eflc_martin_serious"))
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEntryKey("eflc_conspire"))
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEntryKey("radio_ramjamfm"))
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEntryKey("radio_vcfm"))
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEntryKey("radio_meditation"))
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEntryKey("radio_hardcore", isEpisodicSplitChannel = true))

        assertEquals(Rpf3ContentOrigin.BASE, Rpf3CombineMode.resolveOwningOriginForEntryKey("rpf3_integrity_base"))
        assertEquals(Rpf3ContentOrigin.BASE, Rpf3CombineMode.resolveOwningOriginForEntryKey("rpf3_just_or_unjust"))
        assertEquals(Rpf3ContentOrigin.BASE, Rpf3CombineMode.resolveOwningOriginForEntryKey("radio_fusion_fm"))
        assertEquals(Rpf3ContentOrigin.BASE, Rpf3CombineMode.resolveOwningOriginForEntryKey("radio_wktt"))
    }

    @Test
    fun radioIconAutoMatcher_handlesAllThreeTiersFmDecimalsBlankOnlyAndNonImageFiltering() {
        val targets = listOf(
            IconMatchTarget("station_01_rock", "Classic Rock 97.8", hasExistingIcon = false),
            IconMatchTarget("station_02_classics", "Golden Classics 104.1", hasExistingIcon = false),
            IconMatchTarget("station_03_beat", "The Beat 102.7", hasExistingIcon = false),
            IconMatchTarget("station_04_jazz", "Smooth Jazz FM", hasExistingIcon = false),
            IconMatchTarget("station_05_already", "Already Assigned FM", hasExistingIcon = true),
            IconMatchTarget("station_06_unmatched", "Missing Station", hasExistingIcon = false)
        )

        val candidates = listOf(
            // Non-image files MUST be ignored
            IconCandidateFile("station_06_unmatched.webp", "content://dir/bad1"),
            IconCandidateFile("station_06_unmatched.svg", "content://dir/bad2"),
            IconCandidateFile("radioconf.ini", "content://dir/ini"),
            // Tier 1: exact internal radioconf.ini key (case-insensitive)
            IconCandidateFile("STATION_01_ROCK.PNG", "content://dir/t1"),
            // Tier 2A: normalized display name preserving FM decimal 104.1
            IconCandidateFile("Golden Classics 104.1.jpg", "content://dir/t2a"),
            // Tier 2B: frequency-stripped display name alias (102.7 omitted in filename)
            IconCandidateFile("The Beat.png", "content://dir/t2b"),
            // Tier 3: common fan-pack prefix/suffix cleanup (`logo_` + `_col` / `_hd`)
            IconCandidateFile("logo_smooth_jazz_col.bmp", "content://dir/t3"),
            // Candidate for already-assigned target (must be skipped when replaceExisting = false)
            IconCandidateFile("station_05_already.png", "content://dir/existing")
        )

        // Default mode: strictly blank keys only
        val blankOnly = RadioIconAutoMatcher.match(targets, candidates, replaceExisting = false)
        assertEquals(5, blankOnly.eligibleTargetCount)
        assertEquals(1, blankOnly.skippedExistingCount)
        assertEquals(4, blankOnly.matches.size)
        assertEquals(1, blankOnly.unmatchedTargets.size)
        assertEquals("station_06_unmatched", blankOnly.unmatchedTargets.first().entryKey)

        val byKey = blankOnly.matches.associateBy { it.target.entryKey }
        assertEquals(IconMatchTier.EXACT_KEY, byKey["station_01_rock"]?.tier)
        assertEquals("STATION_01_ROCK.PNG", byKey["station_01_rock"]?.file?.fileName)

        assertEquals(IconMatchTier.NORMALIZED_NAME, byKey["station_02_classics"]?.tier)
        assertEquals("Golden Classics 104.1.jpg", byKey["station_02_classics"]?.file?.fileName)

        assertEquals(IconMatchTier.NORMALIZED_NAME, byKey["station_03_beat"]?.tier)
        assertEquals("The Beat.png", byKey["station_03_beat"]?.file?.fileName)

        assertEquals(IconMatchTier.CLEANED_PACK_NAME, byKey["station_04_jazz"]?.tier)
        assertEquals("logo_smooth_jazz_col.bmp", byKey["station_04_jazz"]?.file?.fileName)

        assertNull("Already assigned key must be preserved when replaceExisting=false", byKey["station_05_already"])

        // When replaceExisting = true, already-assigned key IS matched
        val withReplace = RadioIconAutoMatcher.match(targets, candidates, replaceExisting = true)
        assertEquals(6, withReplace.eligibleTargetCount)
        assertEquals(0, withReplace.skippedExistingCount)
        assertEquals(5, withReplace.matches.size)
        assertNotNull(withReplace.matches.find { it.target.entryKey == "station_05_already" })
    }

    @Test
    fun radioIconAutoMatcher_mixedFolderSanityGuardFlagsSharedFoldersAndOversizedDirectories() {
        assertTrue(RadioIconAutoMatcher.isSuspiciousMixedFolder("Downloads", validImageCount = 5, entryCount = 15))
        assertTrue(RadioIconAutoMatcher.isSuspiciousMixedFolder("Download", validImageCount = 3, entryCount = 15))
        assertTrue(RadioIconAutoMatcher.isSuspiciousMixedFolder("Pictures", validImageCount = 4, entryCount = 15))
        assertTrue(RadioIconAutoMatcher.isSuspiciousMixedFolder("DCIM", validImageCount = 2, entryCount = 15))
        // Exceeds max(25, entryCount * 2)
        assertTrue(RadioIconAutoMatcher.isSuspiciousMixedFolder("MyPack", validImageCount = 45, entryCount = 18))
        // Clean dedicated series folder passes without warning
        assertFalse(RadioIconAutoMatcher.isSuspiciousMixedFolder("SeriesIcons", validImageCount = 18, entryCount = 18))
        assertFalse(RadioIconAutoMatcher.isSuspiciousMixedFolder("icons", validImageCount = 25, entryCount = 15))
    }

    @Test
    fun duplicateFileDetection_reusesIdenticalFileInIconsWithoutCreatingSuffixOneCopy() {
        val pngBytesA = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4, 5, 6, 7, 8)
        val pngBytesB = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 9, 9, 9, 9, 9, 9, 9, 9)
        val shaA = RadioConfIni.sha256Hex(pngBytesA)
        val shaB = RadioConfIni.sha256Hex(pngBytesB)

        val existing = listOf(
            RadioConfIni.ExistingIconCandidate(
                fileName = "Station_Alpha.PNG",
                sizeBytes = pngBytesA.size.toLong(),
                sha256Provider = { shaA }
            )
        )

        // Exact same name (case-insensitive) + identical size & SHA-256 -> reuse directly (zero _1 copy)
        val reused = RadioConfIni.findMatchingExistingIconFileName(
            desiredName = "station_alpha.png",
            incomingSizeBytes = pngBytesA.size.toLong(),
            incomingSha256 = shaA,
            existingFiles = existing
        )
        assertEquals("Station_Alpha.PNG", reused)

        // Same name but different bytes -> must NOT reuse (falls back to _1 deduplication)
        val differentContent = RadioConfIni.findMatchingExistingIconFileName(
            desiredName = "station_alpha.png",
            incomingSizeBytes = pngBytesB.size.toLong(),
            incomingSha256 = shaB,
            existingFiles = existing
        )
        assertNull(differentContent)

        // Batch INI update writes multiple keys in one line-preserving pass
        val initial = RadioConfIni.generateTemplate(
            seriesId = "gen2",
            entries = listOf(
                RadioConfKeySpec("ch", "Station Alpha"),
                RadioConfKeySpec("co", "Station Beta")
            )
        )
        val updated = RadioConfIni.updateIconMappingsBatch(
            existingText = initial,
            expectedSeriesId = "gen2",
            updates = listOf(
                Triple("ch", "alpha.png", "Station Alpha"),
                Triple("co", "beta.jpg", "Station Beta")
            )
        )
        assertTrue(updated.contains("ch = alpha.png    ; Station Alpha"))
        assertTrue(updated.contains("co = beta.jpg    ; Station Beta"))
    }

    @Test
    fun miniPlayerSubtitle_formatsArtistOrHostInTracklistAndKeepsLiveRadioOnAir() {
        // Live Radio unchanged
        assertEquals(
            "Flash FM • On Air",
            RevampedHubLogic.formatMiniPlayerSubtitle(
                isTracklist = false,
                isTalkOrPodcast = false,
                artist = "Synth Artist",
                host = "DJ Host",
                showTitle = null,
                stationName = "Flash FM"
            )
        )

        // Tracklist Music: <Artist> • Tracklist (fallback to station name if artist blank)
        assertEquals(
            "Synth Artist • Tracklist",
            RevampedHubLogic.formatMiniPlayerSubtitle(
                isTracklist = true,
                isTalkOrPodcast = false,
                artist = "Synth Artist",
                host = "",
                showTitle = null,
                stationName = "Flash FM"
            )
        )
        assertEquals(
            "Flash FM • Tracklist",
            RevampedHubLogic.formatMiniPlayerSubtitle(
                isTracklist = true,
                isTalkOrPodcast = false,
                artist = "  ",
                host = "",
                showTitle = null,
                stationName = "Flash FM"
            )
        )

        // Tracklist Talk Radio / Podcast: <Host> • Tracklist (fallback to show/station if host blank)
        assertEquals(
            "Dr. Host • Tracklist",
            RevampedHubLogic.formatMiniPlayerSubtitle(
                isTracklist = true,
                isTalkOrPodcast = true,
                artist = "Talk Net",
                host = "Dr. Host",
                showTitle = "Evening Call-In",
                stationName = "Talk Net"
            )
        )
        assertEquals(
            "Evening Call-In • Tracklist",
            RevampedHubLogic.formatMiniPlayerSubtitle(
                isTracklist = true,
                isTalkOrPodcast = true,
                artist = "Talk Net",
                host = "",
                showTitle = "Evening Call-In",
                stationName = "Talk Net"
            )
        )
    }
}
