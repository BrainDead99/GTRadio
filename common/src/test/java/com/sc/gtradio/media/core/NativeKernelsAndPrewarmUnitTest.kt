package com.sc.gtradio.media.core

import androidx.media3.common.util.UnstableApi
import com.sc.gtradio.media.rpf7.Rpf7Crypto
import com.sc.gtradio.media.rpf7.Rpf7KeySet
import com.sc.gtradio.media.rpf9.PrewarmedBankWave
import com.sc.gtradio.media.rpf9.PrewarmedLiveStart
import com.sc.gtradio.media.rpf9.Rpf9AdatParser
import com.sc.gtradio.media.rpf9.Rpf9PrewarmRamCache
import com.sc.gtradio.media.rpf9.Rpf9StreamingDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

@UnstableApi
class NativeKernelsAndPrewarmUnitTest {

    @After
    fun tearDown() {
        RadioTelemetryBridge.resetPlaybackGateForTest()
    }

    /**
     * Independent bit-by-bit RFC 3533 Ogg CRC-32 reference (poly 0x04C11DB7, MSB-first, init 0, no final XOR).
     */
    private fun referenceOggCrc32Bitwise(data: ByteArray, offset: Int, length: Int): Int {
        var crc = 0
        for (i in offset until offset + length) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 24)
            for (bit in 0 until 8) {
                crc = if ((crc and 0x80000000.toInt()) != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }

    @Test
    fun oggCrc32MatchesRfc3533BitwiseReferenceAndGoldenOggPage() {
        // Empty & out-of-bounds guards
        assertEquals(0, Gen3NativeTurbo.oggCrc32(ByteArray(0), 0, 0))
        assertEquals(0, Gen3NativeTurbo.oggCrc32(byteArrayOf(1, 2, 3), -1, 2))
        assertEquals(0, Gen3NativeTurbo.oggCrc32(byteArrayOf(1, 2, 3), 2, 5))

        // Standard RFC 3533 check string "123456789" -> 0x89A1897F
        val checkBytes = "123456789".toByteArray(StandardCharsets.US_ASCII)
        val expectedCheck = referenceOggCrc32Bitwise(checkBytes, 0, checkBytes.size)
        assertEquals(0x89A1897F.toInt(), expectedCheck)
        assertEquals(expectedCheck, Gen3NativeTurbo.oggCrc32(checkBytes))
        assertEquals(expectedCheck, Gen3NativeTurbo.oggCrc32Kotlin(checkBytes))

        // Sub-slice parity across random lengths
        val rng = Random(1337L)
        val blob = ByteArray(1024).also { rng.nextBytes(it) }
        for ((off, len) in listOf(0 to 1, 7 to 13, 19 to 257, 100 to 512, 0 to 1024)) {
            val ref = referenceOggCrc32Bitwise(blob, off, len)
            assertEquals("Mismatch at off=$off len=$len", ref, Gen3NativeTurbo.oggCrc32(blob, off, len))
            assertEquals("Kotlin mismatch at off=$off len=$len", ref, Gen3NativeTurbo.oggCrc32Kotlin(blob, off, len))
        }

        // Real OggS BOS OpusHead page CRC consistency
        val out = ByteArrayOutputStream()
        Rpf9StreamingDataSource.writeOggPage(
            out = out,
            headerType = 0x02,
            granulePos = 0L,
            serial = 0x11223344,
            pageSeq = 0,
            packets = listOf(Rpf9StreamingDataSource.buildOpusHead(2, 48_000))
        )
        val page = out.toByteArray()
        val storedCrc = ByteBuffer.wrap(page, 22, 4).order(ByteOrder.LITTLE_ENDIAN).int
        val zeroed = page.copyOf()
        zeroed[22] = 0; zeroed[23] = 0; zeroed[24] = 0; zeroed[25] = 0
        assertEquals(referenceOggCrc32Bitwise(zeroed, 0, zeroed.size), storedCrc)
        assertEquals(storedCrc, Gen3NativeTurbo.oggCrc32(zeroed))
    }

    @Test
    fun xorByteRoundTripsAcrossUnalignedBoundsWithoutTouchingNeighbors() {
        val rng = Random(4242L)
        val lengths = listOf(0, 1, 3, 7, 8, 9, 15, 16, 17, 63, 64, 65, 519)
        for (len in lengths) {
            val prefix = 5
            val suffix = 7
            val orig = ByteArray(prefix + len + suffix).also { rng.nextBytes(it) }
            val buf = orig.copyOf()

            // First XOR with 0x22
            Gen3NativeTurbo.xorByte(buf, prefix, len, 0x22)
            for (i in 0 until prefix) assertEquals(orig[i], buf[i])
            for (i in prefix until prefix + len) {
                assertEquals((orig[i].toInt() xor 0x22).toByte(), buf[i])
            }
            for (i in prefix + len until orig.size) assertEquals(orig[i], buf[i])

            // Second XOR with 0x22 restores original exactly
            Gen3NativeTurbo.xorByte(buf, prefix, len, 0x22)
            assertArrayEquals(orig, buf)
        }

        // Zero key is a strict no-op
        val unchanged = byteArrayOf(0x10, 0x20, 0x30, 0x40)
        val copy = unchanged.copyOf()
        Gen3NativeTurbo.xorByte(copy, 0, copy.size, 0x00)
        assertArrayEquals(unchanged, copy)
    }

    @Test
    fun rpf7NgLutDecryptMatchesReferenceSingleAndMultiBlockAndPreservesUnalignedTail() {
        val rng = Random(9001L)
        val keyBytes = ByteArray(272).also { rng.nextBytes(it) }
        val tables = Array(17 * 16) {
            IntArray(256) { rng.nextInt() }
        }
        val keySet = Rpf7KeySet(
            aesKey = ByteArray(32),
            lut = ByteArray(256),
            ngKeys = Array(1) { keyBytes },
            ngDecryptTables = tables,
            awcKey = IntArray(4)
        )
        val subKeys2D = Rpf7Crypto.unpackNgSubKeys(keyBytes)
        val subKeysFlat = Rpf7Crypto.flattenNgSubKeys(keyBytes)
        val tablesFlat = Rpf7Crypto.flattenNgTables(tables)

        for (size in listOf(16, 32, 160, 165)) {
            val input = ByteArray(size).also { rng.nextBytes(it) }
            val expected = ByteArray(size)
            val numBlocks = size / 16
            for (b in 0 until numBlocks) {
                Rpf7Crypto.decryptNgBlock(input, b * 16, expected, b * 16, subKeys2D, tables)
            }
            val rem = size % 16
            if (rem > 0) {
                System.arraycopy(input, numBlocks * 16, expected, numBlocks * 16, rem)
            }

            val actualViaKeySet = Rpf7Crypto.decryptNGWithKeyIndex(input, 0, keySet)
            assertArrayEquals("decryptNGWithKeyIndex mismatch for size=$size", expected, actualViaKeySet)

            val inPlace = input.copyOf()
            Gen3NativeTurbo.decryptNgInPlace(inPlace, 0, inPlace.size, subKeysFlat, tablesFlat)
            assertArrayEquals("decryptNgInPlace mismatch for size=$size", expected, inPlace)
        }
    }

    @Test
    fun rpf3Aes256Ecb16RoundMatchesFips197GoldenVectorAndSubRangeBounds() {
        // NIST FIPS-197 Appendix C.3 AES-256 key & plaintext golden vector
        val key32 = ByteArray(32) { it.toByte() }
        val plaintext16 = byteArrayOf(
            0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
            0x88.toByte(), 0x99.toByte(), 0xAA.toByte(), 0xBB.toByte(),
            0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()
        )

        // Encrypt 16 rounds with standard JCA AES/ECB/NoPadding
        val encCipher = Cipher.getInstance("AES/ECB/NoPadding")
        encCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"))
        var ciphertext16 = plaintext16.copyOf()
        repeat(16) {
            ciphertext16 = encCipher.doFinal(ciphertext16)
        }

        // Verify 16-round decrypt recovers exact NIST plaintext
        val singleBlock = ciphertext16.copyOf()
        Gen3NativeTurbo.decryptAesEcb16InPlace(singleBlock, 0, 16, key32)
        assertArrayEquals(plaintext16, singleBlock)

        // Verify multi-block + offset + untouched prefix/suffix/unaligned tail
        val rng = Random(2026L)
        val multiPlain = ByteArray(16 * 5).also { rng.nextBytes(it) }
        var multiCipher = multiPlain.copyOf()
        repeat(16) {
            multiCipher = encCipher.doFinal(multiCipher)
        }
        val framed = ByteArray(4 + multiCipher.size + 5).also { rng.nextBytes(it) }
        val origPrefix = framed.copyOfRange(0, 4)
        val origSuffix = framed.copyOfRange(4 + multiCipher.size, framed.size)
        System.arraycopy(multiCipher, 0, framed, 4, multiCipher.size)

        Gen3NativeTurbo.decryptAesEcb16InPlace(framed, 4, multiCipher.size + 3, key32)
        assertArrayEquals("Prefix modified", origPrefix, framed.copyOfRange(0, 4))
        assertArrayEquals("Multi-block plaintext mismatch", multiPlain, framed.copyOfRange(4, 4 + multiPlain.size))
        assertArrayEquals("Unaligned tail / suffix modified", origSuffix, framed.copyOfRange(4 + multiCipher.size, framed.size))

        // On JVM unit tests, native library is absent so pure-Kotlin fallback must stay active
        assertFalse("JVM unit test environment should cleanly exercise Kotlin fallback", Gen3NativeTurbo.isNativeAvailable())
    }

    @Test
    fun gen4PrewarmRamCacheEnforcesStrictByteCapLruEvictionAndSeekTolerance() {
        val dummyHdr = Rpf9AdatParser.AdatStreamHeader(
            adatOffset = 0x1000L,
            dataAbsOffset = 0x2000L,
            dataSize = 1024,
            blockCount = 2,
            blockSize = 524_288,
            stemCount = 1,
            sampleRate = 48_000,
            channels = 2,
            codec = Rpf9AdatParser.CODEC_OPUS,
            totalInterleavedSamples = 960_000L,
            totalFrames = 480_000L,
            seekInterleaved = LongArray(0)
        )

        fun liveEntry(seekMs: Long, bytes: Int, serial: Int) = PrewarmedLiveStart(
            hdr = dummyHdr,
            seekMs = seekMs,
            totalPages = 2,
            targetStartFrame = 0L,
            nextPageIdxAfterPrewarm = 1,
            currentFrameCursorAfterPrewarm = 48_000L,
            oggGranuleAfterPrewarm = 48_000L,
            lastWrittenGranuleAfterPrewarm = 48_000L,
            oggPageSeqAfterPrewarm = 3,
            eosEmittedAfterPrewarm = false,
            serial = serial,
            initialOggBytes = ByteArray(bytes) { serial.toByte() }
        )

        val cache = Rpf9PrewarmRamCache(maxBytes = 1000)
        assertTrue(cache.putLiveStart("k1", liveEntry(seekMs = 10_000L, bytes = 400, serial = 1)))
        assertTrue(cache.putLiveStart("k2", liveEntry(seekMs = 20_000L, bytes = 400, serial = 2)))
        assertEquals(800, cache.currentBytes())
        assertEquals(2, cache.entryCount())

        // Access k1 so k2 becomes the least-recently-used entry
        assertTrue(cache.hasFreshLiveStart("k1", requestedSeekMs = 11_500L, toleranceMs = 3_000L))

        // Inserting k3 (400 B) exceeds 1000 B cap -> must evict k2, keeping k1 + k3 (800 B <= 1000 B)
        assertTrue(cache.putLiveStart("k3", liveEntry(seekMs = 30_000L, bytes = 400, serial = 3)))
        assertEquals(800, cache.currentBytes())
        assertEquals(2, cache.entryCount())
        assertNull("Expected LRU entry k2 to be evicted", cache.takeLiveStart("k2", 20_000L, 3_000L))

        // Tolerance guard: outside tolerance misses without consuming; inside tolerance hits & consumes
        assertNull(cache.takeLiveStart("k1", requestedSeekMs = 50_000L, toleranceMs = 3_000L))
        val hit = cache.takeLiveStart("k1", requestedSeekMs = 12_000L, toleranceMs = 3_000L)
        assertNotNull(hit)
        assertEquals(1, hit?.serial)
        assertEquals(400, cache.currentBytes())

        // Bank wave cache shares the exact same byte cap
        assertTrue(cache.putBankWave("b1", PrewarmedBankWave(ByteArray(350))))
        assertEquals(750, cache.currentBytes())
        assertNotNull(cache.takeBankWave("b1"))
        assertEquals(400, cache.currentBytes())

        // Oversized single entry (> maxBytes) is cleanly rejected
        assertFalse(cache.putBankWave("too_big", PrewarmedBankWave(ByteArray(1001))))
        cache.clear()
        assertEquals(0, cache.currentBytes())
        assertEquals(0, cache.entryCount())
    }

    @Test
    fun awaitPrewarmSlotYieldsWhileTuningActiveAndCancelsCleanly() = runBlocking {
        RadioTelemetryBridge.resetPlaybackGateForTest()
        RadioTelemetryBridge.setTuningOrPreparing(true)

        // While tuning/preparing is active, awaitPrewarmSlot MUST stay suspended
        val blockedResult = withTimeoutOrNull(150L) {
            RadioTelemetryBridge.awaitPrewarmSlot(allowSettledPlayback = true, settleGraceMs = 50L)
            "resumed"
        }
        assertNull("Pre-warm must yield while tuning/preparing is active", blockedResult)

        // Cancellation while suspended must throw CancellationException promptly
        var cancelledCleanly = false
        val job = launch(Dispatchers.Default) {
            try {
                RadioTelemetryBridge.awaitPrewarmSlot(allowSettledPlayback = true, settleGraceMs = 50L)
            } catch (_: CancellationException) {
                cancelledCleanly = true
            }
        }
        delay(40L)
        job.cancel()
        job.join()
        assertTrue("Pre-warm job must cancel cleanly", cancelledCleanly)

        // Clearing tuning gate allows pre-warm to proceed promptly
        RadioTelemetryBridge.setTuningOrPreparing(false)
        RadioTelemetryBridge.setPlaybackActive(false)
        val unblocked = withTimeoutOrNull(500L) {
            RadioTelemetryBridge.awaitPrewarmSlot(allowSettledPlayback = true, settleGraceMs = 50L)
            "resumed"
        }
        assertEquals("resumed", unblocked)
    }
}
