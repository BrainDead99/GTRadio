package com.sc.gtradio.media.core

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.sc.gtradio.common.FileUtils.listSimpleFiles
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.common.SimpleFileInfo
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

data class RadioConfKeySpec(
    val key: String,
    val displayName: String
)

data class RadioConfData(
    val seriesId: String,
    val displayName: String = "",
    val seriesLogo: String = "",
    val iconFolder: String = RadioConfIni.DEFAULT_ICON_FOLDER,
    val icons: Map<String, String> = emptyMap()
)

sealed class RadioConfParseResult {
    data class Valid(
        val data: RadioConfData,
        val healedFromSeriesId: String? = null
    ) : RadioConfParseResult()
    data class SeriesIdMismatch(val expectedSeriesId: String, val actualSeriesId: String) : RadioConfParseResult()
    object Invalid : RadioConfParseResult()
}

/**
 * Per-series `radioconf.ini` parser, line-preserving updater, strict validator, and SAF helper.
 *
 * Keeps user edits, inline `;` comments, and formatting intact across rescans and in-app edits,
 * strictly verifies `series_id` against the binary audio fingerprint so icons never leak across
 * series, enforces a strict image extension allowlist (`.png`, `.jpg`, `.jpeg`, `.bmp`), and
 * degrades gracefully on read-only storage.
 */
object RadioConfIni {

    const val FILE_NAME = "radioconf.ini"
    const val DEFAULT_ICON_FOLDER = "icons"
    const val NOMEDIA_FILE_NAME = ".nomedia"
    const val MIME_OCTET_STREAM = "application/octet-stream"

    val ALLOWED_IMAGE_EXTENSIONS: Set<String> = setOf("png", "jpg", "jpeg", "bmp")
    val ALLOWED_PICKER_MIME_TYPES: Array<String> = arrayOf("image/png", "image/jpeg", "image/bmp")

    const val HIGH_RES_HINT_THRESHOLD_PX = 1024

    // Custom session command contract for live zero-rescan customization updates
    const val ACTION_UPDATE_SERIES_CONFIG = "com.sc.gtradio.ACTION_UPDATE_SERIES_CONFIG"
    const val EXTRA_GROUP_ID = "radioconf_group_id"
    const val EXTRA_SERIES_ID = "radioconf_series_id"
    const val EXTRA_SERIES_FOLDER_URI = "radioconf_series_folder_uri"
    const val EXTRA_RADIOCONF_URI = "radioconf_file_uri"
    const val EXTRA_ICON_FOLDER = "radioconf_icon_folder"
    const val EXTRA_BASE_DISPLAY_NAME = "radioconf_base_display_name"
    const val EXTRA_CUSTOM_DISPLAY_NAME = "radioconf_custom_display_name"
    const val EXTRA_UPDATE_DISPLAY_NAME = "radioconf_update_display_name"
    const val EXTRA_SERIES_LOGO_URI = "radioconf_series_logo_uri"
    const val EXTRA_UPDATE_SERIES_LOGO = "radioconf_update_series_logo"
    const val EXTRA_ENTRY_KEY = "radioconf_entry_key"
    const val EXTRA_ENTRY_ICON_URI = "radioconf_entry_icon_uri"
    const val EXTRA_UPDATE_ENTRY_ICON = "radioconf_update_entry_icon"
    const val EXTRA_BATCH_ICON_KEYS = "radioconf_batch_icon_keys"
    const val EXTRA_BATCH_ICON_URIS = "radioconf_batch_icon_uris"

    private val NON_KEY_CHARS_REGEX = Regex("[^a-z0-9_]+")
    private val MULTI_UNDERSCORE_REGEX = Regex("_+")
    private val UNSAFE_FILENAME_CHARS_REGEX = Regex("[^A-Za-z0-9._\\- ]+")

    /**
     * Maps internal Gen1 detector `gameCode` (`2` = `.wav`, `1` = `.adf`, `3` = `.at3` sub-era 3,
     * `4` = `.at3` sub-era 4) to the canonical Gen1 sub-era `series_id`.
     */
    fun gen1SeriesIdFromGameCode(gameCode: Int): String = when (gameCode) {
        2 -> "gen1_1"
        1 -> "gen1_2"
        3 -> "gen1_3"
        4 -> "gen1_4"
        else -> "gen1_1"
    }

    /**
     * Maps a series' binary-fingerprinted sub-era/format/generation to its canonical `series_id`.
     */
    fun canonicalSeriesId(
        seriesSubEra: String? = null,
        formatType: String? = null,
        generation: Int = 0,
        gen1GameCode: Int = 0
    ): String {
        val sub = seriesSubEra?.trim()?.lowercase(Locale.ROOT).orEmpty()
        when (sub) {
            "gen1_1", "gen1_2", "gen1_3", "gen1_4",
            "gen2",
            "gen3_rpf3", "gen3_eflc", "gen3_rpf7",
            "gen4_rpf9" -> return sub
            "gen3_rpf3_exp" -> return "gen3_eflc"
        }
        val fmt = formatType?.trim()?.uppercase(Locale.ROOT).orEmpty()
        return when {
            fmt == "GEN1_RAW" -> gen1SeriesIdFromGameCode(gen1GameCode)
            fmt == "GEN2_RAW" -> "gen2"
            fmt == "RPF3" -> "gen3_rpf3"
            fmt == "RPF7" -> "gen3_rpf7"
            fmt == "RPF9" -> "gen4_rpf9"
            generation == 1 -> gen1SeriesIdFromGameCode(gen1GameCode)
            generation == 2 -> "gen2"
            generation == 3 -> "gen3_rpf3"
            generation == 4 -> "gen4_rpf9"
            else -> "gen_custom"
        }
    }

    /**
     * Returns `true` when an existing `radioconf.ini` stamped with `gen1_1` resides inside a
     * fingerprinted `gen1_2`, `gen1_3`, or `gen1_4` folder and is eligible for safe one-time
     * in-place `series_id` self-healing without losing user customizations.
     */
    fun isGen1SelfHealEligible(expectedSeriesId: String, storedSeriesId: String?): Boolean {
        val exp = canonicalSeriesId(seriesSubEra = expectedSeriesId).trim().lowercase(Locale.ROOT)
        val stored = storedSeriesId?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return stored == "gen1_1" && (exp == "gen1_2" || exp == "gen1_3" || exp == "gen1_4")
    }

    /**
     * Line-preserving in-place update of `[series] -> series_id` used for safe Gen1 sub-era
     * self-healing while preserving all comments, `display_name`, `series_logo`, and `[icons]`.
     */
    fun updateSeriesIdInPlace(existingText: String, newSeriesId: String): String {
        val canonical = canonicalSeriesId(seriesSubEra = newSeriesId)
        return upsertKeyInSection(
            text = existingText,
            targetSection = "series",
            rawKey = "series_id",
            newValue = canonical,
            inlineCommentIfNew = ""
        )
    }

    /**
     * Checks whether a stored `series_id` in `radioconf.ini` matches the folder's fingerprinted
     * `expectedSeriesId` (case-insensitive, with canonical alias normalization).
     */
    fun doesSeriesIdMatch(expectedSeriesId: String, storedSeriesId: String?): Boolean {
        val exp = canonicalSeriesId(seriesSubEra = expectedSeriesId).trim().lowercase(Locale.ROOT)
        val rawStored = storedSeriesId?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (exp.isEmpty() || rawStored.isEmpty()) return false
        val normStored = when (rawStored) {
            "gen3_rpf3_exp" -> "gen3_eflc"
            else -> rawStored
        }
        return exp == normStored
    }

    /**
     * Converts any station, talk show, or podcast identifier/name into a stable lowercase INI key.
     */
    fun normalizeEntryKey(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val base = raw.trim().lowercase(Locale.ROOT)
            .removeSuffix(".rpf")
            .removeSuffix(".awc")
            .removeSuffix(".adf")
            .removeSuffix(".mp3")
            .removeSuffix(".wav")
            .removeSuffix(".ogg")
        val cleaned = NON_KEY_CHARS_REGEX.replace(base, "_")
        return MULTI_UNDERSCORE_REGEX.replace(cleaned, "_").trim('_')
    }

    /**
     * Strict filename security & format allowlist for `[series] -> series_logo` and `[icons]`.
     * Accepts ONLY single-segment filenames ending in `.png`, `.jpg`, `.jpeg`, or `.bmp`
     * (case-insensitive). Rejects path separators (`/`, `\`) and parent traversal (`..`).
     */
    fun isValidIconFilename(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) return false
        for (i in 0 until trimmed.length) {
            if (trimmed[i].code < 0x20) return false
        }
        val dot = trimmed.lastIndexOf('.')
        if (dot <= 0 || dot >= trimmed.length - 1) return false
        val ext = trimmed.substring(dot + 1).lowercase(Locale.ROOT)
        return ext in ALLOWED_IMAGE_EXTENSIONS
    }

    /**
     * Strict single-folder validation for `[series] -> icon_folder`.
     */
    fun sanitizeIconFolderName(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains("..")) {
            return DEFAULT_ICON_FOLDER
        }
        return trimmed
    }

    /**
     * Sanitizes a user-picked image filename while preserving its original readable stem and
     * validating its extension against [ALLOWED_IMAGE_EXTENSIONS].
     */
    fun sanitizePickedFilename(
        rawDisplayName: String?,
        mimeType: String?,
        fallbackStem: String = "custom_icon"
    ): String? {
        val raw = rawDisplayName?.trim().orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace("..", "")
        val rawExt = raw.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mimeExt = when (mimeType?.trim()?.lowercase(Locale.ROOT)) {
            "image/png" -> "png"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/bmp", "image/x-ms-bmp" -> "bmp"
            else -> ""
        }
        val ext = when {
            rawExt in ALLOWED_IMAGE_EXTENSIONS -> rawExt
            mimeExt in ALLOWED_IMAGE_EXTENSIONS -> mimeExt
            else -> return null
        }
        val stemRaw = if (raw.contains('.')) raw.substringBeforeLast('.') else raw
        val safeStem = UNSAFE_FILENAME_CHARS_REGEX.replace(stemRaw, "_")
            .replace(Regex("\\s+"), "_")
            .replace(MULTI_UNDERSCORE_REGEX, "_")
            .trim('_', '.', ' ')
            .ifEmpty { normalizeEntryKey(fallbackStem).ifEmpty { "custom_icon" } }
            .take(80)
        val candidate = "$safeStem.$ext"
        return if (isValidIconFilename(candidate)) candidate else null
    }

    /**
     * Picks a non-colliding filename inside [existingNamesLower] by appending `_1`, `_2`, etc.
     */
    fun deduplicateFilename(desiredName: String, existingNamesLower: Set<String>): String {
        if (desiredName.lowercase(Locale.ROOT) !in existingNamesLower) return desiredName
        val stem = desiredName.substringBeforeLast('.')
        val ext = desiredName.substringAfterLast('.')
        var idx = 1
        while (idx < 10_000) {
            val cand = "${stem}_$idx.$ext"
            if (cand.lowercase(Locale.ROOT) !in existingNamesLower) return cand
            idx++
        }
        return "${stem}_${System.currentTimeMillis()}.$ext"
    }

    data class ExistingIconCandidate(
        val fileName: String,
        val sizeBytes: Long,
        val sha256Provider: () -> String?
    )

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hexChars = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hexChars[i * 2] = digits[v ushr 4]
            hexChars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hexChars)
    }

    /**
     * Checks if [existingFiles] already contains a file with the same filename (case-insensitive)
     * AND identical byte size & SHA-256 hash so the icon picker references the existing file
     * directly without creating a `_1` self-duplicate.
     */
    fun findMatchingExistingIconFileName(
        desiredName: String,
        incomingSizeBytes: Long,
        incomingSha256: String,
        existingFiles: List<ExistingIconCandidate>
    ): String? {
        if (desiredName.isBlank() || incomingSizeBytes <= 0L || incomingSha256.isBlank()) return null
        val matchByName = existingFiles.firstOrNull { it.fileName.equals(desiredName, ignoreCase = true) }
            ?: return null
        if (matchByName.sizeBytes >= 0L && matchByName.sizeBytes != incomingSizeBytes) {
            return null
        }
        val existingHash = matchByName.sha256Provider()?.trim()?.lowercase(Locale.ROOT) ?: return null
        return if (existingHash == incomingSha256.lowercase(Locale.ROOT)) {
            matchByName.fileName
        } else {
            null
        }
    }

    /**
     * Line-preserving batch update for multiple `[icons]` entries in one pass.
     */
    fun updateIconMappingsBatch(
        existingText: String?,
        expectedSeriesId: String,
        updates: List<Triple<String, String, String>>, // (entryKey, newIconFilename, displayNameComment)
        fallbackEntries: List<RadioConfKeySpec> = emptyList()
    ): String {
        var current = ensureValidBaseText(existingText, expectedSeriesId, fallbackEntries)
        for ((entryKey, fileName, comment) in updates) {
            val normKey = normalizeEntryKey(entryKey)
            val trimmed = fileName.trim()
            if (normKey.isEmpty()) continue
            if (trimmed.isNotEmpty() && !isValidIconFilename(trimmed)) continue
            current = upsertKeyInSection(
                text = current,
                targetSection = "icons",
                rawKey = normKey,
                newValue = trimmed,
                inlineCommentIfNew = comment.trim()
            )
        }
        return current
    }

    /**
     * Generates a clean, commented `radioconf.ini` template for a newly discovered series folder.
     */
    fun generateTemplate(
        seriesId: String,
        entries: List<RadioConfKeySpec>,
        displayName: String = "",
        seriesLogo: String = "",
        iconFolder: String = DEFAULT_ICON_FOLDER
    ): String {
        val canonicalId = canonicalSeriesId(seriesSubEra = seriesId)
        val safeFolder = sanitizeIconFolderName(iconFolder)
        val safeLogo = if (isValidIconFilename(seriesLogo)) seriesLogo.trim() else ""
        val cleanDisplay = displayName.trim()

        val sb = StringBuilder(1024)
        sb.appendLine("; ==========================================================")
        sb.appendLine("; GTRadio Series Configuration")
        sb.appendLine("; Edit here or inside the GTRadio app. Leave values blank for defaults.")
        sb.appendLine("; Supported icon formats : .png, .jpg, .jpeg, .bmp (PNG recommended)")
        sb.appendLine("; Recommended resolution : 512x512 px (up to 1024x1024 px for best speed).")
        sb.appendLine(";                          Larger 2K/4K upscales also work cleanly.")
        sb.appendLine("; ==========================================================")
        sb.appendLine()
        sb.appendLine("[series]")
        sb.appendLine("; Do not change series_id \u2014 GTRadio verifies this against audio files so icons never leak across series.")
        sb.appendLine("series_id = $canonicalId")
        sb.appendLine(if (cleanDisplay.isEmpty()) "display_name =" else "display_name = $cleanDisplay")
        sb.appendLine(if (safeLogo.isEmpty()) "series_logo =" else "series_logo = $safeLogo")
        sb.appendLine("icon_folder = $safeFolder")
        sb.appendLine()
        sb.appendLine("[icons]")
        sb.appendLine("; Format: <station_or_show_key> = <filename_inside_icon_folder>")

        val seenKeys = HashSet<String>(entries.size * 2)
        for (spec in entries) {
            val k = normalizeEntryKey(spec.key)
            if (k.isEmpty() || !seenKeys.add(k)) continue
            val comment = spec.displayName.trim()
            if (comment.isNotEmpty()) {
                sb.appendLine("$k =    ; $comment")
            } else {
                sb.appendLine("$k =")
            }
        }
        return sb.toString()
    }

    /**
     * Parses `radioconf.ini` text and strictly validates `[series] -> series_id` against
     * [expectedSeriesId]. Logs a single warning and returns [RadioConfParseResult.SeriesIdMismatch]
     * on mismatch so icons never leak across series and binary engine detection is never overridden.
     */
    fun parseAndValidate(
        iniText: String,
        expectedSeriesId: String,
        logMismatch: Boolean = true
    ): RadioConfParseResult {
        if (iniText.isBlank()) return RadioConfParseResult.Invalid

        var currentSection = ""
        var storedSeriesId = ""
        var displayName = ""
        var seriesLogo = ""
        var iconFolder = DEFAULT_ICON_FOLDER
        val icons = LinkedHashMap<String, String>()

        val lines = iniText.split('\n')
        for (rawLine in lines) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(";") || trimmed.startsWith("#")) continue

            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close > 1) {
                    currentSection = trimmed.substring(1, close).trim().lowercase(Locale.ROOT)
                }
                continue
            }

            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val rawKey = line.substring(0, eq).trim()
            val rawValWithComment = line.substring(eq + 1)
            val value = stripInlineComment(rawValWithComment).trim()

            when (currentSection) {
                "series" -> {
                    when (rawKey.lowercase(Locale.ROOT)) {
                        "series_id" -> storedSeriesId = value
                        "display_name" -> displayName = value
                        "series_logo" -> if (isValidIconFilename(value)) seriesLogo = value
                        "icon_folder" -> iconFolder = sanitizeIconFolderName(value)
                    }
                }
                "icons" -> {
                    val normKey = normalizeEntryKey(rawKey)
                    if (normKey.isNotEmpty() && isValidIconFilename(value)) {
                        icons[normKey] = value
                    }
                }
            }
        }

        if (storedSeriesId.isBlank() || !doesSeriesIdMatch(expectedSeriesId, storedSeriesId)) {
            if (isGen1SelfHealEligible(expectedSeriesId, storedSeriesId)) {
                val canonicalExpected = canonicalSeriesId(seriesSubEra = expectedSeriesId)
                return RadioConfParseResult.Valid(
                    data = RadioConfData(
                        seriesId = canonicalExpected,
                        displayName = displayName,
                        seriesLogo = seriesLogo,
                        iconFolder = iconFolder,
                        icons = icons
                    ),
                    healedFromSeriesId = storedSeriesId.trim()
                )
            }
            if (logMismatch) {
                GTRadioLogger.w(
                    "[RADIOCONF] Ignoring radioconf.ini: series_id='$storedSeriesId' does not match fingerprinted '$expectedSeriesId'"
                )
            }
            return RadioConfParseResult.SeriesIdMismatch(
                expectedSeriesId = canonicalSeriesId(seriesSubEra = expectedSeriesId),
                actualSeriesId = storedSeriesId
            )
        }

        return RadioConfParseResult.Valid(
            data = RadioConfData(
                seriesId = canonicalSeriesId(seriesSubEra = storedSeriesId),
                displayName = displayName,
                seriesLogo = seriesLogo,
                iconFolder = iconFolder,
                icons = icons
            )
        )
    }

    /**
     * Line-preserving merge used on rescans: NEVER overwrites existing user values or strips
     * comments; appends ONLY missing station/show keys under `[icons]`.
     * Returns `null` if no changes are needed or if `series_id` mismatches.
     */
    fun mergeMissingKeys(
        existingText: String,
        expectedSeriesId: String,
        entries: List<RadioConfKeySpec>
    ): String? {
        if (entries.isEmpty()) return null
        val parsed = parseAndValidate(existingText, expectedSeriesId, logMismatch = false)
        if (parsed !is RadioConfParseResult.Valid) return null

        val newline = if (existingText.contains("\r\n")) "\r\n" else "\n"
        val hadTrailingNewline = existingText.endsWith("\n")
        val lines = existingText.replace("\r\n", "\n").split('\n').toMutableList()
        if (hadTrailingNewline && lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        val existingKeys = HashSet<String>()
        var currentSection = ""
        var iconsSectionStart = -1
        var iconsSectionEnd = -1

        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close > 1) {
                    val sec = trimmed.substring(1, close).trim().lowercase(Locale.ROOT)
                    if (currentSection == "icons" && iconsSectionEnd < 0) {
                        iconsSectionEnd = i
                    }
                    currentSection = sec
                    if (sec == "icons" && iconsSectionStart < 0) {
                        iconsSectionStart = i
                    }
                }
                continue
            }
            if (currentSection == "icons" && !trimmed.startsWith(";") && !trimmed.startsWith("#")) {
                val eq = lines[i].indexOf('=')
                if (eq > 0) {
                    val k = normalizeEntryKey(lines[i].substring(0, eq))
                    if (k.isNotEmpty()) existingKeys.add(k)
                }
            }
        }
        if (currentSection == "icons" && iconsSectionEnd < 0) {
            iconsSectionEnd = lines.size
        }

        val toAppend = ArrayList<String>()
        val addedKeys = HashSet<String>()
        for (spec in entries) {
            val k = normalizeEntryKey(spec.key)
            if (k.isEmpty() || k in existingKeys || !addedKeys.add(k)) continue
            val comment = spec.displayName.trim()
            if (comment.isNotEmpty()) {
                toAppend.add("$k =    ; $comment")
            } else {
                toAppend.add("$k =")
            }
        }
        if (toAppend.isEmpty()) return null

        if (iconsSectionStart < 0) {
            if (lines.isNotEmpty() && lines.last().isNotBlank()) lines.add("")
            lines.add("[icons]")
            lines.add("; Format: <station_or_show_key> = <filename_inside_icon_folder>")
            lines.addAll(toAppend)
        } else {
            // Insert before trailing blank lines at the end of [icons]
            var insertAt = iconsSectionEnd
            while (insertAt > iconsSectionStart + 1 && lines[insertAt - 1].isBlank()) {
                insertAt--
            }
            lines.addAll(insertAt, toAppend)
        }

        return lines.joinToString(newline) + newline
    }

    /**
     * Line-preserving update for `[series] -> display_name`.
     */
    fun updateDisplayName(
        existingText: String?,
        expectedSeriesId: String,
        newDisplayName: String,
        fallbackEntries: List<RadioConfKeySpec> = emptyList()
    ): String {
        val baseText = ensureValidBaseText(existingText, expectedSeriesId, fallbackEntries)
        return upsertKeyInSection(
            text = baseText,
            targetSection = "series",
            rawKey = "display_name",
            newValue = newDisplayName.trim(),
            inlineCommentIfNew = ""
        )
    }

    /**
     * Line-preserving update for `[series] -> series_logo`. Passing blank clears the value.
     */
    fun updateSeriesLogo(
        existingText: String?,
        expectedSeriesId: String,
        newLogoFilename: String,
        fallbackEntries: List<RadioConfKeySpec> = emptyList()
    ): String {
        val trimmed = newLogoFilename.trim()
        require(trimmed.isEmpty() || isValidIconFilename(trimmed)) {
            "Invalid icon filename: '$trimmed'"
        }
        val baseText = ensureValidBaseText(existingText, expectedSeriesId, fallbackEntries)
        return upsertKeyInSection(
            text = baseText,
            targetSection = "series",
            rawKey = "series_logo",
            newValue = trimmed,
            inlineCommentIfNew = ""
        )
    }

    /**
     * Line-preserving update for `[icons] -> <entryKey>`. Passing blank clears the value while
     * preserving the key line and its inline `; <Display Name>` comment.
     */
    fun updateIconMapping(
        existingText: String?,
        expectedSeriesId: String,
        entryKey: String,
        newIconFilename: String,
        displayNameComment: String = "",
        fallbackEntries: List<RadioConfKeySpec> = emptyList()
    ): String {
        val normKey = normalizeEntryKey(entryKey)
        require(normKey.isNotEmpty()) { "Entry key cannot be blank" }
        val trimmed = newIconFilename.trim()
        require(trimmed.isEmpty() || isValidIconFilename(trimmed)) {
            "Invalid icon filename: '$trimmed'"
        }
        val baseText = ensureValidBaseText(existingText, expectedSeriesId, fallbackEntries)
        return upsertKeyInSection(
            text = baseText,
            targetSection = "icons",
            rawKey = normKey,
            newValue = trimmed,
            inlineCommentIfNew = displayNameComment.trim()
        )
    }

    private fun ensureValidBaseText(
        existingText: String?,
        expectedSeriesId: String,
        fallbackEntries: List<RadioConfKeySpec>
    ): String {
        if (!existingText.isNullOrBlank()) {
            val parsed = parseAndValidate(existingText, expectedSeriesId, logMismatch = false)
            if (parsed is RadioConfParseResult.Valid) {
                return if (parsed.healedFromSeriesId != null) {
                    updateSeriesIdInPlace(existingText, expectedSeriesId)
                } else {
                    existingText
                }
            }
        }
        return generateTemplate(expectedSeriesId, fallbackEntries)
    }

    private fun upsertKeyInSection(
        text: String,
        targetSection: String,
        rawKey: String,
        newValue: String,
        inlineCommentIfNew: String
    ): String {
        val newline = if (text.contains("\r\n")) "\r\n" else "\n"
        val hadTrailingNewline = text.endsWith("\n")
        val lines = text.replace("\r\n", "\n").split('\n').toMutableList()
        if (hadTrailingNewline && lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        val targetSecLower = targetSection.lowercase(Locale.ROOT)
        val targetKeyNorm = if (targetSecLower == "icons") normalizeEntryKey(rawKey) else rawKey.lowercase(Locale.ROOT)

        var currentSection = ""
        var sectionStart = -1
        var sectionEnd = -1
        var matchLineIdx = -1

        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close > 1) {
                    val sec = trimmed.substring(1, close).trim().lowercase(Locale.ROOT)
                    if (currentSection == targetSecLower && sectionEnd < 0) {
                        sectionEnd = i
                    }
                    currentSection = sec
                    if (sec == targetSecLower && sectionStart < 0) {
                        sectionStart = i
                    }
                }
                continue
            }
            if (currentSection == targetSecLower && !trimmed.startsWith(";") && !trimmed.startsWith("#")) {
                val eq = lines[i].indexOf('=')
                if (eq > 0) {
                    val lineKeyRaw = lines[i].substring(0, eq).trim()
                    val lineKeyNorm = if (targetSecLower == "icons") {
                        normalizeEntryKey(lineKeyRaw)
                    } else {
                        lineKeyRaw.lowercase(Locale.ROOT)
                    }
                    if (lineKeyNorm == targetKeyNorm) {
                        matchLineIdx = i
                        break
                    }
                }
            }
        }
        if (currentSection == targetSecLower && sectionEnd < 0) {
            sectionEnd = lines.size
        }

        if (matchLineIdx >= 0) {
            val oldLine = lines[matchLineIdx]
            val eq = oldLine.indexOf('=')
            val keyPrefix = oldLine.substring(0, eq).trimEnd()
            val rhs = oldLine.substring(eq + 1)
            val commentSuffix = extractInlineCommentSuffix(rhs)
            lines[matchLineIdx] = formatUpdatedLine(keyPrefix, newValue, commentSuffix)
        } else {
            val newLine = when {
                newValue.isNotEmpty() && inlineCommentIfNew.isNotEmpty() -> "$rawKey = $newValue    ; $inlineCommentIfNew"
                newValue.isNotEmpty() -> "$rawKey = $newValue"
                inlineCommentIfNew.isNotEmpty() -> "$rawKey =    ; $inlineCommentIfNew"
                else -> "$rawKey ="
            }
            if (sectionStart < 0) {
                if (lines.isNotEmpty() && lines.last().isNotBlank()) lines.add("")
                lines.add("[$targetSection]")
                lines.add(newLine)
            } else {
                var insertAt = sectionEnd
                while (insertAt > sectionStart + 1 && lines[insertAt - 1].isBlank()) {
                    insertAt--
                }
                lines.add(insertAt, newLine)
            }
        }

        return lines.joinToString(newline) + newline
    }

    private fun stripInlineComment(rhs: String): String {
        val semi = rhs.indexOf(';')
        val hash = rhs.indexOf('#')
        val cut = when {
            semi >= 0 && hash >= 0 -> minOf(semi, hash)
            semi >= 0 -> semi
            hash >= 0 -> hash
            else -> -1
        }
        return if (cut >= 0) rhs.substring(0, cut) else rhs
    }

    private fun extractInlineCommentSuffix(rhs: String): String {
        val semi = rhs.indexOf(';')
        val hash = rhs.indexOf('#')
        val cut = when {
            semi >= 0 && hash >= 0 -> minOf(semi, hash)
            semi >= 0 -> semi
            hash >= 0 -> hash
            else -> -1
        }
        if (cut < 0) return ""
        return rhs.substring(cut).trimEnd()
    }

    private fun formatUpdatedLine(keyPrefix: String, newValue: String, commentSuffix: String): String {
        return when {
            newValue.isNotEmpty() && commentSuffix.isNotEmpty() -> "$keyPrefix = $newValue    $commentSuffix"
            newValue.isNotEmpty() -> "$keyPrefix = $newValue"
            commentSuffix.isNotEmpty() -> "$keyPrefix =    $commentSuffix"
            else -> "$keyPrefix ="
        }
    }

    // ── Pure Resolution Priority Chains (JVM-testable) ──────────────────

    /**
     * Series Display Name Priority:
     * 1. Validated `radioconf.ini` `[series] -> display_name` (if non-blank)
     * 2. Upstream `stationGroupInfo.json` `name` (if present)
     * 3. Cleaned folder name
     * 4. Era fallback label
     */
    fun resolveSeriesDisplayName(
        confDisplayName: String?,
        upstreamJsonName: String?,
        cleanedFolderName: String?,
        eraFallback: String
    ): String {
        confDisplayName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        upstreamJsonName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        cleanedFolderName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return eraFallback
    }

    /**
     * Per-Series Icon Resolution Priority (100% Isolated Per Series):
     * 1. Active matched External Dynamic Theme icon (ONLY when Dynamic Theme is enabled & matched)
     * 2. Per-series `radioconf.ini` `[icons]` mapped file URI (or `series_logo` URI)
     * 3. Gen4 native `ttdb_ui.ttpf` cache (strictly locked to `gen4_rpf9` only)
     * 4. `null` (built-in default Revamped radio/mic icon)
     */
    fun resolveIconUriPriority(
        dynamicThemeEnabled: Boolean,
        dynamicThemeIconUri: String?,
        radioConfIconUri: String?,
        gen4NativeIconUri: String?,
        isGen4Series: Boolean
    ): String? {
        if (dynamicThemeEnabled && !dynamicThemeIconUri.isNullOrBlank()) {
            return dynamicThemeIconUri
        }
        if (!radioConfIconUri.isNullOrBlank()) {
            return radioConfIconUri
        }
        if (isGen4Series && !gen4NativeIconUri.isNullOrBlank()) {
            return gen4NativeIconUri
        }
        return null
    }

    // ── SAF Permission & Safe File Operations ───────────────────────────

    /**
     * Checks whether the app currently holds persisted SAF write permission for [treeUriStr]
     * (or filesystem write access for `file://` URIs).
     */
    fun hasSafWritePermission(context: Context, treeUriStr: String?): Boolean {
        if (treeUriStr.isNullOrBlank()) return false
        return try {
            val uri = Uri.parse(treeUriStr)
            if (uri.scheme.equals("file", ignoreCase = true)) {
                val path = uri.path ?: return false
                File(path).canWrite()
            } else {
                val targetAuth = uri.authority
                val targetTreeId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                context.contentResolver.persistedUriPermissions.any { perm ->
                    if (!perm.isWritePermission) return@any false
                    if (perm.uri == uri) return@any true
                    if (!targetTreeId.isNullOrBlank() && perm.uri.authority == targetAuth) {
                        val permTreeId = runCatching { DocumentsContract.getTreeDocumentId(perm.uri) }.getOrNull()
                        permTreeId != null && (permTreeId == targetTreeId || targetTreeId.startsWith("$permTreeId/"))
                    } else {
                        false
                    }
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun listDirChildren(context: Context, dirUri: Uri): Array<SimpleFileInfo> {
        if (dirUri.scheme.equals("file", ignoreCase = true)) {
            return runCatching {
                val dir = File(dirUri.path ?: return emptyArray())
                val children = dir.listFiles() ?: return emptyArray()
                children.map { f ->
                    SimpleFileInfo(Uri.fromFile(f), f.name, f.absolutePath, f.isDirectory)
                }.toTypedArray()
            }.getOrElse { emptyArray() }
        }
        return runCatching {
            val docId = runCatching { DocumentsContract.getDocumentId(dirUri) }
                .getOrElse { DocumentsContract.getTreeDocumentId(dirUri) }
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(dirUri, docId)
            val results = ArrayList<SimpleFileInfo>()
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val childId = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2)
                    val childUri = DocumentsContract.buildDocumentUriUsingTree(dirUri, childId)
                    results.add(
                        SimpleFileInfo(
                            childUri,
                            name,
                            childId,
                            mime == DocumentsContract.Document.MIME_TYPE_DIR
                        )
                    )
                }
            }
            results.toTypedArray()
        }.getOrElse { emptyArray() }
    }

    private fun resolveParentDocumentUri(dirUri: Uri): Uri {
        return try {
            val docId = runCatching { DocumentsContract.getDocumentId(dirUri) }
                .getOrElse { DocumentsContract.getTreeDocumentId(dirUri) }
            DocumentsContract.buildDocumentUriUsingTree(dirUri, docId)
        } catch (_: Throwable) {
            dirUri
        }
    }

    fun readIniFromFolder(
        context: Context,
        folderDoc: DocumentFile,
        cachedFiles: Array<SimpleFileInfo>? = null
    ): Pair<Uri, String>? = readIniFromFolderUri(context, folderDoc.uri, cachedFiles)

    fun readIniFromFolderUri(
        context: Context,
        folderUri: Uri,
        cachedFiles: Array<SimpleFileInfo>? = null
    ): Pair<Uri, String>? {
        return try {
            val files = cachedFiles ?: listDirChildren(context, folderUri)
            val entry = files.firstOrNull { !it.isDirectory && it.name.equals(FILE_NAME, ignoreCase = true) }
                ?: return null
            val text = context.contentResolver.openInputStream(entry.uri)?.use { ins ->
                ins.readBytes().toString(StandardCharsets.UTF_8)
            } ?: return null
            entry.uri to text
        } catch (e: Exception) {
            GTRadioLogger.log("[RADIOCONF] Unable to read $FILE_NAME in '$folderUri'", e)
            null
        }
    }

    /**
     * Safely writes [content] to `<folderDoc>/radioconf.ini`.
     * Uses MIME `"application/octet-stream"` when creating a new file so Android / HyperOS SAF
     * providers NEVER append `.txt` (`.ini.txt`). Returns `null` silently on read-only storage.
     */
    fun writeIniToFolderSafe(
        context: Context,
        folderDoc: DocumentFile,
        content: String,
        cachedFiles: Array<SimpleFileInfo>? = null
    ): Uri? = writeIniToFolderUriSafe(context, folderDoc.uri, content, cachedFiles)

    fun writeIniToFolderUriSafe(
        context: Context,
        folderUri: Uri,
        content: String,
        cachedFiles: Array<SimpleFileInfo>? = null
    ): Uri? {
        return try {
            val targetUri: Uri? = if (folderUri.scheme.equals("file", ignoreCase = true)) {
                val dir = File(folderUri.path ?: return null)
                if (!dir.canWrite()) return null
                val outFile = File(dir, FILE_NAME)
                FileOutputStream(outFile, false).use { it.write(content.toByteArray(StandardCharsets.UTF_8)) }
                return Uri.fromFile(outFile)
            } else {
                val existing = (cachedFiles ?: listDirChildren(context, folderUri))
                    .firstOrNull { !it.isDirectory && it.name.equals(FILE_NAME, ignoreCase = true) }
                if (existing != null) {
                    existing.uri
                } else {
                    val parentDocUri = resolveParentDocumentUri(folderUri)
                    DocumentsContract.createDocument(
                        context.contentResolver,
                        parentDocUri,
                        MIME_OCTET_STREAM,
                        FILE_NAME
                    )
                }
            }
            if (targetUri == null) return null

            val bytes = content.toByteArray(StandardCharsets.UTF_8)
            val stream = try {
                context.contentResolver.openOutputStream(targetUri, "wt")
            } catch (_: Exception) {
                context.contentResolver.openOutputStream(targetUri, "w")
            } ?: return null

            stream.use { outs ->
                outs.write(bytes)
                outs.flush()
            }
            targetUri
        } catch (se: SecurityException) {
            GTRadioLogger.logVerbose("RADIOCONF") { "Read-only folder '$folderUri'; skipped writing $FILE_NAME" }
            null
        } catch (e: Exception) {
            GTRadioLogger.log("[RADIOCONF] Safe write skipped for '$folderUri/$FILE_NAME'", e)
            null
        }
    }

    /**
     * Finds or creates `<folderUri>/<iconFolderName>` and ensures an empty `.nomedia` file exists
     * inside it so user icon folders stay hidden from Android Gallery.
     */
    fun ensureIconsSubdirUriSafe(
        context: Context,
        folderUri: Uri,
        iconFolderName: String = DEFAULT_ICON_FOLDER
    ): Uri? {
        val safeFolder = sanitizeIconFolderName(iconFolderName)
        return try {
            if (folderUri.scheme.equals("file", ignoreCase = true)) {
                val dir = File(folderUri.path ?: return null, safeFolder)
                if (!dir.exists() && !dir.mkdirs()) return null
                val nomedia = File(dir, NOMEDIA_FILE_NAME)
                if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
                return Uri.fromFile(dir)
            }

            val existing = listDirChildren(context, folderUri)
                .firstOrNull { it.isDirectory && it.name.equals(safeFolder, ignoreCase = true) }
            val iconsDirUri = existing?.uri ?: DocumentsContract.createDocument(
                context.contentResolver,
                resolveParentDocumentUri(folderUri),
                DocumentsContract.Document.MIME_TYPE_DIR,
                safeFolder
            ) ?: return null

            val iconChildren = listDirChildren(context, iconsDirUri)
            val hasNomedia = iconChildren.any { !it.isDirectory && it.name.equals(NOMEDIA_FILE_NAME, ignoreCase = true) }
            if (!hasNomedia) {
                runCatching {
                    DocumentsContract.createDocument(
                        context.contentResolver,
                        resolveParentDocumentUri(iconsDirUri),
                        MIME_OCTET_STREAM,
                        NOMEDIA_FILE_NAME
                    )
                }
            }
            iconsDirUri
        } catch (se: SecurityException) {
            GTRadioLogger.logVerbose("RADIOCONF") { "Read-only folder '$folderUri'; cannot create $safeFolder/" }
            null
        } catch (e: Exception) {
            GTRadioLogger.log("[RADIOCONF] Failed ensuring '$safeFolder/' inside '$folderUri'", e)
            null
        }
    }

    /**
     * Resolves `series_logo` and `[icons]` entries from a validated [RadioConfData] to concrete
     * readable SAF/file URIs inside `<folderDoc>/<conf.iconFolder>/`.
     */
    fun resolveConfiguredIconUris(
        context: Context,
        folderDoc: DocumentFile,
        conf: RadioConfData,
        cachedFolderFiles: Array<SimpleFileInfo>? = null
    ): Pair<Uri?, Map<String, Uri>> =
        resolveConfiguredIconUrisForUri(context, folderDoc.uri, conf, cachedFolderFiles)

    fun resolveConfiguredIconUrisForUri(
        context: Context,
        folderUri: Uri,
        conf: RadioConfData,
        cachedFolderFiles: Array<SimpleFileInfo>? = null
    ): Pair<Uri?, Map<String, Uri>> {
        return try {
            val rootFiles = cachedFolderFiles ?: listDirChildren(context, folderUri)
            val iconDirInfo = rootFiles.firstOrNull {
                it.isDirectory && it.name.equals(conf.iconFolder, ignoreCase = true)
            }
            val iconFiles: Array<SimpleFileInfo> = if (iconDirInfo != null) {
                listDirChildren(context, iconDirInfo.uri)
            } else {
                emptyArray()
            }

            val iconByNameLower = HashMap<String, Uri>(iconFiles.size * 2)
            for (f in iconFiles) {
                if (!f.isDirectory && isValidIconFilename(f.name)) {
                    iconByNameLower[f.name.lowercase(Locale.ROOT)] = f.uri
                }
            }
            val rootByNameLower = HashMap<String, Uri>(rootFiles.size * 2)
            for (f in rootFiles) {
                if (!f.isDirectory && isValidIconFilename(f.name)) {
                    rootByNameLower[f.name.lowercase(Locale.ROOT)] = f.uri
                }
            }

            val logoUri = if (conf.seriesLogo.isNotBlank()) {
                val lowerLogo = conf.seriesLogo.lowercase(Locale.ROOT)
                iconByNameLower[lowerLogo] ?: rootByNameLower[lowerLogo]
            } else {
                null
            }

            val resolvedMap = HashMap<String, Uri>(conf.icons.size * 2)
            for ((key, fileName) in conf.icons) {
                val u = iconByNameLower[fileName.lowercase(Locale.ROOT)]
                if (u != null) {
                    resolvedMap[key] = u
                }
            }
            logoUri to resolvedMap
        } catch (e: Exception) {
            GTRadioLogger.log("[RADIOCONF] Failed resolving icon URIs in '$folderUri'", e)
            null to emptyMap()
        }
    }

    data class CopiedImageResult(
        val fileName: String,
        val uri: Uri,
        val widthPx: Int,
        val heightPx: Int,
        val reusedExisting: Boolean = false
    )

    private fun extractDocumentIdOrNull(uri: Uri): String? =
        runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()

    private fun queryContentSizeBytes(context: Context, uri: Uri): Long {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val f = File(uri.path ?: return -1L)
            return if (f.isFile) f.length() else -1L
        }
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
            } ?: -1L
        }.getOrDefault(-1L)
    }

    /**
     * Copies exact raw bytes of a user-picked image into `<seriesFolderUri>/<iconFolderName>/`
     * without recompressing or downscaling (preserving PNG alpha and 2K/4K/8K resolution).
     *
     * Self-duplication guard:
     * 1. If [pickedUri] already points to a file inside `<seriesFolderUri>/<iconFolderName>/`,
     *    reuses that existing file directly without copying.
     * 2. If a file with the same name AND identical byte size + SHA-256 hash already exists inside
     *    `<seriesFolderUri>/<iconFolderName>/`, references the existing filename directly without
     *    creating a `_1` duplicate copy.
     */
    fun copyPickedImageLossless(
        context: Context,
        seriesFolderUri: Uri,
        iconFolderName: String,
        pickedUri: Uri,
        rawDisplayName: String?,
        mimeType: String?,
        fallbackStem: String
    ): CopiedImageResult? {
        val desiredName = sanitizePickedFilename(rawDisplayName, mimeType, fallbackStem) ?: return null
        val iconsDirUri = ensureIconsSubdirUriSafe(context, seriesFolderUri, iconFolderName) ?: return null

        // Fast path 1: check if pickedUri ALREADY lives inside <SeriesFolder>/<iconFolderName>/
        if (iconsDirUri.scheme.equals("file", ignoreCase = true)) {
            val dir = File(iconsDirUri.path ?: return null)
            if (pickedUri.scheme.equals("file", ignoreCase = true)) {
                val pickedFile = pickedUri.path?.let { File(it) }
                if (pickedFile != null && pickedFile.isFile) {
                    val sameParent = runCatching {
                        pickedFile.parentFile?.canonicalFile == dir.canonicalFile
                    }.getOrDefault(false)
                    if (sameParent && isValidIconFilename(pickedFile.name)) {
                        val dims = peekImageDimensions(context, pickedUri) ?: return null
                        return CopiedImageResult(
                            fileName = pickedFile.name,
                            uri = Uri.fromFile(pickedFile),
                            widthPx = dims.first,
                            heightPx = dims.second,
                            reusedExisting = true
                        )
                    }
                }
            }
        } else {
            val pickedDocId = extractDocumentIdOrNull(pickedUri)
            val existingInIcons = listDirChildren(context, iconsDirUri)
            val alreadyInIcons = existingInIcons.firstOrNull { child ->
                !child.isDirectory &&
                    isValidIconFilename(child.name) &&
                    (child.uri == pickedUri ||
                        (!pickedDocId.isNullOrBlank() &&
                            (child.id == pickedDocId || extractDocumentIdOrNull(child.uri) == pickedDocId)))
            }
            if (alreadyInIcons != null) {
                val dims = peekImageDimensions(context, alreadyInIcons.uri) ?: return null
                return CopiedImageResult(
                    fileName = alreadyInIcons.name,
                    uri = alreadyInIcons.uri,
                    widthPx = dims.first,
                    heightPx = dims.second,
                    reusedExisting = true
                )
            }
        }

        val rawBytes = try {
            context.contentResolver.openInputStream(pickedUri)?.use { it.readBytes() }
        } catch (e: Exception) {
            GTRadioLogger.log("[RADIOCONF] Failed reading picked image bytes", e)
            null
        } ?: return null
        if (rawBytes.size < 16) return null

        // Peek dimensions without allocating full pixel buffer (decode bounds guard)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            GTRadioLogger.w("[RADIOCONF] Rejected picked file '$desiredName': invalid image dimensions")
            return null
        }

        val incomingSize = rawBytes.size.toLong()
        val incomingSha256 = sha256Hex(rawBytes)

        return try {
            if (iconsDirUri.scheme.equals("file", ignoreCase = true)) {
                val dir = File(iconsDirUri.path ?: return null)
                val existingList = dir.listFiles()?.filter { it.isFile } ?: emptyList()
                val candidates = existingList.map { f ->
                    ExistingIconCandidate(
                        fileName = f.name,
                        sizeBytes = f.length(),
                        sha256Provider = { runCatching { sha256Hex(f.readBytes()) }.getOrNull() }
                    )
                }
                val reusedName = findMatchingExistingIconFileName(desiredName, incomingSize, incomingSha256, candidates)
                if (reusedName != null) {
                    val existingFile = File(dir, reusedName)
                    return CopiedImageResult(reusedName, Uri.fromFile(existingFile), bounds.outWidth, bounds.outHeight, reusedExisting = true)
                }
                val existingLower = existingList.map { it.name.lowercase(Locale.ROOT) }.toSet()
                val finalName = deduplicateFilename(desiredName, existingLower)
                val dest = File(dir, finalName)
                FileOutputStream(dest, false).use { it.write(rawBytes) }
                return CopiedImageResult(finalName, Uri.fromFile(dest), bounds.outWidth, bounds.outHeight, reusedExisting = false)
            }

            val existingFiles = listDirChildren(context, iconsDirUri).filter { !it.isDirectory }
            val candidates = existingFiles.map { f ->
                ExistingIconCandidate(
                    fileName = f.name,
                    sizeBytes = queryContentSizeBytes(context, f.uri),
                    sha256Provider = {
                        runCatching {
                            context.contentResolver.openInputStream(f.uri)?.use { ins -> sha256Hex(ins.readBytes()) }
                        }.getOrNull()
                    }
                )
            }
            val reusedName = findMatchingExistingIconFileName(desiredName, incomingSize, incomingSha256, candidates)
            if (reusedName != null) {
                val existingMatch = existingFiles.first { it.name.equals(reusedName, ignoreCase = true) }
                return CopiedImageResult(existingMatch.name, existingMatch.uri, bounds.outWidth, bounds.outHeight, reusedExisting = true)
            }

            val existingLower = existingFiles.map { it.name.lowercase(Locale.ROOT) }.toSet()
            val finalName = deduplicateFilename(desiredName, existingLower)

            // Use application/octet-stream so OEM SAF providers never alter the exact filename extension
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                resolveParentDocumentUri(iconsDirUri),
                MIME_OCTET_STREAM,
                finalName
            ) ?: return null
            val stream = try {
                context.contentResolver.openOutputStream(createdUri, "wt")
            } catch (_: Exception) {
                context.contentResolver.openOutputStream(createdUri, "w")
            } ?: return null
            stream.use { outs ->
                outs.write(rawBytes)
                outs.flush()
            }
            CopiedImageResult(finalName, createdUri, bounds.outWidth, bounds.outHeight, reusedExisting = false)
        } catch (e: Exception) {
            GTRadioLogger.log("[RADIOCONF] Failed copying picked image '$desiredName'", e)
            null
        }
    }

    /**
     * Peeks image dimensions for a URI using `inJustDecodeBounds = true` without allocating pixels.
     */
    fun peekImageDimensions(context: Context, uri: Uri?): Pair<Int, Int>? {
        if (uri == null) return null
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (uri.scheme.equals("file", ignoreCase = true)) {
                val path = uri.path ?: return null
                BitmapFactory.decodeFile(path, opts)
            } else {
                context.contentResolver.openInputStream(uri)?.use { ins ->
                    BitmapFactory.decodeStream(ins, null, opts)
                }
            }
            if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth to opts.outHeight else null
        } catch (_: Throwable) {
            null
        }
    }
}
