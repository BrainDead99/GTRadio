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
    private var _weatherChatterEnabled: Boolean
) : RadioStation, TracklistCapableStation {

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
                randomizeDJFiles()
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

    private var djMorningFiles: Array<Uri> = emptyArray()
    private var djEveningFiles: Array<Uri> = emptyArray()
    private var djNightFiles: Array<Uri> = emptyArray()
    private var djOtherFiles: Array<Uri> = emptyArray()
    private var djWeatherFogFiles: Array<Uri> = emptyArray()
    private var djWeatherRainFiles: Array<Uri> = emptyArray()
    private var djWeatherSunFiles: Array<Uri> = emptyArray()
    private var djWeatherStormFiles: Array<Uri> = emptyArray()

    private val rng = Random()
    private val advertQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val announcerQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val djTalkQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val timeOfDayQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val weatherSunQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val weatherFogQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val weatherRainQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val weatherStormQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val weatherQueue = RandomizedDualHeadQueue<Uri>(emptyList(), rng)
    private val songQueue = RandomizedDualHeadQueue<Song>(emptyList(), rng)

    private var _playing = false
    private var lastSegment = RadioSegmentType.None
    private var songsSinceLastBreak = 0
    private var consecutiveSongs = 0
    private var interludeChainCount = 0
    private var lastDjSubCategory = -1
    private var activeTodBucket: TimeOfDayBucket? = null
    private var activeListener: Player.Listener? = null
    private var pendingPlannedWeather: WeatherState? = null
    private var lastPickedIsWeather: Boolean = false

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
        randomizeDJFiles()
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
        announcerQueue.reset(folder.listFiles().map { x -> x.uri })
    }

    private fun setupAdvertFiles(folder: DocumentFile) {
        advertQueue.reset(folder.listFiles().map { x -> x.uri })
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
        songQueue.reset(songs)
    }

    private fun randomizeDJFiles() {
        djTalkQueue.reset(djOtherFiles.toList())
        val bucket = BroadcastAtmosphereClock.getTimeOfDay(context, SeriesEra.GEN2)
        activeTodBucket = bucket
        val todList = when (bucket) {
            TimeOfDayBucket.MORNING -> djMorningFiles.toList()
            TimeOfDayBucket.EVENING -> djEveningFiles.toList().ifEmpty { djMorningFiles.toList() }
            TimeOfDayBucket.NIGHT -> djNightFiles.toList().ifEmpty { djEveningFiles.toList() }
            else -> emptyList()
        }
        timeOfDayQueue.reset(todList)

        if (weatherChatterEnabled) {
            weatherSunQueue.reset(djWeatherSunFiles.toList())
            weatherFogQueue.reset(djWeatherFogFiles.toList())
            weatherRainQueue.reset(djWeatherRainFiles.toList())
            weatherStormQueue.reset(djWeatherStormFiles.toList())
            val wList = ArrayList<Uri>()
            wList.addAll(djWeatherFogFiles)
            wList.addAll(djWeatherStormFiles)
            wList.addAll(djWeatherRainFiles)
            wList.addAll(djWeatherSunFiles)
            weatherQueue.reset(wList)
        } else {
            weatherSunQueue.reset(emptyList())
            weatherFogQueue.reset(emptyList())
            weatherRainQueue.reset(emptyList())
            weatherStormQueue.reset(emptyList())
            weatherQueue.reset(emptyList())
        }
    }

    private fun hasAnyWeatherContent(): Boolean {
        return weatherChatterEnabled && (weatherSunQueue.isNotEmpty() || weatherFogQueue.isNotEmpty() ||
                weatherRainQueue.isNotEmpty() || weatherStormQueue.isNotEmpty() || weatherQueue.isNotEmpty())
    }

    private fun hasAnyDjContent(): Boolean {
        return djTalkQueue.isNotEmpty() || timeOfDayQueue.isNotEmpty() || hasAnyWeatherContent()
    }

    private fun pickNextWeatherUri(): Uri? {
        if (!weatherChatterEnabled) return null
        val targetWeather = BroadcastAtmosphereClock.getWeather(context, SeriesEra.GEN2)
        GTRadioLogger.logVerbose("ATMOS") {
            "[ATMOS] Gen2[$stationTitle]: Choosing weather track for condition $targetWeather"
        }
        val chosenQueue = when (targetWeather) {
            WeatherState.SUN -> weatherSunQueue
            WeatherState.FOG -> weatherFogQueue
            WeatherState.RAIN -> weatherRainQueue
            WeatherState.STORM -> weatherStormQueue
            else -> weatherSunQueue
        }
        val picked = if (chosenQueue.isNotEmpty()) {
            chosenQueue.next()
        } else if (weatherQueue.isNotEmpty()) {
            weatherQueue.next()
        } else null
        if (picked != null) {
            pendingPlannedWeather = targetWeather
        }
        return picked
    }

    private fun pickNextDjUri(): Uri? {
        val currentBucket = BroadcastAtmosphereClock.getTimeOfDay(context, SeriesEra.GEN2)
        if (currentBucket != activeTodBucket) {
            randomizeDJFiles()
        }
        val available = ArrayList<Pair<Int, Int>>()
        if (djTalkQueue.isNotEmpty()) available.add(Pair(0, 62))
        if (timeOfDayQueue.isNotEmpty()) available.add(Pair(1, 22))
        if (hasAnyWeatherContent()) available.add(Pair(2, 16))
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

        lastPickedIsWeather = false
        return when (chosenCat) {
            0 -> djTalkQueue.next()
            1 -> timeOfDayQueue.next()
            2 -> {
                val w = pickNextWeatherUri()
                if (w != null) {
                    lastPickedIsWeather = true
                    w
                } else {
                    pendingPlannedWeather = null
                    djTalkQueue.next()
                }
            }
            else -> djTalkQueue.next()
        }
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
            val elapsedMs = (System.currentTimeMillis() - lastStoppedTimeMs).coerceAtLeast(0L)
            resumeFromRealTime(elapsedMs)
        } else {
            pickNextSegment()
            stoppedWindowIndex = 0
            stoppedPositionMs = 0L
            val initialOffsetMs = rng.nextInt(45_000).toLong()
            resumeFromRealTime(initialOffsetMs)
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

    private fun pickNextSegment() {
        var attempts = 0
        while (attempts < 15) {
            attempts++
            when (lastSegment) {
                RadioSegmentType.None -> {
                    lastSegment = RadioSegmentType.fromInt(rng.nextInt(5))
                }
                RadioSegmentType.Commercial -> {
                    val roll = rng.nextInt(10)
                    if (interludeChainCount < 2 && announcerQueue.isNotEmpty() && roll < 6) {
                        if (prepareAnnouncerSegment()) return
                    } else if (interludeChainCount < 2 && hasAnyDjContent() && roll < 8) {
                        if (prepareDjSegment()) return
                    } else {
                        if (prepareSongSegment(requireDjIntro = true)) return
                    }
                }
                RadioSegmentType.Announcer -> {
                    if (interludeChainCount < 2 && hasAnyDjContent() && rng.nextInt(100) < 55) {
                        if (prepareDjSegment()) return
                    } else {
                        if (prepareSongSegment(requireDjIntro = true)) return
                    }
                }
                RadioSegmentType.DJChatter, RadioSegmentType.WeatherReport -> {
                    val adThreshold = rng.nextInt(3) + 2
                    if (adsEnabled && advertQueue.isNotEmpty() && songsSinceLastBreak >= adThreshold && interludeChainCount < 2) {
                        if (prepareAdvertSegment()) return
                    } else if (interludeChainCount < 2 && announcerQueue.isNotEmpty() && rng.nextInt(100) < 25) {
                        if (prepareAnnouncerSegment()) return
                    } else {
                        if (prepareSongSegment()) return
                    }
                }
                RadioSegmentType.Song -> {
                    val adThreshold = rng.nextInt(3) + 2
                    if (isWctr && adsEnabled && advertQueue.isNotEmpty()) {
                        if (rng.nextInt(10) < 6 && prepareAdvertSegment()) return
                        if (announcerQueue.isNotEmpty() && prepareAnnouncerSegment()) return
                    }
                    if (adsEnabled && advertQueue.isNotEmpty() && songsSinceLastBreak >= adThreshold) {
                        if (prepareAdvertSegment()) return
                    } else {
                        val allowBackToBackSong = consecutiveSongs < 2 && rng.nextInt(100) < 20
                        if (allowBackToBackSong || (!hasAnyDjContent() && announcerQueue.isEmpty())) {
                            if (prepareSongSegment()) return
                        } else if (hasAnyDjContent() && announcerQueue.isNotEmpty()) {
                            if (rng.nextInt(100) < 60) {
                                if (prepareDjSegment()) return
                            } else {
                                if (prepareAnnouncerSegment()) return
                            }
                        } else if (hasAnyDjContent()) {
                            if (prepareDjSegment()) return
                        } else {
                            if (prepareAnnouncerSegment()) return
                        }
                    }
                }
                else -> {
                    lastSegment = RadioSegmentType.fromInt(rng.nextInt(5) + 1)
                }
            }
        }
    }

    private fun prepareAnnouncerSegment(): Boolean {
        lastSegment = RadioSegmentType.Announcer
        pendingPlannedWeather = null
        if (announcerQueue.isEmpty()) return false
        consecutiveSongs = 0
        interludeChainCount += 1
        currentSongMainUri = null
        currentSongWindowIndices = emptySet()
        currentSongWindowSegmentTypes = emptyList()
        currentSegmentUris = listOf(announcerQueue.next())
        return true
    }

    private fun prepareDjSegment(): Boolean {
        pendingPlannedWeather = null
        val uri = pickNextDjUri() ?: return false
        lastSegment = if (lastPickedIsWeather) RadioSegmentType.WeatherReport else RadioSegmentType.DJChatter
        consecutiveSongs = 0
        interludeChainCount += 1
        currentSongMainUri = null
        currentSongWindowIndices = emptySet()
        currentSongWindowSegmentTypes = emptyList()
        currentSegmentUris = listOf(uri)
        return true
    }

    private fun prepareAdvertSegment(): Boolean {
        lastSegment = RadioSegmentType.Commercial
        pendingPlannedWeather = null
        songsSinceLastBreak = 0
        if (!adsEnabled || advertQueue.isEmpty()) return false
        val list = ArrayList<Uri>(2)
        list.add(advertQueue.next())
        if (advertQueue.size() > 2 && rng.nextInt(100) < 25) {
            list.add(advertQueue.next())
        }
        consecutiveSongs = 0
        interludeChainCount += 1
        currentSongMainUri = null
        currentSongWindowIndices = emptySet()
        currentSongWindowSegmentTypes = emptyList()
        currentSegmentUris = list
        return true
    }

    private fun prepareSongSegment(requireDjIntro: Boolean = false, requireDjOutro: Boolean = false): Boolean {
        songsSinceLastBreak += 1
        consecutiveSongs += 1
        interludeChainCount = 0
        lastSegment = RadioSegmentType.Song
        pendingPlannedWeather = null
        if (songQueue.isEmpty()) return false

        val song = songQueue.next()
        val mainUri = song.mainSongUri ?: return false

        val isDjIntro: Boolean
        val introToUse = if (requireDjIntro && song.djIntroUris.isNotEmpty()) {
            isDjIntro = true
            song.djIntroUris[rng.nextInt(song.djIntroUris.size)]
        } else if (rng.nextInt(100) < 65 && song.djIntroUris.isNotEmpty()) {
            isDjIntro = true
            song.djIntroUris[rng.nextInt(song.djIntroUris.size)]
        } else {
            isDjIntro = false
            song.mainIntroUri
        }

        val isDjOutro: Boolean
        val outroToUse = if (requireDjOutro && song.djOutroUris.isNotEmpty()) {
            isDjOutro = true
            song.djOutroUris[rng.nextInt(song.djOutroUris.size)]
        } else if (rng.nextInt(100) < 60 && song.djOutroUris.isNotEmpty()) {
            isDjOutro = true
            song.djOutroUris[rng.nextInt(song.djOutroUris.size)]
        } else {
            isDjOutro = false
            song.mainOutroUri
        }

        val mainSegType = if (isWctr && song.folderName.contains("News", ignoreCase = true)) {
            RadioSegmentType.NewsReport
        } else {
            RadioSegmentType.Song
        }

        val list = ArrayList<Uri>(3)
        val segTypes = ArrayList<RadioSegmentType>(3)
        if (introToUse != null) {
            list.add(introToUse)
            segTypes.add(if (isDjIntro) RadioSegmentType.DJChatter else mainSegType)
        }
        list.add(mainUri)
        segTypes.add(mainSegType)
        if (outroToUse != null) {
            list.add(outroToUse)
            segTypes.add(if (isDjOutro) RadioSegmentType.DJChatter else mainSegType)
        }

        currentSongMainUri = mainUri
        currentSongFolderName = song.folderName
        currentSegmentUris = list
        currentSongWindowIndices = list.indices.toSet()
        currentSongWindowSegmentTypes = segTypes
        return true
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
