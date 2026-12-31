package com.sc.gtradio.common

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.SoundPool
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import androidx.documentfile.provider.DocumentFile
import androidx.preference.PreferenceManager
import com.sc.gtradio.common.FileUtils.listSimpleFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class DynamicThemePack(
    val seriesName: String,
    val headerTitle: String,
    val bgIntervalMs: Long,
    val bgFadeMs: Long,
    val headerColor: Int,
    val labelColor: Int,
    val activeTextColor: Int,
    val volumeBarColor: Int,
    val headerTypeface: Typeface?,
    val bodyTypeface: Typeface?,
    val portraitBgUris: List<Uri>,
    val landscapeBgUris: List<Uri>,
    val groupLogoUri: Uri?,
    val stationIconUris: Map<String, Uri>,
    val stationOffIconUris: Map<String, Uri> = emptyMap(),
    val noiseSoundUris: List<Uri> = emptyList(),
    val layoutStyle: String = "grid",
    val hasThemeJson: Boolean = true,
    val bleedStatusBar: Boolean = true,
    val accentColor: Int = volumeBarColor,
    val metadataTypeface: Typeface? = null,
    val metadataStrokeColor: Int = Color.BLACK,
    val metadataStrokeWidthDp: Float = 0f,
    val sfxMode: String = "tuning_noise",
    val clickSoundUris: List<Uri> = emptyList(),
    val autoArcAbove: Int = 18,
    val showSettingsPanel: Boolean = false,
    val hideArtOnNonSong: Boolean = false,
    val matchAliases: List<String> = emptyList(),
    val headerFontPath: String? = null,
    val bodyFontPath: String? = null,
    val metadataFontPath: String? = null
) {
    val hasFullThemeUi: Boolean
        get() = hasThemeJson && (portraitBgUris.isNotEmpty() || landscapeBgUris.isNotEmpty())
}

object DynamicThemeManager {
    private val packCache = HashMap<String, DynamicThemePack>()
    private val negativePackCache = HashSet<String>()
    private val iconCacheMaxBytes = minOf(
        24 * 1024 * 1024,
        (Runtime.getRuntime().maxMemory() / 8).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    ).coerceAtLeast(4 * 1024 * 1024)
    private val iconCache = object : LruCache<String, Bitmap>(iconCacheMaxBytes) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val wallpaperCacheMaxKb = minOf(16 * 1024, (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt())
    private val wallpaperCache = object : LruCache<String, Bitmap>(wallpaperCacheMaxKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
    }

    fun getCachedWallpaper(key: String): Bitmap? = synchronized(wallpaperCache) {
        val b = wallpaperCache.get(key)
        if (b != null && !b.isRecycled) b else null
    }

    fun putCachedWallpaper(key: String, bitmap: Bitmap) {
        synchronized(wallpaperCache) {
            wallpaperCache.put(key, bitmap)
        }
    }

    private const val MANIFEST_CACHE_FILE_NAME = "dynamic_theme_cache.json"
    internal const val MANIFEST_CACHE_VERSION = 1

    private val scanLock = Any()
    private val asyncRefreshInFlight = AtomicBoolean(false)
    @Volatile
    private var scannedPacks: List<DynamicThemePack>? = null
    private var lastScannedThemeUri: String? = null
    private var lastThemeUriString: String? = null
    @Volatile
    private var resolvedThemeRootUriCache: String? = null
    @Volatile
    private var resolvedThemeRootKey: String? = null

    internal data class ManifestPackEntry(
        val seriesName: String,
        val headerTitle: String,
        val bgIntervalMs: Long,
        val bgFadeMs: Long,
        val headerColor: Int,
        val labelColor: Int,
        val activeTextColor: Int,
        val volumeBarColor: Int,
        val headerFontPath: String?,
        val bodyFontPath: String?,
        val metadataFontPath: String?,
        val portraitBgUris: List<String>,
        val landscapeBgUris: List<String>,
        val groupLogoUri: String?,
        val stationIconUris: Map<String, String>,
        val stationOffIconUris: Map<String, String>,
        val noiseSoundUris: List<String>,
        val layoutStyle: String,
        val hasThemeJson: Boolean,
        val bleedStatusBar: Boolean,
        val accentColor: Int,
        val metadataStrokeColor: Int,
        val metadataStrokeWidthDp: Float,
        val sfxMode: String,
        val clickSoundUris: List<String>,
        val autoArcAbove: Int,
        val showSettingsPanel: Boolean,
        val hideArtOnNonSong: Boolean,
        val matchAliases: List<String>
    )

    internal data class ManifestCacheData(
        val version: Int,
        val libraryRootUri: String,
        val themeOverrideUri: String,
        val resolvedThemeRootUri: String,
        val packs: List<ManifestPackEntry>
    )

    private fun manifestCacheFile(context: Context): File =
        File((context.applicationContext ?: context).filesDir, MANIFEST_CACHE_FILE_NAME)

    private fun appendJsonString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (i in 0 until value.length) {
            when (val c = value[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append(String.format(Locale.ROOT, "\\u%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    internal fun serializeManifestToJson(data: ManifestCacheData): String {
        val sb = StringBuilder(4096)
        fun field(name: String, first: Boolean = false) {
            if (!first) sb.append(',')
            appendJsonString(sb, name)
            sb.append(':')
        }
        fun strField(name: String, value: String?, first: Boolean = false) {
            field(name, first)
            if (value == null) sb.append("null") else appendJsonString(sb, value)
        }
        fun listField(name: String, list: List<String>) {
            field(name)
            sb.append('[')
            for (i in list.indices) {
                if (i > 0) sb.append(',')
                appendJsonString(sb, list[i])
            }
            sb.append(']')
        }
        fun mapField(name: String, map: Map<String, String>) {
            field(name)
            sb.append('{')
            var first = true
            for ((k, v) in map) {
                if (!first) sb.append(',')
                first = false
                appendJsonString(sb, k)
                sb.append(':')
                appendJsonString(sb, v)
            }
            sb.append('}')
        }

        sb.append('{')
        field("version", first = true); sb.append(data.version)
        strField("libraryRootUri", data.libraryRootUri)
        strField("themeOverrideUri", data.themeOverrideUri)
        strField("resolvedThemeRootUri", data.resolvedThemeRootUri)
        field("packs")
        sb.append('[')
        for ((idx, p) in data.packs.withIndex()) {
            if (idx > 0) sb.append(',')
            sb.append('{')
            strField("seriesName", p.seriesName, first = true)
            strField("headerTitle", p.headerTitle)
            field("bgIntervalMs"); sb.append(p.bgIntervalMs)
            field("bgFadeMs"); sb.append(p.bgFadeMs)
            field("headerColor"); sb.append(p.headerColor)
            field("labelColor"); sb.append(p.labelColor)
            field("activeTextColor"); sb.append(p.activeTextColor)
            field("volumeBarColor"); sb.append(p.volumeBarColor)
            strField("headerFontPath", p.headerFontPath)
            strField("bodyFontPath", p.bodyFontPath)
            strField("metadataFontPath", p.metadataFontPath)
            strField("groupLogoUri", p.groupLogoUri)
            strField("layoutStyle", p.layoutStyle)
            field("hasThemeJson"); sb.append(p.hasThemeJson)
            field("bleedStatusBar"); sb.append(p.bleedStatusBar)
            field("accentColor"); sb.append(p.accentColor)
            field("metadataStrokeColor"); sb.append(p.metadataStrokeColor)
            field("metadataStrokeWidthDp"); sb.append(p.metadataStrokeWidthDp)
            strField("sfxMode", p.sfxMode)
            field("autoArcAbove"); sb.append(p.autoArcAbove)
            field("showSettingsPanel"); sb.append(p.showSettingsPanel)
            field("hideArtOnNonSong"); sb.append(p.hideArtOnNonSong)
            listField("portraitBgUris", p.portraitBgUris)
            listField("landscapeBgUris", p.landscapeBgUris)
            listField("noiseSoundUris", p.noiseSoundUris)
            listField("clickSoundUris", p.clickSoundUris)
            listField("matchAliases", p.matchAliases)
            mapField("stationIconUris", p.stationIconUris)
            mapField("stationOffIconUris", p.stationOffIconUris)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    private class SimpleJsonReader(private val src: String) {
        private var pos = 0
        private fun skipWs() {
            while (pos < src.length && src[pos] <= ' ') pos++
        }
        fun readValue(): Any? {
            skipWs()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> { pos += 4; true }
                'f' -> { pos += 5; false }
                'n' -> { pos += 4; null }
                else -> readNumber()
            }
        }
        fun readObject(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            pos++ // '{'
            skipWs()
            if (pos < src.length && src[pos] == '}') { pos++; return map }
            while (pos < src.length) {
                skipWs()
                val k = readString()
                skipWs()
                if (pos < src.length && src[pos] == ':') pos++
                map[k] = readValue()
                skipWs()
                if (pos < src.length && src[pos] == ',') { pos++; continue }
                if (pos < src.length && src[pos] == '}') { pos++; break }
                break
            }
            return map
        }
        private fun readArray(): List<Any?> {
            val list = ArrayList<Any?>()
            pos++ // '['
            skipWs()
            if (pos < src.length && src[pos] == ']') { pos++; return list }
            while (pos < src.length) {
                list.add(readValue())
                skipWs()
                if (pos < src.length && src[pos] == ',') { pos++; continue }
                if (pos < src.length && src[pos] == ']') { pos++; break }
                break
            }
            return list
        }
        private fun readString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                if (c == '"') return sb.toString()
                if (c == '\\' && pos < src.length) {
                    when (val e = src[pos++]) {
                        '"', '\\', '/' -> sb.append(e)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> if (pos + 4 <= src.length) {
                            val code = src.substring(pos, pos + 4).toIntOrNull(16) ?: 0
                            sb.append(code.toChar())
                            pos += 4
                        }
                        else -> sb.append(e)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }
        private fun readNumber(): Number {
            val start = pos
            while (pos < src.length) {
                val c = src[pos]
                if (c in '0'..'9' || c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E') pos++ else break
            }
            val token = src.substring(start, pos)
            return if (token.contains('.') || token.contains('e') || token.contains('E')) {
                token.toDouble()
            } else {
                token.toLong()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun deserializeManifestFromJson(
        jsonStr: String,
        expectedLibraryRootUri: String,
        expectedThemeOverrideUri: String
    ): ManifestCacheData? {
        return try {
            val root = SimpleJsonReader(jsonStr).readValue() as? Map<String, Any?> ?: return null
            val ver = (root["version"] as? Number)?.toInt() ?: -1
            if (ver != MANIFEST_CACHE_VERSION) return null
            val storedLib = root["libraryRootUri"] as? String ?: ""
            val storedOverride = root["themeOverrideUri"] as? String ?: ""
            if (storedLib != expectedLibraryRootUri || storedOverride != expectedThemeOverrideUri) return null
            val resolvedRoot = root["resolvedThemeRootUri"] as? String ?: ""

            fun str(m: Map<String, Any?>, k: String, def: String = ""): String = (m[k] as? String) ?: def
            fun nullableStr(m: Map<String, Any?>, k: String): String? = (m[k] as? String)?.ifBlank { null }
            fun num(m: Map<String, Any?>, k: String): Number? = m[k] as? Number
            fun bool(m: Map<String, Any?>, k: String, def: Boolean): Boolean = (m[k] as? Boolean) ?: def
            fun strList(m: Map<String, Any?>, k: String): List<String> =
                (m[k] as? List<Any?>)?.mapNotNull { (it as? String)?.takeIf { s -> s.isNotEmpty() } } ?: emptyList()
            fun strMap(m: Map<String, Any?>, k: String): Map<String, String> {
                val raw = m[k] as? Map<String, Any?> ?: return emptyMap()
                val out = HashMap<String, String>(raw.size * 2)
                for ((mk, mv) in raw) {
                    val s = mv as? String
                    if (!s.isNullOrEmpty()) out[mk] = s
                }
                return out
            }

            val packsRaw = root["packs"] as? List<Any?> ?: emptyList()
            val packs = ArrayList<ManifestPackEntry>(packsRaw.size)
            for (item in packsRaw) {
                val o = item as? Map<String, Any?> ?: continue
                packs.add(
                    ManifestPackEntry(
                        seriesName = str(o, "seriesName"),
                        headerTitle = str(o, "headerTitle"),
                        bgIntervalMs = num(o, "bgIntervalMs")?.toLong() ?: 8000L,
                        bgFadeMs = num(o, "bgFadeMs")?.toLong() ?: 1000L,
                        headerColor = num(o, "headerColor")?.toInt() ?: 0,
                        labelColor = num(o, "labelColor")?.toInt() ?: 0,
                        activeTextColor = num(o, "activeTextColor")?.toInt() ?: 0,
                        volumeBarColor = num(o, "volumeBarColor")?.toInt() ?: 0,
                        headerFontPath = nullableStr(o, "headerFontPath"),
                        bodyFontPath = nullableStr(o, "bodyFontPath"),
                        metadataFontPath = nullableStr(o, "metadataFontPath"),
                        portraitBgUris = strList(o, "portraitBgUris"),
                        landscapeBgUris = strList(o, "landscapeBgUris"),
                        groupLogoUri = nullableStr(o, "groupLogoUri"),
                        stationIconUris = strMap(o, "stationIconUris"),
                        stationOffIconUris = strMap(o, "stationOffIconUris"),
                        noiseSoundUris = strList(o, "noiseSoundUris"),
                        layoutStyle = str(o, "layoutStyle", "grid"),
                        hasThemeJson = bool(o, "hasThemeJson", true),
                        bleedStatusBar = bool(o, "bleedStatusBar", true),
                        accentColor = num(o, "accentColor")?.toInt() ?: 0,
                        metadataStrokeColor = num(o, "metadataStrokeColor")?.toInt() ?: 0,
                        metadataStrokeWidthDp = num(o, "metadataStrokeWidthDp")?.toFloat() ?: 0f,
                        sfxMode = str(o, "sfxMode", "tuning_noise"),
                        clickSoundUris = strList(o, "clickSoundUris"),
                        autoArcAbove = num(o, "autoArcAbove")?.toInt() ?: 18,
                        showSettingsPanel = bool(o, "showSettingsPanel", false),
                        hideArtOnNonSong = bool(o, "hideArtOnNonSong", false),
                        matchAliases = strList(o, "matchAliases")
                    )
                )
            }
            ManifestCacheData(
                version = ver,
                libraryRootUri = storedLib,
                themeOverrideUri = storedOverride,
                resolvedThemeRootUri = resolvedRoot,
                packs = packs
            )
        } catch (_: Throwable) {
            null
        }
    }

    internal fun writeManifestCacheToFile(file: File, data: ManifestCacheData): Boolean {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${file.name}.tmp")
        return try {
            tmp.writeText(serializeManifestToJson(data), Charsets.UTF_8)
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }

    internal fun readManifestCacheFromFile(
        file: File,
        expectedLibraryRootUri: String,
        expectedThemeOverrideUri: String
    ): ManifestCacheData? {
        if (!file.isFile || file.length() < 16L) return null
        return try {
            deserializeManifestFromJson(
                file.readText(Charsets.UTF_8),
                expectedLibraryRootUri,
                expectedThemeOverrideUri
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun toManifestEntry(pack: DynamicThemePack): ManifestPackEntry = ManifestPackEntry(
        seriesName = pack.seriesName,
        headerTitle = pack.headerTitle,
        bgIntervalMs = pack.bgIntervalMs,
        bgFadeMs = pack.bgFadeMs,
        headerColor = pack.headerColor,
        labelColor = pack.labelColor,
        activeTextColor = pack.activeTextColor,
        volumeBarColor = pack.volumeBarColor,
        headerFontPath = pack.headerFontPath,
        bodyFontPath = pack.bodyFontPath,
        metadataFontPath = pack.metadataFontPath,
        portraitBgUris = pack.portraitBgUris.map { it.toString() },
        landscapeBgUris = pack.landscapeBgUris.map { it.toString() },
        groupLogoUri = pack.groupLogoUri?.toString(),
        stationIconUris = pack.stationIconUris.mapValues { it.value.toString() },
        stationOffIconUris = pack.stationOffIconUris.mapValues { it.value.toString() },
        noiseSoundUris = pack.noiseSoundUris.map { it.toString() },
        layoutStyle = pack.layoutStyle,
        hasThemeJson = pack.hasThemeJson,
        bleedStatusBar = pack.bleedStatusBar,
        accentColor = pack.accentColor,
        metadataStrokeColor = pack.metadataStrokeColor,
        metadataStrokeWidthDp = pack.metadataStrokeWidthDp,
        sfxMode = pack.sfxMode,
        clickSoundUris = pack.clickSoundUris.map { it.toString() },
        autoArcAbove = pack.autoArcAbove,
        showSettingsPanel = pack.showSettingsPanel,
        hideArtOnNonSong = pack.hideArtOnNonSong,
        matchAliases = pack.matchAliases
    )

    private fun fromManifestEntry(entry: ManifestPackEntry): DynamicThemePack {
        fun loadCachedTypeface(path: String?): Typeface? {
            if (path.isNullOrBlank()) return null
            val f = File(path)
            return if (f.isFile) runCatching { Typeface.createFromFile(f) }.getOrNull() else null
        }
        return DynamicThemePack(
            seriesName = entry.seriesName,
            headerTitle = entry.headerTitle,
            bgIntervalMs = entry.bgIntervalMs,
            bgFadeMs = entry.bgFadeMs,
            headerColor = entry.headerColor,
            labelColor = entry.labelColor,
            activeTextColor = entry.activeTextColor,
            volumeBarColor = entry.volumeBarColor,
            headerTypeface = loadCachedTypeface(entry.headerFontPath),
            bodyTypeface = loadCachedTypeface(entry.bodyFontPath),
            portraitBgUris = entry.portraitBgUris.map { Uri.parse(it) },
            landscapeBgUris = entry.landscapeBgUris.map { Uri.parse(it) },
            groupLogoUri = entry.groupLogoUri?.let { Uri.parse(it) },
            stationIconUris = entry.stationIconUris.mapValues { Uri.parse(it.value) },
            stationOffIconUris = entry.stationOffIconUris.mapValues { Uri.parse(it.value) },
            noiseSoundUris = entry.noiseSoundUris.map { Uri.parse(it) },
            layoutStyle = entry.layoutStyle,
            hasThemeJson = entry.hasThemeJson,
            bleedStatusBar = entry.bleedStatusBar,
            accentColor = entry.accentColor,
            metadataTypeface = loadCachedTypeface(entry.metadataFontPath),
            metadataStrokeColor = entry.metadataStrokeColor,
            metadataStrokeWidthDp = entry.metadataStrokeWidthDp,
            sfxMode = entry.sfxMode,
            clickSoundUris = entry.clickSoundUris.map { Uri.parse(it) },
            autoArcAbove = entry.autoArcAbove,
            showSettingsPanel = entry.showSettingsPanel,
            hideArtOnNonSong = entry.hideArtOnNonSong,
            matchAliases = entry.matchAliases,
            headerFontPath = entry.headerFontPath,
            bodyFontPath = entry.bodyFontPath,
            metadataFontPath = entry.metadataFontPath
        )
    }

    fun invalidateDiskManifestCache(context: Context) {
        runCatching {
            val f = manifestCacheFile(context)
            if (f.exists()) f.delete()
        }
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val rng = Random()

    private val stationAliases = mapOf(
        // GTA San Andreas
        "bounce" to "bouncefm",
        "bouncefm" to "bouncefm",
        "csr" to "csr",
        "csr1039" to "csr",
        "kdst" to "kdst",
        "kjah" to "kjah",
        "kjahwest" to "kjah",
        "krose" to "krose",
        "mastersounds" to "mastersounds",
        "mastersounds983" to "mastersounds",
        "playback" to "playbackfm",
        "playbackfm" to "playbackfm",
        "rls" to "radiolossantos",
        "radiolossantos" to "radiolossantos",
        "radiox" to "radiox",
        "sfur" to "sfur",
        "wctr" to "wctr",
        // GTA IV & EFLC
        "classics1041" to "theclassics",
        "classics" to "theclassics",
        "theclassics" to "theclassics",
        "electrochoc" to "electrochoc",
        "fusionfm" to "fusionfm",
        "fusion" to "fusionfm",
        "if99internationalfunk" to "if99",
        "internationalfunk" to "if99",
        "if99" to "if99",
        "integrity20" to "integrity",
        "integrity" to "integrity",
        "jnrjazznationradio1085" to "jnr",
        "jazznationradio1085" to "jnr",
        "jazznationradio" to "jnr",
        "jnr" to "jnr",
        "k109thestudio" to "k109",
        "k109" to "k109",
        "libertycityhardcore" to "lchc",
        "lchc" to "lchc",
        "libertyrockradio978" to "libertyrock",
        "libertyrockradio" to "libertyrock",
        "libertyrock" to "libertyrock",
        "massivebsoundsystem969" to "massiveb",
        "massivebsoundsystem" to "massiveb",
        "massiveb" to "massiveb",
        "publiclibertyradio" to "plr",
        "plr" to "plr",
        "radiobroker" to "radiobroker",
        "broker" to "radiobroker",
        "sanjuansounds" to "sanjuansounds",
        "sanjuan" to "sanjuansounds",
        "thebeat1027" to "thebeat",
        "thebeat" to "thebeat",
        "thejourney" to "thejourney",
        "journey" to "thejourney",
        "thevibe988" to "thevibe",
        "thevibe" to "thevibe",
        "tuffgongradio" to "tuffgong",
        "tuffgong" to "tuffgong",
        "vladivostokfm" to "vladivostok",
        "vladivostok" to "vladivostok",
        "wktttalkradio" to "wktt",
        "wktt" to "wktt",
        "vicecityfm" to "vcfm",
        "vcfm" to "vcfm",
        "ramjamfm" to "ramjamfm",
        "ramjam" to "ramjamfm",
        "selfactualizationfm" to "selfactualizationfm",
        "meditation" to "selfactualizationfm"
    )

    const val DEFAULT_DYNAMIC_THEME_ENABLED = false

    internal fun resolveDynamicThemeEnabled(
        hasPrimaryKey: Boolean,
        primaryValue: Boolean,
        legacyValue: Boolean
    ): Boolean {
        return if (hasPrimaryKey) primaryValue else legacyValue
    }

    fun isDynamicThemeEnabled(context: Context): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return resolveDynamicThemeEnabled(
            hasPrimaryKey = prefs.contains("enable_dynamic_theme_ui"),
            primaryValue = prefs.getBoolean("enable_dynamic_theme_ui", DEFAULT_DYNAMIC_THEME_ENABLED),
            legacyValue = prefs.getBoolean("dynamic_theme_enabled", DEFAULT_DYNAMIC_THEME_ENABLED)
        )
    }

    fun invalidateCache(context: Context? = null) {
        synchronized(packCache) {
            packCache.clear()
            negativePackCache.clear()
        }
        synchronized(iconCache) {
            iconCache.evictAll()
        }
        synchronized(wallpaperCache) {
            wallpaperCache.evictAll()
        }
        releaseClickSound()
        scannedPacks = null
        lastScannedThemeUri = null
        resolvedThemeRootUriCache = null
        resolvedThemeRootKey = null
        asyncRefreshInFlight.set(false)
        if (context != null) {
            invalidateDiskManifestCache(context)
        }
    }

    /**
     * Single-flight background refresh that discovers theme packs once on [Dispatchers.IO]
     * without blocking startup scanning, even when Dynamic Theme UI is disabled (so Built-In
     * Skins retain their station icons). Invokes [onReady] on completion if packs were loaded.
     */
    fun refreshIfNeededAsync(
        context: Context,
        scope: CoroutineScope,
        themeDirUriStr: String? = null,
        onReady: (() -> Unit)? = null
    ) {
        if (scannedPacks != null) {
            onReady?.invoke()
            return
        }
        if (!asyncRefreshInFlight.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        scope.launch(Dispatchers.IO) {
            try {
                refreshIfNeeded(appCtx, themeDirUriStr)
            } finally {
                asyncRefreshInFlight.set(false)
            }
            onReady?.invoke()
        }
    }

    fun refreshIfNeeded(context: Context, themeDirUriStr: String? = null) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val currentLibUri = prefs.getString("radio_folders_uri", "") ?: ""
        val currentThemeUri = prefs.getString("dynamic_theme_uri", "") ?: ""
        val combinedKey = "$currentThemeUri|$currentLibUri"

        if (scannedPacks != null && lastThemeUriString == combinedKey) return
        synchronized(scanLock) {
            if (scannedPacks != null && lastThemeUriString == combinedKey) return
            try {
                // Fast zero-SAF path: hydrate directly from dynamic_theme_cache.json
                val t0 = SystemClock.uptimeMillis()
                val manifest = readManifestCacheFromFile(manifestCacheFile(context), currentLibUri, currentThemeUri)
                if (manifest != null) {
                    val hydrated = manifest.packs.map { fromManifestEntry(it) }
                    synchronized(packCache) {
                        packCache.clear()
                        negativePackCache.clear()
                        for (pack in hydrated) {
                            packCache[pack.seriesName] = pack
                        }
                        scannedPacks = hydrated
                    }
                    lastThemeUriString = combinedKey
                    lastScannedThemeUri = manifest.resolvedThemeRootUri
                    resolvedThemeRootKey = combinedKey
                    resolvedThemeRootUriCache = manifest.resolvedThemeRootUri
                    GTRadioLogger.log(
                        "DynamicThemeManager: Manifest cache HIT — hydrated ${hydrated.size} theme pack(s) in ${SystemClock.uptimeMillis() - t0}ms (0 SAF calls)"
                    )
                    return
                }

                val rootDoc = if (!themeDirUriStr.isNullOrBlank()) {
                    try {
                        val doc = DocumentFile.fromTreeUri(context, Uri.parse(themeDirUriStr))
                        if (doc != null && doc.isDirectory && doc.canRead()) doc else null
                    } catch (_: Exception) { null }
                } else null
                val packs = scanAllThemePacks(context, rootDoc, forceRefresh = false)
                synchronized(packCache) {
                    scannedPacks = packs
                    for (pack in packs) {
                        packCache[pack.seriesName] = pack
                    }
                }
                lastThemeUriString = combinedKey
                GTRadioLogger.log("DynamicThemeManager: Pre-warmed ${packs.size} theme pack(s)")
            } catch (e: Exception) {
                GTRadioLogger.log("DynamicThemeManager: refreshIfNeeded failed", e)
            }
        }
    }

    fun clearCache() {
        invalidateCache()
    }

    fun forceRescan(context: Context? = null) {
        invalidateCache(context)
        if (context != null) {
            try {
                scannedPacks = scanAllThemePacks(context, null, forceRefresh = true)
            } catch (_: Exception) {}
        }
    }

    fun normalizeStationKey(raw: String): String {
        val withoutExt = raw.lowercase().trim()
            .replace(Regex("\\.(png|jpg|jpeg|webp|bmp|gif|svg)$"), "")
        val compact = withoutExt.replace(Regex("[^a-z0-9]"), "")
        if (compact == "off" || compact == "officon" || compact == "radiooff" || compact == "radioofficon") {
            return "radiooff"
        }
        stationAliases[compact]?.let { return it }
        val base = withoutExt
            .replace(Regex("(_on_icon|_off_icon|_icon|_on|_off|logo|radio_)"), "")
            .replace(Regex("[^a-z0-9]"), "")
        if (base == "off" || base == "radiooff") {
            return "radiooff"
        }
        stationAliases[base]?.let { return it }
        val noTrailingDigits = base.replace(Regex("[0-9]+$"), "")
        if (noTrailingDigits.isNotBlank()) {
            stationAliases[noTrailingDigits]?.let { return it }
        }
        return base
    }

    fun resolveStationIconUri(iconMap: Map<String, Uri>, stationName: String): Uri? {
        if (iconMap.isEmpty() || stationName.isBlank()) return null
        val norm = normalizeStationKey(stationName)
        if (norm.isBlank()) return null
        iconMap[norm]?.let { return it }
        val normNoDigits = norm.replace(Regex("[0-9]+$"), "")
        if (normNoDigits.length >= 3) {
            for ((k, u) in iconMap) {
                val kNoDigits = k.replace(Regex("[0-9]+$"), "")
                if (kNoDigits == normNoDigits) return u
            }
        }
        return iconMap.entries
            .filter { (k, _) -> k.length >= 3 && (norm.contains(k) || k.contains(norm)) }
            .maxByOrNull { it.key.length }
            ?.value
    }

    fun getCachedNoisePackForSeries(context: Context, seriesName: String?): DynamicThemePack? {
        if (seriesName.isNullOrBlank() || !isDynamicThemeEnabled(context)) return null
        val exact = getCachedThemeForSeries(seriesName)?.takeIf { it.hasThemeJson } ?: return null
        if (!exact.sfxMode.equals("tuning_noise", ignoreCase = true) || exact.noiseSoundUris.isEmpty()) {
            return null
        }
        return exact
    }

    fun isThemeScanWarm(): Boolean = scannedPacks != null

    fun findNoisePackForSeries(context: Context, seriesName: String?): DynamicThemePack? {
        if (seriesName.isNullOrBlank() || !isDynamicThemeEnabled(context)) return null
        val exact = findThemeForSeries(context, seriesName) ?: return null
        if (!exact.hasThemeJson ||
            !exact.sfxMode.equals("tuning_noise", ignoreCase = true) ||
            exact.noiseSoundUris.isEmpty()
        ) {
            return null
        }
        return exact
    }

    internal data class SeriesTokens(
        val fullTokens: List<String>,
        val coreTokens: List<String>
    )

    private val NON_ALNUM_REGEX = Regex("[^A-Z0-9]+")
    private val GEN_NOISE_REGEX = Regex("^GEN[0-9]+$")
    private val ALPHA_DIGIT_BOUNDARY_REGEX = Regex("(?<=[A-Z])(?=[0-9])|(?<=[0-9])(?=[A-Z])")
    private val GENERIC_QUALIFIER_TOKENS = setOf(
        "PC", "MOBILE", "ANDROID", "IOS", "PSP", "PS2", "PS3", "PS4", "PS5",
        "XBOX", "CONSOLE", "ENHANCED", "LEGACY", "DEFINITIVE", "COMPLETE",
        "REMASTERED", "EDITION", "AUDIO", "RADIO", "THEME", "PACK"
    )

    /**
     * Normalizes standalone Roman numeral word-boundary tokens (`II..VI`) to decimal digits
     * so Roman-numeral and numeric series/theme folder names match cleanly without mangling
     * regular words or single-letter tokens.
     */
    internal fun romanTokenToNumber(token: String): String {
        return when (token.uppercase(Locale.ROOT)) {
            "II" -> "2"
            "III" -> "3"
            "IV" -> "4"
            "V" -> "5"
            "VI" -> "6"
            else -> token
        }
    }

    internal fun tokenizeSeriesName(raw: String): SeriesTokens {
        val rawTokens = raw.uppercase(Locale.ROOT)
            .split(NON_ALNUM_REGEX)
            .filter { it.isNotEmpty() }

        val fullTokens = ArrayList<String>(rawTokens.size + 2)
        for (tok in rawTokens) {
            if (tok == "GTRADIO" || GEN_NOISE_REGEX.matches(tok)) continue
            if (tok in GENERIC_QUALIFIER_TOKENS) {
                fullTokens.add(tok)
                continue
            }
            val splitParts = tok.split(ALPHA_DIGIT_BOUNDARY_REGEX)
            for (part in splitParts) {
                if (part.isNotEmpty()) {
                    fullTokens.add(romanTokenToNumber(part))
                }
            }
        }
        val coreTokens = fullTokens.filterNot { it in GENERIC_QUALIFIER_TOKENS }
        return SeriesTokens(fullTokens = fullTokens, coreTokens = coreTokens)
    }

    internal fun findBestThemeMatch(packs: List<DynamicThemePack>, seriesName: String): DynamicThemePack? {
        if (packs.isEmpty()) return null
        val groupTokens = tokenizeSeriesName(seriesName)
        if (groupTokens.fullTokens.isEmpty()) return null

        val packTokensList = packs.map { pack ->
            val primary = tokenizeSeriesName(pack.seriesName)
            val aliases = pack.matchAliases.map { tokenizeSeriesName(it) }
            Triple(pack, primary, aliases)
        }

        // Pass 1: Exact specificity (all normalized tokens match)
        for ((pack, primary, aliases) in packTokensList) {
            if (primary.fullTokens == groupTokens.fullTokens ||
                aliases.any { it.fullTokens == groupTokens.fullTokens }
            ) {
                return pack
            }
        }

        // Pass 2: Core token equality (ignoring platform/edition qualifiers)
        if (groupTokens.coreTokens.isNotEmpty()) {
            val groupFullSet = groupTokens.fullTokens.toSet()
            var bestPack: DynamicThemePack? = null
            var bestShared = -1
            var bestUnmatched = Int.MAX_VALUE

            for ((pack, primary, aliases) in packTokensList) {
                val matchingTokens = when {
                    primary.coreTokens == groupTokens.coreTokens -> primary
                    else -> aliases.firstOrNull { it.coreTokens == groupTokens.coreTokens }
                } ?: continue

                val shared = matchingTokens.fullTokens.count { it in groupFullSet }
                val unmatched = matchingTokens.fullTokens.size - shared
                if (unmatched < bestUnmatched || (unmatched == bestUnmatched && shared > bestShared)) {
                    bestPack = pack
                    bestShared = shared
                    bestUnmatched = unmatched
                }
            }
            return bestPack
        }

        return null
    }

    fun getCachedThemeForSeries(seriesName: String): DynamicThemePack? {
        if (seriesName.isBlank()) return null
        synchronized(packCache) {
            packCache[seriesName]?.let { return it }
            if (seriesName in negativePackCache) return null
        }
        val packs = scannedPacks ?: return null
        val matched = findBestThemeMatch(packs, seriesName)
        synchronized(packCache) {
            if (matched != null) {
                packCache[seriesName] = matched
            } else {
                negativePackCache.add(seriesName)
            }
        }
        return matched
    }

    fun findThemeForSeries(context: Context, seriesName: String, libraryRootDoc: DocumentFile? = null): DynamicThemePack? {
        if (seriesName.isBlank() || !isDynamicThemeEnabled(context)) return null
        return findThemePackForSeriesInternal(context, seriesName, libraryRootDoc)?.takeIf { it.hasThemeJson }
    }

    /**
     * Resolves a matching theme pack for station icon lookup regardless of whether
     * Dynamic Theme UI is enabled. Used by Built-In Skins so preset tiles and hero
     * fallback still display crisp series icons from Dynamic Theme/<Series>/icon/.
     */
    fun findThemePackForIcons(context: Context, seriesName: String, libraryRootDoc: DocumentFile? = null): DynamicThemePack? {
        if (seriesName.isBlank()) return null
        return findThemePackForSeriesInternal(context, seriesName, libraryRootDoc)
    }

    /**
     * Zero-IO UI-thread-safe series logo lookup from already-scanned theme packs.
     */
    fun resolveCachedSeriesLogoUri(seriesName: String): Uri? {
        if (seriesName.isBlank()) return null
        return getCachedThemeForSeries(seriesName)?.groupLogoUri
    }

    /**
     * Resolves a matching series logo URI from the matched theme pack regardless of whether
     * Dynamic Theme UI is enabled. Call from [Dispatchers.IO].
     */
    fun resolveSeriesLogoUri(context: Context, seriesName: String): Uri? {
        if (seriesName.isBlank()) return null
        return findThemePackForIcons(context, seriesName)?.groupLogoUri
    }

    private const val SIBLING_FAMILY_RPF3 = "rpf3_shared"
    // Standardized JVM String.hashCode() values for companion RPF3 expansion pack short codes
    private val RPF3_EXPANSION_TOKEN_HASHES = intArrayOf(2125272, 2577563, 79620174)

    /**
     * Identifies packs belonging to the sibling RPF3 base <-> expansion family so cross-pack
     * station icon fallback is strictly scoped to sibling RPF3 packs and never borrows icons
     * across different generations (such as gen1 or gen4-rpf9).
     */
    internal fun resolveSiblingIconFamily(
        seriesName: String,
        aliases: List<String> = emptyList()
    ): String? {
        val allNames = if (aliases.isEmpty()) listOf(seriesName) else listOf(seriesName) + aliases
        for (name in allNames) {
            val rawTokens = name.uppercase(Locale.ROOT)
                .split(NON_ALNUM_REGEX)
                .filter { it.isNotEmpty() }
            val core = tokenizeSeriesName(name).coreTokens
            if (core.isEmpty()) continue
            val isExplicitRpf9 = rawTokens.any { it == "RPF9" }
            val isExplicitRpf3 = rawTokens.any { it == "RPF3" }
            if (isExplicitRpf9 || core.any { it == "6" || it == "5" } || (!isExplicitRpf3 && core.any { it == "3" })) {
                continue
            }
            val isRpf3Base = isExplicitRpf3 || core.any { it == "4" }
            val isRpf3Expansion = rawTokens.any { it == "EP1" || it == "EP2" } || core.any { tok ->
                tok == "EPISODES" || tok.hashCode() in RPF3_EXPANSION_TOKEN_HASHES
            }
            if (isRpf3Base || isRpf3Expansion) {
                return SIBLING_FAMILY_RPF3
            }
        }
        return null
    }

    /**
     * Zero-IO UI-thread-safe station icon lookup: consults only already-scanned [scannedPacks] and
     * [packCache] in RAM (never triggering synchronous SAF directory scans on the Main thread).
     */
    fun resolveCachedStationIconUriForSeries(
        @Suppress("UNUSED_PARAMETER") context: Context,
        seriesName: String,
        stationName: String
    ): Uri? {
        if (seriesName.isBlank() || stationName.isBlank()) return null
        val pack = getCachedThemeForSeries(seriesName)
        val direct = pack?.let {
            resolveStationIconUri(it.stationIconUris, stationName)
                ?: resolveStationIconUri(it.stationOffIconUris, stationName)
        }
        if (direct != null) return direct

        val sourceFamily = resolveSiblingIconFamily(seriesName, pack?.matchAliases ?: emptyList())
            ?: return null
        val packs = scannedPacks ?: return null
        val siblingCandidates = packs
            .filter { candidate ->
                candidate !== pack &&
                    candidate.stationIconUris.isNotEmpty() &&
                    resolveSiblingIconFamily(candidate.seriesName, candidate.matchAliases) == sourceFamily
            }
            .sortedByDescending { it.stationIconUris.size }
        for (candidate in siblingCandidates) {
            val found = resolveStationIconUri(candidate.stationIconUris, stationName)
                ?: resolveStationIconUri(candidate.stationOffIconUris, stationName)
            if (found != null) return found
        }
        return null
    }

    fun resolveStationIconUriForSeries(context: Context, seriesName: String, stationName: String): Uri? {
        if (seriesName.isBlank() || stationName.isBlank()) return null
        val pack = findThemePackForIcons(context, seriesName)
        val direct = pack?.let {
            resolveStationIconUri(it.stationIconUris, stationName)
                ?: resolveStationIconUri(it.stationOffIconUris, stationName)
        }
        if (direct != null) return direct

        // Cross-pack icon fallback is strictly locked to sibling RPF3 base <-> expansion packs
        val sourceFamily = resolveSiblingIconFamily(seriesName, pack?.matchAliases ?: emptyList())
            ?: return null
        val packs = scannedPacks ?: return null
        val siblingCandidates = packs
            .filter { candidate ->
                candidate !== pack &&
                    candidate.stationIconUris.isNotEmpty() &&
                    resolveSiblingIconFamily(candidate.seriesName, candidate.matchAliases) == sourceFamily
            }
            .sortedByDescending { it.stationIconUris.size }
        for (candidate in siblingCandidates) {
            val found = resolveStationIconUri(candidate.stationIconUris, stationName)
                ?: resolveStationIconUri(candidate.stationOffIconUris, stationName)
            if (found != null) return found
        }
        return null
    }

    private fun findThemePackForSeriesInternal(
        context: Context,
        seriesName: String,
        libraryRootDoc: DocumentFile? = null
    ): DynamicThemePack? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val currentThemeUri = prefs.getString("dynamic_theme_uri", "") ?: ""
        val currentLibUri = prefs.getString("radio_folders_uri", "") ?: ""
        val combinedKey = "$currentThemeUri|$currentLibUri"
        if (combinedKey != lastThemeUriString) {
            invalidateCache(context)
            lastThemeUriString = combinedKey
        }

        synchronized(packCache) {
            packCache[seriesName]?.let { return it }
            if (scannedPacks != null && seriesName in negativePackCache) return null
        }

        val packs = scannedPacks ?: scanAllThemePacks(context, libraryRootDoc).also { scannedPacks = it }
        val matched = findBestThemeMatch(packs, seriesName)
        synchronized(packCache) {
            if (matched != null) {
                packCache[seriesName] = matched
            } else {
                negativePackCache.add(seriesName)
            }
        }
        return matched
    }

    fun scanAllThemePacks(
        context: Context,
        libraryRootDoc: DocumentFile?,
        forceRefresh: Boolean = false
    ): List<DynamicThemePack> = synchronized(scanLock) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val currentLibUri = prefs.getString("radio_folders_uri", "") ?: ""
        val currentThemeUri = prefs.getString("dynamic_theme_uri", "") ?: ""
        val combinedKey = "$currentThemeUri|$currentLibUri"

        if (!forceRefresh && scannedPacks != null && lastThemeUriString == combinedKey) {
            return scannedPacks!!
        }

        if (!forceRefresh) {
            val t0 = SystemClock.uptimeMillis()
            val manifest = readManifestCacheFromFile(manifestCacheFile(context), currentLibUri, currentThemeUri)
            if (manifest != null) {
                val hydrated = manifest.packs.map { fromManifestEntry(it) }
                synchronized(packCache) {
                    packCache.clear()
                    negativePackCache.clear()
                    for (pack in hydrated) {
                        packCache[pack.seriesName] = pack
                    }
                    scannedPacks = hydrated
                }
                lastThemeUriString = combinedKey
                lastScannedThemeUri = manifest.resolvedThemeRootUri
                resolvedThemeRootKey = combinedKey
                resolvedThemeRootUriCache = manifest.resolvedThemeRootUri
                GTRadioLogger.log(
                    "DynamicThemeManager: Manifest cache HIT — hydrated ${hydrated.size} theme pack(s) in ${SystemClock.uptimeMillis() - t0}ms (0 SAF calls)"
                )
                return hydrated
            }
        } else {
            invalidateDiskManifestCache(context)
            scannedPacks = null
            resolvedThemeRootUriCache = null
            resolvedThemeRootKey = null
            synchronized(packCache) {
                packCache.clear()
                negativePackCache.clear()
            }
        }

        val root = resolveDynamicThemeRoot(context, libraryRootDoc)
        val currentUriStr = root?.uri?.toString() ?: ""

        val results = ArrayList<DynamicThemePack>()
        if (root == null) {
            scannedPacks = results
            lastScannedThemeUri = currentUriStr
            lastThemeUriString = combinedKey
            writeManifestCacheToFile(
                manifestCacheFile(context),
                ManifestCacheData(
                    version = MANIFEST_CACHE_VERSION,
                    libraryRootUri = currentLibUri,
                    themeOverrideUri = currentThemeUri,
                    resolvedThemeRootUri = "",
                    packs = emptyList()
                )
            )
            return results
        }

        val seenNames = HashSet<String>()
        val children = runCatching { root.listSimpleFiles(context) }.getOrElse { emptyArray() }
        for (dir in children) {
            if (!dir.isDirectory) continue
            val dName = dir.name
            if (dName.startsWith(".") || dName.equals("HD Radio Icons", ignoreCase = true)) continue
            if (!seenNames.add(dName.uppercase())) continue
            val dirDoc = runCatching { DocumentFile.fromTreeUri(context, dir.uri) }.getOrNull() ?: continue
            loadSingleThemePack(context, dirDoc)?.let { pack ->
                results.add(pack)
                synchronized(packCache) {
                    packCache[pack.seriesName] = pack
                }
            }
        }
        scannedPacks = results
        lastScannedThemeUri = currentUriStr
        lastThemeUriString = combinedKey
        writeManifestCacheToFile(
            manifestCacheFile(context),
            ManifestCacheData(
                version = MANIFEST_CACHE_VERSION,
                libraryRootUri = currentLibUri,
                themeOverrideUri = currentThemeUri,
                resolvedThemeRootUri = currentUriStr,
                packs = results.map { toManifestEntry(it) }
            )
        )
        results
    }

    fun resolveDynamicThemeRoot(context: Context, libraryRootDoc: DocumentFile? = null): DocumentFile? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val customUri = prefs.getString("dynamic_theme_uri", "") ?: ""
        val libUriStr = prefs.getString("radio_folders_uri", "") ?: ""
        val combinedKey = "$customUri|$libUriStr"

        val cachedRootUri = resolvedThemeRootUriCache
        if (resolvedThemeRootKey == combinedKey && !cachedRootUri.isNullOrBlank()) {
            val cachedDoc = runCatching {
                val u = Uri.parse(cachedRootUri)
                if (u.scheme == "file") DocumentFile.fromFile(File(u.path ?: "")) else DocumentFile.fromTreeUri(context, u)
            }.getOrNull()
            if (cachedDoc != null) return cachedDoc
        }

        // 1. Explicit user override from "dynamic_theme_uri" (if set and still persisted/valid)
        if (customUri.isNotBlank()) {
            try {
                val doc = DocumentFile.fromTreeUri(context, Uri.parse(customUri))
                if (doc != null && doc.isDirectory && doc.canRead()) {
                    val dtChild = runCatching {
                        doc.listSimpleFiles(context).firstOrNull { it.isDirectory && it.name.equals("Dynamic Theme", ignoreCase = true) }
                            ?.let { DocumentFile.fromTreeUri(context, it.uri) }
                    }.getOrNull()
                    val resolved = dtChild ?: doc
                    resolvedThemeRootKey = combinedKey
                    resolvedThemeRootUriCache = resolved.uri.toString()
                    GTRadioLogger.log("DynamicThemeManager: Resolved root from user override dynamic_theme_uri: ${resolved.uri}")
                    return resolved
                }
            } catch (e: Exception) {
                GTRadioLogger.log("DynamicThemeManager: Failed to access custom dynamic_theme_uri", e)
            }
        }

        // 2. Auto-discover "Dynamic Theme" directly inside selected Library root (radio_folders_uri)
        val libDoc = libraryRootDoc ?: run {
            if (libUriStr.isNotBlank()) {
                try {
                    val d = DocumentFile.fromTreeUri(context, Uri.parse(libUriStr))
                    if (d != null && d.isDirectory && d.canRead()) d else null
                } catch (_: Exception) { null }
            } else null
        }
        if (libDoc != null) {
            val dtChild = runCatching {
                libDoc.listSimpleFiles(context).firstOrNull { it.isDirectory && it.name.equals("Dynamic Theme", ignoreCase = true) }
                    ?.let { DocumentFile.fromTreeUri(context, it.uri) }
            }.getOrNull()
            if (dtChild != null && dtChild.canRead()) {
                resolvedThemeRootKey = combinedKey
                resolvedThemeRootUriCache = dtChild.uri.toString()
                GTRadioLogger.log("DynamicThemeManager: Auto-discovered Dynamic Theme inside library root: ${dtChild.uri}")
                return dtChild
            }
        }

        // 3. Fallback to legacy /storage/emulated/0/GTRadio/Dynamic Theme only if readable
        val legacyPaths = listOf(
            "/storage/emulated/0/GTRadio/Dynamic Theme",
            "/sdcard/GTRadio/Dynamic Theme"
        )
        for (p in legacyPaths) {
            try {
                val f = File(p)
                if (f.exists() && f.isDirectory && f.canRead()) {
                    val doc = DocumentFile.fromFile(f)
                    resolvedThemeRootKey = combinedKey
                    resolvedThemeRootUriCache = doc.uri.toString()
                    GTRadioLogger.log("DynamicThemeManager: Resolved root from legacy filesystem path: $p")
                    return doc
                }
            } catch (_: Exception) {}
        }

        resolvedThemeRootKey = combinedKey
        resolvedThemeRootUriCache = ""
        return null
    }

    fun findDynamicThemeRoots(context: Context, libraryRootDoc: DocumentFile? = null): List<DocumentFile> {
        val root = resolveDynamicThemeRoot(context, libraryRootDoc)
        return if (root != null) listOf(root) else emptyList()
    }

    private fun isLogoImageFileName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        val hasImageExt = lower.endsWith(".png") || lower.endsWith(".jpg") ||
            lower.endsWith(".jpeg") || lower.endsWith(".webp") || lower.endsWith(".bmp")
        if (!hasImageExt) return false
        val stem = lower.substringBeforeLast('.')
        return stem == "logo" || stem == "series_logo" || stem == "group_logo" || stem.endsWith("_logo")
    }

    private fun loadSingleThemePack(context: Context, themeDir: DocumentFile): DynamicThemePack? {
        val folderName = themeDir.name ?: return null
        val simpleChildren = runCatching { themeDir.listSimpleFiles(context) }.getOrElse { emptyArray() }
        val jsonInfo = simpleChildren.firstOrNull { !it.isDirectory && it.name.equals("theme.json", ignoreCase = true) }
        val hasThemeJson = jsonInfo != null
        val hasIconSubdir = simpleChildren.any {
            it.isDirectory && (it.name.equals("icon", ignoreCase = true) || it.name.equals("icons", ignoreCase = true))
        }
        val hasRootLogo = simpleChildren.any { !it.isDirectory && isLogoImageFileName(it.name) }
        if (!hasThemeJson && !hasIconSubdir && !hasRootLogo) return null

        val jsonText = if (jsonInfo != null) {
            runCatching {
                context.contentResolver.openInputStream(jsonInfo.uri)?.bufferedReader()?.use { it.readText() } ?: ""
            }.getOrElse { "" }
        } else {
            ""
        }
        if (hasThemeJson && jsonText.isBlank()) return null

        val cleanJson = when {
            jsonText.isBlank() -> "{}"
            jsonText.trim().endsWith("}") -> jsonText
            else -> jsonText.trim() + "}"
        }
        val obj = try { JSONObject(cleanJson) } catch (_: Exception) { JSONObject() }

        val seriesName = obj.optString("seriesName", folderName)
        val headerTitle = obj.optString("headerTitle", "$folderName Radio")

        val matchAliases = ArrayList<String>()
        val aliasesArr = obj.optJSONArray("matchAliases") ?: obj.optJSONArray("match_aliases")
        if (aliasesArr != null) {
            for (i in 0 until aliasesArr.length()) {
                val alias = aliasesArr.optString(i, "").trim()
                if (alias.isNotBlank()) {
                    matchAliases.add(alias)
                }
            }
        }

        val bgIntervalSec = obj.optLong("backgroundIntervalSeconds", obj.optLong("backgroundIntervalSec", 8L)).coerceAtLeast(2L)
        val bgFadeMs = obj.optLong("backgroundFadeMs", obj.optLong("crossfadeDurationMs", 1000L)).coerceAtLeast(150L)

        val headerFontName = optStringAny(obj, "", "headerFont", "headerFontFile")
        val bodyFontName = optStringAny(obj, "", "bodyFont", "uiFontFile")

        val headerColorHex = obj.optString("headerColor", obj.optString("headerTextColor", "#D0E2F2"))
        val labelColorHex = obj.optString("labelColor", obj.optString("labelTextColor", "#6E849B"))
        val activeColorHex = obj.optString("activeTextColor", obj.optString("valueTextColor", "#B8CFE6"))
        val volColorHex = obj.optString("volumeBarColor", obj.optString("volumeActiveColor", "#B8CFE6"))

        val headerColor = parseColorSafe(headerColorHex, Color.parseColor("#D0E2F2"))
        val labelColor = parseColorSafe(labelColorHex, Color.parseColor("#6E849B"))
        val activeTextColor = parseColorSafe(activeColorHex, Color.parseColor("#B8CFE6"))
        val volumeBarColor = parseColorSafe(volColorHex, Color.parseColor("#B8CFE6"))

        val metadataFontName = optStringAny(obj, "", "metadataFont", "centerMetadataFont")
        val bleedStatusBar = optBooleanAny(obj, true, "bleedStatusBar", "bleed_status_bar", "hide_top_inset")
        val accentColorHex = optStringAny(obj, "", "accentColor", "accent_color")
        val accentColor = if (accentColorHex.isNotBlank()) parseColorSafe(accentColorHex, volumeBarColor) else volumeBarColor
        val metadataStrokeHex = optStringAny(obj, "", "metadataStrokeColor", "metadata_stroke_color")
        val metadataStrokeColor = if (metadataStrokeHex.isNotBlank()) parseColorSafe(metadataStrokeHex, Color.BLACK) else Color.BLACK
        val metadataStrokeWidthDp = optFloatAny(obj, 0f, "metadataStrokeWidthDp", "metadata_stroke_width_dp").coerceAtLeast(0f)
        val autoArcAbove = optIntAny(obj, 18, "autoArcAbove", "auto_arc_above").coerceAtLeast(1)
        val showSettingsPanel = optBooleanAny(obj, false, "showSettingsPanel", "show_settings_panel")
        val hideArtOnNonSong = optBooleanAny(obj, false, "hideArtOnNonSong", "hide_art_on_non_song")

        val portraitBgs = ArrayList<Uri>()
        val landscapeBgs = ArrayList<Uri>()
        val onIcons = HashMap<String, Uri>()
        val offIcons = HashMap<String, Uri>()
        val noiseUris = ArrayList<Uri>()
        val clickUris = ArrayList<Uri>()
        val configuredLogoFile = optStringAny(
            obj,
            "",
            "logo",
            "groupLogo",
            "seriesLogo",
            "logoFile",
            "group_logo",
            "series_logo"
        ).trim().replace('\\', '/').trimStart('/')
        var groupLogoUri: Uri? = null
        var headerTf: Typeface? = null
        var bodyTf: Typeface? = null
        var metadataTf: Typeface? = null
        var headerFontPath: String? = null
        var bodyFontPath: String? = null
        var metadataFontPath: String? = null

        if (configuredLogoFile.isNotEmpty() && !configuredLogoFile.contains('/')) {
            groupLogoUri = simpleChildren.firstOrNull {
                !it.isDirectory && it.name.equals(configuredLogoFile, ignoreCase = true)
            }?.uri
        }
        if (groupLogoUri == null) {
            groupLogoUri = simpleChildren.firstOrNull {
                !it.isDirectory && isLogoImageFileName(it.name) && it.name.lowercase(Locale.ROOT).startsWith("logo.")
            }?.uri
                ?: simpleChildren.firstOrNull {
                    !it.isDirectory && isLogoImageFileName(it.name) && it.name.lowercase(Locale.ROOT).startsWith("series_logo.")
                }?.uri
                ?: simpleChildren.firstOrNull {
                    !it.isDirectory && isLogoImageFileName(it.name)
                }?.uri
        }

        val subDirs = simpleChildren.filter { it.isDirectory }
        for (sub in subDirs) {
            val subDoc = runCatching { DocumentFile.fromTreeUri(context, sub.uri) }.getOrNull() ?: continue
            val subChildren = runCatching { subDoc.listSimpleFiles(context) }.getOrElse { emptyArray() }
            when (sub.name.lowercase()) {
                "background", "backgrounds" -> {
                    for (bgSub in subChildren.filter { it.isDirectory }) {
                        val bgSubDoc = runCatching { DocumentFile.fromTreeUri(context, bgSub.uri) }.getOrNull() ?: continue
                        val bgFiles = runCatching { bgSubDoc.listSimpleFiles(context) }.getOrElse { emptyArray() }
                        when (bgSub.name.lowercase()) {
                            "portrait", "potrait" -> {
                                bgFiles
                                    .filter { !it.isDirectory && !it.name.startsWith(".") }
                                    .sortedBy { it.name.lowercase() }
                                    .forEach { portraitBgs.add(it.uri) }
                            }
                            "landscape" -> {
                                bgFiles
                                    .filter { !it.isDirectory && !it.name.startsWith(".") }
                                    .sortedBy { it.name.lowercase() }
                                    .forEach { landscapeBgs.add(it.uri) }
                            }
                        }
                    }
                }
                "icon", "icons" -> {
                    // 1. Check flat icons in icon/ (and optional icon/logo.* / icon/series_logo.* for GroupList)
                    for (ic in subChildren.filter { !it.isDirectory && !it.name.startsWith(".") }) {
                        if (groupLogoUri == null) {
                            val expectedInSub = configuredLogoFile.substringAfterLast('/', "")
                            if ((expectedInSub.isNotEmpty() && ic.name.equals(expectedInSub, ignoreCase = true)) ||
                                isLogoImageFileName(ic.name)
                            ) {
                                groupLogoUri = ic.uri
                            }
                        }
                        if (isLogoImageFileName(ic.name)) continue
                        val key = normalizeStationKey(ic.name)
                        onIcons[key] = ic.uri
                    }
                    // 2. Check icon/on and icon/off subdirectories
                    for (icSub in subChildren.filter { it.isDirectory }) {
                        val subLower = icSub.name.lowercase()
                        val icSubDoc = runCatching { DocumentFile.fromTreeUri(context, icSub.uri) }.getOrNull() ?: continue
                        val icFiles = runCatching { icSubDoc.listSimpleFiles(context) }.getOrElse { emptyArray() }
                        if (subLower == "on") {
                            for (ic in icFiles.filter { !it.isDirectory && !it.name.startsWith(".") }) {
                                onIcons[normalizeStationKey(ic.name)] = ic.uri
                            }
                        } else if (subLower == "off") {
                            for (ic in icFiles.filter { !it.isDirectory && !it.name.startsWith(".") }) {
                                offIcons[normalizeStationKey(ic.name)] = ic.uri
                            }
                        }
                    }
                }
                "font", "fonts" -> {
                    val fontCacheDir = File(context.cacheDir, "theme_fonts_${folderName.hashCode()}").apply { mkdirs() }
                    val fontFiles = subChildren.filter {
                        val fLower = it.name.lowercase()
                        !it.isDirectory && (fLower.endsWith(".ttf") || fLower.endsWith(".otf"))
                    }
                    for (ff in fontFiles) {
                        val cachedFile = copyUriToCache(context, ff.uri, File(fontCacheDir, ff.name)) ?: continue
                        try {
                            val tf = Typeface.createFromFile(cachedFile)
                            val fLower = ff.name.lowercase()
                            val matchesHeader = if (headerFontName.isNotBlank()) {
                                ff.name.equals(headerFontName, ignoreCase = true)
                            } else {
                                fLower.contains("diploma") || (fLower.contains("din") && fLower.contains("g.ttf")) || fLower.contains("pricedown")
                            }
                            if (matchesHeader && headerTf == null) {
                                headerTf = tf
                                headerFontPath = cachedFile.absolutePath
                            }
                            val matchesBody = if (bodyFontName.isNotBlank()) {
                                ff.name.equals(bodyFontName, ignoreCase = true)
                            } else {
                                fLower.contains("bankgothic") || fLower == "din1451alt.ttf"
                            }
                            if (matchesBody && bodyTf == null) {
                                bodyTf = tf
                                bodyFontPath = cachedFile.absolutePath
                            }
                            if (metadataFontName.isNotBlank() && ff.name.equals(metadataFontName, ignoreCase = true)) {
                                metadataTf = tf
                                metadataFontPath = cachedFile.absolutePath
                            }
                        } catch (_: Exception) {}
                    }
                    if (headerTf == null && bodyTf != null) {
                        headerTf = bodyTf
                        headerFontPath = bodyFontPath
                    }
                    if (bodyTf == null && headerTf != null) {
                        bodyTf = headerTf
                        bodyFontPath = headerFontPath
                    }
                    if (metadataTf == null) {
                        metadataTf = bodyTf
                        metadataFontPath = bodyFontPath
                    }
                }
                "sounds", "sound" -> {
                    subChildren
                        .filter { !it.isDirectory && !it.name.startsWith(".") }
                        .sortedBy { it.name.lowercase() }
                        .forEach { snd ->
                            val sLower = snd.name.lowercase()
                            if (sLower.endsWith(".wav") || sLower.endsWith(".ogg") || sLower.endsWith(".mp3")) {
                                clickUris.add(snd.uri)
                            }
                            if (sLower.contains("noise") || sLower.contains("static") || sLower.endsWith(".wav") || sLower.endsWith(".mp3") || sLower.endsWith(".ogg")) {
                                noiseUris.add(snd.uri)
                            }
                        }
                }
            }
        }

        if (onIcons.isEmpty() && offIcons.isNotEmpty()) {
            onIcons.putAll(offIcons)
        }
        if (!hasThemeJson && onIcons.isEmpty() && offIcons.isEmpty() && groupLogoUri == null) {
            return null
        }

        val layoutStyle = optStringAny(
            obj,
            if (offIcons.isNotEmpty()) "strip" else "grid",
            "layoutStyle",
            "layout_style"
        )
        val defaultSfxMode = if (
            layoutStyle.equals("wheel", ignoreCase = true) ||
            layoutStyle.equals("wheel_arc", ignoreCase = true)
        ) {
            "click"
        } else {
            "tuning_noise"
        }
        val rawSfxMode = optStringAny(obj, defaultSfxMode, "sfxMode", "sfx_mode").lowercase().trim()
        val sfxMode = when (rawSfxMode) {
            "tuning_noise", "click", "none" -> rawSfxMode
            else -> defaultSfxMode
        }

        GTRadioLogger.log("DynamicThemeManager: Loaded theme pack '$seriesName' (style=$layoutStyle, sfx=$sfxMode, bleed=$bleedStatusBar, onIcons=${onIcons.size}, offIcons=${offIcons.size}, bgP=${portraitBgs.size}, sounds=${noiseUris.size})")

        return DynamicThemePack(
            seriesName = seriesName,
            headerTitle = headerTitle,
            bgIntervalMs = bgIntervalSec * 1000L,
            bgFadeMs = bgFadeMs,
            headerColor = headerColor,
            labelColor = labelColor,
            activeTextColor = activeTextColor,
            volumeBarColor = volumeBarColor,
            headerTypeface = headerTf,
            bodyTypeface = bodyTf,
            portraitBgUris = portraitBgs,
            landscapeBgUris = landscapeBgs,
            groupLogoUri = groupLogoUri,
            stationIconUris = onIcons,
            stationOffIconUris = offIcons,
            noiseSoundUris = noiseUris,
            layoutStyle = layoutStyle,
            hasThemeJson = hasThemeJson,
            bleedStatusBar = bleedStatusBar,
            accentColor = accentColor,
            metadataTypeface = metadataTf,
            metadataStrokeColor = metadataStrokeColor,
            metadataStrokeWidthDp = metadataStrokeWidthDp,
            sfxMode = sfxMode,
            clickSoundUris = clickUris,
            autoArcAbove = autoArcAbove,
            showSettingsPanel = showSettingsPanel,
            hideArtOnNonSong = hideArtOnNonSong,
            matchAliases = matchAliases,
            headerFontPath = headerFontPath,
            bodyFontPath = bodyFontPath,
            metadataFontPath = metadataFontPath
        )
    }

    fun invalidateBitmapUri(uri: Uri?) {
        if (uri == null) return
        val prefix = "${uri}_"
        synchronized(iconCache) {
            val snap = iconCache.snapshot()
            for (k in snap.keys) {
                if (k.startsWith(prefix)) {
                    iconCache.remove(k)
                }
            }
        }
    }

    fun getCachedBitmap(uri: Uri?, maxDim: Int = 512): Bitmap? {
        if (uri == null) return null
        val key = "${uri}_$maxDim"
        synchronized(iconCache) {
            iconCache.get(key)?.let { if (!it.isRecycled) return it }
        }
        return null
    }

    suspend fun loadBitmapAsync(context: Context, uri: Uri?, maxDim: Int = 512): Bitmap? {
        if (uri == null) return null
        getCachedBitmap(uri, maxDim)?.let { return it }
        return withContext(Dispatchers.IO) {
            loadBitmap(context, uri, maxDim)
        }
    }

    fun loadBitmap(context: Context, uri: Uri?, maxDim: Int = 1080): Bitmap? {
        if (uri == null) return null
        val key = "${uri}_$maxDim"
        synchronized(iconCache) {
            iconCache.get(key)?.let { if (!it.isRecycled) return it }
        }
        return try {
            val bytes = if (uri.scheme.equals("file", ignoreCase = true)) {
                val f = File(uri.path ?: return null)
                if (!f.isFile) return null
                f.readBytes()
            } else {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            // Decode Bounds Guard: reject corrupted or non-image files cleanly
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return null
            }
            var sample = 1
            if (maxDim > 0) {
                while (bounds.outWidth / sample > maxDim * 2 || bounds.outHeight / sample > maxDim * 2) {
                    sample *= 2
                }
            }
            var bmp: Bitmap? = null
            var curSample = sample
            while (bmp == null && curSample <= 16) {
                try {
                    val opts = BitmapFactory.Options().apply { inSampleSize = curSample }
                    bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                    break
                } catch (_: OutOfMemoryError) {
                    curSample *= 2
                }
            }
            if (bmp != null) {
                synchronized(iconCache) {
                    iconCache.put(key, bmp)
                }
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun loadDownsampledBackground(
        context: Context,
        uri: Uri?,
        reqWidth: Int,
        reqHeight: Int
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (uri == null) return@withContext null
        val cacheKey = "${uri}_${reqWidth}x${reqHeight}"
        getCachedWallpaper(cacheKey)?.let { return@withContext it }

        try {
            // Pass 1: Decode image dimensions only
            val options = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            }

            val rawWidth = options.outWidth
            val rawHeight = options.outHeight
            if (rawWidth <= 0 || rawHeight <= 0) return@withContext null

            // Power-of-2 inSampleSize calculation
            var inSampleSize = 1
            while ((rawWidth / (inSampleSize * 2)) >= reqWidth && (rawHeight / (inSampleSize * 2)) >= reqHeight) {
                inSampleSize *= 2
            }

            // Pass 2: Decode downsampled with RGB_565 config for opaque wallpaper efficiency
            val decodeOptions = BitmapFactory.Options().apply {
                this.inSampleSize = inSampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
                inDither = true
            }
            val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            }

            if (bitmap != null) {
                putCachedWallpaper(cacheKey, bitmap)
            }
            bitmap
        } catch (e: Exception) {
            GTRadioLogger.log("DynamicThemeManager: Error loading wallpaper from $uri", e)
            null
        }
    }

    private val tuneGeneration = AtomicInteger(0)
    @Volatile private var isPlayingNoise = false
    private var noisePlayer: MediaPlayer? = null
    private var tuningStartTime = 0L
    private var noiseWatchdogRunnable: Runnable? = null
    private const val SAFETY_LOOP_CAP_MS = 6500L
    private const val WATCHDOG_MAX_MS = 7000L

    fun getBitmap(context: Context, uri: Uri?, maxDim: Int = 1080): Bitmap? = loadBitmap(context, uri, maxDim)

    fun isPlayingTuningNoise(): Boolean = isPlayingNoise

    fun stopTuningNoise(trigger: String = "stopped") {
        tuneGeneration.incrementAndGet()
        stopTuningNoiseInternal(trigger)
    }

    private fun stopTuningNoiseInternal(trigger: String) {
        val durationMs = if (tuningStartTime > 0L) SystemClock.uptimeMillis() - tuningStartTime else 0L
        if (noisePlayer != null || isPlayingNoise) {
            GTRadioLogger.logVerbose("TUNE") {
                "Stopped tuning static noise: trigger='$trigger', duration=${durationMs}ms"
            }
        }
        tuningStartTime = 0L
        isPlayingNoise = false
        noiseWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        noiseWatchdogRunnable = null
        val mp = noisePlayer
        noisePlayer = null
        if (mp != null) {
            try {
                mp.stop()
            } catch (_: Exception) {}
            try {
                mp.release()
            } catch (_: Exception) {}
        }
    }

    fun playTuningNoiseUntilReady(
        context: Context,
        pack: DynamicThemePack,
        isRadioReady: () -> Boolean,
        onComplete: () -> Unit
    ) {
        val myGen = tuneGeneration.incrementAndGet()
        stopTuningNoiseInternal("new_tune_request")

        if (!pack.sfxMode.equals("tuning_noise", ignoreCase = true) ||
            pack.noiseSoundUris.isEmpty() ||
            !pack.hasThemeJson ||
            !isDynamicThemeEnabled(context)
        ) {
            onComplete()
            return
        }

        val chosenUri = pack.noiseSoundUris[rng.nextInt(pack.noiseSoundUris.size)]
        val startTime = SystemClock.uptimeMillis()
        tuningStartTime = startTime
        isPlayingNoise = true
        var loopCount = 0

        GTRadioLogger.logVerbose("TUNE") {
            "Starting tuning static noise [gen=$myGen] for pack '${pack.seriesName}', chosen URI: $chosenUri"
        }

        val mp = MediaPlayer()
        noisePlayer = mp

        // Safety watchdog runnable (7000L ms max)
        val watchdogRunnable = Runnable {
            if (myGen == tuneGeneration.get()) {
                val elapsed = SystemClock.uptimeMillis() - startTime
                GTRadioLogger.log("[TUNE] Safety watchdog triggered after ${elapsed}ms (loops=$loopCount). Forcing completion.")
                stopTuningNoiseInternal("safety_watchdog")
                mainHandler.post { onComplete() }
            }
        }
        noiseWatchdogRunnable = watchdogRunnable
        mainHandler.postDelayed(watchdogRunnable, WATCHDOG_MAX_MS)

        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            mp.setDataSource(context, chosenUri)
            mp.isLooping = false
            mp.setVolume(0.85f, 0.85f)

            mp.setOnPreparedListener { player ->
                if (myGen != tuneGeneration.get()) {
                    try { player.release() } catch (_: Exception) {}
                    return@setOnPreparedListener
                }
                try {
                    player.start()
                } catch (e: Exception) {
                    GTRadioLogger.log("[TUNE] MediaPlayer start failed", e)
                    stopTuningNoiseInternal("start_error")
                    mainHandler.post { onComplete() }
                }
            }

            mp.setOnCompletionListener { player ->
                if (myGen != tuneGeneration.get()) {
                    try { player.release() } catch (_: Exception) {}
                    return@setOnCompletionListener
                }
                val totalElapsed = SystemClock.uptimeMillis() - startTime
                val ready = isRadioReady()
                val safetyExceeded = totalElapsed >= SAFETY_LOOP_CAP_MS

                if (ready || safetyExceeded) {
                    val reason = if (safetyExceeded && !ready) "safety_timeout" else "clip_finished_ready"
                    GTRadioLogger.log("[TUNE] Tuning static completed: reason='$reason', elapsed=${totalElapsed}ms, loops=$loopCount")
                    stopTuningNoiseInternal(reason)
                    mainHandler.post { onComplete() }
                } else {
                    // Station not ready yet -> loop another pass
                    loopCount++
                    GTRadioLogger.log("[TUNE] Tuning static loop #$loopCount: radio not ready yet (${totalElapsed}ms elapsed), looping...")
                    try {
                        player.seekTo(0)
                        player.start()
                    } catch (e: Exception) {
                        GTRadioLogger.log("[TUNE] MediaPlayer loop restart failed", e)
                        stopTuningNoiseInternal("loop_restart_error")
                        mainHandler.post { onComplete() }
                    }
                }
            }

            mp.setOnErrorListener { player, what, extra ->
                GTRadioLogger.log("[TUNE] MediaPlayer error: what=$what, extra=$extra (gen=$myGen)")
                if (myGen == tuneGeneration.get()) {
                    stopTuningNoiseInternal("media_player_error")
                    mainHandler.post { onComplete() }
                } else {
                    try { player.release() } catch (_: Exception) {}
                }
                true
            }

            mp.prepareAsync()
        } catch (e: Exception) {
            GTRadioLogger.log("[TUNE] MediaPlayer setup failed", e)
            stopTuningNoiseInternal("setup_exception")
            onComplete()
        }
    }

    private val clickLock = Any()
    private val clickIoExecutor = Executors.newSingleThreadExecutor()
    private var clickSoundPool: SoundPool? = null
    private var loadingClickUri: Uri? = null
    private var loadedClickUri: Uri? = null
    private var loadedClickSoundId: Int = 0
    @Volatile private var clickSoundReady: Boolean = false
    @Volatile private var pendingClickPlay: Boolean = false

    fun preloadClickSound(context: Context, pack: DynamicThemePack?) {
        preloadClickSoundInternal(context.applicationContext, pack, playWhenLoaded = false)
    }

    fun playClickSound(context: Context, pack: DynamicThemePack?) {
        val appCtx = context.applicationContext
        if (pack == null ||
            !pack.sfxMode.equals("click", ignoreCase = true) ||
            pack.clickSoundUris.isEmpty() ||
            !isDynamicThemeEnabled(appCtx)
        ) {
            return
        }
        val targetUri = pack.clickSoundUris.first()
        var poolToPlay: SoundPool? = null
        var soundIdToPlay = 0
        var needPreload = false
        synchronized(clickLock) {
            val pool = clickSoundPool
            if (pool != null && loadedClickUri == targetUri) {
                if (clickSoundReady && loadedClickSoundId != 0) {
                    poolToPlay = pool
                    soundIdToPlay = loadedClickSoundId
                } else {
                    pendingClickPlay = true
                }
            } else if (loadingClickUri == targetUri) {
                pendingClickPlay = true
            } else {
                needPreload = true
            }
        }
        if (poolToPlay != null && soundIdToPlay != 0) {
            poolToPlay?.play(soundIdToPlay, 0.9f, 0.9f, 1, 0, 1.0f)
            return
        }
        if (needPreload) {
            preloadClickSoundInternal(appCtx, pack, playWhenLoaded = true)
        }
    }

    fun releaseClickSound() {
        val oldPool: SoundPool?
        synchronized(clickLock) {
            oldPool = clickSoundPool
            clickSoundPool = null
            loadingClickUri = null
            loadedClickUri = null
            loadedClickSoundId = 0
            clickSoundReady = false
            pendingClickPlay = false
        }
        oldPool?.let { runCatching { it.release() } }
    }

    private fun preloadClickSoundInternal(appCtx: Context, pack: DynamicThemePack?, playWhenLoaded: Boolean) {
        if (pack == null ||
            !pack.sfxMode.equals("click", ignoreCase = true) ||
            pack.clickSoundUris.isEmpty() ||
            !isDynamicThemeEnabled(appCtx)
        ) {
            return
        }
        val targetUri = pack.clickSoundUris.first()
        synchronized(clickLock) {
            val existing = clickSoundPool
            if (existing != null && loadedClickUri == targetUri) {
                if (playWhenLoaded) {
                    if (clickSoundReady && loadedClickSoundId != 0) {
                        existing.play(loadedClickSoundId, 0.9f, 0.9f, 1, 0, 1.0f)
                    } else {
                        pendingClickPlay = true
                    }
                }
                return
            }
            if (loadingClickUri == targetUri) {
                if (playWhenLoaded) {
                    pendingClickPlay = true
                }
                return
            }
            loadingClickUri = targetUri
            pendingClickPlay = playWhenLoaded
        }

        clickIoExecutor.execute {
            try {
                val ext = resolveClickExtension(appCtx, targetUri)
                val cacheDir = File(appCtx.cacheDir, "theme_click_sfx").apply { mkdirs() }
                val destFile = File(cacheDir, "click_${targetUri.toString().hashCode()}$ext")
                val cached = copyUriToCache(appCtx, targetUri, destFile)
                if (cached == null) {
                    synchronized(clickLock) {
                        if (loadingClickUri == targetUri) {
                            loadingClickUri = null
                            pendingClickPlay = false
                        }
                    }
                    return@execute
                }

                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                val newPool = SoundPool.Builder()
                    .setMaxStreams(3)
                    .setAudioAttributes(attrs)
                    .build()

                newPool.setOnLoadCompleteListener { sp, sampleId, status ->
                    if (status != 0) return@setOnLoadCompleteListener
                    var playNow = false
                    synchronized(clickLock) {
                        if (clickSoundPool === sp && loadedClickSoundId == sampleId) {
                            clickSoundReady = true
                            playNow = pendingClickPlay
                            pendingClickPlay = false
                        }
                    }
                    if (playNow) {
                        sp.play(sampleId, 0.9f, 0.9f, 1, 0, 1.0f)
                    }
                }

                var oldPool: SoundPool? = null
                var sampleId = 0
                var shouldAbort = false
                synchronized(clickLock) {
                    if (loadingClickUri != targetUri) {
                        shouldAbort = true
                    } else {
                        oldPool = clickSoundPool
                        clickSoundPool = newPool
                        loadedClickUri = targetUri
                        loadingClickUri = null
                        clickSoundReady = false
                        sampleId = newPool.load(cached.absolutePath, 1)
                        loadedClickSoundId = sampleId
                    }
                }
                if (shouldAbort || sampleId == 0) {
                    runCatching { newPool.release() }
                    if (!shouldAbort && sampleId == 0) {
                        synchronized(clickLock) {
                            if (clickSoundPool === newPool) {
                                clickSoundPool = null
                                loadedClickUri = null
                                loadedClickSoundId = 0
                                clickSoundReady = false
                                pendingClickPlay = false
                            }
                        }
                    }
                }
                oldPool?.let { runCatching { it.release() } }
            } catch (e: Exception) {
                synchronized(clickLock) {
                    if (loadingClickUri == targetUri) {
                        loadingClickUri = null
                        pendingClickPlay = false
                    }
                }
                GTRadioLogger.log("DynamicThemeManager: Failed loading click SFX", e)
            }
        }
    }

    private fun resolveClickExtension(context: Context, uri: Uri): String {
        val candidate = (DocumentFile.fromSingleUri(context, uri)?.name ?: uri.lastPathSegment ?: "").lowercase()
        return when {
            candidate.endsWith(".ogg") -> ".ogg"
            candidate.endsWith(".mp3") -> ".mp3"
            else -> ".wav"
        }
    }

    private fun copyUriToCache(context: Context, uri: Uri, dest: File): File? {
        if (dest.exists() && dest.length() > 0L) return dest
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { out -> input.copyTo(out) }
            }
            if (dest.exists() && dest.length() > 0L) dest else null
        } catch (_: Exception) {
            null
        }
    }

    private fun optStringAny(obj: JSONObject, defaultValue: String, vararg keys: String): String {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val value = obj.optString(k, "")
                if (value.isNotBlank()) return value
            }
        }
        return defaultValue
    }

    private fun optBooleanAny(obj: JSONObject, defaultValue: Boolean, vararg keys: String): Boolean {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                return obj.optBoolean(k, defaultValue)
            }
        }
        return defaultValue
    }

    private fun optIntAny(obj: JSONObject, defaultValue: Int, vararg keys: String): Int {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                return obj.optInt(k, defaultValue)
            }
        }
        return defaultValue
    }

    private fun optFloatAny(obj: JSONObject, defaultValue: Float, vararg keys: String): Float {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                return obj.optDouble(k, defaultValue.toDouble()).toFloat()
            }
        }
        return defaultValue
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int {
        return try { Color.parseColor(hex.trim()) } catch (_: Exception) { fallback }
    }
}
