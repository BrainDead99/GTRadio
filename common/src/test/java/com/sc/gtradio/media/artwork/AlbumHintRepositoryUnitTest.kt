package com.sc.gtradio.media.artwork

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.text.Normalizer
import java.util.Locale

class AlbumHintRepositoryUnitTest {

    private val legacyDiacriticsRegex = Regex("\\p{M}+")
    private val legacyParenRemixRegex = Regex(
        "\\s*\\([^)]*(?:remix|radio edit|clean|explicit|version|mix)[^)]*\\)",
        RegexOption.IGNORE_CASE
    )
    private val legacyBracketRemixRegex = Regex(
        "\\[[^]]*(?:remix|radio edit|clean|explicit|version|mix)[^]]*\\]",
        RegexOption.IGNORE_CASE
    )
    private val legacyFeatTailRegex = Regex("\\b(featuring|feat\\.?|ft\\.?)\\b.*", RegexOption.IGNORE_CASE)
    private val legacyEditWordsRegex = Regex("\\b(radio edit|clean|explicit)\\b", RegexOption.IGNORE_CASE)
    private val legacyAndRegex = Regex("\\b(and|&)\\b", RegexOption.IGNORE_CASE)
    private val legacyNonAlnumSpaceRegex = Regex("[^\\p{L}\\p{N}\\s]")
    private val legacyWhitespaceRegex = Regex("\\s+")

    private fun legacyNormalizeText(input: String): String {
        val nfd = Normalizer.normalize(input, Normalizer.Form.NFD)
        var s = legacyDiacriticsRegex.replace(nfd, "").lowercase(Locale.ROOT)
        s = legacyParenRemixRegex.replace(s, " ")
        s = legacyBracketRemixRegex.replace(s, " ")
        s = legacyFeatTailRegex.replace(s, " ")
        s = legacyEditWordsRegex.replace(s, " ")
        s = legacyAndRegex.replace(s, " ")
        s = legacyNonAlnumSpaceRegex.replace(s, " ")
        s = s.trim()
        if (s.startsWith("the ")) {
            s = s.substring(4).trim()
        }
        return legacyWhitespaceRegex.replace(s, " ").trim()
    }

    @After
    fun tearDown() {
        AlbumHintRepository.clearMemoryCache()
    }

    @Test
    fun normalizeTextMatchesLegacyRegexPipeline() {
        val cases = listOf(
            "",
            "   ",
            "The",
            "The Weeknd",
            "The   Beatles",
            "The Clean Song",
            "The Radio Edit",
            "Hall & Oates",
            "Earth, Wind & Fire",
            "Tom Petty and the Heartbreakers",
            "Beyoncé",
            "Motörhead",
            "Café Tacvba",
            "Track Name (Club Remix)",
            "Track Name [Radio Edit]",
            "Track Name (Extended Mix) [Explicit]",
            "Track Name (Acoustic Version) feat. Guest Artist",
            "Track Name (Live 1984)",
            "Track Name (2004 Remaster)",
            "Artist feat. Someone Else",
            "Artist ft. Guest",
            "Artist featuring Guest",
            "Song - Radio Edit",
            "Song Clean",
            "Song Explicit",
            "Radiohead",
            "Don't Stop Believin'",
            "A/C D/C",
            "My_Clean_Mix",
            "Song (Remix) (Part 2)",
            "Song [Clean Mix] - Explicit",
            "Feat. Opening Artist",
            "The & The"
        )
        for (raw in cases) {
            assertEquals(
                "Mismatch for input: '$raw'",
                legacyNormalizeText(raw),
                AlbumArtDownloader.normalizeText(raw)
            )
        }
    }

    @Test
    fun extractPrimaryArtistSplitsCollaboratorsWithoutRegex() {
        assertEquals("daryl hall", AlbumArtDownloader.extractPrimaryArtist("Daryl Hall & John Oates"))
        assertEquals("daft punk", AlbumArtDownloader.extractPrimaryArtist("Daft Punk feat. Pharrell Williams"))
        assertEquals("mobb deep", AlbumArtDownloader.extractPrimaryArtist("Mobb Deep ft. Nas"))
        assertEquals("rolling stones", AlbumArtDownloader.extractPrimaryArtist("The Rolling Stones with Guest"))
        assertEquals("artist alpha", AlbumArtDownloader.extractPrimaryArtist("Artist Alpha / Artist Beta"))
        assertEquals("classic trio", AlbumHintRepository.extractPrimaryArtist("The Classic Trio Band"))
    }

    @Test
    fun hintLookupIsO1AndMemoizesHitsAndNegativeMisses() {
        val hints = ArrayList<AlbumHint>(1605)
        hints.add(
            AlbumHint(
                station = "Station A",
                artist = "Daryl Hall & John Oates",
                title = "Out of Touch",
                officialAlbum = "Big Bam Boom",
                year = 1984,
                status = "STUDIO_LP",
                hintArtist = "Hall & Oates",
                hintAlbum = "Big Bam Boom"
            )
        )
        hints.add(
            AlbumHint(
                station = "Station B",
                artist = "The Cure",
                title = "Just Like Heaven",
                officialAlbum = "Kiss Me, Kiss Me, Kiss Me",
                year = 1987,
                status = "STUDIO_LP",
                hintArtist = "",
                hintAlbum = ""
            )
        )
        hints.add(
            AlbumHint(
                station = "Station C",
                artist = "Beyoncé",
                title = "Crazy in Love (Radio Edit)",
                officialAlbum = "Dangerously in Love",
                year = 2003,
                status = "STUDIO_LP",
                hintArtist = "",
                hintAlbum = ""
            )
        )
        for (i in 0 until 1600) {
            hints.add(
                AlbumHint(
                    station = "Pool ${i % 20}",
                    artist = "Synthetic Artist $i",
                    title = "Synthetic Track Number $i",
                    officialAlbum = "Album $i",
                    year = 1980 + (i % 40),
                    status = "STUDIO_LP",
                    hintArtist = "",
                    hintAlbum = ""
                )
            )
        }

        val loadStartNs = System.nanoTime()
        AlbumHintRepository.loadHintsForTest(hints)
        val loadMs = (System.nanoTime() - loadStartNs) / 1_000_000L
        assertTrue("Expected fast hint pre-normalization (<1000ms on CI), took ${loadMs}ms", loadMs < 1000L)

        // Exact + alias + bucket fallback hits
        val hit1 = AlbumHintRepository.findHintIfLoaded("Hall & Oates", "Out of Touch")
        assertNotNull(hit1)
        assertEquals("Big Bam Boom", hit1?.effectiveAlbum)

        val hit2 = AlbumHintRepository.findHintIfLoaded("Hall & Oates", "Out of Touch (Club Remix)")
        assertNotNull(hit2)
        assertEquals("Big Bam Boom", hit2?.effectiveAlbum)

        val hit3 = AlbumHintRepository.findHintIfLoaded("Cure", "Just Like Heaven")
        assertNotNull(hit3)
        assertEquals(1987, hit3?.year)

        val hit4 = AlbumHintRepository.findHintIfLoaded("Beyonce", "Crazy in Love")
        assertNotNull(hit4)
        assertEquals("Dangerously in Love", hit4?.effectiveAlbum)

        // Unmatched gen4-rpf9 / talk radio titles cleanly miss without O(N) scan
        assertNull(AlbumHintRepository.findHintIfLoaded("Unknown Gen4 Artist", "Unmatched RPF9 Track"))
        assertNull(AlbumHintRepository.findHintIfLoaded("Talk Host", "Episode 14 Segment"))

        // Warm memoized hits and negative misses should complete 1,000 lookups in well under 50 ms
        val startNs = System.nanoTime()
        repeat(500) {
            assertNotNull(AlbumHintRepository.findHintIfLoaded("Hall & Oates", "Out of Touch"))
            assertNull(AlbumHintRepository.findHintIfLoaded("Unknown Gen4 Artist", "Unmatched RPF9 Track"))
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("Expected 1,000 cached lookups in <50ms, took ${elapsedMs}ms", elapsedMs < 50L)
    }

    @Test
    fun rpf9AlbumHintsAssetParsesCleanlyAndResolvesAllStatuses() {
        val tsvFile = listOf(
            File("src/main/assets/album_hints_rpf9.tsv"),
            File("common/src/main/assets/album_hints_rpf9.tsv")
        ).firstOrNull { it.isFile }
        assertNotNull("Expected album_hints_rpf9.tsv asset on disk", tsvFile)

        val validStatuses = setOf("STUDIO_LP", "SINGLE_EP", "CANONICAL_OST_COMP", "NO_ART")
        val parsedHints = ArrayList<AlbumHint>(850)
        var malformedLines = 0
        tsvFile!!.useLines(Charsets.UTF_8) { seq ->
            seq.forEachIndexed { idx, rawLine ->
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("station|")) {
                    return@forEachIndexed
                }
                val cols = rawLine.split('|')
                if (cols.size != 8) {
                    malformedLines++
                    return@forEachIndexed
                }
                val hint = AlbumHintRepository.parsePipeLine(rawLine)
                if (hint == null || hint.status !in validStatuses || hint.year !in 1900..2026) {
                    malformedLines++
                } else {
                    parsedHints.add(hint)
                }
            }
        }

        assertEquals("Expected zero malformed lines in album_hints_rpf9.tsv", 0, malformedLines)
        assertEquals("Expected all 820 verified RPF9 station-track rows", 820, parsedHints.size)

        AlbumHintRepository.loadHintsForTest(parsedHints)

        val studioHit = AlbumHintRepository.findHintIfLoaded("METALLICA", "Master Of Puppets")
        assertNotNull(studioHit)
        assertEquals("Master of Puppets", studioHit?.effectiveAlbum)
        assertEquals(1986, studioHit?.year)
        assertEquals("STUDIO_LP", studioHit?.status)

        val singleHit = AlbumHintRepository.findHintIfLoaded("DJ KOZE", "XTC")
        assertNotNull(singleHit)
        assertEquals("XTC", singleHit?.effectiveAlbum)
        assertEquals(2015, singleHit?.year)
        assertEquals("SINGLE_EP", singleHit?.status)

        val compHit = AlbumHintRepository.findHintIfLoaded("NEW ORDER", "Thieves Like Us")
        assertNotNull(compHit)
        assertEquals("Substance", compHit?.effectiveAlbum)
        assertEquals(1987, compHit?.year)
        assertEquals("CANONICAL_OST_COMP", compHit?.status)

        val noArtHit = AlbumHintRepository.findHintIfLoaded("LARRY LATENIGHT", "Addicted")
        assertNotNull(noArtHit)
        assertEquals(2026, noArtHit?.year)
        assertEquals("NO_ART", noArtHit?.status)
    }

    @Test
    fun pureAsciiFastPathMatchesNfdAndRunsQuickly() {
        fun referenceNfdLower(s: String): String {
            val nfd = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
            val sb = StringBuilder(nfd.length)
            for (c in nfd) {
                val t = Character.getType(c)
                if (t != Character.NON_SPACING_MARK.toInt() &&
                    t != Character.COMBINING_SPACING_MARK.toInt() &&
                    t != Character.ENCLOSING_MARK.toInt()
                ) {
                    sb.append(c.lowercaseChar())
                }
            }
            return sb.toString()
        }

        val asciiSamples = listOf(
            "Hall & Oates",
            "The Cure",
            "Runnin' Down a Dream",
            "A\$AP Rocky",
            "F**k Tha Police",
            "Out of Touch (Club Remix)"
        )
        val unicodeSamples = listOf(
            "BAÑO MARÍA",
            "RÓISÍN MURPHY",
            "ÂME",
            "ROSALÍA & Arca",
            "Beyoncé",
            "Motörhead"
        )

        for (sample in asciiSamples) {
            assertTrue("Expected pure ASCII for '$sample'", AlbumHintRepository.isPureAscii(sample))
            assertEquals(
                referenceNfdLower(sample),
                AlbumHintRepository.foldToLowerAsciiOrStripDiacritics(sample)
            )
        }
        for (sample in unicodeSamples) {
            assertFalse("Expected non-ASCII for '$sample'", AlbumHintRepository.isPureAscii(sample))
            assertEquals(
                referenceNfdLower(sample),
                AlbumHintRepository.foldToLowerAsciiOrStripDiacritics(sample)
            )
        }

        assertEquals("bano maria", AlbumHintRepository.normalizeKey("BAÑO MARÍA"))
        assertEquals("roisin murphy", AlbumHintRepository.normalizeKey("RÓISÍN MURPHY"))
        assertEquals("ame", AlbumHintRepository.normalizeKey("ÂME"))

        // Speed sanity check for pure-ASCII fast path (pre-allocated inputs + JIT warmup)
        val benchInputs = Array(2_500) { i -> "Artist Name $i - Track Title $i" }
        repeat(200) { idx ->
            AlbumHintRepository.foldToLowerAsciiOrStripDiacritics(benchInputs[idx])
        }
        val startNs = System.nanoTime()
        var totalLen = 0
        for (s in benchInputs) {
            totalLen += AlbumHintRepository.foldToLowerAsciiOrStripDiacritics(s).length
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue(totalLen > 0)
        assertTrue("Expected 2,500 pure-ASCII fast-path folds in <500ms, took ${elapsedMs}ms", elapsedMs < 500L)
    }
}
