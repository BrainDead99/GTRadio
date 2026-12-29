package com.sc.gtradio.media.artwork
import com.sc.gtradio.media.gen1.Gen1MetadataRepository
import com.sc.gtradio.media.gen2.Gen2MetadataRepository
import com.sc.gtradio.media.rpf7.Rpf7MetadataRepository


import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.LruCache
import com.sc.gtradio.common.GTRadioLogger
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class CandidateResult(
    val source: String,
    val albumName: String,
    val year: Int,
    val score: Int,
    val artUrl: String
)

object AlbumArtDownloader {

    const val CACHE_MAX_DIMENSION_PX = 600
    const val CACHE_JPEG_QUALITY = 90

    @Volatile
    var appContext: Context? = null

    private val albumNameCache = ConcurrentHashMap<String, String>()
    private val albumNameMissingOnDisk = ConcurrentHashMap.newKeySet<String>()
    private val negativeArtCache = ConcurrentHashMap.newKeySet<String>()
    private val memoryArtCache = object : LruCache<String, Bitmap>(64) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    private val bgExecutor = Executors.newSingleThreadExecutor()

    private val bulkScanCancelled = AtomicBoolean(false)
    private val bulkScanRunning = AtomicBoolean(false)

    fun isBulkScanRunning(): Boolean = bulkScanRunning.get()

    fun cancelBulkScan() {
        bulkScanCancelled.set(true)
    }

    fun setBulkScanRunning(running: Boolean) {
        bulkScanRunning.set(running)
        if (running) {
            bulkScanCancelled.set(false)
        }
    }

    fun isBulkScanCancelled(): Boolean = bulkScanCancelled.get()

    private val yearRegex = Regex("^(\\d{4})")
    private val hardPenaltyRegex = Regex(
        "\\b(greatest hits|best of|essential|anthology|collection|gold|ultimate|box set|various artists|soundtrack|ost|karaoke|tribute|ambient translations|lullaby|relaxing|healing|piano version|instrumental|hits of the|now that's what i call|classic rock|grand theft auto|included in the game|number 1|number one|singles|live at|live in|reunion|from the beginning)\\b|gold:",
        RegexOption.IGNORE_CASE
    )
    private val tieBreakerPenaltyRegex = Regex(
        "\\b(remaster|deluxe|expanded|anniversary|reissue|bonus track|edition)\\b",
        RegexOption.IGNORE_CASE
    )
    private val PAREN_EDITION_REGEX = Regex("\\s*\\([^)]*(?:Remaster|Deluxe|Expanded|Edition|Anniversary|Reissue|Bonus Track)[^)]*\\)", RegexOption.IGNORE_CASE)
    private val BRACKET_EDITION_REGEX = Regex("\\s*\\[[^]]*(?:Remaster|Deluxe|Expanded|Edition|Anniversary|Reissue|Bonus Track)[^]]*\\]", RegexOption.IGNORE_CASE)
    private val DASH_DELUXE_REGEX = Regex("\\s*-\\s*(?:Deluxe Edition|Deluxe Version|Remastered|Remaster)\\s*$", RegexOption.IGNORE_CASE)
    private val DASH_SINGLE_EP_REGEX = Regex("\\s*-\\s*(?:Single|EP)\\s*$", RegexOption.IGNORE_CASE)
    private val PARENS_ANY_REGEX = Regex("\\(.*?\\)")
    private val SPAM_ARTIST_WORDS = setOf(
        "relaxing", "healing", "lullaby", "karaoke", "tribute", "soundtrack", "ambient"
    )

    private val STOP_WORDS = setOf(
        "the", "a", "an", "of", "in", "to", "and", "or", "for", "on", "with",
        "by", "at", "from", "is", "it", "that", "this", "my", "your", "me", "you"
    )

    private val SKIP_PHRASES = listOf(
        "continuous mix",
        "dj mix",
        "megamix",
        "talk show",
        "news",
        "(part ",
        "episode ",
        "— part ",
        "— track "
    )

    private val SKIP_EXACT_ARTISTS = setOf(
        "ambient & venue",
        "club mix"
    )

    private val UNTITLED_NUMBERED_TRACK_REGEX = Regex("^(?:track|part)\\s+\\d+$")

    @Volatile
    private var lastItunesTime = 0L

    @Volatile
    private var lastDeezerTime = 0L

    @Volatile
    private var lastMusicBrainzTime = 0L

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    fun cacheKey(artist: String, songTitle: String): String {
        val sb = StringBuilder(artist.length + songTitle.length + 1)
        appendCacheKeyPart(sb, artist)
        sb.append('_')
        appendCacheKeyPart(sb, songTitle)
        return sb.toString()
    }

    private fun appendCacheKeyPart(sb: StringBuilder, text: String) {
        for (i in 0 until text.length) {
            val c = text[i]
            val lower = if (c in 'A'..'Z') (chToLowerAscii(c)) else if (c.code >= 128) c.lowercaseChar() else c
            if (lower == '_' || Character.isLetterOrDigit(lower)) {
                sb.append(lower)
            }
        }
    }

    private fun chToLowerAscii(c: Char): Char = (c.code + 32).toChar()

    private fun negativeCacheKey(artist: String, songTitle: String, preferredYear: Int, maxYear: Int): String {
        return "${normalizeText(artist)}|${normalizeText(songTitle)}|$preferredYear|$maxYear"
    }

    fun shouldSkip(artist: String, songTitle: String): Boolean {
        if (artist.isBlank() || songTitle.isBlank()) return true
        val lowerTitle = songTitle.trim().lowercase(Locale.ROOT)
        val lowerArtist = artist.trim().lowercase(Locale.ROOT)
        if (lowerArtist in SKIP_EXACT_ARTISTS) return true
        if (UNTITLED_NUMBERED_TRACK_REGEX.matches(lowerTitle)) return true
        for (phrase in SKIP_PHRASES) {
            if (lowerTitle.contains(phrase) || lowerArtist.contains(phrase)) return true
        }
        return false
    }

    internal fun stripDiacriticsAndLower(str: String): String {
        val len = str.length
        if (len == 0) return ""
        var allAscii = true
        for (i in 0 until len) {
            if (str[i].code >= 128) {
                allAscii = false
                break
            }
        }
        if (allAscii) {
            val sb = StringBuilder(len)
            for (i in 0 until len) {
                val c = str[i]
                sb.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c)
            }
            return sb.toString()
        }
        val nfd = Normalizer.normalize(str, Normalizer.Form.NFD)
        val sb = StringBuilder(nfd.length)
        for (i in 0 until nfd.length) {
            val c = nfd[i]
            val t = Character.getType(c)
            if (t != Character.NON_SPACING_MARK.toInt() &&
                t != Character.COMBINING_SPACING_MARK.toInt() &&
                t != Character.ENCLOSING_MARK.toInt()
            ) {
                sb.append(if (c in 'A'..'Z') (c.code + 32).toChar() else c.lowercaseChar())
            }
        }
        return sb.toString()
    }

    private fun containsRemixKeyword(s: String, start: Int, end: Int): Boolean {
        val len = end - start
        if (len < 3) return false
        for (i in start until end) {
            when (s[i]) {
                'r' -> {
                    if (i + 5 <= end && s.regionMatches(i, "remix", 0, 5)) return true
                    if (i + 10 <= end && s.regionMatches(i, "radio edit", 0, 10)) return true
                }
                'c' -> if (i + 5 <= end && s.regionMatches(i, "clean", 0, 5)) return true
                'e' -> if (i + 8 <= end && s.regionMatches(i, "explicit", 0, 8)) return true
                'v' -> if (i + 7 <= end && s.regionMatches(i, "version", 0, 7)) return true
                'm' -> if (i + 3 <= end && s.regionMatches(i, "mix", 0, 3)) return true
            }
        }
        return false
    }

    private fun stripRemixGroups(s: String): String {
        if (s.indexOf('(') < 0 && s.indexOf('[') < 0) return s
        val len = s.length
        val sb = StringBuilder(len)
        var i = 0
        while (i < len) {
            val c = s[i]
            if (c == '(' || c == '[') {
                val closeChar = if (c == '(') ')' else ']'
                val closeIdx = s.indexOf(closeChar, i + 1)
                if (closeIdx > i && containsRemixKeyword(s, i + 1, closeIdx)) {
                    sb.append(' ')
                    i = closeIdx + 1
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString()
    }

    private fun isWordChar(c: Char): Boolean = c == '_' || Character.isLetterOrDigit(c)

    private fun tokenEquals(s: String, start: Int, end: Int, literal: String): Boolean {
        if (end - start != literal.length) return false
        for (k in 0 until literal.length) {
            if (s[start + k] != literal[k]) return false
        }
        return true
    }

    /**
     * Zero-Regex single-pass normalizer producing output equivalent to the legacy multi-Regex
     * pipeline with zero Pattern/Matcher allocations.
     */
    fun normalizeText(input: String): String {
        if (input.isEmpty()) return ""
        val lowered = stripDiacriticsAndLower(input)
        val s = stripRemixGroups(lowered)
        val len = s.length
        val sb = StringBuilder(len)

        var i = 0
        while (i < len) {
            val c = s[i]
            if (!Character.isLetterOrDigit(c)) {
                i++
                continue
            }
            val start = i
            while (i < len && Character.isLetterOrDigit(s[i])) {
                i++
            }
            val end = i
            val prevIsWord = start > 0 && isWordChar(s[start - 1])
            val nextIsWord = end < len && isWordChar(s[end])

            if (!prevIsWord && !nextIsWord) {
                if (tokenEquals(s, start, end, "featuring") ||
                    tokenEquals(s, start, end, "feat") ||
                    tokenEquals(s, start, end, "ft")
                ) {
                    break
                }
                if (tokenEquals(s, start, end, "clean") ||
                    tokenEquals(s, start, end, "explicit") ||
                    tokenEquals(s, start, end, "and")
                ) {
                    continue
                }
                if (tokenEquals(s, start, end, "radio") &&
                    end + 5 <= len &&
                    s[end] == ' ' &&
                    tokenEquals(s, end + 1, end + 5, "edit") &&
                    (end + 5 == len || !isWordChar(s[end + 5]))
                ) {
                    i = end + 5
                    continue
                }
            }

            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(s, start, end)
        }

        if (sb.length > 4 && sb[0] == 't' && sb[1] == 'h' && sb[2] == 'e' && sb[3] == ' ') {
            return sb.substring(4)
        }
        return sb.toString()
    }

    fun extractPrimaryArtist(artist: String): String {
        if (artist.isEmpty()) return ""
        val a = stripDiacriticsAndLower(artist)
        val len = a.length
        val sb = StringBuilder(len)

        var i = 0
        while (i < len) {
            val c = a[i]
            if (c == '&' || c == '/' || c == ',' || c == '+' || c == ';') {
                break
            }
            if (!Character.isLetterOrDigit(c)) {
                i++
                continue
            }
            val start = i
            while (i < len && Character.isLetterOrDigit(a[i])) {
                i++
            }
            val end = i
            val prevIsWord = start > 0 && isWordChar(a[start - 1])
            val nextIsWord = end < len && isWordChar(a[end])

            if (!prevIsWord && !nextIsWord) {
                if (tokenEquals(a, start, end, "featuring") ||
                    tokenEquals(a, start, end, "feat") ||
                    tokenEquals(a, start, end, "ft") ||
                    tokenEquals(a, start, end, "with") ||
                    tokenEquals(a, start, end, "meets") ||
                    tokenEquals(a, start, end, "vs") ||
                    tokenEquals(a, start, end, "and")
                ) {
                    break
                }
            }

            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(a, start, end)
        }

        if (sb.length > 4 && sb[0] == 't' && sb[1] == 'h' && sb[2] == 'e' && sb[3] == ' ') {
            return sb.substring(4)
        }
        return sb.toString()
    }

    internal fun stripSpaces(s: String): String {
        if (s.indexOf(' ') < 0) return s
        val sb = StringBuilder(s.length)
        for (i in 0 until s.length) {
            val c = s[i]
            if (c != ' ') sb.append(c)
        }
        return sb.toString()
    }

    fun isArtistMatch(targetArtist: String, candidateArtist: String): Pair<Boolean, Int> {
        val normTarget = normalizeText(targetArtist)
        val normCand = normalizeText(candidateArtist)
        val alphaTarget = stripSpaces(normTarget)
        val alphaCand = stripSpaces(normCand)
        if (alphaTarget.isNotEmpty() && alphaTarget == alphaCand) {
            return Pair(true, 50)
        }

        val primTarget = extractPrimaryArtist(targetArtist)
        val primCand = extractPrimaryArtist(candidateArtist)
        return isArtistMatchPreNormalized(
            normTarget = normTarget,
            alphaTarget = alphaTarget,
            primTarget = primTarget,
            alphaPrimTarget = stripSpaces(primTarget),
            normCand = normCand,
            alphaCand = alphaCand,
            primCand = primCand,
            alphaPrimCand = stripSpaces(primCand)
        )
    }

    internal fun isArtistMatchPreNormalized(
        normTarget: String,
        alphaTarget: String,
        primTarget: String,
        alphaPrimTarget: String,
        normCand: String,
        alphaCand: String,
        primCand: String,
        alphaPrimCand: String
    ): Pair<Boolean, Int> {
        if (alphaTarget.isNotEmpty() && alphaTarget == alphaCand) {
            return Pair(true, 50)
        }

        if (alphaPrimTarget.isNotEmpty() && alphaPrimTarget == alphaPrimCand) {
            return Pair(true, 50)
        }

        if (normTarget == normCand || (primTarget.isNotEmpty() && primTarget == primCand)) {
            return Pair(true, 50)
        }

        // Hard reject Various Artists unless specifically intended
        if (normCand.contains("various artists") || primCand == "various artists" || alphaCand.contains("variousartists")) {
            return Pair(false, -90)
        }

        // Reject candidates whose artistName contains generic spam words unless present in query artist
        for (spam in SPAM_ARTIST_WORDS) {
            if (normCand.contains(spam) && !normTarget.contains(spam)) {
                return Pair(false, -90)
            }
        }

        // Token overlap >= 60% of primary artist tokens matched as whole words
        val targetTokens = primTarget.split(' ').filter { it.length >= 2 }
        val candTokens = normCand.split(' ').filter { it.length >= 2 }
        if (targetTokens.isNotEmpty() && candTokens.isNotEmpty()) {
            val candSet = if (candTokens.size <= 4) null else candTokens.toHashSet()
            var overlap = 0
            for (tok in targetTokens) {
                if (if (candSet != null) candSet.contains(tok) else candTokens.contains(tok)) {
                    overlap++
                }
            }
            val ratio = overlap.toDouble() / targetTokens.size
            val candRatio = overlap.toDouble() / candTokens.size

            if (ratio >= 0.6) {
                if (targetTokens.size == 1 && candTokens.size > 1) {
                    return Pair(false, 0)
                }
                if (candTokens.size == 1 && targetTokens.size > 1) {
                    return Pair(false, 0)
                }
                val score = if (ratio >= 0.8 && candRatio >= 0.8) 45 else 35
                return Pair(true, score)
            }
        }

        return Pair(false, 0)
    }

    fun isTrackMatch(targetTitle: String, candidateTitle: String): Pair<Boolean, Int> {
        val normTarget = normalizeText(targetTitle)
        val normCand = normalizeText(candidateTitle)
        return isTrackMatchPreNormalized(
            normTarget = normTarget,
            alphaTarget = stripSpaces(normTarget),
            normCand = normCand,
            alphaCand = stripSpaces(normCand)
        )
    }

    internal fun isTrackMatchPreNormalized(
        normTarget: String,
        alphaTarget: String,
        normCand: String,
        alphaCand: String
    ): Pair<Boolean, Int> {
        if (alphaTarget.isNotEmpty() && alphaTarget == alphaCand) {
            return Pair(true, 30)
        }

        if (normTarget == normCand) {
            return Pair(true, 30)
        }

        if (normTarget.length >= 3 && (normCand.contains(normTarget) || normTarget.contains(normCand) || alphaCand.contains(alphaTarget))) {
            return Pair(true, 25)
        }

        val targetWords = normTarget.split(' ').filter { it.length >= 2 && !STOP_WORDS.contains(it) }
        val candWords = normCand.split(' ').filter { it.length >= 2 && !STOP_WORDS.contains(it) }

        if (targetWords.isEmpty()) {
            val match = normTarget.isNotEmpty() && (normCand == normTarget || normCand.contains(normTarget))
            return Pair(match, if (match) 20 else 0)
        }

        if (candWords.isNotEmpty()) {
            var overlap = 0
            for (w in targetWords) {
                if (candWords.contains(w)) overlap++
            }
            val ratio = overlap.toDouble() / targetWords.size
            if (ratio >= 0.5) {
                val score = if (ratio >= 0.8) 25 else 15
                return Pair(true, score)
            }
        }

        return Pair(false, 0)
    }

    fun cleanCollectionName(rawCol: String): String {
        return DASH_SINGLE_EP_REGEX.replace(
            DASH_DELUXE_REGEX.replace(
                BRACKET_EDITION_REGEX.replace(
                    PAREN_EDITION_REGEX.replace(rawCol, ""),
                    ""
                ),
                ""
            ),
            ""
        ).trim()
    }

    private fun cleanTrackTitleForQuery(songTitle: String): String {
        val noParens = PARENS_ANY_REGEX.replace(songTitle, "").trim()
        return noParens.ifBlank { songTitle.trim() }
    }

    fun calculateAlbumCandidateScore(
        artistScore: Int,
        albumMatches: Boolean,
        albumMatchScore: Int,
        year: Int,
        hint: AlbumHint,
        collectionName: String
    ): Int {
        var score = artistScore
        if (albumMatches) {
            score += 60 + albumMatchScore
        }

        // Nearest-Year Tie-Breaking
        if (hint.year in 1900..2100) {
            if (year in 1900..2100) {
                val diff = Math.abs(year - hint.year)
                val yearBonus = (30 - (diff / 2)).coerceIn(0, 30)
                score += yearBonus
            } else {
                score += 15
            }
        }

        val isOstCompExempt = (hint.status == "CANONICAL_OST_COMP" && albumMatches)
        if (hardPenaltyRegex.containsMatchIn(collectionName)) {
            if (!isOstCompExempt) {
                score -= 80
            }
        } else if (tieBreakerPenaltyRegex.containsMatchIn(collectionName)) {
            score -= 15
        }

        return score
    }

    fun calculateCandidateScore(
        artistScore: Int,
        trackScore: Int,
        year: Int,
        preferredYear: Int,
        maxYear: Int,
        collectionName: String,
        hint: AlbumHint? = null
    ): Int {
        var score = artistScore + trackScore

        if (hint != null && hint.year in 1900..2100) {
            if (year in 1900..2100) {
                val diff = Math.abs(year - hint.year)
                val yearBonus = (30 - (diff / 2)).coerceIn(0, 30)
                score += yearBonus
            } else {
                score += 15
            }
        } else {
            if (year in 1900..preferredYear) {
                score += 35
            } else if (year in 1900..maxYear) {
                score += 20
            } else if (year > maxYear && year < 9000) {
                score -= 15
            }
        }

        val cleanExp = hint?.let { cleanCollectionName(it.officialAlbum) } ?: ""
        val cleanCand = cleanCollectionName(collectionName)
        val matchesExpectedAlbum = cleanExp.isNotBlank() && isTrackMatch(cleanExp, cleanCand).first
        val isOstCompExempt = hint?.status == "CANONICAL_OST_COMP" && matchesExpectedAlbum

        if (hardPenaltyRegex.containsMatchIn(collectionName)) {
            if (!isOstCompExempt) {
                score -= 80
            }
        } else if (tieBreakerPenaltyRegex.containsMatchIn(collectionName)) {
            score -= 15
        } else {
            val isSingleOrEp = collectionName.endsWith(" - Single", ignoreCase = true) ||
                    collectionName.endsWith(" - EP", ignoreCase = true) ||
                    collectionName.contains("(Single)", ignoreCase = true) ||
                    collectionName.contains("(EP)", ignoreCase = true)
            if (!isSingleOrEp) {
                score += 10
            }
        }

        return score
    }

    fun upgradeItunesArtworkUrl(rawUrl: String): String {
        if (rawUrl.isBlank()) return ""
        return rawUrl
            .replace("100x100bb.jpg", "600x600bb.jpg")
            .replace("100x100bb", "600x600bb")
            .replace("300x300bb.jpg", "600x600bb.jpg")
            .replace("300x300bb", "600x600bb")
    }

    fun selectBestDeezerCoverUrl(
        coverBig: String?,
        coverXl: String?,
        coverMedium: String?
    ): String {
        if (!coverXl.isNullOrBlank()) return coverXl
        if (!coverBig.isNullOrBlank()) return coverBig
        return coverMedium.orEmpty()
    }

    fun buildCoverArtArchiveUrl(releaseMbid: String): String {
        return "https://coverartarchive.org/release/$releaseMbid/front-500"
    }

    fun computeScaledDimensions(
        width: Int,
        height: Int,
        maxDim: Int = CACHE_MAX_DIMENSION_PX
    ): Pair<Int, Int> {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val limit = maxDim.coerceAtLeast(1)
        if (safeW <= limit && safeH <= limit) {
            return Pair(safeW, safeH)
        }
        val scale = limit.toFloat() / maxOf(safeW, safeH).toFloat()
        val targetW = (safeW * scale).toInt().coerceAtLeast(1)
        val targetH = (safeH * scale).toInt().coerceAtLeast(1)
        return Pair(targetW, targetH)
    }

    fun saveCompressedCover(dir: File, key: String, imageBytes: ByteArray, albumName: String): Boolean {
        if (imageBytes.isEmpty()) return false
        val bmp = BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) ?: return false
        return try {
            val width = bmp.width
            val height = bmp.height
            val (targetW, targetH) = computeScaledDimensions(width, height, CACHE_MAX_DIMENSION_PX)
            val finalBmp: Bitmap = if (targetW != width || targetH != height) {
                Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
            } else {
                bmp
            }

            val jpgFile = File(dir, "$key.jpg")
            val txtFile = File(dir, "$key.txt")
            FileOutputStream(jpgFile).use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, CACHE_JPEG_QUALITY, out)
            }
            if (albumName.isNotBlank()) {
                val cleanAlbum = cleanCollectionName(albumName)
                txtFile.writeText(cleanAlbum)
                albumNameCache[key] = cleanAlbum
                albumNameMissingOnDisk.remove(key)
            }
            synchronized(memoryArtCache) {
                memoryArtCache.put(key, finalBmp)
            }
            if (finalBmp !== bmp) {
                bmp.recycle()
            }
            true
        } catch (e: Exception) {
            GTRadioLogger.log("AlbumArtDownloader: Error compressing cover for $key", e)
            try { bmp.recycle() } catch (_: Exception) {}
            false
        }
    }

    private fun altCacheKey(artist: String, songTitle: String): String {
        val trimmedA = artist.trim()
        val trimmedT = songTitle.trim()
        val sb = StringBuilder(minOf(80, trimmedA.length + trimmedT.length + 1))
        fun appendPart(part: String) {
            for (i in 0 until part.length) {
                if (sb.length >= 80) return
                val c = part[i]
                val lower = if (c in 'A'..'Z') (c.code + 32).toChar() else if (c.code >= 128) c.lowercaseChar() else c
                sb.append(if (lower == '_' || Character.isLetterOrDigit(lower)) lower else '_')
            }
        }
        appendPart(trimmedA)
        if (sb.length < 80) sb.append('_')
        appendPart(trimmedT)
        return sb.toString()
    }

    fun getMemoryCachedAlbumName(artist: String, songTitle: String): String? {
        if (artist.isBlank() || songTitle.isBlank()) return null
        return albumNameCache[cacheKey(artist, songTitle)]
    }

    fun getMemoryCachedAlbumArt(artist: String, songTitle: String): Bitmap? {
        val key = cacheKey(artist, songTitle)
        synchronized(memoryArtCache) {
            return memoryArtCache.get(key)
        }
    }

    fun getCachedAlbumArt(context: Context, artist: String, songTitle: String): Bitmap? {
        val key = cacheKey(artist, songTitle)
        synchronized(memoryArtCache) {
            memoryArtCache.get(key)?.let { return it }
        }
        val dir = File(context.filesDir, "era_album_art")
        var f = File(dir, "$key.jpg")
        if (!f.exists() || f.length() == 0L) {
            val altKey = altCacheKey(artist, songTitle)
            val altF = File(dir, "$altKey.jpg")
            if (altF.exists() && altF.length() > 0L) {
                f = altF
            }
        }
        if (f.exists() && f.length() > 0) {
            val bmp = BitmapFactory.decodeFile(f.absolutePath)
            if (bmp != null) {
                synchronized(memoryArtCache) {
                    memoryArtCache.put(key, bmp)
                }
                return bmp
            }
        }
        return null
    }

    fun getCachedAlbumName(context: Context, artist: String, songTitle: String): String? {
        val key = cacheKey(artist, songTitle)
        albumNameCache[key]?.let { return it }
        if (!albumNameMissingOnDisk.contains(key)) {
            val dir = File(context.filesDir, "era_album_art")
            var f = File(dir, "$key.txt")
            if (!f.exists() || f.length() == 0L) {
                val altKey = altCacheKey(artist, songTitle)
                val altF = File(dir, "$altKey.txt")
                if (altF.exists() && altF.length() > 0L) {
                    f = altF
                }
            }
            if (f.exists()) {
                val txt = f.readText().trim()
                if (txt.isNotBlank()) {
                    albumNameCache[key] = txt
                    return txt
                }
            }
            if (albumNameMissingOnDisk.size >= 4096) {
                albumNameMissingOnDisk.clear()
            }
            albumNameMissingOnDisk.add(key)
        }
        // Clean offline fallback if no $key.txt exists yet
        val hint = AlbumHintRepository.findHint(context, artist, songTitle)
        if (hint != null && hint.officialAlbum.isNotBlank()) {
            albumNameCache[key] = hint.officialAlbum
            return hint.officialAlbum
        }
        return null
    }

    fun getCachedAlbumTitle(context: Context, artist: String, songTitle: String): String? {
        return getCachedAlbumName(context, artist, songTitle)
    }

    private fun queryItunesAlbum(
        hint: AlbumHint,
        originalArtist: String
    ): CandidateResult? {
        val now = SystemClock.elapsedRealtime()
        val diff = now - lastItunesTime
        if (diff < 350) {
            SystemClock.sleep(350 - diff)
        }
        lastItunesTime = SystemClock.elapsedRealtime()

        val q = URLEncoder.encode("${hint.effectiveArtist} ${hint.effectiveAlbum}", "UTF-8")
        val urlStr = "https://itunes.apple.com/search?term=$q&media=music&entity=album&limit=10"

        var responseCode: Int
        var body: String?

        fun doRequest(): Pair<Int, String?> {
            return try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("User-Agent", "GTRadio/1.1 (Android)")
                    connectTimeout = 6000
                    readTimeout = 6000
                }
                val code = conn.responseCode
                val content = if (code == 200) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else null
                conn.disconnect()
                Pair(code, content)
            } catch (_: Exception) {
                Pair(-1, null)
            }
        }

        val first = doRequest()
        responseCode = first.first
        body = first.second

        if (responseCode == 403 || responseCode == 429) {
            GTRadioLogger.logVerbose("ART") { "iTunes rate limited ($responseCode), backing off 1500ms..." }
            SystemClock.sleep(1500)
            val second = doRequest()
            responseCode = second.first
            body = second.second
        }

        if (responseCode != 200 || body.isNullOrBlank()) {
            GTRadioLogger.logVerbose("ART") { "iTunes HTTP $responseCode for album '${hint.effectiveArtist} - ${hint.effectiveAlbum}'" }
            return null
        }

        val json = try { JSONObject(body) } catch (_: Exception) { return null }
        val results = json.optJSONArray("results") ?: return null
        if (results.length() == 0) return null

        var bestScore = -9999
        var bestResult: CandidateResult? = null

        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val candArtist = item.optString("artistName", "")
            val candAlbum = item.optString("collectionName", "")
            val relDate = item.optString("releaseDate", "")
            val year = yearRegex.find(relDate)?.groupValues?.get(1)?.toIntOrNull() ?: 9999

            val (m1, s1) = isArtistMatch(originalArtist, candArtist)
            val (m2, s2) = isArtistMatch(hint.effectiveArtist, candArtist)
            if (!m1 && !m2) continue
            val artistScore = maxOf(s1, s2)

            val cleanExp1 = cleanCollectionName(hint.officialAlbum)
            val cleanExp2 = cleanCollectionName(hint.effectiveAlbum)
            val cleanCand = cleanCollectionName(candAlbum)
            val (albMatch1, albScore1) = isTrackMatch(cleanExp1, cleanCand)
            val (albMatch2, albScore2) = isTrackMatch(cleanExp2, cleanCand)
            val albMatches = albMatch1 || albMatch2
            val albScore = maxOf(albScore1, albScore2)
            if (!albMatches) continue

            val score = calculateAlbumCandidateScore(
                artistScore = artistScore,
                albumMatches = albMatches,
                albumMatchScore = albScore,
                year = year,
                hint = hint,
                collectionName = candAlbum
            )

            if (score > bestScore) {
                val art100 = item.optString("artworkUrl100", "")
                if (art100.isNotBlank()) {
                    val artUrl = upgradeItunesArtworkUrl(art100)
                    bestScore = score
                    bestResult = CandidateResult(
                        source = "iTunes (Album)",
                        albumName = hint.officialAlbum,
                        year = year,
                        score = score,
                        artUrl = artUrl
                    )
                }
            }
        }

        return if (bestScore >= 40) bestResult else null
    }

    private fun queryDeezerAlbum(
        hint: AlbumHint,
        originalArtist: String
    ): CandidateResult? {
        val now = SystemClock.elapsedRealtime()
        val diff = now - lastDeezerTime
        if (diff < 350) {
            SystemClock.sleep(350 - diff)
        }
        lastDeezerTime = SystemClock.elapsedRealtime()

        val q = URLEncoder.encode("${hint.effectiveArtist} ${hint.effectiveAlbum}", "UTF-8")
        val urlStr = "https://api.deezer.com/search/album?q=$q&limit=10"

        val body = try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "GTRadio/1.1 (Android)")
                connectTimeout = 6000
                readTimeout = 6000
            }
            if (conn.responseCode != 200) {
                GTRadioLogger.logVerbose("ART") { "Deezer HTTP ${conn.responseCode} for album '${hint.effectiveArtist} - ${hint.effectiveAlbum}'" }
                conn.disconnect()
                return null
            }
            val res = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            res
        } catch (_: Exception) {
            return null
        }

        val json = try { JSONObject(body) } catch (_: Exception) { return null }
        val data = json.optJSONArray("data") ?: return null
        if (data.length() == 0) return null

        var bestScore = -9999
        var bestResult: CandidateResult? = null

        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val candAlbum = item.optString("title", "")
            val artistObj = item.optJSONObject("artist")
            val candArtist = artistObj?.optString("name", "") ?: ""

            val (m1, s1) = isArtistMatch(originalArtist, candArtist)
            val (m2, s2) = isArtistMatch(hint.effectiveArtist, candArtist)
            if (!m1 && !m2) continue
            val artistScore = maxOf(s1, s2)

            val cleanExp1 = cleanCollectionName(hint.officialAlbum)
            val cleanExp2 = cleanCollectionName(hint.effectiveAlbum)
            val cleanCand = cleanCollectionName(candAlbum)
            val (albMatch1, albScore1) = isTrackMatch(cleanExp1, cleanCand)
            val (albMatch2, albScore2) = isTrackMatch(cleanExp2, cleanCand)
            val albMatches = albMatch1 || albMatch2
            val albScore = maxOf(albScore1, albScore2)
            if (!albMatches) continue

            val year = 0
            val score = calculateAlbumCandidateScore(
                artistScore = artistScore,
                albumMatches = albMatches,
                albumMatchScore = albScore,
                year = year,
                hint = hint,
                collectionName = candAlbum
            )

            if (score > bestScore) {
                val artUrl = selectBestDeezerCoverUrl(
                    coverBig = item.optString("cover_big", ""),
                    coverXl = item.optString("cover_xl", ""),
                    coverMedium = item.optString("cover_medium", "")
                )
                if (artUrl.isNotBlank()) {
                    bestScore = score
                    bestResult = CandidateResult(
                        source = "Deezer (Album)",
                        albumName = hint.officialAlbum,
                        year = year,
                        score = score,
                        artUrl = artUrl
                    )
                }
            }
        }

        return if (bestScore >= 40) bestResult else null
    }

    private fun queryItunes(
        artist: String,
        cleanSong: String,
        preferredYear: Int,
        maxYear: Int,
        hint: AlbumHint? = null
    ): CandidateResult? {
        val now = SystemClock.elapsedRealtime()
        val diff = now - lastItunesTime
        if (diff < 350) {
            SystemClock.sleep(350 - diff)
        }
        lastItunesTime = SystemClock.elapsedRealtime()

        val q = URLEncoder.encode("$artist $cleanSong", "UTF-8")
        val urlStr = "https://itunes.apple.com/search?term=$q&media=music&entity=song&limit=15"

        var responseCode: Int
        var body: String?

        fun doRequest(): Pair<Int, String?> {
            return try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("User-Agent", "GTRadio/1.1 (Android)")
                    connectTimeout = 6000
                    readTimeout = 6000
                }
                val code = conn.responseCode
                val content = if (code == 200) {
                    conn.inputStream.bufferedReader().use { it.readText() }
                } else null
                conn.disconnect()
                Pair(code, content)
            } catch (_: Exception) {
                Pair(-1, null)
            }
        }

        val first = doRequest()
        responseCode = first.first
        body = first.second

        if (responseCode == 403 || responseCode == 429) {
            GTRadioLogger.logVerbose("ART") { "iTunes rate limited ($responseCode), backing off 1500ms..." }
            SystemClock.sleep(1500)
            val second = doRequest()
            responseCode = second.first
            body = second.second
        }

        if (responseCode != 200 || body.isNullOrBlank()) {
            GTRadioLogger.logVerbose("ART") { "iTunes HTTP $responseCode for '$artist - $cleanSong'" }
            return null
        }

        val json = try { JSONObject(body) } catch (_: Exception) { return null }
        val results = json.optJSONArray("results") ?: return null
        if (results.length() == 0) return null

        var bestScore = -9999
        var bestResult: CandidateResult? = null

        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val candArtist = item.optString("artistName", "")
            val candTrack = item.optString("trackName", "")
            val collectionName = item.optString("collectionName", "")
            val relDate = item.optString("releaseDate", "")
            val year = yearRegex.find(relDate)?.groupValues?.get(1)?.toIntOrNull() ?: 9999

            val (m1, s1) = isArtistMatch(artist, candArtist)
            val (m2, s2) = if (hint != null) isArtistMatch(hint.effectiveArtist, candArtist) else Pair(false, 0)
            if (!m1 && !m2) continue
            val artistScore = maxOf(s1, s2)

            val (trackMatches, trackScore) = isTrackMatch(cleanSong, candTrack)
            if (!trackMatches) continue

            val score = calculateCandidateScore(
                artistScore = artistScore,
                trackScore = trackScore,
                year = year,
                preferredYear = preferredYear,
                maxYear = maxYear,
                collectionName = collectionName,
                hint = hint
            )

            if (score > bestScore) {
                val art100 = item.optString("artworkUrl100", "")
                if (art100.isNotBlank()) {
                    val artUrl = upgradeItunesArtworkUrl(art100)
                    bestScore = score
                    bestResult = CandidateResult(
                        source = "iTunes",
                        albumName = hint?.officialAlbum?.ifBlank { null } ?: cleanCollectionName(collectionName),
                        year = year,
                        score = score,
                        artUrl = artUrl
                    )
                }
            }
        }

        return if (bestScore >= 40) bestResult else null
    }

    private fun queryDeezer(
        artist: String,
        cleanSong: String,
        preferredYear: Int,
        maxYear: Int,
        hint: AlbumHint? = null
    ): CandidateResult? {
        val now = SystemClock.elapsedRealtime()
        val diff = now - lastDeezerTime
        if (diff < 350) {
            SystemClock.sleep(350 - diff)
        }
        lastDeezerTime = SystemClock.elapsedRealtime()

        val q = URLEncoder.encode("$artist $cleanSong", "UTF-8")
        val urlStr = "https://api.deezer.com/search?q=$q&limit=10"

        val body = try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "GTRadio/1.1 (Android)")
                connectTimeout = 6000
                readTimeout = 6000
            }
            if (conn.responseCode != 200) {
                GTRadioLogger.logVerbose("ART") { "Deezer HTTP ${conn.responseCode} for '$artist - $cleanSong'" }
                conn.disconnect()
                return null
            }
            val res = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            res
        } catch (_: Exception) {
            return null
        }

        val json = try { JSONObject(body) } catch (_: Exception) { return null }
        val data = json.optJSONArray("data") ?: return null
        if (data.length() == 0) return null

        var bestScore = -9999
        var bestResult: CandidateResult? = null

        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val candTrack = item.optString("title", "")
            val artistObj = item.optJSONObject("artist")
            val candArtist = artistObj?.optString("name", "") ?: ""
            val albumObj = item.optJSONObject("album")
            val collectionName = albumObj?.optString("title", "") ?: ""

            val (m1, s1) = isArtistMatch(artist, candArtist)
            val (m2, s2) = if (hint != null) isArtistMatch(hint.effectiveArtist, candArtist) else Pair(false, 0)
            if (!m1 && !m2) continue
            val artistScore = maxOf(s1, s2)

            val (trackMatches, trackScore) = isTrackMatch(cleanSong, candTrack)
            if (!trackMatches) continue

            val year = 0
            val score = calculateCandidateScore(
                artistScore = artistScore,
                trackScore = trackScore,
                year = year,
                preferredYear = preferredYear,
                maxYear = maxYear,
                collectionName = collectionName,
                hint = hint
            )

            if (score > bestScore) {
                val artUrl = selectBestDeezerCoverUrl(
                    coverBig = albumObj?.optString("cover_big", ""),
                    coverXl = albumObj?.optString("cover_xl", ""),
                    coverMedium = albumObj?.optString("cover_medium", "")
                )
                if (artUrl.isNotBlank()) {
                    bestScore = score
                    bestResult = CandidateResult(
                        source = "Deezer",
                        albumName = hint?.officialAlbum?.ifBlank { null } ?: cleanCollectionName(collectionName),
                        year = year,
                        score = score,
                        artUrl = artUrl
                    )
                }
            }
        }

        return if (bestScore >= 40) bestResult else null
    }

    private fun queryMusicBrainz(
        artist: String,
        cleanSong: String,
        preferredYear: Int,
        maxYear: Int,
        hint: AlbumHint? = null
    ): CandidateResult? {
        val now = SystemClock.elapsedRealtime()
        val diff = now - lastMusicBrainzTime
        if (diff < 1000) {
            SystemClock.sleep(1000 - diff)
        }
        lastMusicBrainzTime = SystemClock.elapsedRealtime()

        val q = URLEncoder.encode("recording:\"$cleanSong\" AND artist:\"$artist\" AND date:[1950 TO $maxYear]", "UTF-8")
        val urlStr = "https://musicbrainz.org/ws/2/recording/?query=$q&fmt=json&limit=5"

        val body = try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "GTRadio/1.1 (Android)")
                connectTimeout = 6000
                readTimeout = 6000
            }
            if (conn.responseCode != 200) {
                conn.disconnect()
                return null
            }
            val res = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            res
        } catch (_: Exception) {
            return null
        }

        val json = try { JSONObject(body) } catch (_: Exception) { return null }
        val recordings = json.optJSONArray("recordings") ?: return null
        if (recordings.length() == 0) return null

        var bestScore = -9999
        var bestResult: CandidateResult? = null

        for (i in 0 until recordings.length()) {
            val rec = recordings.optJSONObject(i) ?: continue
            val recTitle = rec.optString("title", "")
            val artistCredit = rec.optJSONArray("artist-credit")
            val recArtist = if (artistCredit != null && artistCredit.length() > 0) {
                artistCredit.optJSONObject(0)?.optString("name", "") ?: ""
            } else ""

            val (m1, s1) = isArtistMatch(artist, recArtist.ifBlank { artist })
            val (m2, s2) = if (hint != null) isArtistMatch(hint.effectiveArtist, recArtist.ifBlank { artist }) else Pair(false, 0)
            if (!m1 && !m2) continue
            val artistScore = maxOf(s1, s2)

            val (trackMatches, trackScore) = isTrackMatch(cleanSong, recTitle)
            if (!trackMatches) continue

            val releases = rec.optJSONArray("releases") ?: continue
            for (j in 0 until releases.length()) {
                val rel = releases.optJSONObject(j) ?: continue
                val relTitle = rel.optString("title", "")
                val relDate = rel.optString("date", "")
                val year = yearRegex.find(relDate)?.groupValues?.get(1)?.toIntOrNull() ?: 9999
                val mbid = rel.optString("id", "")
                if (mbid.isBlank()) continue

                val score = calculateCandidateScore(
                    artistScore = artistScore,
                    trackScore = trackScore,
                    year = year,
                    preferredYear = preferredYear,
                    maxYear = maxYear,
                    collectionName = relTitle,
                    hint = hint
                )

                if (score > bestScore) {
                    val caaUrl = buildCoverArtArchiveUrl(mbid)
                    bestScore = score
                    bestResult = CandidateResult(
                        source = "MusicBrainz",
                        albumName = hint?.officialAlbum?.ifBlank { null } ?: cleanCollectionName(relTitle),
                        year = year,
                        score = score,
                        artUrl = caaUrl
                    )
                }
            }
        }

        return if (bestScore >= 40) bestResult else null
    }

    private fun downloadAndSave(
        candidate: CandidateResult,
        dir: File,
        key: String,
        overrideAlbumName: String? = null
    ): Boolean {
        return try {
            val conn = (URL(candidate.artUrl).openConnection() as HttpURLConnection).apply {
                setRequestProperty("User-Agent", "GTRadio/1.1 (Android)")
                instanceFollowRedirects = true
                connectTimeout = 6000
                readTimeout = 6000
            }
            if (conn.responseCode != 200) {
                conn.disconnect()
                return false
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            if (bytes.isEmpty()) return false

            val albumNameToSave = if (!overrideAlbumName.isNullOrBlank()) overrideAlbumName else candidate.albumName
            saveCompressedCover(dir, key, bytes, albumNameToSave)
        } catch (e: Exception) {
            GTRadioLogger.log("AlbumArtDownloader: Download failed from ${candidate.source} for ${candidate.albumName}", e)
            false
        }
    }

    fun fetchEraAccurateArtSync(
        context: Context,
        artist: String,
        songTitle: String,
        preferredYear: Int = 2004,
        maxYear: Int = 2004
    ): Boolean {
        if (appContext == null) appContext = context.applicationContext

        if (shouldSkip(artist, songTitle)) {
            return false
        }

        val hint = AlbumHintRepository.findHint(context, artist, songTitle)
        if (hint?.status == "NO_ART") {
            GTRadioLogger.log("[ART] Instant skip (NO_ART): $artist - $songTitle")
            return false
        }

        val key = cacheKey(artist, songTitle)
        val negKey = negativeCacheKey(artist, songTitle, preferredYear, maxYear)
        if (negativeArtCache.contains(negKey)) {
            return false
        }
        val dir = File(context.filesDir, "era_album_art").apply { mkdirs() }
        val imgFile = File(dir, "$key.jpg")
        if (imgFile.exists() && imgFile.length() > 0) {
            if (hint != null && hint.officialAlbum.isNotBlank()) {
                val txtFile = File(dir, "$key.txt")
                if (!txtFile.exists() || txtFile.length() == 0L) {
                    txtFile.writeText(hint.officialAlbum)
                    albumNameCache[key] = hint.officialAlbum
                }
            }
            return true
        }

        val overrideAlbumName = hint?.officialAlbum?.ifBlank { null }
        val searchArtist = hint?.effectiveArtist?.ifBlank { artist } ?: artist

        // ==========================================
        // Pass 1: Album-Guided Search (when hint != null)
        // ==========================================
        if (hint != null) {
            val itunesAlbumCand = queryItunesAlbum(hint, artist)
            if (itunesAlbumCand != null && downloadAndSave(itunesAlbumCand, dir, key, overrideAlbumName)) {
                GTRadioLogger.logVerbose("ART") {
                    "Match [Pass 1 Album - iTunes]: '$artist - $songTitle' -> '${overrideAlbumName ?: itunesAlbumCand.albumName}' (year=${itunesAlbumCand.year}, score=${itunesAlbumCand.score})"
                }
                return true
            }

            val deezerAlbumCand = queryDeezerAlbum(hint, artist)
            if (deezerAlbumCand != null && downloadAndSave(deezerAlbumCand, dir, key, overrideAlbumName)) {
                GTRadioLogger.logVerbose("ART") {
                    "Match [Pass 1 Album - Deezer]: '$artist - $songTitle' -> '${overrideAlbumName ?: deezerAlbumCand.albumName}' (score=${deezerAlbumCand.score})"
                }
                return true
            }
        }

        // ==========================================
        // Pass 2: Song Fallback (existing search chain)
        // ==========================================
        val cleanSong = cleanTrackTitleForQuery(songTitle)

        // 1. iTunes Song search
        val itunesCand = queryItunes(searchArtist, cleanSong, preferredYear, maxYear, hint)
        if (itunesCand != null && downloadAndSave(itunesCand, dir, key, overrideAlbumName)) {
            GTRadioLogger.logVerbose("ART") {
                "Match [Pass 2 Song - iTunes]: '$artist - $cleanSong' -> '${overrideAlbumName ?: itunesCand.albumName}' (year=${itunesCand.year}, score=${itunesCand.score})"
            }
            return true
        }

        // 2. Deezer Song search
        val deezerCand = queryDeezer(searchArtist, cleanSong, preferredYear, maxYear, hint)
        if (deezerCand != null && downloadAndSave(deezerCand, dir, key, overrideAlbumName)) {
            GTRadioLogger.logVerbose("ART") {
                "Match [Pass 2 Song - Deezer]: '$artist - $cleanSong' -> '${overrideAlbumName ?: deezerCand.albumName}' (score=${deezerCand.score})"
            }
            return true
        }

        // 3. MusicBrainz fallback
        val mbCand = queryMusicBrainz(searchArtist, cleanSong, preferredYear, maxYear, hint)
        if (mbCand != null && downloadAndSave(mbCand, dir, key, overrideAlbumName)) {
            GTRadioLogger.logVerbose("ART") {
                "Match [Pass 2 Song - MusicBrainz]: '$artist - $cleanSong' -> '${overrideAlbumName ?: mbCand.albumName}' (year=${mbCand.year}, score=${mbCand.score})"
            }
            return true
        }

        negativeArtCache.add(negKey)
        GTRadioLogger.logVerbose("ART") {
            "No match [NONE]: '$artist - $cleanSong' [preferredYear=$preferredYear, maxYear=$maxYear]"
        }
        return false
    }

    fun fetchEraAccurateArtAsync(
        context: Context,
        artist: String,
        songTitle: String,
        preferredYear: Int = 2004,
        maxYear: Int = 2004,
        onDone: (() -> Unit)? = null
    ) {
        if (appContext == null) appContext = context.applicationContext

        val key = cacheKey(artist, songTitle)
        val negKey = negativeCacheKey(artist, songTitle, preferredYear, maxYear)
        if (negativeArtCache.contains(negKey)) {
            return
        }
        synchronized(memoryArtCache) {
            if (memoryArtCache.get(key) != null) return
        }

        val appCtx = context.applicationContext ?: context
        bgExecutor.submit {
            try {
                val dir = File(appCtx.filesDir, "era_album_art").apply { mkdirs() }
                val imgFile = File(dir, "$key.jpg")
                if (imgFile.exists() && imgFile.length() > 0) return@submit
                val success = fetchEraAccurateArtSync(appCtx, artist, songTitle, preferredYear, maxYear)
                if (success) {
                    onDone?.invoke()
                }
            } catch (_: Exception) {}
        }
    }

    fun getAlbumArtCacheStats(context: Context): Pair<Int, Long> {
        val dir = File(context.filesDir, "era_album_art")
        if (!dir.exists() || !dir.isDirectory) return Pair(0, 0L)
        val files = dir.listFiles() ?: return Pair(0, 0L)
        var count = 0
        var bytes = 0L
        for (f in files) {
            if (f.isFile) {
                count++
                bytes += f.length()
            }
        }
        return Pair(count, bytes)
    }

    fun clearAlbumArtCache(context: Context): Pair<Int, Long> {
        cancelBulkScan()
        val stats = getAlbumArtCacheStats(context)
        val dir = File(context.filesDir, "era_album_art")
        if (dir.exists() && dir.isDirectory) {
            val files = dir.listFiles()
            if (files != null) {
                for (f in files) {
                    try { f.delete() } catch (_: Exception) {}
                }
            }
        }
        albumNameCache.clear()
        albumNameMissingOnDisk.clear()
        negativeArtCache.clear()
        synchronized(memoryArtCache) {
            memoryArtCache.evictAll()
        }
        Gen2MetadataRepository.clearMemoryCache()
        Rpf7MetadataRepository.clearMemoryCache()
        Gen1MetadataRepository.clearMemoryCache()
        GTRadioLogger.logVerbose("ART") {
            "Album art cache cleared: ${stats.first} files, ${stats.second} bytes deleted"
        }
        return stats
    }
}
