package com.sc.gtradio.media.core

import com.sc.gtradio.media.rpf3.Rpf3BankSubTrack
import com.sc.gtradio.media.rpf3.Rpf3Entry
import com.sc.gtradio.media.rpf3.Rpf3TocCache
import com.sc.gtradio.media.rpf7.Rpf7BankSubTrack
import com.sc.gtradio.media.rpf7.Rpf7Entry
import com.sc.gtradio.media.rpf7.Rpf7TocCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Gen3TocCacheUnitTest {

    @Test
    fun rpf7TocCacheRoundTripAndFingerprintInvalidation() {
        val tmpFile = File.createTempFile("rpf7_toc_cache_test_", ".bin")
        tmpFile.delete()
        try {
            val entry1 = Rpf7Entry(
                name = "track_alpha.awc",
                offset = 0x10_000L,
                size = 0x45_200L,
                isEncrypted = true,
                isCompressed = false,
                isMultiChannel = true,
                numBlocks = 14,
                sampleRate = 48_000,
                channels = 2,
                totalSamples = 9_600_000,
                dataChunkOffset = 2048L,
                dataChunkSize = 0x44_A00L,
                blockSize = 524_288,
                isMultiChannelEncrypt = true,
                isWholeFileEncrypted = false,
                codec = 4
            )
            val entry2 = Rpf7Entry(
                name = "general.awc",
                offset = 0x60_000L,
                size = 0x12_000L,
                isEncrypted = false,
                isCompressed = false,
                isMultiChannel = false,
                numBlocks = 1,
                sampleRate = 32_000,
                channels = 1,
                totalSamples = 160_000,
                dataChunkOffset = 512L,
                dataChunkSize = 0x11_800L,
                blockSize = 0,
                isMultiChannelEncrypt = false,
                isWholeFileEncrypted = true,
                codec = 4
            )
            val sub1 = Rpf7BankSubTrack(
                parentEntryName = "general.awc",
                subIndex = 0,
                streamId = 0x12345678,
                subKey = "general.awc#0",
                dataOffsetInRpf = 0x60_400L,
                dataSize = 18_432,
                numSamples = 36_864,
                sampleRate = 32_000,
                codec = 4,
                isEncrypted = true
            )

            val payload = Rpf7TocCache.CachePayload(
                entries = listOf(
                    Rpf7TocCache.CachedEntryRecord(entry1, "content://tree/radio_01.rpf", "sfx/radio_01"),
                    Rpf7TocCache.CachedEntryRecord(entry2, "content://tree/radio_01.rpf", null)
                ),
                bankSubTracks = listOf(
                    Rpf7TocCache.CachedSubTrackRecord("general.awc#0", sub1, "content://tree/radio_01.rpf", null)
                )
            )
            val fpV1 = "R0:radio_01.rpf:123456789:|L1:count=2|L1:dlc_a.awc:1000|L1:dlc_b.awc:2000"

            assertTrue(Rpf7TocCache.writeToFile(tmpFile, fpV1, payload))
            assertTrue(tmpFile.isFile && tmpFile.length() > 32L)

            val loaded = Rpf7TocCache.readFromFile(tmpFile, fpV1)
            assertNotNull("Expected warm RPF7 TOC cache HIT", loaded)
            assertEquals(2, loaded!!.entries.size)
            assertEquals(entry1, loaded.entries[0].entry)
            assertEquals("content://tree/radio_01.rpf", loaded.entries[0].backingUriStr)
            assertEquals("sfx/radio_01", loaded.entries[0].dirFilter)
            assertEquals(entry2, loaded.entries[1].entry)
            assertNull(loaded.entries[1].dirFilter)
            assertEquals(1, loaded.bankSubTracks.size)
            assertEquals("general.awc#0", loaded.bankSubTracks[0].mapKey)
            assertEquals(sub1, loaded.bankSubTracks[0].subTrack)

            // File size change -> must invalidate cleanly
            val fpSizeChanged = "R0:radio_01.rpf:999999999:|L1:count=2|L1:dlc_a.awc:1000|L1:dlc_b.awc:2000"
            assertNull("Expected cache MISS when RPF size changes", Rpf7TocCache.readFromFile(tmpFile, fpSizeChanged))

            // Loose file count change -> must invalidate cleanly
            val fpCountChanged = "R0:radio_01.rpf:123456789:|L1:count=3|L1:dlc_a.awc:1000|L1:dlc_b.awc:2000|L1:dlc_c.awc:3000"
            assertNull("Expected cache MISS when loose file count changes", Rpf7TocCache.readFromFile(tmpFile, fpCountChanged))

            // Empty payload must NEVER be written
            val emptyTarget = File.createTempFile("rpf7_toc_empty_", ".bin").apply { delete() }
            try {
                assertFalse(
                    Rpf7TocCache.writeToFile(
                        emptyTarget,
                        fpV1,
                        Rpf7TocCache.CachePayload(emptyList(), emptyList())
                    )
                )
                assertFalse(emptyTarget.exists())
            } finally {
                emptyTarget.delete()
            }
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun rpf3TocCacheRoundTripAndFingerprintInvalidation() {
        val tmpFile = File.createTempFile("rpf3_toc_cache_test_", ".bin")
        tmpFile.delete()
        try {
            val e1 = Rpf3Entry(
                name = "SONG_ONE",
                offset = 0x20_000L,
                size = 0x180_000L,
                isWaveBank = false,
                numBlocks = 24
            )
            val e2 = Rpf3Entry(
                name = "GENERAL",
                offset = 0x200_000L,
                size = 0x18_000L,
                isWaveBank = true,
                numBlocks = 1
            )
            val sub1 = Rpf3BankSubTrack(
                parentEntryName = "GENERAL",
                subName = "GENERAL_01",
                dataOffsetInRpf = 0x201_000L,
                numSamplesInBytes = 24_000,
                numSamples16Bit = 48_000,
                sampleRate = 32_000,
                isCompressed = true
            )

            val payload = Rpf3TocCache.CachePayload(
                entries = listOf("SONG_ONE" to e1, "GENERAL" to e2),
                bankSubTracks = listOf(
                    Rpf3TocCache.CachedSubTrackRecord("GENERAL#GENERAL_01", sub1),
                    Rpf3TocCache.CachedSubTrackRecord("GENERAL_01", sub1)
                )
            )
            val fpV1 = "radio_demo.rpf|content://tree/radio_demo.rpf|45678901"

            assertTrue(Rpf3TocCache.writeToFile(tmpFile, fpV1, payload))
            assertTrue(tmpFile.isFile && tmpFile.length() > 32L)

            val loaded = Rpf3TocCache.readFromFile(tmpFile, fpV1)
            assertNotNull("Expected warm RPF3 TOC cache HIT", loaded)
            assertEquals(2, loaded!!.entries.size)
            assertEquals("SONG_ONE" to e1, loaded.entries[0])
            assertEquals("GENERAL" to e2, loaded.entries[1])
            assertEquals(2, loaded.bankSubTracks.size)
            assertEquals("GENERAL#GENERAL_01", loaded.bankSubTracks[0].mapKey)
            assertEquals(sub1, loaded.bankSubTracks[0].subTrack)

            // File size change -> must invalidate cleanly
            val fpChanged = "radio_demo.rpf|content://tree/radio_demo.rpf|45678999"
            assertNull("Expected cache MISS when RPF3 size changes", Rpf3TocCache.readFromFile(tmpFile, fpChanged))

            // Empty payload must NEVER be written
            val emptyTarget = File.createTempFile("rpf3_toc_empty_", ".bin").apply { delete() }
            try {
                assertFalse(
                    Rpf3TocCache.writeToFile(
                        emptyTarget,
                        fpV1,
                        Rpf3TocCache.CachePayload(emptyList(), emptyList())
                    )
                )
                assertFalse(emptyTarget.exists())
            } finally {
                emptyTarget.delete()
            }
        } finally {
            tmpFile.delete()
        }
    }
}
