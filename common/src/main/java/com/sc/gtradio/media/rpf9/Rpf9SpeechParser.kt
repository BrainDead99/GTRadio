package com.sc.gtradio.media.rpf9

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Functional speech categories resolved from `speech2_common` v18 voice context tables
 * and track `cid=12` ASCII hints for resident non-streamed `0x76` radio speech banks.
 */
enum class Rpf9SpeechCategory {
    TRACK_INTRO,
    TRACK_OUTRO,
    GENERIC_INTRO,
    GENERIC_OUTRO,
    TOD_MORNING,
    TOD_AFTERNOON,
    TOD_EVENING,
    TO_NIGHT,
    TO_DAY,
    WEATHER_GOOD,
    WEATHER_BAD,
    TO_NEWS,
    TO_ADS,
    OTHER
}

/**
 * Indexed single speech wave inside a resident non-streamed `0x76` wave-bank `ADAT`.
 * Always scoped per station and identified by `(fileIndex, adatOffset, waveIndex)` — never
 * by a flat global `h29` map (generic context hashes repeat across multiple banks).
 */
data class Rpf9SpeechWaveEntry(
    val fileIndex: Int,
    val adatOffset: Long,
    val waveIndex: Int,
    val hash29: Int,
    val dataRelOffset: Int,
    val dataSize: Int,
    val totalFrames: Long,
    val sampleRate: Int,
    val channels: Int,
    val category: Rpf9SpeechCategory,
    val targetTrackKey: Int = 0
) {
    val durationMs: Long
        get() = if (sampleRate > 0) (totalFrames * 1000L) / sampleRate.toLong() else 0L
}

/**
 * Clean-room binary parser and classifier for gen4-rpf9 `speech2_common` (v18) Voice Context
 * Tables and resident `0x76` radio speech wave banks.
 */
object Rpf9SpeechParser {

    const val REL_VERSION_SPEECH2 = 18
    const val MAX_RADIO_BANK_INDEX = 29
    private const val MAX_DIRECT_TRACK_VARIATIONS = 8

    // Global partial JOAAT context hashes (before final avalanche)
    val PARTIAL_DJ_INTRO = Rpf9TextTableParser.joaatPartial("dj_intro")
    val PARTIAL_DJ_OUTRO = Rpf9TextTableParser.joaatPartial("dj_outro")
    val PARTIAL_DJ_TO_NEWS = Rpf9TextTableParser.joaatPartial("dj_to_news")
    val PARTIAL_DJ_TO_ADS = Rpf9TextTableParser.joaatPartial("dj_to_ads")
    val PARTIAL_DJ_TOD_MORNING = Rpf9TextTableParser.joaatPartial("dj_tod_morning")
    val PARTIAL_DJ_TOD_AFTERNOON = Rpf9TextTableParser.joaatPartial("dj_tod_afternoon")
    val PARTIAL_DJ_TOD_EVENING = Rpf9TextTableParser.joaatPartial("dj_tod_evening")
    val PARTIAL_DJ_TO_NIGHT = Rpf9TextTableParser.joaatPartial("dj_to_night")
    val PARTIAL_DJ_TO_DAY = Rpf9TextTableParser.joaatPartial("dj_to_day")
    val PARTIAL_DJ_WEATHER_GOOD = Rpf9TextTableParser.joaatPartial("dj_weather_good")
    val PARTIAL_DJ_WEATHER_BAD = Rpf9TextTableParser.joaatPartial("dj_weather_bad")

    private val GLOBAL_PARTIAL_TO_CATEGORY: Map<Int, Rpf9SpeechCategory> = mapOf(
        PARTIAL_DJ_INTRO to Rpf9SpeechCategory.GENERIC_INTRO,
        PARTIAL_DJ_OUTRO to Rpf9SpeechCategory.GENERIC_OUTRO,
        PARTIAL_DJ_TO_NEWS to Rpf9SpeechCategory.TO_NEWS,
        PARTIAL_DJ_TO_ADS to Rpf9SpeechCategory.TO_ADS,
        PARTIAL_DJ_TOD_MORNING to Rpf9SpeechCategory.TOD_MORNING,
        PARTIAL_DJ_TOD_AFTERNOON to Rpf9SpeechCategory.TOD_AFTERNOON,
        PARTIAL_DJ_TOD_EVENING to Rpf9SpeechCategory.TOD_EVENING,
        PARTIAL_DJ_TO_NIGHT to Rpf9SpeechCategory.TO_NIGHT,
        PARTIAL_DJ_TO_DAY to Rpf9SpeechCategory.TO_DAY,
        PARTIAL_DJ_WEATHER_GOOD to Rpf9SpeechCategory.WEATHER_GOOD,
        PARTIAL_DJ_WEATHER_BAD to Rpf9SpeechCategory.WEATHER_BAD
    )

    data class SpeechContextEntry(
        val partialContextHash: Int,
        val bankIndex: Int,
        val numVariations: Int
    )

    data class SpeechVoiceTable(
        val voiceHash: Int,
        val bankIndex: Int,
        val contexts: List<SpeechContextEntry>
    ) {
        fun expandAllWaveHashes29(): HashSet<Int> {
            val out = HashSet<Int>(contexts.size * 4)
            for (ctx in contexts) {
                val expanded = expandContextWaveHashes29(ctx.partialContextHash, ctx.numVariations)
                for (h in expanded) out.add(h)
            }
            return out
        }
    }

    /**
     * Derives all 29-bit wave hashes for a `(partialContextHash, numVariations)` context entry:
     * `wave_h29(v) = joaatFinalize(joaatPartial(f"_{v:02d}", partialContextHash)) & 0x1FFFFFFF`.
     */
    fun expandContextWaveHashes29(partialContextHash: Int, numVariations: Int): IntArray {
        val count = numVariations.coerceIn(0, 99)
        if (count == 0) return IntArray(0)
        return IntArray(count) { idx ->
            val v = idx + 1
            val suffix = if (v < 10) "_0$v" else "_$v"
            val full = Rpf9TextTableParser.joaatFinalize(
                Rpf9TextTableParser.joaatPartial(suffix, partialContextHash)
            )
            full and 0x1FFFFFFF
        }
    }

    /**
     * Parses a `speech2_common` v18 REL container into a `voiceHash -> SpeechVoiceTable` map.
     * Unlike `music_common`/`sounds_common`, v18 speech REL containers terminate immediately after
     * the `(nameHash, relOffset)` object directory with no relocation/external patch tables.
     *
     * When [filterVoiceHashes] is non-null or [radioBanksOnly] is true, skips non-radio voices
     * in O(1) per object without allocating context lists.
     */
    fun parseSpeech2Rel(
        data: ByteArray,
        filterVoiceHashes: Set<Int>? = null,
        radioBanksOnly: Boolean = false
    ): Map<Int, SpeechVoiceTable> {
        if (data.size < 32) return emptyMap()
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.getInt(0)
        val dataSize = bb.getInt(4)
        if (version != REL_VERSION_SPEECH2) return emptyMap()
        if (dataSize <= 0 || 8L + dataSize.toLong() + 12L > data.size.toLong()) return emptyMap()

        var p = 8 + dataSize
        if (p + 4 > data.size) return emptyMap()
        val sec1Len = bb.getInt(p); p += 4
        if (sec1Len < 0 || p + sec1Len > data.size) return emptyMap()
        p += sec1Len

        if (p + 4 > data.size) return emptyMap()
        val sec2Len = bb.getInt(p); p += 4
        if (sec2Len < 0 || p + sec2Len > data.size) return emptyMap()
        p += sec2Len

        if (p + 4 > data.size) return emptyMap()
        val numObjs = bb.getInt(p); p += 4
        if (numObjs <= 0 || p.toLong() + numObjs.toLong() * 8L > data.size.toLong()) return emptyMap()

        val rawHashes = IntArray(numObjs)
        val rawOffsets = IntArray(numObjs)
        for (i in 0 until numObjs) {
            rawHashes[i] = bb.getInt(p)
            rawOffsets[i] = bb.getInt(p + 4)
            p += 8
        }

        val order = Array(numObjs) { it }
        order.sortWith { a, b -> rawOffsets[a].compareTo(rawOffsets[b]) }

        val result = LinkedHashMap<Int, SpeechVoiceTable>(64)
        for (i in 0 until numObjs) {
            val idx = order[i]
            val voiceHash = rawHashes[idx]
            val startRel = rawOffsets[idx]
            val nextRel = if (i + 1 < numObjs) rawOffsets[order[i + 1]] else dataSize
            val objSize = (nextRel - startRel).coerceAtLeast(0)
            if (objSize < 12) continue

            val absOff = 8 + startRel
            if (absOff + 12 > data.size) continue
            val numCtx = bb.getInt(absOff)
            if (numCtx <= 0 || numCtx > 10_000 || 4 + numCtx * 8 > objSize) continue

            val firstBankIdx = bb.getShort(absOff + 8).toInt() and 0xFFFF
            val matchesFilter = filterVoiceHashes == null || voiceHash in filterVoiceHashes
            val matchesRadioRange = firstBankIdx in 1..MAX_RADIO_BANK_INDEX
            if (radioBanksOnly && !matchesRadioRange && (filterVoiceHashes == null || voiceHash !in filterVoiceHashes)) {
                continue
            }
            if (!radioBanksOnly && !matchesFilter) {
                continue
            }

            val contexts = ArrayList<SpeechContextEntry>(numCtx)
            var minBank = Int.MAX_VALUE
            for (c in 0 until numCtx) {
                val base = absOff + 4 + c * 8
                val partialHash = bb.getInt(base)
                val bankIdx = bb.getShort(base + 4).toInt() and 0xFFFF
                val numVar = bb.getShort(base + 6).toInt() and 0xFFFF
                if (bankIdx < minBank) minBank = bankIdx
                contexts.add(SpeechContextEntry(partialHash, bankIdx, numVar))
            }
            result[voiceHash] = SpeechVoiceTable(
                voiceHash = voiceHash,
                bankIndex = if (minBank == Int.MAX_VALUE) 0 else minBank,
                contexts = contexts
            )
        }
        return result
    }

    /**
     * Deterministic speech binding key for a music clip, matching track-specific `dj_intro_<X>`
     * and `dj_outro_<X>` waves cleanly across clean/dirty variants and offline fallback modes.
     */
    fun speechTrackKey(clip: Rpf9ClipEntry): Int {
        val hint = clip.asciiHint.trim()
        if (hint.isNotEmpty()) return Rpf9TextTableParser.joaat(hint)
        val tid = clip.primaryTrackId
        if (tid > 1 && tid != Rpf9ClipEntry.SENTINEL_EMPTY_TRACKID) return tid
        return clip.soundHash
    }

    /**
     * Generates normalized candidate `<X>` tokens for `dj_intro_<X>` / `dj_outro_<X>` lookup.
     */
    fun buildTrackContextTokens(asciiHint: String, localizedTitle: String = ""): List<String> {
        val out = LinkedHashSet<String>(4)
        val trimmedHint = asciiHint.trim()
        if (trimmedHint.isNotEmpty()) {
            out.add(trimmedHint)
            val under = trimmedHint.replace(' ', '_')
            out.add(under)
            val noDsc = under.removeSuffix("_DSC")
            if (noDsc.isNotEmpty()) out.add(noDsc)
            val alnum = NON_ALNUM_REGEX.replace(trimmedHint, "_").trim('_')
            if (alnum.isNotEmpty()) out.add(alnum)
        }
        val trimmedTitle = localizedTitle.trim()
        if (trimmedTitle.isNotEmpty()) {
            val normTitle = NON_ALNUM_REGEX.replace(trimmedTitle, "_").trim('_')
            if (normTitle.isNotEmpty()) out.add(normTitle)
        }
        return out.toList()
    }

    /**
     * Classifies every Opus wave inside a single resident `0x76` bank ADAT using:
     * 1. Matched `speech2_common` [voiceTable] context entries (global & track-specific), and
     * 2. Direct `dj_intro_<X>_01..08` / `dj_outro_<X>_01..08` hash matching against the station's
     *    tracks (which also resolves unregistered waves and unlockable banks cleanly).
     */
    fun classifyBankWaves(
        fileIndex: Int,
        adatOffset: Long,
        bankWaves: List<Rpf9AdatParser.BankWaveHeader>,
        voiceTable: SpeechVoiceTable?,
        stationMusicClips: List<Rpf9ClipEntry>,
        trackTitlesById: Map<Int, String>
    ): List<Rpf9SpeechWaveEntry> {
        if (bankWaves.isEmpty()) return emptyList()

        // 1. Build partial-context -> (category, targetTrackKey) and direct h29 -> (category, targetTrackKey)
        val trackPartialMap = HashMap<Int, Pair<Rpf9SpeechCategory, Int>>(stationMusicClips.size * 6)
        val directWaveH29Map = HashMap<Int, Pair<Rpf9SpeechCategory, Int>>(stationMusicClips.size * 12)

        for (clip in stationMusicClips) {
            val trackKey = speechTrackKey(clip)
            val locTitle = if (clip.primaryTrackId > 1) trackTitlesById[clip.primaryTrackId].orEmpty() else ""
            val tokens = buildTrackContextTokens(clip.asciiHint, locTitle)
            for (tok in tokens) {
                val pIntro = Rpf9TextTableParser.joaatPartial("dj_intro_$tok")
                val pOutro = Rpf9TextTableParser.joaatPartial("dj_outro_$tok")
                trackPartialMap.putIfAbsent(pIntro, Rpf9SpeechCategory.TRACK_INTRO to trackKey)
                trackPartialMap.putIfAbsent(pOutro, Rpf9SpeechCategory.TRACK_OUTRO to trackKey)

                for (h29 in expandContextWaveHashes29(pIntro, MAX_DIRECT_TRACK_VARIATIONS)) {
                    directWaveH29Map.putIfAbsent(h29, Rpf9SpeechCategory.TRACK_INTRO to trackKey)
                }
                for (h29 in expandContextWaveHashes29(pOutro, MAX_DIRECT_TRACK_VARIATIONS)) {
                    directWaveH29Map.putIfAbsent(h29, Rpf9SpeechCategory.TRACK_OUTRO to trackKey)
                }
            }
        }

        // 2. Build voice-scoped wave h29 -> (category, targetTrackKey) from speech2_common contexts
        val voiceWaveMap = HashMap<Int, Pair<Rpf9SpeechCategory, Int>>(bankWaves.size * 2)
        if (voiceTable != null) {
            for (ctx in voiceTable.contexts) {
                val resolved: Pair<Rpf9SpeechCategory, Int> =
                    GLOBAL_PARTIAL_TO_CATEGORY[ctx.partialContextHash]?.let { it to 0 }
                        ?: trackPartialMap[ctx.partialContextHash]
                        ?: (Rpf9SpeechCategory.OTHER to 0)
                for (h29 in expandContextWaveHashes29(ctx.partialContextHash, ctx.numVariations)) {
                    voiceWaveMap.putIfAbsent(h29, resolved)
                }
            }
        } else {
            // Fallback when speech2_common is absent: expand all 11 global prefixes up to 64 variations
            for ((partialHash, cat) in GLOBAL_PARTIAL_TO_CATEGORY) {
                for (h29 in expandContextWaveHashes29(partialHash, 64)) {
                    voiceWaveMap.putIfAbsent(h29, cat to 0)
                }
            }
        }

        // 3. Classify every wave in this bank
        val out = ArrayList<Rpf9SpeechWaveEntry>(bankWaves.size)
        for (w in bankWaves) {
            val fromVoice = voiceWaveMap[w.hash29]
            val resolved = when {
                fromVoice != null && fromVoice.first != Rpf9SpeechCategory.OTHER -> fromVoice
                directWaveH29Map.containsKey(w.hash29) -> directWaveH29Map[w.hash29]!!
                fromVoice != null -> fromVoice
                else -> Rpf9SpeechCategory.OTHER to 0
            }
            out.add(
                Rpf9SpeechWaveEntry(
                    fileIndex = fileIndex,
                    adatOffset = adatOffset,
                    waveIndex = w.waveIndex,
                    hash29 = w.hash29,
                    dataRelOffset = w.dataRelOffset,
                    dataSize = w.dataSize,
                    totalFrames = w.totalFrames,
                    sampleRate = w.sampleRate,
                    channels = w.channels,
                    category = resolved.first,
                    targetTrackKey = resolved.second
                )
            )
        }
        return out
    }

    private val NON_ALNUM_REGEX = Regex("[^A-Za-z0-9]+")
}
