package com.sc.gtradio.media.rpf9

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Clean-room binary parser for gen4-rpf9 `.rel` audio configuration containers
 * (`music_common` v86 and `sounds_common` v166).
 */
object Rpf9RelParser {

    const val REL_VERSION_MUSIC = 86
    const val REL_VERSION_SOUNDS = 166
    const val EXT_FLAG_GAME = 0x01
    const val EXT_FLAG_SOUNDS = 0x02
    const val EXT_FLAG_MUSIC = 0x04

    // Music REL class IDs
    private const val MUSIC_CID_TRACK_ARRAY = 2
    private const val MUSIC_CID_ARTIST = 7
    private const val MUSIC_CID_TRACK_METADATA = 12
    private const val MUSIC_CID_STATION_LIST = 14
    private const val MUSIC_CID_TRACK_SETTINGS = 15
    private const val MUSIC_CID_STATION_SETTINGS = 16
    private const val MUSIC_CID_TRACK_LIST = 17
    private const val MUSIC_CID_DJ_SELECTOR = 31
    private const val MUSIC_CID_DJ_VOICE = 56

    // Sounds REL class IDs
    private const val SOUNDS_CID_STREAMING_SOUND = 8
    private const val SOUNDS_CID_STREAM_CONTAINER = 12

    // Station visibility flag (bit 4 set => hidden/ambient/unlocked-only station)
    private const val STATION_FLAG_HIDDEN = 0x10

    // Shared pool TrackList hashes
    const val SHARED_ADVERTS_TL_HASH = 0x2CF0F78D
    const val SHARED_NEWS_TL_HASH = 0x5E40D848

    // Standalone Podcast show TrackList hashes (preserved for future podcast browsing)
    val PODCAST_SHOW_TL_HASHES: List<Pair<String, Int>> = listOf(
        "audio_podcast_drunk_kings" to 0x675D1C94,
        "audio_podcast_final_act" to 0x2891DEAD,
        "audio_podcast_fmm" to 0x998B5B69.toInt(),
        "audio_podcast_the_safe_trap" to 0x8D484276.toInt(),
        "audio_podcast_vc_true_stories" to 0xC68C15F3.toInt()
    )

    // Standalone Club / Venue Mix TrackList hashes (resolved filename-agnostically from music_common)
    const val STANDALONE_MIX_TL_HASH = 0xF86C6B86.toInt()
    const val CLUB_MIX_HAITIAN_TL_HASH = STANDALONE_MIX_TL_HASH
    const val CLUB_MIX_THE_VAULT_TL_HASH = 0xD63F2D50.toInt()
    const val CLUB_MIX_JOH_BODEGA_TL_HASH = 0x3A1BD130
    const val CLUB_MIX_JOH_TRACKS_TL_HASH = 0xA618519A.toInt()
    const val CLUB_MIX_VYB_TL_HASH = 0x24EB0B39
    val CLUB_MIX_GIORGIO_TL_HASHES: IntArray = intArrayOf(
        0x79AF24A8,
        0x8771C02D.toInt(),
        0xCA9A8023.toInt(),
        0xD7A02EB6.toInt()
    )

    // Track category hashes (music_common cid=28)
    val CAT_MUSIC = Rpf9TextTableParser.joaat("radio_track_category_music")
    val CAT_MUSIC_NIGHT = Rpf9TextTableParser.joaat("radio_track_category_music_night")
    // Secondary mode-2 music pool category hash (11 tracks in jazz station pool)
    const val CAT_MUSIC_SECONDARY = 0x59AFA5B6
    val CAT_DJ_BANTER = Rpf9TextTableParser.joaat("radio_track_category_dj_banter")
    val CAT_IDENT = Rpf9TextTableParser.joaat("radio_track_category_ident")
    val CAT_ADVERT = Rpf9TextTableParser.joaat("radio_track_category_advert")
    val CAT_NEWS = Rpf9TextTableParser.joaat("radio_track_category_news")
    val CAT_WEATHER = Rpf9TextTableParser.joaat("radio_track_category_weather")
    val CAT_TALK = Rpf9TextTableParser.joaat("radio_track_category_talk")
    val CAT_PODCAST = Rpf9TextTableParser.joaat("radio_track_category_podcast")
    const val CAT_DJ_ALT = 0x2BCBAE7C

    enum class TrackCategory {
        MUSIC,
        MUSIC_NIGHT,
        DJ_BANTER,
        IDENT,
        ADVERT,
        NEWS,
        WEATHER,
        TALK,
        PODCAST,
        OTHER
    }

    fun classifyCategory(categoryHash: Int): TrackCategory = when (categoryHash) {
        CAT_MUSIC, CAT_MUSIC_SECONDARY -> TrackCategory.MUSIC
        CAT_MUSIC_NIGHT -> TrackCategory.MUSIC_NIGHT
        CAT_DJ_BANTER, CAT_DJ_ALT -> TrackCategory.DJ_BANTER
        CAT_IDENT -> TrackCategory.IDENT
        CAT_ADVERT -> TrackCategory.ADVERT
        CAT_NEWS -> TrackCategory.NEWS
        CAT_WEATHER -> TrackCategory.WEATHER
        CAT_TALK -> TrackCategory.TALK
        CAT_PODCAST -> TrackCategory.PODCAST
        else -> TrackCategory.OTHER
    }

    class RelContainer(
        val version: Int,
        val dataSize: Int,
        val changelist: Int,
        val data: ByteArray,
        private val objOffsets: HashMap<Int, Long>, // packed (absOffset shl 32) | size
        private val extTargetHashes: IntArray,
        private val extTargetFlags: IntArray,
        private val patchOffsets: HashSet<Int>
    ) {
        private val bb: ByteBuffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

        fun objectCount(): Int = objOffsets.size

        fun getObjectBounds(nameHash: Int): Long = objOffsets[nameHash] ?: -1L

        fun objectOffset(bounds: Long): Int = (bounds ushr 32).toInt()

        fun objectSize(bounds: Long): Int = (bounds and 0xFFFFFFFFL).toInt()

        fun forEachObject(action: (nameHash: Int, offset: Int, size: Int) -> Unit) {
            for ((nh, packed) in objOffsets) {
                action(nh, objectOffset(packed), objectSize(packed))
            }
        }

        fun readInt(absOffset: Int): Int = bb.getInt(absOffset)

        fun readFloat(absOffset: Int): Float = bb.getFloat(absOffset)

        fun readUByte(absOffset: Int): Int = data[absOffset].toInt() and 0xFF

        fun readNullTerminatedAscii(absOffset: Int, maxLen: Int): String {
            if (absOffset < 0 || absOffset >= data.size) return ""
            val endLimit = minOf(absOffset + maxLen, data.size)
            var end = absOffset
            while (end < endLimit && data[end] != 0.toByte()) {
                end++
            }
            return if (end > absOffset) {
                String(data, absOffset, end - absOffset, StandardCharsets.US_ASCII).trim()
            } else {
                ""
            }
        }

        /**
         * Resolves an external cross-REL reference at [absOffset] if it is listed in the
         * REL `PatchOffsetTable`. Returns `targetHash` or `null` if unpatched/out-of-range.
         */
        fun resolveExternalHash(absOffset: Int, requiredFlag: Int = 0): Int? {
            if (absOffset < 0 || absOffset + 4 > data.size) return null
            if (!patchOffsets.contains(absOffset)) return null
            val idx = bb.getInt(absOffset)
            if (idx < 0 || idx >= extTargetHashes.size) return null
            if (requiredFlag != 0 && (extTargetFlags[idx] and requiredFlag) == 0) return null
            return extTargetHashes[idx]
        }
    }

    fun parseRelContainer(data: ByteArray): RelContainer? {
        if (data.size < 32) return null
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val version = bb.getInt(0)
        val dataSize = bb.getInt(4)
        if (dataSize <= 0 || 8L + dataSize.toLong() + 16L > data.size.toLong()) return null
        val changelist = bb.getInt(8)

        var p = 8 + dataSize
        if (p + 4 > data.size) return null
        val sec1Len = bb.getInt(p); p += 4
        if (sec1Len < 0 || p + sec1Len > data.size) return null
        p += sec1Len

        if (p + 4 > data.size) return null
        val sec2Len = bb.getInt(p); p += 4
        if (sec2Len < 0 || p + sec2Len > data.size) return null
        p += sec2Len

        if (p + 4 > data.size) return null
        val numObjs = bb.getInt(p); p += 4
        if (numObjs < 0 || p.toLong() + numObjs.toLong() * 8L > data.size.toLong()) return null

        val rawHashes = IntArray(numObjs)
        val rawOffsets = IntArray(numObjs)
        for (i in 0 until numObjs) {
            rawHashes[i] = bb.getInt(p)
            rawOffsets[i] = bb.getInt(p + 4)
            p += 8
        }

        // Skip T0, T1, T2 relocation tables
        for (t in 0 until 3) {
            if (p + 4 > data.size) return null
            val cnt = bb.getInt(p); p += 4
            if (cnt < 0 || p.toLong() + cnt.toLong() * 4L > data.size.toLong()) return null
            p += cnt * 4
        }

        if (p + 4 > data.size) return null
        val extCount = bb.getInt(p); p += 4
        if (extCount < 0 || p.toLong() + extCount.toLong() * 8L > data.size.toLong()) return null
        val extHashes = IntArray(extCount)
        val extFlags = IntArray(extCount)
        for (i in 0 until extCount) {
            extHashes[i] = bb.getInt(p)
            extFlags[i] = bb.getInt(p + 4)
            p += 8
        }

        if (p + 4 > data.size) return null
        val patchCount = bb.getInt(p); p += 4
        if (patchCount < 0 || p.toLong() + patchCount.toLong() * 4L > data.size.toLong()) return null
        val patches = HashSet<Int>((patchCount * 4) / 3 + 16)
        for (i in 0 until patchCount) {
            patches.add(bb.getInt(p))
            p += 4
        }

        // Compute each object's exact byte length by sorting object indices by dataOffset
        val order = Array(numObjs) { it }
        order.sortWith { a, b -> rawOffsets[a].compareTo(rawOffsets[b]) }
        val objMap = HashMap<Int, Long>((numObjs * 4) / 3 + 16)
        for (i in 0 until numObjs) {
            val idx = order[i]
            val startRel = rawOffsets[idx]
            val nextRel = if (i + 1 < numObjs) rawOffsets[order[i + 1]] else dataSize
            val objSize = (nextRel - startRel).coerceAtLeast(0)
            val absOff = 8 + startRel
            objMap[rawHashes[idx]] = (absOff.toLong() shl 32) or (objSize.toLong() and 0xFFFFFFFFL)
        }

        return RelContainer(
            version = version,
            dataSize = dataSize,
            changelist = changelist,
            data = data,
            objOffsets = objMap,
            extTargetHashes = extHashes,
            extTargetFlags = extFlags,
            patchOffsets = patches
        )
    }

    data class StreamStemRef(
        val bankPathHash: Int,
        val containerNameHash: Int,
        val containerHash29: Int,
        val expectedChannels: Int
    )

    data class ParsedTrack(
        val trackSettingsHash: Int,
        val soundHash: Int,
        val durationMs: Int,
        val stemCount: Int,
        val stems: List<StreamStemRef>,
        val asciiHint: String,
        val artistHint: String
    ) {
        val primaryHash29: Int get() = stems.firstOrNull()?.containerHash29 ?: 0
        val expectedChannels: Int get() = stems.firstOrNull()?.expectedChannels ?: 2
    }

    data class ParsedTrackList(
        val trackListHash: Int,
        val categoryHash: Int,
        val category: TrackCategory,
        val tracks: List<ParsedTrack>
    )

    data class ParsedStation(
        val stationHash: Int,
        val displayNameHash: Int,
        val wheelPosition: Int,
        val volumeOffsetDb: Float,
        val flags: Int,
        val trackLists: List<ParsedTrackList>,
        val djVoiceHashes: List<Int> = emptyList()
    )

    data class ParsedPodcastShow(
        val channelId: String,
        val trackListHash: Int,
        val episodes: List<ParsedTrack>
    )

    data class ParsedMusicGraph(
        val broadcastStations: List<ParsedStation>,
        val sharedAdverts: List<ParsedTrack>,
        val sharedNews: List<ParsedTrack>,
        val podcastShows: List<ParsedPodcastShow>,
        val standaloneMixTracks: List<ParsedTrack>,
        val allSoundStreamsByHash: Map<Int, ParsedTrack>,
        val allMusicTrackSettings: List<ParsedTrack> = emptyList(),
        val hiddenStations: List<ParsedStation> = emptyList(),
        val allMusicTrackLists: List<ParsedTrackList> = emptyList(),
        val trackListsByHash: Map<Int, ParsedTrackList> = emptyMap()
    )

    /**
     * Strips leading/trailing or embedded non-printable bytes (including `0xAA` sentinel padding
     * and UTF-8 replacement chars) from REL ASCII strings so corrupted characters never reach UI.
     */
    internal fun sanitizeRelAscii(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var lastWasSpace = true
        for (i in raw.indices) {
            val code = raw[i].code
            if (code in 0x21..0x7E) {
                sb.append(raw[i])
                lastWasSpace = false
            } else if (code == 0x20 && !lastWasSpace) {
                sb.append(' ')
                lastWasSpace = true
            }
        }
        return if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') {
            sb.substring(0, sb.length - 1)
        } else {
            sb.toString()
        }
    }

    /**
     * Parses `music_common` (v86) + `sounds_common` (v166) into the complete station,
     * TrackList, shared-pool, podcast, and mix metadata graph.
     */
    fun buildMusicGraph(
        music: RelContainer,
        sounds: RelContainer,
        textBundle: Rpf9TextBundle
    ): ParsedMusicGraph {
        val trackCache = HashMap<Int, ParsedTrack?>()

        fun parseSoundContainer(soundHash: Int, trackSettingsHash: Int, asciiHint: String, artistHint: String): ParsedTrack? {
            val sBounds = sounds.getObjectBounds(soundHash)
            if (sBounds < 0L) return null
            val sOff = sounds.objectOffset(sBounds)
            val sSize = sounds.objectSize(sBounds)
            if (sSize < 25 || sounds.readUByte(sOff) != SOUNDS_CID_STREAMING_SOUND) return null

            val durMs = sounds.readInt(sOff + 0x0F)
            val numStems = sounds.readUByte(sOff + 0x14)
            if (numStems <= 0 || numStems > 16 || 0x15 + numStems * 4 > sSize) return null

            val stems = ArrayList<StreamStemRef>(numStems)
            for (i in 0 until numStems) {
                val childHash = sounds.resolveExternalHash(sOff + 0x15 + i * 4) ?: continue
                val cBounds = sounds.getObjectBounds(childHash)
                if (cBounds < 0L) continue
                val cOff = sounds.objectOffset(cBounds)
                val cSize = sounds.objectSize(cBounds)
                if (cSize < 13 || sounds.readUByte(cOff) != SOUNDS_CID_STREAM_CONTAINER) continue
                val cFlags = sounds.readUByte(cOff + 1)
                val bph: Int
                val cnh: Int
                val expectedCh: Int
                if (cFlags == 0x11 && cSize >= 13) {
                    bph = sounds.readInt(cOff + 5)
                    cnh = sounds.readInt(cOff + 9)
                    expectedCh = 1
                } else if (cSize >= 13) {
                    bph = sounds.readInt(cOff + 2)
                    cnh = sounds.readInt(cOff + 6)
                    val nc = sounds.readUByte(cOff + 12)
                    expectedCh = if (nc == 2) 2 else 1
                } else {
                    continue
                }
                stems.add(
                    StreamStemRef(
                        bankPathHash = bph,
                        containerNameHash = cnh,
                        containerHash29 = cnh and 0x1FFFFFFF,
                        expectedChannels = expectedCh
                    )
                )
            }
            if (stems.isEmpty()) return null
            return ParsedTrack(
                trackSettingsHash = trackSettingsHash,
                soundHash = soundHash,
                durationMs = durMs,
                stemCount = numStems,
                stems = stems,
                asciiHint = asciiHint,
                artistHint = artistHint
            )
        }

        fun parseTrackSettings(trackHash: Int): ParsedTrack? {
            if (trackCache.containsKey(trackHash)) return trackCache[trackHash]
            val tBounds = music.getObjectBounds(trackHash)
            if (tBounds < 0L) {
                trackCache[trackHash] = null
                return null
            }
            val tOff = music.objectOffset(tBounds)
            val tSize = music.objectSize(tBounds)
            if (tSize < 16 || music.readUByte(tOff) != MUSIC_CID_TRACK_SETTINGS) {
                trackCache[trackHash] = null
                return null
            }

            val soundHash = music.resolveExternalHash(tOff + 0x0C, EXT_FLAG_SOUNDS)
                ?: music.resolveExternalHash(tOff + 0x0C)
            if (soundHash == null) {
                trackCache[trackHash] = null
                return null
            }

            var asciiHint = ""
            var artistHint = ""
            if (tSize >= 20) {
                val metaHash = music.resolveExternalHash(tOff + 0x10, EXT_FLAG_MUSIC)
                    ?: music.resolveExternalHash(tOff + 0x10)
                if (metaHash != null) {
                    val mBounds = music.getObjectBounds(metaHash)
                    if (mBounds >= 0L) {
                        val mOff = music.objectOffset(mBounds)
                        val mSize = music.objectSize(mBounds)
                        if (mSize >= 0x4C && music.readUByte(mOff) == MUSIC_CID_TRACK_METADATA) {
                            asciiHint = sanitizeRelAscii(music.readNullTerminatedAscii(mOff + 0x0C, 64))
                            for (artSlot in intArrayOf(0x64, 0x6C, 0x74)) {
                                if (artSlot + 4 <= mSize) {
                                    val artHash = music.resolveExternalHash(mOff + artSlot) ?: continue
                                    val aBounds = music.getObjectBounds(artHash)
                                    if (aBounds >= 0L) {
                                        val aOff = music.objectOffset(aBounds)
                                        val aSize = music.objectSize(aBounds)
                                        // cid=7 layout: +0x00 u8 cid(7), +0x01..+0x04 u32 sentinel(0xAAAAAAAA), +0x05 char[64] ASCII name
                                        if (aSize > 5 && music.readUByte(aOff) == MUSIC_CID_ARTIST) {
                                            val name = sanitizeRelAscii(
                                                music.readNullTerminatedAscii(aOff + 0x05, minOf(64, aSize - 5))
                                            )
                                            if (name.isNotBlank()) {
                                                artistHint = name
                                                break
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            val parsed = parseSoundContainer(soundHash, trackHash, asciiHint, artistHint)
            trackCache[trackHash] = parsed
            return parsed
        }

        val trackListCache = HashMap<Int, ParsedTrackList?>()

        fun parseTrackList(tlHash: Int): ParsedTrackList? {
            if (trackListCache.containsKey(tlHash)) return trackListCache[tlHash]
            val tlBounds = music.getObjectBounds(tlHash)
            if (tlBounds < 0L) {
                trackListCache[tlHash] = null
                return null
            }
            val tlOff = music.objectOffset(tlBounds)
            val tlSize = music.objectSize(tlBounds)
            if (tlSize < 0x48 || music.readUByte(tlOff) != MUSIC_CID_TRACK_LIST) {
                trackListCache[tlHash] = null
                return null
            }

            val catHash = music.resolveExternalHash(tlOff + 0x08) ?: 0
            val tracks = ArrayList<ParsedTrack>()

            // External cid=2 TrackListArray at +0x44
            val arrHash = music.resolveExternalHash(tlOff + 0x44)
            if (arrHash != null) {
                val aBounds = music.getObjectBounds(arrHash)
                if (aBounds >= 0L) {
                    val aOff = music.objectOffset(aBounds)
                    val aSize = music.objectSize(aBounds)
                    if (aSize >= 12 && music.readUByte(aOff) == MUSIC_CID_TRACK_ARRAY) {
                        val cnt = music.readInt(aOff + 8)
                        if (cnt in 1..20_000 && 12 + cnt * 4 <= aSize) {
                            for (i in 0 until cnt) {
                                val trHash = music.resolveExternalHash(aOff + 12 + i * 4) ?: continue
                                parseTrackSettings(trHash)?.let { tracks.add(it) }
                            }
                        }
                    }
                }
            }

            // Inline TrackSettings array at +0x48 / +0x4C
            if (tlSize >= 0x4C) {
                val inlineCnt = music.readInt(tlOff + 0x48)
                if (inlineCnt in 1..10_000 && 0x4C + inlineCnt * 4 <= tlSize) {
                    for (i in 0 until inlineCnt) {
                        val trHash = music.resolveExternalHash(tlOff + 0x4C + i * 4) ?: continue
                        parseTrackSettings(trHash)?.let { tracks.add(it) }
                    }
                }
            }

            val parsed = ParsedTrackList(
                trackListHash = tlHash,
                categoryHash = catHash,
                category = classifyCategory(catHash),
                tracks = tracks
            )
            trackListCache[tlHash] = parsed
            return parsed
        }

        // 1. Collect candidate station hashes from cid=14 RadioStationList
        val candidateStationHashes = LinkedHashSet<Int>()
        music.forEachObject { _, off, size ->
            if (size >= 12 && music.readUByte(off) == MUSIC_CID_STATION_LIST) {
                var cur = off + 8
                val end = off + size
                while (cur + 4 <= end) {
                    music.resolveExternalHash(cur)?.let { candidateStationHashes.add(it) }
                    cur += 4
                }
            }
        }
        // Fallback: if cid=14 yielded nothing, inspect all cid=16 objects directly
        if (candidateStationHashes.isEmpty()) {
            music.forEachObject { nh, off, size ->
                if (size >= 0x40 && music.readUByte(off) == MUSIC_CID_STATION_SETTINGS) {
                    candidateStationHashes.add(nh)
                }
            }
        }

        val hasEnglishTable = textBundle.displayNamesByHash.isNotEmpty()
        val broadcastStations = ArrayList<ParsedStation>()
        val hiddenStations = ArrayList<ParsedStation>()
        val broadcastHashes = HashSet<Int>()

        fun parseStationObject(stHash: Int, requireVisible: Boolean): ParsedStation? {
            val stBounds = music.getObjectBounds(stHash)
            if (stBounds < 0L) return null
            val stOff = music.objectOffset(stBounds)
            val stSize = music.objectSize(stBounds)
            if (stSize < 0x40 || music.readUByte(stOff) != MUSIC_CID_STATION_SETTINGS) return null

            val flags = music.readUByte(stOff + 1)
            val displayNameHash = music.readInt(stOff + 0x08)
            val wheelPosition = music.readInt(stOff + 0x0C)
            val volumeOffsetDb = music.readFloat(stOff + 0x10)
            val numTrackLists = music.readInt(stOff + 0x3C)

            if (wheelPosition <= 0 || wheelPosition >= 90_000 || numTrackLists <= 0 || numTrackLists > 512) return null

            val isVisibleBroadcast = if (hasEnglishTable) {
                textBundle.resolveDisplayName(displayNameHash) != null
            } else {
                (flags and STATION_FLAG_HIDDEN) == 0
            }
            if (requireVisible && !isVisibleBroadcast) return null

            val trackLists = ArrayList<ParsedTrackList>(numTrackLists)
            for (i in 0 until numTrackLists) {
                val entryOff = stOff + 0x40 + i * 12
                if (entryOff + 4 > stOff + stSize) break
                val tlHash = music.resolveExternalHash(entryOff) ?: continue
                parseTrackList(tlHash)?.let { tl ->
                    if (tl.tracks.isNotEmpty()) trackLists.add(tl)
                }
            }
            if (trackLists.isEmpty()) return null

            val djVoiceHashes = extractStationDjVoiceHashes(music, stOff, stSize)
            return ParsedStation(
                stationHash = stHash,
                displayNameHash = displayNameHash,
                wheelPosition = wheelPosition,
                volumeOffsetDb = if (volumeOffsetDb.isFinite()) volumeOffsetDb else 0f,
                flags = flags,
                trackLists = trackLists,
                djVoiceHashes = djVoiceHashes
            )
        }

        for (stHash in candidateStationHashes) {
            val parsed = parseStationObject(stHash, requireVisible = true) ?: continue
            broadcastStations.add(parsed)
            broadcastHashes.add(stHash)
        }
        broadcastStations.sortWith(compareBy<ParsedStation>({ it.wheelPosition }, { it.stationHash }))

        // Also capture all hidden/non-broadcast cid=16 stations for filename-agnostic
        // skipped-track, unmixed *_hidden, and ambient grouping
        music.forEachObject { nh, off, size ->
            if (nh !in broadcastHashes && size >= 0x40 && music.readUByte(off) == MUSIC_CID_STATION_SETTINGS) {
                parseStationObject(nh, requireVisible = false)?.let { hiddenStations.add(it) }
            }
        }

        // 2. Shared Adverts & News pools
        val sharedAdverts = parseTrackList(SHARED_ADVERTS_TL_HASH)?.tracks.orEmpty()
        val sharedNews = parseTrackList(SHARED_NEWS_TL_HASH)?.tracks.orEmpty()

        // 3. Podcast shows (preserved in cached index for Step G4-B)
        val podcastShows = ArrayList<ParsedPodcastShow>()
        for ((channelId, tlHash) in PODCAST_SHOW_TL_HASHES) {
            val tl = parseTrackList(tlHash)
            if (tl != null && tl.tracks.isNotEmpty()) {
                podcastShows.add(ParsedPodcastShow(channelId, tlHash, tl.tracks))
            }
        }

        // 4. Standalone mix TrackLists + full TrackList / TrackSettings / StreamingSound tables
        val standaloneMixTracks = parseTrackList(STANDALONE_MIX_TL_HASH)?.tracks.orEmpty()
        parseTrackList(CLUB_MIX_THE_VAULT_TL_HASH)
        parseTrackList(CLUB_MIX_JOH_BODEGA_TL_HASH)
        parseTrackList(CLUB_MIX_JOH_TRACKS_TL_HASH)
        parseTrackList(CLUB_MIX_VYB_TL_HASH)
        for (h in CLUB_MIX_GIORGIO_TL_HASHES) parseTrackList(h)

        val allMusicTrackLists = ArrayList<ParsedTrackList>(256)
        val allMusicTracks = ArrayList<ParsedTrack>(2048)
        music.forEachObject { nh, off, size ->
            val cid = if (size > 0) music.readUByte(off) else -1
            if (cid == MUSIC_CID_TRACK_SETTINGS && size >= 16) {
                parseTrackSettings(nh)?.let { allMusicTracks.add(it) }
            } else if (cid == MUSIC_CID_TRACK_LIST && size >= 0x48) {
                val tl = parseTrackList(nh)
                if (tl != null && tl.tracks.isNotEmpty() &&
                    (tl.category == TrackCategory.MUSIC || tl.category == TrackCategory.MUSIC_NIGHT)
                ) {
                    allMusicTrackLists.add(tl)
                }
            }
        }
        val allSoundStreams = HashMap<Int, ParsedTrack>(3072)
        sounds.forEachObject { nh, off, size ->
            if (size >= 25 && sounds.readUByte(off) == SOUNDS_CID_STREAMING_SOUND) {
                parseSoundContainer(nh, 0, "", "")?.let { allSoundStreams[nh] = it }
            }
        }

        val resolvedTrackListsByHash = HashMap<Int, ParsedTrackList>(trackListCache.size)
        for ((k, v) in trackListCache) {
            if (v != null && v.tracks.isNotEmpty()) resolvedTrackListsByHash[k] = v
        }

        return ParsedMusicGraph(
            broadcastStations = broadcastStations,
            sharedAdverts = sharedAdverts,
            sharedNews = sharedNews,
            podcastShows = podcastShows,
            standaloneMixTracks = standaloneMixTracks,
            allSoundStreamsByHash = allSoundStreams,
            allMusicTrackSettings = allMusicTracks,
            hiddenStations = hiddenStations,
            allMusicTrackLists = allMusicTrackLists,
            trackListsByHash = resolvedTrackListsByHash
        )
    }

    /**
     * Resolves station DJ speech voice hashes from `cid=16 (+0x1C)` via either:
     * - Single DJ: `cid=56 (+0x08, ext_flag=0x01)`
     * - Dual DJ: `cid=31` selector referencing multiple `cid=56` voice descriptors.
     */
    private fun extractStationDjVoiceHashes(
        music: RelContainer,
        stOff: Int,
        stSize: Int
    ): List<Int> {
        if (stSize < 0x20) return emptyList()
        val djRefHash = music.resolveExternalHash(stOff + 0x1C, EXT_FLAG_MUSIC)
            ?: music.resolveExternalHash(stOff + 0x1C)
            ?: return emptyList()
        val djBounds = music.getObjectBounds(djRefHash)
        if (djBounds < 0L) return emptyList()
        val djOff = music.objectOffset(djBounds)
        val djSize = music.objectSize(djBounds)
        if (djSize < 12) return emptyList()

        val voices = LinkedHashSet<Int>(2)

        fun collectFromCid56(objOff: Int, objSize: Int) {
            if (objSize < 12 || music.readUByte(objOff) != MUSIC_CID_DJ_VOICE) return
            val voiceHash = music.resolveExternalHash(objOff + 0x08, EXT_FLAG_GAME)
                ?: music.resolveExternalHash(objOff + 0x08)
            if (voiceHash != null && voiceHash != 0) {
                voices.add(voiceHash)
            }
        }

        when (music.readUByte(djOff)) {
            MUSIC_CID_DJ_VOICE -> collectFromCid56(djOff, djSize)
            MUSIC_CID_DJ_SELECTOR -> {
                var rel = 8
                while (rel + 4 <= djSize) {
                    val childHash = music.resolveExternalHash(djOff + rel, EXT_FLAG_MUSIC)
                    if (childHash != null) {
                        val cBounds = music.getObjectBounds(childHash)
                        if (cBounds >= 0L) {
                            collectFromCid56(music.objectOffset(cBounds), music.objectSize(cBounds))
                        }
                    }
                    rel += 4
                }
            }
        }
        return voices.toList()
    }
}
