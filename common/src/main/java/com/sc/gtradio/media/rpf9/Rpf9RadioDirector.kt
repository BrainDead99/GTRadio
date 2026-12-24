package com.sc.gtradio.media.rpf9

import android.content.Context
import com.sc.gtradio.media.BroadcastAtmosphereClock
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.TimeOfDayBucket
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
 */
data class Rpf9BroadcastStep(
    val clip: Rpf9ClipEntry,
    val segmentType: RadioSegmentType,
    val startOffsetMs: Long = 0L,
    val introOverlayClip: Rpf9ClipEntry? = null,
    val outroOverlayClip: Rpf9ClipEntry? = null,
    val cueLabel: String = ""
)

/**
 * Category-driven live broadcast director for gen4-rpf9 stations:
 * - Standard music stations: rotates `music` (+ `music_night` during night hours via
 *   [BroadcastAtmosphereClock]) -> `dj_banter` / `ident` -> `advert` / `news` breaks.
 * - Talk stations: rotates modular native talk segments with optional commercial breaks.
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

    private val dayMusicPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)
    private val nightMusicPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)
    private val djBanterPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)
    private val identPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)
    private val talkEpisodePicker = Rpf9HistoryPicker<Rpf9TalkEpisodeEntry>(8, rng)
    private val talkBumperPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(12, rng)
    private val talkPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(12, rng)
    private val advertPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(14, rng)
    private val newsPicker = Rpf9HistoryPicker<Rpf9ClipEntry>(10, rng)

    private val continuousMixClip: Rpf9ClipEntry?
    private val allowsCommercials: Boolean

    private val pendingBreakSteps = ArrayDeque<Rpf9BroadcastStep>()
    private var songsRemainingInSweep: Int = pickSweepLength()
    private var lastWasBreak: Boolean = false
    private var activeTalkEpisode: Rpf9TalkEpisodeEntry? = null
    private var activeTalkPartIndex: Int = 0

    init {
        val sharedAdvertOffsets = HashSet<Long>(sharedAdverts.size * 2)
        for (a in sharedAdverts) sharedAdvertOffsets.add(a.adatOffset)
        val sharedNewsOffsets = HashSet<Long>(sharedNews.size * 2)
        for (n in sharedNews) sharedNewsOffsets.add(n.adatOffset)

        val orderedTalkEpisodes = if (station.isTalkStation) {
            station.talkShows.flatMap { it.episodes }.filter { it.parts.isNotEmpty() }
        } else {
            emptyList()
        }
        val talkEpisodePartOffsets = HashSet<Long>(orderedTalkEpisodes.sumOf { it.parts.size } * 2)
        for (ep in orderedTalkEpisodes) {
            for (part in ep.parts) {
                talkEpisodePartOffsets.add(part.adatOffset)
            }
        }

        val dayMusic = LinkedHashMap<Long, Rpf9ClipEntry>()
        val nightMusic = LinkedHashMap<Long, Rpf9ClipEntry>()
        val djBanter = LinkedHashMap<Long, Rpf9ClipEntry>()
        val idents = LinkedHashMap<Long, Rpf9ClipEntry>()
        val talkBumpers = LinkedHashMap<Long, Rpf9ClipEntry>()
        val talkNative = LinkedHashMap<Long, Rpf9ClipEntry>()
        val localAdverts = LinkedHashMap<Long, Rpf9ClipEntry>()
        var hasExplicitAdvertTrackList = false

        for (tl in station.trackLists) {
            when (tl.category) {
                Rpf9RelParser.TrackCategory.MUSIC -> {
                    for (c in tl.clips) dayMusic.putIfAbsent(c.adatOffset, c)
                }
                Rpf9RelParser.TrackCategory.MUSIC_NIGHT -> {
                    for (c in tl.clips) nightMusic.putIfAbsent(c.adatOffset, c)
                }
                Rpf9RelParser.TrackCategory.DJ_BANTER -> {
                    for (c in tl.clips) djBanter.putIfAbsent(c.adatOffset, c)
                }
                Rpf9RelParser.TrackCategory.IDENT -> {
                    for (c in tl.clips) idents.putIfAbsent(c.adatOffset, c)
                }
                Rpf9RelParser.TrackCategory.ADVERT -> {
                    hasExplicitAdvertTrackList = true
                    for (c in tl.clips) localAdverts.putIfAbsent(c.adatOffset, c)
                }
                Rpf9RelParser.TrackCategory.TALK -> {
                    for (c in tl.clips) {
                        if (station.isTalkStation && orderedTalkEpisodes.isNotEmpty()) {
                            if (c.adatOffset !in talkEpisodePartOffsets &&
                                c.adatOffset !in sharedAdvertOffsets &&
                                c.adatOffset !in sharedNewsOffsets &&
                                c.durationMs < Rpf9ArchiveScanner.MIN_TALK_EPISODE_PART_MS &&
                                c.primaryTrackId <= 1
                            ) {
                                talkBumpers.putIfAbsent(c.adatOffset, c)
                            }
                        } else {
                            talkNative.putIfAbsent(c.adatOffset, c)
                        }
                    }
                }
                else -> {
                    // Custom category TrackLists (including modular Talk Radio shows & special station banter)
                    for (c in tl.clips) {
                        if (c.adatOffset in sharedAdvertOffsets) {
                            hasExplicitAdvertTrackList = true
                            localAdverts.putIfAbsent(c.adatOffset, c)
                        } else if (c.adatOffset in sharedNewsOffsets) {
                            // Handled by sharedNews picker
                        } else if (station.isTalkStation) {
                            if (orderedTalkEpisodes.isNotEmpty()) {
                                if (c.adatOffset !in talkEpisodePartOffsets &&
                                    c.durationMs < Rpf9ArchiveScanner.MIN_TALK_EPISODE_PART_MS &&
                                    c.primaryTrackId <= 1
                                ) {
                                    talkBumpers.putIfAbsent(c.adatOffset, c)
                                }
                            } else {
                                talkNative.putIfAbsent(c.adatOffset, c)
                            }
                        } else if (c.channels == 1 && c.durationMs in 2_000L..45_000L) {
                            djBanter.putIfAbsent(c.adatOffset, c)
                        } else if (c.primaryTrackId > 1 && c.durationMs >= 45_000L) {
                            dayMusic.putIfAbsent(c.adatOffset, c)
                        } else {
                            talkNative.putIfAbsent(c.adatOffset, c)
                        }
                    }
                }
            }
        }

        dayMusicPicker.reset(dayMusic.values)
        nightMusicPicker.reset(nightMusic.values)
        djBanterPicker.reset(djBanter.values)
        identPicker.reset(idents.values)
        talkEpisodePicker.reset(orderedTalkEpisodes)
        talkBumperPicker.reset(if (talkBumpers.isNotEmpty()) talkBumpers.values else idents.values)
        talkPicker.reset(talkNative.values)

        allowsCommercials = !station.isContinuousMix &&
            (hasExplicitAdvertTrackList || station.isTalkStation || idents.isNotEmpty() || djBanter.isNotEmpty())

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
        if (station.isTalkStation) return 2 + rng.nextInt(2) // 2..3 talk segments per break
        val roll = rng.nextInt(100)
        return when {
            roll < 45 -> 2
            roll < 85 -> 3
            else -> 4
        }
    }

    /**
     * Picks the initial step when tuning into the station live (wall-clock position for continuous mixes,
     * or fresh song / talk segment with realistic random mid-point entry or clean start).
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

        // 2. Drain any queued commercial/news/ident break steps first
        if (pendingBreakSteps.isNotEmpty()) {
            return pendingBreakSteps.removeFirst()
        }

        // 3. Talk Radio stations: play ordered multi-part episode TrackLists separated from short bumpers
        if (station.isTalkStation) {
            if (talkEpisodePicker.isNotEmpty()) {
                return nextOrderedTalkStep(isInitialTuneIn)
            }
            if (!isInitialTuneIn && songsRemainingInSweep <= 0) {
                songsRemainingInSweep = pickSweepLength()
                queueBreakBlock(isTalk = true)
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
            queueBreakBlock(isTalk = false)
            if (pendingBreakSteps.isNotEmpty()) {
                lastWasBreak = true
                return pendingBreakSteps.removeFirst()
            }
        }

        // Between songs in a sweep, occasionally play a standalone Ident or DJ Banter (30%)
        if (!isInitialTuneIn && !lastWasBreak && rng.nextInt(100) < 30) {
            val interstitial = drawInterstitialClip()
            if (interstitial != null) {
                lastWasBreak = true
                return interstitial
            }
        }

        val song = drawNextMusicClip(nowMs) ?: return drawInterstitialClip()
        songsRemainingInSweep--
        val comingFromBreak = lastWasBreak
        lastWasBreak = false

        val startOffset = if (isInitialTuneIn && song.durationMs > 60_000L) {
            // Land realistically in the first 35% of the track on initial tune-in
            (rng.nextInt(35) * song.durationMs) / 100L
        } else {
            0L
        }

        // Plan DJ intro/outro overlay clips when ADAT 0xBD provides DJ windows and we aren't seeking past intro
        val introOverlay = if (startOffset == 0L && song.djWindow.hasIntroWindow &&
            djBanterPicker.isNotEmpty() && (comingFromBreak || rng.nextInt(100) < 55)
        ) {
            pickDjOverlayFittingWindow(song.djWindow.introDurationMs)
        } else {
            null
        }

        val outroOverlay = if (song.djWindow.hasOutroWindow &&
            djBanterPicker.isNotEmpty() && songsRemainingInSweep <= 0 && rng.nextInt(100) < 45
        ) {
            djBanterPicker.next()
        } else {
            null
        }

        return Rpf9BroadcastStep(
            clip = song,
            segmentType = RadioSegmentType.Song,
            startOffsetMs = startOffset,
            introOverlayClip = introOverlay,
            outroOverlayClip = outroOverlay,
            cueLabel = if (isNightWindow(nowMs) && nightMusicPicker.isNotEmpty()) "MUSIC_NIGHT" else "MUSIC"
        )
    }

    private fun isNightWindow(nowMs: Long): Boolean {
        return BroadcastAtmosphereClock.getTimeOfDay(context, SeriesEra.GEN4_RPF9, nowMs, log = false) ==
            TimeOfDayBucket.NIGHT
    }

    private fun drawNextMusicClip(nowMs: Long): Rpf9ClipEntry? {
        val isNight = isNightWindow(nowMs)
        if (isNight && nightMusicPicker.isNotEmpty()) {
            // During night hours, favor the night music pool (70% night, 30% core pool for variety)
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
        if (!hasId && !hasDj) return null
        return if (hasId && (!hasDj || rng.nextInt(100) < 55)) {
            Rpf9BroadcastStep(identPicker.next(), RadioSegmentType.Announcer, cueLabel = "IDENT")
        } else {
            Rpf9BroadcastStep(djBanterPicker.next(), RadioSegmentType.DJChatter, cueLabel = "DJ_BANTER")
        }
    }

    private fun pickDjOverlayFittingWindow(windowMs: Long): Rpf9ClipEntry? {
        if (djBanterPicker.isEmpty()) return null
        // Draw up to 4 candidates looking for one that fits cleanly inside the intro window (+2.5s tolerance)
        var best: Rpf9ClipEntry? = null
        val maxFit = (windowMs + 2_500L).coerceAtLeast(8_000L)
        repeat(minOf(4, djBanterPicker.size())) {
            val cand = djBanterPicker.next()
            if (cand.durationMs <= maxFit) return cand
            if (best == null || cand.durationMs < best!!.durationMs) best = cand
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
                Rpf9BroadcastStep(talkBumperPicker.next(), RadioSegmentType.Announcer, cueLabel = "TALK_BUMPER")
            )
        }
        if (canAd) {
            pendingBreakSteps.addLast(
                Rpf9BroadcastStep(advertPicker.next(), RadioSegmentType.Commercial, cueLabel = "ADVERT")
            )
            if (talkBumperPicker.isNotEmpty()) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(talkBumperPicker.next(), RadioSegmentType.Announcer, cueLabel = "TALK_BUMPER_IN")
                )
            }
        }
    }

    private fun queueTalkEpisodeEndBreak() {
        pendingBreakSteps.clear()
        val hasBumper = talkBumperPicker.isNotEmpty()
        queueBreakBlock(isTalk = true)
        val hasCommercialOrNews = pendingBreakSteps.isNotEmpty()
        if (hasBumper) {
            pendingBreakSteps.addFirst(
                Rpf9BroadcastStep(talkBumperPicker.next(), RadioSegmentType.Announcer, cueLabel = "TALK_OUTRO")
            )
            if (hasCommercialOrNews) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(talkBumperPicker.next(), RadioSegmentType.Announcer, cueLabel = "TALK_INTRO")
                )
            }
        }
    }

    private fun queueBreakBlock(isTalk: Boolean) {
        pendingBreakSteps.clear()
        val canAd = allowsCommercials && adsEnabled && advertPicker.isNotEmpty()
        val canNews = allowsCommercials && newsReportsEnabled && newsPicker.isNotEmpty()

        if (!canAd && !canNews) {
            if (!isTalk) {
                drawInterstitialClip()?.let { pendingBreakSteps.addLast(it) }
            }
            return
        }

        // Lead-out ident before commercial/news break on music stations
        if (!isTalk && identPicker.isNotEmpty() && rng.nextInt(100) < 60) {
            pendingBreakSteps.addLast(
                Rpf9BroadcastStep(identPicker.next(), RadioSegmentType.Announcer, cueLabel = "BREAK_ID_OUT")
            )
        }

        val playNews = canNews && (!canAd || rng.nextInt(100) < 28)
        if (playNews) {
            pendingBreakSteps.addLast(
                Rpf9BroadcastStep(newsPicker.next(), RadioSegmentType.NewsReport, cueLabel = "NEWS")
            )
            if (canAd && rng.nextInt(100) < 40) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(advertPicker.next(), RadioSegmentType.Commercial, cueLabel = "ADVERT")
                )
            }
        } else if (canAd) {
            val adCount = if (rng.nextInt(100) < 55) 2 else 1
            repeat(adCount) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(advertPicker.next(), RadioSegmentType.Commercial, cueLabel = "ADVERT")
                )
            }
        }

        // Return-to-music ident or DJ banter after break
        if (!isTalk) {
            if (identPicker.isNotEmpty()) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(identPicker.next(), RadioSegmentType.Announcer, cueLabel = "BREAK_ID_IN")
                )
            } else if (djBanterPicker.isNotEmpty() && rng.nextInt(100) < 50) {
                pendingBreakSteps.addLast(
                    Rpf9BroadcastStep(djBanterPicker.next(), RadioSegmentType.DJChatter, cueLabel = "BREAK_DJ_IN")
                )
            }
        }
    }
}
