package com.sc.gtradio.media.core

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.sc.gtradio.common.FileUtils.listSimpleFiles
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.rpf3.Rpf3KeyManager
import com.sc.gtradio.media.rpf7.Rpf7KeyManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale

/**
 * Persistent SAF library and station index cache.
 *
 * Uses a compact buffered binary format (`library_index_cache.bin`, single-read in-memory parse
 * with URI prefix compression for large Gen4 loose-file libraries) so cold/warm starts hydrate
 * station groups in < 50 ms with ZERO SAF IPC and ZERO org.json parsing overhead.
 */
object LibraryIndexCache {

    private const val CACHE_FILE_NAME = "library_index_cache.bin"
    private const val LEGACY_JSON_FILE_NAME = "library_index_cache.json"
    internal const val CACHE_MAGIC = 0x4C494243 // "LIBC"
    const val CACHE_VERSION = 9

    // ── Data classes ────────────────────────────────────────────────────

    data class CachedLibraryIndex(
        val cacheVersion: Int,
        val rootUri: String,
        val audioDirUri: String,
        val themeDirUri: String?,
        val keyFingerprint: String,
        val groups: List<CachedGroupDescriptor>,
        val topLevelFolders: List<String> = emptyList()
    )

    data class CachedSimpleFile(
        val uri: String,
        val name: String,
        val id: String,
        val isDirectory: Boolean = false
    )

    data class CachedArchiveSource(
        val rpfUri: String,
        val innerDirFilter: String? = null,
        val allowedEntryNames: List<String>? = null,
        val looseAwcFiles: List<CachedSimpleFile>? = null,
        val entryNamePrefixOnCollision: String? = null
    )

    data class CachedRpf9PackFile(
        val packName: String,
        val uri: String,
        val kindOrdinal: Int = 0
    )

    data class CachedGroupDescriptor(
        val groupId: String,
        val groupName: String,
        val folderUri: String,
        val formatType: String,
        val generation: Int,
        val gameCode: Int = 0,
        val rawContainerType: String? = null,
        val rawStreamUris: Map<String, String> = emptyMap(),
        val sharedUris: Map<String, String> = emptyMap(),
        val logoUri: String? = null,
        val stations: List<CachedStationDescriptor>,
        val folderFingerprint: String = "",
        val seriesSubEra: String = "",
        val rpf9PackFiles: List<CachedRpf9PackFile> = emptyList(),
        val seriesId: String = "",
        val baseDisplayName: String = "",
        val customDisplayName: String? = null,
        val seriesLogoUri: String? = null,
        val customIconUris: Map<String, String> = emptyMap(),
        val radioConfUri: String? = null,
        val radioConfIconFolder: String = RadioConfIni.DEFAULT_ICON_FOLDER,
        val rpf7VenueSources: List<CachedArchiveSource> = emptyList()
    )

    data class CachedStationDescriptor(
        val mediaId: String,
        val name: String,
        val fileUri: String = "",
        val archiveKey: String = "",
        val rpfName: String = "",
        val iconUri: String? = null,
        val extras: Map<String, String> = emptyMap(),
        val innerDirFilter: String? = null,
        val allowedEntryNames: List<String>? = null,
        val looseAwcFiles: List<CachedSimpleFile>? = null,
        val extraSources: List<CachedArchiveSource>? = null
    )

    data class MediaItemGroupProxy(
        val mediaItem: MediaItem,
        val stationList: ArrayList<MediaItem>,
        val mediaId: String,
        val groupName: String
    )

    // ── Public API ──────────────────────────────────────────────────────

    /**
     * Returns a fingerprint of the current RPF3 / RPF7 key states so
     * the cache can be invalidated when keys are imported or cleared.
     */
    fun computeKeyFingerprint(context: Context): String {
        val rpf3State = if (Rpf3KeyManager.isUnlocked(context)) "unlocked" else "locked"
        val rpf7State = if (Rpf7KeyManager.isUnlocked(context)) "unlocked" else "locked"
        return "rpf3=$rpf3State|rpf7=$rpf7State"
    }

    /**
     * Ultra-fast (< 1 ms) header-only read of `themeDirUri` so service startup never parses
     * the full library cache twice just to discover the cached theme folder.
     */
    fun readCachedThemeDirUri(context: Context, currentRootUri: String): String? {
        if (currentRootUri.isBlank()) return null
        val file = cacheFile(context)
        if (!file.isFile || file.length() < 24L) return null
        return try {
            val headLen = minOf(file.length(), 4096L).toInt()
            val headBytes = ByteArray(headLen)
            BufferedInputStream(FileInputStream(file), 4096).use { bis ->
                var got = 0
                while (got < headLen) {
                    val n = bis.read(headBytes, got, headLen - got)
                    if (n <= 0) break
                    got += n
                }
                if (got < 24) return null
            }
            val r = BinReader(headBytes)
            if (r.readInt() != CACHE_MAGIC) return null
            if (r.readInt() != CACHE_VERSION) return null
            val storedRoot = r.readString()
            if (storedRoot != currentRootUri) return null
            r.readString() // audioDirUri
            r.readNullableString()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Loads the cache from disk with ZERO SAF calls by default ([validateFolders] = false).
     * Returns `null` when the file is missing, unreadable, or when [CACHE_VERSION],
     * [currentRootUri], or key fingerprint do not match the stored values.
     */
    fun loadCache(context: Context, currentRootUri: String, validateFolders: Boolean = false): CachedLibraryIndex? {
        val file = cacheFile(context)
        if (!file.isFile) {
            return null
        }

        val currentFingerprint = computeKeyFingerprint(context)
        val parsed = readFromFile(file, currentRootUri, currentFingerprint) ?: return null

        if (validateFolders) {
            for (g in parsed.groups) {
                if (g.folderFingerprint.isNotEmpty() && g.folderUri.isNotBlank()) {
                    val currentGroupFp = StationGroup.computeFolderFingerprintForUri(context, g.folderUri)
                    if (currentGroupFp != null && currentGroupFp != g.folderFingerprint) {
                        GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – folder contents changed for '${g.groupName}'")
                        return null
                    }
                }
            }
        }
        return parsed
    }

    /**
     * Lightweight ~30 ms top-level SAF folder check (1 directory listing, zero recursion).
     * Lists direct child directory names under `Audio/` (when present) or directly under [rootUriStr].
     */
    fun listTopLevelSeriesFolders(
        context: Context,
        rootUriStr: String,
        cachedAudioDirUri: String = ""
    ): Pair<String, List<String>>? {
        if (rootUriStr.isBlank()) return null
        return try {
            val targetAudioDoc = if (cachedAudioDirUri.isNotBlank()) {
                runCatching { DocumentFile.fromTreeUri(context, Uri.parse(cachedAudioDirUri)) }.getOrNull()
            } else null

            if (targetAudioDoc != null) {
                val children = targetAudioDoc.listSimpleFiles(context)
                if (children.isNotEmpty()) {
                    val tokens = normalizeTopLevelFolderTokens(
                        children.filter { it.isDirectory && !it.name.startsWith(".") }
                            .map { "${it.name.trim().lowercase(Locale.ROOT)}|${it.uri}" }
                    )
                    return cachedAudioDirUri to tokens
                }
            }

            val rootDoc = DocumentFile.fromTreeUri(context, Uri.parse(rootUriStr)) ?: return null
            val rootChildren = rootDoc.listSimpleFiles(context)
            val audioChild = rootChildren.firstOrNull { it.isDirectory && it.name.equals("Audio", ignoreCase = true) }
            if (audioChild != null) {
                val audioDoc = DocumentFile.fromTreeUri(context, audioChild.uri) ?: return null
                val audioChildren = audioDoc.listSimpleFiles(context)
                val tokens = normalizeTopLevelFolderTokens(
                    audioChildren.filter { it.isDirectory && !it.name.startsWith(".") }
                        .map { "${it.name.trim().lowercase(Locale.ROOT)}|${it.uri}" }
                )
                return audioChild.uri.toString() to tokens
            }

            val tokens = normalizeTopLevelFolderTokens(
                rootChildren.filter { it.isDirectory && !it.name.startsWith(".") }
                    .map { "${it.name.trim().lowercase(Locale.ROOT)}|${it.uri}" }
            )
            "" to tokens
        } catch (e: Exception) {
            GTRadioLogger.log("[SCAN] LibraryIndexCache: top-level folder check failed", e)
            null
        }
    }

    internal fun normalizeTopLevelFolderTokens(rawTokens: Collection<String>): List<String> {
        return rawTokens.asSequence()
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .toList()
    }

    /**
     * Pure JVM-testable check for whether top-level series directories were added, removed, or renamed.
     */
    internal fun didTopLevelFoldersChange(cachedFolders: List<String>, currentFolders: List<String>): Boolean {
        return normalizeTopLevelFolderTokens(cachedFolders) != normalizeTopLevelFolderTokens(currentFolders)
    }

    /**
     * Deterministic, order-independent structural signature of cached groups.
     * Ignores transient artwork URI differences so identical libraries never trigger a false `changed=true` UI flash.
     */
    internal fun computeStructuralSignature(groups: List<CachedGroupDescriptor>): List<String> {
        return groups.map { g ->
            val stationsSig = g.stations
                .map { st ->
                    "${st.mediaId.trim().lowercase(Locale.ROOT)}:${st.name.trim().lowercase(Locale.ROOT)}:${st.fileUri.trim()}"
                }
                .sorted()
                .joinToString(",")
            "${g.folderUri.trim()}|${g.groupName.trim().lowercase(Locale.ROOT)}|${g.formatType}|${g.generation}|${g.stations.size}|$stationsSig"
        }.sorted()
    }

    internal fun areGroupsStructurallyEqual(
        a: List<CachedGroupDescriptor>,
        b: List<CachedGroupDescriptor>
    ): Boolean = computeStructuralSignature(a) == computeStructuralSignature(b)

    /**
     * Serialises the current list of [StationGroup]s to the compact binary cache file atomically.
     */
    fun saveCache(
        context: Context,
        rootUri: String,
        groups: List<StationGroup>,
        audioDirUri: String = "",
        themeDirUri: String? = null,
        topLevelFolders: List<String> = emptyList()
    ) {
        try {
            val fingerprint = computeKeyFingerprint(context)
            val normFolders = normalizeTopLevelFolderTokens(topLevelFolders)
            val descriptors = groups
                .sortedBy { it.groupName.lowercase(Locale.ROOT) }
                .map { it.toCachedDescriptor() }
            val index = CachedLibraryIndex(
                cacheVersion = CACHE_VERSION,
                rootUri = rootUri,
                audioDirUri = audioDirUri,
                themeDirUri = themeDirUri,
                keyFingerprint = fingerprint,
                groups = descriptors,
                topLevelFolders = normFolders
            )
            val file = cacheFile(context)
            if (writeToFile(file, index)) {
                runCatching { legacyJsonFile(context).takeIf { it.exists() }?.delete() }
                GTRadioLogger.log(
                    "[SCAN] LibraryIndexCache: saved ${groups.size} group(s) to binary cache " +
                        "(${file.length()} bytes, topFolders=${normFolders.size})"
                )
            }
        } catch (e: Exception) {
            GTRadioLogger.log("[SCAN] LibraryIndexCache: failed to save cache", e)
        }
    }

    /**
     * Deletes the binary cache file (and any legacy JSON cache file).
     */
    fun invalidate(context: Context) {
        val file = cacheFile(context)
        if (file.exists()) {
            file.delete()
            GTRadioLogger.log("[SCAN] LibraryIndexCache: cache invalidated")
        }
        runCatching { legacyJsonFile(context).takeIf { it.exists() }?.delete() }
    }

    /**
     * Hydrates full [StationGroup] objects from cache descriptors without SAF folder traversal.
     */
    fun hydrateGroups(cache: CachedLibraryIndex, context: Context): ArrayList<StationGroup> {
        val groups = ArrayList<StationGroup>(cache.groups.size)
        for (desc in cache.groups) {
            try {
                groups.add(StationGroup.fromCachedDescriptor(desc, context))
            } catch (e: Exception) {
                GTRadioLogger.log("[SCAN] LibraryIndexCache: failed to hydrate group '${desc.groupName}'", e)
            }
        }
        return groups
    }

    /**
     * Builds lightweight proxy objects from cached descriptors.
     */
    fun hydrateMediaItems(cache: CachedLibraryIndex): Pair<ArrayList<MediaItemGroupProxy>, ArrayList<MediaItem>> {
        val proxies = ArrayList<MediaItemGroupProxy>(cache.groups.size)
        val allStations = ArrayList<MediaItem>()

        for (group in cache.groups) {
            val cleanGroupName = group.customDisplayName?.takeIf { it.isNotBlank() }
                ?: StationGroup.cleanFolderDisplayName(group.groupName, group.groupName)
            val resolvedSeriesId = group.seriesId.ifBlank {
                RadioConfIni.canonicalSeriesId(group.seriesSubEra, group.formatType, group.generation, group.gameCode)
            }
            val groupExtras = Bundle().apply {
                putString("media_id", group.groupId)
                putString("series_format", group.formatType)
                putInt("station_count", group.stations.size)
                if (group.seriesSubEra.isNotBlank()) {
                    putString("series_sub_era", group.seriesSubEra)
                }
                putString(RadioConfIni.EXTRA_SERIES_ID, resolvedSeriesId)
                if (group.folderUri.isNotBlank()) {
                    putString(RadioConfIni.EXTRA_SERIES_FOLDER_URI, group.folderUri)
                }
                group.radioConfUri?.takeIf { it.isNotBlank() }?.let {
                    putString(RadioConfIni.EXTRA_RADIOCONF_URI, it)
                }
                putString(RadioConfIni.EXTRA_ICON_FOLDER, group.radioConfIconFolder.ifBlank { RadioConfIni.DEFAULT_ICON_FOLDER })
                putString(RadioConfIni.EXTRA_BASE_DISPLAY_NAME, group.baseDisplayName.ifBlank { cleanGroupName })
                group.customDisplayName?.takeIf { it.isNotBlank() }?.let {
                    putString(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME, it)
                }
                group.seriesLogoUri?.takeIf { it.isNotBlank() }?.let {
                    putString(RadioConfIni.EXTRA_SERIES_LOGO_URI, it)
                }
            }
            val groupMeta = MediaMetadata.Builder()
                .setTitle(cleanGroupName)
                .setDisplayTitle(cleanGroupName)
                .setIsPlayable(false)
                .setIsBrowsable(true)
                .apply {
                    group.logoUri?.let { setArtworkUri(Uri.parse(it)) }
                }
                .setExtras(groupExtras)
                .build()
            val groupMediaItem = MediaItem.Builder()
                .setMediaId(group.groupId)
                .setMediaMetadata(groupMeta)
                .build()

            val stationItems = ArrayList<MediaItem>(group.stations.size)
            for (st in group.stations) {
                val stExtras = Bundle().apply {
                    putString("media_id", st.mediaId)
                    putString("group_name", cleanGroupName)
                    putString("series_format", group.formatType)
                    if (group.seriesSubEra.isNotBlank()) {
                        putString("series_sub_era", group.seriesSubEra)
                    }
                    for ((k, v) in st.extras) {
                        putString(k, v)
                    }
                }
                val artworkUri = st.iconUri?.let { Uri.parse(it) }
                val stMeta = MediaMetadata.Builder()
                    .setTitle(st.name)
                    .setDisplayTitle(st.name)
                    .setSubtitle(cleanGroupName)
                    .setArtist(cleanGroupName)
                    .setAlbumTitle(cleanGroupName)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .apply {
                        if (artworkUri != null) setArtworkUri(artworkUri)
                    }
                    .setExtras(stExtras)
                    .build()
                val stItem = MediaItem.Builder()
                    .setMediaId(st.mediaId)
                    .setMediaMetadata(stMeta)
                    .build()
                stationItems.add(stItem)
                allStations.add(stItem)
            }

            proxies.add(
                MediaItemGroupProxy(
                    mediaItem = groupMediaItem,
                    stationList = stationItems,
                    mediaId = group.groupId,
                    groupName = cleanGroupName
                )
            )
        }

        return Pair(proxies, allStations)
    }

    // ── Compact Binary Codec (JVM-testable) ─────────────────────────────

    internal fun writeToFile(target: File, index: CachedLibraryIndex): Boolean {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        return try {
            BufferedOutputStream(FileOutputStream(tmp), 65_536).use { bos ->
                val w = BinWriter(bos)
                w.writeInt(CACHE_MAGIC)
                w.writeInt(index.cacheVersion)
                w.writeString(index.rootUri)
                w.writeString(index.audioDirUri)
                w.writeNullableString(index.themeDirUri)
                w.writeString(index.keyFingerprint)

                w.writeInt(index.topLevelFolders.size)
                for (tok in index.topLevelFolders) {
                    w.writeString(tok)
                }

                w.writeInt(index.groups.size)
                for (g in index.groups) {
                    writeGroup(w, g)
                }
                w.finish()
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } catch (e: Throwable) {
            runCatching { tmp.delete() }
            GTRadioLogger.log("[SCAN] LibraryIndexCache: binary write failed", e as? Exception)
            false
        }
    }

    internal fun readFromFile(
        file: File,
        expectedRootUri: String,
        expectedKeyFingerprint: String
    ): CachedLibraryIndex? {
        if (!file.isFile) return null
        val len = file.length()
        if (len < 24L || len > 64L * 1024L * 1024L) return null
        return try {
            val bytes = ByteArray(len.toInt())
            BufferedInputStream(FileInputStream(file), 65_536).use { bis ->
                var off = 0
                while (off < bytes.size) {
                    val n = bis.read(bytes, off, bytes.size - off)
                    if (n <= 0) break
                    off += n
                }
                if (off != bytes.size) return null
            }
            val r = BinReader(bytes)
            if (r.readInt() != CACHE_MAGIC) return null
            val storedVersion = r.readInt()
            if (storedVersion != CACHE_VERSION) {
                GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – version mismatch (stored=$storedVersion, expected=$CACHE_VERSION)")
                return null
            }
            val storedRootUri = r.readString()
            if (storedRootUri != expectedRootUri) {
                GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – rootUri mismatch")
                return null
            }
            val audioDirUri = r.readString()
            val themeDirUri = r.readNullableString()
            val storedFingerprint = r.readString()
            if (storedFingerprint != expectedKeyFingerprint) {
                GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – keyFingerprint mismatch (stored=$storedFingerprint, current=$expectedKeyFingerprint)")
                return null
            }

            val topCount = r.readInt()
            if (topCount < 0 || topCount > 10_000) return null
            val topLevelFolders = ArrayList<String>(topCount)
            for (i in 0 until topCount) {
                val s = r.readString().trim()
                if (s.isNotEmpty()) topLevelFolders.add(s)
            }

            val groupCount = r.readInt()
            if (groupCount < 0 || groupCount > 1_000) return null
            val groups = ArrayList<CachedGroupDescriptor>(groupCount)
            for (i in 0 until groupCount) {
                groups.add(readGroup(r))
            }

            CachedLibraryIndex(
                cacheVersion = storedVersion,
                rootUri = storedRootUri,
                audioDirUri = audioDirUri,
                themeDirUri = themeDirUri,
                keyFingerprint = storedFingerprint,
                groups = groups,
                topLevelFolders = topLevelFolders
            )
        } catch (e: Throwable) {
            GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – failed to read binary cache", e as? Exception)
            null
        }
    }

    private fun computeCommonPrefix(items: List<String>): String {
        if (items.size < 2) return ""
        var prefix = items[0]
        for (i in 1 until items.size) {
            val s = items[i]
            val limit = minOf(prefix.length, s.length)
            var matched = 0
            while (matched < limit && prefix[matched] == s[matched]) {
                matched++
            }
            prefix = prefix.substring(0, matched)
            if (prefix.length < 16) return ""
        }
        return prefix
    }

    private fun writeGroup(w: BinWriter, g: CachedGroupDescriptor) {
        w.writeString(g.groupId)
        w.writeString(g.groupName)
        w.writeString(g.folderUri)
        w.writeString(g.formatType)
        w.writeInt(g.generation)
        w.writeInt(g.gameCode)
        w.writeNullableString(g.rawContainerType)
        w.writeNullableString(g.logoUri)
        w.writeString(g.folderFingerprint)
        w.writeString(g.seriesSubEra)
        w.writeString(g.seriesId)
        w.writeString(g.baseDisplayName)
        w.writeNullableString(g.customDisplayName)
        w.writeNullableString(g.seriesLogoUri)
        w.writeStringMap(g.customIconUris)
        w.writeNullableString(g.radioConfUri)
        w.writeString(g.radioConfIconFolder)

        w.writeStringMap(g.rawStreamUris)
        w.writeStringMap(g.sharedUris)

        // Prefix-compressed RPF9 pack files (deduplicated pack names + shared SAF URI prefix)
        val packs = g.rpf9PackFiles
        w.writeInt(packs.size)
        if (packs.isNotEmpty()) {
            val uriPrefix = computeCommonPrefix(packs.map { it.uri })
            val uniquePackNames = LinkedHashMap<String, Int>()
            for (p in packs) {
                if (!uniquePackNames.containsKey(p.packName)) {
                    uniquePackNames[p.packName] = uniquePackNames.size
                }
            }
            w.writeString(uriPrefix)
            w.writeInt(uniquePackNames.size)
            for (pn in uniquePackNames.keys) {
                w.writeString(pn)
            }
            val pLen = uriPrefix.length
            for (p in packs) {
                w.writeInt(uniquePackNames[p.packName] ?: 0)
                w.writeString(if (pLen > 0) p.uri.substring(pLen) else p.uri)
                w.writeInt(p.kindOrdinal)
            }
        }

        w.writeInt(g.stations.size)
        for (st in g.stations) {
            writeStation(w, st)
        }

        w.writeInt(g.rpf7VenueSources.size)
        for (src in g.rpf7VenueSources) {
            w.writeString(src.rpfUri)
            w.writeNullableString(src.innerDirFilter)
            w.writeNullableString(src.entryNamePrefixOnCollision)
            w.writeStringList(src.allowedEntryNames)
            writeSimpleFileList(w, src.looseAwcFiles)
        }
    }

    private fun readGroup(r: BinReader): CachedGroupDescriptor {
        val groupId = r.readString()
        val rawGroupName = r.readString()
        val folderUri = r.readString()
        val formatType = r.readString()
        val generation = r.readInt()
        val gameCode = r.readInt()
        val rawContainerType = r.readNullableString()
        val logoUri = r.readNullableString()
        val folderFingerprint = r.readString()
        val seriesSubEra = r.readString()
        val seriesId = r.readString()
        val baseDisplayName = r.readString()
        val customDisplayName = r.readNullableString()
        val seriesLogoUri = r.readNullableString()
        val customIconUris = r.readStringMap()
        val radioConfUri = r.readNullableString()
        val radioConfIconFolder = r.readString().ifBlank { RadioConfIni.DEFAULT_ICON_FOLDER }
        val groupName = customDisplayName?.takeIf { it.isNotBlank() }
            ?: StationGroup.cleanFolderDisplayName(rawGroupName, rawGroupName)

        val rawStreamUris = r.readStringMap()
        val sharedUris = r.readStringMap()

        val packCount = r.readInt()
        if (packCount < 0 || packCount > 250_000) throw EOFException("Invalid packCount=$packCount")
        val rpf9PackFiles = if (packCount == 0) {
            emptyList()
        } else {
            val uriPrefix = r.readString()
            val nameTableSize = r.readInt()
            if (nameTableSize < 0 || nameTableSize > 100_000) throw EOFException("Invalid nameTableSize=$nameTableSize")
            val nameTable = Array(nameTableSize) { r.readString() }
            val list = ArrayList<CachedRpf9PackFile>(packCount)
            for (i in 0 until packCount) {
                val nameIdx = r.readInt()
                val suffix = r.readString()
                val kindOrd = r.readInt()
                val pName = if (nameIdx in nameTable.indices) nameTable[nameIdx] else ""
                val fullUri = if (uriPrefix.isEmpty()) suffix else uriPrefix + suffix
                list.add(CachedRpf9PackFile(pName, fullUri, kindOrd))
            }
            list
        }

        val stationCount = r.readInt()
        if (stationCount < 0 || stationCount > 5_000) throw EOFException("Invalid stationCount=$stationCount")
        val stations = ArrayList<CachedStationDescriptor>(stationCount)
        for (i in 0 until stationCount) {
            stations.add(readStation(r))
        }

        val venueSourceCount = r.readInt()
        if (venueSourceCount < 0 || venueSourceCount > 1_000) throw EOFException("Invalid venueSourceCount=$venueSourceCount")
        val rpf7VenueSources = if (venueSourceCount == 0) {
            emptyList()
        } else {
            ArrayList<CachedArchiveSource>(venueSourceCount).apply {
                for (i in 0 until venueSourceCount) {
                    val rpfUri = r.readString()
                    val innerDir = r.readNullableString()
                    val prefix = r.readNullableString()
                    val allowed = r.readStringList()
                    val loose = readSimpleFileList(r)
                    if (rpfUri.isNotEmpty() || !loose.isNullOrEmpty()) {
                        add(CachedArchiveSource(rpfUri, innerDir, allowed, loose, prefix))
                    }
                }
            }
        }

        return CachedGroupDescriptor(
            groupId = groupId,
            groupName = groupName,
            folderUri = folderUri,
            formatType = formatType,
            generation = generation,
            gameCode = gameCode,
            rawContainerType = rawContainerType,
            rawStreamUris = rawStreamUris,
            sharedUris = sharedUris,
            logoUri = logoUri,
            stations = stations,
            folderFingerprint = folderFingerprint,
            seriesSubEra = seriesSubEra,
            rpf9PackFiles = rpf9PackFiles,
            seriesId = seriesId,
            baseDisplayName = baseDisplayName,
            customDisplayName = customDisplayName,
            seriesLogoUri = seriesLogoUri,
            customIconUris = customIconUris,
            radioConfUri = radioConfUri,
            radioConfIconFolder = radioConfIconFolder,
            rpf7VenueSources = rpf7VenueSources
        )
    }

    private fun writeStation(w: BinWriter, st: CachedStationDescriptor) {
        w.writeString(st.mediaId)
        w.writeString(st.name)
        w.writeString(st.fileUri)
        w.writeString(st.archiveKey)
        w.writeString(st.rpfName)
        w.writeNullableString(st.iconUri)
        w.writeNullableString(st.innerDirFilter)
        w.writeStringList(st.allowedEntryNames)
        writeSimpleFileList(w, st.looseAwcFiles)
        val extra = st.extraSources
        w.writeInt(extra?.size ?: 0)
        if (extra != null) {
            for (src in extra) {
                w.writeString(src.rpfUri)
                w.writeNullableString(src.innerDirFilter)
                w.writeNullableString(src.entryNamePrefixOnCollision)
                w.writeStringList(src.allowedEntryNames)
                writeSimpleFileList(w, src.looseAwcFiles)
            }
        }
        w.writeStringMap(st.extras)
    }

    private fun readStation(r: BinReader): CachedStationDescriptor {
        val mediaId = r.readString()
        val name = r.readString()
        val fileUri = r.readString()
        val archiveKey = r.readString()
        val rpfName = r.readString()
        val iconUri = r.readNullableString()
        val innerDirFilter = r.readNullableString()
        val allowedEntryNames = r.readStringList()
        val looseAwcFiles = readSimpleFileList(r)
        val extraCount = r.readInt()
        if (extraCount < 0 || extraCount > 1_000) throw EOFException("Invalid extraCount=$extraCount")
        val extraSources = if (extraCount == 0) {
            null
        } else {
            ArrayList<CachedArchiveSource>(extraCount).apply {
                for (i in 0 until extraCount) {
                    val rpfUri = r.readString()
                    val innerDir = r.readNullableString()
                    val prefix = r.readNullableString()
                    val allowed = r.readStringList()
                    val loose = readSimpleFileList(r)
                    if (rpfUri.isNotEmpty()) {
                        add(CachedArchiveSource(rpfUri, innerDir, allowed, loose, prefix))
                    }
                }
            }.takeIf { it.isNotEmpty() }
        }
        val extras = r.readStringMap()
        return CachedStationDescriptor(
            mediaId = mediaId,
            name = name,
            fileUri = fileUri,
            archiveKey = archiveKey,
            rpfName = rpfName,
            iconUri = iconUri,
            extras = extras,
            innerDirFilter = innerDirFilter,
            allowedEntryNames = allowedEntryNames,
            looseAwcFiles = looseAwcFiles,
            extraSources = extraSources
        )
    }

    private fun writeSimpleFileList(w: BinWriter, list: List<CachedSimpleFile>?) {
        val n = list?.size ?: 0
        w.writeInt(n)
        if (list != null) {
            for (f in list) {
                w.writeString(f.uri)
                w.writeString(f.name)
                w.writeString(f.id)
                w.writeInt(if (f.isDirectory) 1 else 0)
            }
        }
    }

    private fun readSimpleFileList(r: BinReader): List<CachedSimpleFile>? {
        val n = r.readInt()
        if (n < 0 || n > 50_000) throw EOFException("Invalid simpleFileCount=$n")
        if (n == 0) return null
        val out = ArrayList<CachedSimpleFile>(n)
        for (i in 0 until n) {
            val u = r.readString()
            val name = r.readString()
            val id = r.readString()
            val isDir = r.readInt() != 0
            if (u.isNotEmpty() && name.isNotEmpty()) {
                out.add(CachedSimpleFile(u, name, id, isDir))
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    private fun cacheFile(context: Context): File =
        File(context.filesDir, CACHE_FILE_NAME)

    private fun legacyJsonFile(context: Context): File =
        File(context.filesDir, LEGACY_JSON_FILE_NAME)

    private class BinWriter(private val out: BufferedOutputStream) {
        private val buf = ByteArray(65_536)
        private var pos = 0

        private fun ensureSpace(bytes: Int) {
            if (pos + bytes > buf.size) flushBuffer()
        }

        private fun flushBuffer() {
            if (pos > 0) {
                out.write(buf, 0, pos)
                pos = 0
            }
        }

        fun writeInt(v: Int) {
            ensureSpace(4)
            buf[pos++] = (v and 0xFF).toByte()
            buf[pos++] = ((v ushr 8) and 0xFF).toByte()
            buf[pos++] = ((v ushr 16) and 0xFF).toByte()
            buf[pos++] = ((v ushr 24) and 0xFF).toByte()
        }

        fun writeString(s: String) {
            val len = s.length
            if (len == 0) {
                writeInt(0)
                return
            }
            var pureAscii = true
            for (i in 0 until len) {
                if (s[i].code >= 128) {
                    pureAscii = false
                    break
                }
            }
            if (pureAscii) {
                writeInt(len)
                if (len <= buf.size) {
                    ensureSpace(len)
                    for (i in 0 until len) buf[pos++] = s[i].code.toByte()
                } else {
                    flushBuffer()
                    out.write(s.toByteArray(Charsets.UTF_8))
                }
            } else {
                val bytes = s.toByteArray(Charsets.UTF_8)
                writeInt(bytes.size)
                if (bytes.size <= buf.size) {
                    ensureSpace(bytes.size)
                    System.arraycopy(bytes, 0, buf, pos, bytes.size)
                    pos += bytes.size
                } else {
                    flushBuffer()
                    out.write(bytes)
                }
            }
        }

        fun writeNullableString(s: String?) {
            if (s == null) {
                writeInt(-1)
            } else {
                writeString(s)
            }
        }

        fun writeStringList(list: List<String>?) {
            val n = list?.size ?: 0
            writeInt(n)
            if (list != null) {
                for (item in list) writeString(item)
            }
        }

        fun writeStringMap(map: Map<String, String>) {
            writeInt(map.size)
            for ((k, v) in map) {
                writeString(k)
                writeString(v)
            }
        }

        fun finish() {
            flushBuffer()
            out.flush()
        }
    }

    private class BinReader(private val data: ByteArray) {
        private var pos = 0
        private var asciiScratch = CharArray(256)

        fun readInt(): Int {
            if (pos + 4 > data.size) throw EOFException("Unexpected EOF reading int")
            val b0 = data[pos++].toInt() and 0xFF
            val b1 = data[pos++].toInt() and 0xFF
            val b2 = data[pos++].toInt() and 0xFF
            val b3 = data[pos++].toInt() and 0xFF
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        fun readString(): String {
            val len = readInt()
            if (len == 0) return ""
            if (len < 0 || pos + len > data.size) throw EOFException("Invalid string length=$len")
            return decodeBytes(len)
        }

        fun readNullableString(): String? {
            val len = readInt()
            if (len == -1) return null
            if (len == 0) return ""
            if (len < 0 || pos + len > data.size) throw EOFException("Invalid nullable string length=$len")
            return decodeBytes(len)
        }

        private fun decodeBytes(byteLen: Int): String {
            val start = pos
            pos += byteLen
            var pureAscii = true
            for (i in start until start + byteLen) {
                if (data[i].toInt() < 0) {
                    pureAscii = false
                    break
                }
            }
            if (pureAscii) {
                if (asciiScratch.size < byteLen) {
                    asciiScratch = CharArray(maxOf(byteLen, asciiScratch.size * 2))
                }
                val chars = asciiScratch
                for (i in 0 until byteLen) {
                    chars[i] = (data[start + i].toInt() and 0x7F).toChar()
                }
                return String(chars, 0, byteLen)
            }
            return String(data, start, byteLen, Charsets.UTF_8)
        }

        fun readStringList(): List<String>? {
            val n = readInt()
            if (n < 0 || n > 100_000) throw EOFException("Invalid list size=$n")
            if (n == 0) return null
            val out = ArrayList<String>(n)
            for (i in 0 until n) {
                val s = readString()
                if (s.isNotEmpty()) out.add(s)
            }
            return out.takeIf { it.isNotEmpty() }
        }

        fun readStringMap(): HashMap<String, String> {
            val n = readInt()
            if (n < 0 || n > 100_000) throw EOFException("Invalid map size=$n")
            val map = HashMap<String, String>((n * 4) / 3 + 4)
            for (i in 0 until n) {
                val k = readString()
                val v = readString()
                if (k.isNotEmpty()) map[k] = v
            }
            return map
        }
    }
}
