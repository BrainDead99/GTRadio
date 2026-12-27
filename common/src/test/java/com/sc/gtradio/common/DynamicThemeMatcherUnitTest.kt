package com.sc.gtradio.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DynamicThemeMatcherUnitTest {

    private fun stubPack(seriesName: String, aliases: List<String> = emptyList()): DynamicThemePack {
        return DynamicThemePack(
            seriesName = seriesName,
            headerTitle = seriesName,
            bgIntervalMs = 8_000L,
            bgFadeMs = 1_000L,
            headerColor = 0,
            labelColor = 0,
            activeTextColor = 0,
            volumeBarColor = 0,
            headerTypeface = null,
            bodyTypeface = null,
            portraitBgUris = emptyList(),
            landscapeBgUris = emptyList(),
            groupLogoUri = null,
            stationIconUris = emptyMap(),
            matchAliases = aliases
        )
    }

    @Test
    fun romanNumeralTokensNormalizeWordBoundaryOnlyWithoutManglingWords() {
        // Standalone Roman numeral tokens II..VI normalize cleanly (case-insensitive)
        assertEquals("2", DynamicThemeManager.romanTokenToNumber("II"))
        assertEquals("2", DynamicThemeManager.romanTokenToNumber("ii"))
        assertEquals("3", DynamicThemeManager.romanTokenToNumber("III"))
        assertEquals("3", DynamicThemeManager.romanTokenToNumber("iii"))
        assertEquals("4", DynamicThemeManager.romanTokenToNumber("IV"))
        assertEquals("4", DynamicThemeManager.romanTokenToNumber("iv"))
        assertEquals("5", DynamicThemeManager.romanTokenToNumber("V"))
        assertEquals("5", DynamicThemeManager.romanTokenToNumber("v"))
        assertEquals("6", DynamicThemeManager.romanTokenToNumber("VI"))
        assertEquals("6", DynamicThemeManager.romanTokenToNumber("vi"))

        // Regular words and single-letter "I" are NEVER mangled
        for (word in listOf("I", "VIBE", "DIVA", "LIVING", "CIVIL", "DRIVE", "FIVE", "MIX", "STUDIO")) {
            assertEquals(word, DynamicThemeManager.romanTokenToNumber(word))
        }

        // Tokenized series names preserve regular words while normalizing standalone Roman tokens
        val mixedTokens = DynamicThemeManager.tokenizeSeriesName("Drive Vibe III Studio")
        assertEquals(listOf("DRIVE", "VIBE", "3", "STUDIO"), mixedTokens.coreTokens)

        // Roman numeral folder matches numeric theme pack and vice versa
        val numericPacks = listOf(
            stubPack("Series 2"),
            stubPack("Series 3"),
            stubPack("Series 4"),
            stubPack("Series 5"),
            stubPack("Series 6")
        )
        assertEquals("Series 2", DynamicThemeManager.findBestThemeMatch(numericPacks, "Series II")?.seriesName)
        assertEquals("Series 3", DynamicThemeManager.findBestThemeMatch(numericPacks, "Series III (PC)")?.seriesName)
        assertEquals("Series 4", DynamicThemeManager.findBestThemeMatch(numericPacks, "Series IV (PC)")?.seriesName)
        assertEquals("Series 5", DynamicThemeManager.findBestThemeMatch(numericPacks, "Series V Enhanced (PC)")?.seriesName)
        assertEquals("Series 6", DynamicThemeManager.findBestThemeMatch(numericPacks, "Series VI")?.seriesName)

        val romanPacks = listOf(
            stubPack("Series III"),
            stubPack("Series IV"),
            stubPack("Series V"),
            stubPack("Series VI")
        )
        assertEquals("Series III", DynamicThemeManager.findBestThemeMatch(romanPacks, "Series 3 (PC)")?.seriesName)
        assertEquals("Series IV", DynamicThemeManager.findBestThemeMatch(romanPacks, "Series 4")?.seriesName)
        assertEquals("Series V", DynamicThemeManager.findBestThemeMatch(romanPacks, "Series 5 Legacy")?.seriesName)
        assertEquals("Series VI", DynamicThemeManager.findBestThemeMatch(romanPacks, "Series 6")?.seriesName)
    }

    @Test
    fun siblingIconFamilyStrictlyIsolatesRpf3FamilyFromOtherGenerations() {
        val rpf3BaseRoman = DynamicThemeManager.resolveSiblingIconFamily("Series IV (PC)")
        val rpf3BaseNumeric = DynamicThemeManager.resolveSiblingIconFamily("Series 4 (PC)")
        val rpf3ExpEpisodes = DynamicThemeManager.resolveSiblingIconFamily("Series Episodes (PC)")
        val rpf3ExpEp1 = DynamicThemeManager.resolveSiblingIconFamily("Series EP1")
        val rpf3ExpEp2 = DynamicThemeManager.resolveSiblingIconFamily("Series EP2")

        assertNotNull(rpf3BaseRoman)
        assertEquals(rpf3BaseRoman, rpf3BaseNumeric)
        assertEquals(rpf3BaseRoman, rpf3ExpEpisodes)
        assertEquals(rpf3BaseRoman, rpf3ExpEp1)
        assertEquals(rpf3BaseRoman, rpf3ExpEp2)

        // Unrelated eras must NEVER join the RPF3 sibling fallback family
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Series III (PC)"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Series 3 (PC)"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Series V (PC)"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Series 5 Enhanced"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Series VI"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Series 6"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Series RPF9"))
        assertNull(DynamicThemeManager.resolveSiblingIconFamily("Series Gen1"))
    }
}
