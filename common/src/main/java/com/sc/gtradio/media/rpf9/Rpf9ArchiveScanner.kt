package com.sc.gtradio.media.rpf9

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.core.DjMarkerWindow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.Inflater

/**
 * Resolved playable RPF9 clip descriptor carrying exact byte location inside intact `audio.rpf`,
 * unencrypted stream properties, and parsed `0xBD` timeline markers.
 */
data class Rpf9ClipEntry(
    val soundHash: Int,
    val containerHash29: Int,
    val adatOffset: Long,
    val adatSize: Int,
    val durationMs: Long,
    val channels: Int,
    val sampleRate: Int,
    val stemCount: Int,
    val asciiHint: String,
    val artistHint: String,
    val trackMarkers: List<Rpf9AdatParser.TrackIdMarker>,
    val djWindow: DjMarkerWindow
) {
    val primaryTrackId: Int
        get() = trackMarkers.firstOrNull { it.trackId > 1 && it.trackId != SENTINEL_EMPTY_TRACKID }?.trackId ?: -1

    fun hasMultipleDistinctTracks(): Boolean {
        var first = -1
        for (m in trackMarkers) {
            val tid = m.trackId
            if (tid <= 1 || tid == SENTINEL_EMPTY_TRACKID) continue
            if (first == -1) {
                first = tid
            } else if (tid != first) {
                return true
            }
        }
        return false
    }

    /**
     * Resolves the active `0xBD` `trackid` for a clip at [positionMs].
     * - For continuous mixes / multi-track streams, selects the latest marker at or before
     *   `positionMs + 250 ms` (with a 5-second look-ahead at stream start if the first marker
     *   is slightly offset from `0 ms`).
     * - For single-song clips, returns [primaryTrackId] immediately regardless of intro/outro markers.
     */
    fun resolveActiveTrackId(positionMs: Long, isContinuousMix: Boolean): Int {
        if (!isContinuousMix && !hasMultipleDistinctTracks()) {
            return primaryTrackId
        }
        if (trackMarkers.isEmpty()) return -1
        var activeTid = -1
        for (m in trackMarkers) {
            if (m.timeMs <= positionMs + 250L) {
                activeTid = m.trackId
            } else {
                break
            }
        }
        if (activeTid == -1) {
            val first = trackMarkers[0]
            if (first.timeMs <= positionMs + 5_000L && first.trackId > 1 && first.trackId != SENTINEL_EMPTY_TRACKID) {
                return first.trackId
            }
        }
        return activeTid
    }

    companion object {
        const val SENTINEL_EMPTY_TRACKID = 6666
    }
}

data class Rpf9TrackListEntry(
    val trackListHash: Int,
    val category: Rpf9RelParser.TrackCategory,
    val clips: List<Rpf9ClipEntry>
)

data class Rpf9TalkEpisodeEntry(
    val trackListHash: Int,
    val showTrackId: Int,
    val episodeNumber: Int,
    val parts: List<Rpf9ClipEntry>
) {
    val totalDurationMs: Long
        get() = parts.sumOf { it.durationMs.coerceAtLeast(0L) }
}

data class Rpf9TalkShowEntry(
    val showTrackId: Int,
    val showId: String,
    val showTitle: String,
    val episodes: List<Rpf9TalkEpisodeEntry>
) {
    val totalDurationMs: Long
        get() = episodes.sumOf { it.totalDurationMs }
}

data class Rpf9StationEntry(
    val stationHash: Int,
    val displayNameHash: Int,
    val displayName: String,
    val wheelPosition: Int,
    val volumeOffsetDb: Float,
    val isTalkStation: Boolean,
    val isContinuousMix: Boolean,
    val trackLists: List<Rpf9TrackListEntry>,
    val talkShows: List<Rpf9TalkShowEntry> = emptyList()
)

data class Rpf9PodcastShowEntry(
    val channelId: String,
    val displayName: String,
    val episodes: List<Rpf9ClipEntry>
)

data class Rpf9MixEntry(
    val channelId: String,
    val displayName: String,
    val clips: List<Rpf9ClipEntry>
)

/**
 * Complete resolved RPF9 series index hydrated either from a zero-decryption fast-hop scan
 * or in < 50 ms from the persistent binary index cache.
 */
data class Rpf9SeriesIndex(
    val archiveId: String,
    val audioRpfUri: Uri,
    val dataRpfUri: Uri?,
    val stations: List<Rpf9StationEntry>,
    val sharedAdverts: List<Rpf9ClipEntry>,
    val sharedNews: List<Rpf9ClipEntry>,
    val podcasts: List<Rpf9PodcastShowEntry>,
    val mixes: List<Rpf9MixEntry>,
    val trackTitlesById: Map<Int, String>,
    val trackArtistsById: Map<Int, String>,
    val channelRosterIds: List<String> = emptyList()
) {
    fun getStationByHash(stationHash: Int): Rpf9StationEntry? =
        stations.firstOrNull { it.stationHash == stationHash }

    fun hasPodcasts(): Boolean = Rpf9MetadataRepository.shouldShowPodcastsSection(podcasts)

    fun getPodcastByChannelId(channelId: String): Rpf9PodcastShowEntry? =
        podcasts.firstOrNull { it.channelId == channelId }
}

/**
 * Thread-safe registry mapping `rpf9://` archive IDs to SAF `audio.rpf` handles so
 * [Rpf9StreamingDataSource] can open `ParcelFileDescriptor` + `FileChannel` lazily.
 */
object Rpf9StreamRegistry {
    const val SCHEME = "rpf9"

    data class Handle(
        val context: Context,
        val archiveId: String,
        val audioRpfUri: Uri
    ) {
        fun openPfd(): ParcelFileDescriptor? = try {
            context.contentResolver.openFileDescriptor(audioRpfUri, "r")
        } catch (e: Exception) {
            GTRadioLogger.log("Rpf9StreamRegistry: Failed opening PFD for $audioRpfUri", e)
            null
        }
    }

    private val handles = ConcurrentHashMap<String, Handle>()

    fun register(context: Context, audioRpfUri: Uri): String {
        val archiveId = computeArchiveId(audioRpfUri)
        handles[archiveId] = Handle(context.applicationContext, archiveId, audioRpfUri)
        return archiveId
    }

    fun get(archiveId: String): Handle? = handles[archiveId]

    fun computeArchiveId(audioRpfUri: Uri): String {
        val h = Rpf9TextTableParser.joaat(audioRpfUri.toString())
        return String.format(Locale.ROOT, "%08x", h)
    }

    fun buildStreamUri(
        archiveId: String,
        adatOffset: Long,
        seekMs: Long = 0L,
        seekable: Boolean = false
    ): Uri {
        val b = Uri.Builder()
            .scheme(SCHEME)
            .authority("adat")
            .appendPath(archiveId)
            .appendPath(adatOffset.toString(16))
        if (seekMs > 0L) {
            b.appendQueryParameter("seekMs", seekMs.toString())
        }
        if (seekable) {
            b.appendQueryParameter("seekable", "1")
        }
        return b.build()
    }
}

/**
 * Pure-Kotlin, zero-decryption RPF9 scanner & persistent binary index cache.
 *
 * Pipeline (ZERO hardcoded offsets, ZERO external key files, ZERO TOC decryption):
 * - Step A: Locate 18-entry unencrypted config `9FPR` in `audio.rpf` and reassemble 64 KiB zlib/raw chunks
 *           in RAM (`music_common` v86, `sounds_common` v166, `config/packlist`).
 * - Step B: Stream `data.rpf` (if present) via 8 MiB sliding windows with 64-byte zlib header peek,
 *           early-stopping once `channel_roster` (`RBF0`), `english_main` (`0DRP`), and
 *           `trackid_index + trackid_strings` (`0DRP`) are verified.
 * - Step C: 4 KiB-aligned fast-hop `ADAT` scan across `audio.rpf` via `FileChannel`, seeking past
 *           `0x55` audio payloads (~0.31% bytes read) and matching 100% of `StreamingSound` entries via
 *           `(cid12.containerNameHash & 0x1FFFFFFF) == ADAT.0x48.streamId` + `|durMs| <= 1 ms`.
 */
object Rpf9ArchiveScanner {

    private const val CACHE_MAGIC = 0x58493952 // "R9IX" LE
    private const val CACHE_FORMAT_VERSION = 4

    const val MIN_TALK_EPISODE_PART_MS = 60_000L

    private const val SECTOR_ALIGN = 2048L
    private const val PAGE_ALIGN = 4096L
    private const val ZLIB_CHUNK_SIZE = 65_536

    private val HASH_FLASH_FM = Rpf9TextTableParser.joaat("radio_flash_fm")
    private val HASH_MIX_VERIFY = Rpf9TextTableParser.joaat("audio_mix_haitian")
    private val HASH_TRACK_1302S = Rpf9TextTableParser.joaat("1302s")

    private val memoryCache = ConcurrentHashMap<String, Rpf9SeriesIndex>()
    private val scanLocks = ConcurrentHashMap<String, Any>()

    /**
     * Pure signature check: returns true iff [uri] starts with `9FPR` (`0x52504639` LE).
     */
    fun isRpf9Archive(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.openInputStream(uri)?.use { ins ->
                val hdr = ByteArray(4)
                val n = ins.read(hdr)
                n == 4 &&
                    hdr[0] == '9'.code.toByte() &&
                    hdr[1] == 'F'.code.toByte() &&
                    hdr[2] == 'P'.code.toByte() &&
                    hdr[3] == 'R'.code.toByte()
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    fun invalidateMemoryCache() {
        memoryCache.clear()
    }

    /**
     * Returns all currently memory-cached or persistently cached RPF9 series indices for
     * offline bulk album art scanning. Returns an empty list on devices without RPF9 installed.
     */
    fun getCachedIndicesForBulkScan(context: Context): List<Rpf9SeriesIndex> {
        val inMemory = memoryCache.values.toList()
        if (inMemory.isNotEmpty()) return inMemory
        val dir = context.applicationContext.filesDir ?: return emptyList()
        val cacheFiles = dir.listFiles { f ->
            f.isFile && f.name.startsWith("rpf9_index_cache_") && f.name.endsWith(".bin")
        } ?: return emptyList()
        if (cacheFiles.isEmpty()) return emptyList()
        val loaded = ArrayList<Rpf9SeriesIndex>(cacheFiles.size)
        for (file in cacheFiles) {
            val archiveId = file.name.removePrefix("rpf9_index_cache_").removeSuffix(".bin")
            readBinaryCacheFromFile(
                file = file,
                archiveId = archiveId,
                audioRpfUri = Uri.EMPTY,
                dataRpfUri = null,
                expectedCacheKey = null
            )?.let { loaded.add(it) }
        }
        return loaded
    }

    /**
     * Loads the [Rpf9SeriesIndex] from in-memory cache, persistent binary cache (`< 50 ms`),
     * or executes the full zero-decryption fast-hop scan and caches the result.
     */
    fun loadOrScan(
        context: Context,
        audioRpfUri: Uri,
        dataRpfUri: Uri?
    ): Rpf9SeriesIndex? {
        val appCtx = context.applicationContext
        val archiveId = Rpf9StreamRegistry.register(appCtx, audioRpfUri)
        memoryCache[archiveId]?.let { return it }

        val lock = scanLocks.computeIfAbsent(archiveId) { Any() }
        synchronized(lock) {
            memoryCache[archiveId]?.let { return it }

            val audioSig = queryFileSignature(appCtx, audioRpfUri)
            val dataSig = dataRpfUri?.let { queryFileSignature(appCtx, it) } ?: "none"
            val cacheKey = "${archiveId}_${audioSig}_${dataSig}"

            readBinaryCache(appCtx, archiveId, audioRpfUri, dataRpfUri, cacheKey)?.let { cached ->
                memoryCache[archiveId] = cached
                return cached
            }

            val scanned = scanFromArchives(appCtx, archiveId, audioRpfUri, dataRpfUri) ?: return null
            writeBinaryCache(appCtx, archiveId, cacheKey, scanned)
            memoryCache[archiveId] = scanned
            return scanned
        }
    }

    private fun queryFileSignature(context: Context, uri: Uri): String {
        var size = -1L
        var mtime = 0L
        try {
            if (uri.scheme == "file") {
                val f = File(uri.path ?: "")
                if (f.exists()) {
                    size = f.length()
                    mtime = f.lastModified()
                }
            } else {
                context.contentResolver.query(
                    uri,
                    arrayOf(
                        android.provider.DocumentsContract.Document.COLUMN_SIZE,
                        android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED
                    ),
                    null,
                    null,
                    null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        if (!c.isNull(0)) size = c.getLong(0)
                        if (!c.isNull(1)) mtime = c.getLong(1)
                    }
                }
                if (size < 0L) {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        size = pfd.statSize
                    }
                }
            }
        } catch (_: Exception) {
        }
        return "${size}_$mtime"
    }

    private data class StepAResult(
        val configRpfOffset: Long,
        val nextRpfOffset: Long,
        val musicRelBytes: ByteArray,
        val soundsRelBytes: ByteArray,
        val packList: List<String>
    )

    private fun alignUp(v: Long, a: Long): Long = (v + a - 1L) and (a - 1L).inv()
    private fun alignUpInt(v: Int, a: Int): Int = (v + a - 1) and (a - 1).inv()

    private fun isZlibHeader(buf: ByteArray, off: Int): Boolean {
        if (off < 0 || off + 2 > buf.size) return false
        val cmf = buf[off].toInt() and 0xFF
        if (cmf != 0x78) return false
        val flg = buf[off + 1].toInt() and 0xFF
        return (flg == 0x01 || flg == 0x5E || flg == 0x9C || flg == 0xDA) &&
            (((cmf shl 8) or flg) % 31 == 0)
    }

    /**
     * Inflates a single zlib stream starting at [startOff] in [raw] up to [maxOutputBytes] (optional).
     * Returns `Pair(decompressedBytes, compressedBytesConsumed)` or `null` if invalid.
     */
    private fun inflateOneStream(
        raw: ByteArray,
        startOff: Int,
        maxWindow: Int = raw.size - startOff,
        peekLimit: Int = -1
    ): Pair<ByteArray, Int>? {
        val avail = minOf(maxWindow, raw.size - startOff)
        if (avail < 6 || !isZlibHeader(raw, startOff)) return null

        val inflater = Inflater()
        return try {
            inflater.setInput(raw, startOff, avail)
            if (peekLimit > 0) {
                val peek = ByteArray(peekLimit)
                var total = 0
                while (total < peekLimit && !inflater.finished() && !inflater.needsInput()) {
                    val n = inflater.inflate(peek, total, peekLimit - total)
                    if (n <= 0) break
                    total += n
                }
                if (total <= 0) null else Pair(peek.copyOf(total), inflater.totalIn)
            } else {
                val baos = ByteArrayOutputStream(minOf(ZLIB_CHUNK_SIZE, avail * 3))
                val tmp = ByteArray(16_384)
                while (!inflater.finished()) {
                    val n = inflater.inflate(tmp)
                    if (n > 0) {
                        baos.write(tmp, 0, n)
                    } else if (inflater.needsInput() || inflater.needsDictionary()) {
                        return null
                    }
                }
                Pair(baos.toByteArray(), inflater.totalIn)
            }
        } catch (_: Exception) {
            null
        } finally {
            inflater.end()
        }
    }

    /**
     * Step A: Scans `2048 B`-aligned `9FPR` headers in `audio.rpf` for the 18-entry unencrypted
     * config archive and reassembles its multi-chunk 64 KiB zlib/raw files in RAM.
     */
    private fun runStepAConfigBootstrap(channel: FileChannel, fileSize: Long): StepAResult? {
        var cfgOff = -1L
        var cfgTocEnd = 0L
        var off = SECTOR_ALIGN

        while (off + 64L <= fileSize) {
            val hdr = Rpf9AdatParser.preadFully(channel, off, 64)
            if (hdr.size < 64) break
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.getInt(0) == Rpf9AdatParser.MAGIC_RPF9) {
                val tocEnd = bb.getInt(4).toLong() and 0xFFFFFFFFL
                val entries = bb.getInt(36)
                if (entries == 18) {
                    val ds = off + alignUp(tocEnd, PAGE_ALIGN)
                    if (ds + 64L <= fileSize) {
                        val probe = Rpf9AdatParser.preadFully(channel, ds, 4096)
                        if (isZlibHeader(probe, 0) && inflateOneStream(probe, 0, probe.size, peekLimit = 32) != null) {
                            cfgOff = off
                            cfgTocEnd = tocEnd
                            break
                        }
                    }
                }
            }
            off += SECTOR_ALIGN
        }
        if (cfgOff < 0L) {
            GTRadioLogger.w("Rpf9ArchiveScanner: Failed to locate 18-entry config archive in audio.rpf")
            return null
        }

        val dataStart = cfgOff + alignUp(cfgTocEnd, PAGE_ALIGN)
        var nextRpfOff = fileSize
        val sliceOut = ByteArrayOutputStream(20 * 1024 * 1024)
        var cur = dataStart
        val readBufSize = 4 * 1024 * 1024
        while (cur < fileSize) {
            val toRead = minOf(readBufSize.toLong(), fileSize - cur).toInt()
            val blk = Rpf9AdatParser.preadFully(channel, cur, toRead)
            if (blk.isEmpty()) break
            var foundAt = -1
            var i = 0
            while (i + 40 <= blk.size) {
                if (blk[i] == '9'.code.toByte() &&
                    blk[i + 1] == 'F'.code.toByte() &&
                    blk[i + 2] == 'P'.code.toByte() &&
                    blk[i + 3] == 'R'.code.toByte()
                ) {
                    val ver = ByteBuffer.wrap(blk, i + 32, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    if (ver in 0x10000..0x10020) {
                        foundAt = i
                        nextRpfOff = cur + i.toLong()
                        break
                    }
                }
                i += SECTOR_ALIGN.toInt()
            }
            if (foundAt >= 0) {
                sliceOut.write(blk, 0, foundAt)
                break
            }
            sliceOut.write(blk)
            cur += blk.size.toLong()
        }

        val rawCfg = sliceOut.toByteArray()
        val n = rawCfg.size
        var pos = 0
        var musicRel: ByteArray? = null
        var soundsRel: ByteArray? = null
        var packList: List<String> = emptyList()

        while (pos < n) {
            if (isZlibHeader(rawCfg, pos)) {
                val startPos = pos
                val fileOut = ByteArrayOutputStream(ZLIB_CHUNK_SIZE)
                while (pos < n) {
                    val inflated = if (isZlibHeader(rawCfg, pos)) {
                        inflateOneStream(rawCfg, pos, minOf(131_072, n - pos))
                    } else null

                    if (inflated != null && inflated.first.size in 1..ZLIB_CHUNK_SIZE) {
                        fileOut.write(inflated.first)
                        pos = alignUpInt(pos + inflated.second, 16)
                        if (inflated.first.size < ZLIB_CHUNK_SIZE) break
                    } else {
                        // Either zero padding at end of an exact 64 KiB-multiple file or an uncompressed 64 KiB raw chunk.
                        // A 2048-byte all-zero span is always sector padding (incompressible raw chunks never contain 2 KiB of zeros).
                        val nextPage = alignUpInt(pos, PAGE_ALIGN.toInt())
                        val padCheckEnd = if (nextPage > pos) minOf(nextPage, n) else minOf(pos + SECTOR_ALIGN.toInt(), n)
                        if (padCheckEnd > pos) {
                            var allZero = true
                            for (z in pos until padCheckEnd) {
                                if (rawCfg[z] != 0.toByte()) {
                                    allZero = false
                                    break
                                }
                            }
                            if (allZero) break
                        }
                        if (pos + ZLIB_CHUNK_SIZE <= n) {
                            fileOut.write(rawCfg, pos, ZLIB_CHUNK_SIZE)
                            pos += ZLIB_CHUNK_SIZE
                        } else {
                            break
                        }
                    }
                }

                val assembled = fileOut.toByteArray()
                if (assembled.size >= 16) {
                    val fb = ByteBuffer.wrap(assembled, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
                    val ver = fb.getInt(0)
                    val dSize = fb.getInt(4)
                    val changelist = fb.getInt(8)
                    if (dSize > 0 && 8L + dSize.toLong() < assembled.size.toLong() && changelist > 0x01000000) {
                        if (ver == Rpf9RelParser.REL_VERSION_MUSIC &&
                            (musicRel == null || assembled.size > musicRel.size)
                        ) {
                            musicRel = assembled
                        } else if (ver == Rpf9RelParser.REL_VERSION_SOUNDS &&
                            (soundsRel == null || assembled.size > soundsRel.size)
                        ) {
                            soundsRel = assembled
                        }
                    }
                }
                if (packList.isEmpty() && assembled.size in 256..65_536 &&
                    Rpf9TextTableParser.containsAscii(assembled, "Core.RadioStation.")
                ) {
                    packList = String(assembled, StandardCharsets.US_ASCII)
                        .lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toList()
                }
                pos = if (pos <= startPos) {
                    alignUpInt(startPos + 1, SECTOR_ALIGN.toInt())
                } else {
                    alignUpInt(pos, SECTOR_ALIGN.toInt())
                }
            } else {
                pos = alignUpInt(pos + 1, SECTOR_ALIGN.toInt())
            }
        }

        if (musicRel == null || soundsRel == null) {
            GTRadioLogger.w("Rpf9ArchiveScanner: Missing music_common or sounds_common in config archive")
            return null
        }

        return StepAResult(
            configRpfOffset = cfgOff,
            nextRpfOffset = nextRpfOff,
            musicRelBytes = musicRel,
            soundsRelBytes = soundsRel,
            packList = packList
        )
    }

    /**
     * Step B: Streams `data.rpf` in 8 MiB sliding windows using 64-byte zlib peeks with zero hardcoded
     * offsets, stopping immediately once `channel_roster`, `english_main`, and `trackid_index + strings`
     * are all discovered.
     */
    private fun runStepBDataDiscovery(context: Context, dataRpfUri: Uri?): Rpf9TextBundle {
        if (dataRpfUri == null) return Rpf9TextBundle()
        val pfd = try {
            context.contentResolver.openFileDescriptor(dataRpfUri, "r")
        } catch (_: Exception) {
            null
        } ?: return Rpf9TextBundle()

        return pfd.use { fd ->
            FileInputStream(fd.fileDescriptor).use { fis ->
                val ch = fis.channel
                val fSize = ch.size()
                val chunkBytes = 8 * 1024 * 1024
                val minAvail = 2 * 1024 * 1024

                var channelRosterIds: List<String>? = null
                var displayNames: Map<Int, String>? = null
                var trackTitles: Map<Int, String>? = null
                var trackArtists: Map<Int, String>? = null

                var bufBase = 0L
                var buf = ByteArray(0)
                var pos = SECTOR_ALIGN

                fun ensureWindow() {
                    val rel = (pos - bufBase).toInt()
                    val remaining = buf.size - rel
                    if (rel < 0 || rel >= buf.size || (remaining < minAvail && bufBase + buf.size < fSize)) {
                        val keepLen = if (rel in 0 until buf.size) buf.size - rel else 0
                        val readStart = pos + keepLen.toLong()
                        val toRead = minOf(chunkBytes.toLong(), (fSize - readStart).coerceAtLeast(0L)).toInt()
                        val nextBuf = ByteArray(keepLen + toRead)
                        if (keepLen > 0) {
                            System.arraycopy(buf, rel, nextBuf, 0, keepLen)
                        }
                        if (toRead > 0) {
                            val fresh = Rpf9AdatParser.preadFully(ch, readStart, toRead)
                            System.arraycopy(fresh, 0, nextBuf, keepLen, fresh.size)
                            buf = if (fresh.size == toRead) nextBuf else nextBuf.copyOf(keepLen + fresh.size)
                        } else {
                            buf = nextBuf
                        }
                        bufBase = pos
                    }
                }

                val deltas = intArrayOf(0, 0x10)
                while (pos < fSize) {
                    if (channelRosterIds != null && displayNames != null && trackTitles != null) break
                    ensureWindow()
                    val relBase = (pos - bufBase).toInt()
                    if (relBase < 0 || relBase >= buf.size) break

                    var matched = false
                    for (delta in deltas) {
                        val rp = relBase + delta
                        if (!isZlibHeader(buf, rp)) continue
                        val peekRes = inflateOneStream(buf, rp, minOf(512, buf.size - rp), peekLimit = 64) ?: continue
                        val peek = peekRes.first

                        if (channelRosterIds == null &&
                            peek.size >= 4 &&
                            peek[0] == 'R'.code.toByte() &&
                            peek[1] == 'B'.code.toByte() &&
                            peek[2] == 'F'.code.toByte() &&
                            peek[3] == '0'.code.toByte()
                        ) {
                            val fullRes = inflateOneStream(buf, rp, minOf(2 * 1024 * 1024, buf.size - rp))
                            if (fullRes != null) {
                                if (Rpf9TextTableParser.containsAscii(fullRes.first, "radio_flash_fm")) {
                                    channelRosterIds = Rpf9TextTableParser.parseChannelRosterRbf0(fullRes.first)
                                }
                                pos = alignUp(pos + delta.toLong() + fullRes.second.toLong(), SECTOR_ALIGN)
                                matched = true
                                break
                            }
                        } else if ((displayNames == null || trackTitles == null) &&
                            Rpf9TextTableParser.is0drpHeader(peek)
                        ) {
                            val fullRes = inflateOneStream(buf, rp, minOf(4 * 1024 * 1024, buf.size - rp))
                            if (fullRes != null) {
                                val full = fullRes.first
                                var advanceBytes = fullRes.second.toLong()

                                if (displayNames == null &&
                                    full.size > 1_000_000 &&
                                    Rpf9TextTableParser.containsIntLe(full, HASH_FLASH_FM)
                                ) {
                                    val tbl = Rpf9TextTableParser.parse0drpSwissTable(full)
                                    if (tbl[HASH_FLASH_FM] == "Flash FM" &&
                                        tbl[HASH_MIX_VERIFY] == "The Sniper of La Perle"
                                    ) {
                                        displayNames = tbl
                                    }
                                } else if (trackTitles == null &&
                                    full.size < 1_000_000 &&
                                    Rpf9TextTableParser.containsIntLe(full, HASH_TRACK_1302S)
                                ) {
                                    var combined = full
                                    if (Rpf9TextTableParser.needsTrailingStringPool(full)) {
                                        val cands = intArrayOf(
                                            alignUpInt(rp + fullRes.second, 16),
                                            alignUpInt(rp + fullRes.second, SECTOR_ALIGN.toInt()),
                                            alignUpInt(rp + fullRes.second, SECTOR_ALIGN.toInt()) + 0x10
                                        )
                                        for (cand in cands) {
                                            if (cand < buf.size && isZlibHeader(buf, cand)) {
                                                val sRes = inflateOneStream(buf, cand, minOf(512 * 1024, buf.size - cand))
                                                if (sRes != null) {
                                                    combined = ByteArray(full.size + sRes.first.size).also {
                                                        System.arraycopy(full, 0, it, 0, full.size)
                                                        System.arraycopy(sRes.first, 0, it, full.size, sRes.first.size)
                                                    }
                                                    advanceBytes = (cand + sRes.second - rp).toLong()
                                                    break
                                                }
                                            }
                                        }
                                    }
                                    val tbl = Rpf9TextTableParser.parse0drpSwissTable(combined)
                                    if (tbl.containsKey(HASH_TRACK_1302S)) {
                                        val (tMap, aMap) = Rpf9TextTableParser.extractTrackIdMaps(tbl)
                                        trackTitles = tMap
                                        trackArtists = aMap
                                    }
                                }
                                pos = alignUp(pos + delta.toLong() + advanceBytes.coerceAtLeast(1L), SECTOR_ALIGN)
                                matched = true
                                break
                            }
                        }
                    }
                    if (!matched) {
                        pos += SECTOR_ALIGN
                    }
                }

                val (mergedTitles, mergedArtists) = Rpf9TextTableParser.mergeMissingTrackIdEntries(
                    primaryTitles = trackTitles.orEmpty(),
                    primaryArtists = trackArtists.orEmpty(),
                    fallbackTable = displayNames.orEmpty()
                )
                Rpf9TextBundle(
                    channelRosterIds = channelRosterIds.orEmpty(),
                    displayNamesByHash = displayNames.orEmpty(),
                    trackTitlesById = mergedTitles,
                    trackArtistsById = mergedArtists
                )
            }
        }
    }

    /**
     * Step C: 4 KiB-aligned fast-hop `ADAT` scan across `audio.rpf` starting immediately after
     * the 18-entry config archive. Never reads `0x55` payloads or banked `0x76` SFX metadata.
     */
    private fun runStepCFastHopScan(
        channel: FileChannel,
        fileSize: Long,
        startOffset: Long
    ): Pair<List<Rpf9AdatParser.AdatSummary>, Long> {
        val streamedAdats = ArrayList<Rpf9AdatParser.AdatSummary>(3200)
        val bytesRead = LongArray(1)
        var pos = startOffset
        // RPF[0] = outer audio.rpf, RPF[1] = 18-entry config archive, so first audio pack is RPF[2]
        var curRpfIdx = 1
        var curRpfOff = startOffset

        while (pos + 16L <= fileSize) {
            val page = Rpf9AdatParser.preadFully(channel, pos, PAGE_ALIGN.toInt())
            bytesRead[0] += page.size.toLong()
            if (page.size < 16) break

            val magic = ByteBuffer.wrap(page, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            when (magic) {
                Rpf9AdatParser.MAGIC_RPF9 -> {
                    curRpfIdx++
                    curRpfOff = pos
                    val tocEnd = ByteBuffer.wrap(page, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    val step = alignUp(tocEnd, PAGE_ALIGN)
                    pos += if (step > 0L) step else PAGE_ALIGN
                }
                Rpf9AdatParser.MAGIC_ADAT -> {
                    val summary = Rpf9AdatParser.parseHeaderForScan(
                        channel = channel,
                        adatOffset = pos,
                        initialPage = page,
                        rpfIndex = curRpfIdx,
                        rpfOffset = curRpfOff,
                        bytesReadCounter = bytesRead
                    )
                    if (summary != null && summary.adatSize > 0) {
                        if (summary.isStreamed) {
                            streamedAdats.add(summary)
                        }
                        pos = alignUp(pos + summary.adatSize.toLong(), PAGE_ALIGN)
                    } else {
                        pos += PAGE_ALIGN
                    }
                }
                else -> {
                    pos += PAGE_ALIGN
                }
            }
        }
        return Pair(streamedAdats, bytesRead[0])
    }

    private fun scanFromArchives(
        context: Context,
        archiveId: String,
        audioRpfUri: Uri,
        dataRpfUri: Uri?
    ): Rpf9SeriesIndex? {
        val totalStart = SystemClock.uptimeMillis()
        val audioPfd = try {
            context.contentResolver.openFileDescriptor(audioRpfUri, "r")
        } catch (e: Exception) {
            GTRadioLogger.log("Rpf9ArchiveScanner: Cannot open audio.rpf ($audioRpfUri)", e)
            null
        } ?: return null

        val stepA: StepAResult
        val streamedAdats: List<Rpf9AdatParser.AdatSummary>
        val hopBytesRead: Long
        val stepAMs: Long
        val stepCMs: Long

        try {
            audioPfd.use { fd ->
                FileInputStream(fd.fileDescriptor).use { fis ->
                    val ch = fis.channel
                    val fSize = ch.size()

                    val tA = SystemClock.uptimeMillis()
                    stepA = runStepAConfigBootstrap(ch, fSize) ?: return null
                    stepAMs = SystemClock.uptimeMillis() - tA

                    val tC = SystemClock.uptimeMillis()
                    val (adats, readB) = runStepCFastHopScan(ch, fSize, stepA.nextRpfOffset)
                    streamedAdats = adats
                    hopBytesRead = readB
                    stepCMs = SystemClock.uptimeMillis() - tC
                }
            }
        } catch (e: Exception) {
            GTRadioLogger.log("Rpf9ArchiveScanner: Error scanning audio.rpf", e)
            return null
        }

        val tB = SystemClock.uptimeMillis()
        val textBundle = runStepBDataDiscovery(context, dataRpfUri)
        val stepBMs = SystemClock.uptimeMillis() - tB

        val musicRel = Rpf9RelParser.parseRelContainer(stepA.musicRelBytes) ?: return null
        val soundsRel = Rpf9RelParser.parseRelContainer(stepA.soundsRelBytes) ?: return null
        val graph = Rpf9RelParser.buildMusicGraph(musicRel, soundsRel, textBundle)

        // Index streamed ADATs by all 29-bit stream hashes for O(1) deterministic matching
        val adatsByHash29 = HashMap<Int, ArrayList<Rpf9AdatParser.AdatSummary>>(streamedAdats.size * 2)
        for (a in streamedAdats) {
            for (h29 in a.streamHashes29) {
                adatsByHash29.getOrPut(h29) { ArrayList(2) }.add(a)
            }
        }

        // Map config/packlist pack names -> RPF index (RPF[2..103] == packlist[0..101])
        val packToRpfIdx = HashMap<String, Int>(stepA.packList.size * 2)
        for ((i, pk) in stepA.packList.withIndex()) {
            packToRpfIdx[pk.lowercase(Locale.ROOT)] = 2 + i
        }

        fun resolveClip(track: Rpf9RelParser.ParsedTrack, preferredRpfIndices: Set<Int>? = null): Rpf9ClipEntry? {
            val h0 = track.primaryHash29
            val candidates = adatsByHash29[h0] ?: return null
            val needStems = track.stems.map { it.containerHash29 }

            var best: Rpf9AdatParser.AdatSummary? = null
            var bestDelta = Double.MAX_VALUE
            var bestInPreferred = false

            for (cand in candidates) {
                val delta = kotlin.math.abs(cand.durationMs - track.durationMs.toDouble())
                if (delta > 1.5) continue
                if (needStems.size > 1) {
                    var allPresent = true
                    for (need in needStems) {
                        if (!cand.streamHashes29.contains(need)) {
                            allPresent = false
                            break
                        }
                    }
                    if (!allPresent) continue
                }
                val inPref = preferredRpfIndices != null && cand.rpfIndex in preferredRpfIndices
                if (best == null || (inPref && !bestInPreferred) || (inPref == bestInPreferred && delta < bestDelta)) {
                    best = cand
                    bestDelta = delta
                    bestInPreferred = inPref
                }
            }
            val matched = best ?: return null
            return Rpf9ClipEntry(
                soundHash = track.soundHash,
                containerHash29 = h0,
                adatOffset = matched.adatOffset,
                adatSize = matched.adatSize,
                durationMs = track.durationMs.toLong().takeIf { it > 0L } ?: kotlin.math.round(matched.durationMs).toLong(),
                channels = matched.channels,
                sampleRate = matched.sampleRate,
                stemCount = matched.stemCount,
                asciiHint = track.asciiHint,
                artistHint = track.artistHint,
                trackMarkers = matched.trackMarkers,
                djWindow = matched.djWindow
            )
        }

        // Resolve shared Adverts & News pools first so talk stations can exclude shared clips
        val sharedRpfSet = packToRpfIdx["core.radiostation.shared"]?.let { setOf(it) }
        val newsRpfSet = packToRpfIdx["core.radiostation.news"]?.let { setOf(it) }
        val sharedAdverts = graph.sharedAdverts.mapNotNull { resolveClip(it, sharedRpfSet) }
        val sharedNews = graph.sharedNews.mapNotNull { resolveClip(it, newsRpfSet) }
        val sharedNonNativeOffsets = HashSet<Long>((sharedAdverts.size + sharedNews.size) * 2).apply {
            for (c in sharedAdverts) add(c.adatOffset)
            for (c in sharedNews) add(c.adatOffset)
        }

        // Resolve broadcast stations
        val resolvedStations = ArrayList<Rpf9StationEntry>(graph.broadcastStations.size)
        for (st in graph.broadcastStations) {
            val resolvedLists = ArrayList<Rpf9TrackListEntry>(st.trackLists.size)
            var musicClipsCount = 0
            var longestSingleClipMs = 0L
            var longestClipMarkerCount = 0
            for (tl in st.trackLists) {
                val clips = ArrayList<Rpf9ClipEntry>(tl.tracks.size)
                for (tr in tl.tracks) {
                    resolveClip(tr)?.let { c ->
                        clips.add(c)
                        if (tl.category == Rpf9RelParser.TrackCategory.MUSIC ||
                            tl.category == Rpf9RelParser.TrackCategory.MUSIC_NIGHT
                        ) {
                            musicClipsCount++
                        }
                        if (c.durationMs > longestSingleClipMs) {
                            longestSingleClipMs = c.durationMs
                            longestClipMarkerCount = c.trackMarkers.size
                        }
                    }
                }
                if (clips.isNotEmpty()) {
                    resolvedLists.add(Rpf9TrackListEntry(tl.trackListHash, tl.category, clips))
                }
            }
            if (resolvedLists.isEmpty()) continue

            val displayName = textBundle.resolveDisplayName(st.displayNameHash)
                ?: String.format(Locale.ROOT, "Station %08X", st.stationHash)
            val isContinuousMix = (musicClipsCount == 1 && longestSingleClipMs >= 20L * 60_000L) ||
                (resolvedLists.size == 1 && longestSingleClipMs >= 20L * 60_000L && longestClipMarkerCount >= 2)
            val talkShows = if (!isContinuousMix && musicClipsCount == 0) {
                extractTalkShows(
                    stationHash = st.stationHash,
                    trackLists = resolvedLists,
                    sharedNonNativeOffsets = sharedNonNativeOffsets,
                    trackArtistsById = textBundle.trackArtistsById,
                    trackTitlesById = textBundle.trackTitlesById,
                    stationFallbackName = displayName
                )
            } else {
                emptyList()
            }
            val isTalkStation = !isContinuousMix && musicClipsCount == 0 &&
                (talkShows.isNotEmpty() || resolvedLists.size >= 10)

            resolvedStations.add(
                Rpf9StationEntry(
                    stationHash = st.stationHash,
                    displayNameHash = st.displayNameHash,
                    displayName = displayName,
                    wheelPosition = st.wheelPosition,
                    volumeOffsetDb = st.volumeOffsetDb,
                    isTalkStation = isTalkStation,
                    isContinuousMix = isContinuousMix,
                    trackLists = resolvedLists,
                    talkShows = talkShows
                )
            )
        }

        // Resolve Podcasts (stored in index cache for Step G4-B)
        val podcasts = ArrayList<Rpf9PodcastShowEntry>(graph.podcastShows.size)
        for (show in graph.podcastShows) {
            val eps = show.episodes.mapNotNull { resolveClip(it) }
            if (eps.isNotEmpty()) {
                val showTitle = textBundle.resolveDisplayName(Rpf9TextTableParser.joaat(show.channelId))
                    ?: show.channelId
                podcasts.add(Rpf9PodcastShowEntry(show.channelId, showTitle, eps))
            }
        }

        // Resolve Mixes (stored in index cache for Step G4-B)
        val mixDefs = listOf(
            "audio_mix_haitian" to listOf("core.radiostation.haitian_mixtape"),
            "audio_mix_the_vault" to listOf("core.radiostation.the_vault", "core.radiostation.dj_mixes_the_vault"),
            "audio_mix_joh_01" to listOf("core.radiostation.club_joh_bodega", "core.radiostation.club_joh_tracks"),
            "audio_mix_vyb_01" to listOf("core.radiostation.club_vyb_stevie_j")
        )
        val mixes = ArrayList<Rpf9MixEntry>(mixDefs.size)
        for ((cid, packs) in mixDefs) {
            val targetRpfs = packs.mapNotNull { packToRpfIdx[it] }.toSet()
            if (targetRpfs.isEmpty()) continue
            val seenOffsets = HashSet<Long>()
            val clips = ArrayList<Rpf9ClipEntry>()
            for (tr in graph.allSoundStreamsByHash.values) {
                val c = resolveClip(tr, targetRpfs) ?: continue
                val matchedAdat = adatsByHash29[c.containerHash29]?.firstOrNull { it.adatOffset == c.adatOffset }
                if (matchedAdat != null && matchedAdat.rpfIndex in targetRpfs && seenOffsets.add(c.adatOffset)) {
                    clips.add(c)
                }
            }
            if (clips.isNotEmpty()) {
                val mixTitle = textBundle.resolveDisplayName(Rpf9TextTableParser.joaat(cid)) ?: cid
                mixes.add(Rpf9MixEntry(cid, mixTitle, clips))
            }
        }

        val totalMs = SystemClock.uptimeMillis() - totalStart
        GTRadioLogger.log(
            "[RPF9] Scan complete in ${totalMs}ms (cfg=${stepAMs}ms, text=${stepBMs}ms, hop=${stepCMs}ms, " +
                "read=${hopBytesRead / (1024 * 1024)}MiB): ${resolvedStations.size} stations, " +
                "${sharedAdverts.size} adverts, ${sharedNews.size} news, ${podcasts.size} podcasts, " +
                "${mixes.size} mixes, ${textBundle.trackTitlesById.size} track titles"
        )

        return Rpf9SeriesIndex(
            archiveId = archiveId,
            audioRpfUri = audioRpfUri,
            dataRpfUri = dataRpfUri,
            stations = resolvedStations,
            sharedAdverts = sharedAdverts,
            sharedNews = sharedNews,
            podcasts = podcasts,
            mixes = mixes,
            trackTitlesById = textBundle.trackTitlesById,
            trackArtistsById = textBundle.trackArtistsById,
            channelRosterIds = textBundle.channelRosterIds
        )
    }

    /**
     * Dynamically extracts ordered multi-part Talk Radio shows and episodes from an RPF9
     * talk station's TrackLists with zero hardcoded hashes or titles.
     *
     * Rules:
     * - Excludes non-talk categories (`ADVERT`, `NEWS`, `IDENT`, `DJ_BANTER`, `WEATHER`, `MUSIC*`)
     *   and any clips belonging to [sharedNonNativeOffsets].
     * - Retains native clips that carry a valid `0xBD` `trackid` (`> 1`, excluding sentinel `6666`)
     *   or have multi-minute duration (`>= 60_000 ms`). Short native clips (`< 60_000 ms`) with no
     *   `0xBD` `trackid` belong strictly to the station's bumper/ident pool and are excluded here.
     * - Preserves each episode TrackList's exact part order, groups episodes by `showTrackId` in
     *   TrackList order, and resolves official show titles from `<id>A` (falling back to `<id>S`
     *   or [stationFallbackName]).
     */
    fun extractTalkShows(
        stationHash: Int,
        trackLists: List<Rpf9TrackListEntry>,
        sharedNonNativeOffsets: Set<Long>,
        trackArtistsById: Map<Int, String>,
        trackTitlesById: Map<Int, String>,
        stationFallbackName: String
    ): List<Rpf9TalkShowEntry> {
        val grouped = LinkedHashMap<Int, ArrayList<Pair<Int, List<Rpf9ClipEntry>>>>()
        val seenSequences = HashSet<List<Long>>()

        for (tl in trackLists) {
            when (tl.category) {
                Rpf9RelParser.TrackCategory.MUSIC,
                Rpf9RelParser.TrackCategory.MUSIC_NIGHT,
                Rpf9RelParser.TrackCategory.ADVERT,
                Rpf9RelParser.TrackCategory.NEWS,
                Rpf9RelParser.TrackCategory.IDENT,
                Rpf9RelParser.TrackCategory.DJ_BANTER,
                Rpf9RelParser.TrackCategory.WEATHER -> continue
                else -> Unit
            }

            val nativeClips = tl.clips.filter { it.adatOffset !in sharedNonNativeOffsets }
            if (nativeClips.isEmpty()) continue

            val parts = nativeClips.filter { clip ->
                val tid = clip.primaryTrackId
                val hasValidTrackId = tid > 1 && tid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID
                hasValidTrackId || clip.durationMs >= MIN_TALK_EPISODE_PART_MS
            }
            if (parts.isEmpty()) continue

            val seqKey = parts.map { it.adatOffset }
            if (!seenSequences.add(seqKey)) continue

            val showTrackId = parts
                .map { it.primaryTrackId }
                .firstOrNull { it > 1 && it != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID }
                ?: 0

            grouped.getOrPut(showTrackId) { ArrayList() }.add(tl.trackListHash to parts)
        }

        if (grouped.isEmpty()) return emptyList()

        val shows = ArrayList<Rpf9TalkShowEntry>(grouped.size)
        var unnamedIndex = 0
        for ((showTrackId, epList) in grouped) {
            val resolvedTitle = if (showTrackId > 1) {
                trackArtistsById[showTrackId]?.trim()?.takeIf { it.isNotBlank() }
                    ?: trackTitlesById[showTrackId]?.trim()?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            val showTitle = resolvedTitle ?: run {
                unnamedIndex++
                if (grouped.size == 1) stationFallbackName else "$stationFallbackName Show $unnamedIndex"
            }
            val showId = String.format(Locale.ROOT, "rpf9_%08x_show_%d", stationHash, showTrackId)
            val episodes = epList.mapIndexed { idx, (tlHash, parts) ->
                Rpf9TalkEpisodeEntry(
                    trackListHash = tlHash,
                    showTrackId = showTrackId,
                    episodeNumber = idx + 1,
                    parts = parts
                )
            }
            shows.add(
                Rpf9TalkShowEntry(
                    showTrackId = showTrackId,
                    showId = showId,
                    showTitle = showTitle,
                    episodes = episodes
                )
            )
        }
        return shows
    }

    // ── Persistent Binary Cache (`context.filesDir/rpf9_index_cache_<id>.bin`) ──

    private fun cacheFile(context: Context, archiveId: String): File =
        File(context.filesDir, "rpf9_index_cache_$archiveId.bin")

    private fun writeClip(dos: DataOutputStream, c: Rpf9ClipEntry) {
        dos.writeInt(c.soundHash)
        dos.writeInt(c.containerHash29)
        dos.writeLong(c.adatOffset)
        dos.writeInt(c.adatSize)
        dos.writeLong(c.durationMs)
        dos.writeByte(c.channels)
        dos.writeInt(c.sampleRate)
        dos.writeByte(c.stemCount)
        dos.writeUTF(c.asciiHint)
        dos.writeUTF(c.artistHint)
        dos.writeInt(c.trackMarkers.size)
        for (m in c.trackMarkers) {
            dos.writeInt(m.trackId)
            dos.writeLong(m.frameOffset)
            dos.writeLong(m.timeMs)
        }
        dos.writeLong(c.djWindow.introStartMs)
        dos.writeLong(c.djWindow.introEndMs)
        dos.writeLong(c.djWindow.outroStartMs)
        dos.writeLong(c.djWindow.outroEndMs)
    }

    private fun readClip(dis: DataInputStream): Rpf9ClipEntry {
        val soundHash = dis.readInt()
        val cnh29 = dis.readInt()
        val adatOff = dis.readLong()
        val adatSz = dis.readInt()
        val durMs = dis.readLong()
        val ch = dis.readUnsignedByte()
        val sr = dis.readInt()
        val stems = dis.readUnsignedByte()
        val asciiHint = dis.readUTF()
        val artistHint = dis.readUTF()
        val mkCnt = dis.readInt()
        val markers = ArrayList<Rpf9AdatParser.TrackIdMarker>(mkCnt)
        for (i in 0 until mkCnt) {
            markers.add(Rpf9AdatParser.TrackIdMarker(dis.readInt(), dis.readLong(), dis.readLong()))
        }
        val djWin = DjMarkerWindow(
            introStartMs = dis.readLong(),
            introEndMs = dis.readLong(),
            outroStartMs = dis.readLong(),
            outroEndMs = dis.readLong()
        )
        return Rpf9ClipEntry(
            soundHash = soundHash,
            containerHash29 = cnh29,
            adatOffset = adatOff,
            adatSize = adatSz,
            durationMs = durMs,
            channels = ch,
            sampleRate = sr,
            stemCount = stems,
            asciiHint = asciiHint,
            artistHint = artistHint,
            trackMarkers = markers,
            djWindow = djWin
        )
    }

    private fun writeBinaryCache(
        context: Context,
        archiveId: String,
        cacheKey: String,
        index: Rpf9SeriesIndex
    ) {
        val target = cacheFile(context, archiveId)
        val tmp = File(context.filesDir, "${target.name}.tmp")
        try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 65_536)).use { dos ->
                dos.writeInt(CACHE_MAGIC)
                dos.writeInt(CACHE_FORMAT_VERSION)
                dos.writeUTF(cacheKey)

                dos.writeInt(index.stations.size)
                for (st in index.stations) {
                    dos.writeInt(st.stationHash)
                    dos.writeInt(st.displayNameHash)
                    dos.writeUTF(st.displayName)
                    dos.writeInt(st.wheelPosition)
                    dos.writeFloat(st.volumeOffsetDb)
                    dos.writeBoolean(st.isTalkStation)
                    dos.writeBoolean(st.isContinuousMix)
                    dos.writeInt(st.trackLists.size)
                    for (tl in st.trackLists) {
                        dos.writeInt(tl.trackListHash)
                        dos.writeByte(tl.category.ordinal)
                        dos.writeInt(tl.clips.size)
                        for (c in tl.clips) writeClip(dos, c)
                    }
                    dos.writeInt(st.talkShows.size)
                    for (show in st.talkShows) {
                        dos.writeInt(show.showTrackId)
                        dos.writeUTF(show.showId)
                        dos.writeUTF(show.showTitle)
                        dos.writeInt(show.episodes.size)
                        for (ep in show.episodes) {
                            dos.writeInt(ep.trackListHash)
                            dos.writeInt(ep.showTrackId)
                            dos.writeInt(ep.episodeNumber)
                            dos.writeInt(ep.parts.size)
                            for (part in ep.parts) writeClip(dos, part)
                        }
                    }
                }

                dos.writeInt(index.sharedAdverts.size)
                for (c in index.sharedAdverts) writeClip(dos, c)

                dos.writeInt(index.sharedNews.size)
                for (c in index.sharedNews) writeClip(dos, c)

                dos.writeInt(index.podcasts.size)
                for (p in index.podcasts) {
                    dos.writeUTF(p.channelId)
                    dos.writeUTF(p.displayName)
                    dos.writeInt(p.episodes.size)
                    for (c in p.episodes) writeClip(dos, c)
                }

                dos.writeInt(index.mixes.size)
                for (m in index.mixes) {
                    dos.writeUTF(m.channelId)
                    dos.writeUTF(m.displayName)
                    dos.writeInt(m.clips.size)
                    for (c in m.clips) writeClip(dos, c)
                }

                dos.writeInt(index.trackTitlesById.size)
                for ((id, title) in index.trackTitlesById) {
                    dos.writeInt(id)
                    dos.writeUTF(title)
                }

                dos.writeInt(index.trackArtistsById.size)
                for ((id, artist) in index.trackArtistsById) {
                    dos.writeInt(id)
                    dos.writeUTF(artist)
                }

                dos.writeInt(index.channelRosterIds.size)
                for (cid in index.channelRosterIds) {
                    dos.writeUTF(cid)
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (e: Exception) {
            tmp.delete()
            GTRadioLogger.log("[RPF9] Failed writing binary index cache", e)
        }
    }

    private fun readBinaryCache(
        context: Context,
        archiveId: String,
        audioRpfUri: Uri,
        dataRpfUri: Uri?,
        expectedCacheKey: String
    ): Rpf9SeriesIndex? {
        return readBinaryCacheFromFile(
            file = cacheFile(context, archiveId),
            archiveId = archiveId,
            audioRpfUri = audioRpfUri,
            dataRpfUri = dataRpfUri,
            expectedCacheKey = expectedCacheKey
        )
    }

    private fun readBinaryCacheFromFile(
        file: File,
        archiveId: String,
        audioRpfUri: Uri,
        dataRpfUri: Uri?,
        expectedCacheKey: String?
    ): Rpf9SeriesIndex? {
        if (!file.exists()) return null
        val t0 = SystemClock.uptimeMillis()
        return try {
            val cats = Rpf9RelParser.TrackCategory.values()
            DataInputStream(BufferedInputStream(FileInputStream(file), 65_536)).use { dis ->
                if (dis.readInt() != CACHE_MAGIC) return null
                if (dis.readInt() != CACHE_FORMAT_VERSION) return null
                val storedKey = dis.readUTF()
                if (expectedCacheKey != null && storedKey != expectedCacheKey) return null

                val stCnt = dis.readInt()
                val stations = ArrayList<Rpf9StationEntry>(stCnt)
                for (i in 0 until stCnt) {
                    val sh = dis.readInt()
                    val dnh = dis.readInt()
                    val dName = dis.readUTF()
                    val wp = dis.readInt()
                    val volDb = dis.readFloat()
                    val isTalk = dis.readBoolean()
                    val isMix = dis.readBoolean()
                    val tlCnt = dis.readInt()
                    val tls = ArrayList<Rpf9TrackListEntry>(tlCnt)
                    for (j in 0 until tlCnt) {
                        val tlh = dis.readInt()
                        val catOrd = dis.readUnsignedByte()
                        val cat = cats.getOrElse(catOrd) { Rpf9RelParser.TrackCategory.OTHER }
                        val clipCnt = dis.readInt()
                        val clips = ArrayList<Rpf9ClipEntry>(clipCnt)
                        for (k in 0 until clipCnt) clips.add(readClip(dis))
                        tls.add(Rpf9TrackListEntry(tlh, cat, clips))
                    }
                    val talkShowCnt = dis.readInt()
                    val talkShows = ArrayList<Rpf9TalkShowEntry>(talkShowCnt)
                    for (j in 0 until talkShowCnt) {
                        val sTid = dis.readInt()
                        val sId = dis.readUTF()
                        val sTitle = dis.readUTF()
                        val epCnt = dis.readInt()
                        val eps = ArrayList<Rpf9TalkEpisodeEntry>(epCnt)
                        for (k in 0 until epCnt) {
                            val epTlHash = dis.readInt()
                            val epShowTid = dis.readInt()
                            val epNum = dis.readInt()
                            val partCnt = dis.readInt()
                            val parts = ArrayList<Rpf9ClipEntry>(partCnt)
                            for (p in 0 until partCnt) parts.add(readClip(dis))
                            eps.add(Rpf9TalkEpisodeEntry(epTlHash, epShowTid, epNum, parts))
                        }
                        talkShows.add(Rpf9TalkShowEntry(sTid, sId, sTitle, eps))
                    }
                    stations.add(Rpf9StationEntry(sh, dnh, dName, wp, volDb, isTalk, isMix, tls, talkShows))
                }

                val advCnt = dis.readInt()
                val adverts = ArrayList<Rpf9ClipEntry>(advCnt)
                for (i in 0 until advCnt) adverts.add(readClip(dis))

                val newsCnt = dis.readInt()
                val news = ArrayList<Rpf9ClipEntry>(newsCnt)
                for (i in 0 until newsCnt) news.add(readClip(dis))

                val podCnt = dis.readInt()
                val podcasts = ArrayList<Rpf9PodcastShowEntry>(podCnt)
                for (i in 0 until podCnt) {
                    val cid = dis.readUTF()
                    val dName = dis.readUTF()
                    val epCnt = dis.readInt()
                    val eps = ArrayList<Rpf9ClipEntry>(epCnt)
                    for (j in 0 until epCnt) eps.add(readClip(dis))
                    podcasts.add(Rpf9PodcastShowEntry(cid, dName, eps))
                }

                val mixCnt = dis.readInt()
                val mixes = ArrayList<Rpf9MixEntry>(mixCnt)
                for (i in 0 until mixCnt) {
                    val cid = dis.readUTF()
                    val dName = dis.readUTF()
                    val cCnt = dis.readInt()
                    val clips = ArrayList<Rpf9ClipEntry>(cCnt)
                    for (j in 0 until cCnt) clips.add(readClip(dis))
                    mixes.add(Rpf9MixEntry(cid, dName, clips))
                }

                val tCnt = dis.readInt()
                val titles = HashMap<Int, String>((tCnt * 4) / 3 + 16)
                for (i in 0 until tCnt) titles[dis.readInt()] = dis.readUTF()

                val aCnt = dis.readInt()
                val artists = HashMap<Int, String>((aCnt * 4) / 3 + 16)
                for (i in 0 until aCnt) artists[dis.readInt()] = dis.readUTF()

                val rosterCnt = dis.readInt()
                val rosterIds = ArrayList<String>(rosterCnt)
                for (i in 0 until rosterCnt) rosterIds.add(dis.readUTF())

                GTRadioLogger.log(
                    "[RPF9] Binary index cache HIT in ${SystemClock.uptimeMillis() - t0}ms: " +
                        "${stations.size} stations, ${adverts.size} adverts, ${news.size} news"
                )
                Rpf9SeriesIndex(
                    archiveId = archiveId,
                    audioRpfUri = audioRpfUri,
                    dataRpfUri = dataRpfUri,
                    stations = stations,
                    sharedAdverts = adverts,
                    sharedNews = news,
                    podcasts = podcasts,
                    mixes = mixes,
                    trackTitlesById = titles,
                    trackArtistsById = artists,
                    channelRosterIds = rosterIds
                )
            }
        } catch (e: Exception) {
            GTRadioLogger.log("[RPF9] Binary index cache miss/corrupt, rebuilding", e)
            null
        }
    }
}
