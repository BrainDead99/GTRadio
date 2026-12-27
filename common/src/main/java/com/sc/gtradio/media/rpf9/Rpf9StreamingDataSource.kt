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
import java.util.concurrent.atomic.AtomicInteger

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

    // Virtual zero-cache seekable state for > 24 MiB continuous mixes
    private var virtualIndex: VirtualOggIndex? = null
    private var virtualRemaining = 0L
    private var virtualNextPageIdx = 0
    private var lastRenderedVirtualPageIdx = -1
    private var lastRenderedVirtualPageBytes: ByteArray = ByteArray(0)

    // Live page-by-page streaming state (leased from Rpf9StreamRegistry bounded 6-FD LRU)
    private var leasedChannel: Rpf9StreamRegistry.LeasedChannel? = null
    private var lazyChannelArchiveId: String? = null
    private var lazyChannelFileIndex: Int = 0
    private var streamHeader: Rpf9AdatParser.AdatStreamHeader? = null
    private var totalPages = 0
    private var nextPageIdx = 0
    private var currentFrameCursor = 0L
    private var targetStartFrame = 0L
    private var oggGranule = 0L
    private var lastWrittenGranule = 0L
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

        val bankKey = buildBankPrewarmKey(archiveId, fileIndex, adatOffset, dataRelOffset, dataSize)
        prewarmRamCache.takeBankWave(bankKey)?.let { hit ->
            return serveInRamBytes(dataSpec, hit.oggBytes)
        }

        oggSerial = allocateUniqueOggSerial()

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
        oggSerial = allocateUniqueOggSerial()

        if (wantSeekable) {
            val cacheKey = "$archiveId:$fileIndex:${adatOffset.toString(16)}"
            var cached = synchronized(seekableOggCache) { seekableOggCache.get(cacheKey) }
            if (cached != null) {
                return serveInRamBytes(dataSpec, cached)
            }
            var vIndex = synchronized(virtualOggIndexCache) { virtualOggIndexCache.get(cacheKey) }
            if (vIndex != null) {
                val lease = handle.acquireChannel(fileIndex)
                    ?: throw IOException("Failed opening SAF channel (idx=$fileIndex) for RPF9 virtual seek: $uri")
                leasedChannel = lease
                return serveVirtualSeekableMix(dataSpec, vIndex)
            }

            val lease = handle.acquireChannel(fileIndex)
                ?: throw IOException("Failed opening SAF channel (idx=$fileIndex) for RPF9 stream: $uri")
            val hdr = try {
                Rpf9AdatParser.readStreamHeader(lease.channel, adatOffset)
            } catch (t: Throwable) {
                try { lease.close() } catch (_: Throwable) {}
                throw if (t is IOException) t else IOException("Failed reading ADAT header", t)
            }

            if (hdr.dataSize <= MAX_SEEKABLE_DATA_BYTES) {
                val synthesized = lease.use { leased ->
                    synthesizeFullOggOpus(leased.channel, hdr, oggSerial)
                }
                synchronized(seekableOggCache) {
                    seekableOggCache.put(cacheKey, synthesized)
                }
                return serveInRamBytes(dataSpec, synthesized)
            } else {
                vIndex = try {
                    buildVirtualOggIndex(lease.channel, hdr, oggSerial)
                } catch (t: Throwable) {
                    try { lease.close() } catch (_: Throwable) {}
                    throw if (t is IOException) t else IOException("Failed indexing large RPF9 mix", t)
                }
                synchronized(virtualOggIndexCache) {
                    virtualOggIndexCache.put(cacheKey, vIndex)
                }
                leasedChannel = lease
                return serveVirtualSeekableMix(dataSpec, vIndex)
            }
        }

        // Live streaming mode (instant 0xA3 seekMs jump, zero full-track RAM, zero disk cache)
        val liveBaseKey = buildLivePrewarmBaseKey(archiveId, fileIndex, adatOffset)
        prewarmRamCache.takeLiveStart(liveBaseKey, seekMs, PREWARM_SEEK_TOLERANCE_MS)?.let { hit ->
            streamHeader = hit.hdr
            totalPages = hit.totalPages
            nextPageIdx = hit.nextPageIdxAfterPrewarm
            currentFrameCursor = hit.currentFrameCursorAfterPrewarm
            targetStartFrame = hit.targetStartFrame
            oggGranule = hit.oggGranuleAfterPrewarm
            lastWrittenGranule = hit.lastWrittenGranuleAfterPrewarm
            oggPageSeq = hit.oggPageSeqAfterPrewarm
            oggSerial = hit.serial
            eosEmitted = hit.eosEmittedAfterPrewarm
            if (!eosEmitted) {
                lazyChannelArchiveId = archiveId
                lazyChannelFileIndex = fileIndex
            }
            setOutputBuffer(hit.initialOggBytes)
            opened = true
            transferStarted(dataSpec)
            return C.LENGTH_UNSET.toLong()
        }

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
        lastWrittenGranule = 0L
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
    private fun serveVirtualSeekableMix(dataSpec: DataSpec, index: VirtualOggIndex): Long {
        val totalLength = index.totalVirtualBytes
        val startPos = dataSpec.position
        if (startPos < 0L || startPos > totalLength) {
            closeChannelQuietly()
            throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        }
        virtualIndex = index
        virtualRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, totalLength - startPos).coerceAtLeast(0L)
        } else {
            totalLength - startPos
        }

        if (virtualRemaining == 0L) {
            setOutputBuffer(ByteArray(0))
            virtualNextPageIdx = index.totalPages
        } else if (startPos < index.headerBytes.size.toLong()) {
            outBuf = index.headerBytes
            outPos = startPos.toInt()
            outLen = index.headerBytes.size
            virtualNextPageIdx = 0
        } else {
            val targetPageIdx = index.findAdatPageForByteOffset(startPos)
            val pageBytes = loadVirtualOggPageBytes(index, targetPageIdx)
            val relOffset = (startPos - index.pageOggStartOffset[targetPageIdx]).toInt()
                .coerceIn(0, pageBytes.size)
            outBuf = pageBytes
            outPos = relOffset
            outLen = pageBytes.size
            virtualNextPageIdx = targetPageIdx + 1
        }

        opened = true
        transferStarted(dataSpec)
        return virtualRemaining
    }

    @Throws(IOException::class)
    private fun loadVirtualOggPageBytes(index: VirtualOggIndex, pageIdx: Int): ByteArray {
        if (lastRenderedVirtualPageIdx == pageIdx && lastRenderedVirtualPageBytes.isNotEmpty()) {
            return lastRenderedVirtualPageBytes
        }
        val ch = leasedChannel?.channel
            ?: throw IOException("Virtual seekable RPF9 channel closed unexpectedly")
        val rendered = renderVirtualAdatPage(ch, index, pageIdx)
        lastRenderedVirtualPageIdx = pageIdx
        lastRenderedVirtualPageBytes = rendered
        return rendered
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

        // Virtual zero-cache seekable path for > 24 MiB mixes
        val vIdx = virtualIndex
        if (vIdx != null) {
            if (virtualRemaining <= 0L) return C.RESULT_END_OF_INPUT
            while (outPos >= outLen) {
                if (virtualNextPageIdx >= vIdx.totalPages) return C.RESULT_END_OF_INPUT
                val pageBytes = loadVirtualOggPageBytes(vIdx, virtualNextPageIdx++)
                setOutputBuffer(pageBytes)
            }
            val avail = outLen - outPos
            val toCopy = minOf(minOf(length, avail).toLong(), virtualRemaining).toInt()
            if (toCopy <= 0) return C.RESULT_END_OF_INPUT
            System.arraycopy(outBuf, outPos, buffer, offset, toCopy)
            outPos += toCopy
            virtualRemaining -= toCopy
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
        var ch = leasedChannel?.channel
        if (ch == null && !eosEmitted) {
            val archId = lazyChannelArchiveId
            if (archId != null) {
                val acquired = Rpf9StreamRegistry.get(archId)?.acquireChannel(lazyChannelFileIndex)
                if (acquired != null) {
                    leasedChannel = acquired
                    ch = acquired.channel
                }
            }
        }
        if (ch == null) {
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
                    val fg = computeMonotonicEosGranule(
                        granule = oggGranule,
                        totalFrames = hdr.totalFrames,
                        lastWrittenGranule = lastWrittenGranule,
                        startFrameOffset = targetStartFrame
                    )
                    writeOggPage(
                        out = pageOut,
                        headerType = OGG_FLAG_EOS,
                        granulePos = fg,
                        serial = oggSerial,
                        pageSeq = oggPageSeq++,
                        packets = emptyList()
                    )
                    lastWrittenGranule = fg
                }
                return
            }
            val pageGranule = if (isEos) {
                computeMonotonicEosGranule(
                    granule = oggGranule,
                    totalFrames = hdr.totalFrames,
                    lastWrittenGranule = lastWrittenGranule,
                    startFrameOffset = targetStartFrame
                )
            } else {
                oggGranule
            }
            writeOggPage(
                out = pageOut,
                headerType = if (isEos) OGG_FLAG_EOS else 0,
                granulePos = pageGranule,
                serial = oggSerial,
                pageSeq = oggPageSeq++,
                packets = pendingPackets
            )
            lastWrittenGranule = pageGranule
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
        lazyChannelArchiveId = null
        lazyChannelFileIndex = 0
        streamHeader = null
        totalPages = 0
        nextPageIdx = 0
        currentFrameCursor = 0L
        targetStartFrame = 0L
        oggGranule = 0L
        lastWrittenGranule = 0L
        oggPageSeq = 0
        eosEmitted = false
        virtualIndex = null
        virtualRemaining = 0L
        virtualNextPageIdx = 0
        lastRenderedVirtualPageIdx = -1
        lastRenderedVirtualPageBytes = ByteArray(0)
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
        private const val PREWARM_RAM_MAX_BYTES = 6 * 1024 * 1024
        private const val PREWARM_SEEK_TOLERANCE_MS = 3_000L

        private val nextOggSerial = AtomicInteger(0x52504639)

        // Bounded in-RAM LRU for Gen4 ±1 neighbor pre-warmed initial OggS pages & bank waves (zero disk cache).
        internal val prewarmRamCache = Rpf9PrewarmRamCache(PREWARM_RAM_MAX_BYTES)

        internal fun buildLivePrewarmBaseKey(archiveId: String, fileIndex: Int, adatOffset: Long): String =
            "live:$archiveId:$fileIndex:${adatOffset.toString(16)}"

        internal fun buildBankPrewarmKey(
            archiveId: String,
            fileIndex: Int,
            adatOffset: Long,
            dataRelOffset: Int,
            dataSize: Int
        ): String = "bank:$archiveId:$fileIndex:${adatOffset.toString(16)}:${dataRelOffset.toString(16)}:${dataSize.toString(16)}"

        /**
         * Pre-warms a live streamed `0x48` ADAT clip's initial OggS headers + first ADAT page into
         * [prewarmRamCache] (bounded at 6 MiB RAM, zero disk cache). For `> 24 MiB` continuous mixes,
         * also pre-populates [virtualOggIndexCache] if not already warm. Immediately releases its SAF
         * FD lease upon completion to honor [Rpf9StreamRegistry.MAX_OPEN_FDS].
         */
        internal fun prewarmLiveClipOnIo(
            archiveId: String,
            fileIndex: Int,
            adatOffset: Long,
            seekMs: Long
        ): Boolean {
            val handle = Rpf9StreamRegistry.get(archiveId) ?: return false
            val liveBaseKey = buildLivePrewarmBaseKey(archiveId, fileIndex, adatOffset)
            if (prewarmRamCache.hasFreshLiveStart(liveBaseKey, seekMs, PREWARM_SEEK_TOLERANCE_MS)) {
                return true
            }
            return try {
                handle.acquireChannel(fileIndex)?.use { leased ->
                    val hdr = Rpf9AdatParser.readStreamHeader(leased.channel, adatOffset)
                    if (hdr.dataSize > MAX_SEEKABLE_DATA_BYTES) {
                        val vKey = "$archiveId:$fileIndex:${adatOffset.toString(16)}"
                        val existingV = synchronized(virtualOggIndexCache) { virtualOggIndexCache.get(vKey) }
                        if (existingV == null) {
                            val vIdx = buildVirtualOggIndex(leased.channel, hdr, allocateUniqueOggSerial())
                            synchronized(virtualOggIndexCache) {
                                virtualOggIndexCache.put(vKey, vIdx)
                            }
                        }
                    }
                    val entry = buildPrewarmedLiveStart(leased.channel, hdr, seekMs, allocateUniqueOggSerial())
                    prewarmRamCache.putLiveStart(liveBaseKey, entry)
                    true
                } ?: false
            } catch (_: Throwable) {
                false
            }
        }

        /**
         * Pre-warms a single resident `0x76` speech wave slice into [prewarmRamCache] (bounded RAM,
         * zero disk cache), releasing the SAF FD lease immediately.
         */
        internal fun prewarmBankWaveOnIo(
            archiveId: String,
            wave: Rpf9SpeechWaveEntry
        ): Boolean {
            if (wave.dataRelOffset < 0 || wave.dataSize <= 0 || wave.dataSize > MAX_BANK_WAVE_BYTES) {
                return false
            }
            val bankKey = buildBankPrewarmKey(
                archiveId = archiveId,
                fileIndex = wave.fileIndex,
                adatOffset = wave.adatOffset,
                dataRelOffset = wave.dataRelOffset,
                dataSize = wave.dataSize
            )
            if (prewarmRamCache.hasBankWave(bankKey)) return true
            val handle = Rpf9StreamRegistry.get(archiveId) ?: return false
            return try {
                val c55Bytes = handle.acquireChannel(wave.fileIndex)?.use { leased ->
                    Rpf9AdatParser.preadFully(
                        leased.channel,
                        wave.adatOffset + wave.dataRelOffset.toLong(),
                        wave.dataSize
                    )
                } ?: return false
                if (c55Bytes.isEmpty()) return false
                val synthesized = synthesizeBankWaveOggOpus(
                    c55Bytes = c55Bytes,
                    channels = wave.channels,
                    sampleRate = wave.sampleRate,
                    totalFrames = wave.totalFrames,
                    serial = allocateUniqueOggSerial()
                )
                prewarmRamCache.putBankWave(bankKey, PrewarmedBankWave(synthesized))
                true
            } catch (_: Throwable) {
                false
            }
        }

        @Throws(IOException::class)
        internal fun buildPrewarmedLiveStart(
            channel: FileChannel,
            hdr: Rpf9AdatParser.AdatStreamHeader,
            seekMs: Long,
            serial: Int
        ): PrewarmedLiveStart {
            val totalPages = ((hdr.dataSize.toLong() + hdr.blockSize.toLong() - 1L) / hdr.blockSize.toLong()).toInt()
                .coerceAtLeast(1)
            val channelsLong = hdr.channels.toLong().coerceAtLeast(1L)
            val maxSeekFrame = (hdr.totalFrames - hdr.sampleRate.toLong()).coerceAtLeast(0L)
            val rawTargetFrame = ((seekMs.coerceAtLeast(0L) * hdr.sampleRate.toLong()) / 1000L)
                .coerceIn(0L, maxSeekFrame)
            val targetStartFrame = if (rawTargetFrame > 1920L) rawTargetFrame - 1920L else rawTargetFrame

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

            var nextPageIdx = startPage
            var currentFrameCursor = pageStartFrame
            var oggGranule = 0L
            var lastWrittenGranule = 0L
            var oggPageSeq = 0
            var eosEmitted = false

            val out = ByteArrayOutputStream(65_536)
            writeOggPage(
                out = out,
                headerType = OGG_FLAG_BOS,
                granulePos = 0L,
                serial = serial,
                pageSeq = oggPageSeq++,
                packets = listOf(buildOpusHead(hdr.channels, hdr.sampleRate))
            )
            writeOggPage(
                out = out,
                headerType = 0,
                granulePos = 0L,
                serial = serial,
                pageSeq = oggPageSeq++,
                packets = listOf(buildOpusTags())
            )

            val pendingPackets = ArrayList<ByteArray>(PACKETS_PER_OGG_PAGE)
            var pendingSegments = 0

            fun flushPackets(isEos: Boolean) {
                if (pendingPackets.isEmpty()) {
                    if (isEos) {
                        val fg = computeMonotonicEosGranule(
                            granule = oggGranule,
                            totalFrames = hdr.totalFrames,
                            lastWrittenGranule = lastWrittenGranule,
                            startFrameOffset = targetStartFrame
                        )
                        writeOggPage(out, OGG_FLAG_EOS, fg, serial, oggPageSeq++, emptyList())
                        lastWrittenGranule = fg
                    }
                    return
                }
                val pageGranule = if (isEos) {
                    computeMonotonicEosGranule(
                        granule = oggGranule,
                        totalFrames = hdr.totalFrames,
                        lastWrittenGranule = lastWrittenGranule,
                        startFrameOffset = targetStartFrame
                    )
                } else {
                    oggGranule
                }
                writeOggPage(
                    out = out,
                    headerType = if (isEos) OGG_FLAG_EOS else 0,
                    granulePos = pageGranule,
                    serial = serial,
                    pageSeq = oggPageSeq++,
                    packets = pendingPackets
                )
                lastWrittenGranule = pageGranule
                pendingPackets.clear()
                pendingSegments = 0
            }

            val headersSize = out.size()
            while (nextPageIdx < totalPages && out.size() == headersSize) {
                val pageIdx = nextPageIdx++
                val isLastAdatPage = (pageIdx == totalPages - 1)
                val pageRelOff = pageIdx.toLong() * hdr.blockSize.toLong()
                val pageLen = minOf(hdr.blockSize.toLong(), hdr.dataSize.toLong() - pageRelOff).toInt()
                if (pageLen <= 0) break

                val pageBytes = Rpf9AdatParser.preadFully(channel, hdr.dataAbsOffset + pageRelOff, pageLen)
                if (pageBytes.isEmpty()) break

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

            return PrewarmedLiveStart(
                hdr = hdr,
                seekMs = seekMs.coerceAtLeast(0L),
                totalPages = totalPages,
                targetStartFrame = targetStartFrame,
                nextPageIdxAfterPrewarm = nextPageIdx,
                currentFrameCursorAfterPrewarm = currentFrameCursor,
                oggGranuleAfterPrewarm = oggGranule,
                lastWrittenGranuleAfterPrewarm = lastWrittenGranule,
                oggPageSeqAfterPrewarm = oggPageSeq,
                eosEmittedAfterPrewarm = eosEmitted,
                serial = serial,
                initialOggBytes = out.toByteArray()
            )
        }

        fun clearPrewarmCache() {
            prewarmRamCache.clear()
        }

        /**
         * Allocates a monotonically unique RFC 3533 Ogg bitstream serial number per stream open,
         * preventing serial collisions across queued or back-to-back ExoPlayer playlist items.
         */
        internal fun allocateUniqueOggSerial(): Int = nextOggSerial.getAndIncrement()

        /**
         * Computes an exact, monotonic RFC 7845 EOS granule position clamped to the stream's
         * declared frame length (plus Opus pre-skip) when starting from 0, and never less than
         * [lastWrittenGranule].
         */
        internal fun computeMonotonicEosGranule(
            granule: Long,
            totalFrames: Long,
            lastWrittenGranule: Long,
            startFrameOffset: Long = 0L
        ): Long {
            val target = if (totalFrames > 0L) {
                val remainingFrames = (totalFrames - startFrameOffset).coerceAtLeast(0L)
                minOf(granule, remainingFrames + OPUS_PRE_SKIP.toLong())
            } else {
                granule
            }
            return target.coerceAtLeast(lastWrittenGranule)
        }

        /**
         * Pre-opens the SAF `FileChannel` into the bounded 6-FD LRU pool on an IO thread and
         * validates the ADAT stream header (when [adatOffset] >= 0) so subsequent ExoPlayer
         * `open()` calls hit an already-hot FD without stalling station switchovers.
         */
        internal fun warmChannelHeaderOnIo(
            archiveId: String,
            fileIndex: Int,
            adatOffset: Long = -1L
        ) {
            val handle = Rpf9StreamRegistry.get(archiveId) ?: return
            try {
                handle.acquireChannel(fileIndex)?.use { leased ->
                    if (adatOffset >= 0L) {
                        Rpf9AdatParser.readStreamHeader(leased.channel, adatOffset)
                    }
                }
            } catch (_: Throwable) {
                // Best-effort warmup; actual ExoPlayer open() will handle any real IO error
            }
        }

        // Bounded in-RAM LRU for instant Tracklist Ogg binary-search seeking (zero disk cache).
        private val seekableOggCache = object : LruCache<String, ByteArray>(28 * 1024 * 1024) {
            override fun sizeOf(key: String, value: ByteArray): Int = value.size
        }

        // Compact RAM index LRU for > 24 MiB continuous mixes (< 8 KiB per mix, zero disk cache).
        private val virtualOggIndexCache = LruCache<String, VirtualOggIndex>(16)

        /**
         * Compact per-ADAT-page virtual Ogg Opus layout index for `> 24 MiB` continuous mixes.
         * Allows O(log N) byte-offset lookup and on-demand single-page (`512 KiB`) synthesis that is
         * byte-for-byte identical to [synthesizeFullOggOpus] with zero disk cache and `< 16 KiB` RAM.
         */
        internal class VirtualOggIndex(
            val hdr: Rpf9AdatParser.AdatStreamHeader,
            val serial: Int,
            val totalPages: Int,
            val headerBytes: ByteArray,
            val pageOggStartOffset: LongArray, // size = totalPages + 1
            val pageStartGranule: LongArray,   // size = totalPages
            val pageStartOggSeq: IntArray      // size = totalPages
        ) {
            val totalVirtualBytes: Long get() = pageOggStartOffset[totalPages]

            fun findAdatPageForByteOffset(bytePos: Long): Int {
                var lo = 0
                var hi = totalPages - 1
                var best = 0
                while (lo <= hi) {
                    val mid = (lo + hi) ushr 1
                    if (pageOggStartOffset[mid] <= bytePos) {
                        best = mid
                        lo = mid + 1
                    } else {
                        hi = mid - 1
                    }
                }
                return best
            }
        }

        /**
         * Scans ADAT packet headers (one 512 KiB reusable buffer at a time, zero CRC/Ogg allocation)
         * to build the exact deterministic [VirtualOggIndex] for any `0x48` streamed ADAT.
         */
        @Throws(IOException::class)
        internal fun buildVirtualOggIndex(
            channel: FileChannel,
            hdr: Rpf9AdatParser.AdatStreamHeader,
            serial: Int
        ): VirtualOggIndex {
            val totalPages = ((hdr.dataSize.toLong() + hdr.blockSize.toLong() - 1L) / hdr.blockSize.toLong()).toInt()
                .coerceAtLeast(1)

            val hdrOut = ByteArrayOutputStream(256)
            var pageSeq = 0
            writeOggPage(
                out = hdrOut,
                headerType = OGG_FLAG_BOS,
                granulePos = 0L,
                serial = serial,
                pageSeq = pageSeq++,
                packets = listOf(buildOpusHead(hdr.channels, hdr.sampleRate))
            )
            writeOggPage(
                out = hdrOut,
                headerType = 0,
                granulePos = 0L,
                serial = serial,
                pageSeq = pageSeq++,
                packets = listOf(buildOpusTags())
            )
            val headerBytes = hdrOut.toByteArray()

            val pageOggStart = LongArray(totalPages + 1)
            val pageGranuleStart = LongArray(totalPages)
            val pageSeqStart = IntArray(totalPages)

            var virtualByteCursor = headerBytes.size.toLong()
            var granule = 0L

            for (pageIdx in 0 until totalPages) {
                pageOggStart[pageIdx] = virtualByteCursor
                pageGranuleStart[pageIdx] = granule
                pageSeqStart[pageIdx] = pageSeq

                val isLastAdatPage = (pageIdx == totalPages - 1)
                val relOff = pageIdx.toLong() * hdr.blockSize.toLong()
                val pageLen = minOf(hdr.blockSize.toLong(), hdr.dataSize.toLong() - relOff).toInt()
                val pageBytes = if (pageLen > 0) {
                    Rpf9AdatParser.preadFully(channel, hdr.dataAbsOffset + relOff, pageLen)
                } else {
                    ByteArray(0)
                }

                var pendingCount = 0
                var pendingSegs = 0
                var pendingPayload = 0

                fun accountFlush(isEos: Boolean) {
                    if (pendingCount == 0) {
                        if (isEos) {
                            virtualByteCursor += 27L
                            pageSeq++
                        }
                        return
                    }
                    virtualByteCursor += (27 + pendingSegs + pendingPayload).toLong()
                    pageSeq++
                    pendingCount = 0
                    pendingSegs = 0
                    pendingPayload = 0
                }

                if (pageBytes.isNotEmpty()) {
                    extractStem0Packets(pageBytes) { pktBuf, pktOff, pktLen ->
                        val segs = (pktLen / 255) + 1
                        if (pendingCount >= PACKETS_PER_OGG_PAGE || pendingSegs + segs > 255) {
                            accountFlush(isEos = false)
                        }
                        pendingCount++
                        pendingSegs += segs
                        pendingPayload += pktLen
                        granule += Rpf9AdatParser.opusPacketFrames48k(pktBuf, pktOff, pktLen).toLong()
                    }
                }
                if (isLastAdatPage) {
                    accountFlush(isEos = true)
                } else if (pendingCount > 0) {
                    accountFlush(isEos = false)
                }
            }
            pageOggStart[totalPages] = virtualByteCursor

            return VirtualOggIndex(
                hdr = hdr,
                serial = serial,
                totalPages = totalPages,
                headerBytes = headerBytes,
                pageOggStartOffset = pageOggStart,
                pageStartGranule = pageGranuleStart,
                pageStartOggSeq = pageSeqStart
            )
        }

        /**
         * Renders ONLY the single ADAT page [pageIdx] into RFC 7845 Ogg Opus pages matching the
         * exact byte offsets, `granulePosition`s, `pageSeq`s, and CRC-32s indexed in [index].
         */
        @Throws(IOException::class)
        internal fun renderVirtualAdatPage(
            channel: FileChannel,
            index: VirtualOggIndex,
            pageIdx: Int
        ): ByteArray {
            val hdr = index.hdr
            val isLastAdatPage = (pageIdx == index.totalPages - 1)
            val expectedLen = (index.pageOggStartOffset[pageIdx + 1] - index.pageOggStartOffset[pageIdx])
                .toInt()
                .coerceAtLeast(64)
            val out = ByteArrayOutputStream(expectedLen)

            val relOff = pageIdx.toLong() * hdr.blockSize.toLong()
            val pageLen = minOf(hdr.blockSize.toLong(), hdr.dataSize.toLong() - relOff).toInt()
            val pageBytes = if (pageLen > 0) {
                Rpf9AdatParser.preadFully(channel, hdr.dataAbsOffset + relOff, pageLen)
            } else {
                ByteArray(0)
            }

            var granule = index.pageStartGranule[pageIdx]
            var lastWrittenGranule = granule
            var pageSeq = index.pageStartOggSeq[pageIdx]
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

            fun flushSlices(isEos: Boolean) {
                if (pendingCount == 0) {
                    if (isEos) {
                        val fg = computeEosGranule()
                        writeOggPage(out, OGG_FLAG_EOS, fg, index.serial, pageSeq++, emptyList())
                        lastWrittenGranule = fg
                    }
                    return
                }
                val pg = if (isEos) computeEosGranule() else granule
                writeOggPageFromSlices(
                    out = out,
                    headerType = if (isEos) OGG_FLAG_EOS else 0,
                    granulePos = pg,
                    serial = index.serial,
                    pageSeq = pageSeq++,
                    srcBuf = pageBytes,
                    offsets = pendingOffsets,
                    lengths = pendingLengths,
                    count = pendingCount
                )
                lastWrittenGranule = pg
                pendingCount = 0
                pendingSegs = 0
            }

            if (pageBytes.isNotEmpty()) {
                extractStem0Packets(pageBytes) { pktBuf, pktOff, pktLen ->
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
            }
            if (isLastAdatPage) {
                flushSlices(isEos = true)
            } else if (pendingCount > 0) {
                flushSlices(isEos = false)
            }
            return out.toByteArray()
        }

        /**
         * Pure JVM-testable byte-range reader over a [VirtualOggIndex] + [FileChannel], mirroring
         * [serveVirtualSeekableMix] + [read] without requiring Android `DataSpec`/`Uri` runtime state.
         */
        @Throws(IOException::class)
        internal fun readVirtualRange(
            channel: FileChannel,
            index: VirtualOggIndex,
            position: Long,
            length: Int
        ): ByteArray {
            if (position < 0L || position > index.totalVirtualBytes || length <= 0) return ByteArray(0)
            val toRead = minOf(length.toLong(), index.totalVirtualBytes - position).toInt()
            val result = ByteArray(toRead)
            var dst = 0
            var curPos = position
            while (dst < toRead) {
                val srcBuf: ByteArray
                val srcOff: Int
                if (curPos < index.headerBytes.size.toLong()) {
                    srcBuf = index.headerBytes
                    srcOff = curPos.toInt()
                } else {
                    val pIdx = index.findAdatPageForByteOffset(curPos)
                    srcBuf = renderVirtualAdatPage(channel, index, pIdx)
                    srcOff = (curPos - index.pageOggStartOffset[pIdx]).toInt()
                }
                val avail = srcBuf.size - srcOff
                if (avail <= 0) break
                val copy = minOf(toRead - dst, avail)
                System.arraycopy(srcBuf, srcOff, result, dst, copy)
                dst += copy
                curPos += copy.toLong()
            }
            return if (dst == toRead) result else result.copyOf(dst)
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
            return com.sc.gtradio.media.core.Gen3NativeTurbo.oggCrc32(page, 0, page.size)
        }
    }
}

internal data class PrewarmedLiveStart(
    val hdr: Rpf9AdatParser.AdatStreamHeader,
    val seekMs: Long,
    val totalPages: Int,
    val targetStartFrame: Long,
    val nextPageIdxAfterPrewarm: Int,
    val currentFrameCursorAfterPrewarm: Long,
    val oggGranuleAfterPrewarm: Long,
    val lastWrittenGranuleAfterPrewarm: Long,
    val oggPageSeqAfterPrewarm: Int,
    val eosEmittedAfterPrewarm: Boolean,
    val serial: Int,
    val initialOggBytes: ByteArray
)

internal data class PrewarmedBankWave(
    val oggBytes: ByteArray
)

/**
 * Pure JVM-testable bounded in-RAM LRU cache for Gen4 `±1` neighbor pre-warming.
 * Enforces a strict byte cap (`maxBytes`, default 6 MiB) with zero disk audio cache.
 */
internal class Rpf9PrewarmRamCache(
    val maxBytes: Int = 6 * 1024 * 1024
) {
    private sealed class Entry(val byteSize: Int) {
        class Live(val payload: PrewarmedLiveStart) : Entry(payload.initialOggBytes.size)
        class Bank(val payload: PrewarmedBankWave) : Entry(payload.oggBytes.size)
    }

    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var usedBytes: Int = 0

    @Synchronized
    fun currentBytes(): Int = usedBytes

    @Synchronized
    fun entryCount(): Int = entries.size

    @Synchronized
    fun putLiveStart(baseKey: String, payload: PrewarmedLiveStart): Boolean {
        val size = payload.initialOggBytes.size
        if (size <= 0 || size > maxBytes) return false
        insertLocked(baseKey, Entry.Live(payload))
        return true
    }

    @Synchronized
    fun hasFreshLiveStart(baseKey: String, requestedSeekMs: Long, toleranceMs: Long): Boolean {
        val e = entries[baseKey] as? Entry.Live ?: return false
        return kotlin.math.abs(e.payload.seekMs - requestedSeekMs) <= toleranceMs
    }

    @Synchronized
    fun takeLiveStart(baseKey: String, requestedSeekMs: Long, toleranceMs: Long): PrewarmedLiveStart? {
        val e = entries[baseKey] as? Entry.Live ?: return null
        if (kotlin.math.abs(e.payload.seekMs - requestedSeekMs) > toleranceMs) return null
        entries.remove(baseKey)
        usedBytes = (usedBytes - e.byteSize).coerceAtLeast(0)
        return e.payload
    }

    @Synchronized
    fun putBankWave(bankKey: String, payload: PrewarmedBankWave): Boolean {
        val size = payload.oggBytes.size
        if (size <= 0 || size > maxBytes) return false
        insertLocked(bankKey, Entry.Bank(payload))
        return true
    }

    @Synchronized
    fun hasBankWave(bankKey: String): Boolean = entries[bankKey] is Entry.Bank

    @Synchronized
    fun takeBankWave(bankKey: String): PrewarmedBankWave? {
        val e = entries[bankKey] as? Entry.Bank ?: return null
        entries.remove(bankKey)
        usedBytes = (usedBytes - e.byteSize).coerceAtLeast(0)
        return e.payload
    }

    @Synchronized
    fun clear() {
        entries.clear()
        usedBytes = 0
    }

    private fun insertLocked(key: String, entry: Entry) {
        val prev = entries.remove(key)
        if (prev != null) {
            usedBytes = (usedBytes - prev.byteSize).coerceAtLeast(0)
        }
        entries[key] = entry
        usedBytes += entry.byteSize
        val iter = entries.entries.iterator()
        while (usedBytes > maxBytes && iter.hasNext()) {
            val eldest = iter.next()
            usedBytes = (usedBytes - eldest.value.byteSize).coerceAtLeast(0)
            iter.remove()
        }
    }
}
