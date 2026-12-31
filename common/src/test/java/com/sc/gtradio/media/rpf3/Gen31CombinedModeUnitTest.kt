package com.sc.gtradio.media.rpf3

import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.core.StationInfoRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for Gen3.1 (RPF3) Separated, Unified Combined (22-station),
 * and Smart-Split Combined (27-station) modes.
 */
class Gen31CombinedModeUnitTest {

    // Neutral clean-room test fixture mirroring the exact 19 Base + 13 Episodic Gen3.1 topology
    private val baseStations: Map<String, String> = linkedMapOf(
        // 9 Base-only stations
        "radio_afro_beat.rpf" to "Station Afro",
        "radio_babylon.rpf" to "Station Roots",
        "radio_bobby_konders.rpf" to "Station Reggae",
        "radio_classical_ambient.rpf" to "Station Ambient",
        "radio_fusion_fm.rpf" to "Station Fusion",
        "radio_jazz_nation.rpf" to "Station Jazz",
        "radio_ny_classics.rpf" to "Station Classics",
        "radio_plr.rpf" to "Station Public Talk",
        "radio_the_vibe.rpf" to "Station Soul",
        // 5 Same-Host shared stations
        "radio_liberty_rock.rpf" to "Station Rock",
        "radio_k109_the_studio.rpf" to "Station Disco",
        "radio_dance_rock.rpf" to "Station Indie",
        "radio_wktt.rpf" to "Station Talk Alpha",
        "radio_lazlow.rpf" to "Station Talk Beta",
        // 5 Dual-Personality shared stations
        "radio_vladivostok.rpf" to "Station East",
        "radio_hardcore.rpf" to "Station Punk",
        "radio_dance_mix.rpf" to "Station Electro",
        "radio_beat_95.rpf" to "Station HipHop",
        "radio_san_juan_sounds.rpf" to "Station Latin"
    )

    private val episodicStations: Map<String, String> = linkedMapOf(
        // 5 Same-Host shared stations
        "radio_liberty_rock.rpf" to "Station Rock",
        "radio_k109_the_studio.rpf" to "Station Disco",
        "radio_dance_rock.rpf" to "Station Indie",
        "radio_wktt.rpf" to "Station Talk Alpha",
        "radio_lazlow.rpf" to "Station Talk Beta",
        // 5 Dual-Personality shared stations (including virtual episodic keys)
        "eflc_vladivostok" to "Station East",
        "eflc_lchc" to "Station Punk",
        "eflc_electro_choc" to "Station Electro",
        "eflc_beat" to "Station HipHop",
        "eflc_san_juan" to "Station Latin",
        // 3 Episodic-only exclusive stations
        "radio_vcfm.rpf" to "Station Retro Pop",
        "radio_ramjamfm.rpf" to "Station Dancehall",
        "radio_meditation.rpf" to "Station Meditation"
    )

    @Test
    fun prefParsing_defaultsToSeparatedAndParsesAllModes() {
        assertEquals(Rpf3LibraryCombineMode.SEPARATED, Rpf3LibraryCombineMode.fromPref(null))
        assertEquals(Rpf3LibraryCombineMode.SEPARATED, Rpf3LibraryCombineMode.fromPref(""))
        assertEquals(Rpf3LibraryCombineMode.SEPARATED, Rpf3LibraryCombineMode.fromPref("unknown_value"))
        assertEquals(Rpf3LibraryCombineMode.SEPARATED, Rpf3LibraryCombineMode.fromPref("separated"))
        assertEquals(Rpf3LibraryCombineMode.COMBINED_UNIFIED, Rpf3LibraryCombineMode.fromPref("combined_unified"))
        assertEquals(Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT, Rpf3LibraryCombineMode.fromPref("combined_smart_split"))
        assertEquals("rpf3_library_combine_mode", Rpf3LibraryCombineMode.PREF_KEY)
    }

    @Test
    fun resolveEffectiveMode_degradesToSeparatedWheneverEitherFolderIsMissing() {
        assertEquals(
            Rpf3LibraryCombineMode.SEPARATED,
            Rpf3CombineMode.resolveEffectiveMode(Rpf3LibraryCombineMode.COMBINED_UNIFIED, hasBaseGroup = true, hasEpisodicGroup = false)
        )
        assertEquals(
            Rpf3LibraryCombineMode.SEPARATED,
            Rpf3CombineMode.resolveEffectiveMode(Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT, hasBaseGroup = false, hasEpisodicGroup = true)
        )
        assertEquals(
            Rpf3LibraryCombineMode.SEPARATED,
            Rpf3CombineMode.resolveEffectiveMode(Rpf3LibraryCombineMode.COMBINED_UNIFIED, hasBaseGroup = false, hasEpisodicGroup = false)
        )
        assertEquals(
            Rpf3LibraryCombineMode.COMBINED_UNIFIED,
            Rpf3CombineMode.resolveEffectiveMode(Rpf3LibraryCombineMode.COMBINED_UNIFIED, hasBaseGroup = true, hasEpisodicGroup = true)
        )
        assertEquals(
            Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT,
            Rpf3CombineMode.resolveEffectiveMode(Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT, hasBaseGroup = true, hasEpisodicGroup = true)
        )
    }

    @Test
    fun stationClassification_matchesExactTaxonomy() {
        val sameHost = listOf(
            "radio_liberty_rock.rpf",
            "RADIO_K109_THE_STUDIO.RPF",
            "radio_dance_rock",
            "radio_wktt.rpf",
            "radio_lazlow"
        )
        assertEquals(5, Rpf3CombineMode.SAME_HOST_SHARED_KEYS.size)
        for (k in sameHost) {
            assertEquals(Rpf3StationCombineRole.SAME_HOST_SHARED, Rpf3CombineMode.classifyStationKey(k))
            assertTrue(Rpf3CombineMode.isSameHostShared(k))
        }

        val dualPersonality = listOf(
            "radio_vladivostok.rpf", "eflc_vladivostok",
            "radio_hardcore.rpf", "eflc_lchc",
            "radio_dance_mix", "eflc_electro_choc",
            "radio_beat_95.rpf", "eflc_beat",
            "radio_san_juan_sounds", "eflc_san_juan"
        )
        assertEquals(5, Rpf3CombineMode.DUAL_PERSONALITY_SHARED_KEYS.size)
        for (k in dualPersonality) {
            assertEquals(Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED, Rpf3CombineMode.classifyStationKey(k))
            assertTrue(Rpf3CombineMode.isDualPersonalityShared(k))
        }

        val episodicOnly = listOf(
            "radio_vcfm.rpf", "radio_vice.rpf",
            "radio_ramjamfm.rpf", "radio_ramjam.rpf",
            "radio_meditation.rpf", "radio_self.rpf"
        )
        assertEquals(3, Rpf3CombineMode.EPISODIC_ONLY_KEYS.size)
        for (k in episodicOnly) {
            assertEquals(Rpf3StationCombineRole.EPISODIC_ONLY, Rpf3CombineMode.classifyStationKey(k))
            assertTrue(Rpf3CombineMode.isEpisodicOnly(k))
        }

        assertEquals(Rpf3StationCombineRole.BASE_ONLY, Rpf3CombineMode.classifyStationKey("radio_fusion_fm.rpf"))
        assertEquals(Rpf3StationCombineRole.BASE_ONLY, Rpf3CombineMode.classifyStationKey("radio_plr.rpf"))
    }

    @Test
    fun virtualDialCounts_verifySeparated19Plus13_Unified22_SmartSplit27() {
        // Separated physical totals: 19 Base + 13 Episodic
        assertEquals(19, baseStations.size)
        assertEquals(13, episodicStations.size)

        // Unified Combined: 22 stations (19 Base + 3 Episodic exclusives), 5 dual-personality merged, 5 same-host merged
        val unified = Rpf3CombineMode.planCombinedStationDial(
            baseStationsByKey = baseStations,
            episodicStationsByKey = episodicStations,
            mode = Rpf3LibraryCombineMode.COMBINED_UNIFIED
        )
        assertEquals(22, unified.size)
        assertEquals(5, unified.count { it.isDualPersonalityMerged })
        assertEquals(0, unified.count { it.isEpisodicSplitChannel })
        assertEquals(5, unified.count { it.role == Rpf3StationCombineRole.SAME_HOST_SHARED && it.hasBaseSource && it.hasEpisodicSource })
        assertEquals(3, unified.count { it.role == Rpf3StationCombineRole.EPISODIC_ONLY && !it.hasBaseSource && it.hasEpisodicSource })

        // Smart-Split Combined: 27 stations (5 same-host merged, 5 dual-personality split into Base + (Episodic))
        val smartSplit = Rpf3CombineMode.planCombinedStationDial(
            baseStationsByKey = baseStations,
            episodicStationsByKey = episodicStations,
            mode = Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT
        )
        assertEquals(27, smartSplit.size)
        assertEquals(0, smartSplit.count { it.isDualPersonalityMerged })
        val splitChannels = smartSplit.filter { it.isEpisodicSplitChannel }
        assertEquals(5, splitChannels.size)
        assertTrue(splitChannels.all { it.displayName.endsWith(" (Episodic)") })
        assertTrue(splitChannels.all { !it.hasBaseSource && it.hasEpisodicSource && it.primaryOrigin == Rpf3ContentOrigin.EPISODIC })
        assertEquals(
            Rpf3CombineMode.DUAL_PERSONALITY_SHARED_KEYS,
            splitChannels.map { it.canonicalKey }.toSet()
        )
        // Confirm all 5 same-host shared stations remain merged (NOT split)
        val sameHostInSplit = smartSplit.filter { it.role == Rpf3StationCombineRole.SAME_HOST_SHARED }
        assertEquals(5, sameHostInSplit.size)
        assertTrue(sameHostInSplit.all { it.hasBaseSource && it.hasEpisodicSource && !it.isEpisodicSplitChannel })

        // Distinct combined group IDs per mode prevent TracklistCatalogCache collisions
        val unifiedId = Rpf3CombineMode.buildCombinedGroupId(Rpf3LibraryCombineMode.COMBINED_UNIFIED, "base1", "ep1")
        val splitId = Rpf3CombineMode.buildCombinedGroupId(Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT, "base1", "ep1")
        assertFalse(unifiedId == splitId)
        assertEquals("Gen3.1 (Complete)", Rpf3CombineMode.buildCombinedDisplayName("Gen3.1"))
    }

    @Test
    fun strictOriginVoiceBankIsolationAndLiveHostGenreSwitching_neverCrossBaseAndEpisodic() {
        data class TaggedClip(val name: String, val origin: Rpf3ContentOrigin)

        val voicePool = listOf(
            TaggedClip("BASE_INTRO_1", Rpf3ContentOrigin.BASE),
            TaggedClip("BASE_GENERAL_1", Rpf3ContentOrigin.BASE),
            TaggedClip("EP_INTRO_1", Rpf3ContentOrigin.EPISODIC),
            TaggedClip("EP_GENERAL_1", Rpf3ContentOrigin.EPISODIC)
        )

        // Strict isolation ON (Dual-Personality merged station): BASE song sees ONLY BASE voices
        val baseOnly = Rpf3CombineMode.filterVoiceCandidatesByOrigin(
            candidates = voicePool,
            activeOrigin = Rpf3ContentOrigin.BASE,
            strictOriginIsolation = true,
            originOf = { it.origin }
        )
        assertEquals(listOf("BASE_INTRO_1", "BASE_GENERAL_1"), baseOnly.map { it.name })

        // Strict isolation ON: EPISODIC song sees ONLY EPISODIC voices
        val epOnly = Rpf3CombineMode.filterVoiceCandidatesByOrigin(
            candidates = voicePool,
            activeOrigin = Rpf3ContentOrigin.EPISODIC,
            strictOriginIsolation = true,
            originOf = { it.origin }
        )
        assertEquals(listOf("EP_INTRO_1", "EP_GENERAL_1"), epOnly.map { it.name })

        // When no voice exists for EPISODIC, strict isolation returns empty (gracefully skipping dry intro, NEVER falling back to BASE)
        val baseOnlyPool = listOf(TaggedClip("BASE_ONLY_DJ", Rpf3ContentOrigin.BASE))
        val epMissing = Rpf3CombineMode.filterVoiceCandidatesByOrigin(
            candidates = baseOnlyPool,
            activeOrigin = Rpf3ContentOrigin.EPISODIC,
            strictOriginIsolation = true,
            originOf = { it.origin }
        )
        assertTrue(epMissing.isEmpty())

        // Strict isolation OFF (Same-Host merged station): full combined voice pool is eligible
        val combinedPool = Rpf3CombineMode.filterVoiceCandidatesByOrigin(
            candidates = voicePool,
            activeOrigin = Rpf3ContentOrigin.BASE,
            strictOriginIsolation = false,
            originOf = { it.origin }
        )
        assertEquals(4, combinedPool.size)

        // Live Host & Genre switching via StationInfoRepository using gen3_rpf3 vs gen3_eflc
        StationInfoRepository.loadLinesForTest(
            sequenceOf(
                "station_key\tgenre\tdj_host\talt_schedule",
                "gen3_rpf3:Station East\tEastern Pop\tHost Alpha\t",
                "gen3_eflc:Station East\tElectronic Dance\tHost Beta\t"
            )
        )
        val baseInfo = StationInfoRepository.lookupLoaded(
            rawName = "Station East",
            era = SeriesEra.GEN3_RPF3,
            subEraHint = Rpf3CombineMode.subEraForOrigin(Rpf3ContentOrigin.BASE)
        )
        val epInfo = StationInfoRepository.lookupLoaded(
            rawName = "Station East",
            era = SeriesEra.GEN3_RPF3,
            subEraHint = Rpf3CombineMode.subEraForOrigin(Rpf3ContentOrigin.EPISODIC)
        )
        assertEquals("Host Alpha", baseInfo?.djHost)
        assertEquals("Eastern Pop", baseInfo?.genre)
        assertEquals("Host Beta", epInfo?.djHost)
        assertEquals("Electronic Dance", epInfo?.genre)
    }

    @Test
    fun combinedRadioConfIconFallbackOrder_andWriteBackOwnership() {
        // Series logo: Base -> fallback Episodic
        assertEquals("content://base/logo.png", Rpf3CombineMode.resolveCombinedSeriesLogoUri("content://base/logo.png", "content://ep/logo.png"))
        assertEquals("content://ep/logo.png", Rpf3CombineMode.resolveCombinedSeriesLogoUri(null, "content://ep/logo.png"))
        assertNull(Rpf3CombineMode.resolveCombinedSeriesLogoUri("", " "))

        // Base-only station -> Base radioconf.ini only
        assertEquals(
            "content://base/fusion.png",
            Rpf3CombineMode.resolveCombinedStationIconUri(Rpf3StationCombineRole.BASE_ONLY, false, "content://base/fusion.png", "content://ep/fusion.png")
        )
        assertNull(
            Rpf3CombineMode.resolveCombinedStationIconUri(Rpf3StationCombineRole.BASE_ONLY, false, null, "content://ep/fusion.png")
        )

        // Episodic-only station -> Episodic -> fallback Base
        assertEquals(
            "content://ep/exclusive.png",
            Rpf3CombineMode.resolveCombinedStationIconUri(Rpf3StationCombineRole.EPISODIC_ONLY, false, "content://base/x.png", "content://ep/exclusive.png")
        )
        assertEquals(
            "content://base/x.png",
            Rpf3CombineMode.resolveCombinedStationIconUri(Rpf3StationCombineRole.EPISODIC_ONLY, false, "content://base/x.png", null)
        )

        // Smart-Split (Episodic) channel -> Episodic -> fallback Base
        assertEquals(
            "content://ep/split.png",
            Rpf3CombineMode.resolveCombinedStationIconUri(Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED, true, "content://base/orig.png", "content://ep/split.png")
        )
        assertEquals(
            "content://base/orig.png",
            Rpf3CombineMode.resolveCombinedStationIconUri(Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED, true, "content://base/orig.png", null)
        )

        // Merged shared station -> Base -> fallback Episodic
        assertEquals(
            "content://base/shared.png",
            Rpf3CombineMode.resolveCombinedStationIconUri(Rpf3StationCombineRole.SAME_HOST_SHARED, false, "content://base/shared.png", "content://ep/shared.png")
        )
        assertEquals(
            "content://ep/shared.png",
            Rpf3CombineMode.resolveCombinedStationIconUri(Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED, false, null, "content://ep/shared.png")
        )

        // Write-back ownership routing
        assertEquals(Rpf3ContentOrigin.BASE, Rpf3CombineMode.resolveOwningOriginForEdit(Rpf3StationCombineRole.BASE_ONLY, false))
        assertEquals(Rpf3ContentOrigin.BASE, Rpf3CombineMode.resolveOwningOriginForEdit(Rpf3StationCombineRole.SAME_HOST_SHARED, false))
        assertEquals(Rpf3ContentOrigin.BASE, Rpf3CombineMode.resolveOwningOriginForEdit(Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED, false))
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEdit(Rpf3StationCombineRole.DUAL_PERSONALITY_SHARED, true))
        assertEquals(Rpf3ContentOrigin.EPISODIC, Rpf3CombineMode.resolveOwningOriginForEdit(Rpf3StationCombineRole.EPISODIC_ONLY, false))
    }
}
