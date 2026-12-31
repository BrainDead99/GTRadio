package com.sc.gtradio.media.core

import java.util.Locale

data class IconMatchTarget(
    val entryKey: String,
    val displayName: String,
    val hasExistingIcon: Boolean = false
)

data class IconCandidateFile(
    val fileName: String,
    val uriString: String = ""
)

enum class IconMatchTier {
    EXACT_KEY,
    NORMALIZED_NAME,
    CLEANED_PACK_NAME
}

data class IconMatchResult(
    val target: IconMatchTarget,
    val file: IconCandidateFile,
    val tier: IconMatchTier
)

data class IconAutoMatchSummary(
    val matches: List<IconMatchResult>,
    val unmatchedTargets: List<IconMatchTarget>,
    val skippedExistingCount: Int,
    val eligibleTargetCount: Int
)

/**
 * Pure-Kotlin 3-tier station/show icon auto-matcher working identically across all generations
 * (Gen1, Gen2, Gen3.1, Gen3.2/3.3, Gen4) using only neutral `radioconf.ini` keys and display names.
 *
 * Matching tiers (strictly ordered so exact matches always win):
 * - Tier 1 ([IconMatchTier.EXACT_KEY]): Exact internal `radioconf.ini` key match (ignoring
 *   extension, case-insensitive).
 * - Tier 2 ([IconMatchTier.NORMALIZED_NAME]): Normalized display name match (case, space, and
 *   punctuation-insensitive), preserving FM decimal numbers (e.g. `104.1`, `102.7`) AND checking
 *   frequency-stripped aliases.
 * - Tier 3 ([IconMatchTier.CLEANED_PACK_NAME]): Common fan-pack prefix/suffix cleanup (`radio_`,
 *   `logo_`, `icon_`, `_col`, `_bw`, `_logo`, `_icon`, etc.).
 *
 * Only accepts `.png`, `.jpg`, `.jpeg`, `.bmp` files via [RadioConfIni.isValidIconFilename].
 * Fills blank keys only by default (`replaceExisting = false`).
 */
object RadioIconAutoMatcher {

    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")
    private val FM_DECIMAL_REGEX = Regex("""\b\d{2,3}\.\d\b""")
    private val FM_COMPACT_DECIMAL_REGEX = Regex("""(?<=[a-z])\d{2,3}\.\d|\b\d{2,3}\.\d(?=[a-z])""")
    private val TRAILING_DIGITS_REGEX = Regex("""\d{2,4}$""")
    private val EPISODIC_PAREN_REGEX = Regex("""\s*\(episodic\)\s*$""", RegexOption.IGNORE_CASE)

    private val PACK_PREFIXES = listOf("radio_", "logo_", "icon_", "station_", "st_")
    private val PACK_SUFFIXES = listOf(
        "_colour", "_color", "_col", "_mono", "_bw",
        "_logo", "_icon", "_on", "_off",
        "_1024", "_512", "_4k", "_2k", "_hd"
    )

    private val SUSPICIOUS_MIXED_FOLDER_NAMES = setOf(
        "download", "downloads", "pictures", "picture", "dcim", "camera", "screenshots", "images"
    )

    /**
     * Mixed-Folder Sanity Guard: returns `true` if [folderName] looks like a shared mixed folder
     * (`Downloads`, `Pictures`, `DCIM`, etc.) OR contains far more valid images than the series
     * has entries (`validImageCount > max(25, entryCount * 2)`).
     */
    fun isSuspiciousMixedFolder(
        folderName: String?,
        validImageCount: Int,
        entryCount: Int
    ): Boolean {
        val norm = folderName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (norm in SUSPICIOUS_MIXED_FOLDER_NAMES) return true
        val threshold = maxOf(25, entryCount.coerceAtLeast(0) * 2)
        return validImageCount > threshold
    }

    /**
     * Normalizes a string to lowercase alphanumeric only, preserving FM decimals (`104.1` -> `1041`).
     */
    internal fun normalizeCompact(raw: String): String =
        NON_ALNUM_REGEX.replace(raw.trim().lowercase(Locale.ROOT), "")

    /**
     * Strips FM decimal frequencies (e.g. `104.1`, `102.7`, `97.8`) and optional `FM` token so
     * `"Classics 104.1"` also aliases cleanly to `"classics"` and `"The Beat 102.7"` to `"thebeat"`.
     */
    internal fun normalizeFrequencyStripped(raw: String): String {
        val lower = raw.trim().lowercase(Locale.ROOT)
        var cleaned = FM_DECIMAL_REGEX.replace(lower, " ")
        cleaned = FM_COMPACT_DECIMAL_REGEX.replace(cleaned, " ")
        val compact = NON_ALNUM_REGEX.replace(cleaned, "")
        val strippedFm = if (compact.length > 4 && compact.endsWith("fm")) {
            compact.removeSuffix("fm")
        } else {
            compact
        }
        return if (strippedFm.length >= 3) strippedFm else compact
    }

    /**
     * Strips common fan-pack prefixes (`radio_`, `logo_`, `icon_`) and suffixes (`_col`, `_bw`,
     * `_logo`, `_icon`, `_hd`, `_4k`, etc.) from a filename stem or key, returning normalized
     * compact forms.
     */
    internal fun cleanPackStemVariants(rawStem: String): Set<String> {
        var working = RadioConfIni.normalizeEntryKey(rawStem)
        if (working.isEmpty()) return emptySet()

        // Iteratively peel known fan-pack prefixes and suffixes
        var changed = true
        var guard = 0
        while (changed && guard < 6) {
            changed = false
            guard++
            for (prefix in PACK_PREFIXES) {
                if (working.startsWith(prefix) && working.length > prefix.length + 1) {
                    working = working.removePrefix(prefix)
                    changed = true
                }
            }
            for (suffix in PACK_SUFFIXES) {
                if (working.endsWith(suffix) && working.length > suffix.length + 1) {
                    working = working.removeSuffix(suffix)
                    changed = true
                }
            }
        }

        val out = LinkedHashSet<String>(4)
        val compact = normalizeCompact(working)
        if (compact.length >= 2) out.add(compact)

        val freqStripped = normalizeFrequencyStripped(working.replace('_', ' '))
        if (freqStripped.length >= 3) out.add(freqStripped)

        // Also handle compact trailing frequencies like `classics1041` -> `classics`
        val noTrailingDigits = TRAILING_DIGITS_REGEX.replace(compact, "")
        if (noTrailingDigits.length >= 4 && noTrailingDigits != compact) {
            out.add(noTrailingDigits)
        }
        return out
    }

    private fun fileStem(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    private fun isEpisodicHintedName(raw: String): Boolean {
        val lower = raw.lowercase(Locale.ROOT)
        return lower.contains("(episodic)") ||
            lower.startsWith("eflc_") ||
            lower.contains("_episodic") ||
            lower.contains(" episodic") ||
            lower.endsWith("_ep")
    }

    /**
     * Runs 3-tier matching of [candidateFiles] against [targets].
     *
     * @param replaceExisting when `false` (default), targets with `hasExistingIcon == true` are
     *   strictly preserved untouched.
     */
    fun match(
        targets: List<IconMatchTarget>,
        candidateFiles: List<IconCandidateFile>,
        replaceExisting: Boolean = false
    ): IconAutoMatchSummary {
        val validFiles = candidateFiles.filter { RadioConfIni.isValidIconFilename(it.fileName) }
        val eligibleTargets = if (replaceExisting) {
            targets
        } else {
            targets.filter { !it.hasExistingIcon }
        }
        val skippedExisting = targets.size - eligibleTargets.size

        if (eligibleTargets.isEmpty() || validFiles.isEmpty()) {
            return IconAutoMatchSummary(
                matches = emptyList(),
                unmatchedTargets = eligibleTargets,
                skippedExistingCount = skippedExisting,
                eligibleTargetCount = eligibleTargets.size
            )
        }

        val matchedByTargetIdx = HashMap<Int, IconMatchResult>(eligibleTargets.size)
        val usedFileIndices = HashSet<Int>(validFiles.size)

        // Precompute file keys/variants once
        val fileNormKeys = Array(validFiles.size) { i ->
            RadioConfIni.normalizeEntryKey(fileStem(validFiles[i].fileName))
        }
        val fileCompactNames = Array(validFiles.size) { i ->
            normalizeCompact(fileStem(validFiles[i].fileName))
        }
        val fileFreqStrippedNames = Array(validFiles.size) { i ->
            normalizeFrequencyStripped(fileStem(validFiles[i].fileName).replace('_', ' '))
        }
        val filePackVariants = Array(validFiles.size) { i ->
            cleanPackStemVariants(fileStem(validFiles[i].fileName))
        }
        val fileIsEpisodic = BooleanArray(validFiles.size) { i ->
            isEpisodicHintedName(fileStem(validFiles[i].fileName))
        }

        // Precompute target keys/variants once
        val targetNormKeys = Array(eligibleTargets.size) { i ->
            RadioConfIni.normalizeEntryKey(eligibleTargets[i].entryKey)
        }
        val targetIsEpisodicSplit = BooleanArray(eligibleTargets.size) { i ->
            EPISODIC_PAREN_REGEX.containsMatchIn(eligibleTargets[i].displayName)
        }
        val targetBaseNames = Array(eligibleTargets.size) { i ->
            EPISODIC_PAREN_REGEX.replace(eligibleTargets[i].displayName, "").trim()
        }
        val targetCompactNames = Array(eligibleTargets.size) { i ->
            normalizeCompact(targetBaseNames[i])
        }
        val targetFreqStripped = Array(eligibleTargets.size) { i ->
            normalizeFrequencyStripped(targetBaseNames[i])
        }
        val targetPackVariants = Array(eligibleTargets.size) { i ->
            val set = LinkedHashSet<String>()
            set.addAll(cleanPackStemVariants(targetNormKeys[i]))
            set.addAll(cleanPackStemVariants(targetBaseNames[i]))
            if (targetCompactNames[i].length >= 2) set.add(targetCompactNames[i])
            if (targetFreqStripped[i].length >= 3) set.add(targetFreqStripped[i])
            set
        }

        // Detect base titles that appear both as Base and "(Episodic)" in the same target set
        val duplicatedBaseCompactNames = targetCompactNames
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys

        fun isEpisodicPolarityCompatible(tIdx: Int, fIdx: Int): Boolean {
            // Only enforce polarity when both Base and (Episodic) share the exact same display name
            if (targetCompactNames[tIdx] !in duplicatedBaseCompactNames) return true
            return targetIsEpisodicSplit[tIdx] == fileIsEpisodic[fIdx]
        }

        // ── TIER 1: Exact internal radioconf.ini key match (ignoring extension, case-insensitive) ──
        for (tIdx in eligibleTargets.indices) {
            val tKey = targetNormKeys[tIdx]
            if (tKey.isEmpty()) continue
            for (fIdx in validFiles.indices) {
                if (fIdx in usedFileIndices) continue
                if (fileNormKeys[fIdx] == tKey) {
                    matchedByTargetIdx[tIdx] = IconMatchResult(
                        target = eligibleTargets[tIdx],
                        file = validFiles[fIdx],
                        tier = IconMatchTier.EXACT_KEY
                    )
                    usedFileIndices.add(fIdx)
                    break
                }
            }
        }

        // ── TIER 2A: Exact normalized display name match (preserving FM decimals like 104.1 / 102.7) ──
        for (tIdx in eligibleTargets.indices) {
            if (tIdx in matchedByTargetIdx) continue
            val tCompact = targetCompactNames[tIdx]
            if (tCompact.length < 2) continue
            for (fIdx in validFiles.indices) {
                if (fIdx in usedFileIndices) continue
                if (!isEpisodicPolarityCompatible(tIdx, fIdx)) continue
                val fStemClean = EPISODIC_PAREN_REGEX.replace(fileStem(validFiles[fIdx].fileName), "")
                val fCompact = normalizeCompact(fStemClean)
                if (fCompact == tCompact || fileCompactNames[fIdx] == tCompact) {
                    matchedByTargetIdx[tIdx] = IconMatchResult(
                        target = eligibleTargets[tIdx],
                        file = validFiles[fIdx],
                        tier = IconMatchTier.NORMALIZED_NAME
                    )
                    usedFileIndices.add(fIdx)
                    break
                }
            }
        }

        // ── TIER 2B: Frequency-stripped normalized display name match ──
        for (tIdx in eligibleTargets.indices) {
            if (tIdx in matchedByTargetIdx) continue
            val tFreq = targetFreqStripped[tIdx]
            if (tFreq.length < 3) continue
            for (fIdx in validFiles.indices) {
                if (fIdx in usedFileIndices) continue
                if (!isEpisodicPolarityCompatible(tIdx, fIdx)) continue
                if (fileFreqStrippedNames[fIdx] == tFreq || fileCompactNames[fIdx] == tFreq) {
                    matchedByTargetIdx[tIdx] = IconMatchResult(
                        target = eligibleTargets[tIdx],
                        file = validFiles[fIdx],
                        tier = IconMatchTier.NORMALIZED_NAME
                    )
                    usedFileIndices.add(fIdx)
                    break
                }
            }
        }

        // ── TIER 3: Common fan-pack prefix/suffix cleanup ──
        for (tIdx in eligibleTargets.indices) {
            if (tIdx in matchedByTargetIdx) continue
            val tVariants = targetPackVariants[tIdx]
            if (tVariants.isEmpty()) continue
            for (fIdx in validFiles.indices) {
                if (fIdx in usedFileIndices) continue
                if (!isEpisodicPolarityCompatible(tIdx, fIdx)) continue
                val fVariants = filePackVariants[fIdx]
                if (fVariants.any { it.length >= 3 && it in tVariants }) {
                    matchedByTargetIdx[tIdx] = IconMatchResult(
                        target = eligibleTargets[tIdx],
                        file = validFiles[fIdx],
                        tier = IconMatchTier.CLEANED_PACK_NAME
                    )
                    usedFileIndices.add(fIdx)
                    break
                }
            }
        }

        // Preserve original target ordering in results
        val matches = ArrayList<IconMatchResult>(matchedByTargetIdx.size)
        val unmatched = ArrayList<IconMatchTarget>(eligibleTargets.size - matchedByTargetIdx.size)
        for (tIdx in eligibleTargets.indices) {
            val hit = matchedByTargetIdx[tIdx]
            if (hit != null) matches.add(hit) else unmatched.add(eligibleTargets[tIdx])
        }

        return IconAutoMatchSummary(
            matches = matches,
            unmatchedTargets = unmatched,
            skippedExistingCount = skippedExisting,
            eligibleTargetCount = eligibleTargets.size
        )
    }
}
