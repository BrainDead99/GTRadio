package com.sc.gtradio.media.artwork

import android.content.Context
import android.os.Looper
import com.sc.gtradio.common.GTRadioLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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
        "album_hints_rpf7.tsv",
        "album_hints_rpf9.tsv"
    )
    private const val MAX_LOOKUP_CACHE_SIZE = 2048
    private const val MAX_NORM_CACHE_SIZE = 4096
    private val MISS_SENTINEL = Any()

    @Volatile
    private var loaded = false

    private val asyncLoadScheduled = AtomicBoolean(false)

    @Volatile
    private var hintMap: Map<String, AlbumHint> = emptyMap()

    @Volatile
    private var titleBuckets: Map<String, List<PreNormalizedHint>> = emptyMap()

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

    internal fun isPureAscii(s: String): Boolean {
        for (i in 0 until s.length) {
            if (s[i].code >= 128) return false
        }
        return true
    }

    /**
     * Pure-ASCII fast-path: skips ICU [Normalizer.normalize] completely when all code units
     * are < 128, folding uppercase ASCII directly in a single pass.
     */
    internal fun foldToLowerAsciiOrStripDiacritics(input: String): String {
        val len = input.length
        if (len == 0) return ""
        if (isPureAscii(input)) {
            var needsLower = false
            for (i in 0 until len) {
                val c = input[i]
                if (c in 'A'..'Z') {
                    needsLower = true
                    break
                }
            }
            if (!needsLower) return input
            val chars = CharArray(len)
            for (i in 0 until len) {
                val c = input[i]
                chars[i] = if (c in 'A'..'Z') (c.code + 32).toChar() else c
            }
            return String(chars)
        }
        val nfd = Normalizer.normalize(input, Normalizer.Form.NFD)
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

    private fun isAlnumFast(c: Char): Boolean {
        val code = c.code
        return if (code < 128) {
            (code in 'a'.code..'z'.code) || (code in '0'.code..'9'.code)
        } else {
            Character.isLetterOrDigit(c)
        }
    }

    /**
     * Fast, zero-Regex key normalizer used when indexing and querying album hint tables.
     */
    fun normalizeKey(input: String): String {
        if (input.isBlank()) return ""
        normKeyCache[input]?.let { return it }
        val result = computeNormalizedKey(input)
        if (normKeyCache.size >= MAX_NORM_CACHE_SIZE) {
            normKeyCache.clear()
        }
        normKeyCache[input] = result
        return result
    }

    private fun normalizeKeyWithLocalMemo(input: String, memo: HashMap<String, String>): String {
        if (input.isBlank()) return ""
        memo[input]?.let { return it }
        val result = computeNormalizedKey(input)
        memo[input] = result
        return result
    }

    private fun computeNormalizedKey(input: String): String {
        val s = foldToLowerAsciiOrStripDiacritics(input)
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
                            if (k == word.length || !isAlnumFast(ch)) {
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
                isAlnumFast(c) -> tok.append(c)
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

        return if (sb.length > 4 && sb[0] == 't' && sb[1] == 'h' && sb[2] == 'e' && sb[3] == ' ') {
            sb.substring(4)
        } else {
            sb.toString()
        }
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

    private fun addToTitleBucket(
        buckets: HashMap<String, ArrayList<PreNormalizedHint>>,
        bucketKey: String,
        entry: PreNormalizedHint
    ) {
        if (bucketKey.isEmpty()) return
        val list = buckets.getOrPut(bucketKey) { ArrayList(2) }
        for (existing in list) {
            if (existing.hint === entry.hint) return
        }
        list.add(entry)
    }

    private fun registerHintInto(
        targetHints: HashMap<String, AlbumHint>,
        targetBuckets: HashMap<String, ArrayList<PreNormalizedHint>>,
        normMemo: HashMap<String, String>,
        dlNormMemo: HashMap<String, String>,
        dlPrimMemo: HashMap<String, String>,
        hint: AlbumHint
    ) {
        val normT = normalizeKeyWithLocalMemo(hint.title, normMemo)
        val cleanRaw = cleanTitleNoParens(hint.title)
        val cleanT = if (cleanRaw == hint.title) normT else normalizeKeyWithLocalMemo(cleanRaw, normMemo)
        val tNoStop = stripStopWords(normT)
        val cleanTNoStop = if (cleanT == normT) tNoStop else stripStopWords(cleanT)
        val cleanTNoDigits = stripDigits(cleanT)

        val normTNoSpace = AlbumArtDownloader.stripSpaces(normT)
        val cleanTNoSpace = if (cleanT == normT) normTNoSpace else AlbumArtDownloader.stripSpaces(cleanT)
        val cleanTNoStopNoSpace = if (cleanTNoStop == cleanT) cleanTNoSpace else AlbumArtDownloader.stripSpaces(cleanTNoStop)

        fun putKey(a: String, t: String) {
            val k = "$a|$t"
            if (!targetHints.containsKey(k)) {
                targetHints[k] = hint
            }
        }

        fun registerArtistKeys(artistName: String) {
            val normA = normalizeKeyWithLocalMemo(artistName, normMemo)
            val primRaw = extractPrimaryArtist(artistName)
            val primA = if (primRaw == artistName) normA else normalizeKeyWithLocalMemo(primRaw, normMemo)
            val normANoSpace = AlbumArtDownloader.stripSpaces(normA)
            val primANoSpace = if (primA == normA) normANoSpace else AlbumArtDownloader.stripSpaces(primA)

            putKey(normA, normT)
            if (cleanT != normT) putKey(normA, cleanT)
            if (tNoStop != normT && tNoStop != cleanT) putKey(normA, tNoStop)
            if (cleanTNoStop != normT && cleanTNoStop != cleanT && cleanTNoStop != tNoStop) putKey(normA, cleanTNoStop)

            if (primA != normA) {
                putKey(primA, normT)
                if (cleanT != normT) putKey(primA, cleanT)
                if (tNoStop != normT && tNoStop != cleanT) putKey(primA, tNoStop)
                if (cleanTNoStop != normT && cleanTNoStop != cleanT && cleanTNoStop != tNoStop) putKey(primA, cleanTNoStop)
            }
            if (cleanTNoDigits != normT && cleanTNoDigits != cleanT && cleanTNoDigits != tNoStop && cleanTNoDigits != cleanTNoStop) {
                putKey(primA, cleanTNoDigits)
            } else if (primA != normA) {
                putKey(primA, cleanTNoDigits)
            }

            putKey(normANoSpace, normTNoSpace)
            if (cleanTNoSpace != normTNoSpace) putKey(normANoSpace, cleanTNoSpace)
            if (primANoSpace != normANoSpace || cleanTNoSpace != normTNoSpace) {
                putKey(primANoSpace, cleanTNoSpace)
            }
            if (cleanTNoStopNoSpace != cleanTNoSpace) {
                putKey(primANoSpace, cleanTNoStopNoSpace)
            }
        }

        registerArtistKeys(hint.artist)
        if (hint.hintArtist.isNotBlank() && hint.hintArtist != hint.artist) {
            registerArtistKeys(hint.hintArtist)
        }

        // Pre-normalize once for O(1) title-bucket fallback matching (memoized across shared artists)
        val dlNormA = dlNormMemo.getOrPut(hint.artist) { AlbumArtDownloader.normalizeText(hint.artist) }
        val dlPrimA = dlPrimMemo.getOrPut(hint.artist) { AlbumArtDownloader.extractPrimaryArtist(hint.artist) }
        val effArtist = hint.effectiveArtist
        val dlNormEffA = if (effArtist == hint.artist) dlNormA else dlNormMemo.getOrPut(effArtist) { AlbumArtDownloader.normalizeText(effArtist) }
        val dlPrimEffA = if (effArtist == hint.artist) dlPrimA else dlPrimMemo.getOrPut(effArtist) { AlbumArtDownloader.extractPrimaryArtist(effArtist) }
        val dlNormT = dlNormMemo.getOrPut(hint.title) { AlbumArtDownloader.normalizeText(hint.title) }
        val dlAlphaT = AlbumArtDownloader.stripSpaces(dlNormT)

        val alphaA = AlbumArtDownloader.stripSpaces(dlNormA)
        val alphaPrimA = if (dlPrimA == dlNormA) alphaA else AlbumArtDownloader.stripSpaces(dlPrimA)
        val alphaEffA = if (dlNormEffA == dlNormA) alphaA else AlbumArtDownloader.stripSpaces(dlNormEffA)
        val alphaPrimEffA = if (dlPrimEffA == dlPrimA) alphaPrimA else AlbumArtDownloader.stripSpaces(dlPrimEffA)

        val pre = PreNormalizedHint(
            hint = hint,
            normArtist = dlNormA,
            alphaArtist = alphaA,
            primArtist = dlPrimA,
            alphaPrimArtist = alphaPrimA,
            normEffArtist = dlNormEffA,
            alphaEffArtist = alphaEffA,
            primEffArtist = dlPrimEffA,
            alphaPrimEffArtist = alphaPrimEffA,
            normTitle = dlNormT,
            alphaTitle = dlAlphaT
        )

        addToTitleBucket(targetBuckets, dlNormT, pre)
        if (dlAlphaT != dlNormT) addToTitleBucket(targetBuckets, dlAlphaT, pre)
        if (normT != dlNormT && normT != dlAlphaT) addToTitleBucket(targetBuckets, normT, pre)
        if (cleanT != normT && cleanT != dlNormT) addToTitleBucket(targetBuckets, cleanT, pre)
        if (cleanTNoSpace != dlAlphaT && cleanTNoSpace != cleanT) addToTitleBucket(targetBuckets, cleanTNoSpace, pre)
        if (cleanTNoStop.length >= 3 && cleanTNoStop != cleanT) {
            addToTitleBucket(targetBuckets, cleanTNoStop, pre)
        }
    }

    internal fun parsePipeLine(line: String): AlbumHint? {
        val len = line.length
        var start = 0
        while (start < len && line[start] <= ' ') start++
        var end = len
        while (end > start && line[end - 1] <= ' ') end--
        if (start >= end) return null
        if (line[start] == '#') return null
        if (line.regionMatches(start, "station|", 0, 8)) return null

        val p0 = line.indexOf('|', start)
        if (p0 < 0 || p0 >= end) return null
        val p1 = line.indexOf('|', p0 + 1)
        if (p1 < 0 || p1 >= end) return null
        val p2 = line.indexOf('|', p1 + 1)
        if (p2 < 0 || p2 >= end) return null
        val p3 = line.indexOf('|', p2 + 1)
        if (p3 < 0 || p3 >= end) return null
        val p4 = line.indexOf('|', p3 + 1)
        if (p4 < 0 || p4 >= end) return null
        val p5 = line.indexOf('|', p4 + 1)
        if (p5 < 0 || p5 >= end) return null
        val p6 = line.indexOf('|', p5 + 1)
        if (p6 < 0 || p6 >= end) return null
        val p7 = line.indexOf('|', p6 + 1)
        val field7End = if (p7 in (p6 + 1) until end) p7 else end

        fun slice(s: Int, e: Int): String {
            var a = s
            var b = e
            while (a < b && line[a] <= ' ') a++
            while (b > a && line[b - 1] <= ' ') b--
            return if (a >= b) "" else line.substring(a, b)
        }

        return AlbumHint(
            station = slice(start, p0),
            artist = slice(p0 + 1, p1),
            title = slice(p1 + 1, p2),
            officialAlbum = slice(p2 + 1, p3),
            year = slice(p3 + 1, p4).toIntOrNull() ?: 0,
            status = slice(p4 + 1, p5),
            hintArtist = slice(p5 + 1, p6),
            hintAlbum = slice(p6 + 1, field7End)
        )
    }

    /**
     * Triggers a single-flight background load on [Dispatchers.IO] without ever blocking startup
     * or the calling thread. Safe to call repeatedly from startup hooks.
     */
    fun ensureLoadedAsync(context: Context, scope: CoroutineScope) {
        if (loaded && hintMap.isNotEmpty()) return
        if (!asyncLoadScheduled.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        scope.launch(Dispatchers.IO) {
            try {
                ensureLoaded(appCtx)
            } finally {
                if (!loaded) {
                    asyncLoadScheduled.set(false)
                }
            }
        }
    }

    @Synchronized
    fun ensureLoaded(context: Context) {
        if (loaded && hintMap.isNotEmpty()) return
        val startNs = System.nanoTime()

        val localHints = HashMap<String, AlbumHint>(16_384)
        val localBuckets = HashMap<String, ArrayList<PreNormalizedHint>>(8_192)
        val localNormMemo = HashMap<String, String>(4_096)
        val localDlNormMemo = HashMap<String, String>(4_096)
        val localDlPrimMemo = HashMap<String, String>(2_048)

        var count = 0
        for (filename in KNOWN_HINT_FILES) {
            try {
                context.assets.open(filename).use { inputStream ->
                    BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 32_768).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            val hint = parsePipeLine(line)
                            if (hint != null) {
                                registerHintInto(localHints, localBuckets, localNormMemo, localDlNormMemo, localDlPrimMemo, hint)
                                count++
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
        hintMap = localHints
        titleBuckets = localBuckets
        loadedHintCount = count
        lookupCache.clear()
        loaded = true
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        GTRadioLogger.log(
            "AlbumHintRepository: Loaded $loadedHintCount hints (${localHints.size} keys, ${localBuckets.size} buckets) in ${elapsedMs}ms"
        )
    }

    @Synchronized
    internal fun loadHintsForTest(hints: List<AlbumHint>) {
        clearMemoryCache()
        val localHints = HashMap<String, AlbumHint>((hints.size * 6).coerceAtLeast(64))
        val localBuckets = HashMap<String, ArrayList<PreNormalizedHint>>((hints.size * 3).coerceAtLeast(64))
        val localNormMemo = HashMap<String, String>((hints.size * 2).coerceAtLeast(64))
        val localDlNormMemo = HashMap<String, String>((hints.size * 2).coerceAtLeast(64))
        val localDlPrimMemo = HashMap<String, String>(hints.size.coerceAtLeast(64))
        for (hint in hints) {
            registerHintInto(localHints, localBuckets, localNormMemo, localDlNormMemo, localDlPrimMemo, hint)
        }
        hintMap = localHints
        titleBuckets = localBuckets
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

        val hints = hintMap
        val bucketMap = titleBuckets

        hints["$normA|$normT"]?.let { return it }
        hints["$normA|$cleanT"]?.let { return it }
        hints["$primA|$normT"]?.let { return it }
        hints["$primA|$cleanT"]?.let { return it }
        hints["$normA|$tNoStop"]?.let { return it }
        hints["$normA|$cleanTNoStop"]?.let { return it }
        hints["$primA|$tNoStop"]?.let { return it }
        hints["$primA|$cleanTNoStop"]?.let { return it }
        hints["$primA|$cleanTNoDigits"]?.let { return it }
        hints["$normANoSpace|$normTNoSpace"]?.let { return it }
        hints["$primANoSpace|$cleanTNoSpace"]?.let { return it }
        hints["$normANoSpace|$cleanTNoSpace"]?.let { return it }
        hints["$primANoSpace|$cleanTNoStopNoSpace"]?.let { return it }

        // O(1) normalized title-bucket lookup: check artist match ONLY against the 1-3 entries sharing this title
        val qNormT = AlbumArtDownloader.normalizeText(songTitle)
        val qAlphaT = AlbumArtDownloader.stripSpaces(qNormT)

        val buckets = arrayOf(
            bucketMap[qNormT],
            if (qAlphaT != qNormT) bucketMap[qAlphaT] else null,
            if (normT != qNormT) bucketMap[normT] else null,
            if (cleanT != normT && cleanT != qNormT) bucketMap[cleanT] else null,
            if (cleanTNoSpace != qAlphaT) bucketMap[cleanTNoSpace] else null,
            if (cleanTNoStop.length >= 3 && cleanTNoStop != cleanT) bucketMap[cleanTNoStop] else null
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
        hintMap = emptyMap()
        titleBuckets = emptyMap()
        normKeyCache.clear()
        lookupCache.clear()
        loadedHintCount = 0
        loaded = false
        asyncLoadScheduled.set(false)
    }
}
