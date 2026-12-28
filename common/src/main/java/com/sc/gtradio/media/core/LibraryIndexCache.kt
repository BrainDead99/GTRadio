package com.sc.gtradio.media.core
import com.sc.gtradio.media.rpf3.Rpf3KeyManager
import com.sc.gtradio.media.rpf7.Rpf7KeyManager


import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.sc.gtradio.common.FileUtils.listSimpleFiles
import com.sc.gtradio.common.GTRadioLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Persistent SAF library and station index cache.
 *
 * Stores a lightweight JSON representation of discovered station groups so cold starts can
 * hydrate station groups and MediaItem lists in < 100 ms with zero SAF IPC.
 */
object LibraryIndexCache {

    private const val CACHE_FILE_NAME = "library_index_cache.json"
    const val CACHE_VERSION = 6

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
        val folderFingerprint: String = ""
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
     * Loads the cache from disk with ZERO SAF calls by default ([validateFolders] = false).
     * Returns `null` when the file is missing, unreadable, or when [CACHE_VERSION],
     * [currentRootUri], or key fingerprint do not match the stored values.
     */
    fun loadCache(context: Context, currentRootUri: String, validateFolders: Boolean = false): CachedLibraryIndex? {
        val file = cacheFile(context)
        if (!file.exists()) {
            return null
        }

        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))

            val storedVersion = json.optInt("cacheVersion", -1)
            if (storedVersion != CACHE_VERSION) {
                GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – version mismatch (stored=$storedVersion, expected=$CACHE_VERSION)")
                return null
            }

            val storedRootUri = json.optString("rootUri", "")
            if (storedRootUri != currentRootUri) {
                GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – rootUri mismatch")
                return null
            }

            val storedFingerprint = json.optString("keyFingerprint", "")
            val currentFingerprint = computeKeyFingerprint(context)
            if (storedFingerprint != currentFingerprint) {
                GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – keyFingerprint mismatch (stored=$storedFingerprint, current=$currentFingerprint)")
                return null
            }

            val groupsArray = json.optJSONArray("groups") ?: JSONArray()
            val groups = ArrayList<CachedGroupDescriptor>(groupsArray.length())
            for (i in 0 until groupsArray.length()) {
                groups.add(parseGroupDescriptor(groupsArray.getJSONObject(i)))
            }

            val topArr = json.optJSONArray("topLevelFolders")
            val topLevelFolders = if (topArr != null) {
                val list = ArrayList<String>(topArr.length())
                for (i in 0 until topArr.length()) {
                    val s = topArr.optString(i, "").trim()
                    if (s.isNotEmpty()) list.add(s)
                }
                list
            } else {
                emptyList()
            }

            if (validateFolders) {
                for (g in groups) {
                    if (g.folderFingerprint.isNotEmpty() && g.folderUri.isNotBlank()) {
                        val currentGroupFp = StationGroup.computeFolderFingerprintForUri(context, g.folderUri)
                        if (currentGroupFp != null && currentGroupFp != g.folderFingerprint) {
                            GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – folder contents changed for '${g.groupName}'")
                            return null
                        }
                    }
                }
            }

            val rawTheme = json.opt("themeDirUri")
            val themeDirUri = if (rawTheme == null || rawTheme == JSONObject.NULL) null else rawTheme.toString()

            CachedLibraryIndex(
                cacheVersion = storedVersion,
                rootUri = storedRootUri,
                audioDirUri = json.optString("audioDirUri", ""),
                themeDirUri = themeDirUri,
                keyFingerprint = storedFingerprint,
                groups = groups,
                topLevelFolders = topLevelFolders
            )
        } catch (e: Exception) {
            GTRadioLogger.log("[SCAN] LibraryIndexCache: cache miss – failed to parse", e)
            null
        }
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
     * Serialises the current list of [StationGroup]s to the cache file atomically.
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
            val root = JSONObject()
            root.put("cacheVersion", CACHE_VERSION)
            root.put("rootUri", rootUri)
            root.put("audioDirUri", audioDirUri)
            root.put("themeDirUri", themeDirUri ?: JSONObject.NULL)
            root.put("keyFingerprint", fingerprint)

            val normFolders = normalizeTopLevelFolderTokens(topLevelFolders)
            val topArr = JSONArray()
            for (tok in normFolders) topArr.put(tok)
            root.put("topLevelFolders", topArr)

            val groupsArray = JSONArray()
            for (group in groups.sortedBy { it.groupName.lowercase(Locale.ROOT) }) {
                groupsArray.put(serialiseGroup(group.toCachedDescriptor()))
            }
            root.put("groups", groupsArray)

            val file = cacheFile(context)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
            GTRadioLogger.log("[SCAN] LibraryIndexCache: saved ${groups.size} group(s) to cache (topFolders=${normFolders.size})")
        } catch (e: Exception) {
            GTRadioLogger.log("[SCAN] LibraryIndexCache: failed to save cache", e)
        }
    }

    /**
     * Deletes the cache file.
     */
    fun invalidate(context: Context) {
        val file = cacheFile(context)
        if (file.exists()) {
            file.delete()
            GTRadioLogger.log("[SCAN] LibraryIndexCache: cache invalidated")
        }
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
            val groupExtras = Bundle().apply {
                putString("media_id", group.groupId)
            }
            val groupMeta = MediaMetadata.Builder()
                .setTitle(group.groupName)
                .setDisplayTitle(group.groupName)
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
                    putString("group_name", group.groupName)
                    for ((k, v) in st.extras) {
                        putString(k, v)
                    }
                }
                val artworkUri = st.iconUri?.let { Uri.parse(it) }
                val stMeta = MediaMetadata.Builder()
                    .setTitle(st.name)
                    .setDisplayTitle(st.name)
                    .setSubtitle(group.groupName)
                    .setArtist(group.groupName)
                    .setAlbumTitle(group.groupName)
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
                    groupName = group.groupName
                )
            )
        }

        return Pair(proxies, allStations)
    }

    // ── Private helpers ─────────────────────────────────────────────────

    private fun cacheFile(context: Context): File =
        File(context.filesDir, CACHE_FILE_NAME)

    // -- Serialisation ----------------------------------------------------

    private fun serialiseGroup(desc: CachedGroupDescriptor): JSONObject {
        val obj = JSONObject()
        obj.put("groupId", desc.groupId)
        obj.put("groupName", desc.groupName)
        obj.put("folderUri", desc.folderUri)
        obj.put("formatType", desc.formatType)
        obj.put("generation", desc.generation)
        obj.put("gameCode", desc.gameCode)
        obj.put("rawContainerType", desc.rawContainerType ?: JSONObject.NULL)
        obj.put("logoUri", desc.logoUri ?: JSONObject.NULL)
        obj.put("folderFingerprint", desc.folderFingerprint)

        val rawStreamsObj = JSONObject()
        for ((k, v) in desc.rawStreamUris) {
            rawStreamsObj.put(k, v)
        }
        obj.put("rawStreamUris", rawStreamsObj)

        val sharedObj = JSONObject()
        for ((k, v) in desc.sharedUris) {
            sharedObj.put(k, v)
        }
        obj.put("sharedUris", sharedObj)

        val stationsArray = JSONArray()
        for (st in desc.stations) {
            stationsArray.put(serialiseStation(st))
        }
        obj.put("stations", stationsArray)
        return obj
    }

    private fun serialiseStation(st: CachedStationDescriptor): JSONObject {
        val obj = JSONObject()
        obj.put("mediaId", st.mediaId)
        obj.put("name", st.name)
        obj.put("fileUri", st.fileUri)
        obj.put("archiveKey", st.archiveKey)
        obj.put("rpfName", st.rpfName)
        obj.put("iconUri", st.iconUri ?: JSONObject.NULL)
        obj.put("innerDirFilter", st.innerDirFilter ?: JSONObject.NULL)

        if (!st.allowedEntryNames.isNullOrEmpty()) {
            val arr = JSONArray()
            for (n in st.allowedEntryNames) arr.put(n)
            obj.put("allowedEntryNames", arr)
        }

        if (!st.looseAwcFiles.isNullOrEmpty()) {
            val arr = JSONArray()
            for (f in st.looseAwcFiles) {
                val fObj = JSONObject()
                fObj.put("uri", f.uri)
                fObj.put("name", f.name)
                fObj.put("id", f.id)
                fObj.put("isDirectory", f.isDirectory)
                arr.put(fObj)
            }
            obj.put("looseAwcFiles", arr)
        }

        if (!st.extraSources.isNullOrEmpty()) {
            val arr = JSONArray()
            for (src in st.extraSources) {
                val sObj = JSONObject()
                sObj.put("rpfUri", src.rpfUri)
                sObj.put("innerDirFilter", src.innerDirFilter ?: JSONObject.NULL)
                sObj.put("entryNamePrefixOnCollision", src.entryNamePrefixOnCollision ?: JSONObject.NULL)
                if (!src.allowedEntryNames.isNullOrEmpty()) {
                    val aArr = JSONArray()
                    for (n in src.allowedEntryNames) aArr.put(n)
                    sObj.put("allowedEntryNames", aArr)
                }
                if (!src.looseAwcFiles.isNullOrEmpty()) {
                    val lArr = JSONArray()
                    for (f in src.looseAwcFiles) {
                        val fObj = JSONObject()
                        fObj.put("uri", f.uri)
                        fObj.put("name", f.name)
                        fObj.put("id", f.id)
                        fObj.put("isDirectory", f.isDirectory)
                        lArr.put(fObj)
                    }
                    sObj.put("looseAwcFiles", lArr)
                }
                arr.put(sObj)
            }
            obj.put("extraSources", arr)
        }

        val extrasMap = JSONObject()
        for ((k, v) in st.extras) {
            extrasMap.put(k, v)
        }
        obj.put("extras", extrasMap)
        return obj
    }

    // -- Deserialisation --------------------------------------------------

    private fun parseGroupDescriptor(json: JSONObject): CachedGroupDescriptor {
        val stationsArray = json.optJSONArray("stations") ?: JSONArray()
        val stations = ArrayList<CachedStationDescriptor>(stationsArray.length())
        for (i in 0 until stationsArray.length()) {
            stations.add(parseStationDescriptor(stationsArray.getJSONObject(i)))
        }

        val rawContainerType = json.opt("rawContainerType")
        val containerTypeStr = if (rawContainerType == null || rawContainerType == JSONObject.NULL) null else rawContainerType.toString()

        val rawLogo = json.opt("logoUri")
        val logoUri = if (rawLogo == null || rawLogo == JSONObject.NULL) null else rawLogo.toString()

        val rawStreams = HashMap<String, String>()
        val rawStreamsJson = json.optJSONObject("rawStreamUris")
        if (rawStreamsJson != null) {
            val keys = rawStreamsJson.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                rawStreams[k] = rawStreamsJson.optString(k)
            }
        }

        val sharedUris = HashMap<String, String>()
        val sharedJson = json.optJSONObject("sharedUris")
        if (sharedJson != null) {
            val keys = sharedJson.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                sharedUris[k] = sharedJson.optString(k)
            }
        }

        return CachedGroupDescriptor(
            groupId = json.getString("groupId"),
            groupName = json.getString("groupName"),
            folderUri = json.optString("folderUri", ""),
            formatType = json.optString("formatType", "GEN2_FOLDER"),
            generation = json.optInt("generation", -1),
            gameCode = json.optInt("gameCode", 0),
            rawContainerType = containerTypeStr,
            rawStreamUris = rawStreams,
            sharedUris = sharedUris,
            logoUri = logoUri,
            stations = stations,
            folderFingerprint = json.optString("folderFingerprint", "")
        )
    }

    private fun parseStationDescriptor(json: JSONObject): CachedStationDescriptor {
        val extrasJson = json.optJSONObject("extras")
        val extras = HashMap<String, String>()
        if (extrasJson != null) {
            val keys = extrasJson.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = extrasJson.optString(k)
                if (v.isNotEmpty()) {
                    extras[k] = v
                }
            }
        }
        val rawIcon = json.opt("iconUri")
        val iconUri: String? = if (rawIcon == null || rawIcon == JSONObject.NULL) null else rawIcon.toString()
        val rawInnerDir = json.opt("innerDirFilter")
        val innerDirFilter: String? = if (rawInnerDir == null || rawInnerDir == JSONObject.NULL) null else rawInnerDir.toString()

        val allowedArray = json.optJSONArray("allowedEntryNames")
        val allowedEntryNames = if (allowedArray != null && allowedArray.length() > 0) {
            ArrayList<String>(allowedArray.length()).apply {
                for (i in 0 until allowedArray.length()) {
                    val s = allowedArray.optString(i)
                    if (s.isNotEmpty()) add(s)
                }
            }
        } else null

        val looseArray = json.optJSONArray("looseAwcFiles")
        val looseAwcFiles = parseCachedSimpleFileList(looseArray)

        val extraArray = json.optJSONArray("extraSources")
        val extraSources = if (extraArray != null && extraArray.length() > 0) {
            ArrayList<CachedArchiveSource>(extraArray.length()).apply {
                for (i in 0 until extraArray.length()) {
                    val sObj = extraArray.optJSONObject(i) ?: continue
                    val rpfUri = sObj.optString("rpfUri", "")
                    if (rpfUri.isEmpty()) continue
                    val rawDir = sObj.opt("innerDirFilter")
                    val innerDir = if (rawDir == null || rawDir == JSONObject.NULL) null else rawDir.toString()
                    val rawPrefix = sObj.opt("entryNamePrefixOnCollision")
                    val prefix = if (rawPrefix == null || rawPrefix == JSONObject.NULL) null else rawPrefix.toString()
                    val sAllowedArr = sObj.optJSONArray("allowedEntryNames")
                    val sAllowed = if (sAllowedArr != null && sAllowedArr.length() > 0) {
                        ArrayList<String>(sAllowedArr.length()).apply {
                            for (j in 0 until sAllowedArr.length()) {
                                val v = sAllowedArr.optString(j)
                                if (v.isNotEmpty()) add(v)
                            }
                        }
                    } else null
                    val sLoose = parseCachedSimpleFileList(sObj.optJSONArray("looseAwcFiles"))
                    add(
                        CachedArchiveSource(
                            rpfUri = rpfUri,
                            innerDirFilter = innerDir,
                            allowedEntryNames = sAllowed,
                            looseAwcFiles = sLoose,
                            entryNamePrefixOnCollision = prefix
                        )
                    )
                }
            }
        } else null

        return CachedStationDescriptor(
            mediaId = json.getString("mediaId"),
            name = json.getString("name"),
            fileUri = json.optString("fileUri", ""),
            archiveKey = json.optString("archiveKey", ""),
            rpfName = json.optString("rpfName", ""),
            iconUri = iconUri,
            extras = extras,
            innerDirFilter = innerDirFilter,
            allowedEntryNames = allowedEntryNames,
            looseAwcFiles = looseAwcFiles,
            extraSources = extraSources
        )
    }

    private fun parseCachedSimpleFileList(looseArray: JSONArray?): List<CachedSimpleFile>? {
        if (looseArray == null || looseArray.length() <= 0) return null
        val list = ArrayList<CachedSimpleFile>(looseArray.length())
        for (i in 0 until looseArray.length()) {
            val fObj = looseArray.optJSONObject(i) ?: continue
            val u = fObj.optString("uri", "")
            val n = fObj.optString("name", "")
            val id = fObj.optString("id", "")
            val isDir = fObj.optBoolean("isDirectory", false)
            if (u.isNotEmpty() && n.isNotEmpty()) {
                list.add(CachedSimpleFile(uri = u, name = n, id = id, isDirectory = isDir))
            }
        }
        return list.takeIf { it.isNotEmpty() }
    }
}
