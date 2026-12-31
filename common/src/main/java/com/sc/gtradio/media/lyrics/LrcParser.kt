package com.sc.gtradio.media.lyrics

import kotlin.math.abs

data class LyricLine(
    val timeMs: Long,
    val text: String
)

data class LyricsDocument(
    val syncedLines: List<LyricLine>,
    val plainLines: List<String>,
    val instrumental: Boolean,
    val sourceDurationSec: Double?,
    val provider: String = "LRCLIB"
)

/**
 * Pure-Kotlin LRC parser and binary-search line-by-line sync engine.
 *
 * - Supports standard `[mm:ss.xx]`, `[mm:ss.xxx]`, `[mm:ss.x]`, and `[mm:ss]` tags.
 * - Expands multi-timestamp lines (`[00:12.00][01:05.50]Chorus`) and sorts ascending by `timeMs`.
 * - Honors `[offset:±ms]` header tags when present.
 * - Strips Enhanced LRC inline word timing tags (`<mm:ss.xx>`) so lines render as clean text
 *   (strictly line-by-line sync, never word-by-word karaoke).
 */
object LrcParser {

    const val SYNC_DURATION_TOLERANCE_SEC = 5.0

    private val LINE_TIMESTAMP_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val ENHANCED_WORD_TAG_REGEX = Regex("""<\d{1,3}:\d{2}(?:[.:]\d{1,3})?>""")
    private val OFFSET_TAG_REGEX = Regex("""^\[offset:\s*([+-]?\d+)\s*]$""", RegexOption.IGNORE_CASE)
    private val METADATA_HEADER_REGEX = Regex(
        """^\[(ar|ti|al|by|length|re|ve|au|lr):.*]$""",
        RegexOption.IGNORE_CASE
    )
    private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")

    /**
     * Parses raw LRC synced text and/or plain lyrics text into a clean [LyricsDocument].
     */
    fun parseLrc(
        syncedLrc: String?,
        plainLyrics: String? = null,
        instrumental: Boolean = false,
        sourceDurationSec: Double? = null,
        provider: String = "LRCLIB"
    ): LyricsDocument {
        if (instrumental) {
            return LyricsDocument(
                syncedLines = emptyList(),
                plainLines = emptyList(),
                instrumental = true,
                sourceDurationSec = sourceDurationSec,
                provider = provider
            )
        }

        var headerOffsetMs = 0L
        val rawTimedEntries = ArrayList<Pair<Long, String>>()

        if (!syncedLrc.isNullOrBlank()) {
            val lines = syncedLrc.split('\n')
            // First pass for [offset:±ms] so header order never breaks timing
            for (raw in lines) {
                val trimmed = raw.trimEnd('\r').trim()
                val offsetMatch = OFFSET_TAG_REGEX.matchEntire(trimmed)
                if (offsetMatch != null) {
                    headerOffsetMs = offsetMatch.groupValues[1].toLongOrNull() ?: 0L
                }
            }

            for (raw in lines) {
                val trimmed = raw.trimEnd('\r').trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith(";")) continue
                if (OFFSET_TAG_REGEX.matches(trimmed) || METADATA_HEADER_REGEX.matches(trimmed)) continue

                val matches = LINE_TIMESTAMP_REGEX.findAll(trimmed).toList()
                if (matches.isEmpty()) continue

                // Extract lyric body after stripping all leading/inline [mm:ss.xx] timestamps
                val withoutLineTags = LINE_TIMESTAMP_REGEX.replace(trimmed, "")
                val cleanedText = stripEnhancedWordTags(withoutLineTags)
                if (cleanedText.isEmpty()) continue

                for (m in matches) {
                    val mins = m.groupValues[1].toLongOrNull() ?: continue
                    val secs = m.groupValues[2].toLongOrNull() ?: continue
                    val fracStr = m.groupValues.getOrNull(3).orEmpty()
                    val fracMs = when (fracStr.length) {
                        0 -> 0L
                        1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                        2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                        else -> fracStr.take(3).toLongOrNull() ?: 0L
                    }
                    val rawMs = (mins * 60_000L) + (secs * 1_000L) + fracMs
                    // Per LRC specification: positive [offset:+ms] shifts lyrics earlier
                    val adjustedMs = (rawMs - headerOffsetMs).coerceAtLeast(0L)
                    rawTimedEntries.add(adjustedMs to cleanedText)
                }
            }
        }

        val sortedSynced = rawTimedEntries
            .sortedBy { it.first }
            .map { (ts, txt) -> LyricLine(timeMs = ts, text = txt) }

        val parsedPlain = if (!plainLyrics.isNullOrBlank()) {
            extractPlainLines(plainLyrics)
        } else {
            sortedSynced.map { it.text }
        }

        return LyricsDocument(
            syncedLines = sortedSynced,
            plainLines = parsedPlain,
            instrumental = false,
            sourceDurationSec = sourceDurationSec,
            provider = provider
        )
    }

    /**
     * Strips Enhanced LRC inline word timing tags (`<mm:ss.xx>` / `<mm:ss.xxx>`) cleanly while
     * preserving readable spacing.
     */
    fun stripEnhancedWordTags(raw: String): String {
        if (raw.isEmpty()) return ""
        val stripped = if (raw.indexOf('<') >= 0) {
            ENHANCED_WORD_TAG_REGEX.replace(raw, " ")
        } else {
            raw
        }
        return MULTI_SPACE_REGEX.replace(stripped.trim(), " ")
    }

    private fun extractPlainLines(rawPlain: String): List<String> {
        val rawList = rawPlain.split('\n').map { line ->
            val trimmedEnd = line.trimEnd('\r')
            if (trimmedEnd.startsWith(";gtradio_")) {
                ""
            } else {
                stripEnhancedWordTags(LINE_TIMESTAMP_REGEX.replace(trimmedEnd, ""))
            }
        }
        val firstNonBlank = rawList.indexOfFirst { it.isNotEmpty() }
        if (firstNonBlank < 0) return emptyList()
        val lastNonBlank = rawList.indexOfLast { it.isNotEmpty() }
        val result = ArrayList<String>(lastNonBlank - firstNonBlank + 1)
        var prevBlank = false
        for (i in firstNonBlank..lastNonBlank) {
            val l = rawList[i]
            if (l.isEmpty()) {
                if (!prevBlank) {
                    result.add("")
                    prevBlank = true
                }
            } else {
                result.add(l)
                prevBlank = false
            }
        }
        return result
    }

    /**
     * Binary search for the active lyric line index given [songPosMs] and user [offsetMs].
     *
     * Uses `effectivePosMs = songPosMs + offsetMs` and returns the highest index `i` with
     * `lines[i].timeMs <= effectivePosMs`, or `-1` before the first lyric line or on empty lists.
     */
    fun findActiveLineIndex(
        lines: List<LyricLine>,
        songPosMs: Long,
        offsetMs: Long = 0L
    ): Int {
        if (lines.isEmpty()) return -1
        val effectivePosMs = songPosMs + offsetMs
        if (effectivePosMs < lines[0].timeMs) return -1

        var low = 0
        var high = lines.lastIndex
        var ans = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].timeMs <= effectivePosMs) {
                ans = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return ans
    }

    /**
     * Determines whether time-synced highlighting should be active or fall back cleanly to
     * Plain Scrollable Lyrics.
     *
     * - Always `false` for empty synced lines, instrumental tracks, continuous mixes, or when the
     *   user explicitly chose Plain mode.
     * - When both actual track duration and source duration are known and the user has NOT set a
     *   manual offset, enforces a strict ±5.0s duration tolerance so trimmed radio cuts never
     *   highlight out of time.
     */
    fun shouldUseSyncedMode(
        doc: LyricsDocument,
        actualDurationMs: Long,
        isContinuousMix: Boolean,
        userForcedPlain: Boolean,
        hasManualOffset: Boolean
    ): Boolean {
        if (doc.syncedLines.isEmpty() || doc.instrumental || isContinuousMix || userForcedPlain) {
            return false
        }
        if (actualDurationMs > 0L && doc.sourceDurationSec != null && doc.sourceDurationSec > 0.0 && !hasManualOffset) {
            val actualSec = actualDurationMs / 1000.0
            if (abs(actualSec - doc.sourceDurationSec) > SYNC_DURATION_TOLERANCE_SEC) {
                return false
            }
        }
        return true
    }
}
