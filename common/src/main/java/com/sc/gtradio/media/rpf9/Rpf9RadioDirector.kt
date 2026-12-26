package com.sc.gtradio.media.rpf9

import android.content.Context
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.BroadcastAtmosphereClock
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.TimeOfDayBucket
import com.sc.gtradio.media.WeatherState
import com.sc.gtradio.media.core.RadioSegmentType
import java.util.Random

/**
 * Anti-repeat ring-buffer history picker matching RAGE radio rotation semantics.
 * Clamps effective exclusion window so small pools never deadlock.
 */
class Rpf9HistoryPicker<T>(
    private val maxHistory: Int = 10,
    private val rng: Random = Random()
) {
    private var pool: List<T> = emptyList()
    private val history = ArrayDeque<T>()
    private var lastPlayed: T? = null

    @Synchronized
    fun reset(items: Collection<T>) {
        pool = items.toList()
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
    fun next(): T {
        if (pool.isEmpty()) throw NoSuchElementException("Rpf9HistoryPicker pool is empty")
        val chosen = if (pool.size == 1) {
            pool[0]
        } else {
            val effectiveWindow = minOf(maxHistory.coerceAtLeast(0), maxOf(0, pool.size - 2))
            val blocked = HashSet<T>(effectiveWindow + 1)
            if (effectiveWindow > 0 && history.isNotEmpty()) {
                blocked.addAll(history.takeLast(effectiveWindow))
            }
            lastPlayed?.let { blocked.add(it) }
            val candidates = pool.filter { it !in blocked }.ifEmpty {
                lastPlayed?.let { lp -> pool.filter { it != lp } }.orEmpty().ifEmpty { pool }
            }
            candidates[rng.nextInt(candidates.size)]
        }
        lastPlayed = chosen
        if (maxHistory > 0) {
            while (history.size >= maxHistory) history.removeFirst()
            history.addLast(chosen)
        }
        return chosen
    }
}

/**
 * Next scheduled radio broadcast event returned by [Rpf9RadioDirector].
 * Carries either a streamed `0x48` [clip] or a resident `0x76` [standaloneSpeechWave], plus
 * optional `0xBD`-synchronized intro/outro DJ overlays (streamed or `0x76` bank waves).
 */
data class Rpf9BroadcastStep(
    val clip: Rpf9ClipEntry? = null,
    val segmentType: RadioSegmentType,
    val startOffsetMs: Long = 0L,
    val introOverlayClip: Rpf9ClipEntry? = null,
    val outroOverlayClip: Rpf9ClipEntry? = null,
    val standaloneSpeechWave: Rpf9SpeechWaveEntry? = null,
    val introSpeechWave: Rpf9SpeechWaveEntry? = null,
    val outroSpeechWave: Rpf9SpeechWaveEntry? = null,
    val cueLabel: String = ""
)

/**
 * Category-driven live broadcast director for gen4-rpf9 stations (Radio Mode ONLY):
 * - Standard music stations: rotates `music` (+ `music_night` during night hours via
 *   [BroadcastAtmosphereClock]) -> `0x76` resident DJ speech (track-specific intros/outros,
 *   generic banter, Time-of-Day, Good/Bad Weather, `dj_to_news`, `dj_to_ads`) + `ident` ->
 *   `advert` / `news` breaks.
 * - Talk stations: rotates ordered multi-part native talk episodes separated from short bumpers.
 * - Continuous mix stations: tunes directly to deterministic live wall-clock position.
 */
class Rpf9RadioDirector(
    private val context: Context,
    private val station: Rpf9StationEntry,
    sharedAdverts: List<Rpf9ClipEntry>,
    sharedNews: List<Rpf9ClipEntry>,
    private val rng: Random = Random()
) {
    @Volatile var adsEnabled: Boolean = true
    @Volatile var newsReportsEnabled: Boolean = true
    @Volatile var weatherChatterEnabled: Boolean = false

    private val dayMusicPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)
    private val nightMusicPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)
    private val djBanterPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)
    private val identPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)
    private val talkEpisodePicker = Rpf9HistoryPicker<Rpf9TalkEpisodeEntry>(8, rng)
    private val talkBumperPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(12, rng)
    private val talkPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(12, rng)
    private val advertPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(14, rng)
    private val newsPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)

    // Resident 0x76 DJ speech wave pickers (Radio Mode only)
    private val trackIntroPickers = HashMap<Int, Rpf9HistoryPicker<Rpf9SpeechWaveEntry>>()
    private val trackOutroPickers = HashMap<Int, Rpf9HistoryPicker<Rpf9SpeechWaveEntry>>()
    private val genericIntroSpeechPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(10, rng)
    private val genericOutroSpeechPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(10, rng)
    private val todMorningPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(6, rng)
    private val todAfternoonPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(6, rng)
    private val todEveningPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(6, rng)
    private val toNightPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(6, rng)
    private val toDayPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(6, rng)
    private val weatherGoodPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(8, rng)
    private val weatherBadPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(8, rng)
    private val toNewsPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(6, rng)
    private val toAdsPicker = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(6, rng)

    private val continuousMixClip: Rpf9ClipEntry?
    private val allowsCommercials: Boolean

    private val pendingBreakSteps = ArrayDeque<Rpf9BroadcastStep>()
    private var songsRemainingInSweep: Int = pickSweepLength()
    private var lastWasBreak: Boolean = false
    private var songsSinceAtmosphereSpeech: Int = 2
    private var activeTalkEpisode: Rpf9TalkEpisodeEntry? = null
    private var activeTalkPartIndex: Int = 0

    init {
        val sharedAdvertKeys = HashSet<Rpf9FileOffsetKey>(sharedAdverts.size * 2)
        for (a in sharedAdverts) sharedAdvertKeys.add(a.locationKey)
        val sharedNewsKeys = HashSet<Rpf9FileOffsetKey>(sharedNews.size * 2)
        for (n in sharedNews) sharedNewsKeys.add(n.locationKey)

        val orderedTalkEpisodes = if (station.isTalkStation) {
            station.talkShows.flatMap { it.episodes }.filter { it.parts.isNotEmpty() }
        } else {
            emptyList()
        }
        val talkEpisodePartKeys = HashSet<Rpf9FileOffsetKey>(orderedTalkEpisodes.sumOf { it.parts.size } * 2)
        for (ep in orderedTalkEpisodes) {
            for (part in ep.parts) {
                talkEpisodePartKeys.add(part.locationKey)
            }
        }

        val dayMusic = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
        val nightMusic = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
        val djBanter = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
        val idents = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
        val talkBumpers = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
        val talkNative = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
        val localAdverts = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
        var hasExplicitAdvertTrackList = false

        for (tl in station.trackLists) {
            when (tl.category) {
                Rpf9RelParser.TrackCategory.MUSIC -> {
                    for (c in tl.clips) dayMusic.putIfAbsent(c.locationKey, c)
                }
                Rpf9RelParser.TrackCategory.MUSIC_NIGHT -> {
                    for (c in tl.clips) nightMusic.putIfAbsent(c.locationKey, c)
                }
                Rpf9RelParser.TrackCategory.DJ_BANTER -> {
                    for (c in tl.clips) djBanter.putIfAbsent(c.locationKey, c)
                }
                Rpf9RelParser.TrackCategory.IDENT -> {
                    for (c in tl.clips) idents.putIfAbsent(c.locationKey, c)
                }
                Rpf9RelParser.TrackCategory.ADVERT -> {
                    hasExplicitAdvertTrackList = true
                    for (c in tl.clips) localAdverts.putIfAbsent(c.locationKey, c)
                }
                Rpf9RelParser.TrackCategory.TALK -> {
                    for (c in tl.clips) {
                        if (station.isTalkStation && orderedTalkEpisodes.isNotEmpty()) {
                            if (c.locationKey !in talkEpisodePartKeys &&
                                c.locationKey !in sharedAdvertKeys &&
                                c.locationKey !in sharedNewsKeys &&
                                c.durationMs < Rpf9ArchiveScanner.MIN_TALK_EPISODE_PART_MS &&
                                c.primaryTrackId <= 1
                            ) {
                                talkBumpers.putIfAbsent(c.locationKey, c)
                            }
                        } else {
                            talkNative.putIfAbsent(c.locationKey, c)
                        }
                    }
                }
                else -> {
                    for (c in tl.clips) {
                        if (c.locationKey in sharedAdvertKeys) {
                            hasExplicitAdvertTrackList = true
                            localAdverts.putIfAbsent(c.locationKey, c)
                        } else if (c.locationKey in sharedNewsKeys) {
                            // Handled by sharedNews picker
                        } else if (station.isTalkStation) {
                            if (orderedTalkEpisodes.isNotEmpty()) {
                                if (c.locationKey !in talkEpisodePartKeys &&
                                    c.durationMs < Rpf9ArchiveScanner.MIN_TALK_EPISODE_PART_MS &&
                                    c.primaryTrackId <= 1
                                ) {
                                    talkBumpers.putIfAbsent(c.locationKey, c)
                                }
                            } else {
                                talkNative.putIfAbsent(c.locationKey, c)
                            }
                        } else if (c.channels == 1 && c.durationMs in 2_000L..45_000L) {
                            djBanter.putIfAbsent(c.locationKey, c)
                        } else if (c.primaryTrackId > 1 && c.durationMs >= 45_000L) {
                            dayMusic.putIfAbsent(c.locationKey, c)
                        } else {
                            talkNative.putIfAbsent(c.locationKey, c)
                        }
                    }
                }
            }
        }

        // Organize resident 0x76 speech waves into per-category and per-track pickers
        val trackIntros = HashMap<Int, ArrayList<Rpf9SpeechWaveEntry>>()
        val trackOutros = HashMap<Int, ArrayList<Rpf9SpeechWaveEntry>>()
        val genericIntros = ArrayList<Rpf9SpeechWaveEntry>()
        val genericOutros = ArrayList<Rpf9SpeechWaveEntry>()
        val todMorning = ArrayList<Rpf9SpeechWaveEntry>()
        val todAfternoon = ArrayList<Rpf9SpeechWaveEntry>()
        val todEvening = ArrayList<Rpf9SpeechWaveEntry>()
        val toNight = ArrayList<Rpf9SpeechWaveEntry>()
        val toDay = ArrayList<Rpf9SpeechWaveEntry>()
        val wxGood = ArrayList<Rpf9SpeechWaveEntry>()
        val wxBad = ArrayList<Rpf9SpeechWaveEntry>()
        val toNews = ArrayList<Rpf9SpeechWaveEntry>()
        val toAds = ArrayList<Rpf9SpeechWaveEntry>()

        for (w in station.speechWaves) {
            when (w.category) {
                Rpf9SpeechCategory.TRACK_INTRO -> {
                    if (w.targetTrackKey != 0) {
                        trackIntros.getOrPut(w.targetTrackKey) { ArrayList(2) }.add(w)
                    }
                }
                Rpf9SpeechCategory.TRACK_OUTRO -> {
                    if (w.targetTrackKey != 0) {
                        trackOutros.getOrPut(w.targetTrackKey) { ArrayList(2) }.add(w)
                    }
                }
                Rpf9SpeechCategory.GENERIC_INTRO -> genericIntros.add(w)
                Rpf9SpeechCategory.GENERIC_OUTRO -> genericOutros.add(w)
                Rpf9SpeechCategory.TOD_MORNING -> todMorning.add(w)
                Rpf9SpeechCategory.TOD_AFTERNOON -> todAfternoon.add(w)
                Rpf9SpeechCategory.TOD_EVENING -> todEvening.add(w)
                Rpf9SpeechCategory.TO_NIGHT -> toNight.add(w)
                Rpf9SpeechCategory.TO_DAY -> toDay.add(w)
                Rpf9SpeechCategory.WEATHER_GOOD -> wxGood.add(w)
                Rpf9SpeechCategory.WEATHER_BAD -> wxBad.add(w)
                Rpf9SpeechCategory.TO_NEWS -> toNews.add(w)
                Rpf9SpeechCategory.TO_ADS -> toAds.add(w)
                Rpf9SpeechCategory.OTHER -> Unit
            }
        }
        for ((k, list) in trackIntros) {
            trackIntroPickers[k] = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(4, rng).apply { reset(list) }
        }
        for ((k, list) in trackOutros) {
            trackOutroPickers[k] = Rpf9HistoryPicker<Rpf9SpeechWaveEntry>(4, rng).apply { reset(list) }
        }
        genericIntroSpeechPicker.reset(genericIntros)
        genericOutroSpeechPicker.reset(genericOutros)
        todMorningPicker.reset(todMorning)
        todAfternoonPicker.reset(todAfternoon)
        todEveningPicker.reset(todEvening)
        toNightPicker.reset(toNight)
        toDayPicker.reset(toDay)
        weatherGoodPicker.reset(wxGood)
        weatherBadPicker.reset(wxBad)
        toNewsPicker.reset(toNews)
        toAdsPicker.reset(toAds)

        dayMusicPicker.reset(dayMusic.values)
        nightMusicPicker.reset(nightMusic.values)
        djBanterPicker.reset(djBanter.values)
        identPicker.reset(idents.values)
        talkEpisodePicker.reset(orderedTalkEpisodes)
        talkBumperPicker.reset(if (talkBumpers.isNotEmpty()) talkBumpers.values else idents.values)
        talkPicker.reset(talkNative.values)

        allowsCommercials = !station.isContinuousMix &&
            (hasExplicitAdvertTrackList || station.isTalkStation || idents.isNotEmpty() ||
                djBanter.isNotEmpty() || station.speechWaves.isNotEmpty())

        val combinedAdverts = if (localAdverts.isNotEmpty()) localAdverts.values else sharedAdverts
        advertPicker.reset(combinedAdverts)
        newsPicker.reset(sharedNews)

        continuousMixClip = if (station.isContinuousMix) {
            dayMusic.values.maxByOrNull { it.durationMs }
                ?: station.trackLists.flatMap { it.clips }.maxByOrNull { it.durationMs }
        } else {
            null
        }
    }

    private fun pickSweepLength(): Int {
        if (station.isContinuousMix) return 1
        if (station.isTalkStation) return 2 + rng.nextInt(2)
        val roll = rng.nextInt(100)
        return when {
            roll < 45 -> 2
            roll < 85 -> 3
            else -> 4
        }
    }

    /**
     * Picks the initial or next step when broadcasting live (wall-clock position for continuous mixes,
     * ordered talk episodes, or music sweeps with resident `0x76` DJ speech, ToD/weather, and breaks).
     */
    @Synchronized
    fun nextStep(isInitialTuneIn: Boolean = false, nowMs: Long = System.currentTimeMillis()): Rpf9BroadcastStep? {
        // 1. Continuous Mix station: deterministic live wall-clock tune-in
        val mix = continuousMixClip
        if (mix != null) {
            val offsetMs = if (mix.durationMs > 5_000L) {
                Math.floorMod(nowMs, mix.durationMs)
            } else {
                0L
            }
            return Rpf9BroadcastStep(
                clip = mix,
                segmentType = RadioSegmentType.Song,
                startOffsetMs = offsetMs,
                cueLabel = "CONTINUOUS_MIX"
            )
        }

        // 2. Drain any queued commercial/news/ident/DJ-lead-in break steps first
        if (pendingBreakSteps.isNotEmpty()) {
            return pendingBreakSteps.removeFirst().also { logScheduledSpeech(it) }
        }

        // 3. Talk Radio stations: play ordered multi-part episode TrackLists separated from short bumpers
        if (station.isTalkStation) {
            if (talkEpisodePicker.isNotEmpty()) {
                return nextOrderedTalkStep(isInitialTuneIn)
            }
            if (!isInitialTuneIn && songsRemainingInSweep <= 0) {
                songsRemainingInSweep = pickSweepLength()
                queueBreakBlock(isTalk = true, nowMs = nowMs)
                if (pendingBreakSteps.isNotEmpty()) {
                    lastWasBreak = true
                    return pendingBreakSteps.removeFirst()
                }
            }
            if (talkPicker.isNotEmpty()) {
                songsRemainingInSweep--
                lastWasBreak = false
                val clip = talkPicker.next()
                val startOffset = if (isInitialTuneIn && clip.durationMs > 30_000L) {
                    (rng.nextInt(50) * clip.durationMs) / 100L
                } else {
                    0L
                }
                return Rpf9BroadcastStep(
                    clip = clip,
                    segmentType = RadioSegmentType.Song,
                    startOffsetMs = startOffset,
                    cueLabel = "TALK_SEGMENT"
                )
            }
            return null
        }

        // 4. Standard Music stations
        if (!isInitialTuneIn && songsRemainingInSweep <= 0) {
            songsRemainingInSweep = pickSweepLength()
            queueBreakBlock(isTalk = false, nowMs = nowMs)
            if (pendingBreakSteps.isNotEmpty()) {
                lastWasBreak = true
                return pendingBreakSteps.removeFirst().also { logScheduledSpeech(it) }
            }
        }

        // Between songs in a sweep: Time-of-Day / Weather DJ speech or Ident / Banter interstitial
        if (!isInitialTuneIn && !lastWasBreak) {
            val atmosStep = maybeDrawAtmosphereSpeechStep(nowMs)
            if (atmosStep != null) {
                lastWasBreak = true
                songsSinceAtmosphereSpeech = 0
                return atmosStep.also { logScheduledSpeech(it) }
            }
            if (rng.nextInt(100) < 30) {
                val interstitial = drawInterstitialClip()
                if (interstitial != null) {
                    lastWasBreak = true
                    return interstitial.also { logScheduledSpeech(it) }
                }
            }
        }

        val song = drawNextMusicClip(nowMs) ?: return drawInterstitialClip()
        songsRemainingInSweep--
        songsSinceAtmosphereSpeech++
        val comingFromBreak = lastWasBreak
        lastWasBreak = false

        val startOffset = if (isInitialTuneIn && song.durationMs > 60_000L) {
            (rng.nextInt(35) * song.durationMs) / 100L
        } else {
            0L
        }

        // Plan DJ intro/outro overlays over ADAT 0xBD DJ windows:
        // Prefer resident 0x76 track-specific (0.70) -> generic 0x76 (0.85) -> streamed DJ banter.
        val trackKey = Rpf9SpeechParser.speechTrackKey(song)
        var introSpeech: Rpf9SpeechWaveEntry? = null
        var introClip: Rpf9ClipEntry? = null
        if (startOffset == 0L && song.djWindow.hasIntroWindow) {
            val specificIntro = trackIntroPickers[trackKey]
            if (specificIntro != null && specificIntro.isNotEmpty() && rng.nextInt(100) < PROB_TRACK_SPECIFIC) {
                introSpeech = specificIntro.next()
            } else if (genericIntroSpeechPicker.isNotEmpty() &&
                (comingFromBreak || rng.nextInt(100) < PROB_GENERIC_SPEECH)
            ) {
                introSpeech = pickSpeechWaveFittingWindow(genericIntroSpeechPicker, song.djWindow.introDurationMs)
            } else if (djBanterPicker.isNotEmpty() && (comingFromBreak || rng.nextInt(100) < 55)) {
                introClip = pickDjOverlayFittingWindow(song.djWindow.introDurationMs)
            }
        }

        var outroSpeech: Rpf9SpeechWaveEntry? = null
        var outroClip: Rpf9ClipEntry? = null
        if (song.djWindow.hasOutroWindow) {
            val specificOutro = trackOutroPickers[trackKey]
            if (specificOutro != null && specificOutro.isNotEmpty() && rng.nextInt(100) < PROB_TRACK_SPECIFIC) {
                outroSpeech = specificOutro.next()
            } else if (songsRemainingInSweep <= 0 && genericOutroSpeechPicker.isNotEmpty() &&
                rng.nextInt(100) < PROB_GENERIC_SPEECH
            ) {
                outroSpeech = genericOutroSpeechPicker.next()
            } else if (djBanterPicker.isNotEmpty() && songsRemainingInSweep <= 0 && rng.nextInt(100) < 45) {
                outroClip = djBanterPicker.next()
            }
        }

        return Rpf9BroadcastStep(
            clip = song,
            segmentType = RadioSegmentType.Song,
            startOffsetMs = startOffset,
            introOverlayClip = introClip,
            outroOverlayClip = outroClip,
            introSpeechWave = introSpeech,
            outroSpeechWave = outroSpeech,
            cueLabel = if (isNightWindow(nowMs) && nightMusicPicker.isNotEmpty()) "MUSIC_NIGHT" else "MUSIC"
        ).also { logScheduledSpeech(it) }
    }

    private fun logScheduledSpeech(step: Rpf9BroadcastStep) {
        fun logWave(role: String, w: Rpf9SpeechWaveEntry) {
            val chLabel = if (w.channels == 2) "stereo" else "mono"
            GTRadioLogger.d(
                "[RPF9-SPEECH] Scheduled $role on '${station.displayName}': " +
                    "cat=${w.category}, dur=${w.durationMs}ms, $chLabel (${w.channels}ch), " +
                    "waveIdx=${w.waveIndex}, cue=${step.cueLabel}"
            )
        }
        step.standaloneSpeechWave?.let { logWave("STANDALONE", it) }
        step.introSpeechWave?.let { logWave("INTRO_OVERLAY", it) }
        step.outroSpeechWave?.let { logWave("OUTRO_OVERLAY", it) }
    }

    private fun isNightWindow(nowMs: Long): Boolean {
        return BroadcastAtmosphereClock.getTimeOfDay(context, SeriesEra.GEN4_RPF9, nowMs, log = false) ==
            TimeOfDayBucket.NIGHT
    }

    /**
     * Selects a Time-of-Day (`Morning` 05–09, `Afternoon` 12–14, `Evening` 19–21, `dj_to_night`
     * 21–03, `dj_to_day` 04–07; `0.80`) or Good/Bad Weather (`0.80`, gated by [weatherChatterEnabled])
     * resident `0x76` speech wave synced to [BroadcastAtmosphereClock].
     */
    private fun maybeDrawAtmosphereSpeechStep(nowMs: Long): Rpf9BroadcastStep? {
        if (songsSinceAtmosphereSpeech < 2) return null

        val todCandidate = drawTimeOfDayWave(nowMs)
        val weatherCandidate = if (weatherChatterEnabled) drawWeatherWave(nowMs) else null
        if (todCandidate == null && weatherCandidate == null) return null

        // If both are available, alternate naturally; otherwise apply audioconfig 0.80 probability
        val pickWeather = weatherCandidate != null && (todCandidate == null || rng.nextInt(100) < 45)
        if (pickWeather && weatherCandidate != null) {
            if (rng.nextInt(100) < PROB_WEATHER_SPEECH) {
                val (wave, label) = weatherCandidate
                return Rpf9BroadcastStep(
                    segmentType = RadioSegmentType.WeatherReport,
                    standaloneSpeechWave = wave,
                    cueLabel = label
                )
            }
        } else if (todCandidate != null) {
            if (rng.nextInt(100) < PROB_TOD_SPEECH) {
                val (wave, label) = todCandidate
                return Rpf9BroadcastStep(
                    segmentType = RadioSegmentType.DJChatter,
                    standaloneSpeechWave = wave,
                    cueLabel = label
                )
            }
        }
        return null
    }

    private fun drawTimeOfDayWave(nowMs: Long): Pair<Rpf9SpeechWaveEntry, String>? {
        val snap = BroadcastAtmosphereClock.getClockSnapshot(context, SeriesEra.GEN4_RPF9, nowMs)
        val hour = snap.hour
        return when {
            hour in 5..9 && todMorningPicker.isNotEmpty() ->
                todMorningPicker.next() to "DJ_TOD_MORNING"
            hour in 4..7 && toDayPicker.isNotEmpty() ->
                toDayPicker.next() to "DJ_TO_DAY"
            hour in 12..14 && todAfternoonPicker.isNotEmpty() ->
                todAfternoonPicker.next() to "DJ_TOD_AFTERNOON"
            hour in 19..21 && todEveningPicker.isNotEmpty() ->
                todEveningPicker.next() to "DJ_TOD_EVENING"
            (hour >= 21 || hour <= 3) && toNightPicker.isNotEmpty() ->
                toNightPicker.next() to "DJ_TO_NIGHT"
            else -> null
        }
    }

    private fun drawWeatherWave(nowMs: Long): Pair<Rpf9SpeechWaveEntry, String>? {
        val weather = BroadcastAtmosphereClock.getWeather(context, SeriesEra.GEN4_RPF9, nowMs, log = false)
        return when (weather) {
            WeatherState.SUN, WeatherState.CLOUD ->
                if (weatherGoodPicker.isNotEmpty()) weatherGoodPicker.next() to "DJ_WEATHER_GOOD" else null
            WeatherState.RAIN, WeatherState.STORM, WeatherState.FOG, WeatherState.WIND ->
                if (weatherBadPicker.isNotEmpty()) weatherBadPicker.next() to "DJ_WEATHER_BAD" else null
        }
    }

    private fun drawNextMusicClip(nowMs: Long): Rpf9ClipEntry? {
        val isNight = isNightWindow(nowMs)
        if (isNight && nightMusicPicker.isNotEmpty()) {
            if (dayMusicPicker.isEmpty() || rng.nextInt(100) < 70) {
                return nightMusicPicker.next()
            }
        }
        return when {
            dayMusicPicker.isNotEmpty() -> dayMusicPicker.next()
            nightMusicPicker.isNotEmpty() -> nightMusicPicker.next()
            talkPicker.isNotEmpty() -> talkPicker.next()
            else -> null
        }
    }

    private fun drawInterstitialClip(): Rpf9BroadcastStep? {
        val hasId = identPicker.isNotEmpty()
        val hasDj = djBanterPicker.isNotEmpty()
        val hasSpeechGeneric = genericIntroSpeechPicker.isNotEmpty() || genericOutroSpeechPicker.isNotEmpty()
        if (!hasId && !hasDj && !hasSpeechGeneric) return null
        if (hasId && ((!hasDj && !hasSpeechGeneric) || rng.nextInt(100) < 55)) {
            return Rpf9BroadcastStep(clip = identPicker.next(), segmentType = RadioSegmentType.Announcer, cueLabel = "IDENT")
        }
        if (hasSpeechGeneric && (!hasDj || rng.nextInt(100) < 60)) {
            val wave = if (genericIntroSpeechPicker.isNotEmpty() &&
                (genericOutroSpeechPicker.isEmpty() || rng.nextInt(100) < 60)
            ) {
                genericIntroSpeechPicker.next()
            } else {
                genericOutroSpeechPicker.next()
            }
            return Rpf9BroadcastStep(
                segmentType = RadioSegmentType.DJChatter,
                standaloneSpeechWave = wave,
                cueLabel = "DJ_BANTER_SPEECH"
            )
        }
        return if (hasDj) {
            Rpf9BroadcastStep(clip = djBanterPicker.next(), segmentType = RadioSegmentType.DJChatter, cueLabel = "DJ_BANTER")
        } else {
            Rpf9BroadcastStep(clip = identPicker.next(), segmentType = RadioSegmentType.Announcer, cueLabel = "IDENT")
        }
    }

    private fun pickSpeechWaveFittingWindow(
        picker: Rpf9HistoryPicker<Rpf9SpeechWaveEntry>,
        windowMs: Long
    ): Rpf9SpeechWaveEntry? {
        if (picker.isEmpty()) return null
        var best: Rpf9SpeechWaveEntry? = null
        val maxFit = (windowMs + 2_500L).coerceAtLeast(8_000L)
        repeat(minOf(4, picker.size())) {
            val cand = picker.next()
            if (cand.durationMs <= maxFit) return cand
            val curBest = best
            if (curBest == null || cand.durationMs < curBest.durationMs) best = cand
        }
        return best?.takeIf { it.durationMs <= maxFit + 4_000L } ?: best
    }

    private fun pickDjOverlayFittingWindow(windowMs: Long): Rpf9ClipEntry? {
        if (djBanterPicker.isEmpty()) return null
        var best: Rpf9ClipEntry? = null
        val maxFit = (windowMs + 2_500L).coerceAtLeast(8_000L)
        repeat(minOf(4, djBanterPicker.size())) {
            val cand = djBanterPicker.next()
            if (cand.durationMs <= maxFit) return cand
            val curBest = best
            if (curBest == null || cand.durationMs < curBest.durationMs) best = cand
        }
        return best?.takeIf { it.durationMs <= maxFit + 4_000L }
    }

    private fun nextOrderedTalkStep(isInitialTuneIn: Boolean): Rpf9BroadcastStep {
        if (isInitialTuneIn) {
            pendingBreakSteps.clear()
            val ep = talkEpisodePicker.next()
            val startIdx = rng.nextInt(ep.parts.size)
            val part = ep.parts[startIdx]
            activeTalkEpisode = ep
            activeTalkPartIndex = startIdx + 1
            lastWasBreak = false
            val startOffset = if (part.durationMs > 30_000L) {
                (rng.nextInt(45) * part.durationMs) / 100L
            } else {
                0L
            }
            return Rpf9BroadcastStep(
                clip = part,
                segmentType = RadioSegmentType.Song,
                startOffsetMs = startOffset,
                cueLabel = "TALK_SEGMENT"
            )
        }

        val curEp = activeTalkEpisode
        if (curEp != null && activeTalkPartIndex < curEp.parts.size) {
            if (!lastWasBreak) {
                queueTalkMidEpisodeBreak()
                if (pendingBreakSteps.isNotEmpty()) {
                    lastWasBreak = true
                    return pendingBreakSteps.removeFirst()
                }
            }
            val part = curEp.parts[activeTalkPartIndex++]
            lastWasBreak = false
            return Rpf9BroadcastStep(
                clip = part,
                segmentType = RadioSegmentType.Song,
                startOffsetMs = 0L,
                cueLabel = "TALK_SEGMENT"
            )
        }

        if (curEp != null) {
            activeTalkEpisode = null
            activeTalkPartIndex = 0
            queueTalkEpisodeEndBreak()
            if (pendingBreakSteps.isNotEmpty()) {
                lastWasBreak = true
                return pendingBreakSteps.removeFirst()
            }
        }

        val nextEp = talkEpisodePicker.next()
        activeTalkEpisode = nextEp
        val firstPart = nextEp.parts[0]
        activeTalkPartIndex = 1
        lastWasBreak = false
        return Rpf9BroadcastStep(
            clip = firstPart,
            segmentType = RadioSegmentType.Song,
            startOffsetMs = 0L,
            cueLabel = "TALK_SEGMENT"
        )
    }

    private fun queueTalkMidEpisodeBreak() {
        pendingBreakSteps.clear()
        val canAd = allowsCommercials && adsEnabled && advertPicker.isNotEmpty()
        if (talkBumperPicker.isNotEmpty()) {
            pendingBreakSteps.addLast(
                Rpf9BroadcastStep(clip = talkBumperPicker.next(), segmentType = RadioSegmentType.Announcer, cueLabel = "TALK_BUMPER")
            )
        }
        if (canAd) {
            pendingBreakSteps.addLast(
                Rpf9BroadcastStep(clip = advertPicker.next(), segmentType = RadioSegmentType.Commercial, cueLabel = "ADVERT")
            )
            if (talkBumperPicker.isNotEmpty()) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(clip = talkBumperPicker.next(), segmentType = RadioSegmentType.Announcer, cueLabel = "TALK_BUMPER_IN")
                )
            }
        }
    }

    private fun queueTalkEpisodeEndBreak() {
        pendingBreakSteps.clear()
        val hasBumper = talkBumperPicker.isNotEmpty()
        queueBreakBlock(isTalk = true, nowMs = System.currentTimeMillis())
        val hasCommercialOrNews = pendingBreakSteps.isNotEmpty()
        if (hasBumper) {
            pendingBreakSteps.addFirst(
                Rpf9BroadcastStep(clip = talkBumperPicker.next(), segmentType = RadioSegmentType.Announcer, cueLabel = "TALK_OUTRO")
            )
            if (hasCommercialOrNews) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(clip = talkBumperPicker.next(), segmentType = RadioSegmentType.Announcer, cueLabel = "TALK_INTRO")
                )
            }
        }
    }

    private fun queueBreakBlock(isTalk: Boolean, nowMs: Long) {
        pendingBreakSteps.clear()
        val canAd = allowsCommercials && adsEnabled && advertPicker.isNotEmpty()
        val canNews = allowsCommercials && newsReportsEnabled && newsPicker.isNotEmpty()

        if (!canAd && !canNews) {
            if (!isTalk) {
                val atmos = maybeDrawAtmosphereSpeechStep(nowMs)
                if (atmos != null) {
                    songsSinceAtmosphereSpeech = 0
                    pendingBreakSteps.addLast(atmos)
                } else {
                    drawInterstitialClip()?.let { pendingBreakSteps.addLast(it) }
                }
            }
            return
        }

        val playNews = canNews && (!canAd || rng.nextInt(100) < 28)

        // Authentic DJ lead-in before News (dj_to_news) or Adverts (dj_to_ads); fall back to ident
        if (!isTalk) {
            if (playNews && toNewsPicker.isNotEmpty()) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(
                        segmentType = RadioSegmentType.DJChatter,
                        standaloneSpeechWave = toNewsPicker.next(),
                        cueLabel = "DJ_TO_NEWS"
                    )
                )
            } else if (!playNews && canAd && toAdsPicker.isNotEmpty()) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(
                        segmentType = RadioSegmentType.DJChatter,
                        standaloneSpeechWave = toAdsPicker.next(),
                        cueLabel = "DJ_TO_ADS"
                    )
                )
            } else if (identPicker.isNotEmpty() && rng.nextInt(100) < 60) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(clip = identPicker.next(), segmentType = RadioSegmentType.Announcer, cueLabel = "BREAK_ID_OUT")
                )
            }
        }

        if (playNews) {
            pendingBreakSteps.addLast(
                Rpf9BroadcastStep(clip = newsPicker.next(), segmentType = RadioSegmentType.NewsReport, cueLabel = "NEWS")
            )
            if (canAd && rng.nextInt(100) < 40) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(clip = advertPicker.next(), segmentType = RadioSegmentType.Commercial, cueLabel = "ADVERT")
                )
            }
        } else if (canAd) {
            val adCount = if (rng.nextInt(100) < 55) 2 else 1
            repeat(adCount) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(clip = advertPicker.next(), segmentType = RadioSegmentType.Commercial, cueLabel = "ADVERT")
                )
            }
        }

        // Return-to-music ident or DJ banter after break
        if (!isTalk) {
            if (identPicker.isNotEmpty()) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(clip = identPicker.next(), segmentType = RadioSegmentType.Announcer, cueLabel = "BREAK_ID_IN")
                )
            } else if (djBanterPicker.isNotEmpty() && rng.nextInt(100) < 50) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(clip = djBanterPicker.next(), segmentType = RadioSegmentType.DJChatter, cueLabel = "BREAK_DJ_IN")
                )
            }
        }
    }

    companion object {
        // Audioconfig verified playback probabilities (percentage 0..100)
        private const val PROB_TRACK_SPECIFIC = 70
        private const val PROB_GENERIC_SPEECH = 85
        private const val PROB_TOD_SPEECH = 80
        private const val PROB_WEATHER_SPEECH = 80
    }
}
