package com.sc.gtradio.media.rpf9

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Clean-room parser for unencrypted RPF9 text tables:
 * - RBF0 UI channel roster blocks
 * - 0DRP SIMD SwissTable string containers (main localized string pool + TrackID lookup pools)
 */
object Rpf9TextTableParser {

    private const val MAGIC_RBF0 = 0x30464252 // "RBF0" LE
    private const val MAGIC_0DRP = 0x50524430 // "0DRP" LE
    private const val SECTION_TYPE_SWISS_SLOTS = 0x00000101
    private const val POINTER_OFFSET_MASK = 0x0FFFFFFFL
    private const val GROUP_STRIDE_BYTES = 0x110

    private val CHANNEL_ID_REGEX = Regex("[a-z0-9_]{5,}")

    /**
     * Partial lowercase Jenkins one-at-a-time (JOAAT) 32-bit hash (before final avalanche).
     * Used by `speech2_common` voice context tables where variation suffixes (`_01.._NN`)
     * continue hashing from `partialContextHash`.
     */
    fun joaatPartial(text: String, seed: Int = 0): Int {
        var h = seed
        for (i in text.indices) {
            val ch = text[i]
            val lower = if (ch in 'A'..'Z') (ch.code + 32) else ch.code
            h += (lower and 0xFF)
            h += (h shl 10)
            h = h xor (h ushr 6)
        }
        return h
    }

    /**
     * Final avalanche step for Jenkins one-at-a-time (JOAAT) 32-bit hash.
     */
    fun joaatFinalize(partialHash: Int): Int {
        var h = partialHash
        h += (h shl 3)
        h = h xor (h ushr 11)
        h += (h shl 15)
        return h
    }

    /**
     * Lowercase Jenkins one-at-a-time (JOAAT) 32-bit hash used by RPF9 text and REL tables.
     */
    fun joaat(text: String): Int = joaatFinalize(joaatPartial(text, 0))

    /**
     * Extracts unique channel resource IDs (`radio_*`, `audio_mix_*`, `audio_podcast_*`)
     * from an uncompressed `RBF0` channel roster block.
     */
    fun parseChannelRosterRbf0(buf: ByteArray): List<String> {
        if (buf.size < 16) return emptyList()
        val magic = ByteBuffer.wrap(buf, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (magic != MAGIC_RBF0) return emptyList()

        val ascii = String(buf, StandardCharsets.ISO_8859_1)
        val out = LinkedHashSet<String>()
        for (match in CHANNEL_ID_REGEX.findAll(ascii)) {
            val token = match.value
            if (token == "radio_menu_feedback") continue
            if (token.startsWith("radio_") ||
                token.startsWith("audio_mix_") ||
                token.startsWith("audio_podcast_")
            ) {
                out.add(token)
            }
        }
        return out.sorted()
    }

    /**
     * Returns true if [buf] begins with a valid `0DRP` resource header (`0DRP` magic at +0x10).
     */
    fun is0drpHeader(buf: ByteArray): Boolean {
        if (buf.size < 20) return false
        return buf[16] == '0'.code.toByte() &&
            buf[17] == 'D'.code.toByte() &&
            buf[18] == 'R'.code.toByte() &&
            buf[19] == 'P'.code.toByte()
    }

    /**
     * Checks whether any section descriptor in a `0DRP` header references virtual memory
     * at or past [buf.size], indicating an immediately-following string pool zlib stream
     * must be concatenated before parsing.
     */
    fun needsTrailingStringPool(buf: ByteArray): Boolean {
        if (buf.size < 64 || !is0drpHeader(buf)) return false
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val secTblOff = (bb.getLong(0x38) and POINTER_OFFSET_MASK).toInt()
        val secEndOff = (bb.getLong(0x08) and POINTER_OFFSET_MASK).toInt()
        if (secTblOff < 0 || secEndOff <= secTblOff || secEndOff > buf.size) return false
        val numSections = (secEndOff - secTblOff) / 16
        for (i in 0 until numSections) {
            val secOff = (bb.getLong(secTblOff + i * 16 + 8) and POINTER_OFFSET_MASK).toInt()
            if (secOff >= buf.size) return true
        }
        return false
    }

    /**
     * Parses a complete `0DRP` SIMD SwissTable resource (either self-contained or
     * index + concatenated trailing string pool) into a `hash -> UTF-8 string` map.
     */
    fun parse0drpSwissTable(buf: ByteArray): HashMap<Int, String> {
        val result = HashMap<Int, String>()
        if (buf.size < 64 || !is0drpHeader(buf)) return result

        val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
        val secTblOff = (bb.getLong(0x38) and POINTER_OFFSET_MASK).toInt()
        val secEndOff = (bb.getLong(0x08) and POINTER_OFFSET_MASK).toInt()
        if (secTblOff < 0 || secEndOff <= secTblOff || secEndOff > buf.size) return result
        if ((secEndOff - secTblOff) % 16 != 0) return result

        val numSections = (secEndOff - secTblOff) / 16
        if (numSections <= 0 || numSections > 64) return result

        val sectionOffsets = IntArray(numSections + 1) { -1 }
        var slotBase = -1
        var slotSize = 0
        for (i in 0 until numSections) {
            val base = secTblOff + i * 16
            val type = bb.getInt(base)
            val size = bb.getInt(base + 4)
            val off = (bb.getLong(base + 8) and POINTER_OFFSET_MASK).toInt()
            sectionOffsets[i + 1] = off
            if (type == SECTION_TYPE_SWISS_SLOTS) {
                slotBase = off
                slotSize = size
            }
        }
        if (slotBase < 0 || slotSize <= 0 || slotBase + slotSize > buf.size) return result

        fun resolvePackedPointer(packed: Long): Int {
            val secId = (packed and 0xFFFFFL).toInt()
            if (secId <= 0 || secId > numSections) return -1
            val baseOff = sectionOffsets[secId]
            if (baseOff < 0) return -1
            val byteOff = (packed ushr 20).toInt()
            if (byteOff < 0) return -1
            return baseOff + byteOff
        }

        val numGroups = slotSize / GROUP_STRIDE_BYTES
        val bufLen = buf.size
        for (g in 0 until numGroups) {
            val gOff = slotBase + g * GROUP_STRIDE_BYTES
            for (k in 0 until 16) {
                val ctrl = buf[gOff + k].toInt() and 0xFF
                if (ctrl < 0x80) {
                    val slotOff = gOff + 16 + k * 16
                    if (slotOff + 16 > bufLen) continue
                    val keyHash = bb.getInt(slotOff)
                    val valPtr = bb.getLong(slotOff + 8)
                    val valOff = resolvePackedPointer(valPtr)
                    if (valOff < 0 || valOff + 16 > bufLen) continue
                    val strPtr = bb.getLong(valOff + 8)
                    val strOff = resolvePackedPointer(strPtr)
                    if (strOff < 0 || strOff >= bufLen) continue
                    var end = strOff
                    while (end < bufLen && buf[end] != 0.toByte()) {
                        end++
                    }
                    result[keyHash] = String(buf, strOff, end - strOff, StandardCharsets.UTF_8)
                }
            }
        }
        return result
    }

    /**
     * Checks whether a byte sequence contains a 32-bit little-endian integer.
     * Useful as a fast pre-filter before fully expanding a SwissTable.
     */
    fun containsIntLe(buf: ByteArray, value: Int): Boolean {
        val b0 = (value and 0xFF).toByte()
        val b1 = ((value ushr 8) and 0xFF).toByte()
        val b2 = ((value ushr 16) and 0xFF).toByte()
        val b3 = ((value ushr 24) and 0xFF).toByte()
        val limit = buf.size - 4
        var i = 0
        while (i <= limit) {
            if (buf[i] == b0 && buf[i + 1] == b1 && buf[i + 2] == b2 && buf[i + 3] == b3) {
                return true
            }
            i++
        }
        return false
    }

    /**
     * Checks whether [buf] contains an ASCII byte needle.
     */
    fun containsAscii(buf: ByteArray, needle: String): Boolean {
        val nBytes = needle.toByteArray(StandardCharsets.US_ASCII)
        if (nBytes.isEmpty() || buf.size < nBytes.size) return false
        val first = nBytes[0]
        val limit = buf.size - nBytes.size
        var i = 0
        while (i <= limit) {
            if (buf[i] == first) {
                var matched = true
                for (j in 1 until nBytes.size) {
                    if (buf[i + j] != nBytes[j]) {
                        matched = false
                        break
                    }
                }
                if (matched) return true
            }
            i++
        }
        return false
    }

    /**
     * Resolves all `<id>S` (title) and `<id>A` (artist) entries from a TrackID `0DRP` table
     * into compact `Int -> String` maps keyed by integer TrackID.
     */
    fun extractTrackIdMaps(rawTable: Map<Int, String>): Pair<HashMap<Int, String>, HashMap<Int, String>> {
        val titles = HashMap<Int, String>(1024)
        val artists = HashMap<Int, String>(1024)
        if (rawTable.isEmpty()) return Pair(titles, artists)

        for (id in 1..20_000) {
            rawTable[joaat("${id}s")]?.let { titles[id] = it }
            rawTable[joaat("${id}a")]?.let { artists[id] = it }
        }
        return Pair(titles, artists)
    }

    /**
     * Fills any missing `<id>S` (title) and `<id>A` (artist) TrackID entries from a secondary
     * localized `0DRP` string table without overwriting entries already present in the primary
     * TrackID string pool.
     */
    fun mergeMissingTrackIdEntries(
        primaryTitles: Map<Int, String>,
        primaryArtists: Map<Int, String>,
        fallbackTable: Map<Int, String>,
        candidateIds: Iterable<Int> = 1..20_000
    ): Pair<HashMap<Int, String>, HashMap<Int, String>> {
        val mergedTitles = HashMap<Int, String>(primaryTitles.size + 16).apply { putAll(primaryTitles) }
        val mergedArtists = HashMap<Int, String>(primaryArtists.size + 16).apply { putAll(primaryArtists) }
        if (fallbackTable.isEmpty()) return Pair(mergedTitles, mergedArtists)

        for (id in candidateIds) {
            if (id <= 0) continue
            if (!mergedTitles.containsKey(id)) {
                fallbackTable[joaat("${id}s")]?.takeIf { it.isNotEmpty() }?.let { mergedTitles[id] = it }
            }
            if (!mergedArtists.containsKey(id)) {
                fallbackTable[joaat("${id}a")]?.takeIf { it.isNotEmpty() }?.let { mergedArtists[id] = it }
            }
        }
        return Pair(mergedTitles, mergedArtists)
    }

    enum class LooseTextFileKind {
        NONE,
        CHANNEL_ROSTER_RBF0,
        ENGLISH_MAIN_0DRP,
        TRACKID_INDEX_0DRP,
        TRACKID_STRINGS_CANDIDATE
    }

    /**
     * Classifies a loose decoded text binary purely by magic/header and size (independent of
     * filenames), supporting `RBF0` channel rosters, large `0DRP` main string tables, small `0DRP`
     * TrackID indices, and companion NUL-delimited TrackID string pools.
     */
    fun classifyLooseTextHeader(
        headBytes: ByteArray,
        fileSize: Long,
        fileName: String = ""
    ): LooseTextFileKind {
        if (headBytes.size >= 4 &&
            headBytes[0] == 'R'.code.toByte() &&
            headBytes[1] == 'B'.code.toByte() &&
            headBytes[2] == 'F'.code.toByte() &&
            headBytes[3] == '0'.code.toByte()
        ) {
            return LooseTextFileKind.CHANNEL_ROSTER_RBF0
        }
        if (is0drpHeader(headBytes)) {
            return if (fileSize > 1_000_000L) {
                LooseTextFileKind.ENGLISH_MAIN_0DRP
            } else {
                LooseTextFileKind.TRACKID_INDEX_0DRP
            }
        }
        if (fileName.equals("trackid_strings.bin", ignoreCase = true)) {
            return LooseTextFileKind.TRACKID_STRINGS_CANDIDATE
        }
        if (fileSize in 4_096L..512_000L && headBytes.size >= 32) {
            // Companion TrackID string pool: UTF-8/ASCII NUL-terminated entries without binary magic
            var nulCount = 0
            var controlCount = 0
            for (b in headBytes) {
                val u = b.toInt() and 0xFF
                if (u == 0) {
                    nulCount++
                } else if (u < 0x20 && u != 0x09 && u != 0x0A && u != 0x0D) {
                    controlCount++
                }
            }
            if (nulCount >= 1 && controlCount == 0) {
                return LooseTextFileKind.TRACKID_STRINGS_CANDIDATE
            }
        }
        return LooseTextFileKind.NONE
    }

    /**
     * Parses a pre-extracted loose `text_bundle/` set (`channel_roster_rbf0.bin`,
     * `english_main.bin`, `trackid_index.bin`, `trackid_strings.bin`) into a complete
     * [Rpf9TextBundle] without needing `data.rpf`.
     */
    fun loadTextBundleFromRawBytes(
        channelRosterBytes: ByteArray?,
        englishMainBytes: ByteArray?,
        trackIdIndexBytes: ByteArray?,
        trackIdStringsBytes: ByteArray?
    ): Rpf9TextBundle {
        val rosterIds = channelRosterBytes?.let { parseChannelRosterRbf0(it) }.orEmpty()
        val displayNames = englishMainBytes?.let { parse0drpSwissTable(it) }.orEmpty()

        var trackTitles: Map<Int, String> = emptyMap()
        var trackArtists: Map<Int, String> = emptyMap()
        if (trackIdIndexBytes != null && trackIdIndexBytes.isNotEmpty()) {
            val combined = if (trackIdStringsBytes != null && trackIdStringsBytes.isNotEmpty() &&
                needsTrailingStringPool(trackIdIndexBytes)
            ) {
                ByteArray(trackIdIndexBytes.size + trackIdStringsBytes.size).also {
                    System.arraycopy(trackIdIndexBytes, 0, it, 0, trackIdIndexBytes.size)
                    System.arraycopy(trackIdStringsBytes, 0, it, trackIdIndexBytes.size, trackIdStringsBytes.size)
                }
            } else {
                trackIdIndexBytes
            }
            val rawTracks = parse0drpSwissTable(combined)
            val (tMap, aMap) = extractTrackIdMaps(rawTracks)
            trackTitles = tMap
            trackArtists = aMap
        }

        val (mergedTitles, mergedArtists) = mergeMissingTrackIdEntries(
            primaryTitles = trackTitles,
            primaryArtists = trackArtists,
            fallbackTable = displayNames
        )
        return Rpf9TextBundle(
            channelRosterIds = rosterIds,
            displayNamesByHash = displayNames,
            trackTitlesById = mergedTitles,
            trackArtistsById = mergedArtists
        )
    }
}

/**
 * Aggregated unencrypted text data discovered from `data.rpf`.
 */
data class Rpf9TextBundle(
    val channelRosterIds: List<String> = emptyList(),
    val displayNamesByHash: Map<Int, String> = emptyMap(),
    val trackTitlesById: Map<Int, String> = emptyMap(),
    val trackArtistsById: Map<Int, String> = emptyMap()
) {
    fun resolveDisplayName(hash: Int): String? = displayNamesByHash[hash]?.takeIf { it.isNotBlank() }

    fun resolveTrackTitle(trackId: Int): String? = trackTitlesById[trackId]?.takeIf { it.isNotBlank() }

    fun resolveTrackArtist(trackId: Int): String? = trackArtistsById[trackId]?.takeIf { it.isNotBlank() }
}
