package com.sc.gtradio.media.rpf9

import android.content.Context
import android.net.Uri
import com.sc.gtradio.media.core.DjMarkerWindow
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Clean-room binary parser for gen4-rpf9 `ADAT` audio containers (`0x48` stream format,
 * `0xA3` seek table, `0xBD` track/DJ markers, and `0x55` Opus packet framing).
 *
 * CRITICAL UNIT RULE:
 * - `0x48` `totalInterleavedSamples` and `0xA3` `seekInterleavedSamples` count interleaved samples
 *   (`channels * frames`, i.e. 96,000/s for 48 kHz stereo and 48,000/s for 48 kHz mono).
 * - `0xBD` marker sample offsets and RFC 7845 Ogg Opus granule positions count 48 kHz PCM frames
 *   (`48,000/s`, 960 frames per 20 ms packet).
 */
object Rpf9AdatParser {

    const val MAGIC_ADAT = 0x54414441 // "ADAT" LE
    const val MAGIC_RPF9 = 0x52504639 // "9FPR" LE
    const val MAGIC_RPF7 = 0x52504637 // "7FPR" LE
    const val MAGIC_RPF3 = 0x52504633 // "3FPR" LE

    const val FLAG_HAS_CHUNK_INDICES = 0x00010000
    const val FLAG_IS_STREAMED = 0x00040000
    const val FLAG_HAS_EXTRA_TABLE = 0x00200000
    const val FLAG_HAS_PRE_U32 = 0x00400000

    const val CHUNK_TAG_STREAM_FORMAT = 0x48
    const val CHUNK_TAG_AUDIO_DATA = 0x55
    const val CHUNK_TAG_WAVE_FORMAT = 0x76
    const val CHUNK_TAG_SEEK_TABLE = 0xA3
    const val CHUNK_TAG_MARKERS = 0xBD

    const val CODEC_OPUS = 0x0B

    const val MARKER_TYPE_TRACKID = 0xA6D93246.toInt()
    const val MARKER_TYPE_DJ = 0x08DBA0F8

    // Verified lowercase JOAAT hashes of DJ cue values inside 0xBD
    const val DJ_VAL_INTRO_START = 0x449687BA
    const val DJ_VAL_INTRO_END = 0x2CC6E05E
    const val DJ_VAL_OUTRO_START = 0x7DCE9FA0
    const val DJ_VAL_OUTRO_END = 0x71D8DCAD

    const val PAGE_BLOCK_BYTES = 2048

    data class TrackIdMarker(
        val trackId: Int,
        val frameOffset: Long,
        val timeMs: Long
    )

    data class BankWaveHeader(
        val waveIndex: Int,
        val hash29: Int,
        val dataRelOffset: Int,
        val dataSize: Int,
        val totalFrames: Long,
        val sampleRate: Int,
        val channels: Int,
        val codec: Int
    )

    data class AdatSummary(
        val rpfIndex: Int,
        val rpfOffset: Long,
        val adatOffset: Long,
        val adatSize: Int,
        val flags: Int,
        val isStreamed: Boolean,
        val channels: Int,
        val sampleRate: Int,
        val codec: Int,
        val stemCount: Int,
        val totalFrames: Long,
        val durationMs: Double,
        val streamHashes29: IntArray,
        val dataChunkRelOffset: Int,
        val dataChunkSize: Int,
        val blockSize: Int,
        val blockCount: Int,
        val trackMarkers: List<TrackIdMarker>,
        val djWindow: DjMarkerWindow,
        val fileIndex: Int = 0,
        val bankWaves: List<BankWaveHeader> = emptyList()
    ) {
        val primaryStreamHash29: Int get() = streamHashes29.firstOrNull() ?: 0
    }

    data class AdatStreamHeader(
        val adatOffset: Long,
        val dataAbsOffset: Long,
        val dataSize: Int,
        val blockCount: Int,
        val blockSize: Int,
        val stemCount: Int,
        val sampleRate: Int,
        val channels: Int,
        val codec: Int,
        val totalInterleavedSamples: Long,
        val totalFrames: Long,
        val seekInterleaved: LongArray
    ) {
        val durationMs: Long
            get() = if (sampleRate > 0) (totalFrames * 1000L) / sampleRate.toLong() else 0L
    }

    /**
     * Reads [size] bytes from [channel] at absolute [offset], retrying partial reads until EOF.
     */
    @Throws(IOException::class)
    fun preadFully(channel: FileChannel, offset: Long, size: Int): ByteArray {
        val out = ByteArray(size)
        val bb = ByteBuffer.wrap(out)
        var pos = offset
        while (bb.hasRemaining()) {
            val r = channel.read(bb, pos)
            if (r <= 0) break
            pos += r
        }
        return if (bb.position() == size) out else out.copyOf(bb.position())
    }

    /**
     * Strict binary discriminator verifying that the container at [adatOffset] in [channel] is a
     * Gen4 Opus (`codec == 0x0B`) `ADAT` (`0x48` stream or `0x76` wave bank), rejecting legacy
     * RPF7 ADPCM (`0x04`), MP3 (`0x07`), PCM (`0x00`/`0x01`), or non-ADAT containers.
     */
    fun isGen4OpusAdat(channel: FileChannel, adatOffset: Long = 0L): Boolean {
        return try {
            val initial = preadFully(channel, adatOffset, 4096)
            if (initial.size < 16) return false
            val p0 = ByteBuffer.wrap(initial).order(ByteOrder.LITTLE_ENDIAN)
            if (p0.getInt(0) != MAGIC_ADAT) return false

            val flags = p0.getInt(4)
            val count = p0.getInt(8)
            val hdrSize = p0.getInt(12)
            if (count <= 0 || count > 100_000 || hdrSize < 16 || hdrSize > 16 * 1024 * 1024) return false

            val buf = if (hdrSize <= initial.size) {
                initial
            } else {
                val rest = preadFully(channel, adatOffset + initial.size, hdrSize - initial.size)
                if (rest.size < hdrSize - initial.size) return false
                ByteArray(hdrSize).also {
                    System.arraycopy(initial, 0, it, 0, initial.size)
                    System.arraycopy(rest, 0, it, initial.size, rest.size)
                }
            }

            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            var p = 16
            if ((flags and FLAG_HAS_PRE_U32) != 0) p += 4
            if ((flags and FLAG_HAS_CHUNK_INDICES) != 0) p += 2 * count
            if ((flags and FLAG_HAS_EXTRA_TABLE) != 0) p += 4 + 4 * count

            val siOff = p
            val chOff = siOff + 4 * count
            if (chOff > hdrSize) return false

            var totalChunks = 0
            for (i in 0 until count) {
                totalChunks += (bb.getInt(siOff + i * 4) ushr 29)
            }
            if (chOff + totalChunks * 8 != hdrSize) return false

            val isStreamed = (flags and FLAG_IS_STREAMED) != 0
            if (isStreamed) {
                var c48Off = -1; var c48Size = 0
                var hasData = false
                for (i in 0 until totalChunks) {
                    val q = bb.getLong(chOff + i * 8)
                    val cOff = (q and 0x0FFFFFFFL).toInt()
                    val cSz = ((q ushr 28) and 0x0FFFFFFFL).toInt()
                    when (((q ushr 56) and 0xFFL).toInt()) {
                        CHUNK_TAG_STREAM_FORMAT -> { c48Off = cOff; c48Size = cSz }
                        CHUNK_TAG_AUDIO_DATA -> if (cSz > 0) hasData = true
                    }
                }
                if (!hasData || c48Off < 0 || c48Size < 28) return false
                val c48 = if (c48Off + 28 <= buf.size) {
                    buf.copyOfRange(c48Off, c48Off + 28)
                } else {
                    preadFully(channel, adatOffset + c48Off.toLong(), 28)
                }
                if (c48.size < 28) return false
                val cb = ByteBuffer.wrap(c48).order(ByteOrder.LITTLE_ENDIAN)
                val hsr = cb.getInt(20)
                val ccl = cb.getInt(24)
                val sr = (hsr ushr 16) and 0xFFFF
                val codec = ccl and 0xFF
                val ch = (ccl ushr 8) and 0xFF
                codec == CODEC_OPUS && sr in 8_000..96_000 && ch in 1..8
            } else {
                var curChunk = 0
                for (i in 0 until count) {
                    val nch = bb.getInt(siOff + i * 4) ushr 29
                    var c76Off = -1; var c76Size = 0
                    var hasData = false
                    for (k in 0 until nch) {
                        val q = bb.getLong(chOff + curChunk * 8)
                        curChunk++
                        val cOff = (q and 0x0FFFFFFFL).toInt()
                        val cSz = ((q ushr 28) and 0x0FFFFFFFL).toInt()
                        when (((q ushr 56) and 0xFFL).toInt()) {
                            CHUNK_TAG_WAVE_FORMAT -> { c76Off = cOff; c76Size = cSz }
                            CHUNK_TAG_AUDIO_DATA -> if (cSz > 0) hasData = true
                        }
                    }
                    if (hasData && c76Off >= 0 && c76Size >= 30) {
                        val c76 = if (c76Off + 30 <= buf.size) {
                            buf.copyOfRange(c76Off, c76Off + 30)
                        } else {
                            preadFully(channel, adatOffset + c76Off.toLong(), 30)
                        }
                        if (c76.size >= 30) {
                            val fb = ByteBuffer.wrap(c76).order(ByteOrder.LITTLE_ENDIAN)
                            val sr = fb.getShort(8).toInt() and 0xFFFF
                            val codec = c76[0x1C].toInt() and 0xFF
                            val ch = c76[0x1D].toInt() and 0xFF
                            return codec == CODEC_OPUS && sr in 8_000..96_000 && ch in 1..8
                        }
                        return false
                    }
                }
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Convenience SAF wrapper for [isGen4OpusAdat]; opens and immediately closes a single FD.
     */
    fun isGen4OpusAdatUri(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    isGen4OpusAdat(fis.channel, 0L)
                }
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Fast-hop parser for a single `ADAT` header already loaded in [initialPage] (typically 4 KiB).
     * Never reads `0x55` audio payload; for banked (non-streamed) containers only computes `adatSize`
     * so the scanner can seek immediately to the next 4 KiB-aligned container.
     */
    @Throws(IOException::class)
    fun parseHeaderForScan(
        channel: FileChannel,
        adatOffset: Long,
        initialPage: ByteArray,
        rpfIndex: Int,
        rpfOffset: Long,
        bytesReadCounter: LongArray? = null,
        fileIndex: Int = 0,
        parseBankWaves: Boolean = false
    ): AdatSummary? {
        if (initialPage.size < 16) return null
        val p0 = ByteBuffer.wrap(initialPage).order(ByteOrder.LITTLE_ENDIAN)
        if (p0.getInt(0) != MAGIC_ADAT) return null

        val flags = p0.getInt(4)
        val count = p0.getInt(8)
        val hdrSize = p0.getInt(12)
        if (count <= 0 || count > 100_000 || hdrSize < 16 || hdrSize > 16 * 1024 * 1024) return null

        val buf = if (hdrSize <= initialPage.size) {
            initialPage
        } else {
            val rest = preadFully(channel, adatOffset + initialPage.size, hdrSize - initialPage.size)
            bytesReadCounter?.let { it[0] += rest.size.toLong() }
            if (rest.size < hdrSize - initialPage.size) return null
            ByteArray(hdrSize).also {
                System.arraycopy(initialPage, 0, it, 0, initialPage.size)
                System.arraycopy(rest, 0, it, initialPage.size, rest.size)
            }
        }

        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var p = 16
        if ((flags and FLAG_HAS_PRE_U32) != 0) p += 4
        if ((flags and FLAG_HAS_CHUNK_INDICES) != 0) p += 2 * count
        if ((flags and FLAG_HAS_EXTRA_TABLE) != 0) p += 4 + 4 * count

        val siOff = p
        val chOff = siOff + 4 * count
        if (chOff > hdrSize) return null

        var totalChunks = 0
        for (i in 0 until count) {
            val si = bb.getInt(siOff + i * 4)
            totalChunks += (si ushr 29)
        }
        if (chOff + totalChunks * 8 != hdrSize) return null

        val isStreamed = (flags and FLAG_IS_STREAMED) != 0
        var maxEnd = hdrSize
        var dataRelOff = 0
        var dataSize = 0
        var c48Off = -1; var c48Size = 0
        var cBdOff = -1; var cBdSize = 0

        for (i in 0 until totalChunks) {
            val q = bb.getLong(chOff + i * 8)
            val cOff = (q and 0x0FFFFFFFL).toInt()
            val cSz = ((q ushr 28) and 0x0FFFFFFFL).toInt()
            val cTag = ((q ushr 56) and 0xFFL).toInt()
            if (cOff + cSz > maxEnd) maxEnd = cOff + cSz
            if (isStreamed) {
                when (cTag) {
                    CHUNK_TAG_STREAM_FORMAT -> { c48Off = cOff; c48Size = cSz }
                    CHUNK_TAG_AUDIO_DATA -> { dataRelOff = cOff; dataSize = cSz }
                    CHUNK_TAG_MARKERS -> { cBdOff = cOff; cBdSize = cSz }
                }
            }
        }

        if (!isStreamed) {
            val waves = if (parseBankWaves) {
                parseNonStreamedBankWaves(
                    channel = channel,
                    adatOffset = adatOffset,
                    hdrBuf = buf,
                    bb = bb,
                    count = count,
                    siOff = siOff,
                    chOff = chOff,
                    bytesReadCounter = bytesReadCounter
                )
            } else {
                emptyList()
            }
            return AdatSummary(
                rpfIndex = rpfIndex,
                rpfOffset = rpfOffset,
                adatOffset = adatOffset,
                adatSize = maxEnd,
                flags = flags,
                isStreamed = false,
                channels = 0,
                sampleRate = 0,
                codec = 0,
                stemCount = 0,
                totalFrames = 0L,
                durationMs = 0.0,
                streamHashes29 = IntArray(0),
                dataChunkRelOffset = 0,
                dataChunkSize = 0,
                blockSize = 0,
                blockCount = 0,
                trackMarkers = emptyList(),
                djWindow = DjMarkerWindow(),
                fileIndex = fileIndex,
                bankWaves = waves
            )
        }

        fun readMetaChunk(relOff: Int, sz: Int): ByteArray? {
            if (relOff < 0 || sz <= 0) return null
            if (relOff + sz <= buf.size) {
                return buf.copyOfRange(relOff, relOff + sz)
            }
            val fetched = preadFully(channel, adatOffset + relOff, sz)
            bytesReadCounter?.let { it[0] += fetched.size.toLong() }
            return if (fetched.size == sz) fetched else null
        }

        var blockCount = 0
        var blockSize = 524_288
        var nStems = 0
        var sampleRate = 48_000
        var channels = 2
        var codec = CODEC_OPUS
        var totalFrames = 0L
        var durationMs = 0.0
        var streamHashes29 = IntArray(0)

        if (c48Off >= 0 && c48Size >= 28) {
            val c48 = readMetaChunk(c48Off, c48Size)
            if (c48 != null) {
                val cb = ByteBuffer.wrap(c48).order(ByteOrder.LITTLE_ENDIAN)
                blockCount = cb.getInt(0)
                blockSize = cb.getInt(4).takeIf { it >= PAGE_BLOCK_BYTES } ?: 524_288
                nStems = cb.getInt(8).coerceIn(0, 16)
                val hashes = IntArray(nStems)
                for (s in 0 until nStems) {
                    val base = 12 + s * 16
                    if (base + 16 > c48.size) break
                    val sid = cb.getInt(base)
                    val smps = cb.getInt(base + 4).toLong() and 0xFFFFFFFFL
                    val hsr = cb.getInt(base + 8)
                    val ccl = cb.getInt(base + 12)
                    hashes[s] = sid and 0x1FFFFFFF
                    if (s == 0) {
                        sampleRate = ((hsr ushr 16) and 0xFFFF).takeIf { it > 0 } ?: 48_000
                        codec = ccl and 0xFF
                        channels = ((ccl ushr 8) and 0xFF).coerceIn(1, 8)
                        totalFrames = smps / channels.toLong()
                        durationMs = (smps.toDouble() / channels.toDouble()) * 1000.0 / sampleRate.toDouble()
                    }
                }
                streamHashes29 = hashes
            }
        }

        val trackMarkers = ArrayList<TrackIdMarker>()
        var introStartMs = -1L
        var introEndMs = -1L
        var outroStartMs = -1L
        var outroEndMs = -1L

        if (cBdOff >= 0 && cBdSize >= 16) {
            val cBd = readMetaChunk(cBdOff, cBdSize)
            if (cBd != null) {
                val mb = ByteBuffer.wrap(cBd).order(ByteOrder.LITTLE_ENDIAN)
                val numMk = cBd.size / 16
                val srLong = sampleRate.toLong().coerceAtLeast(1L)
                for (k in 0 until numMk) {
                    val base = k * 16
                    val mType = mb.getInt(base)
                    val mVal = mb.getInt(base + 4)
                    val frameOff = mb.getInt(base + 8).toLong() and 0xFFFFFFFFL
                    val timeMs = (frameOff * 1000L) / srLong
                    if (mType == MARKER_TYPE_TRACKID) {
                        val fVal = java.lang.Float.intBitsToFloat(mVal)
                        if (fVal > 0.5f && fVal < 100_000f) {
                            val tid = kotlin.math.round(fVal).toInt()
                            trackMarkers.add(TrackIdMarker(tid, frameOff, timeMs))
                        }
                    } else if (mType == MARKER_TYPE_DJ) {
                        when (mVal) {
                            DJ_VAL_INTRO_START -> if (introStartMs < 0L) introStartMs = timeMs
                            DJ_VAL_INTRO_END -> if (introEndMs < 0L) introEndMs = timeMs
                            DJ_VAL_OUTRO_START -> if (outroStartMs < 0L) outroStartMs = timeMs
                            DJ_VAL_OUTRO_END -> if (outroEndMs < 0L) outroEndMs = timeMs
                        }
                    }
                }
                trackMarkers.sortBy { it.frameOffset }
            }
        }

        return AdatSummary(
            rpfIndex = rpfIndex,
            rpfOffset = rpfOffset,
            adatOffset = adatOffset,
            adatSize = maxEnd,
            flags = flags,
            isStreamed = true,
            channels = channels,
            sampleRate = sampleRate,
            codec = codec,
            stemCount = nStems,
            totalFrames = totalFrames,
            durationMs = durationMs,
            streamHashes29 = streamHashes29,
            dataChunkRelOffset = dataRelOff,
            dataChunkSize = dataSize,
            blockSize = blockSize,
            blockCount = blockCount,
            trackMarkers = trackMarkers,
            djWindow = DjMarkerWindow(
                introStartMs = introStartMs,
                introEndMs = introEndMs,
                outroStartMs = outroStartMs,
                outroEndMs = outroEndMs
            ),
            fileIndex = fileIndex
        )
    }

    /**
     * Extracts `(waveIndex, hash29, 0x55 dataRelOffset/dataSize, 0x76 totalFrames/sr/channels/codec)`
     * from a non-streamed wave-bank `ADAT` without ever reading `0x55` Opus payloads.
     * Batches `0x76` format chunks into a single `pread` whenever they reside in a compact span.
     */
    @Throws(IOException::class)
    private fun parseNonStreamedBankWaves(
        channel: FileChannel,
        adatOffset: Long,
        hdrBuf: ByteArray,
        bb: ByteBuffer,
        count: Int,
        siOff: Int,
        chOff: Int,
        bytesReadCounter: LongArray?
    ): List<BankWaveHeader> {
        val h29Arr = IntArray(count)
        val c55OffArr = IntArray(count) { -1 }
        val c55SzArr = IntArray(count)
        val c76OffArr = IntArray(count) { -1 }
        val c76SzArr = IntArray(count)

        var curChunk = 0
        var minC76Off = Int.MAX_VALUE
        var maxC76End = 0
        var validWaveCandidates = 0

        for (i in 0 until count) {
            val si = bb.getInt(siOff + i * 4)
            val nch = si ushr 29
            h29Arr[i] = si and 0x1FFFFFFF
            for (k in 0 until nch) {
                val q = bb.getLong(chOff + curChunk * 8)
                curChunk++
                val cOff = (q and 0x0FFFFFFFL).toInt()
                val cSz = ((q ushr 28) and 0x0FFFFFFFL).toInt()
                when (((q ushr 56) and 0xFFL).toInt()) {
                    CHUNK_TAG_AUDIO_DATA -> {
                        c55OffArr[i] = cOff
                        c55SzArr[i] = cSz
                    }
                    CHUNK_TAG_WAVE_FORMAT -> {
                        c76OffArr[i] = cOff
                        c76SzArr[i] = cSz
                    }
                }
            }
            if (c55OffArr[i] >= 0 && c55SzArr[i] > 0 && c76OffArr[i] >= 0 && c76SzArr[i] >= 30) {
                validWaveCandidates++
                if (c76OffArr[i] < minC76Off) minC76Off = c76OffArr[i]
                val end76 = c76OffArr[i] + 32
                if (end76 > maxC76End) maxC76End = end76
            }
        }
        if (validWaveCandidates == 0) return emptyList()

        // Batch-read all 0x76 format chunks in one pread when contiguous (<= 512 KiB)
        var batchBase = -1
        var batchBuf: ByteArray? = null
        if (minC76Off < maxC76End && (maxC76End - minC76Off) <= 512 * 1024) {
            if (maxC76End <= hdrBuf.size) {
                batchBase = 0
                batchBuf = hdrBuf
            } else {
                val span = maxC76End - minC76Off
                val fetched = preadFully(channel, adatOffset + minC76Off.toLong(), span)
                bytesReadCounter?.let { it[0] += fetched.size.toLong() }
                if (fetched.size == span) {
                    batchBase = minC76Off
                    batchBuf = fetched
                }
            }
        }

        val out = ArrayList<BankWaveHeader>(validWaveCandidates)
        for (i in 0 until count) {
            val dOff = c55OffArr[i]
            val dSz = c55SzArr[i]
            val fOff = c76OffArr[i]
            val fSz = c76SzArr[i]
            if (dOff < 0 || dSz <= 0 || fOff < 0 || fSz < 30) continue

            val fBytes: ByteArray
            val fRel: Int
            if (batchBuf != null && fOff >= batchBase && fOff - batchBase + 30 <= batchBuf.size) {
                fBytes = batchBuf
                fRel = fOff - batchBase
            } else if (fOff + 30 <= hdrBuf.size) {
                fBytes = hdrBuf
                fRel = fOff
            } else {
                val fetched = preadFully(channel, adatOffset + fOff.toLong(), 32)
                bytesReadCounter?.let { it[0] += fetched.size.toLong() }
                if (fetched.size < 30) continue
                fBytes = fetched
                fRel = 0
            }

            val fb = ByteBuffer.wrap(fBytes).order(ByteOrder.LITTLE_ENDIAN)
            val totalInterleaved = fb.getInt(fRel).toLong() and 0xFFFFFFFFL
            val sr = fb.getShort(fRel + 8).toInt() and 0xFFFF
            val codec = fBytes[fRel + 0x1C].toInt() and 0xFF
            val ch = (fBytes[fRel + 0x1D].toInt() and 0xFF).coerceIn(1, 2)
            if (codec != CODEC_OPUS || sr <= 0) continue

            val totalFrames = totalInterleaved / ch.toLong()
            out.add(
                BankWaveHeader(
                    waveIndex = i,
                    hash29 = h29Arr[i],
                    dataRelOffset = dOff,
                    dataSize = dSz,
                    totalFrames = totalFrames,
                    sampleRate = sr,
                    channels = ch,
                    codec = codec
                )
            )
        }
        return out
    }

    /**
     * Parses `0x48`, `0xA3`, and `0x55` bounds directly from [channel] at [adatOffset]
     * for on-the-fly Ogg Opus streaming.
     */
    @Throws(IOException::class)
    fun readStreamHeader(channel: FileChannel, adatOffset: Long): AdatStreamHeader {
        val initial = preadFully(channel, adatOffset, 4096)
        if (initial.size < 16) throw IOException("Truncated ADAT header at 0x${adatOffset.toString(16)}")
        val p0 = ByteBuffer.wrap(initial).order(ByteOrder.LITTLE_ENDIAN)
        if (p0.getInt(0) != MAGIC_ADAT) throw IOException("Invalid ADAT magic at 0x${adatOffset.toString(16)}")

        val flags = p0.getInt(4)
        val count = p0.getInt(8)
        val hdrSize = p0.getInt(12)
        val buf = if (hdrSize <= initial.size) {
            initial
        } else {
            val rest = preadFully(channel, adatOffset + initial.size, hdrSize - initial.size)
            ByteArray(hdrSize).also {
                System.arraycopy(initial, 0, it, 0, initial.size)
                System.arraycopy(rest, 0, it, initial.size, rest.size)
            }
        }

        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        var p = 16
        if ((flags and FLAG_HAS_PRE_U32) != 0) p += 4
        if ((flags and FLAG_HAS_CHUNK_INDICES) != 0) p += 2 * count
        if ((flags and FLAG_HAS_EXTRA_TABLE) != 0) p += 4 + 4 * count

        val siOff = p
        val chOff = siOff + 4 * count
        var totalChunks = 0
        for (i in 0 until count) {
            totalChunks += (bb.getInt(siOff + i * 4) ushr 29)
        }

        var c48Off = -1; var c48Size = 0
        var cA3Off = -1; var cA3Size = 0
        var c55Off = -1; var c55Size = 0
        for (i in 0 until totalChunks) {
            val q = bb.getLong(chOff + i * 8)
            val cOff = (q and 0x0FFFFFFFL).toInt()
            val cSz = ((q ushr 28) and 0x0FFFFFFFL).toInt()
            when (((q ushr 56) and 0xFFL).toInt()) {
                CHUNK_TAG_STREAM_FORMAT -> { c48Off = cOff; c48Size = cSz }
                CHUNK_TAG_SEEK_TABLE -> { cA3Off = cOff; cA3Size = cSz }
                CHUNK_TAG_AUDIO_DATA -> { c55Off = cOff; c55Size = cSz }
            }
        }
        if (c48Off < 0 || c48Size < 28 || c55Off < 0 || c55Size <= 0) {
            throw IOException("Missing 0x48 or 0x55 chunks in ADAT at 0x${adatOffset.toString(16)}")
        }

        fun fetch(relOff: Int, sz: Int): ByteArray {
            if (relOff + sz <= buf.size) return buf.copyOfRange(relOff, relOff + sz)
            return preadFully(channel, adatOffset + relOff, sz)
        }

        val c48 = fetch(c48Off, c48Size)
        val cb = ByteBuffer.wrap(c48).order(ByteOrder.LITTLE_ENDIAN)
        val blockCount = cb.getInt(0)
        val blockSize = cb.getInt(4).takeIf { it >= PAGE_BLOCK_BYTES } ?: 524_288
        val nStems = cb.getInt(8).coerceAtLeast(1)
        val totalInterleaved = cb.getInt(16).toLong() and 0xFFFFFFFFL
        val hsr = cb.getInt(20)
        val ccl = cb.getInt(24)
        val sampleRate = ((hsr ushr 16) and 0xFFFF).takeIf { it > 0 } ?: 48_000
        val codec = ccl and 0xFF
        val channels = ((ccl ushr 8) and 0xFF).coerceIn(1, 2)
        val totalFrames = totalInterleaved / channels.toLong()

        val seekInterleaved = if (cA3Off >= 0 && cA3Size >= 4) {
            val cA3 = fetch(cA3Off, cA3Size)
            val sb = ByteBuffer.wrap(cA3).order(ByteOrder.LITTLE_ENDIAN)
            val nEntries = cA3.size / 4
            LongArray(nEntries) { idx -> sb.getInt(idx * 4).toLong() and 0xFFFFFFFFL }
        } else {
            LongArray(0)
        }

        return AdatStreamHeader(
            adatOffset = adatOffset,
            dataAbsOffset = adatOffset + c55Off.toLong(),
            dataSize = c55Size,
            blockCount = blockCount,
            blockSize = blockSize,
            stemCount = nStems,
            sampleRate = sampleRate,
            channels = channels,
            codec = codec,
            totalInterleavedSamples = totalInterleaved,
            totalFrames = totalFrames,
            seekInterleaved = seekInterleaved
        )
    }

    /**
     * Computes exact 48 kHz PCM frame count of a raw RFC 6716 Opus packet from its TOC byte.
     * Standard RPF9 packets (`0xFC` / `0xF8`) return `960` (20 ms at 48 kHz).
     */
    fun opusPacketFrames48k(packet: ByteArray, offset: Int, length: Int): Int {
        if (length <= 0 || offset < 0 || offset >= packet.size) return 960
        val toc = packet[offset].toInt() and 0xFF
        val config = (toc ushr 3) and 0x1F
        val frameSamples = when {
            config < 12 -> when (config and 3) {
                0 -> 480   // 10 ms
                1 -> 960   // 20 ms
                2 -> 1920  // 40 ms
                else -> 2880 // 60 ms
            }
            config < 16 -> if ((config and 1) == 0) 480 else 960
            else -> when (config and 3) {
                0 -> 120   // 2.5 ms
                1 -> 240   // 5 ms
                2 -> 480   // 10 ms
                else -> 960 // 20 ms
            }
        }
        val frameCount = when (toc and 3) {
            0 -> 1
            1, 2 -> 2
            else -> if (length >= 2) (packet[offset + 1].toInt() and 0x3F).coerceAtLeast(1) else 1
        }
        return frameSamples * frameCount
    }
}
