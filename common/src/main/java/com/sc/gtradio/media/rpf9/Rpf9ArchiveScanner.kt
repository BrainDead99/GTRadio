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
 * Unique clip identity across single-file (Mode 1) and multi-pack modular (Mode 2) archives.
 */
data class Rpf9FileOffsetKey(
    val fileIndex: Int,
    val adatOffset: Long
)

/**
 * Single modular `.rpf` pack file (or intact `audio.rpf` in Mode 1).
 */
data class Rpf9PackFile(
    val packName: String,
    val uri: Uri
)

/**
 * Optional pre-extracted loose `text_bundle/` binary URIs replacing `data.rpf` in Mode 2.
 */
data class Rpf9TextBundleUris(
    val channelRosterUri: Uri? = null,
    val englishMainUri: Uri? = null,
    val trackIdIndexUri: Uri? = null,
    val trackIdStringsUri: Uri? = null
) {
    fun hasAny(): Boolean =
        channelRosterUri != null || englishMainUri != null || trackIdIndexUri != null
}

/**
 * Dual-mode Gen4 archive source:
 * - Mode 1 (Full Intact Dump): `configRpfUri == audio.rpf`, `packFiles = [audio.rpf]`, `isModular = false`.
 * - Mode 2 (Modular Slim Pack): `configRpfUri == audio_config.rpf`, `packFiles = [Core.RadioStation.*.rpf...]`,
 *   `isModular = true`, with optional `textBundle` or `dataRpfUri`.
 */
data class Rpf9ArchiveSource(
    val configRpfUri: Uri,
    val packFiles: List<Rpf9PackFile>,
    val isModular: Boolean,
    val dataRpfUri: Uri? = null,
    val textBundle: Rpf9TextBundleUris? = null
)

/**
 * Resolved playable RPF9 clip descriptor carrying exact file index + byte location inside
 * either intact `audio.rpf` (Mode 1) or modular `.rpf` packs (Mode 2), unencrypted stream
 * properties, and parsed `0xBD` timeline markers.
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
    val djWindow: DjMarkerWindow,
    val fileIndex: Int = 0
) {
    val locationKey: Rpf9FileOffsetKey
        get() = Rpf9FileOffsetKey(fileIndex, adatOffset)

    fun clipTrackId(): String =
        if (fileIndex == 0) adatOffset.toString(16) else "${fileIndex}_${adatOffset.toString(16)}"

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
    val talkShows: List<Rpf9TalkShowEntry> = emptyList(),
    val speechWaves: List<Rpf9SpeechWaveEntry> = emptyList(),
    val unmixedTracklistClips: List<Rpf9ClipEntry> = emptyList()
)

data class Rpf9PodcastShowEntry(
    val channelId: String,
    val displayName: String,
    val episodes: List<Rpf9ClipEntry>
)

data class Rpf9MixEntry(
    val channelId: String,
    val displayName: String,
    val clips: List<Rpf9ClipEntry>,
    val unmixedClips: List<Rpf9ClipEntry> = emptyList()
)

data class Rpf9AmbientCollectionEntry(
    val collectionId: String,
    val displayName: String,
    val clips: List<Rpf9ClipEntry>
)

/**
 * Complete resolved RPF9 series index hydrated either from a zero-decryption fast-hop scan
 * or in < 50 ms from the persistent binary index cache (v5).
 */
data class Rpf9SeriesIndex(
    val archiveId: String,
    val audioRpfUri: Uri?,
    val dataRpfUri: Uri?,
    val stations: List<Rpf9StationEntry>,
    val sharedAdverts: List<Rpf9ClipEntry>,
    val sharedNews: List<Rpf9ClipEntry>,
    val podcasts: List<Rpf9PodcastShowEntry>,
    val mixes: List<Rpf9MixEntry>,
    val trackTitlesById: Map<Int, String>,
    val trackArtistsById: Map<Int, String>,
    val channelRosterIds: List<String> = emptyList(),
    val sourceFiles: List<String> = emptyList(),
    val ambientCollections: List<Rpf9AmbientCollectionEntry> = emptyList()
) {
    fun getStationByHash(stationHash: Int): Rpf9StationEntry? =
        stations.firstOrNull { it.stationHash == stationHash }

    fun hasPodcasts(): Boolean = Rpf9MetadataRepository.shouldShowPodcastsSection(podcasts)

    fun getPodcastByChannelId(channelId: String): Rpf9PodcastShowEntry? =
        podcasts.firstOrNull { it.channelId == channelId }

    fun getMixByChannelId(channelId: String): Rpf9MixEntry? =
        mixes.firstOrNull { it.channelId == channelId }

    fun getAmbientById(collectionId: String): Rpf9AmbientCollectionEntry? =
        ambientCollections.firstOrNull { it.collectionId == collectionId }
}

/**
 * Thread-safe registry mapping `rpf9://` archive IDs to SAF `.rpf` URI tables with a
 * reference-counted bounded LRU pool of open `ParcelFileDescriptor`/`FileChannel` handles
 * (max 6 open FDs per archive to prevent Android SAF FD exhaustion on modular packs).
 */
object Rpf9StreamRegistry {
    const val SCHEME = "rpf9"
    const val MAX_OPEN_FDS = 6

    internal class PooledFd(
        val fileIndex: Int,
        val pfd: ParcelFileDescriptor,
        val fis: FileInputStream,
        val channel: FileChannel,
        var refCount: Int = 0,
        var pendingClose: Boolean = false
    ) {
        fun closeQuietly() {
            try { channel.close() } catch (_: Throwable) {}
            try { fis.close() } catch (_: Throwable) {}
            try { pfd.close() } catch (_: Throwable) {}
        }
    }

    class LeasedChannel internal constructor(
        private val handle: Handle,
        private val entry: PooledFd
    ) : AutoCloseable {
        val channel: FileChannel get() = entry.channel
        @Volatile private var released = false

        override fun close() {
            if (!released) {
                released = true
                handle.releaseEntry(entry)
            }
        }
    }

    class Handle(
        val context: Context,
        val archiveId: String,
        val packUris: List<Uri>
    ) {
        val audioRpfUri: Uri get() = packUris.firstOrNull() ?: Uri.EMPTY

        private val poolLock = Any()
        private val fdPool = LinkedHashMap<Int, PooledFd>(MAX_OPEN_FDS + 2, 0.75f, true)

        fun getUriForFileIndex(fileIndex: Int): Uri? = packUris.getOrNull(fileIndex)

        fun openPfd(fileIndex: Int = 0): ParcelFileDescriptor? {
            val target = getUriForFileIndex(fileIndex) ?: return null
            return try {
                context.contentResolver.openFileDescriptor(target, "r")
            } catch (e: Exception) {
                GTRadioLogger.log("Rpf9StreamRegistry: Failed opening PFD for $target", e)
                null
            }
        }

        /**
         * Acquires a thread-safe positional-read `FileChannel` lease from the bounded 6-FD LRU.
         * Callers MUST close the returned [LeasedChannel] when done (e.g. via `use { ... }`).
         */
        fun acquireChannel(fileIndex: Int = 0): LeasedChannel? {
            synchronized(poolLock) {
                val existing = fdPool[fileIndex]
                if (existing != null && !existing.pendingClose && existing.channel.isOpen) {
                    existing.refCount++
                    return LeasedChannel(this, existing)
                }
                if (existing != null) {
                    fdPool.remove(fileIndex)
                    if (existing.refCount <= 0) {
                        existing.closeQuietly()
                    } else {
                        existing.pendingClose = true
                    }
                }
            }

            val pfd = openPfd(fileIndex) ?: return null
            val fis = try {
                FileInputStream(pfd.fileDescriptor)
            } catch (t: Throwable) {
                try { pfd.close() } catch (_: Throwable) {}
                GTRadioLogger.log("Rpf9StreamRegistry: Failed creating FileInputStream for idx=$fileIndex", t)
                return null
            }
            val newEntry = PooledFd(fileIndex, pfd, fis, fis.channel, refCount = 1)
            val toClose = ArrayList<PooledFd>(2)

            synchronized(poolLock) {
                val race = fdPool[fileIndex]
                if (race != null && !race.pendingClose && race.channel.isOpen) {
                    race.refCount++
                    toClose.add(newEntry)
                    return LeasedChannel(this, race).also {
                        for (c in toClose) c.closeQuietly()
                    }
                }
                fdPool[fileIndex] = newEntry
                if (fdPool.size > MAX_OPEN_FDS) {
                    val iter = fdPool.entries.iterator()
                    while (iter.hasNext() && fdPool.size > MAX_OPEN_FDS) {
                        val cand = iter.next().value
                        if (cand === newEntry) continue
                        iter.remove()
                        if (cand.refCount <= 0) {
                            toClose.add(cand)
                        } else {
                            cand.pendingClose = true
                        }
                    }
                }
            }
            for (c in toClose) c.closeQuietly()
            return LeasedChannel(this, newEntry)
        }

        internal fun releaseEntry(entry: PooledFd) {
            var shouldClose = false
            synchronized(poolLock) {
                entry.refCount = (entry.refCount - 1).coerceAtLeast(0)
                if (entry.refCount == 0 && entry.pendingClose) {
                    shouldClose = true
                }
            }
            if (shouldClose) {
                entry.closeQuietly()
            }
        }

        fun closeAllFds() {
            val toClose: List<PooledFd>
            synchronized(poolLock) {
                toClose = ArrayList(fdPool.values)
                fdPool.clear()
                for (e in toClose) {
                    e.pendingClose = true
                }
            }
            for (e in toClose) {
                if (e.refCount <= 0) {
                    e.closeQuietly()
                }
            }
        }
    }

    private val handles = ConcurrentHashMap<String, Handle>()

    fun register(context: Context, audioRpfUri: Uri): String =
        registerSource(context, audioRpfUri, listOf(audioRpfUri))

    fun registerSource(context: Context, configRpfUri: Uri, packUris: List<Uri>): String {
        val archiveId = computeArchiveId(configRpfUri)
        val effectiveUris = if (packUris.isNotEmpty()) packUris else listOf(configRpfUri)
        val existing = handles[archiveId]
        if (existing != null && existing.packUris == effectiveUris) {
            return archiveId
        }
        val prev = handles.put(archiveId, Handle(context.applicationContext, archiveId, effectiveUris))
        prev?.closeAllFds()
        return archiveId
    }

    fun get(archiveId: String): Handle? = handles[archiveId]

    fun computeArchiveId(configRpfUri: Uri): String {
        val h = Rpf9TextTableParser.joaat(configRpfUri.toString())
        return String.format(Locale.ROOT, "%08x", h)
    }

    fun buildStreamUri(
        archiveId: String,
        adatOffset: Long,
        seekMs: Long = 0L,
        seekable: Boolean = false,
        fileIndex: Int = 0
    ): Uri {
        val b = Uri.Builder()
            .scheme(SCHEME)
            .authority("adat")
            .appendPath(archiveId)
            .appendPath(adatOffset.toString(16))
        if (fileIndex > 0) {
            b.appendQueryParameter("fileIdx", fileIndex.toString())
        }
        if (seekMs > 0L) {
            b.appendQueryParameter("seekMs", seekMs.toString())
        }
        if (seekable) {
            b.appendQueryParameter("seekable", "1")
        }
        return b.build()
    }

    fun buildBankWaveUri(
        archiveId: String,
        wave: Rpf9SpeechWaveEntry
    ): Uri = buildBankWaveUri(
        archiveId = archiveId,
        fileIndex = wave.fileIndex,
        adatOffset = wave.adatOffset,
        dataRelOffset = wave.dataRelOffset,
        dataSize = wave.dataSize,
        channels = wave.channels,
        sampleRate = wave.sampleRate,
        totalFrames = wave.totalFrames
    )

    fun buildBankWaveUri(
        archiveId: String,
        fileIndex: Int,
        adatOffset: Long,
        dataRelOffset: Int,
        dataSize: Int,
        channels: Int,
        sampleRate: Int,
        totalFrames: Long
    ): Uri {
        return Uri.Builder()
            .scheme(SCHEME)
            .authority("bank")
            .appendPath(archiveId)
            .appendPath(fileIndex.toString())
            .appendPath(adatOffset.toString(16))
            .appendPath(dataRelOffset.toString(16))
            .appendPath(dataSize.toString(16))
            .appendQueryParameter("ch", channels.coerceIn(1, 2).toString())
            .appendQueryParameter("sr", sampleRate.takeIf { it > 0 }?.toString() ?: "48000")
            .appendQueryParameter("frames", totalFrames.coerceAtLeast(0L).toString())
            .build()
    }
}

/**
 * Pure-Kotlin, zero-decryption dual-mode RPF9 scanner & persistent binary index cache (v5).
 *
 * Supports BOTH:
 * - Mode 1 (Full Intact Dump): single `audio.rpf` (`9FPR`) + optional `data.rpf` + optional `.ttpf`.
 * - Mode 2 (Modular Extracted Pack): `audio_config.rpf` (root or `config/`) + modular
 *   `Core.RadioStation.*.rpf` files (root or 1-level category subfolders) + optional `text_bundle/`
 *   loose `.bin` files + `icons/` PNGs.
 *
 * Pipeline (ZERO hardcoded offsets, ZERO external key files, ZERO TOC decryption):
 * - Step A: Locate 18-entry unencrypted config `9FPR` starting at offset `0L` and reassemble
 *           `music_common` (v86), `sounds_common` (v166), `speech2_common` (v18), and `packlist`.
 * - Step B: Load `text_bundle/` loose `.bin` files if present, falling back to `data.rpf` sliding scan.
 * - Step C: 4 KiB-aligned fast-hop `ADAT` scan across `audio.rpf` or each modular `.rpf` pack,
 *           indexing both streamed `0x48` audio clips and resident non-streamed `0x76` speech banks.
 */
object Rpf9ArchiveScanner {

    private const val CACHE_MAGIC = 0x58493952 // "R9IX" LE
    const val CACHE_FORMAT_VERSION = 5

    const val MIN_TALK_EPISODE_PART_MS = 60_000L

    private const val SECTOR_ALIGN = 2048L
    private const val PAGE_ALIGN = 4096L
    private const val ZLIB_CHUNK_SIZE = 65_536

    private val HASH_FLASH_FM = Rpf9TextTableParser.joaat("radio_flash_fm")
    private val HASH_MIX_VERIFY = Rpf9TextTableParser.joaat("audio_mix_haitian")
    private val HASH_TRACK_1302S = Rpf9TextTableParser.joaat("1302s")
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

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
     * Mode 1 convenience overload: loads or scans a single intact `audio.rpf` + optional `data.rpf`.
     */
    fun loadOrScan(
        context: Context,
        audioRpfUri: Uri,
        dataRpfUri: Uri?
    ): Rpf9SeriesIndex? {
        val source = Rpf9ArchiveSource(
            configRpfUri = audioRpfUri,
            packFiles = listOf(Rpf9PackFile("audio.rpf", audioRpfUri)),
            isModular = false,
            dataRpfUri = dataRpfUri,
            textBundle = null
        )
        return loadOrScan(context, source)
    }

    /**
     * Dual-mode entry point: loads the [Rpf9SeriesIndex] from in-memory cache, persistent
     * binary cache v5 (`< 50 ms`), or executes the zero-decryption fast-hop scan.
     */
    fun loadOrScan(
        context: Context,
        source: Rpf9ArchiveSource
    ): Rpf9SeriesIndex? {
        val appCtx = context.applicationContext
        val packUris = source.packFiles.map { it.uri }
        val archiveId = Rpf9StreamRegistry.registerSource(appCtx, source.configRpfUri, packUris)
        memoryCache[archiveId]?.let { return it }

        val lock = scanLocks.computeIfAbsent(archiveId) { Any() }
        synchronized(lock) {
            memoryCache[archiveId]?.let { return it }

            val cacheKey = buildSourceCacheKey(appCtx, archiveId, source)

            readBinaryCache(appCtx, archiveId, source.configRpfUri, source.dataRpfUri, cacheKey)?.let { cached ->
                // Re-sync registry if cache stored exact pack list
                memoryCache[archiveId] = cached
                return cached
            }

            val scanned = scanFromSource(appCtx, archiveId, source) ?: return null
            writeBinaryCache(appCtx, archiveId, cacheKey, scanned)
            memoryCache[archiveId] = scanned
            return scanned
        }
    }

    private fun buildSourceCacheKey(
        context: Context,
        archiveId: String,
        source: Rpf9ArchiveSource
    ): String {
        val sb = StringBuilder(256)
        sb.append(archiveId).append('|').append(if (source.isModular) "M" else "S").append('|')
        sb.append(queryFileSignature(context, source.configRpfUri)).append('|')
        sb.append(source.dataRpfUri?.let { queryFileSignature(context, it) } ?: "noData").append('|')
        val tb = source.textBundle
        if (tb != null && tb.hasAny()) {
            sb.append("tb:")
            sb.append(tb.channelRosterUri?.let { queryFileSignature(context, it) } ?: "0").append(',')
            sb.append(tb.englishMainUri?.let { queryFileSignature(context, it) } ?: "0").append(',')
            sb.append(tb.trackIdIndexUri?.let { queryFileSignature(context, it) } ?: "0").append(',')
            sb.append(tb.trackIdStringsUri?.let { queryFileSignature(context, it) } ?: "0")
        } else {
            sb.append("noTb")
        }
        if (source.isModular) {
            sb.append("|packs:").append(source.packFiles.size).append(':')
            var packSigHash = 0
            for (pf in source.packFiles) {
                val tok = "${pf.packName}=${queryFileSignature(context, pf.uri)}"
                packSigHash = Rpf9TextTableParser.joaatPartial(tok, packSigHash)
            }
            sb.append(String.format(Locale.ROOT, "%08x", Rpf9TextTableParser.joaatFinalize(packSigHash)))
        }
        return sb.toString()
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

    internal data class StepAResult(
        val configRpfOffset: Long,
        val nextRpfOffset: Long,
        val musicRelBytes: ByteArray,
        val soundsRelBytes: ByteArray,
        val speech2RelBytes: ByteArray?,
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
     * Inflates a single zlib stream starting at [startOff] in [raw] up to [peekLimit] (optional).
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
     * Step A: Scans `2048 B`-aligned `9FPR` headers starting at `off = 0L` (handling BOTH
     * intact `audio.rpf` where config sits at `0x2000` AND standalone `audio_config.rpf` where
     * config sits at `0x0000`) and reassembles `music_common` (v86), `sounds_common` (v166),
     * `speech2_common` (v18), and `config/packlist` in RAM.
     */
    internal fun runStepAConfigBootstrap(channel: FileChannel, fileSize: Long): StepAResult? {
        var cfgOff = -1L
        var cfgTocEnd = 0L
        var off = 0L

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
            GTRadioLogger.w("Rpf9ArchiveScanner: Failed to locate 18-entry config archive")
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
        var speech2Rel: ByteArray? = null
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
                        when (ver) {
                            Rpf9RelParser.REL_VERSION_MUSIC -> {
                                if (musicRel == null || assembled.size > musicRel.size) {
                                    musicRel = assembled
                                }
                            }
                            Rpf9RelParser.REL_VERSION_SOUNDS -> {
                                if (soundsRel == null || assembled.size > soundsRel.size) {
                                    soundsRel = assembled
                                }
                            }
                            Rpf9SpeechParser.REL_VERSION_SPEECH2 -> {
                                if (assembled.size > 1_000_000 &&
                                    (speech2Rel == null || assembled.size > speech2Rel.size)
                                ) {
                                    speech2Rel = assembled
                                }
                            }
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
            speech2RelBytes = speech2Rel,
            packList = packList
        )
    }

    private fun readUriBytes(context: Context, uri: Uri?): ByteArray? {
        if (uri == null) return null
        return try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Step B: Loads pre-extracted `text_bundle/` loose binaries when present, falling back
     * gracefully to `data.rpf` sliding-window discovery.
     */
    private fun runStepBTextResolution(
        context: Context,
        textBundleUris: Rpf9TextBundleUris?,
        dataRpfUri: Uri?
    ): Rpf9TextBundle {
        if (textBundleUris != null && textBundleUris.hasAny()) {
            val loaded = Rpf9TextTableParser.loadTextBundleFromRawBytes(
                channelRosterBytes = readUriBytes(context, textBundleUris.channelRosterUri),
                englishMainBytes = readUriBytes(context, textBundleUris.englishMainUri),
                trackIdIndexBytes = readUriBytes(context, textBundleUris.trackIdIndexUri),
                trackIdStringsBytes = readUriBytes(context, textBundleUris.trackIdStringsUri)
            )
            if (loaded.displayNamesByHash.isNotEmpty() || loaded.trackTitlesById.isNotEmpty() || dataRpfUri == null) {
                return loaded
            }
        }
        return runStepBDataDiscovery(context, dataRpfUri)
    }

    /**
     * Streams `data.rpf` in 8 MiB sliding windows using 64-byte zlib peeks with zero hardcoded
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

    private data class StepCResult(
        val streamedAdats: List<Rpf9AdatParser.AdatSummary>,
        val bankAdats: List<Rpf9AdatParser.AdatSummary>,
        val bytesRead: Long
    )

    /**
     * Step C: 4 KiB-aligned fast-hop `ADAT` scan across a single `FileChannel`.
     * - In Mode 1 (`fixedRpfIndex < 0`): increments `curRpfIdx` on every nested `9FPR` header
     *   and parses `0x76` bank waves strictly inside radio packs (`rpfIndex in radioBankRpfIndices`).
     * - In Mode 2 (`fixedRpfIndex >= 0`): scans a standalone modular `.rpf` from offset `0L`
     *   assigning `fixedRpfIndex` and `fileIndex` to all discovered ADATs.
     */
    private fun scanSingleChannelFastHop(
        channel: FileChannel,
        fileSize: Long,
        startOffset: Long,
        fileIndex: Int,
        fixedRpfIndex: Int,
        radioBankRpfIndices: Set<Int>,
        streamedOut: MutableList<Rpf9AdatParser.AdatSummary>,
        bankOut: MutableList<Rpf9AdatParser.AdatSummary>
    ): Long {
        val bytesRead = LongArray(1)
        var pos = startOffset
        var curRpfIdx = if (fixedRpfIndex >= 0) fixedRpfIndex else 1
        var curRpfOff = startOffset

        while (pos + 16L <= fileSize) {
            val page = Rpf9AdatParser.preadFully(channel, pos, PAGE_ALIGN.toInt())
            bytesRead[0] += page.size.toLong()
            if (page.size < 16) break

            val magic = ByteBuffer.wrap(page, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            when (magic) {
                Rpf9AdatParser.MAGIC_RPF9 -> {
                    if (fixedRpfIndex < 0) {
                        curRpfIdx++
                    }
                    curRpfOff = pos
                    val tocEnd = ByteBuffer.wrap(page, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    val step = alignUp(tocEnd, PAGE_ALIGN)
                    pos += if (step > 0L) step else PAGE_ALIGN
                }
                Rpf9AdatParser.MAGIC_ADAT -> {
                    val wantBanks = curRpfIdx in radioBankRpfIndices
                    val summary = Rpf9AdatParser.parseHeaderForScan(
                        channel = channel,
                        adatOffset = pos,
                        initialPage = page,
                        rpfIndex = curRpfIdx,
                        rpfOffset = curRpfOff,
                        bytesReadCounter = bytesRead,
                        fileIndex = fileIndex,
                        parseBankWaves = wantBanks
                    )
                    if (summary != null && summary.adatSize > 0) {
                        if (summary.isStreamed) {
                            streamedOut.add(summary)
                        } else if (summary.bankWaves.isNotEmpty()) {
                            bankOut.add(summary)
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
        return bytesRead[0]
    }

    private fun scanFromSource(
        context: Context,
        archiveId: String,
        source: Rpf9ArchiveSource
    ): Rpf9SeriesIndex? {
        val totalStart = SystemClock.uptimeMillis()

        val stepA: StepAResult
        val stepAMs: Long
        val streamedAdats = ArrayList<Rpf9AdatParser.AdatSummary>(3200)
        val bankAdats = ArrayList<Rpf9AdatParser.AdatSummary>(32)
        var hopBytesRead = 0L
        val stepCMs: Long

        val packToRpfIdx = HashMap<String, Int>(128)
        val rpfIdxToPackName = HashMap<Int, String>(128)

        try {
            val cfgPfd = context.contentResolver.openFileDescriptor(source.configRpfUri, "r")
                ?: return null
            cfgPfd.use { fd ->
                FileInputStream(fd.fileDescriptor).use { fis ->
                    val ch = fis.channel
                    val fSize = ch.size()

                    val tA = SystemClock.uptimeMillis()
                    stepA = runStepAConfigBootstrap(ch, fSize) ?: return null
                    stepAMs = SystemClock.uptimeMillis() - tA

                    for ((i, pk) in stepA.packList.withIndex()) {
                        val lower = pk.lowercase(Locale.ROOT)
                        packToRpfIdx[lower] = 2 + i
                        rpfIdxToPackName[2 + i] = lower
                    }

                    val tC = SystemClock.uptimeMillis()
                    if (!source.isModular) {
                        val radioIndices = rpfIdxToPackName.entries
                            .filter { it.value.startsWith("core.radiostation.") }
                            .map { it.key }
                            .toHashSet()
                        hopBytesRead += scanSingleChannelFastHop(
                            channel = ch,
                            fileSize = fSize,
                            startOffset = stepA.nextRpfOffset,
                            fileIndex = 0,
                            fixedRpfIndex = -1,
                            radioBankRpfIndices = radioIndices,
                            streamedOut = streamedAdats,
                            bankOut = bankAdats
                        )
                    } else {
                        // Mode 2: scan each modular .rpf pack independently from offset 0L
                        var syntheticIdx = 1000
                        for ((fileIdx, pf) in source.packFiles.withIndex()) {
                            val normPack = normalizeModularPackName(pf.packName)
                            val logicalIdx = packToRpfIdx[normPack] ?: run {
                                val assigned = syntheticIdx++
                                packToRpfIdx[normPack] = assigned
                                rpfIdxToPackName[assigned] = normPack
                                assigned
                            }
                            val radioSet = if (normPack.startsWith("core.radiostation.")) {
                                setOf(logicalIdx)
                            } else {
                                emptySet()
                            }
                            try {
                                context.contentResolver.openFileDescriptor(pf.uri, "r")?.use { pfd ->
                                    FileInputStream(pfd.fileDescriptor).use { pfis ->
                                        val pch = pfis.channel
                                        hopBytesRead += scanSingleChannelFastHop(
                                            channel = pch,
                                            fileSize = pch.size(),
                                            startOffset = 0L,
                                            fileIndex = fileIdx,
                                            fixedRpfIndex = logicalIdx,
                                            radioBankRpfIndices = radioSet,
                                            streamedOut = streamedAdats,
                                            bankOut = bankAdats
                                        )
                                    }
                                }
                            } catch (e: Exception) {
                                GTRadioLogger.log("[RPF9] Skipping unreadable modular pack '${pf.packName}'", e)
                            }
                        }
                    }
                    stepCMs = SystemClock.uptimeMillis() - tC
                }
            }
        } catch (e: Exception) {
            GTRadioLogger.log("Rpf9ArchiveScanner: Error scanning RPF9 source", e)
            return null
        }

        val tB = SystemClock.uptimeMillis()
        val textBundle = runStepBTextResolution(context, source.textBundle, source.dataRpfUri)
        val stepBMs = SystemClock.uptimeMillis() - tB

        val musicRel = Rpf9RelParser.parseRelContainer(stepA.musicRelBytes) ?: return null
        val soundsRel = Rpf9RelParser.parseRelContainer(stepA.soundsRelBytes) ?: return null
        val graph = Rpf9RelParser.buildMusicGraph(musicRel, soundsRel, textBundle)
        val speechVoices = stepA.speech2RelBytes?.let {
            Rpf9SpeechParser.parseSpeech2Rel(it, radioBanksOnly = true)
        }.orEmpty()
        val voiceWaveSets = HashMap<Int, HashSet<Int>>(speechVoices.size * 2).apply {
            for ((vh, vt) in speechVoices) {
                put(vh, vt.expandAllWaveHashes29())
            }
        }

        // Index streamed ADATs by 29-bit stream hash and by rpfIndex
        val adatsByHash29 = HashMap<Int, ArrayList<Rpf9AdatParser.AdatSummary>>(streamedAdats.size * 2)
        val adatsByRpfIdx = HashMap<Int, ArrayList<Rpf9AdatParser.AdatSummary>>(128)
        val adatByLoc = HashMap<Rpf9FileOffsetKey, Rpf9AdatParser.AdatSummary>(streamedAdats.size * 2)
        for (a in streamedAdats) {
            adatByLoc[Rpf9FileOffsetKey(a.fileIndex, a.adatOffset)] = a
            adatsByRpfIdx.getOrPut(a.rpfIndex) { ArrayList() }.add(a)
            for (h29 in a.streamHashes29) {
                adatsByHash29.getOrPut(h29) { ArrayList(2) }.add(a)
            }
        }

        // Index all cid=15 music TrackSettings and sounds_common streams by primaryHash29 for fast reverse lookup
        val trackSettingsByH29 = HashMap<Int, ArrayList<Rpf9RelParser.ParsedTrack>>(graph.allMusicTrackSettings.size * 2)
        for (tr in graph.allMusicTrackSettings) {
            trackSettingsByH29.getOrPut(tr.primaryHash29) { ArrayList(2) }.add(tr)
        }
        val soundStreamsByH29 = HashMap<Int, ArrayList<Rpf9RelParser.ParsedTrack>>(graph.allSoundStreamsByHash.size * 2)
        for (tr in graph.allSoundStreamsByHash.values) {
            soundStreamsByH29.getOrPut(tr.primaryHash29) { ArrayList(2) }.add(tr)
        }

        fun buildClipFromSummary(
            matched: Rpf9AdatParser.AdatSummary,
            track: Rpf9RelParser.ParsedTrack?
        ): Rpf9ClipEntry {
            return Rpf9ClipEntry(
                soundHash = track?.soundHash ?: 0,
                containerHash29 = track?.primaryHash29 ?: matched.primaryStreamHash29,
                adatOffset = matched.adatOffset,
                adatSize = matched.adatSize,
                durationMs = track?.durationMs?.toLong()?.takeIf { it > 0L }
                    ?: kotlin.math.round(matched.durationMs).toLong(),
                channels = matched.channels,
                sampleRate = matched.sampleRate,
                stemCount = matched.stemCount,
                asciiHint = track?.asciiHint.orEmpty(),
                artistHint = track?.artistHint.orEmpty(),
                trackMarkers = matched.trackMarkers,
                djWindow = matched.djWindow,
                fileIndex = matched.fileIndex
            )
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
            return buildClipFromSummary(matched, track)
        }

        fun resolveAdatSummaryWithRelHints(summary: Rpf9AdatParser.AdatSummary): Rpf9ClipEntry {
            val h0 = summary.primaryStreamHash29
            fun findBestTrack(list: List<Rpf9RelParser.ParsedTrack>?): Rpf9RelParser.ParsedTrack? {
                if (list.isNullOrEmpty()) return null
                var best: Rpf9RelParser.ParsedTrack? = null
                var bestScore = -1
                var bestDelta = Double.MAX_VALUE
                for (tr in list) {
                    val delta = kotlin.math.abs(summary.durationMs - tr.durationMs.toDouble())
                    if (delta > 1.5) continue
                    val score = (if (tr.asciiHint.isNotBlank()) 2 else 0) + (if (tr.artistHint.isNotBlank()) 1 else 0)
                    if (best == null || score > bestScore || (score == bestScore && delta < bestDelta)) {
                        best = tr
                        bestScore = score
                        bestDelta = delta
                    }
                }
                return best
            }
            val track = findBestTrack(trackSettingsByH29[h0]) ?: findBestTrack(soundStreamsByH29[h0])
            return buildClipFromSummary(summary, track)
        }

        // Index 0x76 wave banks by pack name
        val bankAdatsByPack = HashMap<String, ArrayList<Rpf9AdatParser.AdatSummary>>(32)
        for (ba in bankAdats) {
            val pk = rpfIdxToPackName[ba.rpfIndex] ?: continue
            bankAdatsByPack.getOrPut(pk) { ArrayList(2) }.add(ba)
        }

        // Resolve shared Adverts & News pools first so talk stations can exclude shared clips
        val sharedRpfSet = packToRpfIdx["core.radiostation.shared"]?.let { setOf(it) }
        val newsRpfSet = packToRpfIdx["core.radiostation.news"]?.let { setOf(it) }
        val sharedAdverts = graph.sharedAdverts.mapNotNull { resolveClip(it, sharedRpfSet) }
        val sharedNews = graph.sharedNews.mapNotNull { resolveClip(it, newsRpfSet) }
        val sharedNonNativeKeys = HashSet<Rpf9FileOffsetKey>((sharedAdverts.size + sharedNews.size) * 2).apply {
            for (c in sharedAdverts) add(c.locationKey)
            for (c in sharedNews) add(c.locationKey)
        }

        // First pass: resolve broadcast stations & record all claimed broadcast clip locations
        data class PendingStation(
            val parsed: Rpf9RelParser.ParsedStation,
            val displayName: String,
            val isTalkStation: Boolean,
            val isContinuousMix: Boolean,
            val trackLists: MutableList<Rpf9TrackListEntry>,
            val talkShows: List<Rpf9TalkShowEntry>,
            val primaryPackName: String?
        )

        val pendingStations = ArrayList<PendingStation>(graph.broadcastStations.size)
        val claimedBroadcastClipKeys = HashSet<Rpf9FileOffsetKey>(2048)
        val consumedPackNames = HashSet<String>(64).apply {
            add("core.radiostation.shared")
            add("core.radiostation.news")
        }

        for (st in graph.broadcastStations) {
            val resolvedLists = ArrayList<Rpf9TrackListEntry>(st.trackLists.size)
            var musicClipsCount = 0
            var longestSingleClipMs = 0L
            var longestClipMarkerCount = 0
            val musicPackVotes = HashMap<String, Int>()
            val allPackVotes = HashMap<String, Int>()

            for (tl in st.trackLists) {
                val clips = ArrayList<Rpf9ClipEntry>(tl.tracks.size)
                for (tr in tl.tracks) {
                    resolveClip(tr)?.let { c ->
                        clips.add(c)
                        claimedBroadcastClipKeys.add(c.locationKey)
                        val pk = adatByLoc[c.locationKey]?.let { rpfIdxToPackName[it.rpfIndex] }
                        if (pk != null && pk != "core.radiostation.shared" && pk != "core.radiostation.news") {
                            val basePk = pk.removeSuffix("_unlockables").removeSuffix("_hidden")
                            allPackVotes[basePk] = (allPackVotes[basePk] ?: 0) + 1
                            if (tl.category == Rpf9RelParser.TrackCategory.MUSIC ||
                                tl.category == Rpf9RelParser.TrackCategory.MUSIC_NIGHT
                            ) {
                                musicPackVotes[basePk] = (musicPackVotes[basePk] ?: 0) + 1
                            }
                        }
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
                    sharedNonNativeKeys = sharedNonNativeKeys,
                    trackArtistsById = textBundle.trackArtistsById,
                    trackTitlesById = textBundle.trackTitlesById,
                    stationFallbackName = displayName
                )
            } else {
                emptyList()
            }
            val isTalkStation = !isContinuousMix && musicClipsCount == 0 &&
                (talkShows.isNotEmpty() || resolvedLists.size >= 10)

            val primaryPack = (if (musicPackVotes.isNotEmpty()) musicPackVotes else allPackVotes)
                .maxByOrNull { it.value }?.key
            if (primaryPack != null) {
                consumedPackNames.add(primaryPack)
                consumedPackNames.add("${primaryPack}_unlockables")
                consumedPackNames.add("${primaryPack}_hidden")
            }

            pendingStations.add(
                PendingStation(
                    parsed = st,
                    displayName = displayName,
                    isTalkStation = isTalkStation,
                    isContinuousMix = isContinuousMix,
                    trackLists = resolvedLists,
                    talkShows = talkShows,
                    primaryPackName = primaryPack
                )
            )
        }

        // Helper: match a 0x76 wave bank to its exact speech2_common VoiceTable by highest h29 overlap
        fun matchSpeechVoiceForBank(
            bank: Rpf9AdatParser.AdatSummary,
            preferredVoiceHashes: List<Int>
        ): Rpf9SpeechParser.SpeechVoiceTable? {
            if (speechVoices.isEmpty() || bank.bankWaves.isEmpty()) return null
            val bankH29 = HashSet<Int>(bank.bankWaves.size * 2)
            for (w in bank.bankWaves) bankH29.add(w.hash29)

            fun findBestIn(candidates: Collection<Int>): Pair<Rpf9SpeechParser.SpeechVoiceTable?, Int> {
                var bestVoice: Rpf9SpeechParser.SpeechVoiceTable? = null
                var bestOverlap = 0
                for (vh in candidates) {
                    val vSet = voiceWaveSets[vh] ?: continue
                    var overlap = 0
                    for (h in bankH29) {
                        if (h in vSet) overlap++
                    }
                    if (overlap > bestOverlap) {
                        bestOverlap = overlap
                        bestVoice = speechVoices[vh]
                    }
                }
                return bestVoice to bestOverlap
            }

            if (preferredVoiceHashes.isNotEmpty()) {
                val (prefVoice, prefOverlap) = findBestIn(preferredVoiceHashes)
                if (prefVoice != null && prefOverlap * 2 >= bankH29.size) {
                    return prefVoice
                }
            }
            val (anyVoice, anyOverlap) = findBestIn(speechVoices.keys)
            return if (anyVoice != null && anyOverlap * 2 >= bankH29.size) anyVoice else null
        }

        // Second pass:
        // 1. Recover skipped broadcast tracks from companion *_unlockables & *_hidden packs (non-mix stations)
        // 2. Attach unmixed *_hidden Tracklist clips for continuous-mix broadcast stations
        // 3. Index & classify all resident 0x76 DJ speech waves (base + *_unlockables banks)
        val resolvedStations = ArrayList<Rpf9StationEntry>(pendingStations.size)
        var totalSpeechWaves = 0
        var totalRecoveredBroadcastTracks = 0

        for (ps in pendingStations) {
            val primaryPack = ps.primaryPackName
            var unmixedClips: List<Rpf9ClipEntry> = emptyList()

            if (!ps.isTalkStation && primaryPack != null) {
                if (!ps.isContinuousMix) {
                    // Merge any unmatched MUSIC ADATs from <primaryPack>_unlockables & <primaryPack>_hidden
                    val extraClips = ArrayList<Rpf9ClipEntry>()
                    for (suffix in arrayOf("_unlockables", "_hidden")) {
                        val compRpfIdx = packToRpfIdx["$primaryPack$suffix"] ?: continue
                        val compAdats = adatsByRpfIdx[compRpfIdx] ?: continue
                        for (a in compAdats) {
                            val loc = Rpf9FileOffsetKey(a.fileIndex, a.adatOffset)
                            if (loc in claimedBroadcastClipKeys) continue
                            if (a.durationMs < 20_000.0) continue
                            val resolved = resolveAdatSummaryWithRelHints(a)
                            extraClips.add(resolved)
                            claimedBroadcastClipKeys.add(loc)
                        }
                    }
                    if (extraClips.isNotEmpty()) {
                        ps.trackLists.add(
                            Rpf9TrackListEntry(
                                trackListHash = 0,
                                category = Rpf9RelParser.TrackCategory.MUSIC,
                                clips = extraClips
                            )
                        )
                        totalRecoveredBroadcastTracks += extraClips.size
                    }
                } else {
                    // Continuous-mix broadcast station: attach standalone unmixed tracks from <primaryPack>_hidden
                    val hiddenRpfIdx = packToRpfIdx["${primaryPack}_hidden"]
                    if (hiddenRpfIdx != null) {
                        val hiddenAdats = adatsByRpfIdx[hiddenRpfIdx].orEmpty()
                        if (hiddenAdats.isNotEmpty()) {
                            val rawUnmixed = hiddenAdats.map { resolveAdatSummaryWithRelHints(it) }
                            val mixClips = ps.trackLists.flatMap { it.clips }
                            unmixedClips = enrichUnmixedClipsFromMix(
                                unmixedClips = rawUnmixed,
                                continuousMixClips = mixClips,
                                trackTitlesById = textBundle.trackTitlesById,
                                trackArtistsById = textBundle.trackArtistsById
                            )
                        }
                    }
                }
            }

            // Classify resident 0x76 DJ speech banks (base pack + *_unlockables pack)
            val stationSpeechWaves = ArrayList<Rpf9SpeechWaveEntry>()
            if (!ps.isTalkStation && !ps.isContinuousMix && primaryPack != null) {
                val allStationMusicClips = ps.trackLists
                    .filter {
                        it.category == Rpf9RelParser.TrackCategory.MUSIC ||
                            it.category == Rpf9RelParser.TrackCategory.MUSIC_NIGHT
                    }
                    .flatMap { it.clips }

                val baseBanks = bankAdatsByPack[primaryPack].orEmpty()
                for (bank in baseBanks) {
                    val voice = matchSpeechVoiceForBank(bank, ps.parsed.djVoiceHashes)
                    stationSpeechWaves.addAll(
                        Rpf9SpeechParser.classifyBankWaves(
                            fileIndex = bank.fileIndex,
                            adatOffset = bank.adatOffset,
                            bankWaves = bank.bankWaves,
                            voiceTable = voice,
                            stationMusicClips = allStationMusicClips,
                            trackTitlesById = textBundle.trackTitlesById
                        )
                    )
                }

                val unlockBanks = bankAdatsByPack["${primaryPack}_unlockables"].orEmpty()
                for (bank in unlockBanks) {
                    val voice = matchSpeechVoiceForBank(bank, emptyList())
                    stationSpeechWaves.addAll(
                        Rpf9SpeechParser.classifyBankWaves(
                            fileIndex = bank.fileIndex,
                            adatOffset = bank.adatOffset,
                            bankWaves = bank.bankWaves,
                            voiceTable = voice,
                            stationMusicClips = allStationMusicClips,
                            trackTitlesById = textBundle.trackTitlesById
                        )
                    )
                }
                totalSpeechWaves += stationSpeechWaves.size
            }

            resolvedStations.add(
                Rpf9StationEntry(
                    stationHash = ps.parsed.stationHash,
                    displayNameHash = ps.parsed.displayNameHash,
                    displayName = ps.displayName,
                    wheelPosition = ps.parsed.wheelPosition,
                    volumeOffsetDb = ps.parsed.volumeOffsetDb,
                    isTalkStation = ps.isTalkStation,
                    isContinuousMix = ps.isContinuousMix,
                    trackLists = ps.trackLists,
                    talkShows = ps.talkShows,
                    speechWaves = stationSpeechWaves,
                    unmixedTracklistClips = unmixedClips
                )
            )
        }

        // Resolve Podcasts
        val podcasts = ArrayList<Rpf9PodcastShowEntry>(graph.podcastShows.size)
        for (show in graph.podcastShows) {
            val eps = show.episodes.mapNotNull { resolveClip(it) }
            if (eps.isNotEmpty()) {
                for (c in eps) {
                    adatByLoc[c.locationKey]?.let { rpfIdxToPackName[it.rpfIndex] }?.let { consumedPackNames.add(it) }
                }
                val showTitle = textBundle.resolveDisplayName(Rpf9TextTableParser.joaat(show.channelId))
                    ?: show.channelId
                podcasts.add(Rpf9PodcastShowEntry(show.channelId, showTitle, eps))
            }
        }

        // Resolve all 5 Club / Venue Mixes (preferring 1-stem the_vault over redundant 3-stem dj_mixes_the_vault)
        data class MixSpec(
            val channelId: String,
            val primaryPacks: List<String>,
            val fallbackPacks: List<String> = emptyList(),
            val hiddenUnmixedPack: String? = null
        )
        val mixSpecs = listOf(
            MixSpec(
                channelId = "audio_mix_haitian",
                primaryPacks = listOf("core.radiostation.haitian_mixtape"),
                hiddenUnmixedPack = "core.radiostation.haitian_mixtape_hidden"
            ),
            MixSpec(
                channelId = "audio_mix_the_vault",
                primaryPacks = listOf("core.radiostation.the_vault"),
                fallbackPacks = listOf("core.radiostation.dj_mixes_the_vault")
            ),
            MixSpec(
                channelId = "audio_mix_joh_01",
                primaryPacks = listOf("core.radiostation.club_joh_bodega", "core.radiostation.club_joh_tracks")
            ),
            MixSpec(
                channelId = "audio_mix_vyb_01",
                primaryPacks = listOf("core.radiostation.club_vyb_stevie_j")
            ),
            MixSpec(
                channelId = "audio_mix_giorgios_apartment",
                primaryPacks = listOf("core.radiostation.dj_mixes_giorgios_apartment")
            )
        )
        // Mark all mix packs (including excluded 3-stem duplicate) as consumed so they never appear in Ambient
        for (spec in mixSpecs) {
            consumedPackNames.addAll(spec.primaryPacks)
            consumedPackNames.addAll(spec.fallbackPacks)
            spec.hiddenUnmixedPack?.let { consumedPackNames.add(it) }
        }

        val mixes = ArrayList<Rpf9MixEntry>(mixSpecs.size)
        for (spec in mixSpecs) {
            val primaryRpfs = spec.primaryPacks.mapNotNull { packToRpfIdx[it] }.toSet()
            val targetRpfs = if (primaryRpfs.isNotEmpty()) {
                primaryRpfs
            } else {
                spec.fallbackPacks.mapNotNull { packToRpfIdx[it] }.toSet()
            }
            if (targetRpfs.isEmpty()) continue

            val seenLocs = HashSet<Rpf9FileOffsetKey>()
            val clips = ArrayList<Rpf9ClipEntry>()
            for (rpfIdx in targetRpfs) {
                for (a in adatsByRpfIdx[rpfIdx].orEmpty()) {
                    val loc = Rpf9FileOffsetKey(a.fileIndex, a.adatOffset)
                    if (seenLocs.add(loc)) {
                        clips.add(resolveAdatSummaryWithRelHints(a))
                    }
                }
            }
            if (clips.isEmpty()) continue
            clips.sortWith(compareByDescending<Rpf9ClipEntry> { it.durationMs >= 20L * 60_000L }
                .thenBy { it.fileIndex }
                .thenBy { it.adatOffset })

            val unmixedClips = spec.hiddenUnmixedPack?.let { packToRpfIdx[it] }?.let { hIdx ->
                val rawUnmixed = adatsByRpfIdx[hIdx].orEmpty().map { resolveAdatSummaryWithRelHints(it) }
                if (rawUnmixed.isNotEmpty()) {
                    enrichUnmixedClipsFromMix(
                        unmixedClips = rawUnmixed,
                        continuousMixClips = clips,
                        trackTitlesById = textBundle.trackTitlesById,
                        trackArtistsById = textBundle.trackArtistsById
                    )
                } else {
                    emptyList()
                }
            }.orEmpty()

            val mixTitle = textBundle.resolveDisplayName(Rpf9TextTableParser.joaat(spec.channelId))
                ?: formatMixFallbackTitle(spec.primaryPacks.first())
            mixes.add(Rpf9MixEntry(spec.channelId, mixTitle, clips, unmixedClips))
        }

        // Auto-discover optional Ambient & Venue packs (empty/hidden if those packs are absent)
        val ambientCollections = ArrayList<Rpf9AmbientCollectionEntry>()
        for ((rpfIdx, packName) in rpfIdxToPackName) {
            if (!packName.startsWith("core.radiostation.")) continue
            if (packName in consumedPackNames) continue
            if (packName.contains(".podcast_")) continue
            if (packName.endsWith("_unlockables") || packName.endsWith("_hidden")) continue
            val packAdats = adatsByRpfIdx[rpfIdx].orEmpty()
            if (packAdats.isEmpty()) continue
            val clips = packAdats
                .sortedBy { it.adatOffset }
                .map { resolveAdatSummaryWithRelHints(it) }
            ambientCollections.add(
                Rpf9AmbientCollectionEntry(
                    collectionId = packName,
                    displayName = formatAmbientPackTitle(packName),
                    clips = clips
                )
            )
        }
        ambientCollections.sortBy { it.displayName.lowercase(Locale.ROOT) }

        val totalMs = SystemClock.uptimeMillis() - totalStart
        GTRadioLogger.log(
            "[RPF9] Scan complete in ${totalMs}ms (mode=${if (source.isModular) "MODULAR" else "INTACT"}, " +
                "cfg=${stepAMs}ms, text=${stepBMs}ms, hop=${stepCMs}ms, read=${hopBytesRead / (1024 * 1024)}MiB): " +
                "${resolvedStations.size} stations (+$totalRecoveredBroadcastTracks recovered), " +
                "$totalSpeechWaves speech waves, ${sharedAdverts.size} adverts, ${sharedNews.size} news, " +
                "${podcasts.size} podcasts, ${mixes.size} mixes, ${ambientCollections.size} ambient packs"
        )

        return Rpf9SeriesIndex(
            archiveId = archiveId,
            audioRpfUri = source.configRpfUri,
            dataRpfUri = source.dataRpfUri,
            stations = resolvedStations,
            sharedAdverts = sharedAdverts,
            sharedNews = sharedNews,
            podcasts = podcasts,
            mixes = mixes,
            trackTitlesById = textBundle.trackTitlesById,
            trackArtistsById = textBundle.trackArtistsById,
            channelRosterIds = textBundle.channelRosterIds,
            sourceFiles = source.packFiles.map { it.uri.toString() },
            ambientCollections = ambientCollections
        )
    }

    internal fun normalizeModularPackName(rawFileName: String): String {
        val lower = rawFileName.trim().lowercase(Locale.ROOT).removeSuffix(".rpf")
        return if (lower.startsWith("core.")) lower else "core.radiostation.$lower"
    }

    internal fun formatMixFallbackTitle(packName: String): String {
        val stem = packName.lowercase(Locale.ROOT)
            .removePrefix("core.radiostation.")
            .removePrefix("dj_mixes_")
            .removePrefix("club_vyb_")
            .removePrefix("club_joh_")
        return Rpf9MetadataRepository.formatAsciiHint(stem).ifBlank { packName }
    }

    internal fun formatAmbientPackTitle(packName: String): String {
        val stem = packName.lowercase(Locale.ROOT)
            .removePrefix("core.radiostation.")
            .removePrefix("hidden_radio_")
            .removePrefix("hiddenradio")
            .removePrefix("hidden_")
            .removePrefix("radio_")
        return Rpf9MetadataRepository.formatAsciiHint(stem).ifBlank { packName }
    }

    /**
     * Dynamically enriches standalone unmixed `*_hidden` clips that lack `0xBD` TrackIDs by
     * cross-matching against the parent continuous mix's `0xBD` TrackID list:
     * 1. Matches clips carrying `cid=12` `asciiHint` against unmatched mix TrackIDs by normalized
     *    title equality/containment.
     * 2. If exactly one untitled hidden clip and one unmatched mix TrackID remain, binds them
     *    deterministically with zero hardcoded song names.
     */
    internal fun enrichUnmixedClipsFromMix(
        unmixedClips: List<Rpf9ClipEntry>,
        continuousMixClips: List<Rpf9ClipEntry>,
        trackTitlesById: Map<Int, String>,
        trackArtistsById: Map<Int, String>
    ): List<Rpf9ClipEntry> {
        if (unmixedClips.isEmpty() || continuousMixClips.isEmpty()) return unmixedClips

        val mixTrackIds = LinkedHashSet<Int>()
        for (mc in continuousMixClips) {
            for (m in mc.trackMarkers) {
                if (m.trackId > 1 && m.trackId != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) {
                    mixTrackIds.add(m.trackId)
                }
            }
        }
        if (mixTrackIds.isEmpty()) return unmixedClips

        val claimedMixTids = HashSet<Int>()
        for (c in unmixedClips) {
            val tid = c.primaryTrackId
            if (tid in mixTrackIds && trackTitlesById.containsKey(tid)) {
                claimedMixTids.add(tid)
            }
        }
        val unmatchedMixTids = mixTrackIds.filterTo(ArrayList()) { it !in claimedMixTids }
        if (unmatchedMixTids.isEmpty()) return unmixedClips

        fun normAlnum(s: String): String = NON_ALNUM_REGEX.replace(s.lowercase(Locale.ROOT), "")

        val out = unmixedClips.toMutableList()
        val stillUntitledIndices = ArrayList<Int>()

        for (i in out.indices) {
            val c = out[i]
            val curTid = c.primaryTrackId
            val hasResolvedTitle = curTid > 1 && !trackTitlesById[curTid].isNullOrBlank()
            if (hasResolvedTitle) continue

            val hintNorm = normAlnum(c.asciiHint.removeSuffix("_DSC"))
            if (hintNorm.length >= 3) {
                var matchedIdx = -1
                for (mIdx in unmatchedMixTids.indices) {
                    val candTid = unmatchedMixTids[mIdx]
                    val titleNorm = normAlnum(trackTitlesById[candTid].orEmpty())
                    if (titleNorm.isNotEmpty() &&
                        (titleNorm == hintNorm || titleNorm.contains(hintNorm) || hintNorm.contains(titleNorm))
                    ) {
                        matchedIdx = mIdx
                        break
                    }
                }
                if (matchedIdx >= 0) {
                    val assignedTid = unmatchedMixTids.removeAt(matchedIdx)
                    out[i] = c.copy(
                        trackMarkers = listOf(Rpf9AdatParser.TrackIdMarker(assignedTid, 0L, 0L))
                    )
                    continue
                }
            }
            if (curTid <= 1 && c.asciiHint.isBlank()) {
                stillUntitledIndices.add(i)
            }
        }

        if (stillUntitledIndices.size == 1 && unmatchedMixTids.size == 1) {
            val idx = stillUntitledIndices[0]
            val tid = unmatchedMixTids[0]
            if (!trackTitlesById[tid].isNullOrBlank() || !trackArtistsById[tid].isNullOrBlank()) {
                out[idx] = out[idx].copy(
                    trackMarkers = listOf(Rpf9AdatParser.TrackIdMarker(tid, 0L, 0L))
                )
            }
        }
        return out
    }

    /**
     * Legacy overload preserving `Set<Long>` signature for unit tests.
     */
    fun extractTalkShows(
        stationHash: Int,
        trackLists: List<Rpf9TrackListEntry>,
        sharedNonNativeOffsets: Set<Long>,
        trackArtistsById: Map<Int, String>,
        trackTitlesById: Map<Int, String>,
        stationFallbackName: String
    ): List<Rpf9TalkShowEntry> {
        val keys = sharedNonNativeOffsets.mapTo(HashSet(sharedNonNativeOffsets.size * 2)) {
            Rpf9FileOffsetKey(0, it)
        }
        return extractTalkShows(
            stationHash = stationHash,
            trackLists = trackLists,
            sharedNonNativeKeys = keys,
            trackArtistsById = trackArtistsById,
            trackTitlesById = trackTitlesById,
            stationFallbackName = stationFallbackName
        )
    }

    /**
     * Dynamically extracts ordered multi-part Talk Radio shows and episodes from an RPF9
     * talk station's TrackLists with zero hardcoded hashes or titles.
     */
    @JvmName("extractTalkShowsByKeys")
    fun extractTalkShows(
        stationHash: Int,
        trackLists: List<Rpf9TrackListEntry>,
        sharedNonNativeKeys: Set<Rpf9FileOffsetKey>,
        trackArtistsById: Map<Int, String>,
        trackTitlesById: Map<Int, String>,
        stationFallbackName: String
    ): List<Rpf9TalkShowEntry> {
        val grouped = LinkedHashMap<Int, ArrayList<Pair<Int, List<Rpf9ClipEntry>>>>()
        val seenSequences = HashSet<List<Rpf9FileOffsetKey>>()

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

            val nativeClips = tl.clips.filter { it.locationKey !in sharedNonNativeKeys }
            if (nativeClips.isEmpty()) continue

            val parts = nativeClips.filter { clip ->
                val tid = clip.primaryTrackId
                val hasValidTrackId = tid > 1 && tid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID
                hasValidTrackId || clip.durationMs >= MIN_TALK_EPISODE_PART_MS
            }
            if (parts.isEmpty()) continue

            val seqKey = parts.map { it.locationKey }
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

    // ── Persistent Binary Cache v5 (`context.filesDir/rpf9_index_cache_<id>.bin`) ──

    private fun cacheFile(context: Context, archiveId: String): File =
        File(context.filesDir, "rpf9_index_cache_$archiveId.bin")

    private fun writeClip(dos: DataOutputStream, c: Rpf9ClipEntry) {
        dos.writeInt(c.fileIndex)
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
        val fileIndex = dis.readInt()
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
            djWindow = djWin,
            fileIndex = fileIndex
        )
    }

    private fun writeSpeechWave(dos: DataOutputStream, w: Rpf9SpeechWaveEntry) {
        dos.writeInt(w.fileIndex)
        dos.writeLong(w.adatOffset)
        dos.writeInt(w.waveIndex)
        dos.writeInt(w.hash29)
        dos.writeInt(w.dataRelOffset)
        dos.writeInt(w.dataSize)
        dos.writeLong(w.totalFrames)
        dos.writeInt(w.sampleRate)
        dos.writeByte(w.channels)
        dos.writeByte(w.category.ordinal)
        dos.writeInt(w.targetTrackKey)
    }

    private fun readSpeechWave(
        dis: DataInputStream,
        speechCats: Array<Rpf9SpeechCategory>
    ): Rpf9SpeechWaveEntry {
        val fileIndex = dis.readInt()
        val adatOff = dis.readLong()
        val waveIdx = dis.readInt()
        val h29 = dis.readInt()
        val relOff = dis.readInt()
        val dataSz = dis.readInt()
        val totalFrames = dis.readLong()
        val sr = dis.readInt()
        val ch = dis.readUnsignedByte()
        val catOrd = dis.readUnsignedByte()
        val targetKey = dis.readInt()
        return Rpf9SpeechWaveEntry(
            fileIndex = fileIndex,
            adatOffset = adatOff,
            waveIndex = waveIdx,
            hash29 = h29,
            dataRelOffset = relOff,
            dataSize = dataSz,
            totalFrames = totalFrames,
            sampleRate = sr,
            channels = ch,
            category = speechCats.getOrElse(catOrd) { Rpf9SpeechCategory.OTHER },
            targetTrackKey = targetKey
        )
    }

    internal fun writeBinaryCacheToFile(
        target: File,
        cacheKey: String,
        index: Rpf9SeriesIndex
    ) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(tmp), 65_536)).use { dos ->
                dos.writeInt(CACHE_MAGIC)
                dos.writeInt(CACHE_FORMAT_VERSION)
                dos.writeUTF(cacheKey)

                // Source file table (v5)
                dos.writeInt(index.sourceFiles.size)
                for (sf in index.sourceFiles) {
                    dos.writeUTF(sf)
                }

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
                    dos.writeInt(st.speechWaves.size)
                    for (w in st.speechWaves) writeSpeechWave(dos, w)
                    dos.writeInt(st.unmixedTracklistClips.size)
                    for (c in st.unmixedTracklistClips) writeClip(dos, c)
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
                    dos.writeInt(m.unmixedClips.size)
                    for (c in m.unmixedClips) writeClip(dos, c)
                }

                dos.writeInt(index.ambientCollections.size)
                for (amb in index.ambientCollections) {
                    dos.writeUTF(amb.collectionId)
                    dos.writeUTF(amb.displayName)
                    dos.writeInt(amb.clips.size)
                    for (c in amb.clips) writeClip(dos, c)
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

    private fun writeBinaryCache(
        context: Context,
        archiveId: String,
        cacheKey: String,
        index: Rpf9SeriesIndex
    ) {
        writeBinaryCacheToFile(cacheFile(context, archiveId), cacheKey, index)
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

    internal fun readBinaryCacheFromFile(
        file: File,
        archiveId: String,
        audioRpfUri: Uri?,
        dataRpfUri: Uri?,
        expectedCacheKey: String?
    ): Rpf9SeriesIndex? {
        if (!file.exists()) return null
        val t0 = try { SystemClock.uptimeMillis() } catch (_: Throwable) { 0L }
        return try {
            val cats = Rpf9RelParser.TrackCategory.values()
            val speechCats = Rpf9SpeechCategory.values()
            DataInputStream(BufferedInputStream(FileInputStream(file), 65_536)).use { dis ->
                if (dis.readInt() != CACHE_MAGIC) return null
                if (dis.readInt() != CACHE_FORMAT_VERSION) return null
                val storedKey = dis.readUTF()
                if (expectedCacheKey != null && storedKey != expectedCacheKey) return null

                val srcCnt = dis.readInt()
                val sourceFiles = ArrayList<String>(srcCnt)
                for (i in 0 until srcCnt) sourceFiles.add(dis.readUTF())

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
                    val speechCnt = dis.readInt()
                    val speechWaves = ArrayList<Rpf9SpeechWaveEntry>(speechCnt)
                    for (j in 0 until speechCnt) speechWaves.add(readSpeechWave(dis, speechCats))
                    val unmixedCnt = dis.readInt()
                    val unmixedClips = ArrayList<Rpf9ClipEntry>(unmixedCnt)
                    for (j in 0 until unmixedCnt) unmixedClips.add(readClip(dis))

                    stations.add(
                        Rpf9StationEntry(
                            stationHash = sh,
                            displayNameHash = dnh,
                            displayName = dName,
                            wheelPosition = wp,
                            volumeOffsetDb = volDb,
                            isTalkStation = isTalk,
                            isContinuousMix = isMix,
                            trackLists = tls,
                            talkShows = talkShows,
                            speechWaves = speechWaves,
                            unmixedTracklistClips = unmixedClips
                        )
                    )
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
                    val uCnt = dis.readInt()
                    val unmixed = ArrayList<Rpf9ClipEntry>(uCnt)
                    for (j in 0 until uCnt) unmixed.add(readClip(dis))
                    mixes.add(Rpf9MixEntry(cid, dName, clips, unmixed))
                }

                val ambCnt = dis.readInt()
                val ambient = ArrayList<Rpf9AmbientCollectionEntry>(ambCnt)
                for (i in 0 until ambCnt) {
                    val cid = dis.readUTF()
                    val dName = dis.readUTF()
                    val cCnt = dis.readInt()
                    val clips = ArrayList<Rpf9ClipEntry>(cCnt)
                    for (j in 0 until cCnt) clips.add(readClip(dis))
                    ambient.add(Rpf9AmbientCollectionEntry(cid, dName, clips))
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

                if (t0 > 0L) {
                    GTRadioLogger.log(
                        "[RPF9] Binary index cache v5 HIT in ${SystemClock.uptimeMillis() - t0}ms: " +
                            "${stations.size} stations, ${sourceFiles.size} file(s), ${adverts.size} adverts, " +
                            "${news.size} news, ${mixes.size} mixes, ${ambient.size} ambient"
                    )
                }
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
                    channelRosterIds = rosterIds,
                    sourceFiles = sourceFiles,
                    ambientCollections = ambient
                )
            }
        } catch (e: Exception) {
            if (t0 > 0L) {
                GTRadioLogger.log("[RPF9] Binary index cache miss/corrupt, rebuilding", e)
            }
            null
        }
    }
}
