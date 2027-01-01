package com.sc.gtradio.media.rpf9

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.documentfile.provider.DocumentFile
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.FileUtils.listSimpleFiles
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.common.SimpleFileInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater

/**
 * Clean-room, extract-once texture archive (`RDS5` / `ETPF`) icon loader and persistent PNG cache
 * for gen4-rpf9 series archives.
 *
 * Workflow:
 * - Reads only the `RDS5` chunk table, `ETPF` descriptor/hash index, and the ~32 needed pure-zlib
 *   (`codec == 0x20`) channel icon chunks via `FileChannel` (zero full-file reads).
 * - Deswizzles 4 KiB micro-tiled BC1 (8 B/block) and BC3/BC7 (16 B/block) surfaces using verified
 *   zero-XOR bit permutations, decodes blocks to ARGB_8888 via native `libgtradio_at3.so`, and
 *   saves lossless PNGs under `filesDir/rpf9_icons_<archiveId>/`.
 * - Optionally ingests user-supplied PNG/WebP/JPG overrides placed in an `icons/` folder next to
 *   `audio.rpf`.
 * - Once cached on internal storage, the source `.ttpf` archive can be deleted completely while
 *   all icons continue resolving via O(1) in-memory map lookups.
 */
object Rpf9TtpfIconLoader {

    const val MAGIC_RDS5 = 0x35534452 // "RDS5" LE
    const val MAGIC_ETPF = 0x46505445 // "ETPF" LE
    const val CODEC_STORED = 0x00
    const val CODEC_ZLIB = 0x20

    const val DXGI_BC1_UNORM = 71
    const val DXGI_BC1_UNORM_SRGB = 72
    const val DXGI_BC3_UNORM = 77
    const val DXGI_BC3_UNORM_SRGB = 78
    const val DXGI_BC7_UNORM = 98
    const val DXGI_BC7_UNORM_SRGB = 99

    const val TILE_MODE_4KB = 1

    private const val CACHE_DIR_PREFIX = "rpf9_icons_"
    private const val MANIFEST_FILE_NAME = "manifest.tsv"
    private const val MAX_ICON_DIM = 1024
    private const val MAX_CHUNK_BYTES = 8 * 1024 * 1024

    private val nativeLoaded: Boolean by lazy {
        try {
            System.loadLibrary("gtradio_at3")
            true
        } catch (t: Throwable) {
            GTRadioLogger.log("[RPF9-ICON] Native BC decoder library unavailable", t)
            false
        }
    }

    @JvmStatic
    private external fun nativeDecodeBcBlocksToArgb(
        linearBlocks: ByteArray,
        width: Int,
        height: Int,
        dxgiFormat: Int
    ): IntArray?

    /**
     * Decodes linearly ordered BC1 (DXGI 71/72), BC3 (DXGI 77/78), or BC7 (DXGI 98/99) blocks
     * into Android `Bitmap.Config.ARGB_8888` packed `0xAARRGGBB` pixel ints via native code.
     */
    fun decodeBcBlocksToArgb(
        linearBlocks: ByteArray,
        width: Int,
        height: Int,
        dxgiFormat: Int
    ): IntArray? {
        if (!nativeLoaded) return null
        return nativeDecodeBcBlocksToArgb(linearBlocks, width, height, dxgiFormat)
    }

    data class Rds5Chunk(
        val index: Int,
        val codec: Int,
        val physOff: Long,
        val compSize: Int,
        val vpage: Int,
        val tailPad: Int
    )

    data class EtpfTexture(
        val index: Int,
        val hash: Long,
        val width: Int,
        val height: Int,
        val dxgiFormat: Int,
        val tileMode: Int,
        val vpage: Int
    )

    data class ParsedTtpfIndex(
        val chunks: List<Rds5Chunk>,
        val textures: List<EtpfTexture>,
        val sortedHashes: LongArray
    )

    sealed class ExtractSurfaceResult {
        data class Decoded(val texture: EtpfTexture, val linearBlocks: ByteArray) : ExtractSurfaceResult()
        data class SkippedNonZlib(val textureId: String, val texIndex: Int, val codec: Int, val compSize: Int) : ExtractSurfaceResult()
        data class UnsupportedFormat(val textureId: String, val dxgiFormat: Int, val tileMode: Int) : ExtractSurfaceResult()
        object NotFound : ExtractSurfaceResult()
    }

    // Per-archive O(1) lookup tables hydrated on background IO; read lock-free on any thread.
    private val archiveIconMaps = ConcurrentHashMap<String, Map<String, File>>()
    private val archiveLocks = ConcurrentHashMap<String, Any>()

    // ── MurmurHash3_x64_128 (h1, seed = 0) ──

    fun murmurHash3X64_128H1(ascii: String, seed: Long = 0L): Long =
        murmurHash3X64_128H1(ascii.toByteArray(StandardCharsets.US_ASCII), seed)

    fun murmurHash3X64_128H1(data: ByteArray, seed: Long = 0L): Long {
        val c1 = -0x783c846eeebdac2bL // 0x87c37b91114253d5u
        val c2 = 0x4cf5ad432745937fL
        var h1 = seed
        var h2 = seed
        val len = data.size
        val nblocks = len ushr 4

        var i = 0
        while (i < nblocks) {
            val base = i shl 4
            var k1 = readLongLe(data, base)
            var k2 = readLongLe(data, base + 8)

            k1 *= c1
            k1 = java.lang.Long.rotateLeft(k1, 31)
            k1 *= c2
            h1 = h1 xor k1
            h1 = java.lang.Long.rotateLeft(h1, 27)
            h1 += h2
            h1 = h1 * 5L + 0x52dce729L

            k2 *= c2
            k2 = java.lang.Long.rotateLeft(k2, 33)
            k2 *= c1
            h2 = h2 xor k2
            h2 = java.lang.Long.rotateLeft(h2, 31)
            h2 += h1
            h2 = h2 * 5L + 0x38495ab5L
            i++
        }

        val tailStart = nblocks shl 4
        val tailLen = len - tailStart
        var k1 = 0L
        var k2 = 0L
        for (idx in tailLen - 1 downTo 0) {
            val b = data[tailStart + idx].toLong() and 0xFFL
            if (idx >= 8) {
                k2 = (k2 shl 8) or b
            } else {
                k1 = (k1 shl 8) or b
            }
        }
        if (tailLen > 8) {
            k2 *= c2
            k2 = java.lang.Long.rotateLeft(k2, 33)
            k2 *= c1
            h2 = h2 xor k2
        }
        if (tailLen > 0) {
            k1 *= c1
            k1 = java.lang.Long.rotateLeft(k1, 31)
            k1 *= c2
            h1 = h1 xor k1
        }

        val lenL = len.toLong()
        h1 = h1 xor lenL
        h2 = h2 xor lenL
        h1 += h2
        h2 += h1
        h1 = fmix64(h1)
        h2 = fmix64(h2)
        h1 += h2
        return h1
    }

    private fun fmix64(kIn: Long): Long {
        var k = kIn
        k = k xor (k ushr 33)
        k *= -0xae502812aa7333L // 0xff51afd7ed558ccdu
        k = k xor (k ushr 33)
        k *= -0x3b314601e57a13adL // 0xc4ceb9fe1a85ec53u
        k = k xor (k ushr 33)
        return k
    }

    private fun readLongLe(buf: ByteArray, off: Int): Long {
        return (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24) or
            ((buf[off + 4].toLong() and 0xFFL) shl 32) or
            ((buf[off + 5].toLong() and 0xFFL) shl 40) or
            ((buf[off + 6].toLong() and 0xFFL) shl 48) or
            ((buf[off + 7].toLong() and 0xFFL) shl 56)
    }

    fun unsignedCompareLong(a: Long, b: Long): Int =
        (a xor Long.MIN_VALUE).compareTo(b xor Long.MIN_VALUE)

    fun binarySearchUnsignedHash(sortedHashes: LongArray, targetHash: Long): Int {
        var lo = 0
        var hi = sortedHashes.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = unsignedCompareLong(sortedHashes[mid], targetHash)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    // ── Verified 4 KiB Micro-Tile Zero-XOR Deswizzle (SW_4KB_S) ──

    /**
     * Deswizzles a 4 KiB micro-tiled (`tileMode == 1`) BC1 surface (8 B/block, 32x16 block tiles).
     * Within-tile bit order (LSB -> MSB): `x0, y0, y1, x1, x2, y2, x3, y3, x4`.
     */
    fun deswizzleBc1Sw4kb(raw: ByteArray, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0 || (width and 3) != 0 || (height and 3) != 0) return null
        val bw = width ushr 2
        val bh = height ushr 2
        if ((bw and 31) != 0 || (bh and 15) != 0) return null
        val expectedBytes = bw * bh * 8
        if (raw.size < expectedBytes) return null

        val out = ByteArray(expectedBytes)
        val tilesX = bw ushr 5
        for (by in 0 until bh) {
            val ty = by ushr 4
            val yIn = ((by and 1) shl 1) or ((by and 2) shl 1) or ((by and 4) shl 3) or ((by and 8) shl 4)
            for (bx in 0 until bw) {
                val tx = bx ushr 5
                val xIn = (bx and 1) or ((bx and 2) shl 2) or ((bx and 4) shl 2) or ((bx and 8) shl 3) or ((bx and 16) shl 4)
                val tileIdx = ty * tilesX + tx
                val srcBlock = (tileIdx shl 9) or xIn or yIn
                val dstBlock = by * bw + bx
                System.arraycopy(raw, srcBlock shl 3, out, dstBlock shl 3, 8)
            }
        }
        return out
    }

    /**
     * Deswizzles a 4 KiB micro-tiled (`tileMode == 1`) BC7 or BC3 surface (16 B/block, 16x16 block tiles).
     * Within-tile bit order (LSB -> MSB): `y0, y1, x0, x1, y2, x2, y3, x3`.
     */
    fun deswizzle16ByteSw4kb(raw: ByteArray, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0 || (width and 3) != 0 || (height and 3) != 0) return null
        val bw = width ushr 2
        val bh = height ushr 2
        if ((bw and 15) != 0 || (bh and 15) != 0) return null
        val expectedBytes = bw * bh * 16
        if (raw.size < expectedBytes) return null

        val out = ByteArray(expectedBytes)
        val tilesX = bw ushr 4
        for (by in 0 until bh) {
            val ty = by ushr 4
            val yIn = (by and 3) or ((by and 4) shl 2) or ((by and 8) shl 3)
            for (bx in 0 until bw) {
                val tx = bx ushr 4
                val xIn = ((bx and 3) shl 2) or ((bx and 4) shl 3) or ((bx and 8) shl 4)
                val tileIdx = ty * tilesX + tx
                val srcBlock = (tileIdx shl 8) or xIn or yIn
                val dstBlock = by * bw + bx
                System.arraycopy(raw, srcBlock shl 4, out, dstBlock shl 4, 16)
            }
        }
        return out
    }

    fun blockBytesForDxgi(dxgiFormat: Int): Int = when (dxgiFormat) {
        DXGI_BC1_UNORM, DXGI_BC1_UNORM_SRGB -> 8
        DXGI_BC3_UNORM, DXGI_BC3_UNORM_SRGB,
        DXGI_BC7_UNORM, DXGI_BC7_UNORM_SRGB -> 16
        else -> 0
    }

    fun deswizzleSurface(
        raw: ByteArray,
        width: Int,
        height: Int,
        dxgiFormat: Int,
        tileMode: Int
    ): ByteArray? {
        if (tileMode != TILE_MODE_4KB) return null
        return when (blockBytesForDxgi(dxgiFormat)) {
            8 -> deswizzleBc1Sw4kb(raw, width, height)
            16 -> deswizzle16ByteSw4kb(raw, width, height)
            else -> null
        }
    }

    // ── RDS5 + ETPF Binary Container Parser ──

    fun parseTtpfIndex(channel: FileChannel): ParsedTtpfIndex? {
        val fileSize = channel.size()
        if (fileSize < 64L) return null

        val hdrBytes = readExact(channel, 0L, 24) ?: return null
        val hdr = ByteBuffer.wrap(hdrBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (hdr.getInt(0) != MAGIC_RDS5) return null

        val numChunks = hdr.getInt(4)
        val etpfOffShr8 = hdr.getInt(16).toLong() and 0xFFFFFFFFL
        val etpfOff = etpfOffShr8 shl 8
        if (numChunks <= 1 || numChunks > 1_000_000) return null
        if (etpfOff < 24L || etpfOff + 16L > fileSize) return null

        val tocByteLen = numChunks * 8
        if (24L + tocByteLen.toLong() > fileSize) return null
        val tocBytes = readExact(channel, 24L, tocByteLen) ?: return null
        val toc = ByteBuffer.wrap(tocBytes).order(ByteOrder.LITTLE_ENDIAN)

        // Exclude trailing all-zero sentinel row if present
        var effectiveRows = numChunks
        while (effectiveRows > 1) {
            val lastOff = (effectiveRows - 1) * 8
            if (toc.getInt(lastOff) == 0 && toc.getInt(lastOff + 4) == 0) {
                effectiveRows--
            } else {
                break
            }
        }
        if (effectiveRows <= 1) return null

        val chunks = ArrayList<Rds5Chunk>(effectiveRows - 1)
        for (i in 0 until effectiveRows - 1) {
            val w0 = toc.getInt(i * 8)
            val w1 = toc.getInt(i * 8 + 4)
            val nextW0 = toc.getInt((i + 1) * 8)

            val physOff = (w0.toLong() and 0x3FFFFFFL) shl 8
            val nextPhys = (nextW0.toLong() and 0x3FFFFFFL) shl 8
            val codec = (w0 ushr 24) and 0x3C
            val vpage = ((w1 and 0xFFFFF) shl 2) or (w0 ushr 30)
            val tailPad = w1 ushr 20
            val rawSpan = nextPhys - physOff
            if (rawSpan < 0L || tailPad.toLong() > rawSpan || nextPhys > fileSize) continue
            val compSize = (rawSpan - tailPad.toLong()).toInt()
            chunks.add(
                Rds5Chunk(
                    index = i,
                    codec = codec,
                    physOff = physOff,
                    compSize = compSize,
                    vpage = vpage,
                    tailPad = tailPad
                )
            )
        }
        if (chunks.isEmpty()) return null

        val etpfHdrBytes = readExact(channel, etpfOff, 16) ?: return null
        val etpfHdr = ByteBuffer.wrap(etpfHdrBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (etpfHdr.getInt(0) != MAGIC_ETPF) return null
        val texCount = etpfHdr.getInt(8)
        if (texCount <= 0 || texCount > 500_000) return null

        val descBytesLen = texCount * 16
        val hashBytesLen = texCount * 8
        val tableTotal = descBytesLen.toLong() + hashBytesLen.toLong()
        if (etpfOff + 16L + tableTotal > fileSize) return null

        val descBytes = readExact(channel, etpfOff + 16L, descBytesLen) ?: return null
        val hashBytes = readExact(channel, etpfOff + 16L + descBytesLen.toLong(), hashBytesLen) ?: return null
        val descBb = ByteBuffer.wrap(descBytes).order(ByteOrder.LITTLE_ENDIAN)
        val hashBb = ByteBuffer.wrap(hashBytes).order(ByteOrder.LITTLE_ENDIAN)

        val textures = ArrayList<EtpfTexture>(texCount)
        val sortedHashes = LongArray(texCount)
        for (i in 0 until texCount) {
            val d0 = descBb.getInt(i * 16)
            val d1 = descBb.getInt(i * 16 + 4)
            val d2 = descBb.getInt(i * 16 + 8)
            val h = hashBb.getLong(i * 8)
            sortedHashes[i] = h
            textures.add(
                EtpfTexture(
                    index = i,
                    hash = h,
                    width = (d0 and 0x3FFF) + 1,
                    height = ((d0 ushr 14) and 0x3FFF) + 1,
                    dxgiFormat = (d1 and 0x3FF) ushr 3,
                    tileMode = (d1 ushr 24) and 0xF,
                    vpage = d2 and 0xFFFFF
                )
            )
        }

        return ParsedTtpfIndex(
            chunks = chunks,
            textures = textures,
            sortedHashes = sortedHashes
        )
    }

    fun findChunkForVpage(chunks: List<Rds5Chunk>, targetVpage: Int): Rds5Chunk? {
        if (chunks.isEmpty()) return null
        var lo = 0
        var hi = chunks.size - 1
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val vp = chunks[mid].vpage
            if (vp <= targetVpage) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return if (best >= 0) chunks[best] else null
    }

    fun extractLinearBcSurface(
        channel: FileChannel,
        index: ParsedTtpfIndex,
        textureId: String
    ): ExtractSurfaceResult {
        val targetHash = murmurHash3X64_128H1(textureId)
        val texIdx = binarySearchUnsignedHash(index.sortedHashes, targetHash)
        if (texIdx < 0) return ExtractSurfaceResult.NotFound

        val tex = index.textures[texIdx]
        val bpb = blockBytesForDxgi(tex.dxgiFormat)
        if (bpb == 0 || tex.tileMode != TILE_MODE_4KB ||
            tex.width <= 0 || tex.height <= 0 ||
            tex.width > MAX_ICON_DIM || tex.height > MAX_ICON_DIM
        ) {
            return ExtractSurfaceResult.UnsupportedFormat(textureId, tex.dxgiFormat, tex.tileMode)
        }

        val chunk = findChunkForVpage(index.chunks, tex.vpage) ?: return ExtractSurfaceResult.NotFound
        if (chunk.codec != CODEC_ZLIB && chunk.codec != CODEC_STORED) {
            return ExtractSurfaceResult.SkippedNonZlib(textureId, tex.index, chunk.codec, chunk.compSize)
        }
        if (chunk.compSize <= 0 || chunk.compSize > MAX_CHUNK_BYTES) {
            return ExtractSurfaceResult.NotFound
        }

        val payload = readExact(channel, chunk.physOff, chunk.compSize) ?: return ExtractSurfaceResult.NotFound
        val decompressed = if (chunk.codec == CODEC_ZLIB) {
            inflateZlib(payload) ?: return ExtractSurfaceResult.NotFound
        } else {
            payload
        }

        val expectedSurfaceBytes = (tex.width ushr 2) * (tex.height ushr 2) * bpb
        val pageOffsetBytes = (tex.vpage - chunk.vpage) shl 12
        if (pageOffsetBytes < 0 || pageOffsetBytes + expectedSurfaceBytes > decompressed.size) {
            return ExtractSurfaceResult.NotFound
        }

        val surfaceRaw = if (pageOffsetBytes == 0 && decompressed.size == expectedSurfaceBytes) {
            decompressed
        } else {
            decompressed.copyOfRange(pageOffsetBytes, pageOffsetBytes + expectedSurfaceBytes)
        }

        val linear = deswizzleSurface(surfaceRaw, tex.width, tex.height, tex.dxgiFormat, tex.tileMode)
            ?: return ExtractSurfaceResult.UnsupportedFormat(textureId, tex.dxgiFormat, tex.tileMode)

        return ExtractSurfaceResult.Decoded(tex, linear)
    }

    private fun readExact(channel: FileChannel, offset: Long, length: Int): ByteArray? {
        if (offset < 0L || length <= 0) return null
        val out = ByteArray(length)
        val bb = ByteBuffer.wrap(out)
        var pos = offset
        while (bb.hasRemaining()) {
            val n = channel.read(bb, pos)
            if (n <= 0) return null
            pos += n.toLong()
        }
        return out
    }

    private fun inflateZlib(compressed: ByteArray): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(compressed)
            val baos = ByteArrayOutputStream(maxOf(compressed.size * 2, 32_768))
            val tmp = ByteArray(16_384)
            while (!inflater.finished()) {
                val n = inflater.inflate(tmp)
                if (n > 0) {
                    baos.write(tmp, 0, n)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                } else {
                    break
                }
            }
            val result = baos.toByteArray()
            if (result.isEmpty()) null else result
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    // ── Extract-Once Cache & O(1) Lookup API ──

    fun getIconCacheDir(context: Context, archiveId: String): File =
        File(context.applicationContext.filesDir, "$CACHE_DIR_PREFIX$archiveId")

    /**
     * Checks whether [uri] begins with `RDS5` (`0x35534452` LE).
     */
    fun isRds5TtpfArchive(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                val hdr = ByteArray(4)
                ins.read(hdr) == 4 &&
                    hdr[0] == 'R'.code.toByte() &&
                    hdr[1] == 'D'.code.toByte() &&
                    hdr[2] == 'S'.code.toByte() &&
                    hdr[3] == '5'.code.toByte()
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Runs strictly on a background IO thread during RPF9 group setup/refresh:
     * 1. Hydrates any previously cached PNGs from `filesDir/rpf9_icons_<archiveId>/`.
     * 2. Ingests optional user-placed PNG/WebP/JPG overrides from an `icons/` subfolder next to `audio.rpf`.
     * 3. If a `.ttpf` (`RDS5`+`ETPF`) archive is present next to `audio.rpf` and any channel icon is
     *    not yet cached, extracts and caches all pure-zlib (`0x20`) channel icons as lossless PNGs.
     * 4. Persists `manifest.tsv` so warm boots work instantaneously even after `.ttpf` is deleted.
     */
    fun extractOrLoadIcons(
        context: Context,
        archiveId: String,
        folderFiles: Array<SimpleFileInfo>,
        index: Rpf9SeriesIndex,
        folderDoc: DocumentFile? = null
    ): Map<String, File> {
        val appCtx = context.applicationContext
        val lock = archiveLocks.computeIfAbsent(archiveId) { Any() }
        synchronized(lock) {
            val cacheDir = getIconCacheDir(appCtx, archiveId)
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }

            // Build dynamic channelId -> displayName list strictly from Rpf9SeriesIndex (zero hardcoded lists)
            val channelMappings = buildDynamicChannelMappings(index)

            // 1. Optional user-placed `icons/` subfolder next to `audio.rpf`
            val copiedOverrides = ingestOptionalUserIconsFolder(appCtx, folderFiles, folderDoc, cacheDir)

            // 2. Check which channel IDs are missing from cacheDir (skipping channels satisfied by a user override)
            val existingCanonicalStems = HashSet<String>()
            cacheDir.listFiles { f -> f.isFile && f.length() >= 64L && isSupportedImageName(f.name) }
                ?.forEach { f ->
                    val cs = canonicalChannelStem(f.name.substringBeforeLast('.'))
                    if (cs.isNotBlank()) existingCanonicalStems.add(cs)
                }
            val missingChannelIds = channelMappings.entries.mapNotNull { (cid, disp) ->
                val f = File(cacheDir, "$cid.png")
                if (f.isFile && f.length() >= 64L) return@mapNotNull null
                val cidCanon = canonicalChannelStem(cid)
                val dispCanon = canonicalChannelStem(disp)
                if ((cidCanon.isNotBlank() && cidCanon in existingCanonicalStems) ||
                    (dispCanon.isNotBlank() && dispCanon in existingCanonicalStems)
                ) {
                    return@mapNotNull null
                }
                cid
            }

            // 3. Extract missing icons from ttdb_ui.ttpf (or any RDS5 *.ttpf) if present
            var extractedCount = 0
            var skippedNonZlib = 0
            if (missingChannelIds.isNotEmpty()) {
                val ttpfFile = findTtpfFile(appCtx, folderFiles)
                if (ttpfFile != null) {
                    val t0 = SystemClock.uptimeMillis()
                    try {
                        appCtx.contentResolver.openFileDescriptor(ttpfFile.uri, "r")?.use { pfd ->
                            FileInputStream(pfd.fileDescriptor).use { fis ->
                                val parsed = parseTtpfIndex(fis.channel)
                                if (parsed != null) {
                                    for (cid in missingChannelIds) {
                                        when (val res = extractLinearBcSurface(fis.channel, parsed, cid)) {
                                            is ExtractSurfaceResult.Decoded -> {
                                                val argb = decodeBcBlocksToArgb(
                                                    linearBlocks = res.linearBlocks,
                                                    width = res.texture.width,
                                                    height = res.texture.height,
                                                    dxgiFormat = res.texture.dxgiFormat
                                                )
                                                if (argb != null && saveArgbAsPng(
                                                        argb = argb,
                                                        width = res.texture.width,
                                                        height = res.texture.height,
                                                        destFile = File(cacheDir, "$cid.png")
                                                    )
                                                ) {
                                                    extractedCount++
                                                }
                                            }
                                            is ExtractSurfaceResult.SkippedNonZlib -> {
                                                skippedNonZlib++
                                                GTRadioLogger.log(
                                                    "[RPF9-ICON] Skipping non-zlib icon '${res.textureId}' " +
                                                        "(idx=${res.texIndex}, codec=0x${res.codec.toString(16)}, ${res.compSize} B)"
                                                )
                                            }
                                            else -> Unit
                                        }
                                    }
                                }
                            }
                        }
                        if (extractedCount > 0 || skippedNonZlib > 0) {
                            val elapsedMs = SystemClock.uptimeMillis() - t0
                            GTRadioLogger.log(
                                "[RPF9-ICON] Extracted $extractedCount icon(s) (skipped $skippedNonZlib non-zlib, " +
                                    "ingested $copiedOverrides override(s)) from '${ttpfFile.name}' in ${elapsedMs}ms"
                            )
                        }
                    } catch (e: Exception) {
                        GTRadioLogger.log("[RPF9-ICON] Error extracting icons from '${ttpfFile.name}'", e)
                    }
                } else if (copiedOverrides > 0) {
                    GTRadioLogger.log("[RPF9-ICON] Ingested $copiedOverrides icon override(s) from icons/ folder")
                }
            }

            // 4. Persist/merge manifest.tsv so warm boot resolves display names with zero archive IO
            val existingManifest = readManifest(cacheDir)
            val mergedManifest = LinkedHashMap<String, String>(existingManifest)
            for ((cid, disp) in channelMappings) {
                if (disp.isNotBlank()) {
                    mergedManifest[cid] = disp
                } else {
                    mergedManifest.putIfAbsent(cid, "")
                }
            }
            if (mergedManifest.isNotEmpty()) {
                writeManifest(cacheDir, mergedManifest)
            }

            val map = buildLookupMapFromCacheDir(cacheDir, mergedManifest)
            archiveIconMaps[archiveId] = map
            return map
        }
    }

    /**
     * Warm-boot fast path: loads the O(1) lookup map solely from `filesDir/rpf9_icons_<archiveId>/`.
     * Works completely offline even after `ttdb_ui.ttpf` has been deleted by the user.
     */
    fun loadCachedIconsOnly(context: Context, archiveId: String): Map<String, File> {
        archiveIconMaps[archiveId]?.let { return it }
        val appCtx = context.applicationContext
        val lock = archiveLocks.computeIfAbsent(archiveId) { Any() }
        synchronized(lock) {
            archiveIconMaps[archiveId]?.let { return it }
            val cacheDir = getIconCacheDir(appCtx, archiveId)
            val map = loadCachedIconsFromDir(cacheDir)
            archiveIconMaps[archiveId] = map
            return map
        }
    }

    /**
     * Pure JVM-testable helper that builds a lookup map from an arbitrary icon cache directory
     * without requiring an Android `Context` or `.ttpf` archive.
     */
    fun loadCachedIconsFromDir(cacheDir: File): Map<String, File> {
        if (!cacheDir.isDirectory) return emptyMap()
        val manifest = readManifest(cacheDir)
        return buildLookupMapFromCacheDir(cacheDir, manifest)
    }

    /**
     * Authoritative guard determining whether a series/station belongs to `gen4_rpf9`.
     * Prevents Gen4 `rpf9_icons_*` cached artwork from ever leaking onto Gen1/Gen2/Gen3 stations
     * that share identical station names.
     */
    fun isGen4Rpf9Series(
        seriesSubEra: String? = null,
        seriesFormat: String? = null,
        mediaId: String? = null,
        seriesName: String? = null
    ): Boolean {
        val sub = seriesSubEra?.trim().orEmpty()
        if (sub.isNotEmpty()) {
            return sub.equals("gen4_rpf9", ignoreCase = true)
        }
        val fmt = seriesFormat?.trim().orEmpty()
        if (fmt.isNotEmpty()) {
            return fmt.equals("rpf9", ignoreCase = true) || fmt.equals("gen4_rpf9", ignoreCase = true)
        }
        val mid = mediaId?.trim().orEmpty()
        if (mid.isNotEmpty()) {
            val lowerMid = mid.lowercase(Locale.ROOT)
            if (lowerMid.startsWith("rpf9_") ||
                lowerMid.startsWith("rpf9_mix|") ||
                lowerMid.startsWith("rpf9_ambient|") ||
                lowerMid.startsWith("tracklist_podcast::") ||
                lowerMid.startsWith("tracklist_pod_ep::") ||
                lowerMid.contains("::rpf9_")
            ) {
                return true
            }
            if (lowerMid.contains("#sa_raw#") ||
                lowerMid.startsWith("gen1_") ||
                lowerMid.startsWith("rpf3_") ||
                lowerMid.startsWith("rpf7_")
            ) {
                return false
            }
        }
        val sName = seriesName?.trim().orEmpty()
        if (sName.isNotEmpty()) {
            val tokens = NON_ALNUM_SPLIT_REGEX.split(sName.lowercase(Locale.ROOT)).filter { it.isNotEmpty() }
            if (tokens.any { it == "rpf9" || it == "gen4" }) {
                return true
            }
        }
        return false
    }

    /**
     * Pure JVM-testable scoped icon lookup. Strictly returns `null` for non-`gen4_rpf9` series
     * even when a station shares an identical name with a cached Gen4 station.
     */
    fun resolveScopedCachedIconFile(
        seriesSubEra: String? = null,
        seriesFormat: String? = null,
        mediaId: String? = null,
        seriesName: String? = null,
        archiveId: String? = null,
        vararg keys: String?
    ): File? {
        if (!isGen4Rpf9Series(seriesSubEra, seriesFormat, mediaId, seriesName)) {
            return null
        }
        if (!archiveId.isNullOrBlank()) {
            val map = archiveIconMaps[archiveId] ?: return null
            return resolveFromLookupMap(map, *keys)
        }
        if (archiveIconMaps.isEmpty()) return null
        for (map in archiveIconMaps.values) {
            val file = resolveFromLookupMap(map, *keys)
            if (file != null) return file
        }
        return null
    }

    /**
     * Scoped O(1) in-memory URI lookup (zero disk IO) locked strictly to `gen4_rpf9` series.
     */
    fun getScopedCachedIconUri(
        seriesSubEra: String? = null,
        seriesFormat: String? = null,
        mediaId: String? = null,
        seriesName: String? = null,
        archiveId: String? = null,
        vararg keys: String?
    ): Uri? {
        val file = resolveScopedCachedIconFile(
            seriesSubEra = seriesSubEra,
            seriesFormat = seriesFormat,
            mediaId = mediaId,
            seriesName = seriesName,
            archiveId = archiveId,
            keys = keys
        ) ?: return null
        return Uri.fromFile(file)
    }

    internal fun putArchiveMapForTest(archiveId: String, map: Map<String, File>) {
        archiveIconMaps[archiveId] = map
    }

    /**
     * O(1) in-memory lookup (zero disk IO). Returns `Uri.fromFile(...)` for a cached icon matching
     * any of the supplied [keys] (e.g., `channelId`, `displayName`, `stationLabel`), or `null`.
     */
    fun getCachedIconUri(archiveId: String?, vararg keys: String?): Uri? {
        if (archiveId.isNullOrBlank()) return null
        val map = archiveIconMaps[archiveId] ?: return null
        val file = resolveFromLookupMap(map, *keys) ?: return null
        return Uri.fromFile(file)
    }

    /**
     * O(1) in-memory lookup across any currently loaded RPF9 archive caches (zero disk IO).
     * Callers MUST verify `isGen4Rpf9Series(...)` or use [getScopedCachedIconUri] instead.
     */
    fun getCachedIconUriAnyArchive(vararg keys: String?): Uri? {
        if (archiveIconMaps.isEmpty()) return null
        for (map in archiveIconMaps.values) {
            val file = resolveFromLookupMap(map, *keys)
            if (file != null) return Uri.fromFile(file)
        }
        return null
    }

    fun resolveFromLookupMap(map: Map<String, File>, vararg keys: String?): File? {
        if (map.isEmpty()) return null
        // Pass 1: exact raw / lowercase / normalized / canonical stem match
        for (raw in keys) {
            if (raw.isNullOrBlank()) continue
            val trimmed = raw.trim()
            map[trimmed]?.let { return it }
            val lower = trimmed.lowercase(Locale.ROOT)
            map[lower]?.let { return it }
            val norm = DynamicThemeManager.normalizeStationKey(trimmed)
            if (norm.isNotBlank()) {
                map[norm]?.let { return it }
            }
            val canon = canonicalChannelStem(trimmed)
            if (canon.isNotBlank()) {
                map[canon]?.let { return it }
            }
        }
        // Pass 2: trailing-digit-stripped equality (e.g. "Emotion 98.3" <-> "radio_emotion")
        for (raw in keys) {
            if (raw.isNullOrBlank()) continue
            val norm = DynamicThemeManager.normalizeStationKey(raw)
            val normNoDigits = norm.replace(TRAILING_DIGITS_REGEX, "")
            if (normNoDigits.length >= 3) {
                for ((k, f) in map) {
                    val kNoDigits = k.replace(TRAILING_DIGITS_REGEX, "")
                    if (kNoDigits == normNoDigits) return f
                }
            }
        }
        // Pass 3: longest unambiguous substring match (e.g. "The Vault" <-> "the_vault_radio")
        var bestFile: File? = null
        var bestKeyLen = 0
        for (raw in keys) {
            if (raw.isNullOrBlank()) continue
            val norm = DynamicThemeManager.normalizeStationKey(raw)
            if (norm.length < 3) continue
            for ((k, f) in map) {
                if (k.length >= 4 && (norm.contains(k) || k.contains(norm))) {
                    if (k.length > bestKeyLen) {
                        bestKeyLen = k.length
                        bestFile = f
                    }
                }
            }
        }
        return bestFile
    }

    /**
     * Returns `(fileCount, totalBytes)` across all `filesDir/rpf9_icons_*` directories for
     * Diagnostic Report and Settings storage accounting.
     */
    fun getCacheStats(context: Context): Pair<Int, Long> {
        val root = context.applicationContext.filesDir ?: return Pair(0, 0L)
        return computeCacheStatsInRootDir(root)
    }

    /**
     * Pure JVM-testable helper summing cached icon files across all `rpf9_icons_*` directories
     * under [rootDir].
     */
    fun computeCacheStatsInRootDir(rootDir: File): Pair<Int, Long> {
        if (!rootDir.isDirectory) return Pair(0, 0L)
        val dirs = rootDir.listFiles { f -> f.isDirectory && f.name.startsWith(CACHE_DIR_PREFIX) }
            ?: return Pair(0, 0L)
        var count = 0
        var bytes = 0L
        for (d in dirs) {
            val files = d.listFiles() ?: continue
            for (f in files) {
                if (f.isFile && isSupportedImageName(f.name)) {
                    count++
                    bytes += f.length()
                }
            }
        }
        return Pair(count, bytes)
    }

    fun invalidateMemoryCache() {
        archiveIconMaps.clear()
    }

    /**
     * Automatically prunes orphaned `filesDir/rpf9_icons_*` directories whose archive IDs do not
     * belong to any currently active Gen4 group in [activeArchiveIds]. Never touches active
     * icon caches or unrelated files/directories in `filesDir`.
     */
    fun pruneOrphanedIconCaches(context: Context, activeArchiveIds: Set<String>): Int {
        val root = (context.applicationContext ?: context).filesDir ?: return 0
        val prunedIds = pruneOrphanedIconCachesInRootDirInternal(root, activeArchiveIds)
        for (id in prunedIds) {
            archiveIconMaps.remove(id)
        }
        if (prunedIds.isNotEmpty()) {
            GTRadioLogger.log(
                "[RPF9-ICON] Pruned ${prunedIds.size} orphaned icon cache dir(s): ${prunedIds.joinToString(", ")}"
            )
        }
        return prunedIds.size
    }

    /**
     * Pure JVM-testable orphaned `rpf9_icons_*` directory pruning helper.
     * Retains directories matching `rpf9_icons_<id>` for every non-blank `<id>` in
     * [activeArchiveIds], deletes stale `rpf9_icons_*` directories, and never touches any
     * unrelated directories or files in [rootDir].
     */
    fun pruneOrphanedIconCachesInRootDir(rootDir: File, activeArchiveIds: Set<String>): Int {
        return pruneOrphanedIconCachesInRootDirInternal(rootDir, activeArchiveIds).size
    }

    private fun pruneOrphanedIconCachesInRootDirInternal(
        rootDir: File,
        activeArchiveIds: Set<String>
    ): List<String> {
        if (!rootDir.isDirectory) return emptyList()
        val keepIds = activeArchiveIds.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val dirs = rootDir.listFiles { f -> f.isDirectory && f.name.startsWith(CACHE_DIR_PREFIX) }
            ?: return emptyList()
        val pruned = ArrayList<String>()
        for (dir in dirs) {
            val archiveId = dir.name.removePrefix(CACHE_DIR_PREFIX)
            if (archiveId !in keepIds) {
                if (dir.deleteRecursively()) {
                    pruned.add(archiveId)
                }
            }
        }
        return pruned
    }

    // ── Internal Helpers ──

    internal fun buildDynamicChannelMappings(index: Rpf9SeriesIndex): LinkedHashMap<String, String> {
        val mappings = LinkedHashMap<String, String>()

        // 1. Podcasts & mixes carry explicit channelId + displayName
        for (p in index.podcasts) {
            if (p.channelId.isNotBlank()) {
                mappings[p.channelId] = p.displayName
            }
        }
        for (m in index.mixes) {
            if (m.channelId.isNotBlank()) {
                mappings[m.channelId] = m.displayName
            }
        }

        // 2. Match every discovered roster ID against broadcast stations via hash or normalized key
        val stationByHash = HashMap<Int, Rpf9StationEntry>(index.stations.size * 2)
        val stationByNorm = HashMap<String, Rpf9StationEntry>(index.stations.size * 2)
        for (st in index.stations) {
            stationByHash[st.stationHash] = st
            stationByHash[st.displayNameHash] = st
            val norm = DynamicThemeManager.normalizeStationKey(st.displayName)
            if (norm.isNotBlank()) {
                stationByNorm[norm] = st
            }
        }

        for (cid in index.channelRosterIds) {
            if (cid.isBlank()) continue
            val existing = mappings[cid]
            if (!existing.isNullOrBlank()) continue

            val h = Rpf9TextTableParser.joaat(cid)
            val byHash = stationByHash[h]
            if (byHash != null) {
                mappings[cid] = byHash.displayName
                continue
            }

            val normCid = DynamicThemeManager.normalizeStationKey(cid)
            val byExactNorm = stationByNorm[normCid]
            if (byExactNorm != null) {
                mappings[cid] = byExactNorm.displayName
                continue
            }

            // Fallback: trailing-digit-stripped or substring match against stations
            val cidNoDigits = normCid.replace(TRAILING_DIGITS_REGEX, "")
            var matchedDisp: String? = null
            if (cidNoDigits.length >= 3) {
                for ((stNorm, st) in stationByNorm) {
                    val stNoDigits = stNorm.replace(TRAILING_DIGITS_REGEX, "")
                    if (stNoDigits == cidNoDigits ||
                        (stNorm.length >= 4 && (stNorm.contains(normCid) || normCid.contains(stNorm)))
                    ) {
                        matchedDisp = st.displayName
                        break
                    }
                }
            }
            mappings[cid] = matchedDisp ?: ""
        }

        return mappings
    }

    private fun findTtpfFile(context: Context, folderFiles: Array<SimpleFileInfo>): SimpleFileInfo? {
        val preferred = folderFiles.firstOrNull {
            !it.isDirectory && it.name.equals("ttdb_ui.ttpf", ignoreCase = true)
        }
        if (preferred != null && isRds5TtpfArchive(context, preferred.uri)) {
            return preferred
        }
        return folderFiles.firstOrNull {
            !it.isDirectory &&
                it.name.endsWith(".ttpf", ignoreCase = true) &&
                isRds5TtpfArchive(context, it.uri)
        }
    }

    private fun ingestOptionalUserIconsFolder(
        context: Context,
        folderFiles: Array<SimpleFileInfo>,
        folderDoc: DocumentFile?,
        cacheDir: File
    ): Int {
        val iconsFolder = folderFiles.firstOrNull {
            it.isDirectory && it.name.equals("icons", ignoreCase = true)
        } ?: return 0

        val children: Array<SimpleFileInfo> = try {
            if (iconsFolder.uri.scheme.equals("file", ignoreCase = true)) {
                val dir = File(iconsFolder.uri.path ?: return 0)
                dir.listFiles()?.map { f ->
                    SimpleFileInfo(Uri.fromFile(f), f.name, f.absolutePath, f.isDirectory)
                }?.toTypedArray() ?: emptyArray()
            } else {
                val childDoc = folderDoc?.findFile(iconsFolder.name)
                    ?: DocumentFile.fromTreeUri(context, iconsFolder.uri)
                childDoc?.listSimpleFiles(context) ?: emptyArray()
            }
        } catch (_: Exception) {
            return 0
        }
        if (children.isEmpty()) return 0

        var copied = 0
        for (child in children) {
            if (child.isDirectory || !isSupportedImageName(child.name)) continue
            val safeName = child.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            if (safeName.isBlank()) continue
            val dest = File(cacheDir, safeName)
            val tmp = File(cacheDir, "$safeName.tmp")
            try {
                context.contentResolver.openInputStream(child.uri)?.use { ins ->
                    FileOutputStream(tmp).use { outs ->
                        val buf = ByteArray(16_384)
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            outs.write(buf, 0, n)
                        }
                    }
                }
                if (tmp.isFile && tmp.length() >= 64L) {
                    if (!dest.exists() || dest.length() != tmp.length()) {
                        if (dest.exists()) dest.delete()
                        if (tmp.renameTo(dest)) {
                            copied++
                        } else {
                            tmp.delete()
                        }
                    } else {
                        tmp.delete()
                    }
                } else {
                    tmp.delete()
                }
            } catch (_: Exception) {
                tmp.delete()
            }
        }
        return copied
    }

    private fun saveArgbAsPng(argb: IntArray, width: Int, height: Int, destFile: File): Boolean {
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        var bmp: Bitmap? = null
        return try {
            bmp = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888)
            FileOutputStream(tmp).use { fos ->
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) {
                    return false
                }
            }
            if (tmp.length() < 64L) {
                tmp.delete()
                return false
            }
            if (destFile.exists()) destFile.delete()
            if (!tmp.renameTo(destFile)) {
                tmp.delete()
                return false
            }
            true
        } catch (e: Exception) {
            tmp.delete()
            GTRadioLogger.log("[RPF9-ICON] Failed writing PNG '${destFile.name}'", e)
            false
        } finally {
            bmp?.recycle()
        }
    }

    private fun buildLookupMapFromCacheDir(
        cacheDir: File,
        manifest: Map<String, String>
    ): Map<String, File> {
        val files = cacheDir.listFiles { f -> f.isFile && f.length() >= 64L && isSupportedImageName(f.name) }
            ?: return emptyMap()
        if (files.isEmpty()) return emptyMap()

        val map = HashMap<String, File>(files.size * 6)
        // Build reverse canonical-stem -> manifest pairs so any user override (e.g. `<name>_radio.png`
        // or `audio_mix_<name>.png`) automatically binds to all sibling channels sharing the same base stem.
        val manifestByCanon = HashMap<String, ArrayList<Pair<String, String>>>()
        for ((cid, disp) in manifest) {
            val c1 = canonicalChannelStem(cid)
            if (c1.isNotBlank()) manifestByCanon.getOrPut(c1) { ArrayList(2) }.add(cid to disp)
            val c2 = canonicalChannelStem(disp)
            if (c2.isNotBlank() && c2 != c1) manifestByCanon.getOrPut(c2) { ArrayList(2) }.add(cid to disp)
        }

        for (file in files) {
            val stem = file.name.substringBeforeLast('.')
            if (stem.isBlank()) continue
            val lowerStem = stem.lowercase(Locale.ROOT)
            map[stem] = file
            map[lowerStem] = file
            val normStem = DynamicThemeManager.normalizeStationKey(stem)
            if (normStem.isNotBlank()) {
                map[normStem] = file
            }
            val canonStem = canonicalChannelStem(stem)
            if (canonStem.isNotBlank()) {
                map.putIfAbsent(canonStem, file)
            }

            // Index direct manifest displayName mapped to this channelId
            val displayName = manifest[stem] ?: manifest[lowerStem]
            if (!displayName.isNullOrBlank()) {
                val lowerDisp = displayName.trim().lowercase(Locale.ROOT)
                map[displayName.trim()] = file
                map[lowerDisp] = file
                val normDisp = DynamicThemeManager.normalizeStationKey(displayName)
                if (normDisp.isNotBlank()) {
                    map[normDisp] = file
                }
                val canonDisp = canonicalChannelStem(displayName)
                if (canonDisp.isNotBlank()) {
                    map.putIfAbsent(canonDisp, file)
                }
            }
        }

        // Second pass: bind sibling manifest entries sharing a canonical base stem without overriding exact files
        for (file in files) {
            val stem = file.name.substringBeforeLast('.')
            if (stem.isBlank()) continue
            val canonStem = canonicalChannelStem(stem)
            val siblings = manifestByCanon[canonStem] ?: continue
            for ((cid, disp) in siblings) {
                map.putIfAbsent(cid, file)
                map.putIfAbsent(cid.lowercase(Locale.ROOT), file)
                val nCid = DynamicThemeManager.normalizeStationKey(cid)
                if (nCid.isNotBlank()) map.putIfAbsent(nCid, file)
                if (disp.isNotBlank()) {
                    val trimmed = disp.trim()
                    map.putIfAbsent(trimmed, file)
                    map.putIfAbsent(trimmed.lowercase(Locale.ROOT), file)
                    val nDisp = DynamicThemeManager.normalizeStationKey(trimmed)
                    if (nDisp.isNotBlank()) map.putIfAbsent(nDisp, file)
                }
            }
        }
        return map
    }

    /**
     * Strips channel-type prefixes (`radio_`, `audio_mix_`, `audio_podcast_`) and trailing broadcast
     * suffixes (`radio`, `fm`, `am`) so equivalent station & mix icon filenames share one canonical stem.
     */
    internal fun canonicalChannelStem(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        var s = raw.trim().lowercase(Locale.ROOT)
            .replace(IMAGE_EXT_REGEX, "")
        for (prefix in arrayOf("audio_podcast_", "audio_mix_", "radio_")) {
            if (s.startsWith(prefix)) {
                s = s.removePrefix(prefix)
                break
            }
        }
        var tokens = NON_ALNUM_SPLIT_REGEX.split(s).filter { it.isNotEmpty() }
        while (tokens.size > 1 && (tokens.last() == "radio" || tokens.last() == "fm" || tokens.last() == "am")) {
            tokens = tokens.dropLast(1)
        }
        return tokens.joinToString("")
    }

    private fun readManifest(cacheDir: File): Map<String, String> {
        val file = File(cacheDir, MANIFEST_FILE_NAME)
        if (!file.isFile) return emptyMap()
        val out = LinkedHashMap<String, String>()
        try {
            file.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isBlank()) continue
                    val idx = line.indexOf('\t')
                    if (idx <= 0) continue
                    val cid = line.substring(0, idx).trim()
                    val disp = line.substring(idx + 1).trim()
                    if (cid.isNotBlank()) {
                        out[cid] = disp
                    }
                }
            }
        } catch (_: Exception) {}
        return out
    }

    private fun writeManifest(cacheDir: File, manifest: Map<String, String>) {
        val target = File(cacheDir, MANIFEST_FILE_NAME)
        val tmp = File(cacheDir, "$MANIFEST_FILE_NAME.tmp")
        try {
            tmp.bufferedWriter(StandardCharsets.UTF_8).use { bw ->
                for ((cid, disp) in manifest) {
                    bw.write(cid)
                    bw.write('\t'.code)
                    bw.write(disp)
                    bw.newLine()
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (_: Exception) {
            tmp.delete()
        }
    }

    private fun isSupportedImageName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".png") || lower.endsWith(".webp") || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
    }

    private val TRAILING_DIGITS_REGEX = Regex("[0-9]+$")
    private val IMAGE_EXT_REGEX = Regex("\\.(png|jpg|jpeg|webp|bmp|gif|svg)$")
    private val NON_ALNUM_SPLIT_REGEX = Regex("[^a-z0-9]+")
}
