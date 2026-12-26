package com.sc.gtradio.media.rpf9

import android.net.Uri
import android.util.LruCache
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import com.sc.gtradio.media.core.Gen3RoutingDataSourceFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets

/**
 * Zero-disk-cache Media3 [BaseDataSource] that streams raw RFC 6716 Opus packets directly
 * from intact RPF9 `audio.rpf` OR modular `Core.RadioStation.*.rpf` packs via a bounded 6-FD
 * SAF `FileChannel` pool, framing them on-the-fly into RFC 7845 Ogg Opus (`OpusHead` +
 * `OpusTags` + `OggS` pages with CRC-32) for Media3's native Opus decoder.
 *
 * Supported URI formats:
 * 1. Streamed `0x48` ADAT:
 *    `rpf9://adat/<archiveId>/<adatOffsetHex>?fileIdx=<N>&seekMs=<ms>&seekable=<0|1>`
 *    - Live streaming: jumps straight to the `0xA3` SeekTable page for `seekMs` and streams
 *      one 524 KiB ADAT page at a time into a compact Ogg byte queue.
 *    - Seekable Tracklist mode (`seekable=1`, `<= 24 MiB`): synthesizes seekable Ogg Opus
 *      into a bounded in-RAM LRU for instant SeekBar scrubbing with zero disk cache.
 * 2. Single wave from a resident non-streamed `0x76` speech wave-bank ADAT:
 *    `rpf9://bank/<archiveId>/<fileIdx>/<adatOffHex>/<dataRelHex>/<dataSizeHex>?ch=<1|2>&sr=48000&frames=<N>`
 *    - Reads ONLY the single wave's `0x55` slice (`~40 KiB` median), frames raw Opus packets
 *      with the wave's exact channel count (`1` mono or `2` stereo), and streams from RAM.
 */
@UnstableApi
class Rpf9StreamingDataSource : BaseDataSource(/* isNetwork = */ false) {

    private var currentUri: Uri? = null
    private var opened = false

    // In-RAM seekable / single-wave bank mode state
    private var fullOggBytes: ByteArray? = null
    private var fullPos = 0
    private var fullRemaining = 0L

    // Live page-by-page streaming state (leased from Rpf9StreamRegistry bounded 6-FD LRU)
    private var leasedChannel: Rpf9StreamRegistry.LeasedChannel? = null
    private var streamHeader: Rpf9AdatParser.AdatStreamHeader? = null
    private var totalPages = 0
    private var nextPageIdx = 0
    private var currentFrameCursor = 0L
    private var targetStartFrame = 0L
    private var oggGranule = 0L
    private var oggPageSeq = 0
    private var oggSerial = 0x52504639
    private var eosEmitted = false

    // Outgoing Ogg byte buffer for live streaming
    private var outBuf = ByteArray(0)
    private var outPos = 0
    private var outLen = 0

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        closeChannelQuietly()
        resetLiveState()
        fullOggBytes = null

        val uri = dataSpec.uri
        if (uri.authority.equals("bank", ignoreCase = true)) {
            return openBankWave(dataSpec, uri)
        }
        return openStreamedAdat(dataSpec, uri)
    }

    @Throws(IOException::class)
    private fun openBankWave(dataSpec: DataSpec, uri: Uri): Long {
        val segments = uri.pathSegments
        if (segments.size < 5) {
            throw IOException(
                "Invalid RPF9 bank URI (expected rpf9://bank/<archiveId>/<fileIdx>/<adatOff>/<dataRel>/<dataSize>): $uri"
            )
        }
        val archiveId = segments[0]
        val fileIndex = segments[1].toIntOrNull()?.coerceAtLeast(0)
            ?: throw IOException("Invalid fileIdx in RPF9 bank URI: $uri")
        val adatOffset = segments[2].toLongOrNull(16)
            ?: throw IOException("Invalid adatOffset in RPF9 bank URI: $uri")
        val dataRelOffset = segments[3].toIntOrNull(16)
            ?: throw IOException("Invalid dataRelOffset in RPF9 bank URI: $uri")
        val dataSize = segments[4].toIntOrNull(16)
            ?: throw IOException("Invalid dataSize in RPF9 bank URI: $uri")
        if (dataRelOffset < 0 || dataSize <= 0 || dataSize > MAX_BANK_WAVE_BYTES) {
            throw IOException("Out-of-bounds bank wave slice ($dataRelOffset, $dataSize): $uri")
        }

        val channels = uri.getQueryParameter("ch")?.toIntOrNull()?.coerceIn(1, 2) ?: 1
        val sampleRate = uri.getQueryParameter("sr")?.toIntOrNull()?.takeIf { it > 0 } ?: 48_000
        val totalFrames = uri.getQueryParameter("frames")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L

        val handle = Rpf9StreamRegistry.get(archiveId)
            ?: throw IOException("Unknown RPF9 archive handle: $archiveId")

        transferInitializing(dataSpec)
        currentUri = uri
        oggSerial = ((adatOffset xor (adatOffset ushr 32)).toInt() xor
            (fileIndex * 0x9E3779B9.toInt()) xor dataRelOffset xor 0x42414E4B)

        val c55Bytes = handle.acquireChannel(fileIndex)?.use { leased ->
            Rpf9AdatParser.preadFully(leased.channel, adatOffset + dataRelOffset.toLong(), dataSize)
        } ?: throw IOException("Failed opening SAF channel (idx=$fileIndex) for RPF9 bank wave: $uri")

        if (c55Bytes.isEmpty()) {
            throw IOException("Empty 0x55 wave slice for RPF9 bank URI: $uri")
        }

        val synthesized = synthesizeBankWaveOggOpus(
            c55Bytes = c55Bytes,
            channels = channels,
            sampleRate = sampleRate,
            totalFrames = totalFrames,
            serial = oggSerial
        )
        return serveInRamBytes(dataSpec, synthesized)
    }

    @Throws(IOException::class)
    private fun openStreamedAdat(dataSpec: DataSpec, uri: Uri): Long {
        val segments = uri.pathSegments
        if (segments.size < 2) {
            throw IOException("Invalid RPF9 URI (expected rpf9://adat/<archiveId>/<offsetHex>): $uri")
        }
        val archiveId = segments[0]
        val adatOffset = segments[1].toLongOrNull(16)
            ?: throw IOException("Invalid hex ADAT offset in RPF9 URI: $uri")
        val fileIndex = uri.getQueryParameter("fileIdx")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val seekMs = uri.getQueryParameter("seekMs")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val wantSeekable = uri.getQueryParameter("seekable") == "1" && seekMs == 0L

        val handle = Rpf9StreamRegistry.get(archiveId)
            ?: throw IOException("Unknown RPF9 archive handle: $archiveId")

        transferInitializing(dataSpec)
        currentUri = uri
        oggSerial = ((adatOffset xor (adatOffset ushr 32)).toInt() xor
            (fileIndex * 0x9E3779B9.toInt()) xor 0x52504639)

        if (wantSeekable) {
            val cacheKey = "$archiveId:$fileIndex:${adatOffset.toString(16)}"
            var cached = synchronized(seekableOggCache) { seekableOggCache.get(cacheKey) }
            if (cached == null) {
                val lease = handle.acquireChannel(fileIndex)
                    ?: throw IOException("Failed opening SAF channel (idx=$fileIndex) for RPF9 stream: $uri")
                val synthesized = lease.use { leased ->
                    val hdr = Rpf9AdatParser.readStreamHeader(leased.channel, adatOffset)
                    if (hdr.dataSize <= MAX_SEEKABLE_DATA_BYTES) {
                        synthesizeFullOggOpus(leased.channel, hdr, oggSerial)
                    } else {
                        null
                    }
                }
                if (synthesized != null) {
                    synchronized(seekableOggCache) {
                        seekableOggCache.put(cacheKey, synthesized)
                    }
                    cached = synthesized
                }
            }
            if (cached != null) {
                return serveInRamBytes(dataSpec, cached)
            }
        }

        // Live streaming mode (instant 0xA3 seekMs jump, zero full-track RAM, zero disk cache)
        val lease = handle.acquireChannel(fileIndex)
            ?: throw IOException("Failed opening SAF channel (idx=$fileIndex) for RPF9 live stream: $uri")
        leasedChannel = lease

        val hdr = try {
            Rpf9AdatParser.readStreamHeader(lease.channel, adatOffset)
        } catch (t: Throwable) {
            closeChannelQuietly()
            throw if (t is IOException) t else IOException("Failed reading ADAT header", t)
        }
        streamHeader = hdr
        totalPages = ((hdr.dataSize.toLong() + hdr.blockSize.toLong() - 1L) / hdr.blockSize.toLong()).toInt()
            .coerceAtLeast(1)

        // Compute start page via 0xA3 SeekTable (CRITICAL: 0xA3 uses interleaved samples = channels * frames)
        val channelsLong = hdr.channels.toLong().coerceAtLeast(1L)
        val maxSeekFrame = (hdr.totalFrames - hdr.sampleRate.toLong()).coerceAtLeast(0L)
        val rawTargetFrame = ((seekMs * hdr.sampleRate.toLong()) / 1000L)
            .coerceIn(0L, maxSeekFrame)
        // Keep 2 packets (40 ms) of decoder warm-up before target frame when seeking mid-stream
        targetStartFrame = if (rawTargetFrame > 1920L) rawTargetFrame - 1920L else rawTargetFrame

        var startPage = 0
        var pageStartFrame = 0L
        if (targetStartFrame > 0L && hdr.seekInterleaved.isNotEmpty()) {
            val targetInterleaved = targetStartFrame * channelsLong
            var lo = 0
            var hi = minOf(hdr.seekInterleaved.size, totalPages) - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (hdr.seekInterleaved[mid] <= targetInterleaved) {
                    startPage = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            pageStartFrame = hdr.seekInterleaved[startPage] / channelsLong
        }

        nextPageIdx = startPage
        currentFrameCursor = pageStartFrame
        oggGranule = 0L
        oggPageSeq = 0
        eosEmitted = false

        // Queue OpusHead (BOS) + OpusTags immediately
        val initOut = ByteArrayOutputStream(256)
        writeOggPage(
            out = initOut,
            headerType = OGG_FLAG_BOS,
            granulePos = 0L,
            serial = oggSerial,
            pageSeq = oggPageSeq++,
            packets = listOf(buildOpusHead(hdr.channels, hdr.sampleRate))
        )
        writeOggPage(
            out = initOut,
            headerType = 0,
            granulePos = 0L,
            serial = oggSerial,
            pageSeq = oggPageSeq++,
            packets = listOf(buildOpusTags())
        )
        setOutputBuffer(initOut.toByteArray())

        opened = true
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    @Throws(IOException::class)
    private fun serveInRamBytes(dataSpec: DataSpec, bytes: ByteArray): Long {
        val totalLength = bytes.size.toLong()
        val startPos = dataSpec.position
        if (startPos < 0L || startPos > totalLength) {
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        fullOggBytes = bytes
        fullPos = startPos.toInt()
        fullRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, totalLength - startPos).coerceAtLeast(0L)
        } else {
            totalLength - startPos
        }
        opened = true
        transferStarted(dataSpec)
        return fullRemaining
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0

        // Seekable / single-wave in-RAM fast path
        val full = fullOggBytes
        if (full != null) {
            if (fullRemaining <= 0L) return C.RESULT_END_OF_INPUT
            val toCopy = minOf(length.toLong(), fullRemaining).toInt()
            System.arraycopy(full, fullPos, buffer, offset, toCopy)
            fullPos += toCopy
            fullRemaining -= toCopy
            bytesTransferred(toCopy)
            return toCopy
        }

        // Live streaming path
        while (outPos >= outLen) {
            if (eosEmitted) return C.RESULT_END_OF_INPUT
            fillNextLiveChunk()
        }

        val avail = outLen - outPos
        val toCopy = minOf(length, avail)
        System.arraycopy(outBuf, outPos, buffer, offset, toCopy)
        outPos += toCopy
        bytesTransferred(toCopy)
        return toCopy
    }

    @Throws(IOException::class)
    private fun fillNextLiveChunk() {
        val ch = leasedChannel?.channel ?: run {
            eosEmitted = true
            return
        }
        val hdr = streamHeader ?: run {
            eosEmitted = true
            return
        }

        val pageOut = ByteArrayOutputStream(65_536)
        val pendingPackets = ArrayList<ByteArray>(PACKETS_PER_OGG_PAGE)
        var pendingSegments = 0

        fun flushPackets(isEos: Boolean) {
            if (pendingPackets.isEmpty()) {
                if (isEos) {
                    writeOggPage(
                        out = pageOut,
                        headerType = OGG_FLAG_EOS,
                        granulePos = oggGranule,
                        serial = oggSerial,
                        pageSeq = oggPageSeq++,
                        packets = emptyList()
                    )
                }
                return
            }
            writeOggPage(
                out = pageOut,
                headerType = if (isEos) OGG_FLAG_EOS else 0,
                granulePos = oggGranule,
                serial = oggSerial,
                pageSeq = oggPageSeq++,
                packets = pendingPackets
            )
            pendingPackets.clear()
            pendingSegments = 0
        }

        while (nextPageIdx < totalPages && pageOut.size() == 0) {
            val pageIdx = nextPageIdx++
            val isLastAdatPage = (pageIdx == totalPages - 1)
            val pageRelOff = pageIdx.toLong() * hdr.blockSize.toLong()
            val pageLen = minOf(hdr.blockSize.toLong(), hdr.dataSize.toLong() - pageRelOff).toInt()
            if (pageLen <= 0) break

            val pageBytes = Rpf9AdatParser.preadFully(ch, hdr.dataAbsOffset + pageRelOff, pageLen)
            if (pageBytes.isEmpty()) break

            // Extract Stem 0 Opus packets (works identically for 1-stem and 3-stem ADATs!)
            extractStem0Packets(pageBytes) { pktBuf, pktOff, pktLen ->
                val pktFrames = Rpf9AdatParser.opusPacketFrames48k(pktBuf, pktOff, pktLen)
                val nextFramePos = currentFrameCursor + pktFrames.toLong()
                if (nextFramePos <= targetStartFrame) {
                    currentFrameCursor = nextFramePos
                    return@extractStem0Packets
                }
                currentFrameCursor = nextFramePos

                val segsNeeded = (pktLen / 255) + 1
                if (pendingPackets.size >= PACKETS_PER_OGG_PAGE || pendingSegments + segsNeeded > 255) {
                    flushPackets(isEos = false)
                }
                val copy = ByteArray(pktLen)
                System.arraycopy(pktBuf, pktOff, copy, 0, pktLen)
                pendingPackets.add(copy)
                pendingSegments += segsNeeded
                oggGranule += pktFrames.toLong()
            }

            if (isLastAdatPage) {
                flushPackets(isEos = true)
                eosEmitted = true
            } else if (pendingPackets.isNotEmpty()) {
                flushPackets(isEos = false)
            }
        }

        if (nextPageIdx >= totalPages && !eosEmitted) {
            flushPackets(isEos = true)
            eosEmitted = true
        }

        setOutputBuffer(pageOut.toByteArray())
    }

    private fun setOutputBuffer(bytes: ByteArray) {
        outBuf = bytes
        outPos = 0
        outLen = bytes.size
    }

    private fun resetLiveState() {
        streamHeader = null
        totalPages = 0
        nextPageIdx = 0
        currentFrameCursor = 0L
        targetStartFrame = 0L
        oggGranule = 0L
        oggPageSeq = 0
        eosEmitted = false
        outBuf = ByteArray(0)
        outPos = 0
        outLen = 0
    }

    override fun getUri(): Uri? = currentUri

    @Throws(IOException::class)
    override fun close() {
        currentUri = null
        fullOggBytes = null
        fullPos = 0
        fullRemaining = 0L
        resetLiveState()

        closeChannelQuietly()
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    private fun closeChannelQuietly() {
        try { leasedChannel?.close() } catch (_: Throwable) {} finally { leasedChannel = null }
    }

    object Factory : DataSource.Factory {
        override fun createDataSource(): DataSource = Rpf9StreamingDataSource()
    }

    companion object {
        const val SCHEME = Rpf9StreamRegistry.SCHEME

        private const val OGG_FLAG_BOS = 0x02
        private const val OGG_FLAG_EOS = 0x04
        private const val OPUS_PRE_SKIP = 312
        private const val PACKETS_PER_OGG_PAGE = 25
        private const val MAX_SEEKABLE_DATA_BYTES = 24 * 1024 * 1024
        private const val MAX_BANK_WAVE_BYTES = 8 * 1024 * 1024

        // Bounded in-RAM LRU for instant Tracklist Ogg binary-search seeking (zero disk cache).
        private val seekableOggCache = object : LruCache<String, ByteArray>(28 * 1024 * 1024) {
            override fun sizeOf(key: String, value: ByteArray): Int = value.size
        }

        // Standard RFC 3533 Ogg CRC-32 lookup table (poly 0x04C11DB7, MSB-first)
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

        fun ensureRegistered() {
            Gen3RoutingDataSourceFactory.registerScheme(SCHEME, Factory)
        }

        fun clearSeekableCache() {
            synchronized(seekableOggCache) {
                seekableOggCache.evictAll()
            }
        }

        /**
         * Iterates every raw RFC 6716 Opus packet belonging to Stem 0 inside either:
         * - a streamed `524,288 B` ADAT `0x55` page (block 0 starts with `0xFFFFFFFF` sentinel,
         *   Stem 0 occupies blocks `1..stem0NumBlocks`), OR
         * - a resident `0x76` bank wave `0x55` payload (no `0xFFFFFFFF` sentinel; packets start
         *   at block `0` and include partial final blocks `< 2,048 B`).
         */
        internal inline fun extractStem0Packets(
            pageBytes: ByteArray,
            onPacket: (buf: ByteArray, offset: Int, length: Int) -> Unit
        ) {
            val pageLen = pageBytes.size
            if (pageLen < 3) return
            val totalBlocks = (pageLen + Rpf9AdatParser.PAGE_BLOCK_BYTES - 1) / Rpf9AdatParser.PAGE_BLOCK_BYTES

            val bb = ByteBuffer.wrap(pageBytes).order(ByteOrder.LITTLE_ENDIAN)
            val firstBlock: Int
            val lastBlockInclusive: Int
            if (pageLen >= 8 && bb.getInt(0) == -1) {
                val declaredStem0Blocks = bb.getInt(4)
                firstBlock = 1
                lastBlockInclusive = minOf(declaredStem0Blocks, totalBlocks - 1)
            } else {
                firstBlock = 0
                lastBlockInclusive = totalBlocks - 1
            }

            for (bi in firstBlock..lastBlockInclusive) {
                val blockStart = bi * Rpf9AdatParser.PAGE_BLOCK_BYTES
                val blockEnd = minOf(blockStart + Rpf9AdatParser.PAGE_BLOCK_BYTES, pageLen)
                var bp = blockStart
                while (bp + 2 <= blockEnd) {
                    val pktLen = (pageBytes[bp].toInt() and 0xFF) or
                        ((pageBytes[bp + 1].toInt() and 0xFF) shl 8)
                    if (pktLen == 0 || pktLen == 0xFFFF || bp + 2 + pktLen > blockEnd) {
                        break
                    }
                    onPacket(pageBytes, bp + 2, pktLen)
                    bp += 2 + pktLen
                }
            }
        }

        /**
         * Wraps a single resident `0x76` wave's `0x55` Opus slice directly into an in-RAM
         * RFC 7845 Ogg Opus stream respecting its exact channel count (`1` mono or `2` stereo).
         */
        internal fun synthesizeBankWaveOggOpus(
            c55Bytes: ByteArray,
            channels: Int,
            sampleRate: Int,
            totalFrames: Long,
            serial: Int
        ): ByteArray {
            val ch = channels.coerceIn(1, 2)
            val sr = sampleRate.takeIf { it > 0 } ?: 48_000
            val out = ByteArrayOutputStream(c55Bytes.size + 4096)
            var pageSeq = 0

            writeOggPage(
                out = out,
                headerType = OGG_FLAG_BOS,
                granulePos = 0L,
                serial = serial,
                pageSeq = pageSeq++,
                packets = listOf(buildOpusHead(ch, sr))
            )
            writeOggPage(
                out = out,
                headerType = 0,
                granulePos = 0L,
                serial = serial,
                pageSeq = pageSeq++,
                packets = listOf(buildOpusTags())
            )

            var granule = 0L
            var lastWrittenGranule = 0L
            val pendingOffsets = IntArray(PACKETS_PER_OGG_PAGE)
            val pendingLengths = IntArray(PACKETS_PER_OGG_PAGE)
            var pendingCount = 0
            var pendingSegs = 0

            fun computeEosGranule(): Long {
                val target = if (totalFrames > 0L) {
                    minOf(granule, totalFrames + OPUS_PRE_SKIP.toLong())
                } else {
                    granule
                }
                return target.coerceAtLeast(lastWrittenGranule)
            }

            fun flushSlices(isEos: Boolean) {
                if (pendingCount == 0) {
                    if (isEos) {
                        val fg = computeEosGranule()
                        writeOggPage(out, OGG_FLAG_EOS, fg, serial, pageSeq++, emptyList())
                        lastWrittenGranule = fg
                    }
                    return
                }
                val pg = if (isEos) computeEosGranule() else granule
                writeOggPageFromSlices(
                    out = out,
                    headerType = if (isEos) OGG_FLAG_EOS else 0,
                    granulePos = pg,
                    serial = serial,
                    pageSeq = pageSeq++,
                    srcBuf = c55Bytes,
                    offsets = pendingOffsets,
                    lengths = pendingLengths,
                    count = pendingCount
                )
                lastWrittenGranule = pg
                pendingCount = 0
                pendingSegs = 0
            }

            extractStem0Packets(c55Bytes) { pktBuf, pktOff, pktLen ->
                val segs = (pktLen / 255) + 1
                if (pendingCount >= PACKETS_PER_OGG_PAGE || pendingSegs + segs > 255) {
                    flushSlices(isEos = false)
                }
                pendingOffsets[pendingCount] = pktOff
                pendingLengths[pendingCount] = pktLen
                pendingCount++
                pendingSegs += segs
                granule += Rpf9AdatParser.opusPacketFrames48k(pktBuf, pktOff, pktLen).toLong()
            }
            flushSlices(isEos = true)
            return out.toByteArray()
        }

        /**
         * Builds a complete in-RAM RFC 7845 Ogg Opus stream for Tracklist seekable playback.
         */
        @Throws(IOException::class)
        internal fun synthesizeFullOggOpus(
            channel: FileChannel,
            hdr: Rpf9AdatParser.AdatStreamHeader,
            serial: Int
        ): ByteArray {
            val totalPages = ((hdr.dataSize.toLong() + hdr.blockSize.toLong() - 1L) / hdr.blockSize.toLong()).toInt()
                .coerceAtLeast(1)
            val estimatedOut = (hdr.dataSize + 65_536).coerceAtLeast(65_536)
            val out = ByteArrayOutputStream(estimatedOut)

            var pageSeq = 0
            writeOggPage(
                out = out,
                headerType = OGG_FLAG_BOS,
                granulePos = 0L,
                serial = serial,
                pageSeq = pageSeq++,
                packets = listOf(buildOpusHead(hdr.channels, hdr.sampleRate))
            )
            writeOggPage(
                out = out,
                headerType = 0,
                granulePos = 0L,
                serial = serial,
                pageSeq = pageSeq++,
                packets = listOf(buildOpusTags())
            )

            var granule = 0L
            var lastWrittenGranule = 0L
            val pendingOffsets = IntArray(PACKETS_PER_OGG_PAGE)
            val pendingLengths = IntArray(PACKETS_PER_OGG_PAGE)
            var pendingCount = 0
            var pendingSegs = 0

            fun computeEosGranule(): Long {
                val target = if (hdr.totalFrames > 0L) {
                    minOf(granule, hdr.totalFrames + OPUS_PRE_SKIP.toLong())
                } else {
                    granule
                }
                return target.coerceAtLeast(lastWrittenGranule)
            }

            fun flushPageSlices(srcBuf: ByteArray, isEos: Boolean) {
                if (pendingCount == 0) {
                    if (isEos) {
                        val finalGranule = computeEosGranule()
                        writeOggPage(out, OGG_FLAG_EOS, finalGranule, serial, pageSeq++, emptyList())
                        lastWrittenGranule = finalGranule
                    }
                    return
                }
                val pageGranule = if (isEos) computeEosGranule() else granule
                writeOggPageFromSlices(
                    out = out,
                    headerType = if (isEos) OGG_FLAG_EOS else 0,
                    granulePos = pageGranule,
                    serial = serial,
                    pageSeq = pageSeq++,
                    srcBuf = srcBuf,
                    offsets = pendingOffsets,
                    lengths = pendingLengths,
                    count = pendingCount
                )
                lastWrittenGranule = pageGranule
                pendingCount = 0
                pendingSegs = 0
            }

            var lastPageBytes = ByteArray(0)
            for (pageIdx in 0 until totalPages) {
                val relOff = pageIdx.toLong() * hdr.blockSize.toLong()
                val pageLen = minOf(hdr.blockSize.toLong(), hdr.dataSize.toLong() - relOff).toInt()
                if (pageLen <= 0) break
                val pageBytes = Rpf9AdatParser.preadFully(channel, hdr.dataAbsOffset + relOff, pageLen)
                if (pageBytes.isEmpty()) break
                lastPageBytes = pageBytes

                extractStem0Packets(pageBytes) { pktBuf, pktOff, pktLen ->
                    val segs = (pktLen / 255) + 1
                    if (pendingCount >= PACKETS_PER_OGG_PAGE || pendingSegs + segs > 255) {
                        flushPageSlices(pktBuf, isEos = false)
                    }
                    pendingOffsets[pendingCount] = pktOff
                    pendingLengths[pendingCount] = pktLen
                    pendingCount++
                    pendingSegs += segs
                    granule += Rpf9AdatParser.opusPacketFrames48k(pktBuf, pktOff, pktLen).toLong()
                }
                if (pageIdx < totalPages - 1 && pendingCount > 0) {
                    flushPageSlices(pageBytes, isEos = false)
                }
            }
            flushPageSlices(lastPageBytes, isEos = true)
            return out.toByteArray()
        }

        private fun writeOggPageFromSlices(
            out: ByteArrayOutputStream,
            headerType: Int,
            granulePos: Long,
            serial: Int,
            pageSeq: Int,
            srcBuf: ByteArray,
            offsets: IntArray,
            lengths: IntArray,
            count: Int
        ) {
            var numSegments = 0
            var payloadBytes = 0
            for (i in 0 until count) {
                val pktLen = lengths[i]
                numSegments += (pktLen / 255) + 1
                payloadBytes += pktLen
            }
            val page = ByteArray(27 + numSegments + payloadBytes)
            val bb = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
            page[0] = 'O'.code.toByte()
            page[1] = 'g'.code.toByte()
            page[2] = 'g'.code.toByte()
            page[3] = 'S'.code.toByte()
            page[4] = 0
            page[5] = headerType.toByte()
            bb.putLong(6, granulePos)
            bb.putInt(14, serial)
            bb.putInt(18, pageSeq)
            bb.putInt(22, 0)
            page[26] = numSegments.toByte()

            var segPos = 27
            var dataPos = 27 + numSegments
            for (i in 0 until count) {
                val pktLen = lengths[i]
                var rem = pktLen
                while (rem >= 255) {
                    page[segPos++] = 255.toByte()
                    rem -= 255
                }
                page[segPos++] = rem.toByte()
                System.arraycopy(srcBuf, offsets[i], page, dataPos, pktLen)
                dataPos += pktLen
            }

            val crc = computeOggCrc32(page)
            bb.putInt(22, crc)
            out.write(page)
        }

        internal fun buildOpusHead(channels: Int, inputSampleRate: Int): ByteArray {
            val out = ByteArray(19)
            val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            "OpusHead".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
            out[8] = 1 // version
            out[9] = channels.coerceIn(1, 2).toByte()
            bb.putShort(10, OPUS_PRE_SKIP.toShort())
            bb.putInt(12, inputSampleRate.takeIf { it > 0 } ?: 48_000)
            bb.putShort(16, 0) // output gain = 0 dB
            out[18] = 0 // channel mapping family 0 (mono / stereo)
            return out
        }

        internal fun buildOpusTags(): ByteArray {
            val vendor = "gtradio-rpf9".toByteArray(StandardCharsets.US_ASCII)
            val out = ByteArray(8 + 4 + vendor.size + 4)
            val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
            "OpusTags".toByteArray(StandardCharsets.US_ASCII).copyInto(out, 0)
            bb.putInt(8, vendor.size)
            vendor.copyInto(out, 12)
            bb.putInt(12 + vendor.size, 0) // 0 comments
            return out
        }

        internal fun writeOggPage(
            out: ByteArrayOutputStream,
            headerType: Int,
            granulePos: Long,
            serial: Int,
            pageSeq: Int,
            packets: List<ByteArray>
        ) {
            var numSegments = 0
            var payloadBytes = 0
            for (pkt in packets) {
                numSegments += (pkt.size / 255) + 1
                payloadBytes += pkt.size
            }
            val page = ByteArray(27 + numSegments + payloadBytes)
            val bb = ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN)
            page[0] = 'O'.code.toByte()
            page[1] = 'g'.code.toByte()
            page[2] = 'g'.code.toByte()
            page[3] = 'S'.code.toByte()
            page[4] = 0 // stream structure version
            page[5] = headerType.toByte()
            bb.putLong(6, granulePos)
            bb.putInt(14, serial)
            bb.putInt(18, pageSeq)
            bb.putInt(22, 0) // CRC placeholder
            page[26] = numSegments.toByte()

            var segPos = 27
            var dataPos = 27 + numSegments
            for (pkt in packets) {
                var rem = pkt.size
                while (rem >= 255) {
                    page[segPos++] = 255.toByte()
                    rem -= 255
                }
                page[segPos++] = rem.toByte()
                System.arraycopy(pkt, 0, page, dataPos, pkt.size)
                dataPos += pkt.size
            }

            val crc = computeOggCrc32(page)
            bb.putInt(22, crc)
            out.write(page)
        }

        internal fun computeOggCrc32(page: ByteArray): Int {
            var crc = 0
            for (b in page) {
                val idx = ((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF
                crc = (crc shl 8) xor OGG_CRC_TABLE[idx]
            }
            return crc
        }
    }
}
