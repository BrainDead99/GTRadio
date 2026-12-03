package com.sc.gtradio.media.gen2
import com.sc.gtradio.media.core.*


import com.sc.gtradio.media.*
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DefaultDataSourceFactory
import androidx.media3.exoplayer.source.ConcatenatingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.preference.PreferenceManager
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.FileUtils.listSimpleFiles
import com.sc.gtradio.common.GTRadioLogger
import kotlinx.coroutines.*
import java.util.*

@UnstableApi class Gen2RadioStation(
    override val stationGroupId: String,
    override val mediaId: String,
    override val mediaItem: MediaItem,
    baseStationFolderDoc: DocumentFile,
    advertsFolderDoc: DocumentFile,
    private val player: GTRadioPlayer,
    private val context: Context,
    override var adsEnabled: Boolean,
    private var _weatherChatterEnabled: Boolean,
    val engineMode: Gen2BroadcastEngineMode = Gen2BroadcastEngineMode.ENHANCED_RDHQ_HYBRID
) : RadioStation, TracklistCapableStation, TalkTracklistCapableStation {

    private val allSongs = ArrayList<Song>()
    private val cleanPlayGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val stationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var activeCleanJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())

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

    private val stationTitle: String = (mediaItem.mediaMetadata.title ?: "").toString()
    private val groupTitle: String = (mediaItem.mediaMetadata.subtitle ?: "").toString()
    private val stationLogo: Bitmap? by lazy { mediaItem.mediaMetadata.artworkUri?.let { DynamicThemeManager.getCachedBitmap(it, 512) ?: DynamicThemeManager.loadBitmap(context, it, 512) } }
    private val isWctr: Boolean = stationTitle.uppercase().contains("WCTR")

    private var _currentMetadata: MediaMetadata = buildStationMetadata(
        trackTitle = stationTitle,
        trackSubtitle = "",
        art = stationLogo
    )

    override val metadata: MediaMetadata
        get() = _currentMetadata

    override var stationName: String = ""

    private var announcerUris: List<Uri> = emptyList()
    private var advertUris: List<Uri> = emptyList()
    private var djMorningFiles: Array<Uri> = emptyArray()
    private var djEveningFiles: Array<Uri> = emptyArray()
    private var djNightFiles: Array<Uri> = emptyArray()
    private var djOtherFiles: Array<Uri> = emptyArray()
    private var djWeatherFogFiles: Array<Uri> = emptyArray()
    private var djWeatherRainFiles: Array<Uri> = emptyArray()
    private var djWeatherSunFiles: Array<Uri> = emptyArray()
    private var djWeatherStormFiles: Array<Uri> = emptyArray()

    private val rng = Random()
    private val director: Gen2BroadcastDirector<Uri, Song>

    private var _playing = false
    private var lastSegment = RadioSegmentType.None
    private var activeListener: Player.Listener? = null
    private var pendingPlannedWeather: WeatherState? = null

    // Real-time radio state tracking
    private var currentSegmentUris: List<Uri> = emptyList()
    private var currentSongMainUri: Uri? = null
    private var currentSongFolderName: String = ""
    private var currentSongWindowIndices: Set<Int> = emptySet()
    private var currentSongWindowSegmentTypes: List<RadioSegmentType> = emptyList()
    private var lastStoppedTimeMs: Long = 0L
    private var stoppedWindowIndex: Int = 0
    private var stoppedPositionMs: Long = 0L
    private val durationCache = HashMap<Uri, Long>()

    private val suffixRegex = Regex("\\s*\\((?:Mid|Intro(?:\\s*DJ\\s*#?\\d+)?|Outro(?:\\s*DJ\\s*#?\\d+)?)\\)\\s*$", RegexOption.IGNORE_CASE)
    private val episodeRegex = Regex("\\s*(?:-\\s*)?(?:Episode|Teaser)\\s*#?\\d+.*$", RegexOption.IGNORE_CASE)
    private val talkOrderRegex = Regex("(Teaser|Episode)(?:\\s*#?(\\d+))?", RegexOption.IGNORE_CASE)
    private val stationSuffixRegex = Regex("\\s*\\([^)]*\\)\\s*$")

    init {
        stationName = baseStationFolderDoc.name ?: ""
        val subDirs = baseStationFolderDoc.listFiles().filter { x -> x.isDirectory }
        for (subDir in subDirs) {
            when (subDir.name?.uppercase()) {
                "ANNOUNCER", "IDS" -> setupAnnouncerFiles(subDir)
                "DJ CHATTER" -> setupDJFiles(subDir)
                "SONGS" -> setupSongs(subDir)
            }
        }
        setupAdvertFiles(advertsFolderDoc)
        director = buildDirector()
    }

    private fun getFileDurationMs(uri: Uri): Long {
        durationCache[uri]?.let { return it }
        val dur = readAudioDurationMs(context, uri).takeIf { it > 0L } ?: 30_000L
        durationCache[uri] = dur
        return dur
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
        _currentMetadata = buildStationMetadata(
            trackTitle = stationTitle,
            trackSubtitle = "",
            art = stationLogo
        )
        onMetadataChanged?.invoke(_currentMetadata)
    }

    private fun resolveWctrHost(cleanShowTitle: String, rawTitle: String, rawArtist: String?): String {
        val upper = cleanShowTitle.uppercase()
        return when {
            upper.contains("AREA 53") -> "Marvin Trill"
            upper.contains("ENTERTAINING AMERICA") -> {
                if (rawTitle.uppercase().contains("EPISODE #1") || rawTitle.uppercase().contains("EPISODE 1")) {
                    "Billy Dexter"
                } else {
                    "Lazlow"
                }
            }
            upper.contains("GARDENING WITH MAURICE") -> "Maurice"
            upper.contains("I SAY") -> "Peyton Phillips & Mary Phillips"
            upper.contains("LONELY HEARTS") -> "Christy MacDonald"
            upper.contains("TIGHT END ZONE") -> "Derrick Thackery"
            upper.contains("WILD TRAVELER") -> "James Pedeaston"
            else -> {
                val cleaned = stationSuffixRegex.replace(rawArtist ?: "", "").trim()
                if (cleaned.isNotBlank() && !cleaned.equals("WCTR Talk Radio", ignoreCase = true)) cleaned else ""
            }
        }
    }

    private fun updateSongMetadataFromUri(uri: Uri, fallbackTitle: String) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (!prefs.getBoolean("show_song_metadata_enabled", true)) {
            setStationOnlyMetadata()
            return
        }
        val allowAlbumArt = prefs.getBoolean("download_album_art_enabled", true)

        var rawTitle = fallbackTitle
        var rawArtist: String? = null
        var rawAlbum = ""
        var art: Bitmap? = stationLogo

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val extractedTitle = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
            val extractedArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
            rawAlbum = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
            val durStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            durStr?.toLongOrNull()?.let { if (it > 0L) durationCache[uri] = it }

            if (!extractedTitle.isNullOrBlank()) {
                rawTitle = extractedTitle
            }
            if (!extractedArtist.isNullOrBlank()) {
                rawArtist = extractedArtist
            }
            if (!isWctr && allowAlbumArt) {
                val picBytes = retriever.embeddedPicture
                if (picBytes != null && picBytes.isNotEmpty()) {
                    art = BitmapFactory.decodeByteArray(picBytes, 0, picBytes.size) ?: stationLogo
                }
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        if (isWctr) {
            val noSeg = suffixRegex.replace(rawTitle, "").trim()
            val cleanShow = if (noSeg.contains("News", ignoreCase = true)) {
                "WCTR News"
            } else {
                episodeRegex.replace(noSeg, "").trim().ifBlank { noSeg }
            }
            if (cleanShow.uppercase().contains("NEWS")) {
                _currentMetadata = buildStationMetadata(
                    trackTitle = "WCTR News",
                    trackSubtitle = stationTitle,
                    art = stationLogo,
                    isSongOrShow = true,
                    cleanArtist = stationTitle,
                    cleanAlbum = ""
                )
            } else {
                val host = resolveWctrHost(cleanShow, rawTitle, rawArtist)
                val subtitle = if (host.isNotBlank()) "$host • $stationTitle" else stationTitle
                _currentMetadata = buildStationMetadata(
                    trackTitle = cleanShow,
                    trackSubtitle = subtitle,
                    art = stationLogo,
                    isSongOrShow = true,
                    cleanArtist = host.ifBlank { stationTitle },
                    cleanAlbum = ""
                )
            }
        } else {
            val cleanTitle = suffixRegex.replace(rawTitle, "").trim()
            val artistStr = rawArtist ?: ""
            val cachedAlb = Gen2MetadataRepository.getCachedAlbumName(context, artistStr, cleanTitle)
            val finalAlbum = if (!cachedAlb.isNullOrBlank()) cachedAlb else if (!rawAlbum.startsWith("GTA", ignoreCase = true)) rawAlbum else ""
            val subtitle = if (artistStr.isNotBlank()) "$artistStr • $stationTitle" else stationTitle
            _currentMetadata = buildStationMetadata(
                trackTitle = cleanTitle,
                trackSubtitle = subtitle,
                art = art,
                isSongOrShow = true,
                cleanArtist = artistStr,
                cleanAlbum = finalAlbum
            )
        }
        onMetadataChanged?.invoke(_currentMetadata)
    }

    private var isStationActive = false

    private fun updateMetadataForWindowIndex(winIdx: Int) {
        val effectiveSeg = if (lastSegment == RadioSegmentType.Song && currentSongMainUri != null) {
            currentSongWindowSegmentTypes.getOrNull(winIdx)
                ?: if (currentSegmentUris.getOrNull(winIdx) == currentSongMainUri) {
                    if (isWctr && currentSongFolderName.contains("News", ignoreCase = true)) {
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

        if (lastSegment == RadioSegmentType.Song && currentSongMainUri != null) {
            if (winIdx in currentSongWindowIndices) {
                updateSongMetadataFromUri(currentSongMainUri!!, currentSongFolderName)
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

    private fun setupAnnouncerFiles(folder: DocumentFile) {
        announcerUris = folder.listFiles().map { x -> x.uri }
    }

    private fun setupAdvertFiles(folder: DocumentFile) {
        advertUris = folder.listFiles().map { x -> x.uri }
    }

    private fun setupDJFiles(folder: DocumentFile) {
        val djFolders = folder.listFiles()
        djMorningFiles = (djFolders.firstOrNull { x -> x.name?.uppercase() == "MORNING" }?.listFiles() ?: emptyArray()).map { x -> x.uri }.toTypedArray()
        djEveningFiles = (djFolders.firstOrNull { x -> x.name?.uppercase() == "EVENING" }?.listFiles() ?: emptyArray()).map { x -> x.uri }.toTypedArray()
        djNightFiles = (djFolders.firstOrNull { x -> x.name?.uppercase() == "NIGHT" }?.listFiles() ?: emptyArray()).map { x -> x.uri }.toTypedArray()
        djOtherFiles = (djFolders.firstOrNull { x -> x.name?.uppercase() == "OTHER" }?.listFiles() ?: emptyArray()).map { x -> x.uri }.toTypedArray()

        val weatherFolder = folder.listFiles().firstOrNull { x -> x.name?.uppercase() == "WEATHER" }
        val weatherFolders = weatherFolder?.listFiles()
        if (weatherFolder != null && weatherFolders?.isNotEmpty() == true) {
            djWeatherFogFiles = (weatherFolders.firstOrNull { x -> x.name?.uppercase() == "FOG" }?.listFiles() ?: emptyArray()).map { x -> x.uri }.toTypedArray()
            djWeatherRainFiles = (weatherFolders.firstOrNull { x -> x.name?.uppercase() == "RAIN" }?.listFiles() ?: emptyArray()).map { x -> x.uri }.toTypedArray()
            djWeatherSunFiles = (weatherFolders.firstOrNull { x -> x.name?.uppercase() == "SUN" }?.listFiles() ?: emptyArray()).map { x -> x.uri }.toTypedArray()
            djWeatherStormFiles = (weatherFolders.firstOrNull { x -> x.name?.uppercase() == "STORM" }?.listFiles() ?: emptyArray()).map { x -> x.uri }.toTypedArray()
        }
    }

    private fun setupSongs(folder: DocumentFile) {
        val songs = folder.listFiles().map { x -> Song(x) }
        allSongs.clear()
        allSongs.addAll(songs)
    }

    private fun buildDirector(): Gen2BroadcastDirector<Uri, Song> {
        val directorSongs = allSongs.mapNotNull { song ->
            val mid = song.mainSongUri ?: return@mapNotNull null
            Gen2DirectorSong(
                id = song.folderName,
                mid = mid,
                cleanIntro = song.mainIntroUri,
                cleanOutro = song.mainOutroUri,
                djIntros = song.djIntroUris.toList(),
                djOutros = song.djOutroUris.toList(),
                meta = song
            )
        }
        val talkLadders = if (isWctr) {
            val grouped = LinkedHashMap<String, MutableList<Gen2DirectorSong<Uri, Song>>>()
            for (ds in directorSongs) {
                val baseShow = if (ds.meta.folderName.contains("News", ignoreCase = true)) {
                    "News"
                } else {
                    episodeRegex.replace(ds.meta.folderName, "").trim().ifBlank { ds.meta.folderName }
                }
                grouped.getOrPut(baseShow) { ArrayList() }.add(ds)
            }
            grouped.entries.map { (showTitle, eps) ->
                val sorted = eps.sortedWith(
                    compareBy<Gen2DirectorSong<Uri, Song>>(
                        { ds ->
                            val m = talkOrderRegex.find(ds.meta.folderName)
                            if (m?.groupValues?.get(1)?.equals("Teaser", ignoreCase = true) == true) 0 else 1
                        },
                        { ds ->
                            val m = talkOrderRegex.find(ds.meta.folderName)
                            m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0
                        },
                        { it.meta.folderName }
                    )
                )
                Gen2DirectorTalkShow(showTitle = showTitle, episodes = sorted)
            }
        } else {
            emptyList()
        }

        val allWeather = ArrayList<Uri>().apply {
            addAll(djWeatherFogFiles)
            addAll(djWeatherStormFiles)
            addAll(djWeatherRainFiles)
            addAll(djWeatherSunFiles)
        }
        val pools = Gen2DirectorPools(
            stationName = stationTitle,
            isTalkStation = isWctr,
            idents = announcerUris,
            adverts = advertUris,
            djBanterAndCallers = djOtherFiles.toList(),
            djMorning = djMorningFiles.toList(),
            djEvening = djEveningFiles.toList(),
            djNight = djNightFiles.toList(),
            djWeatherSun = djWeatherSunFiles.toList(),
            djWeatherFog = djWeatherFogFiles.toList(),
            djWeatherRain = djWeatherRainFiles.toList(),
            djWeatherStorm = djWeatherStormFiles.toList(),
            djWeatherAll = allWeather,
            songs = directorSongs,
            talkShows = talkLadders
        )
        return Gen2BroadcastDirector(context, engineMode, pools, rng)
    }

    override fun stop() {
        GTRadioLogger.log("Gen2RadioStation[$stationTitle]: stop() called")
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
        RadioTelemetryBridge.updateDjDucking(false)
        isStationActive = true
        _playing = true
        player.radioPlaybackState = GTRadioPlayer.RadioState.PLAYING
        player.repeatMode = Player.REPEAT_MODE_OFF
        player.playWhenReady = false

        if (lastStoppedTimeMs > 0L && currentSegmentUris.isNotEmpty()) {
            val rawElapsedMs = (System.currentTimeMillis() - lastStoppedTimeMs).coerceAtLeast(0L)
            if (director.shouldResetForTimeAway(rawElapsedMs)) {
                val coldSeg = pickColdStartSegment()
                stoppedWindowIndex = 0
                stoppedPositionMs = 0L
                resumeFromRealTime(computeColdStartOffsetMs(coldSeg))
            } else {
                resumeFromRealTime(director.effectiveResumeElapsedMs(rawElapsedMs))
            }
        } else {
            val coldSeg = pickColdStartSegment()
            stoppedWindowIndex = 0
            stoppedPositionMs = 0L
            resumeFromRealTime(computeColdStartOffsetMs(coldSeg))
        }
    }

    private fun resumeFromRealTime(rawElapsedMs: Long) {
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
                    val targetPosMs = posMs + remainingMs
                    startPlayback(currentSegmentUris, i, targetPosMs)
                    return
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

        if (currentSegmentUris.isNotEmpty()) {
            startPlayback(currentSegmentUris, 0, 0L)
        }
    }

    private fun playNext() {
        if (!_playing) return
        pickNextSegment()
        if (currentSegmentUris.isNotEmpty()) {
            startPlayback(currentSegmentUris, 0, 0L)
        }
    }

    private fun computeColdStartOffsetMs(coldSeg: Gen2PlannedSegment<Uri, Song>?): Long {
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

    private fun pickColdStartSegment(): Gen2PlannedSegment<Uri, Song>? {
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

    private fun applyPlannedSegment(seg: Gen2PlannedSegment<Uri, Song>): Boolean {
        return when (seg) {
            is Gen2PlannedSegment.SingleClipSegment -> {
                if (seg.clips.isEmpty()) return false
                lastSegment = seg.segmentType
                pendingPlannedWeather = seg.plannedWeather
                currentSongMainUri = null
                currentSongWindowIndices = emptySet()
                currentSongWindowSegmentTypes = emptyList()
                currentSegmentUris = seg.clips
                true
            }
            is Gen2PlannedSegment.SongSegment -> {
                val mainSegType = if (isWctr && seg.song.meta.folderName.contains("News", ignoreCase = true)) {
                    RadioSegmentType.NewsReport
                } else {
                    RadioSegmentType.Song
                }
                val list = ArrayList<Uri>(3)
                val segTypes = ArrayList<RadioSegmentType>(3)
                if (!seg.isOutroOnlyDropIn) {
                    seg.intro?.let {
                        list.add(it)
                        segTypes.add(if (seg.isDjIntro) RadioSegmentType.DJChatter else mainSegType)
                    }
                    list.add(seg.mid)
                    segTypes.add(mainSegType)
                }
                seg.outro?.let {
                    list.add(it)
                    segTypes.add(if (seg.isDjOutro) RadioSegmentType.DJChatter else mainSegType)
                }
                if (list.isEmpty()) {
                    list.add(seg.mid)
                    segTypes.add(mainSegType)
                }
                lastSegment = RadioSegmentType.Song
                pendingPlannedWeather = null
                currentSongMainUri = seg.mid
                currentSongFolderName = seg.song.meta.folderName
                currentSegmentUris = list
                currentSongWindowIndices = list.indices.toSet()
                currentSongWindowSegmentTypes = segTypes
                true
            }
        }
    }

    private fun startPlayback(uris: List<Uri>, startWindowIndex: Int, startPositionMs: Long) {
        if (activeListener != null) {
            player.exoPlayer.removeListener(activeListener!!)
            activeListener = null
        }

        val factory = ProgressiveMediaSource.Factory(
            DefaultDataSourceFactory(context, Util.getUserAgent(context, context.packageName))
        )
        val concatSource = ConcatenatingMediaSource(true)
        for (u in uris) {
            concatSource.addMediaSource(factory.createMediaSource(MediaItem.fromUri(u)))
        }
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
                    playNext()
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val curIdx = player.exoPlayer.currentMediaItemIndex
                updateMetadataForWindowIndex(curIdx)
            }
        }
        player.exoPlayer.addListener(activeListener!!)
        player.prepare()
        player.playInternal()
    }

    override fun supportsTracklist(): Boolean {
        return !isWctr && allSongs.isNotEmpty()
    }

    override fun getCleanTracks(): List<TracklistTrack> {
        if (!supportsTracklist()) return emptyList()
        return allSongs.map { song ->
            TracklistTrack(
                id = song.folderName,
                title = song.cleanTitle,
                artist = song.cleanArtist,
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
        val song = allSongs.find { it.folderName == trackId || it.cleanTitle.equals(trackId, ignoreCase = true) } ?: return
        val token = cleanPlayGeneration.incrementAndGet()

        activeCleanJob?.cancel()
        activeCleanJob = stationScope.launch(StationDispatchers.ioDispatcher) {
            try {
                val album = Gen2MetadataRepository.getCachedAlbumName(context, song.cleanArtist, song.cleanTitle) ?: groupTitle
                withContext(Dispatchers.Main.immediate) {
                    if (token == cleanPlayGeneration.get()) {
                        onMetadataReady(song.cleanTitle, song.cleanArtist, album, 2004)
                    }
                }
                val uris = listOfNotNull(song.mainIntroUri, song.mainSongUri, song.mainOutroUri)
                if (uris.isNotEmpty()) {
                    val durations = uris.map { readAudioDurationMs(context, it) }
                    withContext(Dispatchers.Main.immediate) {
                        if (token == cleanPlayGeneration.get()) {
                            player.playCleanQueue(uris, durations) {
                                if (token == cleanPlayGeneration.get()) {
                                    onTrackFinished()
                                }
                            }
                        }
                    }
                } else {
                    withContext(Dispatchers.Main.immediate) {
                        if (token == cleanPlayGeneration.get()) {
                            onTrackFinished()
                        }
                    }
                }
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    GTRadioLogger.log("Gen2RadioStation: Error playing clean track", e)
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

    override fun supportsTalkTracklist(): Boolean = isWctr && allSongs.isNotEmpty()

    override fun getTalkSeriesKeys(): List<String> = listOf("gen2")

    override fun getTalkStationKey(): String = "tk"

    private fun matchTalkSongForEpisode(showTitle: String, ep: TalkEpisodeInfo): Song? {
        val normShow = showTitle.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        val normEp = ep.episodeTitle.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        return allSongs.find { s ->
            val normFolder = s.folderName.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
            normFolder.contains(normShow) && normFolder.contains(normEp)
        }
    }

    override fun getAvailableTalkEpisodeKeys(): Set<String> {
        if (!supportsTalkTracklist()) return emptySet()
        val shows = TalkShowRepository.getShowsForSeriesAndStation(context, listOf("gen2"), "tk")
        val available = HashSet<String>()
        for (show in shows) {
            for (ep in show.episodes) {
                if (matchTalkSongForEpisode(show.showTitle, ep) != null) {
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
        val shows = TalkShowRepository.getShowsForSeriesAndStation(context, listOf("gen2"), "tk")
        var targetSong: Song? = null
        for (show in shows) {
            val ep = show.episodes.find { it.audioKey == audioKey }
            if (ep != null) {
                targetSong = matchTalkSongForEpisode(show.showTitle, ep)
                break
            }
        }
        val song = targetSong ?: run {
            onEpisodeFinished()
            return
        }
        val token = cleanPlayGeneration.incrementAndGet()
        activeCleanJob?.cancel()
        activeCleanJob = stationScope.launch(StationDispatchers.ioDispatcher) {
            try {
                val uris = listOfNotNull(song.mainIntroUri, song.mainSongUri, song.mainOutroUri)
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
                    GTRadioLogger.log("Gen2RadioStation: Error playing talk episode '$audioKey'", e)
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

    private inner class Song(songFolderDoc: DocumentFile?) {
        val folderName: String = songFolderDoc?.name ?: stationTitle
        val songFiles = songFolderDoc?.listSimpleFiles(context.applicationContext)

        val mainSongUri: Uri? = (songFiles ?: emptyArray()).find { x -> !x.name.uppercase().contains("(INTRO") && !x.name.uppercase().contains("(OUTRO") }?.uri
        val mainIntroUri: Uri? = (songFiles ?: emptyArray()).find { x -> x.name.uppercase().contains("(INTRO)") }?.uri
        val mainOutroUri: Uri? = (songFiles ?: emptyArray()).find { x -> x.name.uppercase().contains("(OUTRO)") }?.uri
        val djIntroUris: Array<Uri> = (songFiles ?: emptyArray()).filter { x -> x.name.uppercase().contains("(INTRO DJ") }.map { x -> x.uri }.toTypedArray()
        val djOutroUris: Array<Uri> = (songFiles ?: emptyArray()).filter { x -> x.name.uppercase().contains("(OUTRO DJ") }.map { x -> x.uri }.toTypedArray()

        val cleanTitle: String by lazy {
            var rawTitle = folderName
            if (mainSongUri != null) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, mainSongUri)
                    val extracted = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    if (!extracted.isNullOrBlank()) rawTitle = extracted
                } catch (_: Exception) {
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }
            }
            suffixRegex.replace(rawTitle, "").trim().ifBlank { folderName }
        }

        val cleanArtist: String by lazy {
            var rawArtist: String? = null
            if (mainSongUri != null) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, mainSongUri)
                    val extracted = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    if (!extracted.isNullOrBlank()) rawArtist = extracted
                } catch (_: Exception) {
                } finally {
                    try { retriever.release() } catch (_: Exception) {}
                }
            }
            rawArtist?.ifBlank { stationTitle } ?: stationTitle
        }
    }
}
