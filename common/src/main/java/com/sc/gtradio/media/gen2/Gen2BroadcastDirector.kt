package com.sc.gtradio.media.gen2

import android.content.Context
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.BroadcastAtmosphereClock
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.TimeOfDayBucket
import com.sc.gtradio.media.WeatherState
import com.sc.gtradio.media.core.RadioSegmentType
import com.sc.gtradio.media.core.RandomizedDualHeadQueue
import java.util.Random

enum class Gen2BroadcastEngineMode(val prefValue: String) {
    ENHANCED_RDHQ_HYBRID("enhanced_rdhq_hybrid"),
    AUTHENTIC_1TO1("authentic_1to1");

    companion object {
        const val PREF_KEY = "gen2_broadcast_engine_mode"

        fun fromPref(value: String?): Gen2BroadcastEngineMode {
            return entries.firstOrNull { it.prefValue == value } ?: ENHANCED_RDHQ_HYBRID
        }
    }
}

/**
 * Fixed-capacity right-rotating history buffer matching original Gen2 anti-repeat ring semantics.
 */
class Gen2HistoryRingBuffer<T>(private val capacity: Int) {
    private val buffer = ArrayList<T>(capacity.coerceAtLeast(1))

    fun putAtFirst(item: T) {
        if (capacity <= 0) return
        if (buffer.isNotEmpty() && buffer[0] == item) return
        buffer.add(0, item)
        if (buffer.size > capacity) {
            buffer.removeAt(buffer.lastIndex)
        }
    }

    fun containsRecent(item: T, effectiveWindow: Int): Boolean {
        val limit = minOf(effectiveWindow, buffer.size)
        for (i in 0 until limit) {
            if (buffer[i] == item) return true
        }
        return false
    }

    fun pickRandomExcludingRecent(pool: List<T>, rng: Random, currentItem: T? = null): T? {
        if (pool.isEmpty()) return null
        if (pool.size == 1) return pool[0]
        val effectiveWindow = minOf(capacity, maxOf(0, pool.size - 1))
        val eligible = pool.filter { cand ->
            cand != currentItem && !containsRecent(cand, effectiveWindow)
        }
        val candidates = eligible.ifEmpty {
            pool.filter { it != currentItem }.ifEmpty { pool }
        }
        return candidates[rng.nextInt(candidates.size)]
    }

    fun clear() {
        buffer.clear()
    }
}

data class Gen2DirectorSong<T, M>(
    val id: String,
    val mid: T,
    val cleanIntro: T?,
    val cleanOutro: T?,
    val djIntros: List<T>,
    val djOutros: List<T>,
    val meta: M
)

data class Gen2DirectorTalkShow<T, M>(
    val showTitle: String,
    val episodes: List<Gen2DirectorSong<T, M>>
)

data class Gen2DirectorPools<T, M>(
    val stationName: String,
    val isTalkStation: Boolean,
    val idents: List<T>,
    val adverts: List<T>,
    val djBanterAndCallers: List<T>,
    val djMorning: List<T>,
    val djEvening: List<T>,
    val djNight: List<T>,
    val djWeatherSun: List<T>,
    val djWeatherFog: List<T>,
    val djWeatherRain: List<T>,
    val djWeatherStorm: List<T>,
    val djWeatherAll: List<T>,
    val songs: List<Gen2DirectorSong<T, M>>,
    val talkShows: List<Gen2DirectorTalkShow<T, M>>
)

sealed class Gen2PlannedSegment<T, M> {
    data class SongSegment<T, M>(
        val song: Gen2DirectorSong<T, M>,
        val intro: T?,
        val isDjIntro: Boolean,
        val mid: T,
        val outro: T?,
        val isDjOutro: Boolean,
        val isMidDropIn: Boolean = false,
        val isOutroOnlyDropIn: Boolean = false
    ) : Gen2PlannedSegment<T, M>()

    data class SingleClipSegment<T, M>(
        val segmentType: RadioSegmentType,
        val clips: List<T>,
        val plannedWeather: WeatherState? = null
    ) : Gen2PlannedSegment<T, M>()
}

/**
 * Shared dual-mode Gen2 scheduler driving both stream-archive and folder-based Gen2 stations.
 */
class Gen2BroadcastDirector<T, M>(
    private val context: Context,
    val engineMode: Gen2BroadcastEngineMode,
    private val pools: Gen2DirectorPools<T, M>,
    private val rng: Random = Random()
) {
    private enum class PendingStep {
        IDENT,
        DJ_OR_AD,
        SONG_FULL
    }

    // Authentic ring-buffer capacities
    private val musicHistory = Gen2HistoryRingBuffer<String>(20)
    private val advertHistory = Gen2HistoryRingBuffer<T>(40)
    private val identHistory = Gen2HistoryRingBuffer<T>(8)
    private val djBanterHistory = Gen2HistoryRingBuffer<T>(15)
    private val talkShowBlacklist = Gen2HistoryRingBuffer<Int>(maxOf(1, pools.talkShows.size - 1))

    // Enhanced RDHQ Hybrid queues
    private val songQueue = RandomizedDualHeadQueue(pools.songs, rng)
    private val advertQueue = RandomizedDualHeadQueue(pools.adverts, rng)
    private val identQueue = RandomizedDualHeadQueue(pools.idents, rng)
    private val djTalkQueue = RandomizedDualHeadQueue(pools.djBanterAndCallers, rng)
    private val todQueue = RandomizedDualHeadQueue<T>(emptyList(), rng)
    private val weatherSunQueue = RandomizedDualHeadQueue(pools.djWeatherSun, rng)
    private val weatherFogQueue = RandomizedDualHeadQueue(pools.djWeatherFog, rng)
    private val weatherRainQueue = RandomizedDualHeadQueue(pools.djWeatherRain, rng)
    private val weatherStormQueue = RandomizedDualHeadQueue(pools.djWeatherStorm, rng)
    private val weatherAllQueue = RandomizedDualHeadQueue(pools.djWeatherAll, rng)

    private val talkEpisodeCursor = IntArray(pools.talkShows.size)
    private val pendingSteps = ArrayDeque<PendingStep>()

    private var activeTodBucket: TimeOfDayBucket? = null
    private var weatherEnabled: Boolean = true
    private var lastSegment: RadioSegmentType = RadioSegmentType.None
    private var songsSinceLastBreak: Int = 0
    private var consecutiveSongs: Int = 0
    private var interludeChainCount: Int = 0
    private var lastDjSubCategory: Int = -1
    private var lastTalkShowIdx: Int = -1
    private var lastSongId: String? = null
    private var lastAdvert: T? = null
    private var lastIdent: T? = null
    private var lastDjClip: T? = null

    init {
        refreshTimeOfDayPool(force = true)
    }

    fun onAtmospherePreferencesChanged(weatherChatterEnabled: Boolean) {
        weatherEnabled = weatherChatterEnabled
        refreshTimeOfDayPool(force = true)
    }

    fun effectiveResumeElapsedMs(rawElapsedMs: Long): Long {
        val safe = rawElapsedMs.coerceAtLeast(0L)
        return if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
            safe.coerceAtLeast(7_000L)
        } else {
            safe
        }
    }

    fun shouldResetForTimeAway(rawElapsedMs: Long): Boolean {
        return engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1 && rawElapsedMs > 160_000L
    }

    fun planColdStart(
        adsEnabled: Boolean,
        weatherChatterEnabled: Boolean
    ): Gen2PlannedSegment<T, M>? {
        weatherEnabled = weatherChatterEnabled
        pendingSteps.clear()
        consecutiveSongs = 0
        songsSinceLastBreak = 0
        interludeChainCount = 0

        if (engineMode == Gen2BroadcastEngineMode.ENHANCED_RDHQ_HYBRID) {
            lastSegment = RadioSegmentType.fromInt(rng.nextInt(5))
            return planNextSegment(adsEnabled, weatherChatterEnabled)
        }

        // Authentic 1:1 cold-start flow
        val roll = rng.nextFloat()
        if (roll >= 0.95f) {
            // 5%: [50% Ident] + DJ Banter (fallback Advert) -> full 3-part Song
            if (pools.idents.isNotEmpty() && rng.nextFloat() < 0.5f) {
                pendingSteps.addLast(PendingStep.DJ_OR_AD)
                pendingSteps.addLast(PendingStep.SONG_FULL)
                return buildIdentSegment() ?: executePendingStep(PendingStep.DJ_OR_AD, adsEnabled)
                    ?: executePendingStep(PendingStep.SONG_FULL, adsEnabled)
            }
            pendingSteps.addLast(PendingStep.SONG_FULL)
            return executePendingStep(PendingStep.DJ_OR_AD, adsEnabled)
                ?: executePendingStep(PendingStep.SONG_FULL, adsEnabled)
        }

        val midRoll = rng.nextFloat()
        if (midRoll < 0.90f) {
            // 85.5% overall: mid-song drop-in [Mid, Outro]
            return buildSongSegment(requireDjIntro = false, midDropIn = true, outroOnlyDropIn = false)
        }

        if (rng.nextFloat() < 0.5f) {
            // 4.75% overall: [50% Ident] -> full 3-part Song
            if (pools.idents.isNotEmpty() && rng.nextFloat() < 0.5f) {
                pendingSteps.addLast(PendingStep.SONG_FULL)
                return buildIdentSegment() ?: executePendingStep(PendingStep.SONG_FULL, adsEnabled)
            }
            return buildSongSegment(requireDjIntro = false, midDropIn = false, outroOnlyDropIn = false)
        }

        // 4.75% overall: Outro drop-in -> 50% ([50% Ident] + Song) / 50% ([50% Ident] + DJ Banter/Advert)
        val outroSeg = buildSongSegment(requireDjIntro = false, midDropIn = false, outroOnlyDropIn = true)
        if (rng.nextFloat() < 0.5f) {
            if (pools.idents.isNotEmpty() && rng.nextFloat() < 0.5f) {
                pendingSteps.addLast(PendingStep.IDENT)
            }
            pendingSteps.addLast(PendingStep.SONG_FULL)
        } else {
            if (pools.idents.isNotEmpty() && rng.nextFloat() < 0.5f) {
                pendingSteps.addLast(PendingStep.IDENT)
            }
            pendingSteps.addLast(PendingStep.DJ_OR_AD)
            pendingSteps.addLast(PendingStep.SONG_FULL)
        }
        return outroSeg
    }

    fun planNextSegment(
        adsEnabled: Boolean,
        weatherChatterEnabled: Boolean
    ): Gen2PlannedSegment<T, M>? {
        weatherEnabled = weatherChatterEnabled
        if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
            return planNextAuthentic(adsEnabled)
        }
        return planNextHybrid(adsEnabled)
    }

    private fun planNextAuthentic(adsEnabled: Boolean): Gen2PlannedSegment<T, M>? {
        while (pendingSteps.isNotEmpty()) {
            val step = pendingSteps.removeFirst()
            val seg = executePendingStep(step, adsEnabled)
            if (seg != null) return seg
        }

        return when (lastSegment) {
            RadioSegmentType.Song, RadioSegmentType.NewsReport -> {
                if (consecutiveSongs < 2 && rng.nextFloat() < 0.5f) {
                    if (pools.idents.isNotEmpty() && rng.nextFloat() < 0.5f) {
                        pendingSteps.addLast(PendingStep.SONG_FULL)
                        buildIdentSegment() ?: buildSongSegment(requireDjIntro = false)
                    } else {
                        buildSongSegment(requireDjIntro = false)
                    }
                } else {
                    if (pools.idents.isNotEmpty() && rng.nextFloat() < 0.5f) {
                        pendingSteps.addLast(PendingStep.DJ_OR_AD)
                        pendingSteps.addLast(PendingStep.SONG_FULL)
                        buildIdentSegment()
                            ?: executePendingStep(PendingStep.DJ_OR_AD, adsEnabled)
                            ?: buildSongSegment(requireDjIntro = false)
                    } else {
                        pendingSteps.addLast(PendingStep.SONG_FULL)
                        executePendingStep(PendingStep.DJ_OR_AD, adsEnabled)
                            ?: buildSongSegment(requireDjIntro = false)
                    }
                }
            }
            RadioSegmentType.Announcer,
            RadioSegmentType.Commercial,
            RadioSegmentType.DJChatter,
            RadioSegmentType.WeatherReport -> {
                buildSongSegment(requireDjIntro = false)
            }
            else -> planColdStart(adsEnabled, weatherEnabled)
        }
    }

    private fun executePendingStep(step: PendingStep, adsEnabled: Boolean): Gen2PlannedSegment<T, M>? {
        return when (step) {
            PendingStep.IDENT -> buildIdentSegment()
            PendingStep.DJ_OR_AD -> buildDjOrAdvertAuthentic(adsEnabled)
            PendingStep.SONG_FULL -> buildSongSegment(requireDjIntro = false)
        }
    }

    private fun buildDjOrAdvertAuthentic(adsEnabled: Boolean): Gen2PlannedSegment<T, M>? {
        val canAd = adsEnabled && pools.adverts.isNotEmpty()
        val hasDj = hasAnyDjContent()
        if (pools.isTalkStation || !hasDj) {
            return if (canAd) buildAdvertSegment(allowDoublePod = false) else null
        }
        // Probabilistic split between DJ Banter and Advert fallback
        if (canAd && rng.nextInt(100) < 35) {
            return buildAdvertSegment(allowDoublePod = false)
        }
        return buildDjSegment() ?: if (canAd) buildAdvertSegment(allowDoublePod = false) else null
    }

    private fun planNextHybrid(adsEnabled: Boolean): Gen2PlannedSegment<T, M>? {
        var attempts = 0
        while (attempts < 15) {
            attempts++
            when (lastSegment) {
                RadioSegmentType.None -> lastSegment = RadioSegmentType.fromInt(rng.nextInt(5))
                RadioSegmentType.Commercial -> {
                    val roll = rng.nextInt(10)
                    if (interludeChainCount < 2 && pools.idents.isNotEmpty() && roll < 6) {
                        buildIdentSegment()?.let { return it }
                    } else if (interludeChainCount < 2 && hasAnyDjContent() && roll < 8) {
                        buildDjSegment()?.let { return it }
                    } else {
                        buildSongSegment(requireDjIntro = true)?.let { return it }
                    }
                }
                RadioSegmentType.Announcer -> {
                    if (interludeChainCount < 2 && hasAnyDjContent() && rng.nextInt(100) < 55) {
                        buildDjSegment()?.let { return it }
                    } else {
                        buildSongSegment(requireDjIntro = true)?.let { return it }
                    }
                }
                RadioSegmentType.DJChatter, RadioSegmentType.WeatherReport -> {
                    val adThreshold = rng.nextInt(3) + 2
                    if (adsEnabled && pools.adverts.isNotEmpty() && songsSinceLastBreak >= adThreshold && interludeChainCount < 2) {
                        buildAdvertSegment(allowDoublePod = true)?.let { return it }
                    } else if (interludeChainCount < 2 && pools.idents.isNotEmpty() && rng.nextInt(100) < 25) {
                        buildIdentSegment()?.let { return it }
                    } else {
                        buildSongSegment(requireDjIntro = false)?.let { return it }
                    }
                }
                RadioSegmentType.Song, RadioSegmentType.NewsReport -> {
                    val adThreshold = rng.nextInt(3) + 2
                    if (pools.isTalkStation && adsEnabled && pools.adverts.isNotEmpty()) {
                        if (rng.nextInt(10) < 6) {
                            buildAdvertSegment(allowDoublePod = true)?.let { return it }
                        }
                        if (pools.idents.isNotEmpty()) {
                            buildIdentSegment()?.let { return it }
                        }
                    }
                    if (adsEnabled && pools.adverts.isNotEmpty() && songsSinceLastBreak >= adThreshold) {
                        buildAdvertSegment(allowDoublePod = true)?.let { return it }
                    } else {
                        val allowBackToBack = consecutiveSongs < 2 && rng.nextInt(100) < 25
                        if (allowBackToBack || (!hasAnyDjContent() && pools.idents.isEmpty())) {
                            buildSongSegment(requireDjIntro = false)?.let { return it }
                        } else if (hasAnyDjContent() && pools.idents.isNotEmpty()) {
                            if (rng.nextInt(100) < 60) {
                                buildDjSegment()?.let { return it }
                            } else {
                                buildIdentSegment()?.let { return it }
                            }
                        } else if (hasAnyDjContent()) {
                            buildDjSegment()?.let { return it }
                        } else {
                            buildIdentSegment()?.let { return it }
                        }
                    }
                }
                else -> lastSegment = RadioSegmentType.fromInt(rng.nextInt(5) + 1)
            }
        }
        return buildSongSegment(requireDjIntro = false)
    }

    private fun buildIdentSegment(): Gen2PlannedSegment.SingleClipSegment<T, M>? {
        if (pools.idents.isEmpty()) return null
        val clip = if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
            identHistory.pickRandomExcludingRecent(pools.idents, rng, lastIdent)?.also {
                identHistory.putAtFirst(it)
            }
        } else {
            identQueue.next()
        } ?: return null

        lastIdent = clip
        lastSegment = RadioSegmentType.Announcer
        // Authentic engine does NOT reset tracksInARow on Ident; Hybrid treats Ident as non-song reset
        if (engineMode == Gen2BroadcastEngineMode.ENHANCED_RDHQ_HYBRID) {
            consecutiveSongs = 0
            interludeChainCount += 1
        }
        GTRadioLogger.logVerbose("DIRECTOR") {
            "[DIRECTOR] Gen2[${pools.stationName}] mode=${engineMode.name} -> IDENT"
        }
        return Gen2PlannedSegment.SingleClipSegment(RadioSegmentType.Announcer, listOf(clip))
    }

    private fun buildAdvertSegment(allowDoublePod: Boolean): Gen2PlannedSegment.SingleClipSegment<T, M>? {
        if (pools.adverts.isEmpty()) return null
        val clips = ArrayList<T>(2)
        val first = if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
            advertHistory.pickRandomExcludingRecent(pools.adverts, rng, lastAdvert)?.also {
                advertHistory.putAtFirst(it)
            }
        } else {
            advertQueue.next()
        } ?: return null
        lastAdvert = first
        clips.add(first)

        if (allowDoublePod && pools.adverts.size > 2 && rng.nextInt(100) < 25) {
            val second = advertQueue.next()
            if (second != first) {
                lastAdvert = second
                clips.add(second)
            }
        }

        songsSinceLastBreak = 0
        consecutiveSongs = 0
        interludeChainCount += 1
        lastSegment = RadioSegmentType.Commercial
        GTRadioLogger.logVerbose("DIRECTOR") {
            "[DIRECTOR] Gen2[${pools.stationName}] mode=${engineMode.name} -> ADVERT (${clips.size} clip)"
        }
        return Gen2PlannedSegment.SingleClipSegment(RadioSegmentType.Commercial, clips)
    }

    private fun buildDjSegment(): Gen2PlannedSegment.SingleClipSegment<T, M>? {
        val picked = pickNextDjClip() ?: return null
        val segType = if (picked.second != null) RadioSegmentType.WeatherReport else RadioSegmentType.DJChatter
        consecutiveSongs = 0
        interludeChainCount += 1
        lastSegment = segType
        GTRadioLogger.logVerbose("DIRECTOR") {
            "[DIRECTOR] Gen2[${pools.stationName}] mode=${engineMode.name} -> $segType"
        }
        return Gen2PlannedSegment.SingleClipSegment(segType, listOf(picked.first), picked.second)
    }

    private fun buildSongSegment(
        requireDjIntro: Boolean,
        midDropIn: Boolean = false,
        outroOnlyDropIn: Boolean = false
    ): Gen2PlannedSegment.SongSegment<T, M>? {
        val song = pickNextSong() ?: return null
        songsSinceLastBreak += 1
        consecutiveSongs += 1
        interludeChainCount = 0
        lastSegment = RadioSegmentType.Song

        val (introClip, isDjIntro) = if (midDropIn || outroOnlyDropIn) {
            Pair(null, false)
        } else {
            pickIntroForSong(song, requireDjIntro)
        }
        val (outroClip, isDjOutro) = pickOutroForSong(song)

        GTRadioLogger.logVerbose("DIRECTOR") {
            "[DIRECTOR] Gen2[${pools.stationName}] mode=${engineMode.name} -> SONG(${song.id}, djIntro=$isDjIntro, djOutro=$isDjOutro, midDrop=$midDropIn, outroOnly=$outroOnlyDropIn)"
        }
        return Gen2PlannedSegment.SongSegment(
            song = song,
            intro = introClip,
            isDjIntro = isDjIntro,
            mid = song.mid,
            outro = outroClip,
            isDjOutro = isDjOutro,
            isMidDropIn = midDropIn,
            isOutroOnlyDropIn = outroOnlyDropIn
        )
    }

    private fun pickNextSong(): Gen2DirectorSong<T, M>? {
        if (pools.isTalkStation && pools.talkShows.isNotEmpty()) {
            val idxPool = pools.talkShows.indices.toList()
            val chosenShowIdx = talkShowBlacklist.pickRandomExcludingRecent(idxPool, rng, lastTalkShowIdx) ?: 0
            lastTalkShowIdx = chosenShowIdx
            talkShowBlacklist.putAtFirst(chosenShowIdx)
            val show = pools.talkShows[chosenShowIdx]
            val epIdx = talkEpisodeCursor[chosenShowIdx] % show.episodes.size
            talkEpisodeCursor[chosenShowIdx] = (epIdx + 1) % show.episodes.size
            val episode = show.episodes[epIdx]
            musicHistory.putAtFirst(episode.id)
            lastSongId = episode.id
            return episode
        }
        if (pools.songs.isEmpty()) return null
        val chosen = if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
            val idMap = pools.songs.associateBy { it.id }
            val pickedId = musicHistory.pickRandomExcludingRecent(pools.songs.map { it.id }, rng, lastSongId)
            val s = pickedId?.let { idMap[it] } ?: pools.songs[rng.nextInt(pools.songs.size)]
            musicHistory.putAtFirst(s.id)
            s
        } else {
            songQueue.next()
        }
        lastSongId = chosen.id
        return chosen
    }

    private fun pickIntroForSong(song: Gen2DirectorSong<T, M>, requireDjIntro: Boolean): Pair<T?, Boolean> {
        if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
            // Uniform 1/k selection across all available intro variants (zero null drops when DJ variants exist)
            val variants = ArrayList<Pair<T, Boolean>>(1 + song.djIntros.size)
            song.cleanIntro?.let { variants.add(Pair(it, false)) }
            for (dj in song.djIntros) {
                variants.add(Pair(dj, true))
            }
            if (variants.isEmpty()) return Pair(null, false)
            return variants[rng.nextInt(variants.size)]
        }

        // Enhanced Hybrid: never drop to null when DJ intro exists (preserves HC 100% DJ intros)
        if ((requireDjIntro || song.cleanIntro == null) && song.djIntros.isNotEmpty()) {
            return Pair(song.djIntros[rng.nextInt(song.djIntros.size)], true)
        }
        if (song.djIntros.isNotEmpty() && rng.nextInt(100) < 65) {
            return Pair(song.djIntros[rng.nextInt(song.djIntros.size)], true)
        }
        return Pair(song.cleanIntro, false)
    }

    private fun pickOutroForSong(song: Gen2DirectorSong<T, M>): Pair<T?, Boolean> {
        if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
            val variants = ArrayList<Pair<T, Boolean>>(1 + song.djOutros.size)
            song.cleanOutro?.let { variants.add(Pair(it, false)) }
            for (dj in song.djOutros) {
                variants.add(Pair(dj, true))
            }
            if (variants.isEmpty()) return Pair(null, false)
            return variants[rng.nextInt(variants.size)]
        }

        // Enhanced Hybrid: never drop to null when DJ outro exists (preserves HC 100% DJ outros)
        if (song.cleanOutro == null && song.djOutros.isNotEmpty()) {
            return Pair(song.djOutros[rng.nextInt(song.djOutros.size)], true)
        }
        if (song.djOutros.isNotEmpty() && rng.nextInt(100) < 60) {
            return Pair(song.djOutros[rng.nextInt(song.djOutros.size)], true)
        }
        return Pair(song.cleanOutro, false)
    }

    private fun currentTodPool(bucket: TimeOfDayBucket): List<T> {
        return when (bucket) {
            TimeOfDayBucket.MORNING -> pools.djMorning
            TimeOfDayBucket.EVENING -> pools.djEvening.ifEmpty { pools.djMorning }
            TimeOfDayBucket.NIGHT -> pools.djNight.ifEmpty { pools.djEvening }
            else -> emptyList()
        }
    }

    private fun refreshTimeOfDayPool(force: Boolean) {
        val bucket = BroadcastAtmosphereClock.getTimeOfDay(context, SeriesEra.GEN2)
        if (force || bucket != activeTodBucket) {
            activeTodBucket = bucket
            todQueue.reset(currentTodPool(bucket))
        }
    }

    private fun hasAnyWeatherTracks(): Boolean {
        return weatherEnabled && (pools.djWeatherSun.isNotEmpty() || pools.djWeatherFog.isNotEmpty() ||
            pools.djWeatherRain.isNotEmpty() || pools.djWeatherStorm.isNotEmpty() || pools.djWeatherAll.isNotEmpty())
    }

    fun hasAnyDjContent(): Boolean {
        refreshTimeOfDayPool(force = false)
        return pools.djBanterAndCallers.isNotEmpty() || todQueue.isNotEmpty() || hasAnyWeatherTracks()
    }

    private fun pickNextDjClip(): Pair<T, WeatherState?>? {
        refreshTimeOfDayPool(force = false)
        // Unified DJ sub-category weights: 0 = Banter+Caller (58%), 1 = Time-of-Day (24%), 2 = Weather (18%)
        val available = ArrayList<Pair<Int, Int>>(3)
        if (pools.djBanterAndCallers.isNotEmpty()) available.add(Pair(0, 58))
        if (todQueue.isNotEmpty()) available.add(Pair(1, 24))
        if (hasAnyWeatherTracks()) available.add(Pair(2, 18))
        if (available.isEmpty()) return null

        val filtered = if (available.size > 1) {
            available.filter { it.first != lastDjSubCategory }.ifEmpty { available }
        } else {
            available
        }

        val totalWeight = filtered.sumOf { it.second }
        var roll = rng.nextInt(totalWeight)
        var chosenCat = filtered.first().first
        for ((cat, weight) in filtered) {
            if (roll < weight) {
                chosenCat = cat
                break
            }
            roll -= weight
        }
        lastDjSubCategory = chosenCat

        if (chosenCat == 2) {
            val targetWeather = BroadcastAtmosphereClock.getWeather(context, SeriesEra.GEN2)
            val weatherPool = when (targetWeather) {
                WeatherState.SUN -> pools.djWeatherSun
                WeatherState.FOG -> pools.djWeatherFog
                WeatherState.RAIN -> pools.djWeatherRain
                WeatherState.STORM -> pools.djWeatherStorm
                else -> pools.djWeatherSun
            }.ifEmpty { pools.djWeatherAll }

            val weatherClip = if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
                djBanterHistory.pickRandomExcludingRecent(weatherPool, rng, lastDjClip)?.also {
                    djBanterHistory.putAtFirst(it)
                }
            } else {
                val q = when (targetWeather) {
                    WeatherState.SUN -> weatherSunQueue
                    WeatherState.FOG -> weatherFogQueue
                    WeatherState.RAIN -> weatherRainQueue
                    WeatherState.STORM -> weatherStormQueue
                    else -> weatherSunQueue
                }
                if (q.isNotEmpty()) q.next() else if (weatherAllQueue.isNotEmpty()) weatherAllQueue.next() else null
            }
            if (weatherClip != null) {
                lastDjClip = weatherClip
                return Pair(weatherClip, targetWeather)
            }
        }

        val pool = if (chosenCat == 1) {
            currentTodPool(activeTodBucket ?: TimeOfDayBucket.GENERAL)
        } else {
            pools.djBanterAndCallers
        }
        if (pool.isEmpty()) {
            val fallback = pools.djBanterAndCallers
            if (fallback.isEmpty()) return null
            val clip = pickDjFromPool(fallback, djTalkQueue) ?: return null
            lastDjClip = clip
            return Pair(clip, null)
        }

        val clip = if (chosenCat == 1) {
            pickDjFromPool(pool, todQueue)
        } else {
            pickDjFromPool(pool, djTalkQueue)
        } ?: return null
        lastDjClip = clip
        return Pair(clip, null)
    }

    private fun pickDjFromPool(pool: List<T>, hybridQueue: RandomizedDualHeadQueue<T>): T? {
        if (pool.isEmpty()) return null
        return if (engineMode == Gen2BroadcastEngineMode.AUTHENTIC_1TO1) {
            djBanterHistory.pickRandomExcludingRecent(pool, rng, lastDjClip)?.also {
                djBanterHistory.putAtFirst(it)
            }
        } else {
            if (hybridQueue.isNotEmpty()) hybridQueue.next() else pool[rng.nextInt(pool.size)]
        }
    }
}
