package com.sc.gtradio.media.artwork

import android.content.Context
import android.os.Looper
import com.sc.gtradio.common.GTRadioLogger
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap

data class AlbumHint(
    val station: String,
    val artist: String,
    val title: String,
    val officialAlbum: String,
    val year: Int,
    val status: String,
    val hintArtist: String,
    val hintAlbum: String
) {
    val effectiveArtist: String
        get() = hintArtist.ifBlank { artist }

    val effectiveAlbum: String
        get() = hintAlbum.ifBlank { officialAlbum }
}

private class PreNormalizedHint(
    val hint: AlbumHint,
    val normArtist: String,
    val alphaArtist: String,
    val primArtist: String,
    val alphaPrimArtist: String,
    val normEffArtist: String,
    val alphaEffArtist: String,
    val primEffArtist: String,
    val alphaPrimEffArtist: String,
    val normTitle: String,
    val alphaTitle: String
)

object AlbumHintRepository {

    private val STOP_WORDS_KEY = setOf("the", "a", "an", "in", "of", "on", "at", "to")
    private val KNOWN_HINT_FILES = listOf(
        "album_hints_gen1.tsv",
        "album_hints_gen2.tsv",
        "album_hints_rpf3.tsv",
        "album_hints_rpf7.tsv"
    )
    private const val MAX_LOOKUP_CACHE_SIZE = 2048
    private const val MAX_NORM_CACHE_SIZE = 4096
    private val MISS_SENTINEL = Any()

    @Volatile
    private var loaded = false

    private val hintMap = ConcurrentHashMap<String, AlbumHint>(4096)
    private val titleBuckets = ConcurrentHashMap<String, MutableList<PreNormalizedHint>>(2048)
    private val normKeyCache = ConcurrentHashMap<String, String>(2048)
    private val lookupCache = ConcurrentHashMap<String, Any>(1024)

    @Volatile
    private var loadedHintCount = 0

    private fun isMainThread(): Boolean {
        return try {
            val my = Looper.myLooper()
            my != null && my == Looper.getMainLooper()
        } catch (_: Throwable) {
            false
        }
    }

    private fun isApostrophe(c: Char): Boolean = c == '\'' || c == '\u2019'

    /**
     * Fast, zero-Regex key normalizer used when indexing and querying album hint tables.
     */
    fun normalizeKey(input: String): String {
        if (input.isBlank()) return ""
        normKeyCache[input]?.let { return it }

        val s = AlbumArtDownloader.stripDiacriticsAndLower(input)
        val len = s.length
        val sb = StringBuilder(len + 8)
        val tok = StringBuilder(32)

        fun emitWord(w: String) {
            if (w.isEmpty()) return
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(w)
        }

        fun flushToken() {
            if (tok.isEmpty()) return
            var word = tok.toString()
            tok.setLength(0)

            // Handle colloquial trailing in' / in'g -> ing
            if (word.length >= 3) {
                val last = word[word.length - 1]
                val prev = word[word.length - 2]
                if (isApostrophe(last) && word.endsWith("in$last")) {
                    word = word.substring(0, word.length - 1) + "g"
                } else if (last == 'g' && isApostrophe(prev) && word.length >= 4 && word[word.length - 3] == 'n' && word[word.length - 4] == 'i') {
                    word = word.substring(0, word.length - 2) + "g"
                }
            }

            // Strip any remaining internal apostrophes / asterisks after special-case checks
            val mapped = when (word) {
                "exs", "ex's", "ex\u2019s" -> "exes"
                "cokane" -> "cocaine"
                "rabbitt" -> "rabbit"
                "willie" -> "willi"
                "wreckx" -> "wrecks"
                "f**k" -> "fuck"
                "runin", "runnin" -> "running"
                "swingin" -> "swinging"
                else -> {
                    if (word.indexOf('\'') >= 0 || word.indexOf('\u2019') >= 0 || word.indexOf('*') >= 0) {
                        // Split around apostrophes/asterisks as non-alphanumeric separators (matching legacy regex)
                        var partStart = 0
                        for (k in 0..word.length) {
                            val ch = if (k < word.length) word[k] else ' '
                            if (k == word.length || !Character.isLetterOrDigit(ch)) {
                                if (k > partStart) {
                                    emitWord(word.substring(partStart, k))
                                }
                                partStart = k + 1
                            }
                        }
                        return
                    }
                    word
                }
            }
            emitWord(mapped)
        }

        var i = 0
        while (i < len) {
            val c = s[i]
            when {
                c == '$' -> tok.append('s')
                c == '&' || c == '+' -> {
                    flushToken()
                    emitWord("and")
                }
                Character.isLetterOrDigit(c) -> tok.append(c)
                isApostrophe(c) || c == '*' -> {
                    if (tok.isNotEmpty()) {
                        tok.append(c)
                    }
                }
                else -> flushToken()
            }
            i++
        }
        flushToken()

        val result = if (sb.length > 4 && sb[0] == 't' && sb[1] == 'h' && sb[2] == 'e' && sb[3] == ' ') {
            sb.substring(4)
        } else {
            sb.toString()
        }

        if (normKeyCache.size >= MAX_NORM_CACHE_SIZE) {
            normKeyCache.clear()
        }
        normKeyCache[input] = result
        return result
    }

    fun cleanTitleNoParens(s: String): String {
        if (s.indexOf('(') < 0 && s.indexOf('[') < 0) return s.trim()
        val len = s.length
        val sb = StringBuilder(len)
        var i = 0
        while (i < len) {
            val c = s[i]
            if (c == '(') {
                val close = s.indexOf(')', i + 1)
                if (close > i) {
                    i = close + 1
                    continue
                }
            } else if (c == '[') {
                val close = s.indexOf(']', i + 1)
                if (close > i) {
                    i = close + 1
                    continue
                }
            }
            sb.append(c)
            i++
        }
        return sb.toString().trim()
    }

    fun stripStopWords(s: String): String {
        if (s.isEmpty()) return ""
        val sb = StringBuilder(s.length)
        var start = 0
        val len = s.length
        while (start < len) {
            while (start < len && s[start] == ' ') start++
            if (start >= len) break
            var end = start
            while (end < len && s[end] != ' ') end++
            val word = s.substring(start, end)
            if (word !in STOP_WORDS_KEY) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(word)
            }
            start = end + 1
        }
        return sb.toString()
    }

    fun stripDigits(s: String): String {
        var hasDigit = false
        for (i in 0 until s.length) {
            if (s[i].isDigit()) {
                hasDigit = true
                break
            }
        }
        if (!hasDigit) return s
        val sb = StringBuilder(s.length)
        var start = 0
        val len = s.length
        while (start < len) {
            while (start < len && s[start] == ' ') start++
            if (start >= len) break
            var end = start
            var allDigits = true
            while (end < len && s[end] != ' ') {
                if (!s[end].isDigit()) allDigits = false
                end++
            }
            if (!allDigits) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(s, start, end)
            }
            start = end + 1
        }
        return sb.toString()
    }

    fun extractPrimaryArtist(artist: String): String {
        var res = AlbumArtDownloader.extractPrimaryArtist(artist)
        if (res.endsWith(" band")) {
            res = res.substring(0, res.length - 5).trim()
        }
        return res
    }

    private fun addToTitleBucket(bucketKey: String, entry: PreNormalizedHint) {
        if (bucketKey.isEmpty()) return
        val list = titleBuckets.computeIfAbsent(bucketKey) { ArrayList(2) }
        for (existing in list) {
            if (existing.hint === entry.hint) return
        }
        list.add(entry)
    }

    private fun registerHint(hint: AlbumHint) {
        val normT = normalizeKey(hint.title)
        val cleanT = normalizeKey(cleanTitleNoParens(hint.title))
        val tNoStop = stripStopWords(normT)
        val cleanTNoStop = stripStopWords(cleanT)
        val cleanTNoDigits = stripDigits(cleanT)

        val normTNoSpace = AlbumArtDownloader.stripSpaces(normT)
        val cleanTNoSpace = AlbumArtDownloader.stripSpaces(cleanT)
        val cleanTNoStopNoSpace = AlbumArtDownloader.stripSpaces(cleanTNoStop)

        fun registerArtistKeys(artistName: String) {
            val normA = normalizeKey(artistName)
            val primA = normalizeKey(extractPrimaryArtist(artistName))
            val normANoSpace = AlbumArtDownloader.stripSpaces(normA)
            val primANoSpace = AlbumArtDownloader.stripSpaces(primA)

            hintMap.putIfAbsent("$normA|$normT", hint)
            hintMap.putIfAbsent("$normA|$cleanT", hint)
            hintMap.putIfAbsent("$primA|$normT", hint)
            hintMap.putIfAbsent("$primA|$cleanT", hint)
            hintMap.putIfAbsent("$normA|$tNoStop", hint)
            hintMap.putIfAbsent("$normA|$cleanTNoStop", hint)
            hintMap.putIfAbsent("$primA|$tNoStop", hint)
            hintMap.putIfAbsent("$primA|$cleanTNoStop", hint)
            hintMap.putIfAbsent("$primA|$cleanTNoDigits", hint)
            hintMap.putIfAbsent("$normANoSpace|$normTNoSpace", hint)
            hintMap.putIfAbsent("$primANoSpace|$cleanTNoSpace", hint)
            hintMap.putIfAbsent("$normANoSpace|$cleanTNoSpace", hint)
            hintMap.putIfAbsent("$primANoSpace|$cleanTNoStopNoSpace", hint)
        }

        registerArtistKeys(hint.artist)
        if (hint.hintArtist.isNotBlank() && hint.hintArtist != hint.artist) {
            registerArtistKeys(hint.hintArtist)
        }

        // Pre-normalize once for O(1) title-bucket fallback matching
        val dlNormA = AlbumArtDownloader.normalizeText(hint.artist)
        val dlPrimA = AlbumArtDownloader.extractPrimaryArtist(hint.artist)
        val effArtist = hint.effectiveArtist
        val dlNormEffA = if (effArtist == hint.artist) dlNormA else AlbumArtDownloader.normalizeText(effArtist)
        val dlPrimEffA = if (effArtist == hint.artist) dlPrimA else AlbumArtDownloader.extractPrimaryArtist(effArtist)
        val dlNormT = AlbumArtDownloader.normalizeText(hint.title)
        val dlAlphaT = AlbumArtDownloader.stripSpaces(dlNormT)

        val pre = PreNormalizedHint(
            hint = hint,
            normArtist = dlNormA,
            alphaArtist = AlbumArtDownloader.stripSpaces(dlNormA),
            primArtist = dlPrimA,
            alphaPrimArtist = AlbumArtDownloader.stripSpaces(dlPrimA),
            normEffArtist = dlNormEffA,
            alphaEffArtist = AlbumArtDownloader.stripSpaces(dlNormEffA),
            primEffArtist = dlPrimEffA,
            alphaPrimEffArtist = AlbumArtDownloader.stripSpaces(dlPrimEffA),
            normTitle = dlNormT,
            alphaTitle = dlAlphaT
        )

        addToTitleBucket(dlNormT, pre)
        addToTitleBucket(dlAlphaT, pre)
        addToTitleBucket(normT, pre)
        addToTitleBucket(cleanT, pre)
        addToTitleBucket(cleanTNoSpace, pre)
        if (cleanTNoStop.length >= 3) {
            addToTitleBucket(cleanTNoStop, pre)
        }
    }

    @Synchronized
    fun ensureLoaded(context: Context) {
        if (loaded && hintMap.isNotEmpty()) return
        val startNs = System.nanoTime()

        var count = 0
        for (filename in KNOWN_HINT_FILES) {
            try {
                context.assets.open(filename).use { inputStream ->
                    BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            val trimmed = line.trim()
                            if (trimmed.isNotBlank() && !trimmed.startsWith("station|")) {
                                val parts = trimmed.split('|')
                                if (parts.size >= 8) {
                                    val hint = AlbumHint(
                                        station = parts[0].trim(),
                                        artist = parts[1].trim(),
                                        title = parts[2].trim(),
                                        officialAlbum = parts[3].trim(),
                                        year = parts[4].trim().toIntOrNull() ?: 0,
                                        status = parts[5].trim(),
                                        hintArtist = parts[6].trim(),
                                        hintAlbum = parts[7].trim()
                                    )
                                    registerHint(hint)
                                    count++
                                }
                            }
                            line = reader.readLine()
                        }
                    }
                }
                GTRadioLogger.logVerbose("ART") { "AlbumHintRepository: Loaded hints from $filename" }
            } catch (e: Exception) {
                GTRadioLogger.log("AlbumHintRepository: Failed to load $filename", e)
            }
        }
        loadedHintCount = count
        lookupCache.clear()
        loaded = true
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        GTRadioLogger.log(
            "AlbumHintRepository: Loaded $loadedHintCount hints (${hintMap.size} keys, ${titleBuckets.size} buckets) in ${elapsedMs}ms"
        )
    }

    @Synchronized
    internal fun loadHintsForTest(hints: List<AlbumHint>) {
        clearMemoryCache()
        for (hint in hints) {
            registerHint(hint)
        }
        loadedHintCount = hints.size
        loaded = true
    }

    /**
     * Non-blocking O(1) lookup that returns `null` immediately if hints are still loading on IO.
     * Safe to call from the Main Thread with zero asset/disk IO.
     */
    fun findHintIfLoaded(artist: String, songTitle: String): AlbumHint? {
        if (!loaded || artist.isBlank() || songTitle.isBlank()) return null
        return findHintInternal(artist, songTitle)
    }

    fun findHint(context: Context, artist: String, songTitle: String): AlbumHint? {
        if (artist.isBlank() || songTitle.isBlank()) return null
        if (!loaded) {
            // Never perform synchronous asset IO on the Main Looper; background startup loads in <150ms.
            if (isMainThread()) return null
            ensureLoaded(context)
        }
        return findHintInternal(artist, songTitle)
    }

    private fun findHintInternal(artist: String, songTitle: String): AlbumHint? {
        val memoKey = "$artist\u0000$songTitle"
        lookupCache[memoKey]?.let { cached ->
            return if (cached === MISS_SENTINEL) null else cached as AlbumHint
        }

        val resolved = resolveHintUncached(artist, songTitle)
        if (lookupCache.size >= MAX_LOOKUP_CACHE_SIZE) {
            lookupCache.clear()
        }
        lookupCache[memoKey] = resolved ?: MISS_SENTINEL
        return resolved
    }

    private fun resolveHintUncached(artist: String, songTitle: String): AlbumHint? {
        val normA = normalizeKey(artist)
        val primA = normalizeKey(extractPrimaryArtist(artist))
        val normT = normalizeKey(songTitle)
        val cleanT = normalizeKey(cleanTitleNoParens(songTitle))
        val tNoStop = stripStopWords(normT)
        val cleanTNoStop = stripStopWords(cleanT)
        val cleanTNoDigits = stripDigits(cleanT)

        val normANoSpace = AlbumArtDownloader.stripSpaces(normA)
        val primANoSpace = AlbumArtDownloader.stripSpaces(primA)
        val normTNoSpace = AlbumArtDownloader.stripSpaces(normT)
        val cleanTNoSpace = AlbumArtDownloader.stripSpaces(cleanT)
        val cleanTNoStopNoSpace = AlbumArtDownloader.stripSpaces(cleanTNoStop)

        hintMap["$normA|$normT"]?.let { return it }
        hintMap["$normA|$cleanT"]?.let { return it }
        hintMap["$primA|$normT"]?.let { return it }
        hintMap["$primA|$cleanT"]?.let { return it }
        hintMap["$normA|$tNoStop"]?.let { return it }
        hintMap["$normA|$cleanTNoStop"]?.let { return it }
        hintMap["$primA|$tNoStop"]?.let { return it }
        hintMap["$primA|$cleanTNoStop"]?.let { return it }
        hintMap["$primA|$cleanTNoDigits"]?.let { return it }
        hintMap["$normANoSpace|$normTNoSpace"]?.let { return it }
        hintMap["$primANoSpace|$cleanTNoSpace"]?.let { return it }
        hintMap["$normANoSpace|$cleanTNoSpace"]?.let { return it }
        hintMap["$primANoSpace|$cleanTNoStopNoSpace"]?.let { return it }

        // O(1) normalized title-bucket lookup: check artist match ONLY against the 1-3 entries sharing this title
        val qNormT = AlbumArtDownloader.normalizeText(songTitle)
        val qAlphaT = AlbumArtDownloader.stripSpaces(qNormT)

        val buckets = arrayOf(
            titleBuckets[qNormT],
            if (qAlphaT != qNormT) titleBuckets[qAlphaT] else null,
            if (normT != qNormT) titleBuckets[normT] else null,
            if (cleanT != normT && cleanT != qNormT) titleBuckets[cleanT] else null,
            if (cleanTNoSpace != qAlphaT) titleBuckets[cleanTNoSpace] else null,
            if (cleanTNoStop.length >= 3 && cleanTNoStop != cleanT) titleBuckets[cleanTNoStop] else null
        )

        var anyBucket = false
        for (b in buckets) {
            if (!b.isNullOrEmpty()) {
                anyBucket = true
                break
            }
        }
        if (!anyBucket) return null

        val qNormA = AlbumArtDownloader.normalizeText(artist)
        val qAlphaA = AlbumArtDownloader.stripSpaces(qNormA)
        val qPrimA = AlbumArtDownloader.extractPrimaryArtist(artist)
        val qAlphaPrimA = AlbumArtDownloader.stripSpaces(qPrimA)

        for (bucket in buckets) {
            if (bucket.isNullOrEmpty()) continue
            for (cand in bucket) {
                val (artMatch1, _) = AlbumArtDownloader.isArtistMatchPreNormalized(
                    normTarget = cand.normArtist,
                    alphaTarget = cand.alphaArtist,
                    primTarget = cand.primArtist,
                    alphaPrimTarget = cand.alphaPrimArtist,
                    normCand = qNormA,
                    alphaCand = qAlphaA,
                    primCand = qPrimA,
                    alphaPrimCand = qAlphaPrimA
                )
                val artMatch = artMatch1 || (cand.normEffArtist != cand.normArtist &&
                    AlbumArtDownloader.isArtistMatchPreNormalized(
                        normTarget = cand.normEffArtist,
                        alphaTarget = cand.alphaEffArtist,
                        primTarget = cand.primEffArtist,
                        alphaPrimTarget = cand.alphaPrimEffArtist,
                        normCand = qNormA,
                        alphaCand = qAlphaA,
                        primCand = qPrimA,
                        alphaPrimCand = qAlphaPrimA
                    ).first)
                if (artMatch) {
                    val (trackMatch, _) = AlbumArtDownloader.isTrackMatchPreNormalized(
                        normTarget = cand.normTitle,
                        alphaTarget = cand.alphaTitle,
                        normCand = qNormT,
                        alphaCand = qAlphaT
                    )
                    if (trackMatch) {
                        return cand.hint
                    }
                }
            }
        }

        return null
    }

    fun clearMemoryCache() {
        hintMap.clear()
        titleBuckets.clear()
        normKeyCache.clear()
        lookupCache.clear()
        loadedHintCount = 0
        loaded = false
    }
}
