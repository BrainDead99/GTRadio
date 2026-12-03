package com.sc.gtradio.media.rpf7

import android.content.Context
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.BroadcastAtmosphereClock
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.TimeOfDayBucket
import com.sc.gtradio.media.core.Gen3BroadcastEvent
import com.sc.gtradio.media.core.Gen3DirectorPhase
import com.sc.gtradio.media.core.Gen3DirectorSnapshot
import com.sc.gtradio.media.core.RadioSegmentType
import com.sc.gtradio.media.core.RandomizedDualHeadQueue
import com.sc.gtradio.media.core.StandaloneBreakClip
import java.util.Locale
import java.util.Random

enum class Rpf7BroadcastEngineMode(val prefValue: String) {
    ENHANCED_HYBRID("enhanced_hybrid"),
    AUTHENTIC_1TO1("authentic_1to1");

    companion object {
        const val PREF_KEY = "rpf7_broadcast_engine_mode"

        fun fromPref(value: String?): Rpf7BroadcastEngineMode {
            return values().firstOrNull { it.prefValue == value } ?: ENHANCED_HYBRID
        }
    }
}

enum class Rpf7AdvertPool {
    COUNTRY,
    GENERAL,
    NONE
}

enum class Rpf7NewsBank {
    RADIO_NEWS_01,
    RADIO_NEWS_02,
    OTHER
}

/**
 * Ring-buffer history picker matching NumHistorySpaceElems = 10.
 * Clamps effective exclusion window to minOf(maxHistory, maxOf(0, pool.size - 2))
 * and always excludes lastPlayed when pool.size > 1 so small pools never deadlock.
 */
class Rpf7HistoryPicker<T>(
    private val maxHistory: Int = 10,
    private val ageBias: Double = 0.0,
    private val rng: Random = Random()
) {
    private var pool: List<T> = emptyList()
    private val history = ArrayDeque<T>()
    private var lastPlayed: T? = null

    @Synchronized
    fun reset(newItems: Collection<T>) {
        pool = newItems.toList()
        val valid = pool.toSet()
        val kept = history.filter { it in valid }
        history.clear()
        val cap = maxHistory.coerceAtLeast(0)
        for (item in kept.takeLast(cap)) {
            history.addLast(item)
        }
        if (lastPlayed !in valid) {
            lastPlayed = history.lastOrNull()
        }
    }

    @Synchronized
    fun isEmpty(): Boolean = pool.isEmpty()

    @Synchronized
    fun isNotEmpty(): Boolean = pool.isNotEmpty()

    @Synchronized
    fun size(): Int = pool.size

    @Synchronized
    fun peek(): T? {
        if (pool.isEmpty()) return null
        return eligibleCandidates().firstOrNull() ?: pool.firstOrNull()
    }

    @Synchronized
    fun next(): T {
        if (pool.isEmpty()) {
            throw NoSuchElementException("Rpf7HistoryPicker pool is empty")
        }
        val chosen = if (pool.size == 1) {
            pool[0]
        } else {
            val candidates = eligibleCandidates()
            if (ageBias <= 0.0 || candidates.size == 1) {
                candidates[rng.nextInt(candidates.size)]
            } else {
                pickAgeBiased(candidates)
            }
        }
        record(chosen)
        return chosen
    }

    private fun eligibleCandidates(): List<T> {
        if (pool.size <= 1) return pool
        val effectiveWindow = minOf(maxHistory.coerceAtLeast(0), maxOf(0, pool.size - 2))
        val blocked = HashSet<T>(effectiveWindow + 1)
        if (effectiveWindow > 0 && history.isNotEmpty()) {
            blocked.addAll(history.takeLast(effectiveWindow))
        }
        lastPlayed?.let { blocked.add(it) }
        val filtered = pool.filter { it !in blocked }
        if (filtered.isNotEmpty()) return filtered
        val withoutLast = lastPlayed?.let { lp -> pool.filter { it != lp } }.orEmpty()
        return if (withoutLast.isNotEmpty()) withoutLast else pool
    }

    private fun pickAgeBiased(candidates: List<T>): T {
        val historyList = history.toList()
        val maxRank = historyList.size
        var totalWeight = 0.0
        val weights = DoubleArray(candidates.size)
        for (i in candidates.indices) {
            val item = candidates[i]
            val lastIdx = historyList.lastIndexOf(item)
            val ageRank = if (lastIdx < 0) maxRank else (historyList.lastIndex - lastIdx)
            val w = 1.0 + ageRank * ageBias
            weights[i] = w
            totalWeight += w
        }
        if (totalWeight <= 0.0) {
            return candidates[rng.nextInt(candidates.size)]
        }
        var roll = rng.nextDouble() * totalWeight
        for (i in candidates.indices) {
            roll -= weights[i]
            if (roll <= 0.0) return candidates[i]
        }
        return candidates.last()
    }

    private fun record(item: T) {
        lastPlayed = item
        if (maxHistory <= 0) return
        while (history.size >= maxHistory) {
            history.removeFirst()
        }
        history.addLast(item)
    }
}

class Rpf7DualQueue<T>(
    private val engineMode: Rpf7BroadcastEngineMode,
    rng: Random = Random()
) {
    private val rdhq = RandomizedDualHeadQueue<T>(emptyList(), rng)
    private val picker = Rpf7HistoryPicker<T>(maxHistory = 10, ageBias = 0.0, rng = rng)

    fun reset(newItems: Collection<T>) {
        if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) {
            picker.reset(newItems)
        } else {
            rdhq.reset(newItems)
        }
    }

    fun isEmpty(): Boolean = if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) picker.isEmpty() else rdhq.isEmpty()
    fun isNotEmpty(): Boolean = !isEmpty()
    fun size(): Int = if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) picker.size() else rdhq.size()
    fun peek(): T? = if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) picker.peek() else rdhq.peek()
    fun next(): T = if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) picker.next() else rdhq.next()
}

data class Rpf7StationConfig(
    val isTalkRadio: Boolean,
    val isContinuousMix: Boolean,
    val advertPool: Rpf7AdvertPool,
    val allowsNews: Boolean,
    val allowsBackToBackAds: Boolean,
    val useIdentsInsteadOfAds: Boolean = false,
    val useStationLocalAdvertsOnly: Boolean = false,
    val noBackToBackMusic: Boolean = false,
    val hasToNewsBank: Boolean = true
) {
    companion object {
        fun resolve(rpfName: String, stationKey: String): Rpf7StationConfig {
            val key = stationKey.lowercase(Locale.ROOT)
            val rpf = rpfName.lowercase(Locale.ROOT)

            fun matches(token: String): Boolean = key.contains(token) || rpf.contains(token)

            val isTalk = matches("radio_05") || matches("radio_11") || key.contains("talk") || rpf.contains("talk")
            val noBackToBackMusic = matches("radio_05") || matches("radio_11") || isTalk

            val isIfruit = matches("radio_23_dlc_xm19_radio") || matches("radio_23") || key.contains("ifruit")
            val isKult = matches("radio_34_dlc_hei4_kult") || matches("radio_34") || key.contains("kult")
            val isMotomami = matches("radio_37_motomami") || matches("radio_37") || key.contains("motomami")

            val isMix = matches("radio_07") || matches("radio_08") || matches("radio_13") || matches("radio_14") ||
                matches("radio_20_thelab") || matches("radio_20") ||
                matches("radio_21_dlc_xm17") || matches("radio_21") ||
                matches("radio_22_dlc_battle_mix1_radio") || matches("radio_22") ||
                matches("radio_27_dlc_prhei4") || matches("radio_27") ||
                matches("radio_35_dlc_hei4_mlr") || matches("radio_35") ||
                matches("radio_36_audioplayer") || matches("radio_36") ||
                key.contains("soulwax") || key.contains("eastlos") || key.contains("worldwide") || key.contains("flylo") ||
                key.contains("thelab") || key.contains("blonded") || key.contains("underground") ||
                key.contains("still slipping") || key.contains("music locker") || key.contains("media player")

            val isUser = matches("radio_19") || key.contains("19_user")
            val isDlc = isIfruit || isKult || isMotomami ||
                matches("radio_20") || matches("radio_21") || matches("radio_22") ||
                matches("radio_27") || matches("radio_35") || matches("radio_36") ||
                key.contains("_dlc_") || rpf.contains("_dlc_")

            val isBlaineCounty = matches("radio_11") || key.contains("11_talk_02") || key.contains("blaine")
            val isRebelRadio = matches("radio_06") || key.contains("country")
            val isMotown = matches("radio_15") || key.contains("motown") || key.contains("lowdown")

            val useIdentsInsteadOfAds = isIfruit || isMotomami
            val useStationLocalAdvertsOnly = isKult

            val advertPool = when {
                isMix || useIdentsInsteadOfAds || useStationLocalAdvertsOnly -> Rpf7AdvertPool.NONE
                isRebelRadio || isBlaineCounty -> Rpf7AdvertPool.COUNTRY
                else -> Rpf7AdvertPool.GENERAL
            }

            // Verified game.dat151.rel flags: base music + WCTR + User allow news; Blaine County, mixes & all DLCs disable news
            val allowsNews = !isMix && !isBlaineCounty && !isDlc

            val isNoB2B = matches("radio_04") || key.contains("punk") ||
                matches("radio_12") || key.contains("reggae") ||
                matches("radio_18") || key.contains("90s_rock")

            // Verified BACK2BACKADS (0x0004): base commercial stations including talk (05, 11) allow B2B ads; 04/12/18/19/DLCs cap at 1 ad
            val allowsBackToBackAds = !isMix && !isNoB2B && !isUser && !isDlc

            return Rpf7StationConfig(
                isTalkRadio = isTalk,
                isContinuousMix = isMix,
                advertPool = advertPool,
                allowsNews = allowsNews,
                allowsBackToBackAds = allowsBackToBackAds,
                useIdentsInsteadOfAds = useIdentsInsteadOfAds,
                useStationLocalAdvertsOnly = useStationLocalAdvertsOnly,
                noBackToBackMusic = noBackToBackMusic,
                hasToNewsBank = !isMotown
            )
        }
    }
}

class Rpf7RadioDirector<TSong, TClip>(
    private val context: Context,
    val stationName: String,
    val config: Rpf7StationConfig,
    private val rng: Random = Random(),
    val engineMode: Rpf7BroadcastEngineMode = Rpf7BroadcastEngineMode.ENHANCED_HYBRID
) {
    var adsEnabled: Boolean = true
    var newsReportsEnabled: Boolean = true
    var weatherChatterEnabled: Boolean = false

    val songQueue = Rpf7DualQueue<TSong>(engineMode, rng)
    val idQueue = Rpf7DualQueue<TClip>(engineMode, rng)
    val soloQueue = Rpf7DualQueue<TClip>(engineMode, rng)
    val generalDjQueue = Rpf7DualQueue<TClip>(engineMode, rng)
    val timeOfDayDjQueue = Rpf7DualQueue<TClip>(engineMode, rng)
    val toAdQueue = Rpf7DualQueue<TClip>(engineMode, rng)
    val toNewsQueue = Rpf7DualQueue<TClip>(engineMode, rng)
    val toWeatherQueue = Rpf7DualQueue<TClip>(engineMode, rng)
    val advertQueue = Rpf7DualQueue<TClip>(engineMode, rng)
    val newsQueue = Rpf7DualQueue<TClip>(engineMode, rng)

    var morningDjList: List<TClip> = emptyList()
    var eveningDjList: List<TClip> = emptyList()
    var nightDjList: List<TClip> = emptyList()

    var newsBank01Count: Int = 0
        private set
    var newsBank02Count: Int = 0
        private set

    private var activeTodBucket: TimeOfDayBucket? = null
    private var lastTodBucketPlayed: TimeOfDayBucket? = null
    private var songsSinceLastTod: Int = Int.MAX_VALUE
    private var lastTodPlayedAtMs: Long = 0L

    private var newsEligibleAtMs: Long = -1L
    private var lastSoloPlayedAtMs: Long = 0L
    private var lastToNewsPlayedAtMs: Long = 0L
    private var lastToAdPlayedAtMs: Long = 0L

    var currentPhase: Gen3DirectorPhase = Gen3DirectorPhase.MUSIC_SWEEP
        private set
    var currentSweepLength: Int = pickNewSweepLength()
        private set
    var songsRemainingInSweep: Int = currentSweepLength
        private set
    var consecutiveSongs: Int = 0
        private set
    var lastSegmentType: RadioSegmentType = RadioSegmentType.None
        private set
    var nextPlannedAction: String = "INITIAL_SONG"
        private set
    var breakScheduled: Boolean = false
        private set

    private fun pickNewSweepLength(): Int {
        if (config.isTalkRadio || config.noBackToBackMusic || config.isContinuousMix) return 1
        val roll = rng.nextInt(100)
        return when {
            roll < 45 -> 2
            roll < 85 -> 3
            else -> 4
        }
    }

    fun rebuildTimeOfDayQueueIfNeeded(nowMs: Long = System.currentTimeMillis()) {
        val currentBucket = BroadcastAtmosphereClock.getTimeOfDay(context, SeriesEra.GEN3_RPF7, nowMs)
        if (currentBucket != activeTodBucket) {
            activeTodBucket = currentBucket
            val list = if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) {
                when (currentBucket) {
                    TimeOfDayBucket.MORNING -> morningDjList
                    TimeOfDayBucket.EVENING -> eveningDjList
                    TimeOfDayBucket.AFTERNOON, TimeOfDayBucket.NIGHT, TimeOfDayBucket.GENERAL -> emptyList()
                }
            } else {
                when (currentBucket) {
                    TimeOfDayBucket.MORNING -> morningDjList
                    TimeOfDayBucket.EVENING -> eveningDjList.ifEmpty { nightDjList.ifEmpty { morningDjList } }
                    TimeOfDayBucket.NIGHT -> nightDjList.ifEmpty { eveningDjList.ifEmpty { morningDjList } }
                    TimeOfDayBucket.AFTERNOON, TimeOfDayBucket.GENERAL -> emptyList()
                }
            }
            timeOfDayDjQueue.reset(list)
        }
    }

    @Synchronized
    fun drawDryDjChatter(
        allowTod: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): TClip? {
        rebuildTimeOfDayQueueIfNeeded(nowMs)
        val currentBucket = activeTodBucket ?: BroadcastAtmosphereClock.getTimeOfDay(context, SeriesEra.GEN3_RPF7, nowMs)
        val todCooldownSatisfied = if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) {
            currentBucket != lastTodBucketPlayed ||
                lastTodPlayedAtMs == 0L ||
                (nowMs - lastTodPlayedAtMs) >= AUTHENTIC_TOD_COOLDOWN_MS
        } else {
            currentBucket != lastTodBucketPlayed ||
                (songsSinceLastTod >= 3 && (nowMs - lastTodPlayedAtMs) >= HYBRID_TOD_COOLDOWN_MS)
        }

        val todEligible = allowTod &&
            timeOfDayDjQueue.isNotEmpty() &&
            todCooldownSatisfied

        if (todEligible) {
            val isFreshBucket = currentBucket != lastTodBucketPlayed
            val useTod = when {
                generalDjQueue.isEmpty() -> true
                isFreshBucket -> rng.nextInt(100) < 60
                else -> rng.nextInt(100) < 35
            }
            if (useTod) {
                val clip = timeOfDayDjQueue.next()
                lastTodBucketPlayed = currentBucket
                songsSinceLastTod = 0
                lastTodPlayedAtMs = nowMs
                return clip
            }
            return generalDjQueue.next()
        }

        return if (generalDjQueue.isNotEmpty()) generalDjQueue.next() else null
    }

    private fun isNewsEligible(nowMs: Long): Boolean {
        if (!newsReportsEnabled || !config.allowsNews || newsQueue.isEmpty()) return false
        if (engineMode != Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) return true
        if (newsEligibleAtMs < 0L) {
            newsEligibleAtMs = nowMs + rng.nextInt(AUTHENTIC_NEWS_INITIAL_MAX_OFFSET_MS + 1).toLong()
        }
        return nowMs >= newsEligibleAtMs
    }

    private fun isSoloEligible(nowMs: Long): Boolean {
        if (soloQueue.isEmpty()) return false
        if (engineMode != Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) return true
        return lastSoloPlayedAtMs == 0L || (nowMs - lastSoloPlayedAtMs) >= AUTHENTIC_SOLO_COOLDOWN_MS
    }

    private fun isToNewsEligible(nowMs: Long): Boolean {
        if (!config.hasToNewsBank || toNewsQueue.isEmpty()) return false
        if (engineMode != Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) return true
        return lastToNewsPlayedAtMs == 0L || (nowMs - lastToNewsPlayedAtMs) >= AUTHENTIC_LEAD_IN_COOLDOWN_MS
    }

    private fun isToAdEligible(nowMs: Long): Boolean {
        if (toAdQueue.isEmpty()) return false
        if (engineMode != Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) return true
        return lastToAdPlayedAtMs == 0L || (nowMs - lastToAdPlayedAtMs) >= AUTHENTIC_LEAD_IN_COOLDOWN_MS
    }

    private fun isAdvertEligible(): Boolean {
        if (config.useStationLocalAdvertsOnly) return adsEnabled && advertQueue.isNotEmpty()
        return adsEnabled && config.advertPool != Rpf7AdvertPool.NONE && advertQueue.isNotEmpty()
    }

    fun canRunBreak(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (config.isContinuousMix) return false
        if (config.useIdentsInsteadOfAds) {
            return idQueue.isNotEmpty() || isSoloEligible(nowMs)
        }
        if (config.useStationLocalAdvertsOnly) {
            return isAdvertEligible()
        }
        return isAdvertEligible() || isNewsEligible(nowMs)
    }

    private fun planBreakBlock(nowMs: Long): Gen3BroadcastEvent.BreakBlockEvent<TClip> {
        val standalone = ArrayList<StandaloneBreakClip<TClip>>()

        if (config.useIdentsInsteadOfAds) {
            if (isSoloEligible(nowMs) && (idQueue.isEmpty() || rng.nextInt(100) < 45)) {
                standalone.add(StandaloneBreakClip(soloQueue.next(), RadioSegmentType.DJChatter, "BREAK_SOLO"))
                lastSoloPlayedAtMs = nowMs
            }
            if (idQueue.isNotEmpty()) {
                standalone.add(StandaloneBreakClip(idQueue.next(), RadioSegmentType.Announcer, "RETURN_ID"))
            }
            return Gen3BroadcastEvent.BreakBlockEvent(
                outroDryLeadIn = null,
                outroLeadInRole = null,
                standaloneClips = standalone
            )
        }

        val canAd = isAdvertEligible()
        val canNews = !config.useStationLocalAdvertsOnly && isNewsEligible(nowMs)

        var outroLeadIn: TClip? = null
        var outroLeadInRole: String? = null

        val isNewsBreak = canNews && (!canAd || rng.nextInt(100) < 30)

        if (isNewsBreak) {
            if (isToNewsEligible(nowMs) && rng.nextInt(100) < 65) {
                outroLeadIn = toNewsQueue.next()
                outroLeadInRole = "TO_NEWS"
                lastToNewsPlayedAtMs = nowMs
            }
            if (newsQueue.isNotEmpty()) {
                standalone.add(StandaloneBreakClip(newsQueue.next(), RadioSegmentType.NewsReport, "NEWS_REPORT"))
                if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) {
                    newsEligibleAtMs = nowMs + AUTHENTIC_NEWS_COOLDOWN_MS
                }
            }
        } else if (canAd) {
            if (isToAdEligible(nowMs) && rng.nextInt(100) < 65) {
                outroLeadIn = toAdQueue.next()
                outroLeadInRole = "TO_AD"
                lastToAdPlayedAtMs = nowMs
            }
            val adCount = if (config.allowsBackToBackAds && rng.nextInt(100) < 30 && advertQueue.size() >= 2) 2 else 1
            repeat(adCount) { i ->
                if (advertQueue.isNotEmpty()) {
                    standalone.add(StandaloneBreakClip(advertQueue.next(), RadioSegmentType.Commercial, "AD_${i + 1}"))
                }
            }
        }

        val returnIdChance = if (engineMode == Rpf7BroadcastEngineMode.AUTHENTIC_1TO1) 100 else 90
        if (standalone.isNotEmpty() && idQueue.isNotEmpty() && rng.nextInt(100) < returnIdChance) {
            standalone.add(StandaloneBreakClip(idQueue.next(), RadioSegmentType.Announcer, "RETURN_ID"))
        }

        return Gen3BroadcastEvent.BreakBlockEvent(
            outroDryLeadIn = outroLeadIn,
            outroLeadInRole = outroLeadInRole,
            standaloneClips = standalone
        )
    }

    @Synchronized
    fun pickNextEvent(
        pickIntro: (TSong) -> TClip? = { null },
        pickFallbackIntro: () -> TClip? = { null },
        nowMs: Long = System.currentTimeMillis()
    ): Gen3BroadcastEvent<TSong, TClip> {
        rebuildTimeOfDayQueueIfNeeded(nowMs)

        if (songsRemainingInSweep <= 0 && !breakScheduled) {
            if (canRunBreak(nowMs)) {
                val breakBlock = planBreakBlock(nowMs)
                if (breakBlock.standaloneClips.isNotEmpty()) {
                    breakScheduled = true
                    currentPhase = Gen3DirectorPhase.BREAK_BLOCK
                    nextPlannedAction = "PLAY_BREAK_BLOCK (${breakBlock.standaloneClips.size} standalone clips)"
                    logSnapshot()
                    return breakBlock
                }
            } else if (!config.isContinuousMix &&
                lastSegmentType == RadioSegmentType.Song &&
                idQueue.isNotEmpty() &&
                (config.noBackToBackMusic || (newsReportsEnabled && config.allowsNews && newsQueue.isNotEmpty()))
            ) {
                val fallbackId = Gen3BroadcastEvent.InterludeEvent(
                    clip = idQueue.next(),
                    segmentType = RadioSegmentType.Announcer,
                    role = "BREAK_FALLBACK_ID",
                    isDryOverlayEligible = false
                )
                currentPhase = Gen3DirectorPhase.INTERLUDE
                lastSegmentType = RadioSegmentType.Announcer
                consecutiveSongs = 0
                nextPlannedAction = "BREAK_FALLBACK_ID"
                logSnapshot()
                return fallbackId
            }
            startNewSweep()
        }

        if (breakScheduled || songsRemainingInSweep <= 0) {
            startNewSweep()
        }

        // Mid-Sweep Interlude (~25% between songs, or mandatory if noBackToBackMusic)
        if (!config.isContinuousMix && currentPhase == Gen3DirectorPhase.MUSIC_SWEEP && lastSegmentType == RadioSegmentType.Song && consecutiveSongs >= 1) {
            val interludeChance = if (config.noBackToBackMusic) 100 else 25
            if (rng.nextInt(100) < interludeChance) {
                val interlude = pickMidSweepInterlude(nowMs)
                if (interlude != null) {
                    currentPhase = Gen3DirectorPhase.INTERLUDE
                    lastSegmentType = interlude.segmentType
                    consecutiveSongs = 0
                    nextPlannedAction = "MID_SWEEP_INTERLUDE (${interlude.role})"
                    logSnapshot()
                    return interlude
                }
            }
        }

        currentPhase = Gen3DirectorPhase.MUSIC_SWEEP
        if (songQueue.isEmpty()) {
            throw IllegalStateException("Rpf7RadioDirector[$stationName]: songQueue is empty")
        }
        val song = songQueue.next()
        if (songsSinceLastTod < Int.MAX_VALUE) {
            songsSinceLastTod++
        }

        // Intro Overlay selection:
        // 1. First try song-specific intro (~70%)
        var intro: TClip? = null
        var isFallback = false
        if (!config.isTalkRadio) {
            if (rng.nextInt(100) < 70) {
                intro = pickIntro(song)
            }
            // 2. If no song-specific intro, ~50% chance to roll dry general/time fallback intro
            if (intro == null && rng.nextInt(100) < 50) {
                val fb = pickFallbackIntro()
                if (fb != null) {
                    intro = fb
                    isFallback = true
                }
            }
        }

        songsRemainingInSweep--
        consecutiveSongs++
        lastSegmentType = RadioSegmentType.Song
        nextPlannedAction = "PLAY_SONG (remainingInSweep=$songsRemainingInSweep, intro=${intro != null}, fallback=$isFallback)"
        logSnapshot()
        return Gen3BroadcastEvent.SongEvent(song, intro, isFallbackIntroOverlay = isFallback)
    }

    private fun pickMidSweepInterlude(nowMs: Long): Gen3BroadcastEvent.InterludeEvent<TClip>? {
        val hasSolo = isSoloEligible(nowMs)
        val hasId = idQueue.isNotEmpty()
        val hasDj = timeOfDayDjQueue.isNotEmpty() || generalDjQueue.isNotEmpty()
        if (!hasSolo && !hasId && !hasDj) return null

        val roll = rng.nextInt(100)
        return when {
            hasSolo && roll < 40 -> {
                lastSoloPlayedAtMs = nowMs
                Gen3BroadcastEvent.InterludeEvent(soloQueue.next(), RadioSegmentType.DJChatter, "INTERLUDE_SOLO", isDryOverlayEligible = false)
            }
            hasId && roll < 75 -> {
                Gen3BroadcastEvent.InterludeEvent(idQueue.next(), RadioSegmentType.Announcer, "INTERLUDE_ID", isDryOverlayEligible = false)
            }
            hasDj -> {
                val clip = drawDryDjChatter(nowMs = nowMs)
                when {
                    clip != null -> Gen3BroadcastEvent.InterludeEvent(clip, RadioSegmentType.DJChatter, "INTERLUDE_CHATTER", isDryOverlayEligible = true)
                    hasId -> Gen3BroadcastEvent.InterludeEvent(idQueue.next(), RadioSegmentType.Announcer, "INTERLUDE_ID", isDryOverlayEligible = false)
                    hasSolo -> {
                        lastSoloPlayedAtMs = nowMs
                        Gen3BroadcastEvent.InterludeEvent(soloQueue.next(), RadioSegmentType.DJChatter, "INTERLUDE_SOLO", isDryOverlayEligible = false)
                    }
                    else -> null
                }
            }
            hasId -> {
                Gen3BroadcastEvent.InterludeEvent(idQueue.next(), RadioSegmentType.Announcer, "INTERLUDE_ID", isDryOverlayEligible = false)
            }
            hasSolo -> {
                lastSoloPlayedAtMs = nowMs
                Gen3BroadcastEvent.InterludeEvent(soloQueue.next(), RadioSegmentType.DJChatter, "INTERLUDE_SOLO", isDryOverlayEligible = false)
            }
            else -> null
        }
    }

    @Synchronized
    fun onBreakCompleted() {
        startNewSweep()
        logSnapshot()
    }

    private fun startNewSweep() {
        breakScheduled = false
        currentPhase = Gen3DirectorPhase.MUSIC_SWEEP
        currentSweepLength = pickNewSweepLength()
        songsRemainingInSweep = currentSweepLength
        consecutiveSongs = 0
        lastSegmentType = RadioSegmentType.None
        nextPlannedAction = "START_NEW_SWEEP (length=$currentSweepLength)"
    }

    fun getSnapshot(): Gen3DirectorSnapshot {
        return Gen3DirectorSnapshot(
            phase = currentPhase,
            songsRemainingInSweep = songsRemainingInSweep,
            currentSweepLength = currentSweepLength,
            consecutiveSongs = consecutiveSongs,
            pendingBreakClips = 0,
            lastAction = nextPlannedAction
        )
    }

    private fun logSnapshot() {
        GTRadioLogger.logVerbose("DIRECTOR") {
            "Rpf7[$stationName/${engineMode.name}]: phase=$currentPhase, sweepRemaining=$songsRemainingInSweep/$currentSweepLength, action=$nextPlannedAction"
        }
    }

    fun resetAdverts(items: List<TClip>, trackKeyExtractor: (TClip) -> String) {
        val eligible = items.filter { !isTvAdvertStem(trackKeyExtractor(it)) }
        advertQueue.reset(eligible)
    }

    fun resetNews(items: List<TClip>, trackKeyExtractor: (TClip) -> String) {
        var bank01 = 0
        var bank02 = 0
        for (item in items) {
            when (classifyNewsBank(trackKeyExtractor(item))) {
                Rpf7NewsBank.RADIO_NEWS_01 -> bank01++
                Rpf7NewsBank.RADIO_NEWS_02 -> bank02++
                Rpf7NewsBank.OTHER -> Unit
            }
        }
        newsBank01Count = bank01
        newsBank02Count = bank02
        newsQueue.reset(items)
    }

    companion object {
        private const val AUTHENTIC_NEWS_COOLDOWN_MS = 600_000L
        private const val AUTHENTIC_NEWS_INITIAL_MAX_OFFSET_MS = 300_000
        private const val AUTHENTIC_SOLO_COOLDOWN_MS = 90_000L
        private const val AUTHENTIC_LEAD_IN_COOLDOWN_MS = 180_000L
        private const val AUTHENTIC_TOD_COOLDOWN_MS = 60_000L
        private const val HYBRID_TOD_COOLDOWN_MS = 8 * 60_000L

        /**
         * Returns true for ALL non-radio TV content (TV commercials AND full ~12-min TV shows
         * such as mono_tv_ad_*, mono_tv_prb_*, mono_tv_mrhd_*, mono_tv_rsr_*, mono_tv_bright_*)
         * that must be excluded from FM radio commercial breaks.
         */
        fun isTvAdvertStem(nameOrStem: String): Boolean {
            val stem = nameOrStem.lowercase(Locale.ROOT).removeSuffix(".awc")
            return stem.startsWith("mono_tv_") ||
                stem.startsWith("tv_") ||
                stem.contains("_tv_")
        }

        fun classifyNewsBank(nameOrStem: String): Rpf7NewsBank {
            val stem = nameOrStem.lowercase(Locale.ROOT).removeSuffix(".awc")
            val match = Regex("^mono_news_(\\d+)").find(stem) ?: return Rpf7NewsBank.OTHER
            val num = match.groupValues[1].toIntOrNull() ?: return Rpf7NewsBank.OTHER
            return when (num) {
                in 1..64 -> Rpf7NewsBank.RADIO_NEWS_01
                in 81..123 -> Rpf7NewsBank.RADIO_NEWS_02
                else -> Rpf7NewsBank.OTHER
            }
        }
    }
}
