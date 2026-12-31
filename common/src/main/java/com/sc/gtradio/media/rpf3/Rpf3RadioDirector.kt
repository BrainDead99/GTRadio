package com.sc.gtradio.media.rpf3

import android.content.Context
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.BroadcastAtmosphereClock
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.TimeOfDayBucket
import com.sc.gtradio.media.WeatherState
import com.sc.gtradio.media.core.Gen3BroadcastEvent
import com.sc.gtradio.media.core.Gen3DirectorPhase
import com.sc.gtradio.media.core.Gen3DirectorSnapshot
import com.sc.gtradio.media.core.RadioSegmentType
import com.sc.gtradio.media.core.StandaloneBreakClip
import java.util.Locale
import java.util.Random

enum class Rpf3BroadcastEngineMode(val prefValue: String) {
    ENHANCED_HYBRID("enhanced_hybrid"),
    AUTHENTIC_1TO1("authentic_1to1");

    companion object {
        const val PREF_KEY = "rpf3_broadcast_engine_mode"

        fun fromPref(raw: String?): Rpf3BroadcastEngineMode {
            return values().firstOrNull { it.prefValue == raw } ?: ENHANCED_HYBRID
        }
    }
}

data class Rpf3StationFlags(
    val isSequentialMix: Boolean = false,
    val isStockContinuousMix: Boolean = false,
    val isTalkShowStation: Boolean = false,
    val isSpanishStation: Boolean = false,
    val isRussianStation: Boolean = false,
    val noBackToBackMusic: Boolean = false,
    val allowBackToBackAds: Boolean = true,
    val identsInsteadOfAds: Boolean = false,
    val volumeTrimDb: Int = 0
) {
    companion object {
        fun resolve(stationKeyOrName: String): Rpf3StationFlags {
            val normalized = stationKeyOrName
                .trim()
                .lowercase(Locale.ROOT)
                .removeSuffix(".rpf")
                .removePrefix("radio_")
                .removePrefix("ep1_")
                .removePrefix("ep2_")
                .removePrefix("e1_")
                .removePrefix("e2_")
            return when {
                normalized == "afro_beat" || normalized.contains("if99") ->
                    Rpf3StationFlags(allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "babylon" || normalized.contains("tuff_gong") || normalized.contains("tuff gong") ->
                    Rpf3StationFlags(allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "beat_95" || normalized.contains("the beat") || normalized.contains("beat_102") ->
                    Rpf3StationFlags(isSequentialMix = true, isStockContinuousMix = true, allowBackToBackAds = true, volumeTrimDb = -1)
                normalized == "bobby_konders" || normalized.contains("massive b") || normalized.contains("massive_b") ->
                    Rpf3StationFlags(isSequentialMix = true, isStockContinuousMix = true, allowBackToBackAds = true, volumeTrimDb = -2)
                normalized == "classical_ambient" || normalized.contains("the journey") ->
                    Rpf3StationFlags(noBackToBackMusic = true, identsInsteadOfAds = true, allowBackToBackAds = false, volumeTrimDb = 0)
                normalized == "dance_mix" || normalized.contains("electro-choc") || normalized.contains("electro_choc") ->
                    Rpf3StationFlags(isSequentialMix = true, isStockContinuousMix = true, allowBackToBackAds = true, volumeTrimDb = -3)
                normalized == "dance_rock" || normalized.contains("radio broker") || normalized.contains("radio_broker") ->
                    Rpf3StationFlags(allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "fusion_fm" || normalized.contains("fusion fm") ->
                    Rpf3StationFlags(allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "hardcore" || normalized.contains("lchc") || normalized.contains("liberty city hardcore") ->
                    Rpf3StationFlags(isSequentialMix = true, isStockContinuousMix = true, allowBackToBackAds = true, volumeTrimDb = -2)
                normalized == "jazz_nation" || normalized.contains("jnr") || normalized.contains("jazz nation") ->
                    Rpf3StationFlags(noBackToBackMusic = true, allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "k109_the_studio" || normalized.contains("k109") ->
                    Rpf3StationFlags(noBackToBackMusic = true, allowBackToBackAds = true, volumeTrimDb = -2)
                normalized == "lazlow" || normalized.contains("integrity") ->
                    Rpf3StationFlags(isTalkShowStation = true, allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "liberty_rock" || normalized.contains("liberty rock") ->
                    Rpf3StationFlags(noBackToBackMusic = true, allowBackToBackAds = true, volumeTrimDb = -3)
                normalized == "ny_classics" || normalized.contains("classics") ->
                    Rpf3StationFlags(isSequentialMix = true, isStockContinuousMix = true, allowBackToBackAds = true, volumeTrimDb = -2)
                normalized == "plr" || normalized.contains("public liberty") ->
                    Rpf3StationFlags(isTalkShowStation = true, noBackToBackMusic = true, allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "san_juan_sounds" || normalized.contains("san juan") ->
                    Rpf3StationFlags(
                        isSpanishStation = true,
                        isSequentialMix = true,
                        isStockContinuousMix = true,
                        allowBackToBackAds = true,
                        volumeTrimDb = -3
                    )
                normalized == "the_vibe" || normalized.contains("the vibe") ->
                    Rpf3StationFlags(noBackToBackMusic = true, allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "vladivostok" ->
                    Rpf3StationFlags(
                        isRussianStation = true,
                        isSequentialMix = true,
                        isStockContinuousMix = true,
                        allowBackToBackAds = true,
                        volumeTrimDb = -3
                    )
                normalized == "wktt" ->
                    Rpf3StationFlags(isTalkShowStation = true, allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "ramjamfm" || normalized.contains("ramjam") ->
                    Rpf3StationFlags(isSequentialMix = true, isStockContinuousMix = true, allowBackToBackAds = true, volumeTrimDb = 0)
                normalized == "meditation" || normalized.contains("self-actualization") || normalized.contains("self_actualization") ->
                    Rpf3StationFlags(noBackToBackMusic = true, identsInsteadOfAds = true, allowBackToBackAds = false, volumeTrimDb = 0)
                else ->
                    Rpf3StationFlags()
            }
        }
    }
}

class Rpf3HistoryPicker<T>(
    private val historyCapacity: Int,
    private val rng: Random,
    private var weightOf: (T) -> Float = { 1.0f }
) {
    private var items: List<T> = emptyList()
    private val recentHistory = ArrayDeque<T>()
    private var sequentialIndex = -1

    fun reset(newItems: List<T>, customWeightOf: ((T) -> Float)? = null) {
        items = newItems.toList()
        if (customWeightOf != null) {
            weightOf = customWeightOf
        }
        sequentialIndex = -1
        val valid = items.toSet()
        val kept = recentHistory.filter { it in valid }
        recentHistory.clear()
        for (item in kept.takeLast(historyCapacity)) {
            recentHistory.addLast(item)
        }
    }

    fun isEmpty(): Boolean = items.isEmpty()
    fun isNotEmpty(): Boolean = items.isNotEmpty()
    fun size(): Int = items.size

    fun peek(): T? {
        if (items.isEmpty()) return null
        val eligible = eligiblePool()
        return eligible.firstOrNull() ?: items.firstOrNull()
    }

    fun next(
        mode: Rpf3BroadcastEngineMode = Rpf3BroadcastEngineMode.ENHANCED_HYBRID,
        isSequential: Boolean = false
    ): T {
        if (items.isEmpty()) {
            throw NoSuchElementException("Rpf3HistoryPicker pool is empty")
        }
        val chosen = if (items.size == 1) {
            items[0]
        } else if (isSequential) {
            sequentialIndex = (sequentialIndex + 1) % items.size
            items[sequentialIndex]
        } else {
            val eligible = eligiblePool()
            pickWeighted(eligible, mode)
        }
        recordHistory(chosen)
        return chosen
    }

    /**
     * Picks the next item strictly matching [predicate], respecting recent history within that
     * filtered subset. Returns `null` if no items satisfy [predicate] (never crossing origins).
     */
    fun nextFiltered(
        mode: Rpf3BroadcastEngineMode = Rpf3BroadcastEngineMode.ENHANCED_HYBRID,
        predicate: (T) -> Boolean
    ): T? {
        val matching = items.filter(predicate)
        if (matching.isEmpty()) return null
        val chosen = if (matching.size == 1) {
            matching[0]
        } else {
            val cap = minOf(historyCapacity, (matching.size - 1).coerceAtLeast(0))
            val blocked = if (cap > 0 && recentHistory.isNotEmpty()) {
                recentHistory.filter(predicate).takeLast(cap).toSet()
            } else {
                emptySet()
            }
            val eligible = matching.filter { it !in blocked }.ifEmpty { matching }
            pickWeighted(eligible, mode)
        }
        recordHistory(chosen)
        return chosen
    }

    fun hasAnyMatching(predicate: (T) -> Boolean): Boolean = items.any(predicate)

    private fun eligiblePool(): List<T> {
        val cap = minOf(historyCapacity, (items.size - 1).coerceAtLeast(0))
        if (cap <= 0 || recentHistory.isEmpty()) return items
        val blocked = recentHistory.takeLast(cap).toSet()
        val filtered = items.filter { it !in blocked }
        return if (filtered.isNotEmpty()) filtered else listOf(recentHistory.first())
    }

    private fun pickWeighted(pool: List<T>, mode: Rpf3BroadcastEngineMode): T {
        if (pool.size == 1) return pool[0]
        val historyList = recentHistory.toList()
        val maxRank = historyList.size
        var totalWeight = 0.0
        val weights = DoubleArray(pool.size)
        for (i in pool.indices) {
            val item = pool[i]
            val baseWeight = weightOf(item).coerceAtLeast(0.01f).toDouble()
            val factor = if (mode == Rpf3BroadcastEngineMode.AUTHENTIC_1TO1) {
                baseWeight
            } else {
                val lastIdx = historyList.lastIndexOf(item)
                val ageRank = if (lastIdx < 0) maxRank else (historyList.lastIndex - lastIdx)
                baseWeight * (1.0 + ageRank * 0.35)
            }
            weights[i] = factor
            totalWeight += factor
        }
        if (totalWeight <= 0.0) {
            return pool[rng.nextInt(pool.size)]
        }
        var roll = rng.nextDouble() * totalWeight
        for (i in pool.indices) {
            roll -= weights[i]
            if (roll <= 0.0) return pool[i]
        }
        return pool.last()
    }

    private fun recordHistory(item: T) {
        if (historyCapacity <= 0) return
        while (recentHistory.size >= historyCapacity) {
            recentHistory.removeFirst()
        }
        recentHistory.addLast(item)
    }
}

class Rpf3RadioDirector<TSong, TClip>(
    private val context: Context,
    val stationName: String,
    val isTalkRadio: Boolean,
    var isContinuousMix: Boolean,
    var isNoCommercialStation: Boolean,
    var maxAdsPerBreak: Int,
    private val rng: Random = Random(),
    val engineMode: Rpf3BroadcastEngineMode = Rpf3BroadcastEngineMode.ENHANCED_HYBRID,
    val stationFlags: Rpf3StationFlags = Rpf3StationFlags.resolve(stationName)
) {
    var adsEnabled: Boolean = true
    var newsReportsEnabled: Boolean = true
    var weatherChatterEnabled: Boolean = true

    /**
     * When `true` (Dual-Personality merged stations in Unified Combined mode), all DJ/ID/solo/to_*
     * voice draws are strictly isolated to [activeOrigin] so Base and Episodic hosts never mix.
     */
    var strictOriginIsolation: Boolean = false
    var originOfSong: ((TSong) -> Rpf3ContentOrigin)? = null
    var originOfClip: ((TClip) -> Rpf3ContentOrigin)? = null
    @Volatile
    var activeOrigin: Rpf3ContentOrigin = Rpf3ContentOrigin.BASE

    private fun clipMatchesActiveOrigin(clip: TClip): Boolean {
        if (!strictOriginIsolation) return true
        val fn = originOfClip ?: return true
        return fn(clip) == activeOrigin
    }

    private fun drawOriginClip(queue: Rpf3HistoryPicker<TClip>): TClip? {
        if (queue.isEmpty()) return null
        return if (!strictOriginIsolation) {
            queue.next(engineMode)
        } else {
            queue.nextFiltered(engineMode, ::clipMatchesActiveOrigin)
        }
    }

    private fun hasOriginClip(queue: Rpf3HistoryPicker<TClip>): Boolean {
        if (queue.isEmpty()) return false
        return if (!strictOriginIsolation) true else queue.hasAnyMatching(::clipMatchesActiveOrigin)
    }

    val songQueue = Rpf3HistoryPicker<TSong>(SONG_HISTORY_CAPACITY, rng)
    val idQueue = Rpf3HistoryPicker<TClip>(SPEECH_HISTORY_CAPACITY, rng)
    val soloQueue = Rpf3HistoryPicker<TClip>(SPEECH_HISTORY_CAPACITY, rng)
    val generalDjQueue = Rpf3HistoryPicker<TClip>(SPEECH_HISTORY_CAPACITY, rng)
    val timeOfDayDjQueue = Rpf3HistoryPicker<TClip>(SPEECH_HISTORY_CAPACITY, rng)
    val toAdQueue = Rpf3HistoryPicker<TClip>(SPEECH_HISTORY_CAPACITY, rng)
    val toNewsQueue = Rpf3HistoryPicker<TClip>(SPEECH_HISTORY_CAPACITY, rng)
    val toWeatherQueue = Rpf3HistoryPicker<TClip>(SPEECH_HISTORY_CAPACITY, rng)
    val advertQueue = Rpf3HistoryPicker<TClip>(SONG_HISTORY_CAPACITY, rng)
    val newsQueue = Rpf3HistoryPicker<TClip>(SONG_HISTORY_CAPACITY, rng)

    val weatherSunQueue = Rpf3HistoryPicker<TClip>(SONG_HISTORY_CAPACITY, rng)
    val weatherCloudQueue = Rpf3HistoryPicker<TClip>(SONG_HISTORY_CAPACITY, rng)
    val weatherFogQueue = Rpf3HistoryPicker<TClip>(SONG_HISTORY_CAPACITY, rng)
    val weatherRainQueue = Rpf3HistoryPicker<TClip>(SONG_HISTORY_CAPACITY, rng)
    val weatherWindQueue = Rpf3HistoryPicker<TClip>(SONG_HISTORY_CAPACITY, rng)
    val weatherQueue = Rpf3HistoryPicker<TClip>(SONG_HISTORY_CAPACITY, rng)

    var morningDjList: List<TClip> = emptyList()
    var afternoonDjList: List<TClip> = emptyList()
    var eveningDjList: List<TClip> = emptyList()
    var nightDjList: List<TClip> = emptyList()

    private var activeTodBucket: TimeOfDayBucket? = null
    private var lastTodBucketPlayed: TimeOfDayBucket? = null
    private var songsSinceLastTod: Int = Int.MAX_VALUE
    private var lastTodPlayedAtMs: Long = 0L
    private var lastNewsPlayedAtMs: Long = 0L
    private var lastWeatherPlayedAtMs: Long = 0L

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
        return when {
            isTalkRadio || isContinuousMix || isNoCommercialStation -> 1
            stationFlags.noBackToBackMusic -> 1
            engineMode == Rpf3BroadcastEngineMode.AUTHENTIC_1TO1 -> 2
            else -> if (rng.nextInt(100) < 45) 1 else 2
        }
    }

    private fun getEffectiveClockHour(nowMs: Long): Int {
        return BroadcastAtmosphereClock.getClockSnapshot(context, SeriesEra.GEN3_RPF3, nowMs).hour
    }

    private fun resolveTimeOfDayBucket(nowMs: Long): TimeOfDayBucket {
        if (engineMode != Rpf3BroadcastEngineMode.AUTHENTIC_1TO1) {
            return BroadcastAtmosphereClock.getTimeOfDay(context, SeriesEra.GEN3_RPF3, nowMs, log = false)
        }
        val hour = getEffectiveClockHour(nowMs)
        return when {
            hour in 5..8 -> TimeOfDayBucket.MORNING
            hour in 12..15 -> TimeOfDayBucket.AFTERNOON
            hour in 17..19 -> TimeOfDayBucket.EVENING
            hour >= 21 || hour < 3 -> TimeOfDayBucket.NIGHT
            else -> TimeOfDayBucket.GENERAL // Dead hours: 3..4, 9..11, 16, 20
        }
    }

    fun rebuildTimeOfDayQueueIfNeeded(nowMs: Long = System.currentTimeMillis()) {
        val currentBucket = resolveTimeOfDayBucket(nowMs)
        if (currentBucket != activeTodBucket) {
            activeTodBucket = currentBucket
            val list = when (currentBucket) {
                TimeOfDayBucket.MORNING -> morningDjList
                TimeOfDayBucket.AFTERNOON -> afternoonDjList.ifEmpty { morningDjList }
                TimeOfDayBucket.EVENING -> eveningDjList.ifEmpty { afternoonDjList.ifEmpty { morningDjList } }
                TimeOfDayBucket.NIGHT -> nightDjList.ifEmpty { eveningDjList.ifEmpty { morningDjList } }
                TimeOfDayBucket.GENERAL -> emptyList()
            }
            timeOfDayDjQueue.reset(list)
        }
    }

    private fun drawOriginTodClip(bucket: TimeOfDayBucket): TClip? {
        if (!strictOriginIsolation) {
            return if (timeOfDayDjQueue.isNotEmpty()) timeOfDayDjQueue.next(engineMode) else null
        }
        val bucketList = when (bucket) {
            TimeOfDayBucket.MORNING -> morningDjList
            TimeOfDayBucket.AFTERNOON -> afternoonDjList
            TimeOfDayBucket.EVENING -> eveningDjList
            TimeOfDayBucket.NIGHT -> nightDjList
            TimeOfDayBucket.GENERAL -> emptyList()
        }
        val filtered = bucketList.filter(::clipMatchesActiveOrigin)
        if (filtered.isNotEmpty()) {
            return filtered[rng.nextInt(filtered.size)]
        }
        // Fallback within the SAME origin only (never cross origins)
        val sameOriginMorning = morningDjList.filter(::clipMatchesActiveOrigin)
        return if (sameOriginMorning.isNotEmpty()) sameOriginMorning[rng.nextInt(sameOriginMorning.size)] else null
    }

    private fun hasOriginTodClip(bucket: TimeOfDayBucket): Boolean {
        if (!strictOriginIsolation) return timeOfDayDjQueue.isNotEmpty()
        val bucketList = when (bucket) {
            TimeOfDayBucket.MORNING -> morningDjList
            TimeOfDayBucket.AFTERNOON -> afternoonDjList
            TimeOfDayBucket.EVENING -> eveningDjList
            TimeOfDayBucket.NIGHT -> nightDjList
            TimeOfDayBucket.GENERAL -> emptyList()
        }
        return bucketList.any(::clipMatchesActiveOrigin) || morningDjList.any(::clipMatchesActiveOrigin)
    }

    @Synchronized
    fun drawDryDjChatter(
        allowTod: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): TClip? {
        rebuildTimeOfDayQueueIfNeeded(nowMs)
        val currentBucket = activeTodBucket ?: resolveTimeOfDayBucket(nowMs)
        val todCooldownMs = if (engineMode == Rpf3BroadcastEngineMode.AUTHENTIC_1TO1) {
            AUTHENTIC_TOD_COOLDOWN_MS
        } else {
            HYBRID_TOD_COOLDOWN_MS
        }
        val cooldownSatisfied = currentBucket != lastTodBucketPlayed ||
            (songsSinceLastTod >= 3 && (lastTodPlayedAtMs == 0L || (nowMs - lastTodPlayedAtMs) >= todCooldownMs))

        val todEligible = allowTod &&
            currentBucket != TimeOfDayBucket.GENERAL &&
            hasOriginTodClip(currentBucket) &&
            cooldownSatisfied

        if (todEligible) {
            val isFreshBucket = currentBucket != lastTodBucketPlayed
            val hasGeneral = hasOriginClip(generalDjQueue)
            val useTod = when {
                !hasGeneral -> true
                isFreshBucket -> rng.nextInt(100) < 60
                else -> rng.nextInt(100) < 35
            }
            if (useTod) {
                val clip = drawOriginTodClip(currentBucket)
                if (clip != null) {
                    lastTodBucketPlayed = currentBucket
                    songsSinceLastTod = 0
                    lastTodPlayedAtMs = nowMs
                    return clip
                }
            }
            return drawOriginClip(generalDjQueue)
        }

        return drawOriginClip(generalDjQueue)
    }

    fun shouldPlayDryOutro(): Boolean {
        return !isTalkRadio && !isContinuousMix && rng.nextInt(100) < OUTRO_DRY_OVERLAY_PERCENT
    }

    private fun isDaylightWeatherAllowed(state: WeatherState, nowMs: Long): Boolean {
        if (state != WeatherState.SUN && state != WeatherState.CLOUD) return true
        val hour = getEffectiveClockHour(nowMs)
        return hour in 6..18
    }

    fun hasAnyWeather(nowMs: Long = System.currentTimeMillis()): Boolean {
        val daylight = getEffectiveClockHour(nowMs) in 6..18
        return (daylight && (weatherSunQueue.isNotEmpty() || weatherCloudQueue.isNotEmpty())) ||
            weatherFogQueue.isNotEmpty() ||
            weatherRainQueue.isNotEmpty() ||
            weatherWindQueue.isNotEmpty() ||
            weatherQueue.isNotEmpty()
    }

    private fun pickWeatherClip(state: WeatherState, nowMs: Long): TClip? {
        if (!isDaylightWeatherAllowed(state, nowMs)) return null
        val q = when (state) {
            WeatherState.SUN -> weatherSunQueue
            WeatherState.CLOUD -> weatherCloudQueue
            WeatherState.FOG -> weatherFogQueue
            WeatherState.RAIN, WeatherState.STORM -> weatherRainQueue
            WeatherState.WIND -> weatherWindQueue
        }
        return when {
            q.isNotEmpty() -> q.next(engineMode)
            weatherQueue.isNotEmpty() -> weatherQueue.next(engineMode)
            else -> null
        }
    }

    private fun isNewsEligible(nowMs: Long): Boolean {
        if (!newsReportsEnabled || stationFlags.identsInsteadOfAds || isNoCommercialStation) return false
        if (newsQueue.isEmpty()) return false
        return lastNewsPlayedAtMs == 0L || (nowMs - lastNewsPlayedAtMs) >= NEWS_WEATHER_COOLDOWN_MS
    }

    private fun isWeatherEligible(nowMs: Long): Boolean {
        if (!weatherChatterEnabled || stationFlags.identsInsteadOfAds || isNoCommercialStation) return false
        if (!hasAnyWeather(nowMs)) return false
        if (lastWeatherPlayedAtMs != 0L && (nowMs - lastWeatherPlayedAtMs) < NEWS_WEATHER_COOLDOWN_MS) return false
        val targetWeather = BroadcastAtmosphereClock.getWeather(context, SeriesEra.GEN3_RPF3, nowMs, log = false)
        return isDaylightWeatherAllowed(targetWeather, nowMs)
    }

    private fun isAdvertEligible(): Boolean {
        return adsEnabled && !stationFlags.identsInsteadOfAds && !isNoCommercialStation && advertQueue.isNotEmpty()
    }

    fun canRunBreak(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (isNoCommercialStation || isContinuousMix || stationFlags.identsInsteadOfAds) return false
        return isAdvertEligible() || isNewsEligible(nowMs) || isWeatherEligible(nowMs)
    }

    private fun appendCommercialBreakAds(standalone: MutableList<StandaloneBreakClip<TClip>>) {
        if (!isAdvertEligible()) return
        standalone.add(StandaloneBreakClip(advertQueue.next(engineMode), RadioSegmentType.Commercial, "AD_1"))
        val canSecondAd = stationFlags.allowBackToBackAds &&
            maxAdsPerBreak >= 2 &&
            advertQueue.size() >= 2 &&
            rng.nextInt(100) < BACK_TO_BACK_AD_PERCENT
        if (canSecondAd) {
            standalone.add(StandaloneBreakClip(advertQueue.next(engineMode), RadioSegmentType.Commercial, "AD_2"))
        }
    }

    private fun planBreakBlock(nowMs: Long): Gen3BroadcastEvent.BreakBlockEvent<TClip> {
        val standalone = ArrayList<StandaloneBreakClip<TClip>>()
        val canAd = isAdvertEligible()
        val canNews = isNewsEligible(nowMs)
        val canWeather = isWeatherEligible(nowMs)

        var outroLeadIn: TClip? = null
        var outroLeadInRole: String? = null
        var plannedWeather: WeatherState? = null

        val weatherRoll = if (canWeather) rng.nextInt(100) else 100
        if (canWeather && weatherRoll < 25) {
            if (hasOriginClip(toWeatherQueue) && rng.nextInt(100) < 65) {
                outroLeadIn = drawOriginClip(toWeatherQueue)
                if (outroLeadIn != null) outroLeadInRole = "TO_WEATHER"
            }
            val targetWeather = BroadcastAtmosphereClock.getWeather(context, SeriesEra.GEN3_RPF3, nowMs, log = false)
            val wClip = pickWeatherClip(targetWeather, nowMs)
            if (wClip != null) {
                lastWeatherPlayedAtMs = nowMs
                plannedWeather = targetWeather
                standalone.add(StandaloneBreakClip(wClip, RadioSegmentType.WeatherReport, "WEATHER_$targetWeather"))
            }
            if (canAd && maxAdsPerBreak >= 1) {
                appendCommercialBreakAds(standalone)
            }
        } else if (canNews && (!canAd || rng.nextInt(100) < 35)) {
            if (hasOriginClip(toNewsQueue) && rng.nextInt(100) < 65) {
                outroLeadIn = drawOriginClip(toNewsQueue)
                if (outroLeadIn != null) outroLeadInRole = "TO_NEWS"
            }
            if (newsQueue.isNotEmpty()) {
                lastNewsPlayedAtMs = nowMs
                standalone.add(StandaloneBreakClip(newsQueue.next(engineMode), RadioSegmentType.NewsReport, "NEWS_1"))
            }
            if (canAd && maxAdsPerBreak >= 1 && rng.nextInt(100) < 35) {
                appendCommercialBreakAds(standalone)
            }
        } else if (canAd) {
            if (hasOriginClip(toAdQueue) && rng.nextInt(100) < 65) {
                outroLeadIn = drawOriginClip(toAdQueue)
                if (outroLeadIn != null) outroLeadInRole = "TO_AD"
            }
            appendCommercialBreakAds(standalone)
        }

        // Authentic post-break return imaging: 100% IDENT after NEWS/WEATHER/AD (origin-isolated)
        if (standalone.isNotEmpty()) {
            drawOriginClip(idQueue)?.let { returnId ->
                standalone.add(StandaloneBreakClip(returnId, RadioSegmentType.Announcer, "RETURN_ID"))
            }
        }

        return Gen3BroadcastEvent.BreakBlockEvent(
            outroDryLeadIn = outroLeadIn,
            outroLeadInRole = outroLeadInRole,
            standaloneClips = standalone,
            plannedWeatherState = plannedWeather
        )
    }

    @Synchronized
    fun pickNextEvent(pickIntro: (TSong) -> TClip? = { null }): Gen3BroadcastEvent<TSong, TClip> {
        val nowMs = System.currentTimeMillis()
        rebuildTimeOfDayQueueIfNeeded(nowMs)

        if (songsRemainingInSweep <= 0 && !breakScheduled) {
            if (isTalkRadio) {
                if (lastSegmentType == RadioSegmentType.Song) {
                    if (canRunBreak(nowMs) && rng.nextInt(100) < 55) {
                        val breakBlock = planBreakBlock(nowMs)
                        if (breakBlock.standaloneClips.isNotEmpty()) {
                            breakScheduled = true
                            currentPhase = Gen3DirectorPhase.BREAK_BLOCK
                            nextPlannedAction = "TALK_BREAK_BLOCK (${breakBlock.standaloneClips.size})"
                            logSnapshot()
                            return breakBlock
                        }
                    }
                    drawOriginClip(idQueue)?.let { talkId ->
                        val idInterlude = Gen3BroadcastEvent.InterludeEvent(
                            clip = talkId,
                            segmentType = RadioSegmentType.Announcer,
                            role = "TALK_STATION_ID",
                            isDryOverlayEligible = false
                        )
                        currentPhase = Gen3DirectorPhase.INTERLUDE
                        lastSegmentType = RadioSegmentType.Announcer
                        consecutiveSongs = 0
                        nextPlannedAction = "TALK_STATION_ID"
                        logSnapshot()
                        return idInterlude
                    }
                }
                startNewSweep()
            } else {
                if (canRunBreak(nowMs)) {
                    val breakBlock = planBreakBlock(nowMs)
                    if (breakBlock.standaloneClips.isNotEmpty()) {
                        breakScheduled = true
                        currentPhase = Gen3DirectorPhase.BREAK_BLOCK
                        nextPlannedAction = "PLAY_BREAK_BLOCK (${breakBlock.standaloneClips.size} standalone clips)"
                        logSnapshot()
                        return breakBlock
                    }
                } else if (stationFlags.identsInsteadOfAds && lastSegmentType == RadioSegmentType.Song) {
                    drawOriginClip(idQueue)?.let { noAdId ->
                        val idInterlude = Gen3BroadcastEvent.InterludeEvent(
                            clip = noAdId,
                            segmentType = RadioSegmentType.Announcer,
                            role = "NO_AD_IDENT",
                            isDryOverlayEligible = false
                        )
                        currentPhase = Gen3DirectorPhase.INTERLUDE
                        lastSegmentType = RadioSegmentType.Announcer
                        consecutiveSongs = 0
                        nextPlannedAction = "NO_AD_IDENT"
                        logSnapshot()
                        return idInterlude
                    }
                }
                startNewSweep()
            }
        }

        if (breakScheduled || songsRemainingInSweep <= 0) {
            startNewSweep()
        }

        // Between-song state machine: 2-song cap, or mandatory non-music transition for noBackToBackMusic stations.
        if (!isTalkRadio && !isContinuousMix && currentPhase == Gen3DirectorPhase.MUSIC_SWEEP && lastSegmentType == RadioSegmentType.Song && consecutiveSongs >= 1) {
            val forceExitMusic = stationFlags.noBackToBackMusic || consecutiveSongs >= MAX_CONSECUTIVE_SONGS
            val nextSong = songQueue.peek()
            val nextSongHasIntro = nextSong != null && pickIntro(nextSong) != null
            val interludeChance = when {
                forceExitMusic -> 100
                !nextSongHasIntro -> 42
                else -> 25
            }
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
            throw IllegalStateException("Rpf3RadioDirector[$stationName]: songQueue is empty")
        }
        val song = songQueue.next(engineMode, isSequential = isContinuousMix && stationFlags.isSequentialMix)
        if (strictOriginIsolation) {
            originOfSong?.invoke(song)?.let { activeOrigin = it }
        }
        if (songsSinceLastTod < Int.MAX_VALUE) {
            songsSinceLastTod++
        }
        val rawIntro = if (!isTalkRadio && !isContinuousMix && rng.nextInt(100) < INTRO_DRY_OVERLAY_PERCENT) {
            pickIntro(song)
        } else null
        val (intro, isFallbackIntro) = if (rawIntro != null) {
            rawIntro to false
        } else if (!isTalkRadio && !isContinuousMix && !stationFlags.identsInsteadOfAds && rng.nextInt(100) < 35) {
            drawDryDjChatter(nowMs = nowMs) to true
        } else {
            null to false
        }
        songsRemainingInSweep = (songsRemainingInSweep - 1).coerceAtLeast(0)
        consecutiveSongs++
        lastSegmentType = RadioSegmentType.Song
        nextPlannedAction = "PLAY_SONG (remainingInSweep=$songsRemainingInSweep, consec=$consecutiveSongs)"
        logSnapshot()
        return Gen3BroadcastEvent.SongEvent(song, intro, isFallbackIntroOverlay = isFallbackIntro)
    }

    private fun pickMidSweepInterlude(nowMs: Long): Gen3BroadcastEvent.InterludeEvent<TClip>? {
        val currentBucket = activeTodBucket ?: resolveTimeOfDayBucket(nowMs)
        val hasDj = hasOriginTodClip(currentBucket) || hasOriginClip(generalDjQueue)
        val hasId = hasOriginClip(idQueue)
        val hasSolo = hasOriginClip(soloQueue)
        if (!hasDj && !hasId && !hasSolo) return null

        val roll = rng.nextInt(100)
        return when {
            hasDj && roll < 45 -> {
                val clip = drawDryDjChatter(nowMs = nowMs)
                when {
                    clip != null -> Gen3BroadcastEvent.InterludeEvent(clip, RadioSegmentType.DJChatter, "INTERLUDE_CHATTER", isDryOverlayEligible = true)
                    hasId -> drawOriginClip(idQueue)?.let { Gen3BroadcastEvent.InterludeEvent(it, RadioSegmentType.Announcer, "INTERLUDE_ID", isDryOverlayEligible = false) }
                    hasSolo -> drawOriginClip(soloQueue)?.let { Gen3BroadcastEvent.InterludeEvent(it, RadioSegmentType.DJChatter, "INTERLUDE_SOLO", isDryOverlayEligible = false) }
                    else -> null
                }
            }
            hasId && roll < 75 -> {
                drawOriginClip(idQueue)?.let { Gen3BroadcastEvent.InterludeEvent(it, RadioSegmentType.Announcer, "INTERLUDE_ID", isDryOverlayEligible = false) }
            }
            hasSolo -> {
                drawOriginClip(soloQueue)?.let { Gen3BroadcastEvent.InterludeEvent(it, RadioSegmentType.DJChatter, "INTERLUDE_SOLO", isDryOverlayEligible = false) }
            }
            hasId -> {
                drawOriginClip(idQueue)?.let { Gen3BroadcastEvent.InterludeEvent(it, RadioSegmentType.Announcer, "INTERLUDE_ID", isDryOverlayEligible = false) }
            }
            hasDj -> {
                val clip = drawDryDjChatter(nowMs = nowMs)
                clip?.let { Gen3BroadcastEvent.InterludeEvent(it, RadioSegmentType.DJChatter, "INTERLUDE_CHATTER", isDryOverlayEligible = true) }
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
            "Rpf3[$stationName/$engineMode]: phase=$currentPhase, sweepRemaining=$songsRemainingInSweep/$currentSweepLength, action=$nextPlannedAction"
        }
    }

    companion object {
        private const val SONG_HISTORY_CAPACITY = 10
        private const val SPEECH_HISTORY_CAPACITY = 5
        private const val MAX_CONSECUTIVE_SONGS = 2
        private const val NEWS_WEATHER_COOLDOWN_MS = 300_000L
        private const val HYBRID_TOD_COOLDOWN_MS = 12 * 60_000L
        private const val AUTHENTIC_TOD_COOLDOWN_MS = 30 * 60_000L
        private const val INTRO_DRY_OVERLAY_PERCENT = 95
        private const val OUTRO_DRY_OVERLAY_PERCENT = 85
        private const val BACK_TO_BACK_AD_PERCENT = 25
    }
}
