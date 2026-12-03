package com.sc.gtradio.media.gen2
import com.sc.gtradio.media.core.*


import com.sc.gtradio.media.*
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultDataSourceFactory
import androidx.media3.exoplayer.source.ConcatenatingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.preference.PreferenceManager
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.GTRadioLogger
import kotlinx.coroutines.*
import java.io.File
import java.util.*

@UnstableApi class Gen2RawRadioStation(
    override val stationGroupId: String,
    override val mediaId: String,
    override val mediaItem: MediaItem,
    private val stationArchive: Gen2StreamArchive,
    private val advertsArchive: Gen2StreamArchive?,
    private val stationMeta: Gen2StationMeta,
    private val player: GTRadioPlayer,
    private val context: Context,
    override var adsEnabled: Boolean,
    private var _weatherChatterEnabled: Boolean,
    val engineMode: Gen2BroadcastEngineMode = Gen2BroadcastEngineMode.ENHANCED_RDHQ_HYBRID
) : RadioStation, TracklistCapableStation, TalkTracklistCapableStation {

    private val stationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeDecodeJob: Job? = null
    private var seamlessPrepareJob: Job? = null
    private var activeCleanJob: Job? = null
    private val cleanPlayGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val playGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    override val supportsSeamlessPrepare: Boolean get() = true

    override fun supportsTracklist(): Boolean {
        return !isWctr && stationMeta.streamCode != "ADVERTS" && stationMeta.songGroups.isNotEmpty()
    }

    override fun getCleanTracks(): List<TracklistTrack> {
        if (!supportsTracklist()) return emptyList()
        return stationMeta.songGroups.map { sg ->
            TracklistTrack(
                id = sg.midTrack.toString(),
                title = sg.cleanTitle,
                artist = sg.artist,
                stationName = stationTitle,
                maxYear = 2004
            )
        }.distinctBy { it.id }.sortedBy { it.title.lowercase(Locale.ROOT) }
    }

    override fun playCleanTrack(
        trackId: String,
        player: GTRadioPlayer,
        onTrackFinished: () -> Unit,
        onMetadataReady: (title: String, artist: String, album: String, maxYear: Int) -> Unit
    ) {
        val sg = stationMeta.songGroups.find { it.midTrack.toString() == trackId || it.cleanTitle.equals(trackId, ignoreCase = true) }
            ?: return
        val token = cleanPlayGeneration.incrementAndGet()

        activeCleanJob?.cancel()
        activeCleanJob = stationScope.launch(StationDispatchers.ioDispatcher) {
            try {
                val album = Gen2MetadataRepository.getCachedAlbumName(context, sg.artist, sg.cleanTitle) ?: groupTitle
                withContext(Dispatchers.Main.immediate) {
                    if (token == cleanPlayGeneration.get()) {
                        onMetadataReady(sg.cleanTitle, sg.artist, album, 2004)
                    }
                }
                val uris = ArrayList<Uri>()
                if (sg.cleanIntroTrack != null && sg.cleanIntroTrack > 0) {
                    stationArchive.materializeTrackUri(sg.cleanIntroTrack)?.let { uris.add(it) }
                }
                stationArchive.materializeTrackUri(sg.midTrack)?.let { uris.add(it) }
                if (sg.cleanOutroTrack != null && sg.cleanOutroTrack > 0) {
                    stationArchive.materializeTrackUri(sg.cleanOutroTrack)?.let { uris.add(it) }
                }
                val durations = uris.map { readAudioDurationMs(context, it) }
                withContext(Dispatchers.Main.immediate) {
                    if (token == cleanPlayGeneration.get()) {
                        if (uris.isNotEmpty()) {
                            player.playCleanQueue(uris, durations) {
                                if (token == cleanPlayGeneration.get()) {
                                    onTrackFinished()
                                }
                            }
                        } else {
                            onTrackFinished()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    GTRadioLogger.log("Gen2RawRadioStation: Error materializing clean track", e)
                }
                withContext(Dispatchers.Main.immediate) {
                    onTrackFinished()
                }
            }
        }
    }

    override fun stopCleanTrackPlayback() {
        cleanPlayGeneration.incrementAndGet()
        activeCleanJob?.cancel()
        activeCleanJob = null
        player.stopCleanQueue()
    }

    override fun supportsTalkTracklist(): Boolean = isWctr

    override fun getTalkSeriesKeys(): List<String> = listOf("gen2")

    override fun getTalkStationKey(): String = "tk"

    override fun getAvailableTalkEpisodeKeys(): Set<String> {
        if (!isWctr) return emptySet()
        val trackSet = stationArchive.getTrackNumbers().toSet()
        val shows = TalkShowRepository.getShowsForSeriesAndStation(context, listOf("gen2"), "tk")
        val available = HashSet<String>()
        for (show in shows) {
            for (ep in show.episodes) {
                val indices = ep.audioKey.split(',').mapNotNull { it.trim().toIntOrNull() }
                if (indices.size == 3 && indices.all { it in trackSet }) {
                    available.add(ep.audioKey)
                }
            }
        }
        return available
    }

    override fun playTalkEpisode(
        audioKey: String,
        player: GTRadioPlayer,
        onEpisodeFinished: () -> Unit,
        onMetadataReady: (durationMs: Long) -> Unit
    ) {
        val indices = audioKey.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (indices.size != 3) {
            onEpisodeFinished()
            return
        }
        val token = cleanPlayGeneration.incrementAndGet()
        activeCleanJob?.cancel()
        activeCleanJob = stationScope.launch(StationDispatchers.ioDispatcher) {
            try {
                val uris = ArrayList<Uri>(3)
                for (idx in indices) {
                    stationArchive.materializeTrackUri(idx)?.let { uris.add(it) }
                }
                val durations = uris.map { readAudioDurationMs(context, it) }
                val totalDurMs = durations.sum().coerceAtLeast(0L)
                withContext(Dispatchers.Main.immediate) {
                    if (token == cleanPlayGeneration.get()) {
                        onMetadataReady(totalDurMs)
                        if (uris.isNotEmpty()) {
                            player.playCleanQueue(uris, durations) {
                                if (token == cleanPlayGeneration.get()) {
                                    onEpisodeFinished()
                                }
                            }
                        } else {
                            onEpisodeFinished()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    GTRadioLogger.log("Gen2RawRadioStation: Error materializing talk episode '$audioKey'", e)
                }
                withContext(Dispatchers.Main.immediate) {
                    if (token == cleanPlayGeneration.get()) {
                        onEpisodeFinished()
                    }
                }
            }
        }
    }

    override fun stopTalkEpisodePlayback() {
        stopCleanTrackPlayback()
    }

    override var newsReportsEnabled: Boolean = false
    override var onMetadataChanged: ((MediaMetadata) -> Unit)? = null

    override var weatherChatterEnabled: Boolean
        get() = _weatherChatterEnabled
        set(enabled) {
            if (enabled != _weatherChatterEnabled) {
                _weatherChatterEnabled = enabled
                director.onAtmospherePreferencesChanged(enabled)
            }
        }

    override var stationName: String = stationMeta.stationName
    private val stationTitle: String = (mediaItem.mediaMetadata.title ?: stationMeta.stationName).toString()
    private val groupTitle: String = (mediaItem.mediaMetadata.subtitle ?: "GTA San Andreas").toString()
    private val stationLogo: Bitmap? by lazy { mediaItem.mediaMetadata.artworkUri?.let { DynamicThemeManager.getCachedBitmap(it, 512) ?: DynamicThemeManager.loadBitmap(context, it, 512) } }
    private val isWctr: Boolean = stationMeta.streamCode == "TK" || stationTitle.uppercase().contains("WCTR")
    private val mainHandler = Handler(Looper.getMainLooper())

    private var _currentMetadata: MediaMetadata = buildStationMetadata(stationTitle, "", stationLogo)
    override val metadata: MediaMetadata
        get() = _currentMetadata

    private val rng = Random()
    private val director: Gen2BroadcastDirector<Int, Gen2SongGroup>

    private var _playing = false
    private var lastSegment = RadioSegmentType.None
    private var activeListener: Player.Listener? = null
    private var pendingPlannedWeather: WeatherState? = null

    // Real-time radio state tracking
    private var currentSegmentUris: List<Uri> = emptyList()
    private var currentSongGroup: Gen2SongGroup? = null
    private var currentSongMainUri: Uri? = null
    private var currentSongWindowIndices: Set<Int> = emptySet()
    private var currentSongWindowSegmentTypes: List<RadioSegmentType> = emptyList()
    private var lastStoppedTimeMs: Long = 0L
    private var stoppedWindowIndex: Int = 0
    private var stoppedPositionMs: Long = 0L
    private val durationCache = HashMap<Uri, Long>()
    private val episodeRegex = Regex("\\s*(?:-\\s*)?(?:Episode|Teaser)\\s*#?\\d+.*$", RegexOption.IGNORE_CASE)

    init {
        val advertTracks = if (advertsArchive != null) {
            val adMeta = Gen2MetadataRepository.getByStreamCode(context, "ADVERTS")
            val rawAds = (adMeta?.tracks?.keys ?: advertsArchive.getTrackNumbers()).toList()
            Gen2MetadataRepository.filterAdvertsForStation(stationMeta.streamCode, rawAds)
        } else {
            emptyList()
        }

        val directorSongs = stationMeta.songGroups.map { sg ->
            Gen2DirectorSong(
                id = sg.midTrack.toString(),
                mid = sg.midTrack,
                cleanIntro = sg.cleanIntroTrack,
                cleanOutro = sg.cleanOutroTrack,
                djIntros = sg.djIntroTracks,
                djOutros = sg.djOutroTracks,
                meta = sg
            )
        }
        val talkLadders = if (isWctr) {
            Gen2MetadataRepository.buildTalkShowLadder(stationMeta).map { ladder ->
                Gen2DirectorTalkShow(
                    showTitle = ladder.showTitle,
                    episodes = ladder.episodes.map { sg ->
                        Gen2DirectorSong(
                            id = sg.midTrack.toString(),
                            mid = sg.midTrack,
                            cleanIntro = sg.cleanIntroTrack,
                            cleanOutro = sg.cleanOutroTrack,
                            djIntros = sg.djIntroTracks,
                            djOutros = sg.djOutroTracks,
                            meta = sg
                        )
                    }
                )
            }
        } else {
            emptyList()
        }

        val pools = Gen2DirectorPools(
            stationName = stationTitle,
            isTalkStation = isWctr,
            idents = stationMeta.idTracks,
            adverts = advertTracks,
            djBanterAndCallers = stationMeta.djOtherTracks + stationMeta.djCallerTracks,
            djMorning = stationMeta.djMorningTracks,
            djEvening = stationMeta.djEveningTracks,
            djNight = stationMeta.djNightTracks,
            djWeatherSun = stationMeta.djWeatherSunTracks,
            djWeatherFog = stationMeta.djWeatherFogTracks,
            djWeatherRain = stationMeta.djWeatherRainTracks,
            djWeatherStorm = stationMeta.djWeatherStormTracks,
            djWeatherAll = stationMeta.djWeatherTracks,
            songs = directorSongs,
            talkShows = talkLadders
        )
        director = Gen2BroadcastDirector(context, engineMode, pools, rng)
    }

    private fun isMetadataEnabled(): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return prefs.getBoolean("show_song_metadata_enabled", true)
    }

    private fun isAlbumArtEnabled(): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return prefs.getBoolean("download_album_art_enabled", true)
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

    private fun setStationOnlyMetadata() {
        _currentMetadata = buildStationMetadata(stationTitle, "", stationLogo)
        onMetadataChanged?.invoke(_currentMetadata)
    }

    private fun resolveWctrHost(cleanShowTitle: String, rawTitle: String): String {
        val upper = cleanShowTitle.uppercase()
        return when {
            upper.contains("AREA 53") -> "Marvin Trill"
            upper.contains("ENTERTAINING AMERICA") -> {
                if (rawTitle.uppercase().contains("EPISODE #1") || rawTitle.uppercase().contains("EPISODE 1")) "Billy Dexter" else "Lazlow"
            }
            upper.contains("GARDENING WITH MAURICE") -> "Maurice"
            upper.contains("I SAY") -> "Peyton Phillips & Mary Phillips"
            upper.contains("LONELY HEARTS") -> "Christy MacDonald"
            upper.contains("TIGHT END ZONE") -> "Derrick Thackery"
            upper.contains("WILD TRAVELER") -> "James Pedeaston"
            else -> ""
        }
    }

    private fun applySongMetadata(song: Gen2SongGroup) {
        if (!isMetadataEnabled()) {
            setStationOnlyMetadata()
            return
        }

        if (isWctr) {
            val cleanShow = if (song.cleanTitle.contains("News", ignoreCase = true)) {
                "WCTR News"
            } else {
                episodeRegex.replace(song.cleanTitle, "").trim().ifBlank { song.cleanTitle }
            }
            if (cleanShow.uppercase().contains("NEWS")) {
                _currentMetadata = buildStationMetadata("WCTR News", stationTitle, stationLogo, isSongOrShow = true, cleanArtist = stationTitle, cleanAlbum = "")
            } else {
                val rawMidTitle = stationMeta.tracks[song.midTrack]?.rawTitle ?: song.cleanTitle
                val host = resolveWctrHost(cleanShow, rawMidTitle)
                val subtitle = if (host.isNotBlank()) "$host • $stationTitle" else stationTitle
                _currentMetadata = buildStationMetadata(cleanShow, subtitle, stationLogo, isSongOrShow = true, cleanArtist = host.ifBlank { stationTitle }, cleanAlbum = "")
            }
            onMetadataChanged?.invoke(_currentMetadata)
            return
        }

        var art: Bitmap? = stationLogo
        if (isAlbumArtEnabled()) {
            val cached = Gen2MetadataRepository.getCachedAlbumArt(context, song.artist, song.cleanTitle)
            if (cached != null) {
                art = cached
            } else {
                Gen2MetadataRepository.fetchEraAccurateArtAsync(context, song.artist, song.cleanTitle) {
                    mainHandler.post {
                        if (_playing && lastSegment == RadioSegmentType.Song && currentSongGroup == song) {
                            val newArt = Gen2MetadataRepository.getCachedAlbumArt(context, song.artist, song.cleanTitle) ?: stationLogo
                            val sub = buildSongSubtitle(song)
                            val alb = Gen2MetadataRepository.getCachedAlbumName(context, song.artist, song.cleanTitle) ?: ""
                            _currentMetadata = buildStationMetadata(song.cleanTitle, sub, newArt, isSongOrShow = true, cleanArtist = song.artist, cleanAlbum = alb)
                            onMetadataChanged?.invoke(_currentMetadata)
                        }
                    }
                }
            }
        }

        val subtitle = buildSongSubtitle(song)
        val eraAlbum = Gen2MetadataRepository.getCachedAlbumName(context, song.artist, song.cleanTitle) ?: ""
        _currentMetadata = buildStationMetadata(song.cleanTitle, subtitle, art, isSongOrShow = true, cleanArtist = song.artist, cleanAlbum = eraAlbum)
        onMetadataChanged?.invoke(_currentMetadata)
    }

    private fun buildSongSubtitle(song: Gen2SongGroup): String {
        val eraAlbum = Gen2MetadataRepository.getCachedAlbumName(context, song.artist, song.cleanTitle)
        return if (!eraAlbum.isNullOrBlank()) {
            "${song.artist} • $eraAlbum"
        } else {
            "${song.artist} • $stationTitle"
        }
    }

    private var isStationActive = false

    private fun updateMetadataForWindowIndex(winIdx: Int) {
        val effectiveSeg = if (lastSegment == RadioSegmentType.Song && currentSongGroup != null) {
            currentSongWindowSegmentTypes.getOrNull(winIdx)
                ?: if (currentSongMainUri == null || currentSegmentUris.getOrNull(winIdx) == currentSongMainUri) {
                    if (isWctr && currentSongGroup?.cleanTitle?.contains("News", ignoreCase = true) == true) {
                        RadioSegmentType.NewsReport
                    } else {
                        RadioSegmentType.Song
                    }
                } else {
                    RadioSegmentType.DJChatter
                }
        } else {
            lastSegment
        }
        RadioTelemetryBridge.updateDjDucking(false)
        RadioTelemetryBridge.updatePlannedWeather(if (effectiveSeg == RadioSegmentType.WeatherReport) pendingPlannedWeather else null)
        RadioTelemetryBridge.updateBroadcastState(
            era = SeriesEra.GEN2,
            segmentType = effectiveSeg,
            cueType = null,
            isTalkStation = isWctr,
            activeStationId = mediaId
        )

        if (lastSegment == RadioSegmentType.Song && currentSongGroup != null) {
            if (winIdx in currentSongWindowIndices) {
                applySongMetadata(currentSongGroup!!)
            } else {
                setStationOnlyMetadata()
            }
        } else {
            setStationOnlyMetadata()
        }
    }

    private fun refreshCurrentSegmentMetadata() {
        updateMetadataForWindowIndex(player.exoPlayer.currentMediaItemIndex)
    }

    private fun getFileDurationMs(uri: Uri): Long {
        durationCache[uri]?.let { return it }
        val dur = readAudioDurationMs(context, uri).takeIf { it > 0L } ?: 30_000L
        durationCache[uri] = dur
        return dur
    }

    private data class PreparedGen2Playback(
        val uris: List<Uri>,
        val startWindowIndex: Int,
        val startPositionMs: Long,
        val concatSource: ConcatenatingMediaSource
    )

    override fun cancelSeamlessPrepare() {
        playGeneration.incrementAndGet()
        seamlessPrepareJob?.cancel()
        seamlessPrepareJob = null
    }

    override fun prepareForSeamlessTakeOver(
        onReady: (commit: () -> Unit) -> Unit,
        onFailed: () -> Unit
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { prepareForSeamlessTakeOver(onReady, onFailed) }
            return
        }
        val prepGen = playGeneration.incrementAndGet()
        seamlessPrepareJob?.cancel()
        seamlessPrepareJob = stationScope.launch(StationDispatchers.ioDispatcher) {
            try {
                if (playGeneration.get() != prepGen || !isActive) return@launch
                val resolved = if (lastStoppedTimeMs > 0L && currentSegmentUris.isNotEmpty() && currentSegmentUris.all { u -> u.path?.let { File(it).exists() } == true }) {
                    val rawElapsedMs = (System.currentTimeMillis() - lastStoppedTimeMs).coerceAtLeast(0L)
                    if (director.shouldResetForTimeAway(rawElapsedMs)) {
                        val coldSeg = pickColdStartSegment()
                        stoppedWindowIndex = 0
                        stoppedPositionMs = 0L
                        resolveStartPlaybackArgs(computeColdStartOffsetMs(coldSeg)) { playGeneration.get() == prepGen && isActive }
                    } else {
                        resolveStartPlaybackArgs(director.effectiveResumeElapsedMs(rawElapsedMs)) { playGeneration.get() == prepGen && isActive }
                    }
                } else {
                    val coldSeg = pickColdStartSegment()
                    stoppedWindowIndex = 0
                    stoppedPositionMs = 0L
                    resolveStartPlaybackArgs(computeColdStartOffsetMs(coldSeg)) { playGeneration.get() == prepGen && isActive }
                }
                if (playGeneration.get() != prepGen || !isActive) return@launch
                if (resolved == null || resolved.first.isEmpty()) {
                    withContext(Dispatchers.Main.immediate) {
                        if (playGeneration.get() == prepGen) {
                            seamlessPrepareJob = null
                            onFailed()
                        }
                    }
                    return@launch
                }
                val concatSource = buildConcatSource(resolved.first)
                val prepared = PreparedGen2Playback(resolved.first, resolved.second, resolved.third, concatSource)
                withContext(Dispatchers.Main.immediate) {
                    if (playGeneration.get() != prepGen) return@withContext
                    seamlessPrepareJob = null
                    onReady {
                        if (playGeneration.get() != prepGen) return@onReady
                        val commitGen = playGeneration.incrementAndGet()
                        GTRadioLogger.log("Gen2RawRadioStation[$stationTitle]: seamless commit() (gen=$commitGen)")
                        isStationActive = true
                        _playing = true
                        player.radioPlaybackState = GTRadioPlayer.RadioState.PLAYING
                        player.repeatMode = Player.REPEAT_MODE_OFF
                        player.playWhenReady = false
                        commitPlaybackOnMain(
                            uris = prepared.uris,
                            startWindowIndex = prepared.startWindowIndex,
                            startPositionMs = prepared.startPositionMs,
                            expectedGen = commitGen,
                            preBuiltSource = prepared.concatSource
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                GTRadioLogger.e("Gen2RawRadioStation[$stationTitle]: seamless prepare error", t)
                withContext(Dispatchers.Main.immediate) {
                    if (playGeneration.get() == prepGen) {
                        seamlessPrepareJob = null
                        onFailed()
                    }
                }
            }
        }
    }

    override fun stop() {
        val gen = playGeneration.incrementAndGet()
        GTRadioLogger.log("Gen2RawRadioStation[$stationTitle]: stop() called (gen=$gen)")
        seamlessPrepareJob?.cancel()
        seamlessPrepareJob = null
        activeDecodeJob?.cancel()
        activeDecodeJob = null
        activeCleanJob?.cancel()
        activeCleanJob = null
        if (!isStationActive) return
        isStationActive = false
        _playing = false
        RadioTelemetryBridge.updateDjDucking(false)
        lastStoppedTimeMs = System.currentTimeMillis()
        stoppedWindowIndex = player.exoPlayer.currentMediaItemIndex.coerceAtLeast(0)
        stoppedPositionMs = player.exoPlayer.currentPosition.coerceAtLeast(0L)
        if (activeListener != null) {
            player.exoPlayer.removeListener(activeListener!!)
            activeListener = null
        }
        player.stopInternal()
    }

    override fun release() {
        stop()
        stationScope.cancel()
    }

    override fun play() {
        seamlessPrepareJob?.cancel()
        seamlessPrepareJob = null
        val currentGen = playGeneration.incrementAndGet()
        GTRadioLogger.log("Gen2RawRadioStation[$stationTitle]: play() called (gen=$currentGen)")
        RadioTelemetryBridge.updateDjDucking(false)
        isStationActive = true
        _playing = true
        player.radioPlaybackState = GTRadioPlayer.RadioState.PLAYING
        player.repeatMode = Player.REPEAT_MODE_OFF
        player.playWhenReady = false

        activeDecodeJob?.cancel()
        activeDecodeJob = stationScope.launch(StationDispatchers.ioDispatcher) {
            if (!_playing || playGeneration.get() != currentGen) return@launch
            if (lastStoppedTimeMs > 0L && currentSegmentUris.isNotEmpty() && currentSegmentUris.all { u -> u.path?.let { File(it).exists() } == true }) {
                val rawElapsedMs = (System.currentTimeMillis() - lastStoppedTimeMs).coerceAtLeast(0L)
                if (director.shouldResetForTimeAway(rawElapsedMs)) {
                    val coldSeg = pickColdStartSegment()
                    stoppedWindowIndex = 0
                    stoppedPositionMs = 0L
                    resumeFromRealTime(computeColdStartOffsetMs(coldSeg), currentGen)
                } else {
                    resumeFromRealTime(director.effectiveResumeElapsedMs(rawElapsedMs), currentGen)
                }
            } else {
                val coldSeg = pickColdStartSegment()
                stoppedWindowIndex = 0
                stoppedPositionMs = 0L
                resumeFromRealTime(computeColdStartOffsetMs(coldSeg), currentGen)
            }
        }
    }

    private fun resolveStartPlaybackArgs(
        rawElapsedMs: Long,
        isValid: () -> Boolean
    ): Triple<List<Uri>, Int, Long>? {
        var remainingMs = rawElapsedMs
        for (u in currentSegmentUris) {
            getFileDurationMs(u)
        }
        var winIdx = stoppedWindowIndex.coerceIn(0, (currentSegmentUris.size - 1).coerceAtLeast(0))
        var posMs = stoppedPositionMs.coerceAtLeast(0L)

        var safety = 0
        while (safety < 40 && currentSegmentUris.isNotEmpty()) {
            safety++
            for (i in winIdx until currentSegmentUris.size) {
                val uri = currentSegmentUris[i]
                val durMs = getFileDurationMs(uri)
                val timeLeftMs = (durMs - posMs).coerceAtLeast(0L)
                if (remainingMs < timeLeftMs) {
                    if (!isValid()) return null
                    return Triple(currentSegmentUris, i, posMs + remainingMs)
                } else {
                    remainingMs -= timeLeftMs
                    posMs = 0L
                }
            }
            pickNextSegment()
            winIdx = 0
            posMs = 0L
            for (u in currentSegmentUris) {
                getFileDurationMs(u)
            }
        }

        if (currentSegmentUris.isNotEmpty() && isValid()) {
            return Triple(currentSegmentUris, 0, 0L)
        }
        return null
    }

    private fun resumeFromRealTime(rawElapsedMs: Long, expectedGen: Int) {
        val resolved = resolveStartPlaybackArgs(rawElapsedMs) { _playing && playGeneration.get() == expectedGen }
            ?: return
        startPlayback(resolved.first, resolved.second, resolved.third, expectedGen)
    }

    private fun playNext() {
        val currentGen = playGeneration.get()
        if (!_playing) return
        activeDecodeJob?.cancel()
        activeDecodeJob = stationScope.launch(StationDispatchers.ioDispatcher) {
            if (!_playing || playGeneration.get() != currentGen) return@launch
            pickNextSegment()
            if (currentSegmentUris.isNotEmpty()) {
                if (!_playing || playGeneration.get() != currentGen) return@launch
                startPlayback(currentSegmentUris, 0, 0L, currentGen)
            }
        }
    }

    private fun computeColdStartOffsetMs(coldSeg: Gen2PlannedSegment<Int, Gen2SongGroup>?): Long {
        if (coldSeg is Gen2PlannedSegment.SongSegment && coldSeg.isMidDropIn) {
            val midUri = currentSongMainUri
            if (midUri != null) {
                val midDur = getFileDurationMs(midUri)
                if (midDur > 20_000L) {
                    val maxSeek = minOf(300_000L, (midDur - 15_000L).coerceAtLeast(10_000L))
                    return rng.nextInt(maxSeek.toInt()).toLong()
                }
            }
        }
        return rng.nextInt(45_000).toLong()
    }

    private fun pickColdStartSegment(): Gen2PlannedSegment<Int, Gen2SongGroup>? {
        var attempts = 0
        while (attempts < 15) {
            attempts++
            val seg = if (attempts == 1) {
                director.planColdStart(adsEnabled, weatherChatterEnabled)
            } else {
                director.planNextSegment(adsEnabled, weatherChatterEnabled)
            } ?: continue
            if (applyPlannedSegment(seg)) return seg
        }
        return null
    }

    private fun pickNextSegment() {
        var attempts = 0
        while (attempts < 15) {
            attempts++
            val seg = director.planNextSegment(adsEnabled, weatherChatterEnabled) ?: continue
            if (applyPlannedSegment(seg)) return
        }
    }

    private fun applyPlannedSegment(seg: Gen2PlannedSegment<Int, Gen2SongGroup>): Boolean {
        return when (seg) {
            is Gen2PlannedSegment.SingleClipSegment -> {
                val archive = if (seg.segmentType == RadioSegmentType.Commercial) advertsArchive else stationArchive
                if (archive == null) return false
                val uris = seg.clips.mapNotNull { archive.materializeTrackUri(it) }
                if (uris.isEmpty()) return false
                lastSegment = seg.segmentType
                pendingPlannedWeather = seg.plannedWeather
                currentSongGroup = null
                currentSongMainUri = null
                currentSongWindowIndices = emptySet()
                currentSongWindowSegmentTypes = emptyList()
                currentSegmentUris = uris
                true
            }
            is Gen2PlannedSegment.SongSegment -> {
                val mainUri = stationArchive.materializeTrackUri(seg.mid) ?: return false
                val mainSegType = if (isWctr && seg.song.meta.cleanTitle.contains("News", ignoreCase = true)) {
                    RadioSegmentType.NewsReport
                } else {
                    RadioSegmentType.Song
                }
                val list = ArrayList<Uri>(3)
                val segTypes = ArrayList<RadioSegmentType>(3)
                if (!seg.isOutroOnlyDropIn) {
                    seg.intro?.let { tr ->
                        stationArchive.materializeTrackUri(tr)?.let {
                            list.add(it)
                            segTypes.add(if (seg.isDjIntro) RadioSegmentType.DJChatter else mainSegType)
                        }
                    }
                    list.add(mainUri)
                    segTypes.add(mainSegType)
                }
                seg.outro?.let { tr ->
                    stationArchive.materializeTrackUri(tr)?.let {
                        list.add(it)
                        segTypes.add(if (seg.isDjOutro) RadioSegmentType.DJChatter else mainSegType)
                    }
                }
                if (list.isEmpty()) {
                    list.add(mainUri)
                    segTypes.add(mainSegType)
                }
                lastSegment = RadioSegmentType.Song
                pendingPlannedWeather = null
                currentSongGroup = seg.song.meta
                currentSongMainUri = mainUri
                currentSegmentUris = list
                currentSongWindowIndices = list.indices.toSet()
                currentSongWindowSegmentTypes = segTypes
                true
            }
        }
    }

    private fun buildConcatSource(uris: List<Uri>): ConcatenatingMediaSource {
        val factory = ProgressiveMediaSource.Factory(
            DefaultDataSourceFactory(context, Util.getUserAgent(context, context.packageName))
        )
        val concatSource = ConcatenatingMediaSource(true)
        for (u in uris) {
            concatSource.addMediaSource(factory.createMediaSource(MediaItem.fromUri(u)))
        }
        return concatSource
    }

    private fun startPlayback(uris: List<Uri>, startWindowIndex: Int, startPositionMs: Long, expectedGen: Int = playGeneration.get()) {
        val commitBlock = {
            commitPlaybackOnMain(uris, startWindowIndex, startPositionMs, expectedGen, preBuiltSource = null)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            commitBlock()
        } else {
            mainHandler.post(commitBlock)
        }
    }

    private fun commitPlaybackOnMain(
        uris: List<Uri>,
        startWindowIndex: Int,
        startPositionMs: Long,
        expectedGen: Int,
        preBuiltSource: ConcatenatingMediaSource?
    ) {
        if (!_playing || playGeneration.get() != expectedGen) return

        if (activeListener != null) {
            player.exoPlayer.removeListener(activeListener!!)
            activeListener = null
        }

        val concatSource = preBuiltSource ?: buildConcatSource(uris)
        player.setMediaSource(concatSource)
        if (startWindowIndex > 0 || startPositionMs > 0L) {
            player.exoPlayer.seekTo(startWindowIndex, startPositionMs)
        }
        updateMetadataForWindowIndex(startWindowIndex)

        activeListener = object : Player.Listener {
            private var alreadyHandled = false
            override fun onPlaybackStateChanged(state: Int) {
                if (!alreadyHandled && state == Player.STATE_ENDED) {
                    alreadyHandled = true
                    player.exoPlayer.removeListener(this)
                    if (_playing && playGeneration.get() == expectedGen) {
                        playNext()
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val curIdx = player.exoPlayer.currentMediaItemIndex
                updateMetadataForWindowIndex(curIdx)
            }

            override fun onPlayerError(error: PlaybackException) {
                GTRadioLogger.log("Gen2RawRadioStation[$stationTitle]: ExoPlayer error on track: ${error.message}", error)
                if (!alreadyHandled && _playing && playGeneration.get() == expectedGen) {
                    alreadyHandled = true
                    player.exoPlayer.removeListener(this)
                    mainHandler.post {
                        if (_playing && playGeneration.get() == expectedGen) {
                            playNext()
                        }
                    }
                }
            }
        }
        player.exoPlayer.addListener(activeListener!!)
        if (!_playing || playGeneration.get() != expectedGen) return
        player.prepare()
        player.playInternal()
    }
}
