package com.sc.gtradio.media.lyrics

import android.content.Context
import androidx.preference.PreferenceManager
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.RadioSegmentType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

sealed class LyricsFetchResult {
    data class Found(val document: LyricsDocument, val fromCache: Boolean) : LyricsFetchResult()
    data class Instrumental(val fromCache: Boolean) : LyricsFetchResult()
    data class NotFound(val fromCache: Boolean) : LyricsFetchResult()
    data class Error(val message: String) : LyricsFetchResult()
}

/**
 * Runtime zero-API-key LRCLIB lyrics repository with strictly internal disk caching
 * (`context.filesDir/lyrics_cache/`), 7-day negative-miss TTL, in-memory LRU, in-flight request
 * deduplication, and atomic per-track offset persistence (`lyrics_offsets.tsv`).
 *
 * Scoped strictly to the opt-in Gen4 (`gen4_rpf9`) Online Lyrics Beta pilot.
 */
object LyricsRepository {

    const val PREF_KEY_ONLINE_LYRICS_GEN4_BETA = "online_lyrics_gen4_beta"
    const val GEN4_PILOT_SERIES_ID = "gen4_rpf9"
    const val CACHE_DIR_NAME = "lyrics_cache"
    const val OFFSETS_FILE_NAME = "lyrics_offsets.tsv"
    const val NEGATIVE_MISS_TTL_MS = 7L * 24L * 60L * 60L * 1000L

    const val USER_AGENT = "GTRadio/1.1.2 (https://github.com/BrainDead99/GTRadio)"
    const val CONNECT_TIMEOUT_MS = 5_000
    const val READ_TIMEOUT_MS = 7_000
    private const val MEMORY_LRU_CAPACITY = 32
    private const val DUR_META_PREFIX = ";gtradio_dur="

    private val FEAT_PAREN_REGEX = Regex("""\s*[\(\[]\s*(?:feat\.?|ft\.?|featuring)\s+[^\)\]]+[\)\]]""", RegexOption.IGNORE_CASE)
    private val FEAT_TRAILING_REGEX = Regex("""\s+(?:feat\.?|ft\.?|featuring)\s+.*$""", RegexOption.IGNORE_CASE)
    private val EDITION_PAREN_REGEX = Regex(
        """\s*[\(\[][^\)\]]*(?:remaster|deluxe|radio edit|clean|explicit|album version|single version|bonus track|edit)[^\)\]]*[\)\]]""",
        RegexOption.IGNORE_CASE
    )
    private val NON_ALNUM_SPACE_REGEX = Regex("""[^a-z0-9]+""")

    private val memoryLru = object : LinkedHashMap<String, LyricsDocument>(MEMORY_LRU_CAPACITY + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsDocument>?): Boolean {
            return size > MEMORY_LRU_CAPACITY
        }
    }

    private val inFlightRequests = ConcurrentHashMap<String, CompletableDeferred<LyricsFetchResult>>()

    private val offsetsLock = Any()
    @Volatile
    private var offsetsLoaded = false
    private val offsetsByKey = LinkedHashMap<String, Long>()

    fun isEnabled(context: Context): Boolean {
        return try {
            PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
                .getBoolean(PREF_KEY_ONLINE_LYRICS_GEN4_BETA, false)
        } catch (_: Throwable) {
            false
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        runCatching {
            PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
                .edit()
                .putBoolean(PREF_KEY_ONLINE_LYRICS_GEN4_BETA, enabled)
                .apply()
        }
    }

    /**
     * Strict pilot scope & non-music gate.
     *
     * Returns `true` ONLY when:
     * - `lyricsEnabled == true` (opt-in Beta toggle ON)
     * - `seriesId == "gen4_rpf9"`
     * - active segment is a real music song ([RadioSegmentType.Song])
     * - NOT a talk station, talk/podcast episode, ambient/venue track, or `skipAlbumArt` track
     * - both `artist` and `title` are non-blank and not filtered as talk/news/mix placeholders
     */
    fun isEligibleForLyrics(
        lyricsEnabled: Boolean,
        seriesId: String?,
        segmentType: RadioSegmentType,
        isTalkStation: Boolean,
        isTalkOrPodcastEpisode: Boolean,
        isAmbientOrVenue: Boolean,
        skipAlbumArt: Boolean,
        artist: String?,
        title: String?
    ): Boolean {
        if (!lyricsEnabled) return false
        return isEligibleTrackMetadata(
            seriesId = seriesId,
            segmentType = segmentType,
            isTalkStation = isTalkStation,
            isTalkOrPodcastEpisode = isTalkOrPodcastEpisode,
            isAmbientOrVenue = isAmbientOrVenue,
            skipAlbumArt = skipAlbumArt,
            artist = artist,
            title = title
        )
    }

    /**
     * Same track/series eligibility check ignoring the user opt-in toggle so the UI can show
     * the subtle Lyrics button on eligible Gen4 songs and offer a one-tap enable prompt.
     */
    fun isEligibleTrackMetadata(
        seriesId: String?,
        segmentType: RadioSegmentType,
        isTalkStation: Boolean,
        isTalkOrPodcastEpisode: Boolean,
        isAmbientOrVenue: Boolean,
        skipAlbumArt: Boolean,
        artist: String?,
        title: String?
    ): Boolean {
        if (!seriesId.equals(GEN4_PILOT_SERIES_ID, ignoreCase = true)) return false
        if (segmentType != RadioSegmentType.Song) return false
        if (isTalkStation || isTalkOrPodcastEpisode || isAmbientOrVenue || skipAlbumArt) return false
        val cleanArtist = artist?.trim().orEmpty()
        val cleanTitle = title?.trim().orEmpty()
        if (cleanArtist.isEmpty() || cleanTitle.isEmpty()) return false
        if (cleanArtist.equals(cleanTitle, ignoreCase = true)) return false
        if (AlbumArtDownloader.shouldSkip(cleanArtist, cleanTitle)) return false
        return true
    }

    /**
     * Cleans artist/title strings for deterministic cache keying and LRCLIB search matching.
     */
    fun normalizeQueryText(raw: String): String {
        if (raw.isBlank()) return ""
        val nfd = Normalizer.normalize(raw, Normalizer.Form.NFD)
        val noDiacritics = StringBuilder(nfd.length)
        for (i in 0 until nfd.length) {
            val c = nfd[i]
            val t = Character.getType(c)
            if (t != Character.NON_SPACING_MARK.toInt() &&
                t != Character.COMBINING_SPACING_MARK.toInt() &&
                t != Character.ENCLOSING_MARK.toInt()
            ) {
                noDiacritics.append(c.lowercaseChar())
            }
        }
        var s = noDiacritics.toString()
        s = FEAT_PAREN_REGEX.replace(s, "")
        s = FEAT_TRAILING_REGEX.replace(s, "")
        s = EDITION_PAREN_REGEX.replace(s, "")
        s = NON_ALNUM_SPACE_REGEX.replace(s, " ").trim()
        return s
    }

    /**
     * Strips `feat.`/`ft.` and edition tags while keeping readable query casing for HTTP search fallback.
     */
    fun cleanForSearchQuery(raw: String): String {
        var s = raw.trim()
        s = FEAT_PAREN_REGEX.replace(s, "")
        s = FEAT_TRAILING_REGEX.replace(s, "")
        s = EDITION_PAREN_REGEX.replace(s, "")
        return s.trim()
    }

    /**
     * Deterministic 16-hex-char SHA-1 cache key derived from normalized artist + title.
     */
    fun trackCacheKey(artist: String, title: String): String {
        val canonical = "${normalizeQueryText(artist)}|${normalizeQueryText(title)}"
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(canonical.toByteArray(StandardCharsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            sb.append(String.format(Locale.ROOT, "%02x", digest[i]))
        }
        return sb.toString()
    }

    private fun cacheDir(context: Context): File = File(context.applicationContext.filesDir, CACHE_DIR_NAME)

    fun getMemoryCached(artist: String, title: String): LyricsDocument? {
        val key = trackCacheKey(artist, title)
        return synchronized(memoryLru) { memoryLru[key] }
    }

    /**
     * Fetches lyrics from memory LRU -> internal disk cache -> LRCLIB HTTP API (`Dispatchers.IO`).
     * Deduplicates concurrent requests for the same track.
     */
    suspend fun getLyrics(
        context: Context,
        artist: String,
        title: String,
        album: String? = null,
        actualDurationMs: Long = 0L,
        forceRefresh: Boolean = false
    ): LyricsFetchResult {
        val appCtx = context.applicationContext
        val key = trackCacheKey(artist, title)

        if (!forceRefresh) {
            synchronized(memoryLru) { memoryLru[key] }?.let { cached ->
                return if (cached.instrumental) {
                    LyricsFetchResult.Instrumental(fromCache = true)
                } else {
                    LyricsFetchResult.Found(cached, fromCache = true)
                }
            }
        }

        // Deduplicate concurrent identical fetches
        val existing = inFlightRequests[key]
        if (existing != null) {
            return existing.await()
        }
        val deferred = CompletableDeferred<LyricsFetchResult>()
        val racer = inFlightRequests.putIfAbsent(key, deferred)
        if (racer != null) {
            return racer.await()
        }

        return try {
            val result = withContext(Dispatchers.IO) {
                if (!forceRefresh) {
                    readFromDiskCache(appCtx, key)?.let { diskRes ->
                        if (diskRes is LyricsFetchResult.Found) {
                            synchronized(memoryLru) { memoryLru[key] = diskRes.document }
                        }
                        return@withContext diskRes
                    }
                }
                val netResult = fetchFromLrclib(
                    artist = artist,
                    title = title,
                    album = album,
                    actualDurationMs = actualDurationMs
                )
                persistResultToDiskCache(appCtx, key, netResult)
                if (netResult is LyricsFetchResult.Found) {
                    synchronized(memoryLru) { memoryLru[key] = netResult.document }
                }
                netResult
            }
            deferred.complete(result)
            result
        } catch (t: Throwable) {
            val err = LyricsFetchResult.Error(t.message ?: "Unable to fetch lyrics")
            deferred.complete(err)
            err
        } finally {
            inFlightRequests.remove(key, deferred)
        }
    }

    private fun readFromDiskCache(context: Context, key: String): LyricsFetchResult? {
        val dir = cacheDir(context)
        if (!dir.exists()) return null

        val lrcFile = File(dir, "$key.lrc")
        if (lrcFile.isFile) {
            return runCatching {
                val raw = lrcFile.readText(StandardCharsets.UTF_8)
                val (durSec, body) = extractDurationHeader(raw)
                val doc = LrcParser.parseLrc(syncedLrc = body, sourceDurationSec = durSec)
                if (doc.syncedLines.isNotEmpty() || doc.plainLines.isNotEmpty()) {
                    LyricsFetchResult.Found(doc, fromCache = true)
                } else null
            }.getOrNull()
        }

        val txtFile = File(dir, "$key.txt")
        if (txtFile.isFile) {
            return runCatching {
                val raw = txtFile.readText(StandardCharsets.UTF_8)
                val (durSec, body) = extractDurationHeader(raw)
                val doc = LrcParser.parseLrc(syncedLrc = null, plainLyrics = body, sourceDurationSec = durSec)
                if (doc.plainLines.isNotEmpty()) {
                    LyricsFetchResult.Found(doc, fromCache = true)
                } else null
            }.getOrNull()
        }

        val missFile = File(dir, "$key.miss")
        if (missFile.isFile) {
            val parsed = runCatching {
                val parts = missFile.readText(StandardCharsets.UTF_8).trim().split('|', limit = 2)
                val kind = parts.getOrNull(0).orEmpty()
                val ts = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                kind to ts
            }.getOrNull()
            if (parsed != null) {
                val age = System.currentTimeMillis() - parsed.second
                if (age in 0L..NEGATIVE_MISS_TTL_MS) {
                    return when (parsed.first) {
                        "INSTRUMENTAL" -> LyricsFetchResult.Instrumental(fromCache = true)
                        else -> LyricsFetchResult.NotFound(fromCache = true)
                    }
                } else {
                    runCatching { missFile.delete() }
                }
            }
        }
        return null
    }

    private fun persistResultToDiskCache(context: Context, key: String, result: LyricsFetchResult) {
        if (result is LyricsFetchResult.Error) return
        runCatching {
            val dir = cacheDir(context)
            if (!dir.exists()) dir.mkdirs()

            val lrcFile = File(dir, "$key.lrc")
            val txtFile = File(dir, "$key.txt")
            val missFile = File(dir, "$key.miss")

            when (result) {
                is LyricsFetchResult.Found -> {
                    missFile.delete()
                    val doc = result.document
                    val header = doc.sourceDurationSec?.let { "$DUR_META_PREFIX$it\n" }.orEmpty()
                    if (doc.syncedLines.isNotEmpty()) {
                        txtFile.delete()
                        val body = buildString {
                            append(header)
                            for (line in doc.syncedLines) {
                                val mins = line.timeMs / 60_000L
                                val secs = (line.timeMs % 60_000L) / 1_000L
                                val centis = (line.timeMs % 1_000L) / 10L
                                append(String.format(Locale.ROOT, "[%02d:%02d.%02d]%s\n", mins, secs, centis, line.text))
                            }
                        }
                        writeAtomic(lrcFile, body)
                    } else if (doc.plainLines.isNotEmpty()) {
                        lrcFile.delete()
                        writeAtomic(txtFile, header + doc.plainLines.joinToString("\n") + "\n")
                    }
                }
                is LyricsFetchResult.Instrumental -> {
                    lrcFile.delete()
                    txtFile.delete()
                    writeAtomic(missFile, "INSTRUMENTAL|${System.currentTimeMillis()}\n")
                }
                is LyricsFetchResult.NotFound -> {
                    lrcFile.delete()
                    txtFile.delete()
                    writeAtomic(missFile, "NOT_FOUND|${System.currentTimeMillis()}\n")
                }
                is LyricsFetchResult.Error -> Unit
            }
        }
    }

    private fun extractDurationHeader(raw: String): Pair<Double?, String> {
        if (!raw.startsWith(DUR_META_PREFIX)) return null to raw
        val nl = raw.indexOf('\n')
        val firstLine = if (nl >= 0) raw.substring(0, nl).trim() else raw.trim()
        val dur = firstLine.removePrefix(DUR_META_PREFIX).trim().toDoubleOrNull()
        val body = if (nl >= 0) raw.substring(nl + 1) else ""
        return dur to body
    }

    private fun fetchFromLrclib(
        artist: String,
        title: String,
        album: String?,
        actualDurationMs: Long
    ): LyricsFetchResult {
        val cleanArtist = artist.trim()
        val cleanTitle = title.trim()

        // Step 1: Exact GET match
        val getUrl = buildString {
            append("https://lrclib.net/api/get?track_name=")
            append(urlEnc(cleanTitle))
            append("&artist_name=")
            append(urlEnc(cleanArtist))
            if (!album.isNullOrBlank()) {
                append("&album_name=")
                append(urlEnc(album.trim()))
            }
            if (actualDurationMs > 0L) {
                append("&duration=")
                append((actualDurationMs / 1000.0).roundToInt())
            }
        }

        val (getCode, getBody) = httpGet(getUrl)
        if (getCode == 200 && !getBody.isNullOrBlank()) {
            parseSingleLrclibObject(getBody)?.let { return it }
        } else if (getCode < 0) {
            return LyricsFetchResult.Error("Network unavailable")
        }

        // Step 2: Search fallback on 404 or empty exact response
        val searchTitle = cleanForSearchQuery(cleanTitle).ifBlank { cleanTitle }
        val searchArtist = cleanForSearchQuery(cleanArtist).ifBlank { cleanArtist }
        val searchUrl = "https://lrclib.net/api/search?track_name=${urlEnc(searchTitle)}&artist_name=${urlEnc(searchArtist)}"

        val (searchCode, searchBody) = httpGet(searchUrl)
        if (searchCode < 0) {
            return LyricsFetchResult.Error("Network unavailable")
        }
        if (searchCode == 200 && !searchBody.isNullOrBlank()) {
            return selectBestSearchCandidate(
                jsonArrayStr = searchBody,
                targetArtist = cleanArtist,
                targetTitle = cleanTitle,
                actualDurationMs = actualDurationMs
            )
        }
        return LyricsFetchResult.NotFound(fromCache = false)
    }

    private fun httpGet(urlStr: String): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
            code to body
        } catch (e: Exception) {
            GTRadioLogger.logVerbose("LYRICS") { "LRCLIB HTTP error for $urlStr: ${e.message}" }
            -1 to null
        } finally {
            conn?.disconnect()
        }
    }

    private fun parseSingleLrclibObject(jsonStr: String): LyricsFetchResult? {
        return runCatching {
            val obj = JSONObject(jsonStr)
            jsonObjectToResult(obj)
        }.getOrNull()
    }

    private fun jsonObjectToResult(obj: JSONObject): LyricsFetchResult {
        val instrumental = obj.optBoolean("instrumental", false)
        val durationSec = if (obj.has("duration") && !obj.isNull("duration")) {
            obj.optDouble("duration", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
        } else null
        if (instrumental) {
            return LyricsFetchResult.Instrumental(fromCache = false)
        }
        val synced = obj.optString("syncedLyrics", "").takeIf { it.isNotBlank() && it != "null" }
        val plain = obj.optString("plainLyrics", "").takeIf { it.isNotBlank() && it != "null" }
        val doc = LrcParser.parseLrc(
            syncedLrc = synced,
            plainLyrics = plain,
            instrumental = false,
            sourceDurationSec = durationSec
        )
        return if (doc.syncedLines.isNotEmpty() || doc.plainLines.isNotEmpty()) {
            LyricsFetchResult.Found(doc, fromCache = false)
        } else {
            LyricsFetchResult.NotFound(fromCache = false)
        }
    }

    private fun selectBestSearchCandidate(
        jsonArrayStr: String,
        targetArtist: String,
        targetTitle: String,
        actualDurationMs: Long
    ): LyricsFetchResult {
        val arr = runCatching { JSONArray(jsonArrayStr) }.getOrNull()
            ?: return LyricsFetchResult.NotFound(fromCache = false)
        if (arr.length() == 0) return LyricsFetchResult.NotFound(fromCache = false)

        val normTargetArtist = normalizeQueryText(targetArtist)
        val normTargetTitle = normalizeQueryText(targetTitle)
        val targetDurSec = if (actualDurationMs > 0L) actualDurationMs / 1000.0 else null

        var bestResult: LyricsFetchResult? = null
        var bestScore = Double.NEGATIVE_INFINITY

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val candArtist = normalizeQueryText(obj.optString("artistName", ""))
            val candTitle = normalizeQueryText(obj.optString("trackName", ""))
            if (!isStrongCandidateMatch(normTargetArtist, candArtist, normTargetTitle, candTitle)) {
                continue
            }

            val parsed = jsonObjectToResult(obj)
            if (parsed is LyricsFetchResult.NotFound) continue

            var score = 0.0
            if (candArtist == normTargetArtist) score += 25.0
            if (candTitle == normTargetTitle) score += 25.0
            if (parsed is LyricsFetchResult.Found && parsed.document.syncedLines.isNotEmpty()) {
                score += 100.0
            } else if (parsed is LyricsFetchResult.Found) {
                score += 40.0
            } else if (parsed is LyricsFetchResult.Instrumental) {
                score += 10.0
            }

            val candDur = if (obj.has("duration") && !obj.isNull("duration")) {
                obj.optDouble("duration", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
            } else null
            if (targetDurSec != null && candDur != null) {
                val diff = abs(targetDurSec - candDur)
                score -= diff.coerceAtMost(60.0)
            }

            if (score > bestScore) {
                bestScore = score
                bestResult = parsed
            }
        }
        return bestResult ?: LyricsFetchResult.NotFound(fromCache = false)
    }

    internal fun isStrongCandidateMatch(
        normTargetArtist: String,
        normCandArtist: String,
        normTargetTitle: String,
        normCandTitle: String
    ): Boolean {
        if (normTargetArtist.isEmpty() || normTargetTitle.isEmpty()) return false
        if (normCandArtist.isEmpty() || normCandTitle.isEmpty()) return false

        val titleOk = normCandTitle == normTargetTitle ||
            normCandTitle.contains(normTargetTitle) ||
            normTargetTitle.contains(normCandTitle)
        if (!titleOk) return false

        val artistOk = normCandArtist == normTargetArtist ||
            normCandArtist.contains(normTargetArtist) ||
            normTargetArtist.contains(normCandArtist)
        return artistOk
    }

    private fun urlEnc(value: String): String = URLEncoder.encode(value, "UTF-8")

    // ── Per-Track Offset Persistence (`lyrics_offsets.tsv`) ─────────────

    fun parseOffsetsTsv(raw: String): MutableMap<String, Long> {
        val out = LinkedHashMap<String, Long>()
        for (line in raw.split('\n')) {
            val trimmed = line.trimEnd('\r').trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val tab = trimmed.indexOf('\t')
            if (tab <= 0) continue
            val key = trimmed.substring(0, tab).trim()
            val offset = trimmed.substring(tab + 1).trim().toLongOrNull() ?: continue
            if (key.isNotEmpty() && offset != 0L) {
                out[key] = offset
            }
        }
        return out
    }

    fun serializeOffsetsTsv(offsets: Map<String, Long>): String {
        val sb = StringBuilder(offsets.size * 28)
        for ((k, v) in offsets) {
            if (k.isNotBlank() && v != 0L) {
                sb.append(k).append('\t').append(v).append('\n')
            }
        }
        return sb.toString()
    }

    private fun ensureOffsetsLoaded(context: Context) {
        if (offsetsLoaded) return
        synchronized(offsetsLock) {
            if (offsetsLoaded) return
            val file = File(cacheDir(context), OFFSETS_FILE_NAME)
            if (file.isFile) {
                runCatching {
                    val parsed = parseOffsetsTsv(file.readText(StandardCharsets.UTF_8))
                    offsetsByKey.clear()
                    offsetsByKey.putAll(parsed)
                }
            }
            offsetsLoaded = true
        }
    }

    fun getOffsetMs(context: Context, artist: String, title: String): Long {
        ensureOffsetsLoaded(context)
        val key = trackCacheKey(artist, title)
        return synchronized(offsetsLock) { offsetsByKey[key] ?: 0L }
    }

    fun hasManualOffset(context: Context, artist: String, title: String): Boolean {
        ensureOffsetsLoaded(context)
        val key = trackCacheKey(artist, title)
        return synchronized(offsetsLock) { offsetsByKey.containsKey(key) }
    }

    fun saveOffsetMs(context: Context, artist: String, title: String, offsetMs: Long) {
        ensureOffsetsLoaded(context)
        val key = trackCacheKey(artist, title)
        val snapshot: String
        synchronized(offsetsLock) {
            if (offsetMs == 0L) {
                offsetsByKey.remove(key)
            } else {
                offsetsByKey[key] = offsetMs
            }
            snapshot = serializeOffsetsTsv(offsetsByKey)
        }
        runCatching {
            val dir = cacheDir(context)
            if (!dir.exists()) dir.mkdirs()
            writeAtomic(File(dir, OFFSETS_FILE_NAME), snapshot)
        }
    }

    internal fun saveOffsetsFileDirectly(file: File, offsets: Map<String, Long>) {
        file.parentFile?.let { if (!it.exists()) it.mkdirs() }
        writeAtomic(file, serializeOffsetsTsv(offsets))
    }

    internal fun loadOffsetsFileDirectly(file: File): MutableMap<String, Long> {
        if (!file.isFile) return LinkedHashMap()
        return parseOffsetsTsv(file.readText(StandardCharsets.UTF_8))
    }

    // ── Cache Statistics & Clear ────────────────────────────────────────

    /**
     * Returns `(fileCount, totalBytes)` for `context.filesDir/lyrics_cache/`.
     */
    fun getCacheStats(context: Context): Pair<Int, Long> {
        val dir = cacheDir(context)
        if (!dir.exists() || !dir.isDirectory) return 0 to 0L
        var count = 0
        var bytes = 0L
        dir.listFiles()?.forEach { f ->
            if (f.isFile && !f.name.endsWith(".tmp")) {
                count++
                bytes += f.length()
            }
        }
        return count to bytes
    }

    /**
     * Clears cached lyrics and negative-miss files inside `context.filesDir/lyrics_cache/`,
     * preserving per-track offsets unless [clearOffsets] is `true`.
     * Returns `(deletedFileCount, freedBytes)`.
     */
    fun clearCache(context: Context, clearOffsets: Boolean = false): Pair<Int, Long> {
        synchronized(memoryLru) { memoryLru.clear() }
        if (clearOffsets) {
            synchronized(offsetsLock) {
                offsetsByKey.clear()
                offsetsLoaded = true
            }
        }
        val dir = cacheDir(context)
        if (!dir.exists() || !dir.isDirectory) return 0 to 0L
        var count = 0
        var freed = 0L
        dir.listFiles()?.forEach { f ->
            if (!f.isFile) return@forEach
            if (!clearOffsets && f.name == OFFSETS_FILE_NAME) return@forEach
            val len = f.length()
            if (f.delete()) {
                count++
                freed += len
            }
        }
        return count to freed
    }

    private fun writeAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, StandardCharsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, StandardCharsets.UTF_8)
            tmp.delete()
        }
    }
}
