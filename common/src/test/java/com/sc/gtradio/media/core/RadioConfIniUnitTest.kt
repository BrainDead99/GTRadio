package com.sc.gtradio.media.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [RadioConfIni]:
 * - INI template generation, header recommendations, blank values, and `; Display Name` comments.
 * - Strict `series_id` validation (matching loads cleanly; mismatched is ignored with zero bleed).
 * - Strict extension & path security allowlist (`.png`, `.jpg`, `.jpeg`, `.bmp` only).
 * - Line-preserving updates and rescan merges keeping user `;` comments and unrelated keys intact.
 * - Display-name and 4-tier icon resolution priority chains.
 */
class RadioConfIniUnitTest {

    @Test
    fun generateTemplate_emitsHeaderCommentsBlankValuesAndDisplayComments() {
        val entries = listOf(
            RadioConfKeySpec("radio_01_rock", "Classic Rock FM"),
            RadioConfKeySpec("radio_02_pop", "Non-Stop Pop"),
            RadioConfKeySpec("talk_show_alpha", "Late Night Talk")
        )
        val ini = RadioConfIni.generateTemplate(
            seriesId = "gen3_rpf7",
            entries = entries
        )

        assertTrue(ini.contains("; GTRadio Series Configuration"))
        assertTrue(ini.contains("Supported icon formats : .png, .jpg, .jpeg, .bmp (PNG recommended)"))
        assertTrue(ini.contains("Recommended resolution : 512x512 px (up to 1024x1024 px for best speed)."))
        assertTrue(ini.contains("Larger 2K/4K upscales also work cleanly."))
        assertTrue(ini.contains("[series]"))
        assertTrue(ini.contains("series_id = gen3_rpf7"))
        assertTrue(ini.contains("display_name ="))
        assertTrue(ini.contains("series_logo ="))
        assertTrue(ini.contains("icon_folder = icons"))
        assertTrue(ini.contains("[icons]"))
        assertTrue(ini.contains("radio_01_rock =    ; Classic Rock FM"))
        assertTrue(ini.contains("radio_02_pop =    ; Non-Stop Pop"))
        assertTrue(ini.contains("talk_show_alpha =    ; Late Night Talk"))

        val parsed = RadioConfIni.parseAndValidate(ini, expectedSeriesId = "gen3_rpf7", logMismatch = false)
        assertTrue(parsed is RadioConfParseResult.Valid)
        val data = (parsed as RadioConfParseResult.Valid).data
        assertEquals("gen3_rpf7", data.seriesId)
        assertEquals("", data.displayName)
        assertEquals("", data.seriesLogo)
        assertEquals("icons", data.iconFolder)
        assertTrue(data.icons.isEmpty())
    }

    @Test
    fun parseAndValidate_strictSeriesIdIsolation_blocksMismatchAndAllowsCaseInsensitiveMatch() {
        val ini = """
            [series]
            series_id = GEN4_RPF9
            display_name = My Custom Gen4
            series_logo = cover.PNG
            icon_folder = icons

            [icons]
            station_alpha = alpha_hd.png    ; Alpha Station
        """.trimIndent()

        // Matching series_id (case-insensitive) loads cleanly
        val ok = RadioConfIni.parseAndValidate(ini, expectedSeriesId = "gen4_rpf9", logMismatch = false)
        assertTrue(ok is RadioConfParseResult.Valid)
        val validData = (ok as RadioConfParseResult.Valid).data
        assertEquals("gen4_rpf9", validData.seriesId)
        assertEquals("My Custom Gen4", validData.displayName)
        assertEquals("cover.PNG", validData.seriesLogo)
        assertEquals("alpha_hd.png", validData.icons["station_alpha"])

        // Mismatched series_id (e.g. user copied Gen4 ini into a Gen2 or Gen3 folder) MUST be ignored
        val mismatchGen2 = RadioConfIni.parseAndValidate(ini, expectedSeriesId = "gen2", logMismatch = false)
        assertTrue(mismatchGen2 is RadioConfParseResult.SeriesIdMismatch)
        assertEquals("gen2", (mismatchGen2 as RadioConfParseResult.SeriesIdMismatch).expectedSeriesId)

        val mismatchGen3 = RadioConfIni.parseAndValidate(ini, expectedSeriesId = "gen3_rpf7", logMismatch = false)
        assertTrue(mismatchGen3 is RadioConfParseResult.SeriesIdMismatch)

        // Blank series_id also rejected
        val missingId = """
            [series]
            series_id =
            display_name = Should Not Load
        """.trimIndent()
        assertTrue(RadioConfIni.parseAndValidate(missingId, expectedSeriesId = "gen2", logMismatch = false) is RadioConfParseResult.SeriesIdMismatch)
    }

    @Test
    fun canonicalSeriesId_mapsAllErasAndAliasesCleanly() {
        assertEquals("gen1_1", RadioConfIni.canonicalSeriesId(seriesSubEra = "gen1_1"))
        assertEquals("gen1_1", RadioConfIni.canonicalSeriesId(formatType = "GEN1_RAW", gen1GameCode = 2))
        assertEquals("gen1_2", RadioConfIni.canonicalSeriesId(formatType = "GEN1_RAW", gen1GameCode = 1))
        assertEquals("gen1_3", RadioConfIni.canonicalSeriesId(formatType = "GEN1_RAW", gen1GameCode = 3))
        assertEquals("gen1_4", RadioConfIni.canonicalSeriesId(formatType = "GEN1_RAW", gen1GameCode = 4))
        assertEquals("gen1_1", RadioConfIni.gen1SeriesIdFromGameCode(2))
        assertEquals("gen1_2", RadioConfIni.gen1SeriesIdFromGameCode(1))
        assertEquals("gen1_3", RadioConfIni.gen1SeriesIdFromGameCode(3))
        assertEquals("gen1_4", RadioConfIni.gen1SeriesIdFromGameCode(4))
        assertEquals("gen2", RadioConfIni.canonicalSeriesId(formatType = "GEN2_RAW"))
        assertEquals("gen3_rpf3", RadioConfIni.canonicalSeriesId(seriesSubEra = "gen3_rpf3"))
        assertEquals("gen3_eflc", RadioConfIni.canonicalSeriesId(seriesSubEra = "gen3_rpf3_exp"))
        assertEquals("gen3_eflc", RadioConfIni.canonicalSeriesId(seriesSubEra = "gen3_eflc"))
        assertEquals("gen3_rpf7", RadioConfIni.canonicalSeriesId(formatType = "RPF7"))
        assertEquals("gen4_rpf9", RadioConfIni.canonicalSeriesId(formatType = "RPF9"))
        assertTrue(RadioConfIni.doesSeriesIdMatch("gen3_eflc", "gen3_rpf3_exp"))
    }

    @Test
    fun gen1SelfHealMigration_preservesUserValuesAndBlocksCrossEraMismatches() {
        val legacyGen1Ini = """
            ; Custom user header comment
            [series]
            ; Keep this note
            series_id = gen1_1
            display_name = Custom Retro Series    ; keep inline note
            series_logo = retro_cover.png
            icon_folder = icons

            [icons]
            station_one = custom_one.png    ; Station One
            station_two =    ; Station Two
        """.trimIndent() + "\n"

        // Eligible Gen1 self-heal: gen1_1 -> gen1_2 preserves ALL user values
        assertTrue(RadioConfIni.isGen1SelfHealEligible("gen1_2", "gen1_1"))
        assertTrue(RadioConfIni.isGen1SelfHealEligible("gen1_3", "gen1_1"))
        assertTrue(RadioConfIni.isGen1SelfHealEligible("gen1_4", "gen1_1"))
        assertFalse(RadioConfIni.isGen1SelfHealEligible("gen2", "gen1_1"))
        assertFalse(RadioConfIni.isGen1SelfHealEligible("gen1_3", "gen1_2"))
        assertFalse(RadioConfIni.isGen1SelfHealEligible("gen1_2", "gen4_rpf9"))

        val parsed = RadioConfIni.parseAndValidate(legacyGen1Ini, expectedSeriesId = "gen1_2", logMismatch = false)
        assertTrue(parsed is RadioConfParseResult.Valid)
        val valid = parsed as RadioConfParseResult.Valid
        assertEquals("gen1_1", valid.healedFromSeriesId)
        assertEquals("gen1_2", valid.data.seriesId)
        assertEquals("Custom Retro Series", valid.data.displayName)
        assertEquals("retro_cover.png", valid.data.seriesLogo)
        assertEquals(mapOf("station_one" to "custom_one.png"), valid.data.icons)

        // In-place update heals series_id while preserving comments and every user value
        val healedText = RadioConfIni.updateSeriesIdInPlace(legacyGen1Ini, "gen1_2")
        assertTrue(healedText.contains("; Custom user header comment"))
        assertTrue(healedText.contains("; Keep this note"))
        assertTrue(healedText.contains("series_id = gen1_2"))
        assertTrue(healedText.contains("display_name = Custom Retro Series    ; keep inline note"))
        assertTrue(healedText.contains("series_logo = retro_cover.png"))
        assertTrue(healedText.contains("station_one = custom_one.png    ; Station One"))
        assertTrue(healedText.contains("station_two =    ; Station Two"))

        // Re-parsing healed file produces clean Valid with healedFromSeriesId == null
        val reparsed = RadioConfIni.parseAndValidate(healedText, expectedSeriesId = "gen1_2", logMismatch = false)
        assertTrue(reparsed is RadioConfParseResult.Valid)
        assertNull((reparsed as RadioConfParseResult.Valid).healedFromSeriesId)

        // In-app edit on a pre-healed gen1_1 file in a gen1_2 folder auto-heals series_id in place
        val afterEdit = RadioConfIni.updateIconMapping(legacyGen1Ini, "gen1_2", "station_two", "two.jpg", "Station Two")
        assertTrue(afterEdit.contains("series_id = gen1_2"))
        assertTrue(afterEdit.contains("station_one = custom_one.png    ; Station One"))
        assertTrue(afterEdit.contains("station_two = two.jpg    ; Station Two"))

        // Cross-era mismatches STILL strictly fail
        assertTrue(RadioConfIni.parseAndValidate(legacyGen1Ini, expectedSeriesId = "gen2", logMismatch = false) is RadioConfParseResult.SeriesIdMismatch)
        assertTrue(RadioConfIni.parseAndValidate(legacyGen1Ini, expectedSeriesId = "gen3_rpf7", logMismatch = false) is RadioConfParseResult.SeriesIdMismatch)
        assertTrue(RadioConfIni.parseAndValidate(healedText, expectedSeriesId = "gen1_3", logMismatch = false) is RadioConfParseResult.SeriesIdMismatch)
    }

    @Test
    fun strictExtensionAllowlist_acceptsOnlyPngJpgJpegBmpAndBlocksTraversal() {
        assertTrue(RadioConfIni.isValidIconFilename("station.png"))
        assertTrue(RadioConfIni.isValidIconFilename("STATION_4K.PNG"))
        assertTrue(RadioConfIni.isValidIconFilename("cover.jpg"))
        assertTrue(RadioConfIni.isValidIconFilename("cover.JPEG"))
        assertTrue(RadioConfIni.isValidIconFilename("retro_logo.bmp"))
        assertTrue(RadioConfIni.isValidIconFilename("My Custom Icon 01.Png"))

        // Disallowed formats
        assertFalse(RadioConfIni.isValidIconFilename("icon.webp"))
        assertFalse(RadioConfIni.isValidIconFilename("vector.svg"))
        assertFalse(RadioConfIni.isValidIconFilename("animated.gif"))
        assertFalse(RadioConfIni.isValidIconFilename("no_extension"))
        assertFalse(RadioConfIni.isValidIconFilename(".png"))
        assertFalse(RadioConfIni.isValidIconFilename(""))

        // Path traversal / nested path rejection
        assertFalse(RadioConfIni.isValidIconFilename("../escape.png"))
        assertFalse(RadioConfIni.isValidIconFilename("..\\escape.png"))
        assertFalse(RadioConfIni.isValidIconFilename("sub/icon.png"))
        assertFalse(RadioConfIni.isValidIconFilename("sub\\icon.png"))
        assertFalse(RadioConfIni.isValidIconFilename("..icon.png"))

        // Verify parser silently ignores disallowed entries while keeping valid entries
        val ini = """
            [series]
            series_id = gen2
            series_logo = ../bad.png

            [icons]
            good_one = ok_icon.PNG
            bad_webp = nope.webp
            bad_svg = vector.svg
            bad_gif = anim.gif
            bad_path = ../secret.jpg
            bad_sub = nested/icon.bmp
            good_two = second.jpeg
        """.trimIndent()

        val parsed = RadioConfIni.parseAndValidate(ini, expectedSeriesId = "gen2", logMismatch = false)
        assertTrue(parsed is RadioConfParseResult.Valid)
        val data = (parsed as RadioConfParseResult.Valid).data
        assertEquals("", data.seriesLogo)
        assertEquals(mapOf("good_one" to "ok_icon.PNG", "good_two" to "second.jpeg"), data.icons)
    }

    @Test
    fun linePreservingUpdatesAndRescanMerge_preserveUserCommentsAndUnrelatedKeys() {
        val original = """
            ; User custom note at top
            [series]
            ; Keep this series comment
            series_id = gen3_rpf7
            display_name = Original Title    ; my note
            series_logo = old_logo.png
            icon_folder = icons

            [icons]
            ; Station mappings
            station_a = a_custom.png    ; Station A Display
            station_b =    ; Station B Display
        """.trimIndent() + "\n"

        // 1. Update display_name in place — keeps inline comment and unrelated keys
        val afterName = RadioConfIni.updateDisplayName(original, "gen3_rpf7", "Renamed Library")
        assertTrue(afterName.contains("; User custom note at top"))
        assertTrue(afterName.contains("; Keep this series comment"))
        assertTrue(afterName.contains("display_name = Renamed Library    ; my note"))
        assertTrue(afterName.contains("series_logo = old_logo.png"))
        assertTrue(afterName.contains("station_a = a_custom.png    ; Station A Display"))

        // 2. Update series_logo in place
        val afterLogo = RadioConfIni.updateSeriesLogo(afterName, "gen3_rpf7", "new_logo_4k.png")
        assertTrue(afterLogo.contains("series_logo = new_logo_4k.png"))
        assertTrue(afterLogo.contains("display_name = Renamed Library    ; my note"))

        // 3. Update station_b icon — preserves `; Station B Display`
        val afterIcon = RadioConfIni.updateIconMapping(afterLogo, "gen3_rpf7", "station_b", "b_hd.jpg", "Station B Display")
        assertTrue(afterIcon.contains("station_b = b_hd.jpg    ; Station B Display"))
        assertTrue(afterIcon.contains("station_a = a_custom.png    ; Station A Display"))

        // 4. Reset station_a icon to blank — preserves key line and inline comment
        val afterReset = RadioConfIni.updateIconMapping(afterIcon, "gen3_rpf7", "station_a", "", "Station A Display")
        assertTrue(afterReset.contains("station_a =    ; Station A Display"))
        assertTrue(afterReset.contains("station_b = b_hd.jpg    ; Station B Display"))

        // 5. Rescan merge appends ONLY missing keys, never touching existing keys or comments
        val merged = RadioConfIni.mergeMissingKeys(
            existingText = afterReset,
            expectedSeriesId = "gen3_rpf7",
            entries = listOf(
                RadioConfKeySpec("station_a", "Station A Display"),
                RadioConfKeySpec("station_b", "Station B Display"),
                RadioConfKeySpec("station_c", "Brand New Station C")
            )
        )
        assertNotNull(merged)
        assertTrue(merged!!.contains("; User custom note at top"))
        assertTrue(merged.contains("station_b = b_hd.jpg    ; Station B Display"))
        assertTrue(merged.contains("station_c =    ; Brand New Station C"))

        // Second merge with no new keys returns null (zero unnecessary writes)
        val noOp = RadioConfIni.mergeMissingKeys(
            existingText = merged,
            expectedSeriesId = "gen3_rpf7",
            entries = listOf(
                RadioConfKeySpec("station_a", "Station A Display"),
                RadioConfKeySpec("station_c", "Brand New Station C")
            )
        )
        assertNull(noOp)
    }

    @Test
    fun displayNameAndIconPriorityChains_followExactSpecification() {
        // Display Name Priority:
        // 1. Validated radioconf.ini display_name
        // 2. Upstream stationGroupInfo.json name
        // 3. Cleaned folder name
        // 4. Era fallback
        assertEquals(
            "Custom Conf Name",
            RadioConfIni.resolveSeriesDisplayName("Custom Conf Name", "Json Name", "Folder Name", "Gen4")
        )
        assertEquals(
            "Json Name",
            RadioConfIni.resolveSeriesDisplayName("   ", "Json Name", "Folder Name", "Gen4")
        )
        assertEquals(
            "Folder Name",
            RadioConfIni.resolveSeriesDisplayName(null, "", "Folder Name", "Gen4")
        )
        assertEquals(
            "Gen4",
            RadioConfIni.resolveSeriesDisplayName(null, null, "  ", "Gen4")
        )

        // Icon Priority:
        // 1. Active matched External Dynamic Theme (ONLY when enabled)
        // 2. Per-series radioconf.ini icon URI
        // 3. Gen4 native ttdb_ui.ttpf cache (strictly gen4_rpf9 only)
        // 4. null (built-in default)
        assertEquals(
            "content://theme/st.png",
            RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = true,
                dynamicThemeIconUri = "content://theme/st.png",
                radioConfIconUri = "content://conf/st.png",
                gen4NativeIconUri = "file:///cache/gen4.png",
                isGen4Series = true
            )
        )
        // When Dynamic Theme is OFF, radioconf.ini beats Dynamic Theme & Gen4 native
        assertEquals(
            "content://conf/st.png",
            RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = false,
                dynamicThemeIconUri = "content://theme/st.png",
                radioConfIconUri = "content://conf/st.png",
                gen4NativeIconUri = "file:///cache/gen4.png",
                isGen4Series = true
            )
        )
        // When radioconf.ini is unset on Gen4, Gen4 native wins
        assertEquals(
            "file:///cache/gen4.png",
            RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = false,
                dynamicThemeIconUri = "content://theme/st.png",
                radioConfIconUri = null,
                gen4NativeIconUri = "file:///cache/gen4.png",
                isGen4Series = true
            )
        )
        // Gen4 native icon NEVER leaks onto non-Gen4 series
        assertNull(
            RadioConfIni.resolveIconUriPriority(
                dynamicThemeEnabled = false,
                dynamicThemeIconUri = "content://theme/st.png",
                radioConfIconUri = null,
                gen4NativeIconUri = "file:///cache/gen4.png",
                isGen4Series = false
            )
        )
    }

    @Test
    fun filenameSanitizerAndDeduplicator_handleCollisionsAndFormats() {
        assertEquals("My_Icon.png", RadioConfIni.sanitizePickedFilename("My Icon.PNG", "image/png"))
        assertEquals("photo.jpg", RadioConfIni.sanitizePickedFilename("photo", "image/jpeg", "fallback_key"))
        assertEquals("fallback_key.jpg", RadioConfIni.sanitizePickedFilename(null, "image/jpeg", "fallback_key"))
        assertNull(RadioConfIni.sanitizePickedFilename("vector.svg", "image/svg+xml"))
        assertNull(RadioConfIni.sanitizePickedFilename("anim.webp", "image/webp"))

        val existing = setOf("logo.png", "logo_1.png")
        assertEquals("logo_2.png", RadioConfIni.deduplicateFilename("logo.png", existing))
        assertEquals("fresh.png", RadioConfIni.deduplicateFilename("fresh.png", existing))
    }
}
