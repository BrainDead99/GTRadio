package com.sc.gtradio.media.rpf9

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.preference.PreferenceManager
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.GTRadioPlayer
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.core.LiveSyncTrackHint
import com.sc.gtradio.media.core.RadioSegmentType
import com.sc.gtradio.media.core.RadioStation
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.RevampedHubLogic
import com.sc.gtradio.media.core.StationDispatchers
import com.sc.gtradio.media.core.TalkEpisodeInfo
import com.sc.gtradio.media.core.TalkShowInfo
import com.sc.gtradio.media.core.TalkShowRepository
import com.sc.gtradio.media.core.TalkTracklistCapableStation
import com.sc.gtradio.media.core.TracklistCapableStation
import com.sc.gtradio.media.core.TracklistTrack
import com.sc.gtradio.media.core.buildStationMediaMetadata
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow

/**
 * Pure-Kotlin, zero-decryption gen4-rpf9 radio station controller.
 *
 * Features:
 * - Direct on-the-fly Ogg Opus streaming (`rpf9://`) with zero disk audio cache
 * - Category-based rotation with atmospheric night music (`music_night`), DJ banter, idents,
 *   shared adverts/news, modular talk radio, and deterministic live wall-clock continuous mixes
 * - Dual-channel `0xBD` DJ intro/outro voice overlays with equal-power ducking (disabled in Tracklist Mode)
 * - Real-time `0xBD` `trackid` HUD polling for continuous mixes & multi-track streams
 * - Station `volumeOffsetDb` trim guarded by loudness normalization preference
 * - Clean, DJ-free music Tracklist playback (`TracklistCapableStation`) with full SeekBar scrubbing
 */
@UnstableApi
class Rpf9RadioStation(
    override val stationGroupId: String,
    override val mediaId: String,
    override val mediaItem: MediaItem,
    private val seriesIndex: Rpf9SeriesIndex,
    private val stationEntry: Rpf9StationEntry,
    private val player: GTRadioPlayer,
    private val context: Context,
    adsEnabled: Boolean,
    weatherChatterEnabled: Boolean,
    newsReportsEnabled: Boolean
) : RadioStation, TracklistCapableStation, TalkTracklistCapableStation {

    override var onMetadataChanged: ((MediaMetadata) -> Unit)? = null
    override var stationName: String =
        (mediaItem.mediaMetadata.title ?: stationEntry.displayName).toString()

    private val stationTitle: String = stationName
    private val groupTitle: String = (mediaItem.mediaMetadata.subtitle ?: "RPF9 Radio").toString()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val rng = Random()

    @Volatile private var cachedStationLogo: Bitmap? = null
    @Volatile private var playing = false
    @Volatile private var prefMetadataEnabled: Boolean = true
    @Volatile private var prefAlbumArtEnabled: Boolean = true
    @Volatile private var prefLoudnessEnabled: Boolean = true
    @Volatile private var prefsLoadedOnce: Boolean = false

    private val playGeneration = AtomicInteger(0)
    private val metadataGeneration = AtomicLong(0L)
    private val overlayTokenGen = AtomicLong(1L)
    private val stepIdCounter = AtomicLong(1L)

    private var activeListener: Player.Listener? = null
    private var activeOverlayJob: Job? = null
    private var activeMetadataJob: Job? = null
    private var pendingSeamlessJob: Job? = null
    private var mixPollerRunnable: Runnable? = null

    private var activeStep: Rpf9BroadcastStep? = null
    private var activeStreamStartOffsetMs: Long = 0L
    private var lastDisplayedTrackId: Int = Int.MIN_VALUE

    private val queueController = Rpf9GaplessQueueController()
    private val queuedStepsById = HashMap<Long, Rpf9QueuedStep>(8)
    private var pendingTakeOver: PreparedTakeOver? = null
    @Volatile private var prewarmedNeighborSnapshot: PreparedTakeOver? = null
    @Volatile private var prewarmedAtElapsedMs: Long = 0L
    @Volatile private var pendingSyncHint: LiveSyncTrackHint? = null
    private val liveTimeline = Rpf9LiveTimeline()

    override fun setPendingLiveSyncHint(hint: LiveSyncTrackHint?) {
        pendingSyncHint = hint
    }

    private data class Rpf9QueuedStep(
        val stepId: Long,
        val step: Rpf9BroadcastStep,
        val uri: Uri,
        val channels: Int,
        val sampleRate: Int
    )

    private data class PreparedTakeOver(
        val primaryStep: Rpf9BroadcastStep,
        val lookaheadStep: Rpf9BroadcastStep?,
        val prebuiltMetadata: MediaMetadata?,
        val trimGain: Float
    )

    private val director = Rpf9RadioDirector(
        context = context,
        station = stationEntry,
        sharedAdverts = seriesIndex.sharedAdverts,
        sharedNews = seriesIndex.sharedNews,
        rng = rng
    ).also { d ->
        d.adsEnabled = adsEnabled
        d.weatherChatterEnabled = weatherChatterEnabled
        d.newsReportsEnabled = newsReportsEnabled
    }

    private val cleanMusicClips: List<Rpf9ClipEntry> by lazy {
        extractCleanMusicClips(stationEntry)
    }

    private val cleanTracklistItems: List<TracklistTrack> by lazy {
        buildCleanTracksForEntry(seriesIndex, stationEntry, stationTitle)
    }

    private val cleanClipById: Map<String, Rpf9ClipEntry> by lazy {
        cleanMusicClips.associateBy { it.clipTrackId().lowercase(Locale.ROOT) }
    }

    private val talkEpisodesByKey: Map<String, Rpf9TalkEpisodeEntry> by lazy {
        if (!stationEntry.isTalkStation || stationEntry.talkShows.isEmpty()) {
            emptyMap()
        } else {
            val map = LinkedHashMap<String, Rpf9TalkEpisodeEntry>()
            for (show in stationEntry.talkShows) {
                for (ep in show.episodes) {
                    val key = talkEpisodeKey(ep.trackListHash)
                    map[key] = ep
                }
            }
            map
        }
    }

    private val resolvedTalkShows: List<TalkShowInfo> by lazy {
        buildTalkShowsForEntry(stationEntry, stationTitle)
    }

    override var adsEnabled: Boolean = adsEnabled
        set(value) {
            field = value
            director.adsEnabled = value
        }

    override var weatherChatterEnabled: Boolean = weatherChatterEnabled
        set(value) {
            field = value
            director.weatherChatterEnabled = value
        }

    override var newsReportsEnabled: Boolean = newsReportsEnabled
        set(value) {
            field = value
            director.newsReportsEnabled = value
        }

    override val supportsSeamlessPrepare: Boolean get() = true
    override val supportsNeighborPrewarm: Boolean get() = true

    private var currentMetadata: MediaMetadata =
        buildStationMetadata(stationTitle, "", getCachedStationLogoOnly())

    override val metadata: MediaMetadata
        get() = currentMetadata

    private fun resolveEffectiveLogoUri(allowIo: Boolean = true): Uri? {
        val lookup: (String, String) -> Uri? = { series, station ->
            if (allowIo) {
                DynamicThemeManager.resolveStationIconUriForSeries(context, series, station)
            } else {
                DynamicThemeManager.resolveCachedStationIconUriForSeries(context, series, station)
            }
        }
        if (DynamicThemeManager.isDynamicThemeEnabled(context)) {
            lookup(groupTitle, stationTitle)?.let { return it }
        }
        Rpf9TtpfIconLoader.getCachedIconUri(seriesIndex.archiveId, stationTitle)?.let { return it }
        mediaItem.mediaMetadata.artworkUri?.let { return it }
        return lookup(groupTitle, stationTitle)
    }

    private fun getCachedStationLogoOnly(): Bitmap? {
        cachedStationLogo?.takeIf { !it.isRecycled }?.let { return it }
        val uri = resolveEffectiveLogoUri(allowIo = false) ?: return null
        val bmp = DynamicThemeManager.getCachedBitmap(uri, 512)
        if (bmp != null) cachedStationLogo = bmp
        return bmp
    }

    private fun ensureStationLogoLoadedOnIo(): Bitmap? {
        getCachedStationLogoOnly()?.let { return it }
        Rpf9TtpfIconLoader.loadCachedIconsOnly(context, seriesIndex.archiveId)
        val uri = resolveEffectiveLogoUri(allowIo = true) ?: return null
        val bmp = DynamicThemeManager.loadBitmap(context, uri, 512)
        if (bmp != null) cachedStationLogo = bmp
        return bmp
    }

    private fun refreshPrefsSnapshotOnIo() {
        try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            prefMetadataEnabled = prefs.getBoolean("show_song_metadata_enabled", true)
            prefAlbumArtEnabled = prefs.getBoolean("download_album_art_enabled", true)
            prefLoudnessEnabled = prefs.getBoolean("loudness_normalization_enabled", true)
            prefsLoadedOnce = true
        } catch (_: Throwable) {}
    }

    private fun isMetadataEnabled(): Boolean {
        if (!prefsLoadedOnce && Looper.myLooper() != Looper.getMainLooper()) {
            refreshPrefsSnapshotOnIo()
        }
        return prefMetadataEnabled
    }

    private fun isAlbumArtEnabled(): Boolean {
        if (!prefsLoadedOnce && Looper.myLooper() != Looper.getMainLooper()) {
            refreshPrefsSnapshotOnIo()
        }
        return prefAlbumArtEnabled
    }

    private fun computeStationTrimGain(loudnessEnabled: Boolean = prefLoudnessEnabled): Float {
        val db = stationEntry.volumeOffsetDb
        if (!db.isFinite() || db >= 0f) return 1.0f
        if (loudnessEnabled) return 1.0f
        return 10.0.pow(db.toDouble() / 20.0).toFloat().coerceIn(0.25f, 1.0f)
    }

    fun refreshVolumeTrim() {
        stationScope.launch(StationDispatchers.ioDispatcher) {
            refreshPrefsSnapshotOnIo()
            val gain = computeStationTrimGain(prefLoudnessEnabled)
            withContext(Dispatchers.Main.immediate) {
                if (playing && !player.isTracklistMode) {
                    player.setStationTrimGain(gain)
                }
            }
        }
    }

    private fun buildStationMetadata(
        trackTitle: String,
        trackSubtitle: String,
        art: Bitmap?,
        isSongOrShow: Boolean = false,
        cleanArtist: String = "",
        cleanAlbum: String = ""
    ): MediaMetadata {
        return buildStationMediaMetadata(
            mediaId = mediaItem.mediaId,
            title = trackTitle,
            subtitle = trackSubtitle,
            artist = cleanArtist.ifBlank { trackSubtitle },
            albumArtist = cleanAlbum,
            stationTitle = stationTitle,
            groupTitle = groupTitle,
            art = art,
            isSong = isSongOrShow,
            durationMs = -1L
        )
    }

    private fun notifyMetadata(meta: MediaMetadata) {
        currentMetadata = meta
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onMetadataChanged?.invoke(meta)
        } else {
            mainHandler.post { onMetadataChanged?.invoke(meta) }
        }
    }

    private fun setStationOnlyMetadata(expectedGen: Int = playGeneration.get()) {
        val metaGen = metadataGeneration.incrementAndGet()
        activeMetadataJob?.cancel()
        activeMetadataJob = null
        val cachedLogo = getCachedStationLogoOnly()
        notifyMetadata(buildStationMetadata(stationTitle, "", cachedLogo, isSongOrShow = false))
        if (cachedLogo == null && playing && playGeneration.get() == expectedGen) {
            activeMetadataJob = stationScope.launch(StationDispatchers.ioDispatcher) {
                val logo = ensureStationLogoLoadedOnIo() ?: return@launch
                if (!playing || playGeneration.get() != expectedGen || metadataGeneration.get() != metaGen) {
                    return@launch
                }
                val built = buildStationMetadata(stationTitle, "", logo, isSongOrShow = false)
                withContext(Dispatchers.Main.immediate) {
                    if (playing && playGeneration.get() == expectedGen && metadataGeneration.get() == metaGen) {
                        notifyMetadata(built)
                    }
                }
            }
        }
    }

    private fun emitBroadcastTelemetry(segmentType: RadioSegmentType, cueLabel: String?) {
        RadioTelemetryBridge.updateBroadcastState(
            era = SeriesEra.GEN4_RPF9,
            segmentType = segmentType,
            cueType = cueLabel,
            isTalkStation = stationEntry.isTalkStation,
            activeStationId = mediaId,
            activeSubEra = TALK_SERIES_KEY
        )
    }

    private fun resolveLiveRadioStep(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Rpf9BroadcastStep? {
        val syncHint = pendingSyncHint
        pendingSyncHint = null
        val nowWallMs = System.currentTimeMillis()
        if (syncHint != null && !stationEntry.isContinuousMix && !stationEntry.isTalkStation) {
            val matchedClip = stationEntry.trackLists
                .asSequence()
                .filter {
                    it.category == Rpf9RelParser.TrackCategory.MUSIC ||
                        it.category == Rpf9RelParser.TrackCategory.MUSIC_NIGHT
                }
                .flatMap { it.clips.asSequence() }
                .firstOrNull { clip ->
                    val meta = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, stationTitle)
                    RevampedHubLogic.matchesSyncTrackHint(
                        candidateTitle = meta.title,
                        candidateArtist = meta.artist,
                        hintTitle = syncHint.title,
                        hintArtist = syncHint.artist
                    )
                }
            if (matchedClip != null) {
                val safeOffset = RevampedHubLogic.clampSyncOffsetMs(syncHint.offsetMs, matchedClip.durationMs)
                return Rpf9BroadcastStep(
                    clip = matchedClip,
                    segmentType = RadioSegmentType.Song,
                    startOffsetMs = safeOffset,
                    cueLabel = "SYNC_TUNE"
                )
            }
        }
        if (stationEntry.isContinuousMix) {
            return director.nextStep(isInitialTuneIn = true, nowMs = nowWallMs)
        }
        return liveTimeline.resolveForTuneIn(
            nowElapsedMs = nowElapsedMs,
            nowWallMs = nowWallMs
        ) { isInitial, wallMs ->
            director.nextStep(isInitialTuneIn = isInitial, nowMs = wallMs)
        }
    }

    private fun drawLookaheadStep(): Rpf9BroadcastStep? {
        return try {
            val nowWallMs = System.currentTimeMillis()
            if (stationEntry.isContinuousMix) {
                director.nextStep(isInitialTuneIn = false, nowMs = nowWallMs)?.copy(startOffsetMs = 0L)
            } else {
                director.nextStep(isInitialTuneIn = false, nowMs = nowWallMs)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildQueuedStep(step: Rpf9BroadcastStep): Rpf9QueuedStep? {
        val speechWave = step.standaloneSpeechWave
        val clip = step.clip
        val uri: Uri
        val audioChannels: Int
        val audioSampleRate: Int
        if (speechWave != null) {
            uri = Rpf9StreamRegistry.buildBankWaveUri(seriesIndex.archiveId, speechWave)
            audioChannels = speechWave.channels
            audioSampleRate = speechWave.sampleRate
        } else if (clip != null) {
            uri = Rpf9StreamRegistry.buildStreamUri(
                archiveId = seriesIndex.archiveId,
                adatOffset = clip.adatOffset,
                seekMs = step.startOffsetMs,
                seekable = false,
                fileIndex = clip.fileIndex
            )
            audioChannels = clip.channels
            audioSampleRate = clip.sampleRate
        } else {
            return null
        }
        return Rpf9QueuedStep(
            stepId = stepIdCounter.getAndIncrement(),
            step = step,
            uri = uri,
            channels = audioChannels,
            sampleRate = audioSampleRate
        )
    }

    private fun toExoMediaItem(item: Rpf9QueuedStep): MediaItem {
        return MediaItem.Builder()
            .setUri(item.uri)
            .setMediaId("rpf9_step_${item.stepId}")
            .setTag(item.stepId)
            .build()
    }

    private fun prebuildMetadataForStepOnIo(step: Rpf9BroadcastStep): MediaMetadata {
        val logo = ensureStationLogoLoadedOnIo()
        val clip = step.clip
        if (step.segmentType != RadioSegmentType.Song || clip == null || !prefMetadataEnabled) {
            return buildStationMetadata(stationTitle, "", logo, isSongOrShow = false)
        }
        val isMultiTrackMix = stationEntry.isContinuousMix || clip.hasMultipleDistinctTracks()
        val rawMeta = if (isMultiTrackMix) {
            val activeTid = clip.resolveActiveTrackId(step.startOffsetMs, isContinuousMix = true)
            if (activeTid <= 1 || activeTid == SENTINEL_EMPTY_TRACKID) {
                return buildStationMetadata(stationTitle, "", logo, isSongOrShow = false)
            }
            Rpf9MetadataRepository.resolveTrackMeta(
                index = seriesIndex,
                trackId = activeTid,
                fallbackAsciiHint = clip.asciiHint,
                fallbackArtistHint = clip.artistHint,
                stationFallback = stationTitle
            )
        } else {
            Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, stationTitle)
        }
        val meta = sanitizeTrackMeta(rawMeta)
        if (meta.title.isBlank() || (meta.title == stationTitle && meta.artist == stationTitle)) {
            return buildStationMetadata(stationTitle, "", logo, isSongOrShow = false)
        }
        val wantArt = !stationEntry.isTalkStation && prefAlbumArtEnabled
        val hasDistinctArtist = meta.artist.isNotBlank() &&
            meta.artist != stationTitle &&
            !meta.artist.equals(meta.title, ignoreCase = true)
        val cachedArt = if (wantArt && hasDistinctArtist) {
            Rpf9MetadataRepository.getMemoryCachedAlbumArt(meta.artist, meta.title)
                ?: Rpf9MetadataRepository.getCachedAlbumArt(context, meta.artist, meta.title)
        } else null
        val cachedAlbum = if (hasDistinctArtist && !stationEntry.isTalkStation) {
            Rpf9MetadataRepository.getCachedAlbumName(context, meta.artist, meta.title) ?: ""
        } else ""
        val subtitle = when {
            hasDistinctArtist && cachedAlbum.isNotBlank() -> "${meta.artist} • $cachedAlbum"
            hasDistinctArtist -> "${meta.artist} • $stationTitle"
            else -> stationTitle
        }
        return buildStationMetadata(
            trackTitle = meta.title,
            trackSubtitle = subtitle,
            art = cachedArt ?: logo,
            isSongOrShow = true,
            cleanArtist = meta.artist,
            cleanAlbum = cachedAlbum
        )
    }

    private fun warmStepIo(step: Rpf9BroadcastStep) {
        val speechWave = step.standaloneSpeechWave
        val clip = step.clip
        if (speechWave != null) {
            Rpf9StreamingDataSource.prewarmBankWaveOnIo(
                archiveId = seriesIndex.archiveId,
                wave = speechWave
            )
        } else if (clip != null) {
            Rpf9StreamingDataSource.prewarmLiveClipOnIo(
                archiveId = seriesIndex.archiveId,
                fileIndex = clip.fileIndex,
                adatOffset = clip.adatOffset,
                seekMs = step.startOffsetMs
            )
        }
    }

    override suspend fun prewarmNeighborForFastSwitch() {
        if (playing) return
        RadioTelemetryBridge.awaitPrewarmSlot(allowSettledPlayback = true, settleGraceMs = NEIGHBOR_PREWARM_SETTLE_MS)
        if (!currentCoroutineContext().isActive || playing) return

        withContext(StationDispatchers.prewarmDispatcher) {
            if (!isActive || playing) return@withContext
            refreshPrefsSnapshotOnIo()
            TalkShowRepository.ensureLoaded(context)
            val step = resolveLiveRadioStep() ?: return@withContext
            if (!isActive || playing) return@withContext
            RadioTelemetryBridge.awaitPrewarmSlot(allowSettledPlayback = true, settleGraceMs = NEIGHBOR_PREWARM_SETTLE_MS)
            if (!isActive || playing) return@withContext

            val lookahead = drawLookaheadStep()
            warmStepIo(step)
            if (!isActive || playing) return@withContext

            val prebuiltMeta = prebuildMetadataForStepOnIo(step)
            val trimGain = computeStationTrimGain(prefLoudnessEnabled)
            if (!isActive || playing) return@withContext

            prewarmedNeighborSnapshot = PreparedTakeOver(
                primaryStep = step,
                lookaheadStep = lookahead,
                prebuiltMetadata = prebuiltMeta,
                trimGain = trimGain
            )
            prewarmedAtElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    override fun discardNeighborPrewarm() {
        prewarmedNeighborSnapshot = null
        prewarmedAtElapsedMs = 0L
    }

    private fun consumeFreshNeighborPrewarm(): PreparedTakeOver? {
        val snap = prewarmedNeighborSnapshot ?: return null
        val ageMs = SystemClock.elapsedRealtime() - prewarmedAtElapsedMs
        prewarmedNeighborSnapshot = null
        prewarmedAtElapsedMs = 0L
        return if (ageMs in 0L..NEIGHBOR_PREWARM_TTL_MS) snap else null
    }

    override fun prepareForSeamlessTakeOver(
        onReady: (commit: () -> Unit) -> Unit,
        onFailed: () -> Unit
    ) {
        pendingSeamlessJob?.cancel()
        pendingTakeOver = null
        val warmSnap = consumeFreshNeighborPrewarm()
        if (warmSnap != null) {
            pendingTakeOver = warmSnap
            onReady {
                val committed = pendingTakeOver
                pendingTakeOver = null
                if (committed != null) {
                    startBroadcastWithStep(
                        step = committed.primaryStep,
                        prebuiltLookahead = committed.lookaheadStep,
                        prebuiltMetadata = committed.prebuiltMetadata,
                        precomputedTrimGain = committed.trimGain
                    )
                } else {
                    play()
                }
            }
            return
        }
        val job = stationScope.launch(StationDispatchers.ioDispatcher) {
            try {
                refreshPrefsSnapshotOnIo()
                TalkShowRepository.ensureLoaded(context)
                val step = resolveLiveRadioStep()
                if (step == null) {
                    withContext(Dispatchers.Main.immediate) {
                        if (isActive) onFailed()
                    }
                    return@launch
                }
                val lookahead = drawLookaheadStep()
                warmStepIo(step)
                val prebuiltMeta = prebuildMetadataForStepOnIo(step)
                val trimGain = computeStationTrimGain(prefLoudnessEnabled)
                val prepared = PreparedTakeOver(
                    primaryStep = step,
                    lookaheadStep = lookahead,
                    prebuiltMetadata = prebuiltMeta,
                    trimGain = trimGain
                )
                withContext(Dispatchers.Main.immediate) {
                    if (!isActive) return@withContext
                    pendingTakeOver = prepared
                    onReady {
                        val committed = pendingTakeOver
                        pendingTakeOver = null
                        if (committed != null) {
                            startBroadcastWithStep(
                                step = committed.primaryStep,
                                prebuiltLookahead = committed.lookaheadStep,
                                prebuiltMetadata = committed.prebuiltMetadata,
                                precomputedTrimGain = committed.trimGain
                            )
                        } else {
                            play()
                        }
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                GTRadioLogger.log("Rpf9RadioStation[$stationTitle]: Seamless prepare failed", t)
                withContext(Dispatchers.Main.immediate) {
                    if (isActive) onFailed()
                }
            }
        }
        pendingSeamlessJob = job
    }

    override fun cancelSeamlessPrepare() {
        pendingSeamlessJob?.cancel()
        pendingSeamlessJob = null
        pendingTakeOver = null
    }

    override fun play() {
        val warmSnap = consumeFreshNeighborPrewarm()
        if (warmSnap != null) {
            startBroadcastWithStep(
                step = warmSnap.primaryStep,
                prebuiltLookahead = warmSnap.lookaheadStep,
                prebuiltMetadata = warmSnap.prebuiltMetadata,
                precomputedTrimGain = warmSnap.trimGain
            )
            return
        }
        val gen = playGeneration.incrementAndGet()
        stationScope.launch(StationDispatchers.ioDispatcher) {
            refreshPrefsSnapshotOnIo()
            TalkShowRepository.ensureLoaded(context)
            val step = resolveLiveRadioStep()
            if (step == null) {
                GTRadioLogger.w("Rpf9RadioStation[$stationTitle]: No playable clips available")
                return@launch
            }
            val lookahead = drawLookaheadStep()
            warmStepIo(step)
            val prebuiltMeta = prebuildMetadataForStepOnIo(step)
            val trimGain = computeStationTrimGain(prefLoudnessEnabled)
            withContext(Dispatchers.Main.immediate) {
                if (playGeneration.get() != gen) return@withContext
                startBroadcastWithStep(
                    step = step,
                    prebuiltLookahead = lookahead,
                    prebuiltMetadata = prebuiltMeta,
                    precomputedTrimGain = trimGain,
                    reuseGeneration = gen
                )
            }
        }
    }

    private fun startBroadcastWithStep(
        step: Rpf9BroadcastStep,
        prebuiltLookahead: Rpf9BroadcastStep? = null,
        prebuiltMetadata: MediaMetadata? = null,
        precomputedTrimGain: Float? = null,
        reuseGeneration: Int? = null
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post {
                startBroadcastWithStep(step, prebuiltLookahead, prebuiltMetadata, precomputedTrimGain, reuseGeneration)
            }
            return
        }
        val gen = reuseGeneration ?: playGeneration.incrementAndGet()
        clearPlaybackJobs()
        playing = true
        player.isTracklistMode = false
        player.setStationTrimGain(precomputedTrimGain ?: computeStationTrimGain())

        val primaryQueued = buildQueuedStep(step)
        if (primaryQueued == null) {
            GTRadioLogger.w("Rpf9RadioStation[$stationTitle]: Primary step has no playable URI")
            return
        }
        val lookaheadQueued = (prebuiltLookahead ?: drawLookaheadStep())?.let { buildQueuedStep(it) }

        queuedStepsById.clear()
        queuedStepsById[primaryQueued.stepId] = primaryQueued
        val exoItems = ArrayList<MediaItem>(2)
        exoItems.add(toExoMediaItem(primaryQueued))
        if (lookaheadQueued != null) {
            queuedStepsById[lookaheadQueued.stepId] = lookaheadQueued
            exoItems.add(toExoMediaItem(lookaheadQueued))
        }
        queueController.reset(
            activeId = primaryQueued.stepId,
            lookaheadId = lookaheadQueued?.stepId
        )

        removeExoListener()
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (!playing || playGeneration.get() != gen || player.isTracklistMode) return
                val stepId = (mediaItem?.localConfiguration?.tag as? Long) ?: return
                if (!queueController.tryActivateTransition(stepId)) return
                val queued = queuedStepsById[stepId] ?: return
                activateStepInPlace(queued, gen, prebuiltMetadata = null)
                maintainGaplessLookaheadQueue(gen)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && playing && playGeneration.get() == gen && !player.isTracklistMode) {
                    // Rare fallback when the lookahead queue genuinely ran dry
                    val next = drawLookaheadStep() ?: return
                    startBroadcastWithStep(next, reuseGeneration = gen)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                GTRadioLogger.log("Rpf9RadioStation[$stationTitle]: Playback error: ${error.message}", error)
                if (playing && playGeneration.get() == gen && !player.isTracklistMode) {
                    mainHandler.postDelayed({
                        if (playing && playGeneration.get() == gen && !player.isTracklistMode) {
                            val next = drawLookaheadStep() ?: return@postDelayed
                            startBroadcastWithStep(next, reuseGeneration = gen)
                        }
                    }, 250L)
                }
            }
        }
        activeListener = listener
        player.exoPlayer.addListener(listener)
        player.exoPlayer.repeatMode = Player.REPEAT_MODE_OFF
        player.exoPlayer.setMediaItems(exoItems, /* startIndex = */ 0, /* startPositionMs = */ 0L)
        player.exoPlayer.prepare()
        player.playInternal()

        activateStepInPlace(primaryQueued, gen, prebuiltMetadata = prebuiltMetadata)
    }

    /**
     * Updates active step state, wall-clock timeline, telemetry, metadata, mix poller, and `0xBD`
     * DJ overlays IN-PLACE without calling `setMediaItem`, `prepare`, `seekTo`, or `playInternal`.
     */
    private fun activateStepInPlace(
        queued: Rpf9QueuedStep,
        expectedGen: Int,
        prebuiltMetadata: MediaMetadata?
    ) {
        if (!playing || playGeneration.get() != expectedGen || player.isTracklistMode) return

        val step = queued.step
        stopMixPoller()
        cancelDjOverlay()
        activeMetadataJob?.cancel()
        activeMetadataJob = null
        metadataGeneration.incrementAndGet()
        activeStep = step
        activeStreamStartOffsetMs = step.startOffsetMs
        if (!stationEntry.isContinuousMix) {
            liveTimeline.recordStepStarted(step, SystemClock.elapsedRealtime())
        }
        lastDisplayedTrackId = Int.MIN_VALUE

        step.standaloneSpeechWave?.let { speechWave ->
            val chLabel = if (speechWave.channels == 2) "stereo" else "mono"
            GTRadioLogger.d(
                "[RPF9-SPEECH] Playing STANDALONE on '$stationTitle': " +
                    "cat=${speechWave.category}, dur=${speechWave.durationMs}ms, " +
                    "$chLabel (${speechWave.channels}ch), waveIdx=${speechWave.waveIndex}, cue=${step.cueLabel}"
            )
        }

        emitBroadcastTelemetry(step.segmentType, step.cueLabel)
        RadioTelemetryBridge.updateAudioFormat(queued.channels, queued.sampleRate)

        val clip = step.clip
        if (step.segmentType == RadioSegmentType.Song && clip != null) {
            val isMultiTrackMix = stationEntry.isContinuousMix || clip.hasMultipleDistinctTracks()
            if (!stationEntry.isTalkStation) {
                RadioTelemetryBridge.updateSongClock(
                    seriesId = TALK_SERIES_KEY,
                    songDurationMs = clip.durationMs,
                    positionMs = activeStreamStartOffsetMs,
                    isRunning = true,
                    isContinuousMix = isMultiTrackMix,
                    isAmbientOrVenue = false,
                    skipAlbumArt = false
                )
            } else {
                RadioTelemetryBridge.clearSongClock()
            }
            if (isMultiTrackMix) {
                if (prebuiltMetadata != null) {
                    val activeTid = clip.resolveActiveTrackId(activeStreamStartOffsetMs, isContinuousMix = true)
                    lastDisplayedTrackId = activeTid
                    notifyMetadata(prebuiltMetadata)
                } else {
                    updateActiveTrackIdMetadata(
                        clip = clip,
                        expectedGen = expectedGen,
                        explicitPosMs = activeStreamStartOffsetMs
                    )
                }
                startMixPoller(clip, expectedGen)
            } else {
                publishSingleClipMetadata(clip, expectedGen, prebuiltMetadata)
            }
            scheduleDjOverlays(step, clip, expectedGen)
        } else {
            RadioTelemetryBridge.clearSongClock()
            if (prebuiltMetadata != null) {
                notifyMetadata(prebuiltMetadata)
            } else {
                setStationOnlyMetadata(expectedGen)
            }
        }
    }

    /**
     * Trims already-consumed prefix items from ExoPlayer's playlist and appends the next lookahead
     * step so consecutive clips transition gaplessly via `onMediaItemTransition` with zero flush.
     */
    private fun maintainGaplessLookaheadQueue(expectedGen: Int) {
        if (!playing || playGeneration.get() != expectedGen || player.isTracklistMode) return
        val exo = player.exoPlayer
        val curIdx = exo.currentMediaItemIndex
        if (curIdx > 0 && curIdx < exo.mediaItemCount) {
            for (i in 0 until curIdx) {
                val oldId = exo.getMediaItemAt(i).localConfiguration?.tag as? Long
                if (oldId != null) {
                    queuedStepsById.remove(oldId)
                    queueController.removeQueued(oldId)
                }
            }
            exo.removeMediaItems(0, curIdx)
        }
        val activeAfterTrim = exo.currentMediaItemIndex.coerceAtLeast(0)
        val remainingAhead = (exo.mediaItemCount - 1) - activeAfterTrim
        if (remainingAhead < 1) {
            val nextStep = drawLookaheadStep() ?: return
            val nextQueued = buildQueuedStep(nextStep) ?: return
            queuedStepsById[nextQueued.stepId] = nextQueued
            queueController.enqueueLookahead(nextQueued.stepId)
            exo.addMediaItem(toExoMediaItem(nextQueued))
        }
    }

    /**
     * Schedules dual-channel `0xBD` DJ voice overlays (`intro_start`/`intro_end` and `outro_start`/`outro_end`)
     * using equal-power ducking on the music player. Strictly disabled in Tracklist Mode.
     */
    private fun scheduleDjOverlays(step: Rpf9BroadcastStep, clip: Rpf9ClipEntry, expectedGen: Int) {
        if (player.isTracklistMode) return
        val introUri = step.introSpeechWave?.let { Rpf9StreamRegistry.buildBankWaveUri(seriesIndex.archiveId, it) }
            ?: step.introOverlayClip?.let {
                Rpf9StreamRegistry.buildStreamUri(seriesIndex.archiveId, it.adatOffset, 0L, false, it.fileIndex)
            }
        val outroUri = step.outroSpeechWave?.let { Rpf9StreamRegistry.buildBankWaveUri(seriesIndex.archiveId, it) }
            ?: step.outroOverlayClip?.let {
                Rpf9StreamRegistry.buildStreamUri(seriesIndex.archiveId, it.adatOffset, 0L, false, it.fileIndex)
            }
        if (introUri == null && outroUri == null) return

        val djWin = clip.djWindow
        activeOverlayJob?.cancel()
        activeOverlayJob = stationScope.launch(Dispatchers.Main.immediate) {
            // 1. Intro DJ overlay over 0xBD intro_start..intro_end (only if window hasn't already passed)
            if (introUri != null &&
                djWin.hasIntroWindow &&
                step.startOffsetMs <= djWin.effectiveIntroStartMs + 500L &&
                step.startOffsetMs < djWin.introEndMs
            ) {
                val targetStart = djWin.effectiveIntroStartMs
                while (isActive && playing && playGeneration.get() == expectedGen && !player.isTracklistMode) {
                    val posMs = activeStreamStartOffsetMs + player.exoPlayer.currentPosition.coerceAtLeast(0L)
                    if (posMs >= targetStart || posMs >= djWin.introEndMs) break
                    delay(minOf(120L, (targetStart - posMs).coerceAtLeast(30L)))
                }
                if (isActive && playing && playGeneration.get() == expectedGen && !player.isTracklistMode) {
                    step.introSpeechWave?.let { w ->
                        val chLabel = if (w.channels == 2) "stereo" else "mono"
                        GTRadioLogger.d(
                            "[RPF9-SPEECH] Playing INTRO_OVERLAY on '$stationTitle': " +
                                "cat=${w.category}, dur=${w.durationMs}ms, $chLabel (${w.channels}ch), waveIdx=${w.waveIndex}"
                        )
                    }
                    triggerDjOverlayUri(introUri, expectedGen)
                }
            }

            // 2. Outro DJ overlay over 0xBD outro_start (only if we haven't already resumed past it)
            if (outroUri != null &&
                djWin.hasOutroWindow &&
                step.startOffsetMs <= djWin.outroStartMs + 500L
            ) {
                val targetOutro = djWin.outroStartMs
                while (isActive && playing && playGeneration.get() == expectedGen && !player.isTracklistMode) {
                    val posMs = activeStreamStartOffsetMs + player.exoPlayer.currentPosition.coerceAtLeast(0L)
                    if (posMs >= targetOutro) break
                    delay(minOf(250L, (targetOutro - posMs).coerceAtLeast(50L)))
                }
                if (isActive && playing && playGeneration.get() == expectedGen && !player.isTracklistMode) {
                    step.outroSpeechWave?.let { w ->
                        val chLabel = if (w.channels == 2) "stereo" else "mono"
                        GTRadioLogger.d(
                            "[RPF9-SPEECH] Playing OUTRO_OVERLAY on '$stationTitle': " +
                                "cat=${w.category}, dur=${w.durationMs}ms, $chLabel (${w.channels}ch), waveIdx=${w.waveIndex}"
                        )
                    }
                    triggerDjOverlayUri(outroUri, expectedGen)
                }
            }
        }
    }

    private fun triggerDjOverlayUri(djUri: Uri, expectedGen: Int) {
        val overlayPlayer = player.djVoiceOverlayPlayer ?: return
        if (!playing || playGeneration.get() != expectedGen || player.isTracklistMode) return

        val token = overlayTokenGen.incrementAndGet()
        player.setMusicDuckGain(
            targetGain = DJ_DUCK_GAIN,
            rampMs = DJ_DUCK_RAMP_MS,
            scope = stationScope,
            equalPower = true
        )
        overlayPlayer.playOverlay(
            uri = djUri,
            token = token,
            isMuted = player.isMutedForTuningStatic,
            onFinished = {
                if (playing && playGeneration.get() == expectedGen) {
                    player.setMusicDuckGain(
                        targetGain = 1.0f,
                        rampMs = DJ_DUCK_RAMP_MS,
                        scope = stationScope,
                        equalPower = true
                    )
                }
            }
        )
    }

    private fun cancelDjOverlay() {
        activeOverlayJob?.cancel()
        activeOverlayJob = null
        player.djVoiceOverlayPlayer?.stopOverlay()
        player.resetMusicDuckGain()
    }

    private fun startMixPoller(clip: Rpf9ClipEntry, expectedGen: Int) {
        stopMixPoller()
        val runnable = object : Runnable {
            override fun run() {
                if (!playing || playGeneration.get() != expectedGen || activeStep?.clip != clip) return
                updateActiveTrackIdMetadata(clip, expectedGen)
                mainHandler.postDelayed(this, MIX_POLL_INTERVAL_MS)
            }
        }
        mixPollerRunnable = runnable
        mainHandler.postDelayed(runnable, MIX_POLL_INTERVAL_MS)
    }

    private fun stopMixPoller() {
        mixPollerRunnable?.let { mainHandler.removeCallbacks(it) }
        mixPollerRunnable = null
    }

    private fun sanitizeTrackMeta(raw: Rpf9TrackDisplayMeta): Rpf9TrackDisplayMeta {
        if (!stationEntry.isTalkStation) return raw
        val host = Rpf9MetadataRepository.resolveTalkShowHost(
            trackId = raw.trackId,
            showTitle = raw.title,
            rawArtist = raw.artist,
            stationFallback = stationTitle
        )
        return raw.copy(artist = host)
    }

    private fun updateActiveTrackIdMetadata(
        clip: Rpf9ClipEntry,
        expectedGen: Int,
        explicitPosMs: Long? = null
    ) {
        if (!isMetadataEnabled()) {
            setStationOnlyMetadata(expectedGen)
            return
        }
        val livePosMs = explicitPosMs
            ?: (activeStreamStartOffsetMs + player.exoPlayer.currentPosition.coerceAtLeast(0L))
        val activeTid = clip.resolveActiveTrackId(livePosMs, isContinuousMix = true)
        if (activeTid == lastDisplayedTrackId) return
        lastDisplayedTrackId = activeTid

        if (activeTid <= 1 || activeTid == SENTINEL_EMPTY_TRACKID) {
            setStationOnlyMetadata(expectedGen)
            return
        }
        val meta = sanitizeTrackMeta(
            Rpf9MetadataRepository.resolveTrackMeta(
                index = seriesIndex,
                trackId = activeTid,
                fallbackAsciiHint = clip.asciiHint,
                fallbackArtistHint = clip.artistHint,
                stationFallback = stationTitle
            )
        )
        if (meta.title.isBlank() || (meta.title == stationTitle && meta.artist == stationTitle)) {
            setStationOnlyMetadata(expectedGen)
            return
        }
        publishResolvedTrackMetadata(meta, expectedGen, allowAlbumArt = !stationEntry.isTalkStation)
    }

    private fun publishSingleClipMetadata(
        clip: Rpf9ClipEntry,
        expectedGen: Int,
        prebuiltMetadata: MediaMetadata? = null
    ) {
        if (!isMetadataEnabled()) {
            setStationOnlyMetadata(expectedGen)
            return
        }
        val meta = sanitizeTrackMeta(Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, stationTitle))
        if (meta.title.isBlank() || (meta.title == stationTitle && meta.artist == stationTitle)) {
            setStationOnlyMetadata(expectedGen)
            return
        }
        publishResolvedTrackMetadata(
            meta = meta,
            expectedGen = expectedGen,
            allowAlbumArt = !stationEntry.isTalkStation,
            prebuiltInitialMetadata = prebuiltMetadata
        )
    }

    private fun publishResolvedTrackMetadata(
        meta: Rpf9TrackDisplayMeta,
        expectedGen: Int,
        allowAlbumArt: Boolean,
        prebuiltInitialMetadata: MediaMetadata? = null
    ) {
        val metaGen = metadataGeneration.incrementAndGet()
        val wantArt = allowAlbumArt && isAlbumArtEnabled()
        val hasDistinctArtist = meta.artist.isNotBlank() &&
            meta.artist != stationTitle &&
            !meta.artist.equals(meta.title, ignoreCase = true)

        // Publish immediate zero-IO metadata synchronously so Hero/mini-bar/notification show
        // Song Title + Artist on frame 0 (matching station.metadata before IO completes).
        val memArt = if (wantArt && hasDistinctArtist) {
            Rpf9MetadataRepository.getMemoryCachedAlbumArt(meta.artist, meta.title)
        } else null
        val memAlbum = if (hasDistinctArtist && !stationEntry.isTalkStation) {
            Rpf9MetadataRepository.getMemoryCachedAlbumName(meta.artist, meta.title) ?: ""
        } else ""
        val initialSubtitle = when {
            hasDistinctArtist && memAlbum.isNotBlank() -> "${meta.artist} • $memAlbum"
            hasDistinctArtist -> "${meta.artist} • $stationTitle"
            else -> stationTitle
        }
        val cachedLogo = getCachedStationLogoOnly()
        notifyMetadata(
            prebuiltInitialMetadata ?: buildStationMetadata(
                trackTitle = meta.title,
                trackSubtitle = initialSubtitle,
                art = memArt ?: cachedLogo,
                isSongOrShow = true,
                cleanArtist = meta.artist,
                cleanAlbum = memAlbum
            )
        )

        activeMetadataJob?.cancel()
        activeMetadataJob = stationScope.launch(StationDispatchers.ioDispatcher) {
            if (!playing || playGeneration.get() != expectedGen || metadataGeneration.get() != metaGen) {
                return@launch
            }
            val logo = ensureStationLogoLoadedOnIo()

            if (!wantArt || !hasDistinctArtist) {
                if (logo != null && cachedLogo == null) {
                    val built = buildStationMetadata(
                        trackTitle = meta.title,
                        trackSubtitle = initialSubtitle,
                        art = logo,
                        isSongOrShow = true,
                        cleanArtist = meta.artist,
                        cleanAlbum = ""
                    )
                    withContext(Dispatchers.Main.immediate) {
                        if (playing && playGeneration.get() == expectedGen && metadataGeneration.get() == metaGen) {
                            notifyMetadata(built)
                        }
                    }
                }
                return@launch
            }

            val cachedArt = memArt ?: Rpf9MetadataRepository.getCachedAlbumArt(context, meta.artist, meta.title)
            val cachedAlbum = Rpf9MetadataRepository.getCachedAlbumName(context, meta.artist, meta.title) ?: ""
            val subtitle = if (cachedAlbum.isNotBlank()) "${meta.artist} • $cachedAlbum" else "${meta.artist} • $stationTitle"

            val needsUpdate = (cachedArt != null && cachedArt !== memArt) ||
                (cachedArt == null && logo != null && cachedLogo == null) ||
                cachedAlbum != memAlbum
            if (needsUpdate) {
                val built = buildStationMetadata(
                    trackTitle = meta.title,
                    trackSubtitle = subtitle,
                    art = cachedArt ?: logo,
                    isSongOrShow = true,
                    cleanArtist = meta.artist,
                    cleanAlbum = cachedAlbum
                )
                withContext(Dispatchers.Main.immediate) {
                    if (playing && playGeneration.get() == expectedGen && metadataGeneration.get() == metaGen) {
                        notifyMetadata(built)
                    }
                }
            }

            if (cachedArt == null && playing && playGeneration.get() == expectedGen && metadataGeneration.get() == metaGen) {
                Rpf9MetadataRepository.fetchAlbumArtAsync(context, meta.artist, meta.title) {
                    if (!playing || playGeneration.get() != expectedGen || metadataGeneration.get() != metaGen) {
                        return@fetchAlbumArtAsync
                    }
                    val freshArt = Rpf9MetadataRepository.getCachedAlbumArt(context, meta.artist, meta.title) ?: logo
                    val freshAlb = Rpf9MetadataRepository.getCachedAlbumName(context, meta.artist, meta.title) ?: ""
                    val freshSub = if (freshAlb.isNotBlank()) "${meta.artist} • $freshAlb" else "${meta.artist} • $stationTitle"
                    val updated = buildStationMetadata(
                        trackTitle = meta.title,
                        trackSubtitle = freshSub,
                        art = freshArt,
                        isSongOrShow = true,
                        cleanArtist = meta.artist,
                        cleanAlbum = freshAlb
                    )
                    mainHandler.post {
                        if (playing && playGeneration.get() == expectedGen && metadataGeneration.get() == metaGen) {
                            notifyMetadata(updated)
                        }
                    }
                }
            }
        }
    }

    private fun removeExoListener() {
        activeListener?.let {
            player.exoPlayer.removeListener(it)
            activeListener = null
        }
    }

    private fun clearPlaybackJobs() {
        stopMixPoller()
        cancelDjOverlay()
        activeMetadataJob?.cancel()
        activeMetadataJob = null
        removeExoListener()
    }

    override fun stop() {
        playing = false
        playGeneration.incrementAndGet()
        metadataGeneration.incrementAndGet()
        pendingSeamlessJob?.cancel()
        pendingSeamlessJob = null
        pendingTakeOver = null
        activeStep = null
        lastDisplayedTrackId = Int.MIN_VALUE
        queueController.clear()
        queuedStepsById.clear()
        RadioTelemetryBridge.clearSongClock()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearPlaybackJobs()
            player.resetStationTrimGain()
        } else {
            mainHandler.post {
                clearPlaybackJobs()
                player.resetStationTrimGain()
            }
        }
    }

    override fun release() {
        stop()
        stationScope.cancel()
    }

    // ── TracklistCapableStation (Clean Music Playback, 100% Zero DJ Overlays) ──

    override fun supportsTracklist(): Boolean = cleanTracklistItems.isNotEmpty()

    override fun getCleanTracks(): List<TracklistTrack> = cleanTracklistItems

    override fun playCleanTrack(
        trackId: String,
        player: GTRadioPlayer,
        onTrackFinished: () -> Unit,
        onMetadataReady: (title: String, artist: String, album: String, maxYear: Int) -> Unit
    ) {
        stop()
        val clip = cleanClipById[trackId.lowercase(Locale.ROOT)] ?: cleanMusicClips.firstOrNull() ?: return
        val meta = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, stationTitle)
        val uri = Rpf9StreamRegistry.buildStreamUri(
            archiveId = seriesIndex.archiveId,
            adatOffset = clip.adatOffset,
            seekMs = 0L,
            seekable = true,
            fileIndex = clip.fileIndex
        )
        onMetadataReady(meta.title, meta.artist, "", Rpf9MetadataRepository.ERA_MAX_YEAR)
        val startClean = {
            player.djVoiceOverlayPlayer?.stopOverlay()
            player.resetMusicDuckGain()
            player.resetStationTrimGain()
            RadioTelemetryBridge.updateAudioFormat(clip.channels, clip.sampleRate)
            RadioTelemetryBridge.updateSongClock(
                seriesId = TALK_SERIES_KEY,
                songDurationMs = clip.durationMs,
                positionMs = 0L,
                isRunning = true,
                isContinuousMix = false,
                isAmbientOrVenue = false,
                skipAlbumArt = false
            )
            player.playCleanQueue(
                uris = listOf(uri),
                segmentDurationsMs = listOf(clip.durationMs),
                onEnded = onTrackFinished
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startClean()
        } else {
            mainHandler.post(startClean)
        }
    }

    override fun stopCleanTrackPlayback() {
        stop()
        Rpf9StreamingDataSource.clearSeekableCache()
    }

    // ── TalkTracklistCapableStation (Ordered Multi-Part Gen4 Talk Episodes) ──

    override fun supportsTalkTracklist(): Boolean =
        stationEntry.isTalkStation && resolvedTalkShows.isNotEmpty()

    override fun getTalkSeriesKeys(): List<String> = listOf(TALK_SERIES_KEY)

    override fun getTalkStationKey(): String =
        String.format(Locale.ROOT, "%08x", stationEntry.stationHash)

    override fun getDynamicTalkShows(): List<TalkShowInfo>? =
        if (stationEntry.isTalkStation) resolvedTalkShows else null

    override fun getAvailableTalkEpisodeKeys(): Set<String> = talkEpisodesByKey.keys

    override fun getTalkEpisodeDurationSec(audioKey: String): Int? {
        val ep = talkEpisodesByKey[audioKey.lowercase(Locale.ROOT)] ?: return null
        return ((ep.totalDurationMs + 500L) / 1000L).toInt()
    }

    override fun playTalkEpisode(
        audioKey: String,
        player: GTRadioPlayer,
        onEpisodeFinished: () -> Unit,
        onMetadataReady: (durationMs: Long) -> Unit
    ) {
        stop()
        val ep = talkEpisodesByKey[audioKey.lowercase(Locale.ROOT)] ?: return
        if (ep.parts.isEmpty()) return
        val uris = ep.parts.map { part ->
            Rpf9StreamRegistry.buildStreamUri(
                archiveId = seriesIndex.archiveId,
                adatOffset = part.adatOffset,
                seekMs = 0L,
                seekable = true,
                fileIndex = part.fileIndex
            )
        }
        val durationsMs = ep.parts.map { it.durationMs }
        val totalMs = ep.totalDurationMs
        val firstPart = ep.parts.first()
        onMetadataReady(totalMs)
        val startEpisode = {
            player.djVoiceOverlayPlayer?.stopOverlay()
            player.resetMusicDuckGain()
            player.resetStationTrimGain()
            player.setSwitchFadeGainImmediate(1.0f)
            RadioTelemetryBridge.clearSongClock()
            RadioTelemetryBridge.updateAudioFormat(firstPart.channels, firstPart.sampleRate)
            player.playCleanQueue(
                uris = uris,
                segmentDurationsMs = durationsMs,
                onEnded = onEpisodeFinished
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startEpisode()
        } else {
            mainHandler.post(startEpisode)
        }
    }

    override fun stopTalkEpisodePlayback() {
        stop()
        Rpf9StreamingDataSource.clearSeekableCache()
    }

    companion object {
        private const val TALK_SERIES_KEY = "gen4_rpf9"

        internal fun talkEpisodeKey(trackListHash: Int): String =
            String.format(Locale.ROOT, "tl_%08x", trackListHash)

        internal fun extractCleanMusicClips(stationEntry: Rpf9StationEntry): List<Rpf9ClipEntry> {
            return if (stationEntry.isTalkStation) {
                emptyList()
            } else if (stationEntry.unmixedTracklistClips.isNotEmpty()) {
                val dedup = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
                for (c in stationEntry.unmixedTracklistClips) {
                    dedup.putIfAbsent(c.locationKey, c)
                }
                dedup.values.toList()
            } else if (stationEntry.isContinuousMix) {
                val mixClip = stationEntry.trackLists.flatMap { it.clips }.maxByOrNull { it.durationMs }
                if (mixClip != null) listOf(mixClip) else emptyList()
            } else {
                val dedup = LinkedHashMap<Rpf9FileOffsetKey, Rpf9ClipEntry>()
                for (tl in stationEntry.trackLists) {
                    if (tl.category == Rpf9RelParser.TrackCategory.MUSIC ||
                        tl.category == Rpf9RelParser.TrackCategory.MUSIC_NIGHT
                    ) {
                        for (c in tl.clips) {
                            dedup.putIfAbsent(c.locationKey, c)
                        }
                    }
                }
                dedup.values.toList()
            }
        }

        /**
         * Builds a Gen4 station's clean Tracklist items directly from [Rpf9SeriesIndex] without
         * instantiating a full [Rpf9RadioStation] (eliminating 24x redundant station creations
         * during catalog builds and Home refreshes).
         */
        internal fun buildCleanTracksForEntry(
            seriesIndex: Rpf9SeriesIndex,
            stationEntry: Rpf9StationEntry,
            stationTitle: String
        ): List<TracklistTrack> {
            return extractCleanMusicClips(stationEntry).map { clip ->
                val meta = Rpf9MetadataRepository.resolveClipMeta(seriesIndex, clip, stationTitle)
                TracklistTrack(
                    id = clip.clipTrackId(),
                    title = meta.title,
                    artist = meta.artist,
                    stationName = stationTitle,
                    maxYear = Rpf9MetadataRepository.ERA_MAX_YEAR
                )
            }.sortedWith(
                compareBy<TracklistTrack>({ it.title.lowercase(Locale.ROOT) }, { it.artist.lowercase(Locale.ROOT) })
            )
        }

        /**
         * Builds a Gen4 talk station's show/episode metadata directly from [Rpf9StationEntry]
         * without instantiating [Rpf9RadioStation].
         */
        internal fun buildTalkShowsForEntry(
            stationEntry: Rpf9StationEntry,
            stationTitle: String
        ): List<TalkShowInfo> {
            if (!stationEntry.isTalkStation || stationEntry.talkShows.isEmpty()) {
                return emptyList()
            }
            val stKey = String.format(Locale.ROOT, "%08x", stationEntry.stationHash)
            return stationEntry.talkShows.map { show ->
                val repoShowId = TalkShowRepository.rpf9TalkShowIdFromDynamicId(show.showId)
                val repoShow = repoShowId?.let { TalkShowRepository.getCachedShowById(it) }
                val eps = show.episodes.map { ep ->
                    val partCount = ep.parts.size
                    val partsLabel = if (partCount == 1) "1 part" else "$partCount parts"
                    TalkEpisodeInfo(
                        showId = show.showId,
                        order = ep.episodeNumber,
                        audioKey = talkEpisodeKey(ep.trackListHash),
                        episodeTitle = "Episode ${ep.episodeNumber}",
                        guests = "",
                        durationSec = ((ep.totalDurationMs + 500L) / 1000L).toInt(),
                        description = partsLabel
                    )
                }
                TalkShowInfo(
                    seriesKey = TALK_SERIES_KEY,
                    stationKey = stKey,
                    showId = show.showId,
                    showTitle = show.showTitle,
                    host = repoShow?.host.orEmpty(),
                    stationLabel = stationTitle,
                    description = repoShow?.description.orEmpty(),
                    episodes = eps
                )
            }
        }
        private const val DJ_DUCK_GAIN = 0.45f
        private const val DJ_DUCK_RAMP_MS = 220L
        private const val MIX_POLL_INTERVAL_MS = 500L
        private const val SENTINEL_EMPTY_TRACKID = 6666
        private const val NEIGHBOR_PREWARM_SETTLE_MS = 1_200L
        private const val NEIGHBOR_PREWARM_TTL_MS = 12_000L
    }
}

/**
 * Pure JVM-testable guard for ExoPlayer's gapless 2-item lookahead playlist in [Rpf9RadioStation].
 *
 * Ensures that:
 * 1. Initial `MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED` for the already-active item is ignored
 *    (preventing duplicate start / `prepare()` / `seekTo(0)` restarts).
 * 2. Automatic transitions (`MEDIA_ITEM_TRANSITION_REASON_AUTO`) to a queued lookahead step fire
 *    exactly once per `stepId`, activating metadata/telemetry/DJ overlays in-place.
 */
internal class Rpf9GaplessQueueController {
    private var activeStepId: Long = -1L
    private val queuedIds = LinkedHashSet<Long>()

    fun currentActiveStepId(): Long = activeStepId
    fun queuedCount(): Int = queuedIds.size

    fun reset(activeId: Long, lookaheadId: Long?) {
        queuedIds.clear()
        activeStepId = activeId
        queuedIds.add(activeId)
        if (lookaheadId != null) {
            queuedIds.add(lookaheadId)
        }
    }

    fun enqueueLookahead(stepId: Long) {
        queuedIds.add(stepId)
    }

    fun removeQueued(stepId: Long) {
        queuedIds.remove(stepId)
    }

    fun tryActivateTransition(stepId: Long): Boolean {
        if (stepId == activeStepId) return false
        if (!queuedIds.contains(stepId)) return false
        activeStepId = stepId
        return true
    }

    fun clear() {
        activeStepId = -1L
        queuedIds.clear()
    }
}

/**
 * Pure JVM-testable real-time broadcast timeline state for a single live [Rpf9RadioStation].
 *
 * Keeps each station's broadcast clock anchored to `SystemClock.elapsedRealtime()` across
 * station switches so returning mid-song resumes the same track at the exact elapsed offset,
 * while returning after the track finished walks forward naturally through subsequent steps.
 */
internal class Rpf9LiveTimeline {
    private var currentStep: Rpf9BroadcastStep? = null
    private var anchorElapsedMs: Long = 0L
    private var currentDurationMs: Long = 0L

    @Synchronized
    fun recordStepStarted(step: Rpf9BroadcastStep, nowElapsedMs: Long) {
        currentStep = step
        anchorElapsedMs = nowElapsedMs - step.startOffsetMs.coerceAtLeast(0L)
        currentDurationMs = stepDurationMs(step)
    }

    @Synchronized
    fun resolveForTuneIn(
        nowElapsedMs: Long,
        nowWallMs: Long,
        drawNext: (isInitial: Boolean, wallMs: Long) -> Rpf9BroadcastStep?
    ): Rpf9BroadcastStep? {
        val active = currentStep
        if (active == null || currentDurationMs <= 0L) {
            val fresh = drawNext(true, nowWallMs) ?: return null
            recordStepStarted(fresh, nowElapsedMs)
            return fresh
        }

        val elapsedMs = (nowElapsedMs - anchorElapsedMs).coerceAtLeast(0L)
        val resumeTailGuardMs = if (active.standaloneSpeechWave != null) 0L else RESUME_TAIL_GUARD_MS
        if (elapsedMs < currentDurationMs - resumeTailGuardMs) {
            if (active.standaloneSpeechWave != null) {
                // Non-seekable short bank speech wave: only replay from start if barely begun; otherwise advance cleanly.
                if (elapsedMs < SPEECH_REPLAY_GRACE_MS) {
                    return active.copy(startOffsetMs = 0L)
                }
            } else {
                val resumed = active.copy(startOffsetMs = elapsedMs)
                currentStep = resumed
                return resumed
            }
        }

        var remaining = (elapsedMs - currentDurationMs).coerceAtLeast(0L)
        for (stepIdx in 0 until MAX_FAST_FORWARD_STEPS) {
            val approxWallMs = (nowWallMs - remaining).coerceAtLeast(0L)
            val cand = drawNext(false, approxWallMs) ?: break
            val dur = stepDurationMs(cand)
            if (dur <= 0L) continue

            val candTailGuard = if (cand.standaloneSpeechWave != null) 0L else RESUME_TAIL_GUARD_MS
            if (remaining < dur - candTailGuard) {
                if (cand.standaloneSpeechWave != null && remaining >= SPEECH_REPLAY_GRACE_MS) {
                    remaining = 0L
                    continue
                }
                val startOff = if (cand.standaloneSpeechWave != null) 0L else remaining
                val landed = cand.copy(startOffsetMs = startOff)
                currentStep = landed
                anchorElapsedMs = nowElapsedMs - startOff
                currentDurationMs = dur
                return landed
            }
            remaining -= dur
        }

        val fresh = drawNext(true, nowWallMs) ?: return null
        recordStepStarted(fresh, nowElapsedMs)
        return fresh
    }

    companion object {
        private const val RESUME_TAIL_GUARD_MS = 1_500L
        private const val SPEECH_REPLAY_GRACE_MS = 1_000L
        private const val MAX_FAST_FORWARD_STEPS = 24

        internal fun stepDurationMs(step: Rpf9BroadcastStep): Long {
            return step.clip?.durationMs?.takeIf { it > 0L }
                ?: step.standaloneSpeechWave?.durationMs?.takeIf { it > 0L }
                ?: 0L
        }
    }
}
