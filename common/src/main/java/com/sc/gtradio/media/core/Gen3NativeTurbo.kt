package com.sc.gtradio.media.core

import com.sc.gtradio.common.GTRadioLogger
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * High-performance NDK acceleration for audio & archive pipelines with strict pure-Kotlin
 * fallbacks for JVM unit tests and safe `UnsatisfiedLinkError` recovery:
 * - In-place AWC XXTEA block decryption
 * - 4-bit IMA ADPCM decoding & stereo interleaving (RPF7 Codec 4 & RPF3)
 * - RFC 3533 OggS CRC-32 (Gen4 streaming)
 * - In-place 64-bit word-wide byte XOR (Gen1 .adf stream)
 * - In-place 17-round RPF7 NG LUT decryption (runtime-supplied keys & LUTs)
 * - In-place 16-iteration AES-256-ECB decryption (RPF3 TOC, runtime-supplied 32-byte key)
 */
object Gen3NativeTurbo {

    @Volatile
    private var nativeLibraryLoaded: Boolean = false

    init {
        nativeLibraryLoaded = try {
            System.loadLibrary("gtradio_at3")
            true
        } catch (t: Throwable) {
            GTRadioLogger.log("Gen3NativeTurbo: Native library unavailable, using pure-Kotlin fallbacks", Exception(t))
            false
        }
    }

    fun isNativeAvailable(): Boolean = nativeLibraryLoaded

    @JvmStatic
    external fun nativeDecryptAwcXxtea(data: ByteArray, offset: Int, length: Int, key: IntArray)

    @JvmStatic
    external fun nativeDecodeImaAdpcmToPcm16(
        leftData: ByteArray,
        leftOffset: Int,
        leftLength: Int,
        leftSampleCount: Int,
        rightData: ByteArray?,
        rightOffset: Int,
        rightLength: Int,
        rightSampleCount: Int
    ): ByteArray

    @JvmStatic
    external fun nativeDecodeRpf3ImaAdpcmToPcm16(
        blockBytes: ByteArray,
        ch0Offset: Int,
        ch1Offset: Int,
        numBytesPerCh: Int,
        sampleCount: Int,
        channels: Int,
        state: IntArray
    ): ByteArray

    @JvmStatic
    external fun nativeOggCrc32(data: ByteArray, offset: Int, length: Int): Int

    @JvmStatic
    external fun nativeXorByte(data: ByteArray, offset: Int, length: Int, xorKey: Int)

    @JvmStatic
    external fun nativeDecryptNg(
        data: ByteArray,
        offset: Int,
        length: Int,
        subKeysFlat: IntArray,
        tablesFlat: IntArray
    )

    @JvmStatic
    external fun nativeDecryptAesEcb16(data: ByteArray, offset: Int, length: Int, key32: ByteArray)

    // Standard RFC 3533 Ogg CRC-32 lookup table (poly 0x04C11DB7, MSB-first) for Kotlin fallback
    private val OGG_CRC_TABLE = IntArray(256).apply {
        for (i in 0 until 256) {
            var r = i shl 24
            for (b in 0 until 8) {
                r = if ((r and 0x80000000.toInt()) != 0) {
                    (r shl 1) xor 0x04C11DB7
                } else {
                    r shl 1
                }
            }
            this[i] = r
        }
    }

    fun oggCrc32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        if (offset < 0 || length <= 0 || offset + length > data.size) return 0
        if (nativeLibraryLoaded) {
            try {
                return nativeOggCrc32(data, offset, length)
            } catch (_: Throwable) {
                // Fall through to pure-Kotlin implementation
            }
        }
        return oggCrc32Kotlin(data, offset, length)
    }

    internal fun oggCrc32Kotlin(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        if (offset < 0 || length <= 0 || offset + length > data.size) return 0
        var crc = 0
        val end = offset + length
        for (i in offset until end) {
            val idx = ((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF
            crc = (crc shl 8) xor OGG_CRC_TABLE[idx]
        }
        return crc
    }

    fun xorByte(data: ByteArray, offset: Int, length: Int, xorKey: Int) {
        val key = xorKey and 0xFF
        if (key == 0 || offset < 0 || length <= 0 || offset + length > data.size) return
        if (nativeLibraryLoaded) {
            try {
                nativeXorByte(data, offset, length, key)
                return
            } catch (_: Throwable) {
                // Fall through to pure-Kotlin implementation
            }
        }
        xorByteKotlin(data, offset, length, key)
    }

    internal fun xorByteKotlin(data: ByteArray, offset: Int, length: Int, xorKey: Int) {
        val key = xorKey and 0xFF
        if (key == 0 || offset < 0 || length <= 0 || offset + length > data.size) return
        val end = offset + length
        for (i in offset until end) {
            data[i] = (data[i].toInt() xor key).toByte()
        }
    }

    fun decryptNgInPlace(
        data: ByteArray,
        offset: Int,
        length: Int,
        subKeysFlat: IntArray,
        tablesFlat: IntArray
    ) {
        if (offset < 0 || length < 16 || offset + length > data.size) return
        if (subKeysFlat.size < 17 * 4 || tablesFlat.size < 17 * 16 * 256) return
        if (nativeLibraryLoaded) {
            try {
                nativeDecryptNg(data, offset, length, subKeysFlat, tablesFlat)
                return
            } catch (_: Throwable) {
                // Fall through to pure-Kotlin implementation
            }
        }
        decryptNgInPlaceKotlin(data, offset, length, subKeysFlat, tablesFlat)
    }

    internal fun decryptNgInPlaceKotlin(
        data: ByteArray,
        offset: Int,
        length: Int,
        subKeysFlat: IntArray,
        tablesFlat: IntArray
    ) {
        if (offset < 0 || length < 16 || offset + length > data.size) return
        if (subKeysFlat.size < 17 * 4 || tablesFlat.size < 17 * 16 * 256) return
        val numBlocks = length / 16
        for (blk in 0 until numBlocks) {
            val base = offset + blk * 16
            var d0 = data[base].toInt() and 0xFF
            var d1 = data[base + 1].toInt() and 0xFF
            var d2 = data[base + 2].toInt() and 0xFF
            var d3 = data[base + 3].toInt() and 0xFF
            var d4 = data[base + 4].toInt() and 0xFF
            var d5 = data[base + 5].toInt() and 0xFF
            var d6 = data[base + 6].toInt() and 0xFF
            var d7 = data[base + 7].toInt() and 0xFF
            var d8 = data[base + 8].toInt() and 0xFF
            var d9 = data[base + 9].toInt() and 0xFF
            var d10 = data[base + 10].toInt() and 0xFF
            var d11 = data[base + 11].toInt() and 0xFF
            var d12 = data[base + 12].toInt() and 0xFF
            var d13 = data[base + 13].toInt() and 0xFF
            var d14 = data[base + 14].toInt() and 0xFF
            var d15 = data[base + 15].toInt() and 0xFF

            for (r in 0..1) {
                val rt = r * 16 * 256
                val rk = r * 4
                val x1 = tablesFlat[rt + 0 * 256 + d0] xor tablesFlat[rt + 1 * 256 + d1] xor
                    tablesFlat[rt + 2 * 256 + d2] xor tablesFlat[rt + 3 * 256 + d3] xor subKeysFlat[rk]
                val x2 = tablesFlat[rt + 4 * 256 + d4] xor tablesFlat[rt + 5 * 256 + d5] xor
                    tablesFlat[rt + 6 * 256 + d6] xor tablesFlat[rt + 7 * 256 + d7] xor subKeysFlat[rk + 1]
                val x3 = tablesFlat[rt + 8 * 256 + d8] xor tablesFlat[rt + 9 * 256 + d9] xor
                    tablesFlat[rt + 10 * 256 + d10] xor tablesFlat[rt + 11 * 256 + d11] xor subKeysFlat[rk + 2]
                val x4 = tablesFlat[rt + 12 * 256 + d12] xor tablesFlat[rt + 13 * 256 + d13] xor
                    tablesFlat[rt + 14 * 256 + d14] xor tablesFlat[rt + 15 * 256 + d15] xor subKeysFlat[rk + 3]

                d0 = x1 and 0xFF; d1 = (x1 ushr 8) and 0xFF; d2 = (x1 ushr 16) and 0xFF; d3 = (x1 ushr 24) and 0xFF
                d4 = x2 and 0xFF; d5 = (x2 ushr 8) and 0xFF; d6 = (x2 ushr 16) and 0xFF; d7 = (x2 ushr 24) and 0xFF
                d8 = x3 and 0xFF; d9 = (x3 ushr 8) and 0xFF; d10 = (x3 ushr 16) and 0xFF; d11 = (x3 ushr 24) and 0xFF
                d12 = x4 and 0xFF; d13 = (x4 ushr 8) and 0xFF; d14 = (x4 ushr 16) and 0xFF; d15 = (x4 ushr 24) and 0xFF
            }

            for (r in 2..15) {
                val rt = r * 16 * 256
                val rk = r * 4
                val x1 = tablesFlat[rt + 0 * 256 + d0] xor tablesFlat[rt + 7 * 256 + d7] xor
                    tablesFlat[rt + 10 * 256 + d10] xor tablesFlat[rt + 13 * 256 + d13] xor subKeysFlat[rk]
                val x2 = tablesFlat[rt + 1 * 256 + d1] xor tablesFlat[rt + 4 * 256 + d4] xor
                    tablesFlat[rt + 11 * 256 + d11] xor tablesFlat[rt + 14 * 256 + d14] xor subKeysFlat[rk + 1]
                val x3 = tablesFlat[rt + 2 * 256 + d2] xor tablesFlat[rt + 5 * 256 + d5] xor
                    tablesFlat[rt + 8 * 256 + d8] xor tablesFlat[rt + 15 * 256 + d15] xor subKeysFlat[rk + 2]
                val x4 = tablesFlat[rt + 3 * 256 + d3] xor tablesFlat[rt + 6 * 256 + d6] xor
                    tablesFlat[rt + 9 * 256 + d9] xor tablesFlat[rt + 12 * 256 + d12] xor subKeysFlat[rk + 3]

                d0 = x1 and 0xFF; d1 = (x1 ushr 8) and 0xFF; d2 = (x1 ushr 16) and 0xFF; d3 = (x1 ushr 24) and 0xFF
                d4 = x2 and 0xFF; d5 = (x2 ushr 8) and 0xFF; d6 = (x2 ushr 16) and 0xFF; d7 = (x2 ushr 24) and 0xFF
                d8 = x3 and 0xFF; d9 = (x3 ushr 8) and 0xFF; d10 = (x3 ushr 16) and 0xFF; d11 = (x3 ushr 24) and 0xFF
                d12 = x4 and 0xFF; d13 = (x4 ushr 8) and 0xFF; d14 = (x4 ushr 16) and 0xFF; d15 = (x4 ushr 24) and 0xFF
            }

            val rt16 = 16 * 16 * 256
            val rk16 = 16 * 4
            val x1 = tablesFlat[rt16 + 0 * 256 + d0] xor tablesFlat[rt16 + 1 * 256 + d1] xor
                tablesFlat[rt16 + 2 * 256 + d2] xor tablesFlat[rt16 + 3 * 256 + d3] xor subKeysFlat[rk16]
            val x2 = tablesFlat[rt16 + 4 * 256 + d4] xor tablesFlat[rt16 + 5 * 256 + d5] xor
                tablesFlat[rt16 + 6 * 256 + d6] xor tablesFlat[rt16 + 7 * 256 + d7] xor subKeysFlat[rk16 + 1]
            val x3 = tablesFlat[rt16 + 8 * 256 + d8] xor tablesFlat[rt16 + 9 * 256 + d9] xor
                tablesFlat[rt16 + 10 * 256 + d10] xor tablesFlat[rt16 + 11 * 256 + d11] xor subKeysFlat[rk16 + 2]
            val x4 = tablesFlat[rt16 + 12 * 256 + d12] xor tablesFlat[rt16 + 13 * 256 + d13] xor
                tablesFlat[rt16 + 14 * 256 + d14] xor tablesFlat[rt16 + 15 * 256 + d15] xor subKeysFlat[rk16 + 3]

            data[base] = (x1 and 0xFF).toByte()
            data[base + 1] = ((x1 ushr 8) and 0xFF).toByte()
            data[base + 2] = ((x1 ushr 16) and 0xFF).toByte()
            data[base + 3] = ((x1 ushr 24) and 0xFF).toByte()
            data[base + 4] = (x2 and 0xFF).toByte()
            data[base + 5] = ((x2 ushr 8) and 0xFF).toByte()
            data[base + 6] = ((x2 ushr 16) and 0xFF).toByte()
            data[base + 7] = ((x2 ushr 24) and 0xFF).toByte()
            data[base + 8] = (x3 and 0xFF).toByte()
            data[base + 9] = ((x3 ushr 8) and 0xFF).toByte()
            data[base + 10] = ((x3 ushr 16) and 0xFF).toByte()
            data[base + 11] = ((x3 ushr 24) and 0xFF).toByte()
            data[base + 12] = (x4 and 0xFF).toByte()
            data[base + 13] = ((x4 ushr 8) and 0xFF).toByte()
            data[base + 14] = ((x4 ushr 16) and 0xFF).toByte()
            data[base + 15] = ((x4 ushr 24) and 0xFF).toByte()
        }
    }

    fun decryptAesEcb16InPlace(data: ByteArray, offset: Int, length: Int, key32: ByteArray) {
        if (offset < 0 || length < 16 || offset + length > data.size || key32.size < 32) return
        if (nativeLibraryLoaded) {
            try {
                nativeDecryptAesEcb16(data, offset, length, key32)
                return
            } catch (_: Throwable) {
                // Fall through to pure-Kotlin JCA implementation
            }
        }
        decryptAesEcb16InPlaceKotlin(data, offset, length, key32)
    }

    internal fun decryptAesEcb16InPlaceKotlin(data: ByteArray, offset: Int, length: Int, key32: ByteArray) {
        if (offset < 0 || length < 16 || offset + length > data.size || key32.size < 32) return
        val aligned = length - (length % 16)
        if (aligned <= 0) return
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        val keySlice = if (key32.size == 32) key32 else key32.copyOf(32)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keySlice, "AES"))
        var buf = data.copyOfRange(offset, offset + aligned)
        for (round in 0 until 16) {
            buf = cipher.doFinal(buf)
        }
        System.arraycopy(buf, 0, data, offset, aligned)
    }
}
