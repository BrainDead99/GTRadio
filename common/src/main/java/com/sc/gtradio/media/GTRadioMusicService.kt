package com.sc.gtradio.media

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.preference.PreferenceManager
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.core.*
import com.sc.gtradio.media.gen1.*
import com.sc.gtradio.media.gen2.*
import com.sc.gtradio.media.rpf3.*
import com.sc.gtradio.media.rpf7.*
import com.sc.gtradio.media.rpf9.*
import com.sc.gtradio.media.artwork.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.ArrayList
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

enum class PlaybackMode {
    RADIO,
    TRACKLIST
}

const val NOW_PLAYING_CHANNEL_ID = "com.sc.gtradio.media.NOW_PLAYING"
const val NOW_PLAYING_NOTIFICATION_ID = 0xb369
const val ACTION_PLAY_MEDIA_ID = "com.sc.gtradio.ACTION_PLAY_MEDIA_ID"
const val ACTION_SEEK_TO = "com.sc.gtradio.ACTION_SEEK_TO"
const val ACTION_RELOAD_LIBRARY = "com.sc.gtradio.ACTION_RELOAD_LIBRARY"

@UnstableApi
open class GTRadioMusicService : MediaLibraryService() {
    private var physicalStationGroups: ArrayList<StationGroup> = ArrayList()
    private var stationGroups: ArrayList<StationGroup> = ArrayList()
    private var fullStationList: ArrayList<MediaItem> = ArrayList()
    private val stationCache: ConcurrentHashMap<String, RadioStation> = ConcurrentHashMap()
    private val stationCreationLocks: ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    private val sharedPrefListener = GTRadioOnSharedPrefChange()

    private var playbackMode: PlaybackMode = PlaybackMode.RADIO
    private var activeTracklistStation: TracklistCapableStation? = null
    private var activeTracklistStationId: String? = null
    private var activeTracklistTracks: List<TracklistTrack> = emptyList()
    private var activeTracklistIndex: Int = -1
    private var isTalkPlayback: Boolean = false
    private var isPodcastPlayback: Boolean = false
    private var activeTalkStation: TalkTracklistCapableStation? = null
    private var activePodcastGroupId: String? = null
    private var activePodcastSeriesIndex: Rpf9SeriesIndex? = null
    private var activePodcastShow: Rpf9PodcastShowEntry? = null
    private var activeTalkEpisodes: List<TalkEpisodeItem> = emptyList()
    private var activeTalkIndex: Int = -1
    private var shuffleEnabled: Boolean = false
    private var repeatMode: Int = TracklistContract.REPEAT_MODE_NONE
    private val tracklistPlayedIndices = mutableListOf<Int>()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val scanMutex = Mutex()
    private val inFlightCatalogBuilds = ConcurrentHashMap<String, Deferred<TracklistCatalogCache.CatalogSnapshot?>>()
    private var rootNotifyJob: Job? = null
    @Volatile private var groupsLoaded = false
    private var cachedUri: String? = null
    @Volatile private var cachedAudioDirUri: String = ""
    @Volatile private var cachedTopLevelFolders: List<String> = emptyList()
    @Volatile private var cacheHydrated = false
    private val tracklistRequestGen = AtomicLong(0)
    @Volatile private var lastPublishedTracklistMetaKey: String? = null
    private val playbackPrefs by lazy {
        applicationContext.getSharedPreferences("playback_state_prefs", Context.MODE_PRIVATE)
    }

    private fun scheduleNotifyRootChildrenChanged(
        alsoNotifyParentId: String? = null,
        delayMs: Long = 50L
    ) {
        if (!::mediaLibrarySession.isInitialized) return
        rootNotifyJob?.cancel()
        rootNotifyJob = serviceScope.launch(Dispatchers.Main.immediate) {
            if (delayMs > 0L) delay(delayMs)
            val count = synchronized(this@GTRadioMusicService) { stationGroups.size }
            mediaLibrarySession.notifyChildrenChanged("root", count, null)
            mediaLibrarySession.notifyChildrenChanged(TracklistContract.ROOT_ID, count, null)
            if (!alsoNotifyParentId.isNullOrBlank()) {
                val childCount = synchronized(this@GTRadioMusicService) {
                    stationGroups.find { it.mediaItem.mediaId == alsoNotifyParentId }?.stationList?.size ?: 0
                }
                mediaLibrarySession.notifyChildrenChanged(alsoNotifyParentId, childCount, null)
            }
        }
    }

    private fun isBaseGen31Group(g: StationGroup): Boolean {
        if (!g.isRpf3Group || g.isCombinedVirtualGroup) return false
        val id = g.canonicalSeriesId.ifBlank { g.computeCanonicalSeriesId() }
        return id == "gen3_rpf3"
    }

    private fun isEpisodicGen31Group(g: StationGroup): Boolean {
        if (!g.isRpf3Group || g.isCombinedVirtualGroup) return false
        val id = g.canonicalSeriesId.ifBlank { g.computeCanonicalSeriesId() }
        return id == "gen3_eflc"
    }

    private fun buildEffectiveGroups(
        physical: List<StationGroup>,
        requestedMode: Rpf3LibraryCombineMode
    ): ArrayList<StationGroup> {
        val baseGroup = physical.firstOrNull { isBaseGen31Group(it) }
        val episodicGroup = physical.firstOrNull { isEpisodicGen31Group(it) }
        val hasBoth = baseGroup != null && episodicGroup != null
        RadioTelemetryBridge.setRpf3CombineAvailable(hasBoth)
        val effectiveMode = Rpf3CombineMode.resolveEffectiveMode(
            requested = requestedMode,
            hasBaseGroup = baseGroup != null,
            hasEpisodicGroup = episodicGroup != null
        )
        if (effectiveMode == Rpf3LibraryCombineMode.SEPARATED || baseGroup == null || episodicGroup == null) {
            return ArrayList(physical)
        }
        val combined = StationGroup.createCombinedRpf3Group(
            baseGroup = baseGroup,
            episodicGroup = episodicGroup,
            mode = effectiveMode,
            context = applicationContext
        )
        val out = ArrayList<StationGroup>(physical.size)
        var inserted = false
        for (g in physical) {
            if (g === baseGroup) {
                out.add(combined)
                inserted = true
            } else if (g === episodicGroup) {
                continue
            } else {
                out.add(g)
            }
        }
        if (!inserted) out.add(combined)
        return out
    }

    private fun currentRequestedRpf3CombineMode(): Rpf3LibraryCombineMode {
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        return Rpf3LibraryCombineMode.fromPref(prefs.getString(Rpf3LibraryCombineMode.PREF_KEY, null))
    }

    private fun refreshActiveGroupsLocked() {
        val effective = buildEffectiveGroups(physicalStationGroups, currentRequestedRpf3CombineMode())
        stationGroups = effective
        fullStationList = ArrayList(effective.flatMap { it.stationList })
    }

    private fun patchGroupArtworkFromThemeCache() {
        val currentPhysical = synchronized(this) { ArrayList(physicalStationGroups) }
        var anyChanged = false
        for (g in currentPhysical) {
            if (g.applyThemeArtworkFromCache(applicationContext)) {
                anyChanged = true
            }
        }
        if (anyChanged) {
            val uriToPersist = synchronized(this) {
                refreshActiveGroupsLocked()
                if (currentPhysical.none { it.isIndexing }) cachedUri else null
            }
            if (!uriToPersist.isNullOrBlank()) {
                val audioUriSnap = cachedAudioDirUri
                val topFoldersSnap = cachedTopLevelFolders
                serviceScope.launch(Dispatchers.IO) {
                    LibraryIndexCache.saveCache(
                        context = applicationContext,
                        rootUri = uriToPersist,
                        groups = currentPhysical,
                        audioDirUri = audioUriSnap,
                        topLevelFolders = topFoldersSnap
                    )
                }
            }
            scheduleNotifyRootChildrenChanged(delayMs = 30L)
        }
    }

    private lateinit var mediaLibrarySession: MediaLibrarySession

    private val gtrAudioAttributes = AudioAttributes.Builder()
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .setUsage(C.USAGE_MEDIA)
        .build()
    private val playerListener = PlayerEventListener()

    val radioAudioProcessor by lazy { RadioAudioProcessor(applicationContext) }

    private val exoPlayer: ExoPlayer by lazy {
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink? {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(radioAudioProcessor))
                    .build()
            }
        }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 2_500,
                /* maxBufferMs = */ 10_000,
                /* bufferForPlaybackMs = */ 200,
                /* bufferForPlaybackAfterRebufferMs = */ 300
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(Gen3RoutingDataSourceFactory.create(this)))
            .setLoadControl(loadControl)
            .setAudioAttributes(gtrAudioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .experimentalSetDynamicSchedulingEnabled(true)
            .build()
    }

    val djVoiceOverlayPlayer: DjVoiceOverlayPlayer by lazy {
        DjVoiceOverlayPlayer(applicationContext)
    }

    private val radioPlayer: GTRadioPlayer by lazy {
        GTRadioPlayer(exoPlayer).apply {
            djVoiceOverlayPlayer = this@GTRadioMusicService.djVoiceOverlayPlayer
            addListener(playerListener)
            onCleanQueuePrepared = { totalDur ->
                if (playbackMode == PlaybackMode.TRACKLIST) {
                    if (isTalkPlayback) {
                        val currentEp = activeTalkEpisodes.getOrNull(activeTalkIndex)
                        if (currentEp != null) {
                            val st = activeTalkStation
                            val seriesGroup = if (isPodcastPlayback) {
                                activePodcastGroupId?.let { getStationGroup(it) }
                            } else {
                                st?.let { getStationGroupContainingMedia(it.mediaId) }
                            }
                            val seriesTitle = seriesGroup?.groupName ?: ""
                            val iconUri = resolveSpokenWordIconUri(
                                isPodcast = isPodcastPlayback,
                                ep = currentEp,
                                seriesGroup = seriesGroup,
                                station = st,
                                rpf9ArchiveId = if (isPodcastPlayback) {
                                    activePodcastSeriesIndex?.archiveId
                                } else {
                                    seriesGroup?.rpf9SeriesIndex?.archiveId
                                },
                                podcastShow = if (isPodcastPlayback) activePodcastShow else null
                            )
                            val art = DynamicThemeManager.getCachedBitmap(iconUri, 512)
                            publishTalkEpisodeMetadata(currentEp, seriesTitle, iconUri, art, totalDur)
                        }
                    } else {
                        val currentTrack = activeTracklistTracks.getOrNull(activeTracklistIndex)
                        if (currentTrack != null) {
                            val art = AlbumArtDownloader.getMemoryCachedAlbumArt(currentTrack.artist, currentTrack.title)
                            publishTracklistMetadataIfChanged(currentTrack, activeTracklistIndex, art, totalDur)
                        }
                    }
                    mediaLibrarySession.setSessionExtras(buildSessionExtras())
                }
            }
        }
    }

    private var activeStation: RadioStation? = null
    private var activeStationGroupId: String? = null
    private var activePlaybackStationGroup: StationGroup? = null
    @Volatile private var stationSwitchToken = 0L
    @Volatile private var playerReadyForCurrentSwitch = false
    private var pendingIncomingStation: RadioStation? = null
    private var pendingSwitchJob: Job? = null
    private var prewarmJob: Job? = null
    private var prewarmJobGroupId: String? = null
    private val warmedPrewarmGroupIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val inFlightPrewarmGroupIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var neighborPrewarmJob: Job? = null
    private val prewarmedNeighbors = mutableSetOf<RadioStation>()

    private fun isGroupAlreadyPrewarmed(group: StationGroup): Boolean {
        val gid = group.mediaItem.mediaId
        if (gid in warmedPrewarmGroupIds) return true
        if (group.isCombinedVirtualGroup) {
            val baseId = group.combinedBaseGroup?.mediaItem?.mediaId
            val epId = group.combinedEpisodicGroup?.mediaItem?.mediaId
            if (!baseId.isNullOrBlank() && !epId.isNullOrBlank() &&
                baseId in warmedPrewarmGroupIds && epId in warmedPrewarmGroupIds
            ) {
                warmedPrewarmGroupIds.add(gid)
                return true
            }
        }
        return false
    }

    private fun markGroupPrewarmed(group: StationGroup) {
        warmedPrewarmGroupIds.add(group.mediaItem.mediaId)
        if (group.isCombinedVirtualGroup) {
            group.combinedBaseGroup?.mediaItem?.mediaId?.takeIf { it.isNotBlank() }?.let {
                warmedPrewarmGroupIds.add(it)
            }
            group.combinedEpisodicGroup?.mediaItem?.mediaId?.takeIf { it.isNotBlank() }?.let {
                warmedPrewarmGroupIds.add(it)
            }
        }
    }

    private fun launchPrewarmIfNeeded(targetGroup: StationGroup) {
        if (!targetGroup.isRpf7Group && !targetGroup.isRpf3Group && !targetGroup.isRpf9Group) return
        val gid = targetGroup.mediaItem.mediaId
        if (isGroupAlreadyPrewarmed(targetGroup)) return
        if (prewarmJob?.isActive == true && prewarmJobGroupId == gid) return
        if (!inFlightPrewarmGroupIds.add(gid)) return

        prewarmJob?.cancel()
        prewarmJobGroupId = gid
        prewarmJob = serviceScope.launch {
            try {
                targetGroup.prewarmGen3Archives(applicationContext)
                if (isActive) {
                    markGroupPrewarmed(targetGroup)
                }
            } finally {
                inFlightPrewarmGroupIds.remove(gid)
                if (prewarmJobGroupId == gid) {
                    prewarmJobGroupId = null
                }
            }
        }
    }

    private suspend fun prewarmRpf9IndexOnceOnIo(group: StationGroup) {
        if (!group.isRpf9Group || group.rpf9SeriesIndex != null) return
        val gid = group.mediaItem.mediaId
        if (gid in warmedPrewarmGroupIds) return
        if (!inFlightPrewarmGroupIds.add(gid)) {
            group.ensureRpf9SeriesIndex(applicationContext)
            return
        }
        try {
            group.prewarmGen3Archives(applicationContext)
            if (group.rpf9SeriesIndex != null) {
                warmedPrewarmGroupIds.add(gid)
                if (group.isIndexing) {
                    group.isIndexing = false
                    scheduleNotifyRootChildrenChanged(alsoNotifyParentId = gid, delayMs = 30L)
                }
            }
        } finally {
            inFlightPrewarmGroupIds.remove(gid)
        }
    }
    private var sleepTimerJob: Job? = null
    @Volatile private var sleepTimerMode: SleepTimerMode = SleepTimerMode.OFF

    private fun setSleepTimerDuration(durationMs: Long) {
        if (durationMs <= 0L) {
            cancelSleepTimer()
            return
        }
        sleepTimerJob?.cancel()
        sleepTimerMode = SleepTimerMode.DURATION
        radioPlayer.resetSleepFadeGain()
        val endsAt = SystemClock.elapsedRealtime() + durationMs
        RadioTelemetryBridge.updateSleepTimer(
            SleepTimerState(
                mode = SleepTimerMode.DURATION,
                totalDurationMs = durationMs,
                remainingMs = durationMs,
                endsAtElapsedMs = endsAt,
                isFadingOut = false
            )
        )
        GTRadioLogger.log("[SLEEP] Sleep timer started for ${durationMs / 1000L}s")
        sleepTimerJob = serviceScope.launch(Dispatchers.Main.immediate) {
            while (isActive && sleepTimerMode == SleepTimerMode.DURATION) {
                val remaining = (endsAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (remaining <= 0L) {
                    radioPlayer.setSleepFadeGain(0f)
                    sleepTimerMode = SleepTimerMode.OFF
                    RadioTelemetryBridge.clearSleepTimer()
                    handlePause()
                    radioPlayer.resetSleepFadeGain()
                    GTRadioLogger.log("[SLEEP] Sleep timer elapsed — paused playback and restored volume")
                    break
                }
                val fading = remaining <= SleepTimerLogic.FADE_OUT_WINDOW_MS
                if (fading) {
                    val gain = SleepTimerLogic.computeFadeGain(remaining)
                    radioPlayer.setSleepFadeGain(gain)
                } else if (radioPlayer.sleepFadeGain < 1.0f) {
                    radioPlayer.resetSleepFadeGain()
                }
                RadioTelemetryBridge.updateSleepTimer(
                    SleepTimerState(
                        mode = SleepTimerMode.DURATION,
                        totalDurationMs = durationMs,
                        remainingMs = remaining,
                        endsAtElapsedMs = endsAt,
                        isFadingOut = fading
                    )
                )
                delay(if (fading) 100L else 500L)
            }
        }
    }

    private fun setSleepTimerEndOfTrack() {
        if (!SleepTimerLogic.isEndOfTrackAvailable(playbackMode == PlaybackMode.TRACKLIST)) {
            GTRadioLogger.log("[SLEEP] Ignored END_OF_TRACK request outside Tracklist/Podcast mode")
            return
        }
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerMode = SleepTimerMode.END_OF_TRACK
        radioPlayer.resetSleepFadeGain()
        RadioTelemetryBridge.updateSleepTimer(
            SleepTimerState(
                mode = SleepTimerMode.END_OF_TRACK,
                totalDurationMs = 0L,
                remainingMs = 0L,
                endsAtElapsedMs = 0L,
                isFadingOut = false
            )
        )
        GTRadioLogger.log("[SLEEP] Sleep timer armed for end of current song/episode")
    }

    private fun cancelSleepTimer() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        if (sleepTimerMode != SleepTimerMode.OFF) {
            GTRadioLogger.log("[SLEEP] Sleep timer cancelled")
        }
        sleepTimerMode = SleepTimerMode.OFF
        radioPlayer.resetSleepFadeGain()
        RadioTelemetryBridge.clearSleepTimer()
    }

    private fun consumeEndOfTrackSleepTimerIfArmed(): Boolean {
        if (sleepTimerMode != SleepTimerMode.END_OF_TRACK) return false
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        sleepTimerMode = SleepTimerMode.OFF
        RadioTelemetryBridge.clearSleepTimer()
        radioPlayer.resetSleepFadeGain()
        radioPlayer.pauseInternal()
        mediaLibrarySession.setSessionExtras(buildSessionExtras())
        GTRadioLogger.log("[SLEEP] End-of-track sleep timer triggered — paused cleanly")
        return true
    }

    private fun cancelNeighborPrewarm(discardSnapshots: Boolean) {
        neighborPrewarmJob?.cancel()
        neighborPrewarmJob = null
        if (discardSnapshots) {
            for (neighbor in prewarmedNeighbors) {
                neighbor.discardNeighborPrewarm()
            }
            prewarmedNeighbors.clear()
        }
    }

    private suspend fun awaitExoPlayerReadyForSwitch(
        timeoutMs: Long,
        allowVoiceOnlyReady: Boolean
    ) {
        val exo = radioPlayer.exoPlayer
        val isVoiceOnlyReady = allowVoiceOnlyReady && exo.mediaItemCount == 0 && djVoiceOverlayPlayer.isPlaying
        if (exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_ENDED || isVoiceOnlyReady) {
            return
        }
        val readyDeferred = CompletableDeferred<Unit>()
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) {
                    readyDeferred.complete(Unit)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                readyDeferred.complete(Unit)
            }
        }
        exo.addListener(listener)
        try {
            if (exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_ENDED) {
                readyDeferred.complete(Unit)
            } else {
                withTimeoutOrNull(timeoutMs) {
                    readyDeferred.await()
                }
            }
        } finally {
            exo.removeListener(listener)
        }
    }

    private fun scheduleNeighborPrewarm(
        group: StationGroup,
        stationIndex: Int,
        expectedToken: Long
    ) {
        if (expectedToken != stationSwitchToken) return
        if (playbackMode != PlaybackMode.RADIO) return
        if (radioPlayer.radioPlaybackState != GTRadioPlayer.RadioState.PLAYING) return
        val count = group.stationList.size
        if (count <= 1 || stationIndex !in 0 until count) return

        val nextIdx = (stationIndex + 1) % count
        val prevIdx = (stationIndex - 1 + count) % count
        val neighborIndices = listOf(nextIdx, prevIdx).distinct().filter { it != stationIndex }
        if (neighborIndices.isEmpty()) return

        neighborPrewarmJob?.cancel()
        neighborPrewarmJob = serviceScope.launch(StationDispatchers.prewarmDispatcher) {
            delay(250L)
            if (!isActive || expectedToken != stationSwitchToken || playbackMode != PlaybackMode.RADIO) return@launch

            val neighbors = neighborIndices.mapNotNull { idx ->
                val item = group.stationList.getOrNull(idx) ?: return@mapNotNull null
                val st = getRadioStation(group, item.mediaId) ?: return@mapNotNull null
                if (st.supportsNeighborPrewarm) st else null
            }
            if (neighbors.isNotEmpty()) {
                withContext(Dispatchers.Main.immediate) {
                    if (expectedToken == stationSwitchToken && playbackMode == PlaybackMode.RADIO) {
                        prewarmedNeighbors.addAll(neighbors)
                    }
                }
            }

            for (neighbor in neighbors) {
                if (!isActive || expectedToken != stationSwitchToken || playbackMode != PlaybackMode.RADIO) break
                RadioTelemetryBridge.awaitPrewarmSlot(allowSettledPlayback = true, settleGraceMs = 1_200L)
                if (!isActive || expectedToken != stationSwitchToken || playbackMode != PlaybackMode.RADIO) break
                try {
                    neighbor.prewarmNeighborForFastSwitch()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    GTRadioLogger.log("GTRadioMusicService: Neighbor prewarm failed for '${neighbor.stationName}'", t)
                }
            }
        }
    }

    private fun cancelPendingSeamlessSwitch(restoreFadeGain: Boolean) {
        stationSwitchToken++
        pendingSwitchJob?.cancel()
        pendingSwitchJob = null
        pendingIncomingStation?.cancelSeamlessPrepare()
        pendingIncomingStation = null
        if (restoreFadeGain) {
            radioPlayer.setSwitchFadeGainImmediate(1.0f)
        }
    }

    private inner class GTRadioOnSharedPrefChange : SharedPreferences.OnSharedPreferenceChangeListener {
        override fun onSharedPreferenceChanged(prefs: SharedPreferences?, key: String?) {
            if (prefs != null) {
                when (key) {
                    "dynamic_theme_uri", "game_key_folder_uri", "gtav_key_folder_uri", "game_keys_updated", "gtav_keys_updated", "library_rescan_requested_at", resources.getString(R.string.radio_folders_uri_key) -> {
                        GTRadioLogger.log("GTRadioMusicService: Library URI, keys, or manual rescan triggered — invalidating caches...")
                        reloadLibrary()
                    }
                    resources.getString(R.string.ads_enabled_preference_key) -> {
                        if (this@GTRadioMusicService.activeStation != null) {
                            val newValue = prefs.getBoolean(key, false)
                            this@GTRadioMusicService.activeStation?.adsEnabled = newValue
                        }
                    }
                    resources.getString(R.string.weather_chatter_enabled_preference_key) -> {
                        if (this@GTRadioMusicService.activeStation != null) {
                            val newValue = prefs.getBoolean(key, false)
                            this@GTRadioMusicService.activeStation?.weatherChatterEnabled = newValue
                        }
                    }
                    "loudness_normalization_enabled", "car_stereo_eq_enabled" -> {
                        radioAudioProcessor.updateSettings(prefs)
                        (this@GTRadioMusicService.activeStation as? Rpf3RadioStation)?.refreshVolumeTrim()
                        (this@GTRadioMusicService.activeStation as? Rpf9RadioStation)?.refreshVolumeTrim()
                    }
                    Rpf3HeadsetPolishMode.PREF_KEY -> {
                        val mode = Rpf3HeadsetPolishMode.fromPref(
                            prefs.getString(Rpf3HeadsetPolishMode.PREF_KEY, Rpf3HeadsetPolishMode.OFF.prefValue)
                        )
                        radioAudioProcessor.setRpf3HeadsetPolishMode(mode)
                        logRpf3PolishState("pref_changed")
                    }
                    resources.getString(R.string.news_reports_preference_key) -> {
                        if (this@GTRadioMusicService.activeStation != null) {
                            val newValue = prefs.getBoolean(key, false)
                            this@GTRadioMusicService.activeStation?.newsReportsEnabled = newValue
                        }
                    }
                    Gen2BroadcastEngineMode.PREF_KEY -> {
                        val mode = Gen2BroadcastEngineMode.fromPref(
                            prefs.getString(Gen2BroadcastEngineMode.PREF_KEY, Gen2BroadcastEngineMode.ENHANCED_RDHQ_HYBRID.prefValue)
                        )
                        applyGen2EngineModeChange(mode)
                    }
                    Rpf3BroadcastEngineMode.PREF_KEY -> {
                        val mode = Rpf3BroadcastEngineMode.fromPref(
                            prefs.getString(Rpf3BroadcastEngineMode.PREF_KEY, Rpf3BroadcastEngineMode.ENHANCED_HYBRID.prefValue)
                        )
                        applyRpf3EngineModeChange(mode)
                    }
                    Rpf3LibraryCombineMode.PREF_KEY -> {
                        val mode = Rpf3LibraryCombineMode.fromPref(
                            prefs.getString(Rpf3LibraryCombineMode.PREF_KEY, Rpf3LibraryCombineMode.SEPARATED.prefValue)
                        )
                        applyRpf3LibraryCombineModeChange(mode)
                    }
                    Rpf7BroadcastEngineMode.PREF_KEY -> {
                        val mode = Rpf7BroadcastEngineMode.fromPref(
                            prefs.getString(Rpf7BroadcastEngineMode.PREF_KEY, Rpf7BroadcastEngineMode.ENHANCED_HYBRID.prefValue)
                        )
                        applyRpf7EngineModeChange(mode)
                    }
                }
            }
        }
    }

    private fun updateRpf3PolishEngineScope(isRpf3: Boolean, source: String) {
        val prevEngine = radioAudioProcessor.isRpf3EngineActive
        val prevEffective = radioAudioProcessor.isRpf3PolishEffectivelyActive()
        radioAudioProcessor.setRpf3EngineActive(isRpf3)
        val nowEffective = radioAudioProcessor.isRpf3PolishEffectivelyActive()
        if (prevEngine != isRpf3 || prevEffective != nowEffective) {
            GTRadioLogger.logVerbose("DSP") {
                "RPF3 headset polish scope [$source]: rpf3Engine=$isRpf3, mode=${radioAudioProcessor.rpf3HeadsetPolishMode.prefValue}, effective=$nowEffective"
            }
        }
    }

    private fun logRpf3PolishState(source: String) {
        GTRadioLogger.logVerbose("DSP") {
            "RPF3 headset polish [$source]: mode=${radioAudioProcessor.rpf3HeadsetPolishMode.prefValue}, rpf3Engine=${radioAudioProcessor.isRpf3EngineActive}, effective=${radioAudioProcessor.isRpf3PolishEffectivelyActive()}"
        }
    }

    private fun applyGen2EngineModeChange(mode: Gen2BroadcastEngineMode) {
        serviceScope.launch(Dispatchers.Main.immediate) {
            cancelPendingSeamlessSwitch(restoreFadeGain = true)
            cancelNeighborPrewarm(discardSnapshots = true)

            val currentSt = activeStation
            val wasPlayingGen2Radio = playbackMode == PlaybackMode.RADIO &&
                (currentSt is Gen2RawRadioStation || currentSt is Gen2RadioStation)
            val targetMediaId = currentSt?.mediaId
            val targetGroup = activePlaybackStationGroup ?: targetMediaId?.let { getStationGroupContainingMedia(it) }

            if (wasPlayingGen2Radio) {
                DynamicThemeManager.stopTuningNoise("gen2_engine_mode_change")
                radioPlayer.setStreamMuted(false)
                currentSt?.stop()
                activeStation = null
                updateRpf3PolishEngineScope(false, "gen2_engine_mode_change_stop")
            }

            val iter = stationCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val st = entry.value
                if ((st is Gen2RawRadioStation || st is Gen2RadioStation) && st !== activeTracklistStation) {
                    prewarmedNeighbors.remove(st)
                    st.release()
                    iter.remove()
                }
            }

            GTRadioLogger.log("GTRadioMusicService: Applied Gen2 broadcast engine mode=${mode.name} (liveRetune=$wasPlayingGen2Radio)")
            if (wasPlayingGen2Radio && targetMediaId != null && targetGroup != null) {
                val idx = targetGroup.getStationIndex(targetMediaId)
                withStationReadyOnMain(targetGroup, targetMediaId) { freshStation ->
                    startStationWithTuningNoise(targetGroup, freshStation, idx, trigger = "gen2_engine_mode_change")
                }
            }
        }
    }

    private fun applyRpf3LibraryCombineModeChange(mode: Rpf3LibraryCombineMode) {
        serviceScope.launch(Dispatchers.Main.immediate) {
            val t0 = SystemClock.uptimeMillis()
            cancelPendingSeamlessSwitch(restoreFadeGain = true)
            cancelNeighborPrewarm(discardSnapshots = true)

            // Stop active RPF3 playback cleanly (Radio, Tracklist, or Talk)
            if (playbackMode == PlaybackMode.RADIO && activeStation is Rpf3RadioStation) {
                DynamicThemeManager.stopTuningNoise("rpf3_combine_mode_change")
                radioPlayer.setStreamMuted(false)
                activeStation?.stop()
                activeStation = null
                updateRpf3PolishEngineScope(false, "rpf3_combine_mode_change")
            } else if (playbackMode == PlaybackMode.TRACKLIST &&
                (activeTracklistStation is Rpf3RadioStation || activeTalkStation is Rpf3RadioStation)
            ) {
                activeTracklistStation?.stopCleanTrackPlayback()
                activeTracklistStation = null
                activeTracklistTracks = emptyList()
                activeTracklistIndex = -1
                activeTalkStation?.stopTalkEpisodePlayback()
                clearTalkPlaybackState()
                radioPlayer.stopCleanQueue()
                radioPlayer.isTracklistMode = false
                playbackMode = PlaybackMode.RADIO
                updateRpf3PolishEngineScope(false, "rpf3_combine_mode_change")
            }

            // Evict & release ONLY Rpf3RadioStation entries from stationCache
            val iter = stationCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val st = entry.value
                if (st is Rpf3RadioStation) {
                    prewarmedNeighbors.remove(st)
                    st.release()
                    iter.remove()
                }
            }

            // Rebuild activeGroups in RAM from untouched physicalStationGroups (< 5ms, 0 SAF, 0 cache invalidation)
            val newCount = synchronized(this@GTRadioMusicService) {
                val effective = buildEffectiveGroups(physicalStationGroups, mode)
                stationGroups = effective
                fullStationList = ArrayList(effective.flatMap { it.stationList })
                effective.size
            }
            val elapsed = SystemClock.uptimeMillis() - t0
            GTRadioLogger.log(
                "GTRadioMusicService: Applied Gen3.1 combine mode=${mode.prefValue} in ${elapsed}ms (activeGroups=$newCount, 0 SAF calls)"
            )
            if (::mediaLibrarySession.isInitialized) {
                mediaLibrarySession.notifyChildrenChanged("root", newCount, null)
                mediaLibrarySession.notifyChildrenChanged(TracklistContract.ROOT_ID, newCount, null)
            }
        }
    }

    private fun applyRpf3EngineModeChange(mode: Rpf3BroadcastEngineMode) {
        serviceScope.launch(Dispatchers.Main.immediate) {
            cancelPendingSeamlessSwitch(restoreFadeGain = true)
            cancelNeighborPrewarm(discardSnapshots = true)

            val currentSt = activeStation
            val wasPlayingRpf3Radio = playbackMode == PlaybackMode.RADIO && currentSt is Rpf3RadioStation
            val targetMediaId = currentSt?.mediaId
            val targetGroup = activePlaybackStationGroup ?: targetMediaId?.let { getStationGroupContainingMedia(it) }

            if (wasPlayingRpf3Radio) {
                DynamicThemeManager.stopTuningNoise("rpf3_engine_mode_change")
                radioPlayer.setStreamMuted(false)
                currentSt?.stop()
                activeStation = null
                updateRpf3PolishEngineScope(false, "rpf3_engine_mode_change_stop")
            }

            val iter = stationCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val st = entry.value
                if (st is Rpf3RadioStation && st !== activeTracklistStation) {
                    prewarmedNeighbors.remove(st)
                    st.release()
                    iter.remove()
                }
            }

            GTRadioLogger.log("GTRadioMusicService: Applied Gen3.1 broadcast engine mode=${mode.name} (liveRetune=$wasPlayingRpf3Radio)")
            if (wasPlayingRpf3Radio && targetMediaId != null && targetGroup != null) {
                val idx = targetGroup.getStationIndex(targetMediaId)
                withStationReadyOnMain(targetGroup, targetMediaId) { freshStation ->
                    startStationWithTuningNoise(targetGroup, freshStation, idx, trigger = "rpf3_engine_mode_change")
                }
            }
        }
    }

    private fun applyRpf7EngineModeChange(mode: Rpf7BroadcastEngineMode) {
        serviceScope.launch(Dispatchers.Main.immediate) {
            cancelPendingSeamlessSwitch(restoreFadeGain = true)
            cancelNeighborPrewarm(discardSnapshots = true)

            val currentSt = activeStation
            val wasPlayingRpf7Radio = playbackMode == PlaybackMode.RADIO && currentSt is Rpf7RadioStation
            val targetMediaId = currentSt?.mediaId
            val targetGroup = activePlaybackStationGroup ?: targetMediaId?.let { getStationGroupContainingMedia(it) }

            if (wasPlayingRpf7Radio) {
                DynamicThemeManager.stopTuningNoise("rpf7_engine_mode_change")
                radioPlayer.setStreamMuted(false)
                currentSt?.stop()
                activeStation = null
                updateRpf3PolishEngineScope(false, "rpf7_engine_mode_change_stop")
            }

            val iter = stationCache.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val st = entry.value
                if (st is Rpf7RadioStation && st !== activeTracklistStation) {
                    prewarmedNeighbors.remove(st)
                    st.release()
                    iter.remove()
                }
            }

            GTRadioLogger.log("GTRadioMusicService: Applied Gen3.2 / Gen3.3 broadcast engine mode=${mode.name} (liveRetune=$wasPlayingRpf7Radio)")
            if (wasPlayingRpf7Radio && targetMediaId != null && targetGroup != null) {
                val idx = targetGroup.getStationIndex(targetMediaId)
                withStationReadyOnMain(targetGroup, targetMediaId) { freshStation ->
                    startStationWithTuningNoise(targetGroup, freshStation, idx, trigger = "rpf7_engine_mode_change")
                }
            }
        }
    }

    private fun reloadLibrary() {
        cancelPendingSeamlessSwitch(restoreFadeGain = true)
        cancelNeighborPrewarm(discardSnapshots = true)
        prewarmJob?.cancel()
        prewarmJob = null
        prewarmJobGroupId = null
        warmedPrewarmGroupIds.clear()
        inFlightPrewarmGroupIds.clear()
        radioPlayer.hasActiveQueueOrStation = false
        radioPlayer.notifyAvailableCommandsChanged()
        radioPlayer.setTransitionLoading(false)
        if (playbackMode == PlaybackMode.TRACKLIST) {
            activeTracklistStation?.stopCleanTrackPlayback()
            activeTracklistStation = null
            activeTracklistStationId = null
            activeTracklistTracks = emptyList()
            activeTracklistIndex = -1
            clearTalkPlaybackState()
            radioPlayer.stopCleanQueue()
            radioPlayer.isTracklistMode = false
            playbackMode = PlaybackMode.RADIO
            if (sleepTimerMode == SleepTimerMode.END_OF_TRACK) {
                cancelSleepTimer()
            }
        }
        activeStation?.stop()
        activeStation = null
        updateRpf3PolishEngineScope(false, "reload_library")
        stationCache.clear()
        synchronized(this) {
            groupsLoaded = false
            cachedUri = null
            cachedAudioDirUri = ""
            cachedTopLevelFolders = emptyList()
            physicalStationGroups = ArrayList()
            stationGroups = ArrayList()
            fullStationList = ArrayList()
        }
        RadioTelemetryBridge.setRpf3CombineAvailable(false)
        inFlightCatalogBuilds.values.forEach { it.cancel() }
        inFlightCatalogBuilds.clear()
        DynamicThemeManager.invalidateCache(applicationContext)
        LibraryIndexCache.invalidate(applicationContext)
        TracklistCatalogCache.invalidateAll(applicationContext)
        Gen3StreamBlockCache.clear()
        Rpf9ArchiveScanner.invalidateMemoryCache()
        Rpf9StreamingDataSource.clearSeekableCache()
        Rpf9StreamingDataSource.clearPrewarmCache()
        cacheHydrated = false
        serviceScope.launch(Dispatchers.IO) {
            val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
            val currentUri = sharedPref?.getString(getString(R.string.radio_folders_uri_key), "") ?: ""
            ensureGroupsLoadedSync(currentUri)
            withContext(Dispatchers.Main.immediate) {
                mediaLibrarySession.notifyChildrenChanged("root", stationGroups.size, null)
                mediaLibrarySession.notifyChildrenChanged(TracklistContract.ROOT_ID, stationGroups.size, null)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        GTRadioLogger.init(applicationContext)
        AlbumArtDownloader.init(applicationContext)
        AlbumHintRepository.ensureLoadedAsync(applicationContext, serviceScope)

        val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        sharedPref.registerOnSharedPreferenceChangeListener(sharedPrefListener)
        val initialPolishMode = Rpf3HeadsetPolishMode.fromPref(
            sharedPref.getString(Rpf3HeadsetPolishMode.PREF_KEY, Rpf3HeadsetPolishMode.OFF.prefValue)
        )
        radioAudioProcessor.setRpf3HeadsetPolishMode(initialPolishMode)
        radioAudioProcessor.setRpf3EngineActive(false)
        logRpf3PolishState("service_init")

        // Launch independent warm-boot loaders concurrently on Dispatchers.IO without blocking LibraryIndexCache
        serviceScope.launch(Dispatchers.IO) {
            TalkShowRepository.ensureLoaded(applicationContext)
        }
        serviceScope.launch(Dispatchers.IO) {
            Gen2MetadataRepository.ensureLoaded(applicationContext)
        }
        serviceScope.launch(Dispatchers.IO) {
            BroadcastAtmosphereClock.ensureEraRegionsLoaded(applicationContext)
        }
        serviceScope.launch(Dispatchers.IO) {
            val currentUri = sharedPref.getString(getString(R.string.radio_folders_uri_key), "") ?: ""
            val themeUri = sharedPref.getString(getString(R.string.dynamic_theme_uri_key), null)
            val resolvedThemeUri = if (currentUri.isNotBlank()) {
                LibraryIndexCache.readCachedThemeDirUri(applicationContext, currentUri) ?: themeUri
            } else {
                themeUri
            }
            DynamicThemeManager.refreshIfNeededAsync(applicationContext, serviceScope, resolvedThemeUri) {
                patchGroupArtworkFromThemeCache()
            }
        }

        val sessionIntent = packageManager?.getLaunchIntentForPackage(packageName)
        val sessionActivityPendingIntent = sessionIntent?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }

        // Wire native transport callbacks from GTRadioPlayer
        radioPlayer.onTransportPlay = {
            handlePlay()
        }
        radioPlayer.onTransportPause = {
            handlePause()
        }
        radioPlayer.onTransportStop = {
            handleStop()
        }
        radioPlayer.onTransportSkipNext = {
            handleSkipNext()
        }
        radioPlayer.onTransportSkipPrevious = {
            handleSkipPrevious()
        }
        radioPlayer.onTransportSetRepeatMode = { playerRepeatMode ->
            repeatMode = TracklistContract.fromPlayerRepeatMode(playerRepeatMode)
            radioPlayer.syncTracklistRepeatMode(TracklistContract.toPlayerRepeatMode(repeatMode))
            if (::mediaLibrarySession.isInitialized) {
                mediaLibrarySession.setSessionExtras(buildSessionExtras())
            }
        }

        val sessionBuilder = MediaLibrarySession.Builder(this, radioPlayer, LibraryCallback())
        if (sessionActivityPendingIntent != null) {
            sessionBuilder.setSessionActivity(sessionActivityPendingIntent)
        }
        mediaLibrarySession = sessionBuilder.build()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(NOW_PLAYING_CHANNEL_ID)
                .setChannelName(R.string.notification_channel)
                .setNotificationId(NOW_PLAYING_NOTIFICATION_ID)
                .build()
        )
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? {
        return mediaLibrarySession
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                .add(SessionCommand(ACTION_PLAY_MEDIA_ID, Bundle.EMPTY))
                .add(SessionCommand(ACTION_SEEK_TO, Bundle.EMPTY))
                .add(SessionCommand(TracklistContract.ACTION_TOGGLE_SHUFFLE, Bundle.EMPTY))
                .add(SessionCommand(TracklistContract.ACTION_CYCLE_REPEAT, Bundle.EMPTY))
                .add(SessionCommand(TracklistContract.ACTION_SEEK_BACK_15, Bundle.EMPTY))
                .add(SessionCommand(TracklistContract.ACTION_SEEK_FORWARD_15, Bundle.EMPTY))
                .add(SessionCommand(ACTION_RELOAD_LIBRARY, Bundle.EMPTY))
                .add(SessionCommand(SleepTimerLogic.ACTION_SET_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(SleepTimerLogic.ACTION_CANCEL_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(RadioConfIni.ACTION_UPDATE_SERIES_CONFIG, Bundle.EMPTY))
                .add(SessionCommand("setActiveStationGroupId", Bundle.EMPTY))
                .add(SessionCommand("setStreamMuted", Bundle.EMPTY))
                .build()
            val playerCommands = session.player.availableCommands.buildUpon()
                .add(Player.COMMAND_PLAY_PAUSE)
                .add(Player.COMMAND_STOP)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
                .add(Player.COMMAND_GET_CURRENT_MEDIA_ITEM)
                .add(Player.COMMAND_GET_METADATA)
                .add(Player.COMMAND_GET_TIMELINE)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands)
                .setAvailablePlayerCommands(playerCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                ACTION_PLAY_MEDIA_ID -> {
                    val mediaId = args.getString("media_id") ?: ""
                    if (mediaId.isNotBlank()) {
                        playMediaId(mediaId, args)
                    }
                }
                ACTION_SEEK_TO -> {
                    val posMs = args.getLong("position_ms", -1L)
                    if (posMs >= 0L) {
                        radioPlayer.seekToMs(posMs)
                    }
                }
                TracklistContract.ACTION_SEEK_BACK_15 -> {
                    if (playbackMode == PlaybackMode.TRACKLIST) {
                        val pos = radioPlayer.getCurrentTrackPosition()
                        radioPlayer.seekToMs((pos - 15_000L).coerceAtLeast(0L))
                    }
                }
                TracklistContract.ACTION_SEEK_FORWARD_15 -> {
                    if (playbackMode == PlaybackMode.TRACKLIST) {
                        val pos = radioPlayer.getCurrentTrackPosition()
                        val dur = radioPlayer.getDurationMs()
                        val target = if (dur > 0L) (pos + 15_000L).coerceAtMost(dur) else pos + 15_000L
                        radioPlayer.seekToMs(target)
                    }
                }
                "setActiveStationGroupId" -> {
                    val groupId = args.getString("stationGroupId")
                    val groupChanged = groupId != activeStationGroupId
                    activeStationGroupId = groupId
                    if (groupChanged) {
                        cancelNeighborPrewarm(discardSnapshots = true)
                    }
                    val targetGroup = groupId?.let { getStationGroup(it) }
                    if (targetGroup != null) {
                        launchPrewarmIfNeeded(targetGroup)
                    }
                }
                "setStreamMuted" -> {
                    val muted = args.getBoolean("muted", false)
                    radioPlayer.setStreamMuted(muted)
                }
                TracklistContract.ACTION_TOGGLE_SHUFFLE -> {
                    shuffleEnabled = !shuffleEnabled
                    tracklistPlayedIndices.clear()
                    if (activeTracklistIndex >= 0) tracklistPlayedIndices.add(activeTracklistIndex)
                    session.setSessionExtras(buildSessionExtras())
                }
                TracklistContract.ACTION_CYCLE_REPEAT -> {
                    repeatMode = TracklistContract.cycleRepeatMode(repeatMode)
                    radioPlayer.syncTracklistRepeatMode(TracklistContract.toPlayerRepeatMode(repeatMode))
                    session.setSessionExtras(buildSessionExtras())
                }
                ACTION_RELOAD_LIBRARY -> {
                    reloadLibrary()
                }
                SleepTimerLogic.ACTION_SET_SLEEP_TIMER -> {
                    val modeName = args.getString(SleepTimerLogic.EXTRA_SLEEP_MODE)
                    val mode = runCatching { SleepTimerMode.valueOf(modeName ?: "") }.getOrDefault(SleepTimerMode.OFF)
                    when (mode) {
                        SleepTimerMode.DURATION -> {
                            val durMs = args.getLong(SleepTimerLogic.EXTRA_SLEEP_DURATION_MS, 0L)
                            setSleepTimerDuration(durMs)
                        }
                        SleepTimerMode.END_OF_TRACK -> setSleepTimerEndOfTrack()
                        SleepTimerMode.OFF -> cancelSleepTimer()
                    }
                }
                SleepTimerLogic.ACTION_CANCEL_SLEEP_TIMER -> {
                    cancelSleepTimer()
                }
                RadioConfIni.ACTION_UPDATE_SERIES_CONFIG -> {
                    handleUpdateSeriesConfig(args)
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val rootItem = MediaItem.Builder()
                .setMediaId("root")
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle("Root")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build()
                )
                .build()
            return Futures.immediateFuture(LibraryResult.ofItem(rootItem, params))
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
            val future = SettableFuture.create<LibraryResult<ImmutableList<MediaItem>>>()
            val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
            val currentUri = sharedPref?.getString(getString(R.string.radio_folders_uri_key), "") ?: ""

            serviceScope.launch(Dispatchers.IO) {
                try {
                    ensureGroupsLoadedSync(currentUri)
                    val items: List<MediaItem> = when {
                        parentId == TracklistContract.ROOT_ID -> buildTracklistRootItems()
                        parentId.startsWith(TracklistContract.GROUP_PREFIX) -> {
                            val rawGroupId = parentId.removePrefix(TracklistContract.GROUP_PREFIX)
                            buildTracklistGroupStations(rawGroupId)
                        }
                        parentId.startsWith(TracklistContract.STATION_PREFIX) -> {
                            val rawStationId = parentId.removePrefix(TracklistContract.STATION_PREFIX)
                            buildTracklistStationSongs(rawStationId)
                        }
                        parentId.startsWith(TracklistContract.TALK_SHOW_PREFIX) -> {
                            val payload = parentId.removePrefix(TracklistContract.TALK_SHOW_PREFIX)
                            buildTracklistTalkShowEpisodes(payload)
                        }
                        parentId.startsWith(TracklistContract.PODCAST_SHOW_PREFIX) -> {
                            val payload = parentId.removePrefix(TracklistContract.PODCAST_SHOW_PREFIX)
                            buildTracklistPodcastShowEpisodes(payload)
                        }
                        parentId.isBlank() || parentId == "root" -> {
                            synchronized(this@GTRadioMusicService) {
                                stationGroups.map { it.mediaItem }
                            }
                        }
                        else -> {
                            val group = synchronized(this@GTRadioMusicService) {
                                stationGroups.find { it.mediaItem.mediaId == parentId }
                            }
                            if (group != null && group.isIndexing) {
                                group.rpf9IndexDeferred?.await()
                            }
                            group?.stationList ?: emptyList()
                        }
                    }
                    future.set(LibraryResult.ofItemList(items, params))
                } catch (e: Exception) {
                    GTRadioLogger.log("GTRadioMusicService: onGetChildren failed for $parentId", e)
                    future.set(LibraryResult.ofError(LibraryResult.RESULT_ERROR_UNKNOWN))
                }
            }
            return future
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> {
            val item = fullStationList.find { it.mediaId == mediaId }
                ?: stationGroups.find { it.mediaItem.mediaId == mediaId }?.mediaItem
            return if (item != null) {
                Futures.immediateFuture(LibraryResult.ofItem(item, null))
            } else {
                Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE))
            }
        }

        override fun onSetMediaItems(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val target = mediaItems.getOrNull(startIndex) ?: mediaItems.firstOrNull()
            if (target != null && target.mediaId.isNotBlank()) {
                playMediaId(target.mediaId, Bundle.EMPTY)
            }
            return Futures.immediateFuture(
                MediaSession.MediaItemsWithStartPosition(
                    mediaItems,
                    startIndex,
                    startPositionMs
                )
            )
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
            val currentUri = sharedPref?.getString(getString(R.string.radio_folders_uri_key), "") ?: ""

            serviceScope.launch(Dispatchers.IO) {
                try {
                    ensureGroupsLoadedSync(currentUri)

                    val lastMode = playbackPrefs.getString("last_playback_mode", "RADIO") ?: "RADIO"
                    val lastMediaId = playbackPrefs.getString("last_media_id", "") ?: ""
                    val lastGroupId = playbackPrefs.getString("last_group_id", "") ?: ""

                    if (lastMediaId.isNotBlank()) {
                        withContext(Dispatchers.Main.immediate) {
                            playMediaId(lastMediaId, Bundle().apply {
                                putString("stationGroupId", lastGroupId)
                            })
                        }
                    }

                    val resolvedItem = fullStationList.find { it.mediaId == lastMediaId }
                        ?: fullStationList.firstOrNull()
                    if (resolvedItem != null) {
                        future.set(
                            MediaSession.MediaItemsWithStartPosition(
                                listOf(resolvedItem),
                                0,
                                0L
                            )
                        )
                    } else {
                        future.set(
                            MediaSession.MediaItemsWithStartPosition(
                                emptyList(),
                                0,
                                0L
                            )
                        )
                    }
                    GTRadioLogger.log("GTRadioMusicService: onPlaybackResumption resolved mode=$lastMode, mediaId=$lastMediaId")
                } catch (e: Exception) {
                    GTRadioLogger.log("GTRadioMusicService: onPlaybackResumption failed", e)
                    future.set(MediaSession.MediaItemsWithStartPosition(emptyList(), 0, 0L))
                }
            }
            return future
        }
    }

    private fun persistPlaybackState() {
        val editor = playbackPrefs.edit()
        editor.putString("last_playback_mode", playbackMode.name)
        val mediaIdToSave = when (playbackMode) {
            PlaybackMode.TRACKLIST -> {
                if (isTalkPlayback) {
                    val ep = activeTalkEpisodes.getOrNull(activeTalkIndex)
                    if (ep != null && activeTracklistStationId != null) {
                        if (ep.isPodcast || isPodcastPlayback) {
                            TracklistContract.PODCAST_EPISODE_PREFIX + (activePodcastGroupId ?: activeTracklistStationId) + "::" + ep.showId + "::" + ep.episodeKey
                        } else {
                            TracklistContract.TALK_EPISODE_PREFIX + activeTracklistStationId + "::" + ep.showId + "::" + ep.episodeKey
                        }
                    } else ""
                } else {
                    val track = activeTracklistTracks.getOrNull(activeTracklistIndex)
                    if (track != null && activeTracklistStationId != null) {
                        TracklistContract.SONG_PREFIX + activeTracklistStationId + "::" + track.id
                    } else ""
                }
            }
            PlaybackMode.RADIO -> activeStation?.mediaId ?: ""
        }
        editor.putString("last_media_id", mediaIdToSave)
        editor.putString("last_group_id", activeStationGroupId ?: "")
        editor.putString("last_station_id", activeStation?.mediaId ?: activeTracklistStationId ?: "")
        editor.apply()
    }

    private fun buildSessionExtras(): Bundle {
        return Bundle().apply {
            putString(TracklistContract.EXTRA_PLAYBACK_MODE, playbackMode.name)
            putBoolean(TracklistContract.EXTRA_SHUFFLE_ENABLED, shuffleEnabled)
            putInt(TracklistContract.EXTRA_REPEAT_MODE, repeatMode)
            putString(TracklistContract.EXTRA_STATION_GROUP_ID, activeStationGroupId ?: "")
            putBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, playbackMode == PlaybackMode.TRACKLIST && isTalkPlayback)
            putBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, playbackMode == PlaybackMode.TRACKLIST && isTalkPlayback && isPodcastPlayback)
            if (playbackMode == PlaybackMode.TRACKLIST) {
                if (isTalkPlayback) {
                    val currentEp = activeTalkEpisodes.getOrNull(activeTalkIndex)
                    val epTitle = currentEp?.let {
                        when {
                            it.isPodcast -> it.episodeTitle
                            it.episodeTitle.equals("Full Episode", ignoreCase = true) -> it.showTitle
                            else -> "${it.showTitle} — ${it.episodeTitle}"
                        }
                    } ?: ""
                    putString(TracklistContract.EXTRA_STATION_ID, activeTracklistStationId ?: "")
                    putString(TracklistContract.EXTRA_TRACK_ID, currentEp?.episodeKey ?: "")
                    putString(TracklistContract.EXTRA_TRACK_TITLE, epTitle)
                    putString(TracklistContract.EXTRA_TRACK_ARTIST, currentEp?.host?.ifBlank { currentEp.stationLabel } ?: "")
                    putString(TracklistContract.EXTRA_TRACK_ALBUM, currentEp?.stationLabel ?: "")
                    putInt(TracklistContract.EXTRA_TRACK_INDEX, activeTalkIndex)
                    putInt(TracklistContract.EXTRA_TRACK_COUNT, activeTalkEpisodes.size)
                } else {
                    val currentTrack = activeTracklistTracks.getOrNull(activeTracklistIndex)
                    putString(TracklistContract.EXTRA_STATION_ID, activeTracklistStationId ?: "")
                    putString(TracklistContract.EXTRA_TRACK_ID, currentTrack?.id ?: "")
                    putString(TracklistContract.EXTRA_TRACK_TITLE, currentTrack?.title ?: "")
                    putString(TracklistContract.EXTRA_TRACK_ARTIST, currentTrack?.artist ?: "")
                    putString(TracklistContract.EXTRA_TRACK_ALBUM, currentTrack?.stationName ?: "")
                    putInt(TracklistContract.EXTRA_TRACK_INDEX, activeTracklistIndex)
                    putInt(TracklistContract.EXTRA_TRACK_COUNT, activeTracklistTracks.size)
                }
                val playerDur = radioPlayer.getDurationMs()
                val fallbackDur = if (isTalkPlayback) {
                    if (isPodcastPlayback) {
                        activePodcastShow?.episodes?.getOrNull(activeTalkIndex)?.durationMs
                            ?: activeTalkEpisodes.getOrNull(activeTalkIndex)?.durationSec?.toLong()?.times(1000L)
                            ?: 0L
                    } else {
                        activeTalkEpisodes.getOrNull(activeTalkIndex)?.durationSec?.toLong()?.times(1000L) ?: 0L
                    }
                } else {
                    0L
                }
                val dur = when {
                    playerDur > 0L && fallbackDur > 0L && playerDur + 2_000L < fallbackDur -> fallbackDur
                    playerDur > 0L -> playerDur
                    else -> fallbackDur
                }
                putLong(TracklistContract.EXTRA_DURATION_MS, dur.coerceAtLeast(0L))
            } else {
                putString(TracklistContract.EXTRA_STATION_ID, activeStation?.mediaId ?: "")
            }
        }
    }

    private fun handlePlay() {
        if (playbackMode == PlaybackMode.TRACKLIST) {
            if (exoPlayer.playbackState == Player.STATE_READY || exoPlayer.playbackState == Player.STATE_BUFFERING) {
                val activeSt: Any? = if (isTalkPlayback) {
                    if (isPodcastPlayback) null else activeTalkStation
                } else {
                    activeTracklistStation
                }
                updateRpf3PolishEngineScope(activeSt is Rpf3RadioStation, "tracklist_resume")
                radioPlayer.playInternal()
                if (!isTalkPlayback) {
                    RadioTelemetryBridge.setSongClockRunning(
                        isRunning = true,
                        explicitPosMs = radioPlayer.getCurrentTrackPosition()
                    )
                }
                mediaLibrarySession.setSessionExtras(buildSessionExtras())
            } else if (exoPlayer.playbackState == Player.STATE_IDLE || exoPlayer.playbackState == Player.STATE_ENDED) {
                if (isTalkPlayback) {
                    if (activeTalkIndex in activeTalkEpisodes.indices) {
                        playTalkEpisodeAtIndex(activeTalkIndex)
                    } else if (activeTalkEpisodes.isNotEmpty()) {
                        playTalkEpisodeAtIndex(0)
                    }
                } else if (activeTracklistIndex in activeTracklistTracks.indices) {
                    playTracklistTrack(activeTracklistIndex)
                } else if (activeTracklistTracks.isNotEmpty()) {
                    playTracklistTrack(0)
                }
            } else if (activeTracklistIndex in activeTracklistTracks.indices) {
                playTracklistTrack(activeTracklistIndex)
            }
            return
        }

        if (activeStation == null) {
            val group = (activeStationGroupId?.let { getStationGroup(it) })
                ?: (fullStationList.firstOrNull()?.mediaId?.let { getStationGroupContainingMedia(it) })
                ?: return
            val firstStation = group.stationList.firstOrNull() ?: return
            withStationReadyOnMain(group, firstStation.mediaId) { st ->
                startStationWithTuningNoise(group, st, 0, trigger = "play")
            }
            return
        }

        val currentSt = activeStation ?: return
        val group = (activeStationGroupId?.let { getStationGroup(it) })
            ?: getStationGroup(currentSt.stationGroupId)
            ?: getStationGroupContainingMedia(currentSt.mediaId)
            ?: return
        val stationIndex = group.getStationIndex(currentSt.mediaId)
        startStationWithTuningNoise(group, currentSt, stationIndex, trigger = "play")
    }

    fun playMediaId(mediaId: String, extras: Bundle?) {
        if (mediaId.isBlank()) return

        RadioTelemetryBridge.setTuningOrPreparing(true)
        radioPlayer.setTransitionLoading(true)

        if (mediaId.startsWith(TracklistContract.SONG_PREFIX)) {
            cancelPendingSeamlessSwitch(restoreFadeGain = true)
            cancelNeighborPrewarm(discardSnapshots = true)
            val (stationId, trackId) = TracklistContract.parseSongMediaId(mediaId) ?: return

            val group = getStationGroupContainingMedia(stationId) ?: return
            val stationIconUri = group.stationList.find { it.mediaId == stationId }?.mediaMetadata?.artworkUri
            val cachedCatalogTracks = TracklistCatalogCache.getCachedStationTracks(stationId)
            val previewTrack = cachedCatalogTracks?.find { it.id.equals(trackId, ignoreCase = true) }
                ?: cachedCatalogTracks?.firstOrNull()
            if (previewTrack != null) {
                // Publish fast text preview on Main (never run synchronous JPEG compression on Main)
                val previewMeta = buildStationMediaMetadata(
                    mediaId = mediaId,
                    title = previewTrack.title,
                    subtitle = "${previewTrack.artist} • ${previewTrack.stationName}",
                    artist = previewTrack.artist,
                    albumArtist = previewTrack.stationName,
                    stationTitle = previewTrack.stationName,
                    groupTitle = previewTrack.stationName,
                    art = null,
                    isSong = true,
                    durationMs = -1L,
                    isTracklistMode = true,
                    artworkUri = stationIconUri
                )
                radioPlayer.updateSessionMetadata(previewMeta)
            }

            // Never construct stations or call getCleanTracks() synchronously on Main (eliminates 250-380ms PerformClick stalls).
            val cachedStation = stationCache[stationId] as? TracklistCapableStation
            if (cachedStation == null || cachedCatalogTracks.isNullOrEmpty()) {
                val reqGen = tracklistRequestGen.incrementAndGet()
                serviceScope.launch(Dispatchers.IO) {
                    prewarmRpf9IndexOnceOnIo(group)
                    val loadedStation = getRadioStation(group, stationId) as? TracklistCapableStation ?: return@launch
                    val resolvedTracks = cachedCatalogTracks?.takeIf { it.isNotEmpty() }
                        ?: loadedStation.getCleanTracks()
                    withContext(Dispatchers.Main.immediate) {
                        if (tracklistRequestGen.get() == reqGen) {
                            startTracklistSongOnMain(loadedStation, stationId, resolvedTracks, trackId)
                        }
                    }
                }
                return
            }

            startTracklistSongOnMain(cachedStation, stationId, cachedCatalogTracks, trackId)
            return
        }

        if (mediaId.startsWith(TracklistContract.TALK_EPISODE_PREFIX)) {
            cancelPendingSeamlessSwitch(restoreFadeGain = true)
            cancelNeighborPrewarm(discardSnapshots = true)
            val (stationId, showId, audioKey) = TracklistContract.parseTalkEpisodeMediaId(mediaId) ?: return

            val group = getStationGroupContainingMedia(stationId) ?: return
            if (!isTalkSupportedGroup(group)) return
            val reqGen = tracklistRequestGen.incrementAndGet()
            serviceScope.launch(Dispatchers.IO) {
                TalkShowRepository.ensureLoaded(applicationContext)
                BroadcastAtmosphereClock.ensureEraRegionsLoaded(applicationContext)
                prewarmRpf9IndexOnceOnIo(group)
                val station = getRadioStation(group, stationId) as? TalkTracklistCapableStation ?: return@launch
                val show = resolveTalkShowById(station, showId, allowIoLoad = true) ?: return@launch
                val availableEps = resolveAvailableShowEpisodes(station, show)
                if (availableEps.isEmpty()) return@launch

                val episodeItems = availableEps.map { ep ->
                    TalkEpisodeItem(
                        showId = show.showId,
                        episodeKey = ep.audioKey,
                        showTitle = show.showTitle,
                        episodeTitle = ep.episodeTitle,
                        host = show.host,
                        guests = ep.guests,
                        stationLabel = show.stationLabel,
                        durationSec = station.getTalkEpisodeDurationSec(ep.audioKey) ?: ep.durationSec,
                        description = ep.description
                    )
                }
                withContext(Dispatchers.Main.immediate) {
                    if (tracklistRequestGen.get() != reqGen) return@withContext
                    val departingStation = activeStation
                    activeStation = null
                    departingStation?.stop()

                    activeTracklistStation?.stopCleanTrackPlayback()
                    activeTracklistStation = null
                    activeTracklistTracks = emptyList()
                    activeTracklistIndex = -1
                    if (isPodcastPlayback) {
                        Rpf9StreamingDataSource.clearSeekableCache()
                    }
                    isPodcastPlayback = false
                    activePodcastGroupId = null
                    activePodcastSeriesIndex = null
                    activePodcastShow = null
                    if (activeTalkStation !== station) {
                        activeTalkStation?.stopTalkEpisodePlayback()
                    }

                    DynamicThemeManager.stopTuningNoise("talk_start")
                    radioPlayer.setStreamMuted(false)
                    radioPlayer.isTracklistMode = true
                    radioPlayer.hasActiveQueueOrStation = true
                    playbackMode = PlaybackMode.TRACKLIST
                    isTalkPlayback = true
                    activeTalkStation = station
                    activeTracklistStationId = stationId
                    activeTalkEpisodes = episodeItems
                    radioPlayer.notifyAvailableCommandsChanged()

                    val targetIdx = episodeItems.indexOfFirst {
                        it.episodeKey.equals(audioKey, ignoreCase = true) ||
                            it.episodeKey.removeSuffix(".awc").equals(audioKey.removeSuffix(".awc"), ignoreCase = true)
                    }.coerceAtLeast(0)
                    playTalkEpisodeAtIndex(targetIdx)
                }
            }
            return
        }

        if (mediaId.startsWith(TracklistContract.PODCAST_EPISODE_PREFIX)) {
            cancelPendingSeamlessSwitch(restoreFadeGain = true)
            cancelNeighborPrewarm(discardSnapshots = true)
            val (rawGroupId, channelId, episodeKey) = TracklistContract.parsePodcastEpisodeMediaId(mediaId) ?: return

            val group = getStationGroup(rawGroupId) ?: return
            if (!group.isRpf9Group) return
            if (group.rpf9SeriesIndex == null || !TalkShowRepository.isLoaded()) {
                val reqGen = tracklistRequestGen.incrementAndGet()
                serviceScope.launch(Dispatchers.IO) {
                    TalkShowRepository.ensureLoaded(applicationContext)
                    BroadcastAtmosphereClock.ensureEraRegionsLoaded(applicationContext)
                    prewarmRpf9IndexOnceOnIo(group)
                    if (group.rpf9SeriesIndex != null) {
                        withContext(Dispatchers.Main.immediate) {
                            if (tracklistRequestGen.get() == reqGen) {
                                playMediaId(mediaId, extras)
                            }
                        }
                    }
                }
                return
            }
            val rpf9Index = group.rpf9SeriesIndex ?: return
            val show = rpf9Index.getPodcastByChannelId(channelId) ?: return
            if (show.episodes.isEmpty()) return

            val enrichmentShow = TalkShowRepository.getCachedShowById(
                TalkShowRepository.rpf9PodcastShowId(show.channelId)
            )
            val showHost = enrichmentShow?.host?.trim().orEmpty()
            val episodeItems = show.episodes.mapIndexed { idx, clip ->
                val resolved = Rpf9MetadataRepository.resolvePodcastEpisodeMeta(rpf9Index, show, idx)
                val enrichmentEp = TalkShowRepository.findCachedPodcastEpisode(
                    channelId = show.channelId,
                    trackId = resolved.trackId,
                    episodeOrder = idx + 1
                )
                TalkEpisodeItem(
                    showId = show.channelId,
                    episodeKey = clip.clipTrackId(),
                    showTitle = show.displayName,
                    episodeTitle = resolved.title,
                    host = showHost.ifBlank { resolved.artist },
                    guests = enrichmentEp?.guests?.trim().orEmpty(),
                    stationLabel = show.displayName,
                    durationSec = ((clip.durationMs + 500L) / 1000L).toInt(),
                    description = enrichmentEp?.description?.trim().orEmpty(),
                    isPodcast = true
                )
            }

            val departingStation = activeStation
            activeStation = null
            departingStation?.stop()

            activeTracklistStation?.stopCleanTrackPlayback()
            activeTracklistStation = null
            activeTracklistTracks = emptyList()
            activeTracklistIndex = -1
            activeTalkStation?.stopTalkEpisodePlayback()
            activeTalkStation = null

            DynamicThemeManager.stopTuningNoise("podcast_start")
            radioPlayer.setStreamMuted(false)
            radioPlayer.isTracklistMode = true
            radioPlayer.hasActiveQueueOrStation = true
            playbackMode = PlaybackMode.TRACKLIST
            isTalkPlayback = true
            isPodcastPlayback = true
            activePodcastGroupId = rawGroupId
            activePodcastSeriesIndex = rpf9Index
            activePodcastShow = show
            activeTracklistStationId = rawGroupId
            activeTalkEpisodes = episodeItems
            radioPlayer.notifyAvailableCommandsChanged()

            val targetIdx = episodeItems.indexOfFirst {
                it.episodeKey.equals(episodeKey, ignoreCase = true)
            }.coerceAtLeast(0)
            playTalkEpisodeAtIndex(targetIdx)
            return
        }

        val targetItem = fullStationList.find { it.mediaId == mediaId }
        if (targetItem != null) {
            val targetArtUri = targetItem.mediaMetadata.artworkUri
            val targetArt = DynamicThemeManager.getCachedBitmap(targetArtUri, 512)
            val previewMeta = buildStationMediaMetadata(
                mediaId = targetItem.mediaId,
                title = targetItem.mediaMetadata.title?.toString() ?: "",
                subtitle = targetItem.mediaMetadata.subtitle?.toString() ?: "",
                artist = targetItem.mediaMetadata.artist?.toString() ?: "",
                albumArtist = "",
                stationTitle = targetItem.mediaMetadata.title?.toString() ?: "",
                groupTitle = targetItem.mediaMetadata.albumTitle?.toString() ?: "",
                art = targetArt,
                isSong = false,
                durationMs = -1L
            )
            radioPlayer.updateSessionMetadata(previewMeta)

            if (targetArt == null && targetArtUri != null) {
                val targetMediaId = targetItem.mediaId
                val token = stationSwitchToken
                serviceScope.launch(Dispatchers.IO) {
                    val loaded = DynamicThemeManager.loadBitmap(applicationContext, targetArtUri, 512)
                    if (loaded != null) {
                        withContext(Dispatchers.Main.immediate) {
                            if (token == stationSwitchToken && activeStation?.mediaId == targetMediaId) {
                                val updatedMeta = buildStationMediaMetadata(
                                    mediaId = targetMediaId,
                                    title = targetItem.mediaMetadata.title?.toString() ?: "",
                                    subtitle = targetItem.mediaMetadata.subtitle?.toString() ?: "",
                                    artist = targetItem.mediaMetadata.artist?.toString() ?: "",
                                    albumArtist = "",
                                    stationTitle = targetItem.mediaMetadata.title?.toString() ?: "",
                                    groupTitle = targetItem.mediaMetadata.albumTitle?.toString() ?: "",
                                    art = loaded,
                                    isSong = false,
                                    durationMs = -1L
                                )
                                radioPlayer.updateSessionMetadata(updatedMeta)
                            }
                        }
                    }
                }
            }
        }

        radioPlayer.setTransitionLoading(false)
        if (playbackMode == PlaybackMode.TRACKLIST) {
            activeTracklistStation?.stopCleanTrackPlayback()
            activeTracklistStation = null
            activeTracklistStationId = null
            activeTracklistTracks = emptyList()
            activeTracklistIndex = -1
            clearTalkPlaybackState()
            radioPlayer.stopCleanQueue()
            radioPlayer.isTracklistMode = false
            playbackMode = PlaybackMode.RADIO
            if (sleepTimerMode == SleepTimerMode.END_OF_TRACK) {
                cancelSleepTimer()
            }
        }

        val syncTitle = extras?.getString(TracklistContract.EXTRA_SYNC_TRACK_TITLE)?.trim().orEmpty()
        val syncHint = if (syncTitle.isNotEmpty()) {
            LiveSyncTrackHint(
                title = syncTitle,
                artist = extras?.getString(TracklistContract.EXTRA_SYNC_TRACK_ARTIST)?.trim().orEmpty(),
                offsetMs = extras?.getLong(TracklistContract.EXTRA_SYNC_OFFSET_MS, 0L) ?: 0L
            )
        } else {
            null
        }

        val group = getStationGroupContainingMedia(mediaId) ?: return
        withStationReadyOnMain(group, mediaId) { st ->
            if (syncHint != null) {
                st.discardNeighborPrewarm()
            }
            st.setPendingLiveSyncHint(syncHint)
            val stationIndex = group.getStationIndex(st.mediaId)
            startStationWithTuningNoise(group, st, stationIndex, trigger = "in_app")
        }
    }

    private fun handlePause() {
        cancelPendingSeamlessSwitch(restoreFadeGain = true)
        cancelNeighborPrewarm(discardSnapshots = true)
        RadioTelemetryBridge.setTuningOrPreparing(false)
        RadioTelemetryBridge.setPlaybackActive(false)
        radioPlayer.setTransitionLoading(false)
        if (playbackMode == PlaybackMode.TRACKLIST) {
            radioPlayer.pauseInternal()
            RadioTelemetryBridge.setSongClockRunning(
                isRunning = false,
                explicitPosMs = radioPlayer.getCurrentTrackPosition()
            )
            mediaLibrarySession.setSessionExtras(buildSessionExtras())
            return
        }

        val st = activeStation ?: return
        DynamicThemeManager.stopTuningNoise("pause")
        radioPlayer.setStreamMuted(false)
        st.stop()
        radioPlayer.pauseInternal()
        RadioTelemetryBridge.clearForStop()
    }

    @Volatile private var isHandlingStop = false

    private fun handleStop() {
        if (isHandlingStop) return
        isHandlingStop = true
        try {
            cancelPendingSeamlessSwitch(restoreFadeGain = true)
            cancelNeighborPrewarm(discardSnapshots = true)
            updateRpf3PolishEngineScope(false, "stop")
            RadioTelemetryBridge.setTuningOrPreparing(false)
            RadioTelemetryBridge.setPlaybackActive(false)
            Gen3StreamBlockCache.clear()
            Rpf9StreamingDataSource.clearSeekableCache()
            Rpf9StreamingDataSource.clearPrewarmCache()
            radioPlayer.setTransitionLoading(false)
            radioPlayer.hasActiveQueueOrStation = false
            radioPlayer.notifyAvailableCommandsChanged()
            if (playbackMode == PlaybackMode.TRACKLIST) {
                activeTracklistStation?.stopCleanTrackPlayback()
                activeTracklistStation = null
                activeTracklistStationId = null
                activeTracklistTracks = emptyList()
                activeTracklistIndex = -1
                clearTalkPlaybackState()
                radioPlayer.stopCleanQueue()
                RadioTelemetryBridge.clearForStop()
                mediaLibrarySession.setSessionExtras(buildSessionExtras())
                radioPlayer.updateSessionMetadata(MediaMetadata.EMPTY)
                return
            }

            val stationToStop = activeStation
            activeStation = null
            DynamicThemeManager.stopTuningNoise("stop")
            radioPlayer.setStreamMuted(false)
            stationToStop?.stop()
            radioPlayer.stopInternal()
            RadioTelemetryBridge.clearForStop()
            mediaLibrarySession.setSessionExtras(buildSessionExtras())
            radioPlayer.updateSessionMetadata(MediaMetadata.EMPTY)
        } finally {
            isHandlingStop = false
        }
    }

    private fun handleSkipNext() {
        if (playbackMode == PlaybackMode.TRACKLIST) {
            if (isTalkPlayback) {
                val nextIdx = TracklistRepeatController.resolveOnManualNext(
                    repeatMode = repeatMode,
                    currentIndex = activeTalkIndex,
                    itemCount = activeTalkEpisodes.size,
                    shuffleEnabled = false,
                    playedIndices = mutableListOf()
                )
                if (nextIdx != null) {
                    playTalkEpisodeAtIndex(nextIdx)
                }
                return
            }
            val nextIdx = TracklistRepeatController.resolveOnManualNext(
                repeatMode = repeatMode,
                currentIndex = activeTracklistIndex,
                itemCount = activeTracklistTracks.size,
                shuffleEnabled = shuffleEnabled,
                playedIndices = tracklistPlayedIndices
            )
            if (nextIdx != null) {
                playTracklistTrack(nextIdx)
            }
            return
        }

        val currentSt = activeStation
        val group = activePlaybackStationGroup
            ?: (currentSt?.stationGroupId?.let { getStationGroup(it) })
            ?: (currentSt?.let { getStationGroupContainingMedia(it.mediaId) })
            ?: (activeStationGroupId?.let { getStationGroup(it) })
            ?: (fullStationList.firstOrNull()?.mediaId?.let { getStationGroupContainingMedia(it) })
            ?: return

        if (group.stationList.isEmpty()) return
        val stationIndex = if (currentSt != null) group.getStationIndex(currentSt.mediaId) else -1
        val nextStationIndex = if (stationIndex >= 0) {
            if (stationIndex + 1 >= group.stationList.size) 0 else (stationIndex + 1)
        } else {
            0
        }

        val nextItem = group.stationList[nextStationIndex]
        radioPlayer.setTransitionLoading(true)
        val targetArtUri = nextItem.mediaMetadata.artworkUri
        val targetArt = DynamicThemeManager.getCachedBitmap(targetArtUri, 512)
        val previewMeta = buildStationMediaMetadata(
            mediaId = nextItem.mediaId,
            title = nextItem.mediaMetadata.title?.toString() ?: "",
            subtitle = nextItem.mediaMetadata.subtitle?.toString() ?: "",
            artist = nextItem.mediaMetadata.artist?.toString() ?: "",
            albumArtist = "",
            stationTitle = nextItem.mediaMetadata.title?.toString() ?: "",
            groupTitle = nextItem.mediaMetadata.albumTitle?.toString() ?: "",
            art = targetArt,
            isSong = false,
            durationMs = -1L
        )
        radioPlayer.updateSessionMetadata(previewMeta)

        if (targetArt == null && targetArtUri != null) {
            val currentStationId = nextItem.mediaId
            val token = stationSwitchToken
            serviceScope.launch(Dispatchers.IO) {
                val loaded = DynamicThemeManager.loadBitmap(applicationContext, targetArtUri, 512)
                if (loaded != null) {
                    withContext(Dispatchers.Main.immediate) {
                        if (token == stationSwitchToken && activeStation?.mediaId == currentStationId) {
                            val updatedMeta = buildStationMediaMetadata(
                                mediaId = currentStationId,
                                title = nextItem.mediaMetadata.title?.toString() ?: "",
                                subtitle = nextItem.mediaMetadata.subtitle?.toString() ?: "",
                                artist = nextItem.mediaMetadata.artist?.toString() ?: "",
                                albumArtist = "",
                                stationTitle = nextItem.mediaMetadata.title?.toString() ?: "",
                                groupTitle = nextItem.mediaMetadata.albumTitle?.toString() ?: "",
                                art = loaded,
                                isSong = false,
                                durationMs = -1L
                            )
                            radioPlayer.updateSessionMetadata(updatedMeta)
                        }
                    }
                }
            }
        }

        withStationReadyOnMain(group, nextItem.mediaId) { nextSt ->
            startStationWithTuningNoise(group, nextSt, nextStationIndex, trigger = "skip_next")
        }
    }

    private fun handleSkipPrevious() {
        if (playbackMode == PlaybackMode.TRACKLIST) {
            val curPos = radioPlayer.getCurrentTrackPosition()
            if (isTalkPlayback) {
                val prevIdx = TracklistRepeatController.resolveOnManualPrevious(
                    repeatMode = repeatMode,
                    currentIndex = activeTalkIndex,
                    itemCount = activeTalkEpisodes.size,
                    positionMs = curPos,
                    shuffleEnabled = false,
                    playedIndices = mutableListOf()
                )
                if (prevIdx == null) {
                    radioPlayer.seekToMs(0L)
                } else {
                    playTalkEpisodeAtIndex(prevIdx)
                }
                return
            }
            val prevIdx = TracklistRepeatController.resolveOnManualPrevious(
                repeatMode = repeatMode,
                currentIndex = activeTracklistIndex,
                itemCount = activeTracklistTracks.size,
                positionMs = curPos,
                shuffleEnabled = shuffleEnabled,
                playedIndices = tracklistPlayedIndices
            )
            if (prevIdx == null) {
                radioPlayer.seekToMs(0L)
            } else {
                playTracklistTrack(prevIdx)
            }
            return
        }

        val currentSt = activeStation
        val group = activePlaybackStationGroup
            ?: (currentSt?.stationGroupId?.let { getStationGroup(it) })
            ?: (currentSt?.let { getStationGroupContainingMedia(it.mediaId) })
            ?: (activeStationGroupId?.let { getStationGroup(it) })
            ?: (fullStationList.firstOrNull()?.mediaId?.let { getStationGroupContainingMedia(it) })
            ?: return

        if (group.stationList.isEmpty()) return
        val stationIndex = if (currentSt != null) group.getStationIndex(currentSt.mediaId) else -1
        val prevStationIndex = if (stationIndex >= 0) {
            if (stationIndex - 1 < 0) group.stationList.lastIndex else (stationIndex - 1)
        } else {
            0
        }

        val prevItem = group.stationList[prevStationIndex]
        radioPlayer.setTransitionLoading(true)
        val targetArtUri = prevItem.mediaMetadata.artworkUri
        val targetArt = DynamicThemeManager.getCachedBitmap(targetArtUri, 512)
        val previewMeta = buildStationMediaMetadata(
            mediaId = prevItem.mediaId,
            title = prevItem.mediaMetadata.title?.toString() ?: "",
            subtitle = prevItem.mediaMetadata.subtitle?.toString() ?: "",
            artist = prevItem.mediaMetadata.artist?.toString() ?: "",
            albumArtist = "",
            stationTitle = prevItem.mediaMetadata.title?.toString() ?: "",
            groupTitle = prevItem.mediaMetadata.albumTitle?.toString() ?: "",
            art = targetArt,
            isSong = false,
            durationMs = -1L
        )
        radioPlayer.updateSessionMetadata(previewMeta)

        if (targetArt == null && targetArtUri != null) {
            val currentStationId = prevItem.mediaId
            val token = stationSwitchToken
            serviceScope.launch(Dispatchers.IO) {
                val loaded = DynamicThemeManager.loadBitmap(applicationContext, targetArtUri, 512)
                if (loaded != null) {
                    withContext(Dispatchers.Main.immediate) {
                        if (token == stationSwitchToken && activeStation?.mediaId == currentStationId) {
                            val updatedMeta = buildStationMediaMetadata(
                                mediaId = currentStationId,
                                title = prevItem.mediaMetadata.title?.toString() ?: "",
                                subtitle = prevItem.mediaMetadata.subtitle?.toString() ?: "",
                                artist = prevItem.mediaMetadata.artist?.toString() ?: "",
                                albumArtist = "",
                                stationTitle = prevItem.mediaMetadata.title?.toString() ?: "",
                                groupTitle = prevItem.mediaMetadata.albumTitle?.toString() ?: "",
                                art = loaded,
                                isSong = false,
                                durationMs = -1L
                            )
                            radioPlayer.updateSessionMetadata(updatedMeta)
                        }
                    }
                }
            }
        }

        withStationReadyOnMain(group, prevItem.mediaId) { prevSt ->
            startStationWithTuningNoise(group, prevSt, prevStationIndex, trigger = "skip_prev")
        }
    }

    private fun startStationWithTuningNoise(
        group: StationGroup,
        station: RadioStation,
        stationIndex: Int,
        trigger: String = "in_app"
    ) {
        RadioTelemetryBridge.setTuningOrPreparing(true)
        cancelPendingSeamlessSwitch(restoreFadeGain = false)
        val switchToken = ++stationSwitchToken
        cancelNeighborPrewarm(discardSnapshots = false)
        val neighborIter = prewarmedNeighbors.iterator()
        while (neighborIter.hasNext()) {
            val prevNeighbor = neighborIter.next()
            if (prevNeighbor !== station) {
                prevNeighbor.discardNeighborPrewarm()
                neighborIter.remove()
            }
        }
        val switchStartTime = SystemClock.uptimeMillis()
        playerReadyForCurrentSwitch = false

        val departingStation = activeStation
        val noisePack = if (DynamicThemeManager.isThemeScanWarm()) {
            DynamicThemeManager.getCachedNoisePackForSeries(applicationContext, group.groupName)
        } else {
            DynamicThemeManager.findNoisePackForSeries(applicationContext, group.groupName)
        }
        val hasJson = noisePack?.hasThemeJson ?: false
        val soundCount = noisePack?.noiseSoundUris?.size ?: 0
        val isTuningNoiseMode = noisePack?.sfxMode.equals("tuning_noise", ignoreCase = true)
        val shouldPlayNoise = noisePack != null && hasJson && isTuningNoiseMode && soundCount > 0

        GTRadioLogger.log("[TUNE] Trigger: $trigger -> station '${station.stationName}' (index=$stationIndex) in series '${group.groupName}' | pack: matched=${noisePack != null}, hasJson=$hasJson, sfxMode=${noisePack?.sfxMode}, sounds=$soundCount")

        if (shouldPlayNoise) {
            radioPlayer.setTransitionLoading(true)
            radioPlayer.setSwitchFadeGainImmediate(1.0f)
            if (departingStation != null && departingStation !== station) {
                departingStation.stop()
            }

            activeStation = station
            activeStationGroupId = group.mediaItem.mediaId
            activePlaybackStationGroup = group

            val canCycle = group.stationList.size > 1
            radioPlayer.hasActiveQueueOrStation = true
            radioPlayer.updateNavigationCommands(canCycle, canCycle)

            radioPlayer.resetForStationSwitch(keepFadeMuted = false)
            radioPlayer.setStreamMuted(true)
            updateRpf3PolishEngineScope(station is Rpf3RadioStation, "radio_tune_noise:${station.stationName}")
            station.play()

            DynamicThemeManager.playTuningNoiseUntilReady(
                applicationContext,
                noisePack!!,
                isRadioReady = {
                    playerReadyForCurrentSwitch && radioPlayer.isExoPlayerReady()
                },
                onComplete = {
                    if (switchToken == stationSwitchToken) {
                        val elapsedMs = SystemClock.uptimeMillis() - switchStartTime
                        GTRadioLogger.log("[TUNE] Noise finished ($trigger) for '${station.stationName}' in ${elapsedMs}ms, unmuting stream")
                        radioPlayer.setStreamMuted(false)
                        if (activeStation?.mediaId == station.mediaId) {
                            radioPlayer.updateSessionMetadata(station.metadata)
                            radioPlayer.playInternal()
                            if (group.stationList.size > 1) {
                                pendingSwitchJob = serviceScope.launch(Dispatchers.Main.immediate) {
                                    awaitExoPlayerReadyForSwitch(timeoutMs = 3_000L, allowVoiceOnlyReady = false)
                                    if (switchToken == stationSwitchToken) {
                                        scheduleNeighborPrewarm(group, stationIndex, switchToken)
                                    }
                                }
                            }
                        }
                    }
                }
            )

            radioPlayer.updateSessionMetadata(station.metadata)
            radioPlayer.playInternal()
            mediaLibrarySession.setSessionExtras(buildSessionExtras())
            persistPlaybackState()
            return
        }

        val isOutgoingPlaying = !DynamicThemeManager.isPlayingTuningNoise() &&
            radioPlayer.radioPlaybackState == GTRadioPlayer.RadioState.PLAYING &&
            (radioPlayer.exoPlayer.playWhenReady || djVoiceOverlayPlayer.isPlaying)

        if (departingStation != null &&
            departingStation !== station &&
            isOutgoingPlaying &&
            station.supportsSeamlessPrepare
        ) {
            DynamicThemeManager.stopTuningNoise("seamless_switch")
            radioPlayer.setStreamMuted(false)
            radioPlayer.setTransitionLoading(false)
            if (radioPlayer.getSwitchFadeGain() < 1.0f) {
                radioPlayer.setSwitchFadeGainImmediate(1.0f)
            }

            pendingIncomingStation = station
            GTRadioLogger.log("[TUNE] Seamless prepare started for '${station.stationName}' (keeping '${departingStation.stationName}' playing)")

            station.prepareForSeamlessTakeOver(
                onReady = { commit ->
                    if (switchToken != stationSwitchToken) {
                        station.cancelSeamlessPrepare()
                        return@prepareForSeamlessTakeOver
                    }
                    pendingSwitchJob = serviceScope.launch(Dispatchers.Main.immediate) {
                        radioPlayer.fadeSwitchGain(0f, 50L)
                        if (switchToken != stationSwitchToken) {
                            station.cancelSeamlessPrepare()
                            return@launch
                        }
                        departingStation.stop()
                        radioPlayer.resetForStationSwitch(keepFadeMuted = true)
                        activeStation = station
                        activeStationGroupId = group.mediaItem.mediaId
                        activePlaybackStationGroup = group
                        pendingIncomingStation = null

                        val canCycle = group.stationList.size > 1
                        radioPlayer.hasActiveQueueOrStation = true
                        radioPlayer.updateNavigationCommands(canCycle, canCycle)

                        updateRpf3PolishEngineScope(station is Rpf3RadioStation, "radio_seamless_commit:${station.stationName}")
                        commit()
                        prewarmedNeighbors.remove(station)
                        radioPlayer.updateSessionMetadata(station.metadata)
                        mediaLibrarySession.setSessionExtras(buildSessionExtras())
                        persistPlaybackState()

                        awaitExoPlayerReadyForSwitch(timeoutMs = 350L, allowVoiceOnlyReady = true)
                        if (switchToken != stationSwitchToken) return@launch
                        radioPlayer.fadeSwitchGain(1.0f, 50L)
                        if (switchToken != stationSwitchToken) return@launch
                        val elapsedMs = SystemClock.uptimeMillis() - switchStartTime
                        GTRadioLogger.log("[TUNE] Seamless swap complete ($trigger) -> '${station.stationName}' in ${elapsedMs}ms")
                        if (group.stationList.size > 1) {
                            awaitExoPlayerReadyForSwitch(timeoutMs = 2_000L, allowVoiceOnlyReady = false)
                            if (switchToken == stationSwitchToken) {
                                scheduleNeighborPrewarm(group, stationIndex, switchToken)
                            }
                        }
                    }
                },
                onFailed = {
                    if (switchToken == stationSwitchToken) {
                        pendingIncomingStation = null
                        prewarmedNeighbors.remove(station)
                        radioPlayer.setSwitchFadeGainImmediate(1.0f)
                        radioPlayer.setTransitionLoading(true)
                        departingStation.stop()
                        radioPlayer.resetForStationSwitch(keepFadeMuted = false)
                        activeStation = station
                        activeStationGroupId = group.mediaItem.mediaId
                        activePlaybackStationGroup = group

                        val canCycle = group.stationList.size > 1
                        radioPlayer.hasActiveQueueOrStation = true
                        radioPlayer.updateNavigationCommands(canCycle, canCycle)

                        updateRpf3PolishEngineScope(station is Rpf3RadioStation, "radio_seamless_fallback:${station.stationName}")
                        station.play()
                        radioPlayer.updateSessionMetadata(station.metadata)
                        radioPlayer.playInternal()
                        mediaLibrarySession.setSessionExtras(buildSessionExtras())
                        persistPlaybackState()
                        if (canCycle) {
                            pendingSwitchJob = serviceScope.launch(Dispatchers.Main.immediate) {
                                awaitExoPlayerReadyForSwitch(timeoutMs = 4_000L, allowVoiceOnlyReady = false)
                                if (switchToken == stationSwitchToken) {
                                    scheduleNeighborPrewarm(group, stationIndex, switchToken)
                                }
                            }
                        }
                    }
                }
            )
            return
        }

        radioPlayer.setTransitionLoading(true)
        radioPlayer.setSwitchFadeGainImmediate(1.0f)
        if (departingStation != null && departingStation !== station) {
            departingStation.stop()
        }

        activeStation = station
        activeStationGroupId = group.mediaItem.mediaId
        activePlaybackStationGroup = group
        prewarmedNeighbors.remove(station)

        val canCycle = group.stationList.size > 1
        radioPlayer.hasActiveQueueOrStation = true
        radioPlayer.updateNavigationCommands(canCycle, canCycle)

        radioPlayer.resetForStationSwitch(keepFadeMuted = false)
        DynamicThemeManager.stopTuningNoise("no_noise_pack")
        radioPlayer.setStreamMuted(false)
        updateRpf3PolishEngineScope(station is Rpf3RadioStation, "radio_tune_direct:${station.stationName}")
        station.play()
        val elapsedMs = SystemClock.uptimeMillis() - switchStartTime
        GTRadioLogger.log("[TUNE] Play ($trigger) for '${station.stationName}' in ${elapsedMs}ms (no noise pack)")

        radioPlayer.updateSessionMetadata(station.metadata)
        radioPlayer.playInternal()
        mediaLibrarySession.setSessionExtras(buildSessionExtras())
        persistPlaybackState()
        if (canCycle) {
            pendingSwitchJob = serviceScope.launch(Dispatchers.Main.immediate) {
                awaitExoPlayerReadyForSwitch(timeoutMs = 4_000L, allowVoiceOnlyReady = false)
                if (switchToken == stationSwitchToken) {
                    scheduleNeighborPrewarm(group, stationIndex, switchToken)
                }
            }
        }
    }

    private fun startTracklistSongOnMain(
        station: TracklistCapableStation,
        stationId: String,
        tracks: List<TracklistTrack>,
        trackId: String
    ) {
        val departingStation = activeStation
        activeStation = null
        departingStation?.stop()

        DynamicThemeManager.stopTuningNoise("tracklist_start")
        radioPlayer.setStreamMuted(false)
        radioPlayer.isTracklistMode = true
        radioPlayer.hasActiveQueueOrStation = true
        playbackMode = PlaybackMode.TRACKLIST
        radioPlayer.notifyAvailableCommandsChanged()

        if (activeTracklistStation !== station) {
            activeTracklistStation?.stopCleanTrackPlayback()
        }
        clearTalkPlaybackState()
        activeTracklistStation = station
        activeTracklistStationId = stationId
        activeTracklistTracks = tracks
        val trackIndex = activeTracklistTracks.indexOfFirst { it.id.equals(trackId, ignoreCase = true) }
        val targetIndex = if (trackIndex >= 0) trackIndex else 0
        playTracklistTrack(targetIndex)
    }

    private fun playTracklistTrack(index: Int) {
        if (index !in activeTracklistTracks.indices) return
        val station = activeTracklistStation ?: return
        val track = activeTracklistTracks[index]
        val reqGen = tracklistRequestGen.incrementAndGet()
        RadioTelemetryBridge.setTuningOrPreparing(true)

        // Enter transition-loading BEFORE stopping previous queue so MediaLibraryService stays in
        // STATE_BUFFERING and never calls stopForeground() between Tracklist loops or skips.
        radioPlayer.setTransitionLoading(true)
        clearTalkPlaybackState()
        activeTracklistStation?.stopCleanTrackPlayback()
        activeTracklistStation?.stop()
        activeStation?.stop()
        radioPlayer.stopCleanQueue(preserveTransition = true)
        radioPlayer.isTracklistMode = true
        radioPlayer.syncTracklistRepeatMode(TracklistContract.toPlayerRepeatMode(repeatMode))
        lastPublishedTracklistMetaKey = null

        val skipArtLookup = track.skipAlbumArt || AlbumArtDownloader.shouldSkip(track.artist, track.title)
        val cachedArt = if (skipArtLookup) {
            null
        } else {
            AlbumArtDownloader.getMemoryCachedAlbumArt(track.artist, track.title)
        }
        // Publish lightweight text metadata immediately on Main; compress/fetch album art strictly on Dispatchers.IO
        publishTracklistMetadata(track, index, null, 0L)

        activeTracklistIndex = index
        if (index !in tracklistPlayedIndices) {
            tracklistPlayedIndices.add(index)
        }

        val canNav = activeTracklistTracks.size > 1
        radioPlayer.hasActiveQueueOrStation = true
        radioPlayer.updateNavigationCommands(canNav, canNav)

        val expectedIndex = index
        val expectedTrackId = track.id
        if (skipArtLookup) {
            GTRadioLogger.log("[ART] Instant skip (internal/untitled): ${track.artist} - ${track.title}")
        } else {
            serviceScope.launch(Dispatchers.IO) {
                val diskArt = cachedArt ?: AlbumArtDownloader.getCachedAlbumArt(applicationContext, track.artist, track.title)
                AlbumArtDownloader.getCachedAlbumName(applicationContext, track.artist, track.title)
                if (diskArt != null) {
                    compressArtworkToJpeg(diskArt) // Pre-warm compressed JPEG cache off Main
                    withContext(Dispatchers.Main.immediate) {
                        if (playbackMode == PlaybackMode.TRACKLIST &&
                            tracklistRequestGen.get() == reqGen &&
                            activeTracklistIndex == expectedIndex &&
                            activeTracklistTracks.getOrNull(expectedIndex)?.id == expectedTrackId
                        ) {
                            val dur = radioPlayer.getDurationMs()
                            publishTracklistMetadata(track, expectedIndex, diskArt, dur)
                        }
                    }
                    return@launch
                }
                val ok = AlbumArtDownloader.fetchEraAccurateArtSync(
                    context = applicationContext,
                    artist = track.artist,
                    songTitle = track.title,
                    preferredYear = track.maxYear,
                    maxYear = track.maxYear
                )
                if (ok) {
                    val newArt = AlbumArtDownloader.getCachedAlbumArt(applicationContext, track.artist, track.title)
                    if (newArt != null) {
                        compressArtworkToJpeg(newArt)
                        withContext(Dispatchers.Main.immediate) {
                            if (playbackMode == PlaybackMode.TRACKLIST &&
                                tracklistRequestGen.get() == reqGen &&
                                activeTracklistIndex == expectedIndex &&
                                activeTracklistTracks.getOrNull(expectedIndex)?.id == expectedTrackId
                            ) {
                                val dur = radioPlayer.getDurationMs()
                                publishTracklistMetadata(track, expectedIndex, newArt, dur)
                            }
                        }
                    }
                }
            }
        }

        if (tracklistRequestGen.get() != reqGen) return

        updateRpf3PolishEngineScope(station is Rpf3RadioStation, "tracklist_song:${station.stationName}")
        station.playCleanTrack(
            track.id,
            radioPlayer,
            onTrackFinished = {
                serviceScope.launch(Dispatchers.Main) {
                    if (tracklistRequestGen.get() == reqGen) {
                        onTracklistSongFinished()
                    }
                }
            },
            onMetadataReady = { dynTitle, dynArtist, _, dynMaxYear ->
                if (dynTitle.isNotBlank() &&
                    (dynTitle != track.title || dynArtist != track.artist) &&
                    playbackMode == PlaybackMode.TRACKLIST &&
                    tracklistRequestGen.get() == reqGen &&
                    activeTracklistIndex == index
                ) {
                    val dynTrack = track.copy(
                        title = dynTitle,
                        artist = dynArtist.ifBlank { track.artist },
                        maxYear = if (dynMaxYear > 0) dynMaxYear else track.maxYear
                    )
                    val dynArt = if (!dynTrack.skipAlbumArt &&
                        PreferenceManager.getDefaultSharedPreferences(applicationContext)
                            .getBoolean("download_album_art_enabled", true)
                    ) {
                        AlbumArtDownloader.getCachedAlbumArt(applicationContext, dynTrack.artist, dynTrack.title)
                    } else null
                    val curDur = radioPlayer.getDurationMs().takeIf { it > 0L } ?: 0L
                    publishTracklistMetadata(dynTrack, index, dynArt, curDur)
                }
            }
        )

        persistPlaybackState()
    }

    private fun publishTracklistMetadataIfChanged(
        track: TracklistTrack,
        index: Int,
        art: Bitmap?,
        durationMs: Long
    ): Boolean {
        val metaKey = "${activeTracklistStationId ?: ""}|${track.id}|$durationMs|${art != null}"
        if (lastPublishedTracklistMetaKey == metaKey) {
            return false
        }
        publishTracklistMetadata(track, index, art, durationMs)
        return true
    }

    private fun publishTracklistMetadata(
        track: TracklistTrack,
        index: Int,
        art: Bitmap?,
        durationMs: Long
    ) {
        lastPublishedTracklistMetaKey = "${activeTracklistStationId ?: ""}|${track.id}|$durationMs|${art != null}"
        val songMediaId = TracklistContract.buildSongMediaId(activeTracklistStationId ?: "", track.id)
        val stationIconUri = activeTracklistStation?.mediaItem?.mediaMetadata?.artworkUri
            ?: activeTracklistStationId?.let { stId ->
                fullStationList.find { it.mediaId == stId }?.mediaMetadata?.artworkUri
            }
        val meta = buildStationMediaMetadata(
            mediaId = songMediaId,
            title = track.title,
            subtitle = track.artist,
            artist = track.artist,
            albumArtist = "",
            stationTitle = track.stationName,
            groupTitle = "",
            art = art,
            isSong = true,
            durationMs = durationMs,
            isTracklistMode = true,
            artworkUri = stationIconUri
        )
        radioPlayer.updateSessionMetadata(meta)
        RadioTelemetryBridge.updateDjDucking(false)
        RadioTelemetryBridge.updatePlannedWeather(null)
        val isGen4Tracklist = activeTracklistStation is Rpf9RadioStation ||
            activeTracklistStation is Rpf9CollectionTracklistStation
        RadioTelemetryBridge.updateBroadcastState(
            era = if (isGen4Tracklist) SeriesEra.GEN4_RPF9 else null,
            segmentType = RadioSegmentType.Song,
            cueType = "TRACKLIST",
            isTalkStation = false,
            activeStationId = activeTracklistStationId,
            activeSubEra = if (isGen4Tracklist) "gen4_rpf9" else null
        )
        if (!isGen4Tracklist) {
            RadioTelemetryBridge.clearSongClock()
        }
        mediaLibrarySession.setSessionExtras(buildSessionExtras())
    }

    private fun onTracklistSongFinished() {
        if (playbackMode != PlaybackMode.TRACKLIST) return
        if (activeTracklistTracks.isEmpty()) return
        if (consumeEndOfTrackSleepTimerIfArmed()) return

        when (
            val decision = TracklistRepeatController.resolveOnTrackEnded(
                repeatMode = repeatMode,
                currentIndex = activeTracklistIndex,
                itemCount = activeTracklistTracks.size,
                shuffleEnabled = shuffleEnabled,
                playedIndices = tracklistPlayedIndices
            )
        ) {
            is TracklistQueueDecision.RepeatCurrent -> {
                val loopGen = tracklistRequestGen.get()
                val restarted = radioPlayer.restartCurrentCleanQueue {
                    serviceScope.launch(Dispatchers.Main) {
                        if (tracklistRequestGen.get() == loopGen) {
                            onTracklistSongFinished()
                        }
                    }
                }
                if (restarted) {
                    mediaLibrarySession.setSessionExtras(buildSessionExtras())
                } else {
                    playTracklistTrack(decision.index)
                }
            }
            is TracklistQueueDecision.AdvanceTo -> {
                playTracklistTrack(decision.index)
            }
            TracklistQueueDecision.StopQueue -> {
                activeTracklistStation?.stopCleanTrackPlayback()
                updateRpf3PolishEngineScope(false, "tracklist_song_queue_ended")
                radioPlayer.stopCleanQueue()
                mediaLibrarySession.setSessionExtras(buildSessionExtras())
            }
        }
    }

    private fun clearTalkPlaybackState() {
        activeTalkStation?.stopTalkEpisodePlayback()
        activeTalkStation = null
        if (isPodcastPlayback) {
            Rpf9StreamingDataSource.clearSeekableCache()
        }
        isPodcastPlayback = false
        activePodcastGroupId = null
        activePodcastSeriesIndex = null
        activePodcastShow = null
        activeTalkEpisodes = emptyList()
        activeTalkIndex = -1
        isTalkPlayback = false
    }

    /**
     * Resolves deterministic playback artwork URI for Podcasts and Talk Radio episodes in strict
     * priority order:
     * 1. Show custom `radioconf.ini` icon (or active Dynamic Theme if enabled)
     * 2. Parent station `radioconf.ini` icon
     * 3. Native RPF9 podcast/station cached icon URI
     */
    private fun resolveSpokenWordIconUri(
        isPodcast: Boolean,
        ep: TalkEpisodeItem,
        seriesGroup: StationGroup?,
        station: TalkTracklistCapableStation?,
        rpf9ArchiveId: String?,
        podcastShow: Rpf9PodcastShowEntry? = null
    ): Uri? {
        if (isPodcast) {
            val showKeys = arrayOf(
                podcastShow?.channelId ?: ep.showId,
                podcastShow?.displayName ?: ep.showTitle,
                ep.stationLabel
            )
            if (seriesGroup != null) {
                resolveSeriesItemIconUri(seriesGroup, rpf9ArchiveId, *showKeys)?.let { return it }
            }
            return resolveRpf9OrThemeIconUri(
                seriesTitle = seriesGroup?.groupName.orEmpty(),
                archiveId = rpf9ArchiveId,
                *showKeys
            )
        }

        // Talk Radio: (1) show custom radioconf.ini icon -> (2) parent station radioconf.ini icon -> (3) native RPF9 icon
        if (seriesGroup != null) {
            resolveSeriesItemIconUri(seriesGroup, rpf9ArchiveId, ep.showId, ep.showTitle)?.let { return it }
        }
        station?.mediaItem?.mediaMetadata?.artworkUri?.let { return it }
        if (seriesGroup != null) {
            resolveSeriesItemIconUri(seriesGroup, rpf9ArchiveId, ep.stationLabel)?.let { return it }
        }
        return resolveRpf9OrThemeIconUri(
            seriesTitle = seriesGroup?.groupName.orEmpty(),
            archiveId = rpf9ArchiveId,
            ep.showId,
            ep.showTitle,
            ep.stationLabel
        )
    }

    private fun playTalkEpisodeAtIndex(index: Int) {
        if (index !in activeTalkEpisodes.indices) return
        val ep = activeTalkEpisodes[index]
        val reqGen = tracklistRequestGen.incrementAndGet()
        RadioTelemetryBridge.setTuningOrPreparing(true)

        if (isPodcastPlayback || ep.isPodcast) {
            val seriesIndex = activePodcastSeriesIndex ?: return
            val show = activePodcastShow ?: return
            val clip = show.episodes.getOrNull(index) ?: return

            radioPlayer.setTransitionLoading(true)
            activeStation?.stop()
            radioPlayer.stopCleanQueue(preserveTransition = true)
            radioPlayer.isTracklistMode = true
            radioPlayer.syncTracklistRepeatMode(TracklistContract.toPlayerRepeatMode(repeatMode))

            activeTalkIndex = index
            val canPrev = activeTalkEpisodes.isNotEmpty()
            val canNext = index + 1 < activeTalkEpisodes.size || repeatMode == TracklistContract.REPEAT_MODE_ALL
            radioPlayer.hasActiveQueueOrStation = true
            radioPlayer.updateNavigationCommands(canNext, canPrev)

            val seriesGroup = activePodcastGroupId?.let { getStationGroup(it) }
            val seriesTitle = seriesGroup?.groupName ?: ""
            val iconUri = resolveSpokenWordIconUri(
                isPodcast = true,
                ep = ep,
                seriesGroup = seriesGroup,
                station = null,
                rpf9ArchiveId = seriesIndex.archiveId,
                podcastShow = show
            )
            val cachedArt = DynamicThemeManager.getCachedBitmap(iconUri, 512)
            publishTalkEpisodeMetadata(ep, seriesTitle, iconUri, cachedArt, clip.durationMs)

            if (cachedArt == null && iconUri != null) {
                serviceScope.launch(Dispatchers.IO) {
                    val loaded = DynamicThemeManager.loadBitmap(applicationContext, iconUri, 512)
                    if (loaded != null) {
                        withContext(Dispatchers.Main.immediate) {
                            if (playbackMode == PlaybackMode.TRACKLIST &&
                                isTalkPlayback &&
                                isPodcastPlayback &&
                                tracklistRequestGen.get() == reqGen &&
                                activeTalkIndex == index
                            ) {
                                val dur = radioPlayer.getDurationMs().takeIf { it > 0L } ?: clip.durationMs
                                publishTalkEpisodeMetadata(ep, seriesTitle, iconUri, loaded, dur)
                            }
                        }
                    }
                }
            }

            if (tracklistRequestGen.get() != reqGen) return

            val uri = Rpf9StreamRegistry.buildStreamUri(
                archiveId = seriesIndex.archiveId,
                adatOffset = clip.adatOffset,
                seekMs = 0L,
                seekable = true,
                fileIndex = clip.fileIndex
            )
            radioPlayer.djVoiceOverlayPlayer?.stopOverlay()
            radioPlayer.resetMusicDuckGain()
            radioPlayer.resetStationTrimGain()
            radioPlayer.setSwitchFadeGainImmediate(1.0f)
            RadioTelemetryBridge.updateAudioFormat(clip.channels, clip.sampleRate)
            updateRpf3PolishEngineScope(false, "tracklist_podcast:${show.displayName}")
            radioPlayer.playCleanQueue(
                uris = listOf(uri),
                segmentDurationsMs = listOf(clip.durationMs),
                onEnded = {
                    serviceScope.launch(Dispatchers.Main) {
                        if (tracklistRequestGen.get() == reqGen) {
                            onTalkEpisodeFinished()
                        }
                    }
                }
            )
            persistPlaybackState()
            return
        }

        val station = activeTalkStation ?: return
        radioPlayer.setTransitionLoading(true)
        station.stopTalkEpisodePlayback()
        station.stop()
        activeStation?.stop()
        radioPlayer.stopCleanQueue(preserveTransition = true)
        radioPlayer.isTracklistMode = true
        radioPlayer.syncTracklistRepeatMode(TracklistContract.toPlayerRepeatMode(repeatMode))

        activeTalkIndex = index
        val canPrev = activeTalkEpisodes.isNotEmpty()
        val canNext = index + 1 < activeTalkEpisodes.size || repeatMode == TracklistContract.REPEAT_MODE_ALL
        radioPlayer.hasActiveQueueOrStation = true
        radioPlayer.updateNavigationCommands(canNext, canPrev)

        val seriesGroup = getStationGroupContainingMedia(station.mediaId)
        val seriesTitle = seriesGroup?.groupName ?: ""
        val iconUri = resolveSpokenWordIconUri(
            isPodcast = false,
            ep = ep,
            seriesGroup = seriesGroup,
            station = station,
            rpf9ArchiveId = seriesGroup?.rpf9SeriesIndex?.archiveId
        )
        val cachedArt = DynamicThemeManager.getCachedBitmap(iconUri, 512)
        publishTalkEpisodeMetadata(ep, seriesTitle, iconUri, cachedArt, ep.durationSec * 1000L)

        if (cachedArt == null && iconUri != null) {
            serviceScope.launch(Dispatchers.IO) {
                val loaded = DynamicThemeManager.loadBitmap(applicationContext, iconUri, 512)
                if (loaded != null) {
                    withContext(Dispatchers.Main.immediate) {
                        if (playbackMode == PlaybackMode.TRACKLIST &&
                            isTalkPlayback &&
                            !isPodcastPlayback &&
                            tracklistRequestGen.get() == reqGen &&
                            activeTalkIndex == index
                        ) {
                            val dur = radioPlayer.getDurationMs().takeIf { it > 0L } ?: (ep.durationSec * 1000L)
                            publishTalkEpisodeMetadata(ep, seriesTitle, iconUri, loaded, dur)
                        }
                    }
                }
            }
        }

        if (tracklistRequestGen.get() != reqGen) return

        updateRpf3PolishEngineScope(station is Rpf3RadioStation, "tracklist_talk:${station.stationName}")
        station.playTalkEpisode(
            ep.episodeKey,
            radioPlayer,
            onEpisodeFinished = {
                serviceScope.launch(Dispatchers.Main) {
                    if (tracklistRequestGen.get() == reqGen) {
                        onTalkEpisodeFinished()
                    }
                }
            },
            onMetadataReady = { durMs ->
                serviceScope.launch(Dispatchers.Main.immediate) {
                    if (tracklistRequestGen.get() == reqGen && durMs > 0L) {
                        val art = DynamicThemeManager.getCachedBitmap(iconUri, 512)
                        publishTalkEpisodeMetadata(ep, seriesTitle, iconUri, art, durMs)
                    }
                }
            }
        )

        persistPlaybackState()
    }

    private fun publishTalkEpisodeMetadata(
        ep: TalkEpisodeItem,
        seriesTitle: String,
        iconUri: Uri?,
        art: Bitmap?,
        durationMs: Long
    ) {
        val epMediaId = if (ep.isPodcast) {
            TracklistContract.buildPodcastEpisodeMediaId(
                groupId = activePodcastGroupId ?: activeTracklistStationId ?: "",
                channelId = ep.showId,
                episodeKey = ep.episodeKey
            )
        } else {
            TracklistContract.buildTalkEpisodeMediaId(
                stationId = activeTracklistStationId ?: "",
                showId = ep.showId,
                audioKey = ep.episodeKey
            )
        }
        val displayTitle = when {
            ep.isPodcast -> ep.episodeTitle
            ep.episodeTitle.equals("Full Episode", ignoreCase = true) -> ep.showTitle
            else -> "${ep.showTitle} — ${ep.episodeTitle}"
        }
        val resolvedSubtitle = ep.host.ifBlank { ep.stationLabel }
        val compressedArt = compressArtworkToJpeg(art)
        val isPlaceholderArt = (compressedArt == null)
        val extras = Bundle().apply {
            putString("media_id", epMediaId)
            putBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, true)
            putBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, ep.isPodcast)
            putBoolean("is_placeholder_art", isPlaceholderArt)
            putString("series_title", seriesTitle)
            putString("group_name", seriesTitle)
            putString("station_title", ep.stationLabel)
            putString("station_name", ep.stationLabel)
            putString(TracklistContract.EXTRA_STATION_LABEL, ep.stationLabel)
            putString(TracklistContract.EXTRA_SHOW_HOST, resolvedSubtitle)
            putString(TracklistContract.EXTRA_EPISODE_GUESTS, ep.guests)
            putString(TracklistContract.EXTRA_SHOW_DESCRIPTION, ep.description)
            if (durationMs > 0L) {
                putLong("duration_ms", durationMs)
            }
        }
        val meta = MediaMetadata.Builder()
            .setTitle(displayTitle)
            .setDisplayTitle(displayTitle)
            .setSubtitle(resolvedSubtitle)
            .setArtist(resolvedSubtitle)
            .setAlbumTitle(ep.showTitle)
            .setDescription(ep.description)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .apply {
                if (iconUri != null) {
                    setArtworkUri(iconUri)
                }
                if (compressedArt != null) {
                    setArtworkData(compressedArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                } else if (iconUri == null) {
                    // Never overwrite valid show/station iconUri with grey placeholder bitmap
                    setArtworkData(getNeutralRadioPlaceholderJpeg(), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
            .setExtras(extras)
            .build()

        radioPlayer.updateSessionMetadata(meta)
        RadioTelemetryBridge.updateDjDucking(false)
        RadioTelemetryBridge.updatePlannedWeather(null)
        RadioTelemetryBridge.updateBroadcastState(
            era = null,
            segmentType = RadioSegmentType.Song,
            cueType = if (ep.isPodcast) "PODCAST" else "TALK_PODCAST",
            isTalkStation = true,
            activeStationId = activeTracklistStationId
        )
        mediaLibrarySession.setSessionExtras(buildSessionExtras())
    }

    private fun onTalkEpisodeFinished() {
        if (playbackMode != PlaybackMode.TRACKLIST || !isTalkPlayback) return
        if (activeTalkEpisodes.isEmpty()) return
        if (consumeEndOfTrackSleepTimerIfArmed()) return

        when (
            val decision = TracklistRepeatController.resolveOnTrackEnded(
                repeatMode = repeatMode,
                currentIndex = activeTalkIndex,
                itemCount = activeTalkEpisodes.size,
                shuffleEnabled = false,
                playedIndices = mutableListOf()
            )
        ) {
            is TracklistQueueDecision.RepeatCurrent -> {
                val loopGen = tracklistRequestGen.get()
                val restarted = radioPlayer.restartCurrentCleanQueue {
                    serviceScope.launch(Dispatchers.Main) {
                        if (tracklistRequestGen.get() == loopGen) {
                            onTalkEpisodeFinished()
                        }
                    }
                }
                if (restarted) {
                    mediaLibrarySession.setSessionExtras(buildSessionExtras())
                } else {
                    playTalkEpisodeAtIndex(decision.index)
                }
            }
            is TracklistQueueDecision.AdvanceTo -> {
                playTalkEpisodeAtIndex(decision.index)
            }
            TracklistQueueDecision.StopQueue -> {
                activeTalkStation?.stopTalkEpisodePlayback()
                updateRpf3PolishEngineScope(false, "tracklist_talk_queue_ended")
                radioPlayer.stopCleanQueue()
                mediaLibrarySession.setSessionExtras(buildSessionExtras())
            }
        }
    }

    private fun getStationGroups(): ArrayList<StationGroup> {
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        val radioPath = sharedPref?.getString(getString(R.string.radio_folders_uri_key), "") ?: return ArrayList()
        if (radioPath.isBlank()) { return ArrayList() }
        val dir = DocumentFile.fromTreeUri(applicationContext, Uri.parse(radioPath))
        stationCache.clear()
        val scanStart = System.currentTimeMillis()
        val groups = StationGroup.scanRootDirectory(dir, applicationContext)
        val scanElapsed = System.currentTimeMillis() - scanStart
        GTRadioLogger.logVerbose("SCAN") {
            "getStationGroups: Scanned ${groups.size} group(s) in ${scanElapsed}ms"
        }
        return groups
    }

    private fun buildLibrarySignature(groups: List<StationGroup>): List<String> {
        return groups.map { g ->
            val groupArt = g.mediaItem.mediaMetadata.artworkUri?.toString().orEmpty()
            val stationsSig = g.stationList.joinToString(",") { st ->
                "${st.mediaId}:${st.mediaMetadata.title}:${st.mediaMetadata.artworkUri}"
            }
            "${g.mediaItem.mediaId}|${g.groupName}|$groupArt|${g.stationList.size}|$stationsSig"
        }
    }

    private suspend fun ensureGroupsLoadedSync(currentUri: String) {
        if (groupsLoaded && cachedUri == currentUri) return
        scanMutex.withLock {
            if (groupsLoaded && cachedUri == currentUri) return@withLock
            if (!cacheHydrated && currentUri.isNotBlank()) {
                val cacheStart = System.currentTimeMillis()
                val cached = LibraryIndexCache.loadCache(applicationContext, currentUri, validateFolders = false)
                if (cached != null) {
                    val hydratedGroups = LibraryIndexCache.hydrateGroups(cached, applicationContext)
                    val cacheElapsed = System.currentTimeMillis() - cacheStart
                    synchronized(this) {
                        physicalStationGroups = hydratedGroups
                        refreshActiveGroupsLocked()
                        cachedUri = currentUri
                        cachedAudioDirUri = cached.audioDirUri
                        cachedTopLevelFolders = cached.topLevelFolders
                        groupsLoaded = true
                        cacheHydrated = true
                    }
                    GTRadioLogger.log("[SCAN] LibraryIndexCache HIT: hydrated ${hydratedGroups.size} physical group(s) in ${cacheElapsed}ms (0 SAF calls)")

                    // Lightweight ~30ms top-level folder check — NO full deep SAF crawl unless top-level series folders changed
                    serviceScope.launch(Dispatchers.IO) {
                        try {
                            AlbumHintRepository.ensureLoadedAsync(applicationContext, serviceScope)
                            DynamicThemeManager.refreshIfNeededAsync(applicationContext, serviceScope, cached.themeDirUri) {
                                patchGroupArtworkFromThemeCache()
                            }

                            val checkStart = System.currentTimeMillis()
                            val topCheck = LibraryIndexCache.listTopLevelSeriesFolders(
                                applicationContext,
                                currentUri,
                                cached.audioDirUri
                            )
                            val checkElapsed = System.currentTimeMillis() - checkStart
                            if (topCheck == null) {
                                GTRadioLogger.logVerbose("SCAN") {
                                    "Top-level boot check skipped (unreadable) after ${checkElapsed}ms"
                                }
                                return@launch
                            }
                            val (liveAudioDirUri, liveTopFolders) = topCheck
                            if (cached.topLevelFolders.isEmpty()) {
                                cachedAudioDirUri = liveAudioDirUri
                                cachedTopLevelFolders = liveTopFolders
                                LibraryIndexCache.saveCache(
                                    context = applicationContext,
                                    rootUri = currentUri,
                                    groups = synchronized(this@GTRadioMusicService) { ArrayList(physicalStationGroups) },
                                    audioDirUri = liveAudioDirUri,
                                    themeDirUri = cached.themeDirUri,
                                    topLevelFolders = liveTopFolders
                                )
                                GTRadioLogger.log(
                                    "[SCAN] Top-level boot check recorded ${liveTopFolders.size} folder(s) in ${checkElapsed}ms (0 deep scans)"
                                )
                                return@launch
                            }

                            val topChanged = LibraryIndexCache.didTopLevelFoldersChange(cached.topLevelFolders, liveTopFolders)
                            if (!topChanged) {
                                GTRadioLogger.log(
                                    "[SCAN] Top-level boot check OK: ${liveTopFolders.size} folder(s), 0 changes in ${checkElapsed}ms (skipped deep SAF crawl)"
                                )
                                return@launch
                            }

                            GTRadioLogger.log(
                                "[SCAN] Top-level series folders changed (cached=${cached.topLevelFolders.size}, live=${liveTopFolders.size}) — running background rescan"
                            )
                            val freshGroups = getStationGroups()
                            val freshDescs = freshGroups.map { it.toCachedDescriptor() }
                            val libraryChanged = !LibraryIndexCache.areGroupsStructurallyEqual(cached.groups, freshDescs)
                            synchronized(this@GTRadioMusicService) {
                                physicalStationGroups = freshGroups
                                refreshActiveGroupsLocked()
                                cachedAudioDirUri = liveAudioDirUri
                                cachedTopLevelFolders = liveTopFolders
                            }
                            LibraryIndexCache.saveCache(
                                context = applicationContext,
                                rootUri = currentUri,
                                groups = freshGroups,
                                audioDirUri = liveAudioDirUri,
                                themeDirUri = cached.themeDirUri,
                                topLevelFolders = liveTopFolders
                            )
                            GTRadioLogger.log("[SCAN] LibraryIndexCache: Background rescan complete, ${freshGroups.size} group(s), changed=$libraryChanged")
                            pruneOrphanedRpf9IconCachesLocked(freshGroups)
                            if (libraryChanged) {
                                TracklistCatalogCache.invalidateAll(applicationContext)
                                scheduleNotifyRootChildrenChanged(delayMs = 40L)
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            GTRadioLogger.log("[SCAN] LibraryIndexCache: Background boot check failed", e)
                        }
                    }
                    return@withLock
                } else {
                    val cacheElapsed = System.currentTimeMillis() - cacheStart
                    GTRadioLogger.log("[SCAN] LibraryIndexCache MISS: cache check took ${cacheElapsed}ms, running progressive SAF scan")
                }
            }

            val scanStart = System.currentTimeMillis()
            if (currentUri.isNotBlank()) {
                RadioTelemetryBridge.updateScanStage(LibraryScanStage.SCANNING_STATIONS)
            }
            // Launch hints asynchronously — NEVER block fresh-install scanning
            AlbumHintRepository.ensureLoadedAsync(applicationContext, serviceScope)
            val themeUri = PreferenceManager.getDefaultSharedPreferences(applicationContext)
                .getString(applicationContext.getString(R.string.dynamic_theme_uri_key), null)

            try {
                if (currentUri.isBlank()) {
                    synchronized(this) {
                        physicalStationGroups = ArrayList()
                        stationGroups = ArrayList()
                        fullStationList = ArrayList()
                        cachedUri = currentUri
                        cachedAudioDirUri = ""
                        cachedTopLevelFolders = emptyList()
                        groupsLoaded = true
                        cacheHydrated = true
                    }
                    RadioTelemetryBridge.setRpf3CombineAvailable(false)
                    RadioTelemetryBridge.resetScanTelemetry()
                    return@withLock
                }

                val rootDoc = DocumentFile.fromTreeUri(applicationContext, Uri.parse(currentUri))
                val topSnap = LibraryIndexCache.listTopLevelSeriesFolders(applicationContext, currentUri, "")
                val discoveredAudioUri = topSnap?.first.orEmpty()
                val discoveredTopFolders = topSnap?.second.orEmpty()
                cachedAudioDirUri = discoveredAudioUri
                cachedTopLevelFolders = discoveredTopFolders

                stationCache.clear()
                val progressiveGroups = ArrayList<StationGroup>()

                val discovered = StationGroup.scanRootDirectoryProgressive(
                    rootDoc = rootDoc,
                    context = applicationContext,
                    scope = serviceScope,
                    onGroupDiscovered = { group ->
                        synchronized(this@GTRadioMusicService) {
                            if (progressiveGroups.none { it.mediaItem.mediaId == group.mediaItem.mediaId }) {
                                progressiveGroups.add(group)
                                progressiveGroups.sortBy { it.groupName }
                            }
                            physicalStationGroups = ArrayList(progressiveGroups)
                            refreshActiveGroupsLocked()
                            cachedUri = currentUri
                            groupsLoaded = true
                            cacheHydrated = true
                        }
                        scheduleNotifyRootChildrenChanged(delayMs = 40L)
                    },
                    onGroupUpdated = { updatedGroup ->
                        var shouldPersist = false
                        var snapshotToPersist: List<StationGroup> = emptyList()
                        synchronized(this@GTRadioMusicService) {
                            if (!updatedGroup.isValid || updatedGroup.stationList.isEmpty()) {
                                progressiveGroups.removeAll { it.mediaItem.mediaId == updatedGroup.mediaItem.mediaId }
                            } else {
                                updatedGroup.applyThemeArtworkFromCache(applicationContext)
                            }
                            progressiveGroups.sortBy { it.groupName }
                            physicalStationGroups = ArrayList(progressiveGroups)
                            refreshActiveGroupsLocked()
                            if (progressiveGroups.none { it.isIndexing }) {
                                shouldPersist = true
                                snapshotToPersist = ArrayList(progressiveGroups)
                            }
                        }
                        if (shouldPersist && currentUri.isNotBlank()) {
                            LibraryIndexCache.saveCache(
                                context = applicationContext,
                                rootUri = currentUri,
                                groups = snapshotToPersist,
                                audioDirUri = discoveredAudioUri,
                                topLevelFolders = discoveredTopFolders
                            )
                            pruneOrphanedRpf9IconCachesLocked(snapshotToPersist)
                        }
                        scheduleNotifyRootChildrenChanged(
                            alsoNotifyParentId = updatedGroup.mediaItem.mediaId,
                            delayMs = 40L
                        )
                    }
                )

                // Stage 2: Tracklists & Metadata hydration
                RadioTelemetryBridge.updateScanStage(LibraryScanStage.SCANNING_METADATA)
                TalkShowRepository.ensureLoaded(applicationContext)
                BroadcastAtmosphereClock.ensureEraRegionsLoaded(applicationContext)

                // Stage 3: Themes & Icons discovery (bounded so slow storage never blocks boot)
                RadioTelemetryBridge.updateScanStage(LibraryScanStage.SCANNING_THEMES)
                withTimeoutOrNull(4_000L) {
                    withContext(Dispatchers.IO) {
                        DynamicThemeManager.refreshIfNeeded(applicationContext, themeUri)
                    }
                } ?: run {
                    DynamicThemeManager.refreshIfNeededAsync(applicationContext, serviceScope, themeUri) {
                        patchGroupArtworkFromThemeCache()
                    }
                }

                val scanElapsed = System.currentTimeMillis() - scanStart
                synchronized(this) {
                    if (progressiveGroups.isEmpty() && discovered.isNotEmpty()) {
                        progressiveGroups.addAll(discovered)
                        progressiveGroups.sortBy { it.groupName }
                    }
                    for (g in progressiveGroups) {
                        g.applyThemeArtworkFromCache(applicationContext)
                    }
                    physicalStationGroups = ArrayList(progressiveGroups)
                    refreshActiveGroupsLocked()
                    cachedUri = currentUri
                    groupsLoaded = true
                    cacheHydrated = true
                }
                GTRadioLogger.log(
                    "[SCAN] LibraryIndexCache MISS: progressive SAF discovery finished in ${scanElapsed}ms " +
                        "(${discovered.size} group(s), asyncIndexing=${discovered.count { it.isIndexing }})"
                )
                if (discovered.none { it.isIndexing }) {
                    val snapshot = synchronized(this) { ArrayList(physicalStationGroups) }
                    LibraryIndexCache.saveCache(
                        context = applicationContext,
                        rootUri = currentUri,
                        groups = snapshot,
                        audioDirUri = discoveredAudioUri,
                        topLevelFolders = discoveredTopFolders
                    )
                    pruneOrphanedRpf9IconCachesLocked(snapshot)
                }
                RadioTelemetryBridge.updateScanStage(LibraryScanStage.COMPLETE)
            } finally {
                if (RadioTelemetryBridge.isLibraryScanning.value) {
                    RadioTelemetryBridge.setLibraryScanning(false)
                }
            }
        }
    }

    private fun pruneOrphanedRpf9IconCachesLocked(groups: List<StationGroup>) {
        if (groups.any { it.isIndexing }) return
        val activeIds = HashSet<String>()
        for (g in groups) {
            if (!g.isRpf9Group) continue
            g.rpf9SeriesIndex?.archiveId?.takeIf { it.isNotBlank() }?.let { activeIds.add(it) }
            val mid = g.mediaId.ifBlank { g.mediaItem.mediaId }
            if (mid.startsWith("rpf9_")) {
                val idFromMedia = mid.removePrefix("rpf9_").trim()
                if (idFromMedia.isNotBlank()) activeIds.add(idFromMedia)
            }
            g.rpf9ArchiveSource?.let { src ->
                val computed = Rpf9StreamRegistry.computeArchiveId(src.anchorConfigUri)
                if (computed.isNotBlank()) activeIds.add(computed)
            }
        }
        Rpf9TtpfIconLoader.pruneOrphanedIconCaches(applicationContext, activeIds)
    }

    private fun ensureRpf9IndexOnIo(group: StationGroup): Rpf9SeriesIndex? {
        if (!group.isRpf9Group) return null
        return group.ensureRpf9SeriesIndex(applicationContext)
    }

    private fun enrichDynamicTalkShow(show: TalkShowInfo, allowIoLoad: Boolean): TalkShowInfo {
        if (!show.seriesKey.equals(TalkShowRepository.SERIES_GEN4_RPF9, ignoreCase = true)) {
            return show
        }
        val enrichmentShowId = TalkShowRepository.rpf9TalkShowIdFromDynamicId(show.showId) ?: return show
        val enrichmentShow = if (allowIoLoad) {
            TalkShowRepository.getShowById(applicationContext, enrichmentShowId)
        } else {
            TalkShowRepository.getCachedShowById(enrichmentShowId)
        } ?: return show

        val enrichedEpisodes = show.episodes.map { ep ->
            val epKey = "ep_${ep.order}"
            val enrichmentEp = if (allowIoLoad) {
                TalkShowRepository.findEpisode(applicationContext, enrichmentShowId, epKey)
            } else {
                TalkShowRepository.findEpisode(enrichmentShowId, epKey)
            }
            if (enrichmentEp == null) {
                ep
            } else {
                ep.copy(
                    guests = enrichmentEp.guests.ifBlank { ep.guests },
                    description = enrichmentEp.description.ifBlank { ep.description }
                )
            }
        }
        return show.copy(
            host = enrichmentShow.host.ifBlank { show.host },
            description = enrichmentShow.description.ifBlank { show.description },
            episodes = enrichedEpisodes
        )
    }

    private fun resolveTalkShowsForStation(station: TalkTracklistCapableStation): List<TalkShowInfo> {
        station.getDynamicTalkShows()?.let { dynamic ->
            return dynamic.map { enrichDynamicTalkShow(it, allowIoLoad = true) }
        }
        return TalkShowRepository.getShowsForSeriesAndStation(
            applicationContext,
            station.getTalkSeriesKeys(),
            station.getTalkStationKey()
        )
    }

    private fun resolveTalkShowById(
        station: TalkTracklistCapableStation,
        showId: String,
        allowIoLoad: Boolean = true
    ): TalkShowInfo? {
        station.getDynamicTalkShows()?.let { dynamic ->
            val found = dynamic.firstOrNull { it.showId == showId } ?: return null
            return enrichDynamicTalkShow(found, allowIoLoad = allowIoLoad)
        }
        return if (allowIoLoad) {
            TalkShowRepository.getShowById(applicationContext, showId)
        } else {
            TalkShowRepository.getCachedShowById(showId)
        }
    }

    private fun isTalkSupportedGroup(group: StationGroup): Boolean {
        return !group.isGen1RawGroup && group.generation != 1
    }

    private fun resolveAvailableShowEpisodes(
        station: TalkTracklistCapableStation,
        show: TalkShowInfo
    ): List<TalkEpisodeInfo> {
        val availKeys = station.getAvailableTalkEpisodeKeys()
        if (availKeys.isEmpty()) return emptyList()
        val availLower = availKeys.map { it.lowercase(Locale.ROOT) }.toSet()
        val availStems = availKeys.map { it.lowercase(Locale.ROOT).removeSuffix(".awc") }.toSet()
        return show.episodes.filter { ep ->
            val keyLower = ep.audioKey.lowercase(Locale.ROOT)
            keyLower in availLower || keyLower.removeSuffix(".awc") in availStems
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun findTalkShowsForGroup(
        group: StationGroup
    ): List<Pair<TalkTracklistCapableStation, Pair<TalkShowInfo, List<TalkEpisodeInfo>>>> {
        if (!isTalkSupportedGroup(group)) return emptyList()
        if (group.isIndexing) {
            group.rpf9IndexDeferred?.await()
        }
        val stations = group.stationList.toList()
        if (stations.isEmpty()) return emptyList()
        // For Gen4 RPF9, only inspect actual talk stations (avoiding instantiating 22 music stations).
        val targetStations = if (group.isRpf9Group) {
            val idx = ensureRpf9IndexOnIo(group)
            if (idx != null) {
                stations.filter { stMedia ->
                    val entry = resolveRpf9StationEntry(group, idx, stMedia)
                    entry != null && entry.isTalkStation && entry.talkShows.isNotEmpty()
                }
            } else {
                stations
            }
        } else {
            stations
        }
        if (targetStations.isEmpty()) return emptyList()
        val dispatcher = Dispatchers.IO.limitedParallelism(3)
        val rawPairs = coroutineScope {
            targetStations.map { stMedia ->
                async(dispatcher) {
                    val out = ArrayList<Pair<TalkTracklistCapableStation, Pair<TalkShowInfo, List<TalkEpisodeInfo>>>>()
                    val st = getRadioStation(group, stMedia.mediaId)
                    if (st is TalkTracklistCapableStation && st.supportsTalkTracklist()) {
                        val shows = resolveTalkShowsForStation(st)
                        for (show in shows) {
                            val eps = resolveAvailableShowEpisodes(st, show)
                            if (eps.isNotEmpty()) {
                                out.add(st to (show to eps))
                            }
                        }
                    }
                    out
                }
            }.awaitAll().flatten()
        }
        val seenShowIds = HashSet<String>(rawPairs.size * 2)
        return rawPairs.filter { (_, showPair) -> seenShowIds.add(showPair.first.showId) }
    }

    private fun resolveRpf9StationEntry(
        group: StationGroup,
        rpf9Index: Rpf9SeriesIndex,
        stMedia: MediaItem
    ): Rpf9StationEntry? {
        val titleKey = stMedia.mediaMetadata.title?.toString().orEmpty()
        val stationHash = group.rpf9StationHashes[stMedia.mediaId]
        return (if (stationHash != null) rpf9Index.getStationByHash(stationHash) else null)
            ?: rpf9Index.stations.firstOrNull { it.displayName.equals(titleKey, ignoreCase = true) }
    }

    private suspend fun buildTracklistRootItems(): List<MediaItem> {
        val items = ArrayList<MediaItem>()
        val currentGroups = synchronized(this) { ArrayList(stationGroups) }
        for (group in currentGroups) {
            if (group.isIndexing) {
                val desc = MediaMetadata.Builder()
                    .setTitle(group.mediaItem.mediaMetadata.title)
                    .setSubtitle("Indexing audio archive...")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build()
                items.add(
                    MediaItem.Builder()
                        .setMediaId(TracklistContract.GROUP_PREFIX + group.mediaItem.mediaId)
                        .setMediaMetadata(desc)
                        .build()
                )
                continue
            }
            val groupId = group.mediaItem.mediaId
            val fp = TracklistCatalogCache.buildGroupFingerprint(applicationContext, group)
            val cachedSnap = TracklistCatalogCache.getMemorySnapshot(groupId, fp)
            if (cachedSnap != null) {
                if (cachedSnap.stations.isNotEmpty() || cachedSnap.talkShows.isNotEmpty() ||
                    cachedSnap.podcastShows.isNotEmpty() || cachedSnap.virtualCollections.isNotEmpty()
                ) {
                    val desc = MediaMetadata.Builder()
                        .setTitle(group.mediaItem.mediaMetadata.title)
                        .setSubtitle("Tracklists")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build()
                    items.add(
                        MediaItem.Builder()
                            .setMediaId(TracklistContract.GROUP_PREFIX + groupId)
                            .setMediaMetadata(desc)
                            .build()
                    )
                }
                continue
            }
            if (group.isRpf9Group) {
                val rpf9Idx = ensureRpf9IndexOnIo(group)
                val hasRpf9Content = rpf9Idx != null && (
                    rpf9Idx.stations.isNotEmpty() ||
                        Rpf9MetadataRepository.shouldShowPodcastsSection(rpf9Idx.podcasts) ||
                        rpf9Idx.mixes.isNotEmpty() ||
                        rpf9Idx.ambientCollections.isNotEmpty()
                    )
                if (hasRpf9Content) {
                    val desc = MediaMetadata.Builder()
                        .setTitle(group.mediaItem.mediaMetadata.title)
                        .setSubtitle("Tracklists")
                        .setIsBrowsable(true)
                        .setIsPlayable(false)
                        .build()
                    items.add(
                        MediaItem.Builder()
                            .setMediaId(TracklistContract.GROUP_PREFIX + groupId)
                            .setMediaMetadata(desc)
                            .build()
                    )
                }
                continue
            }
            var hasTracklistStation = false
            for (stMedia in group.stationList) {
                val stId = stMedia.mediaId
                val st = getRadioStation(group, stId)
                if (st is TracklistCapableStation && st.supportsTracklist()) {
                    hasTracklistStation = true
                    break
                }
            }
            val hasTalkShows = hasTracklistStation || findTalkShowsForGroup(group).isNotEmpty()
            if (hasTracklistStation || hasTalkShows) {
                val desc = MediaMetadata.Builder()
                    .setTitle(group.mediaItem.mediaMetadata.title)
                    .setSubtitle("Tracklists")
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .build()
                items.add(
                    MediaItem.Builder()
                        .setMediaId(TracklistContract.GROUP_PREFIX + group.mediaItem.mediaId)
                        .setMediaMetadata(desc)
                        .build()
                )
            }
        }
        return items
    }

    private fun handleUpdateSeriesConfig(args: Bundle) {
        val groupId = args.getString(RadioConfIni.EXTRA_GROUP_ID)?.takeIf { it.isNotBlank() } ?: return
        val updateDisplayName = args.getBoolean(RadioConfIni.EXTRA_UPDATE_DISPLAY_NAME, false)
        val newCustomDisplayName = args.getString(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME)
        val updateSeriesLogo = args.getBoolean(RadioConfIni.EXTRA_UPDATE_SERIES_LOGO, false)
        val newSeriesLogoUri = args.getString(RadioConfIni.EXTRA_SERIES_LOGO_URI)
        val updateEntryIcon = args.getBoolean(RadioConfIni.EXTRA_UPDATE_ENTRY_ICON, false)
        val entryKey = args.getString(RadioConfIni.EXTRA_ENTRY_KEY)
        val newEntryIconUri = args.getString(RadioConfIni.EXTRA_ENTRY_ICON_URI)
        val updatedConfUri = args.getString(RadioConfIni.EXTRA_RADIOCONF_URI)
        val updatedIconFolder = args.getString(RadioConfIni.EXTRA_ICON_FOLDER)
        val batchKeys = args.getStringArrayList(RadioConfIni.EXTRA_BATCH_ICON_KEYS)
        val batchUris = args.getStringArrayList(RadioConfIni.EXTRA_BATCH_ICON_URIS)
        val batchUpdates = if (batchKeys != null && batchUris != null && batchKeys.size == batchUris.size && batchKeys.isNotEmpty()) {
            LinkedHashMap<String, String>(batchKeys.size).apply {
                for (i in batchKeys.indices) {
                    put(batchKeys[i], batchUris[i])
                }
            }
        } else {
            null
        }

        serviceScope.launch(Dispatchers.IO) {
            val targetGroup = synchronized(this@GTRadioMusicService) {
                physicalStationGroups.find { it.mediaItem.mediaId == groupId }
                    ?: stationGroups.find { it.mediaItem.mediaId == groupId }?.combinedBaseGroup
                    ?: stationGroups.find { it.mediaItem.mediaId == groupId }
            } ?: return@launch

            targetGroup.applyLiveRadioConfUpdate(
                ctx = applicationContext,
                updateDisplayName = updateDisplayName,
                newCustomDisplayName = newCustomDisplayName,
                updateSeriesLogo = updateSeriesLogo,
                newSeriesLogoUri = newSeriesLogoUri,
                updateEntryIcon = updateEntryIcon,
                entryKey = entryKey,
                newEntryIconUri = newEntryIconUri,
                updatedRadioConfUri = updatedConfUri,
                updatedIconFolder = updatedIconFolder,
                batchIconUpdates = batchUpdates
            )

            val (snapshotPhysical, activeGroupId, rootUri, audioDirUri, topFolders) = synchronized(this@GTRadioMusicService) {
                physicalStationGroups.sortBy { it.groupName.lowercase(Locale.ROOT) }
                refreshActiveGroupsLocked()
                val activeMatch = stationGroups.find {
                    it.mediaItem.mediaId == groupId ||
                        it.combinedBaseGroup === targetGroup ||
                        it.combinedEpisodicGroup === targetGroup
                }?.mediaItem?.mediaId ?: groupId
                LiveConfigPersistState(
                    ArrayList(physicalStationGroups),
                    activeMatch,
                    cachedUri.orEmpty(),
                    cachedAudioDirUri,
                    cachedTopLevelFolders
                )
            }

            // Refresh cached tracklist snapshot icons/name without forcing full archive re-index
            TracklistCatalogCache.invalidateGroup(applicationContext, groupId)
            if (activeGroupId != groupId) {
                TracklistCatalogCache.invalidateGroup(applicationContext, activeGroupId)
            }

            if (rootUri.isNotBlank()) {
                val themeDirUri = LibraryIndexCache.readCachedThemeDirUri(applicationContext, rootUri)
                LibraryIndexCache.saveCache(
                    context = applicationContext,
                    rootUri = rootUri,
                    groups = snapshotPhysical,
                    audioDirUri = audioDirUri,
                    themeDirUri = themeDirUri,
                    topLevelFolders = topFolders
                )
            }
            GTRadioLogger.log("[RADIOCONF] Live-updated group '${targetGroup.groupName}' ($groupId -> active=$activeGroupId) without rescan")
            scheduleNotifyRootChildrenChanged(alsoNotifyParentId = activeGroupId, delayMs = 20L)
        }
    }

    private data class LiveConfigPersistState(
        val groups: List<StationGroup>,
        val activeGroupId: String,
        val rootUri: String,
        val audioDirUri: String,
        val topFolders: List<String>
    )

    private fun resolveSeriesItemIconUri(
        group: StationGroup,
        archiveId: String?,
        vararg keys: String?
    ): Uri? {
        val dynamicEnabled = DynamicThemeManager.isDynamicThemeEnabled(applicationContext)
        val primaryLabel = keys.firstOrNull { !it.isNullOrBlank() } ?: ""
        val themeUri = if (dynamicEnabled && primaryLabel.isNotBlank()) {
            DynamicThemeManager.resolveStationIconUriForSeries(applicationContext, group.groupName, primaryLabel)
                ?: DynamicThemeManager.resolveStationIconUriForSeries(applicationContext, group.baseDisplayName, primaryLabel)
        } else {
            null
        }
        val confUri = group.resolveRadioConfIconUri(*keys)
        val nativeUri = if (group.isRpf9Group && !archiveId.isNullOrBlank()) {
            Rpf9TtpfIconLoader.getCachedIconUri(archiveId, *keys)
        } else {
            null
        }
        val resolved = RadioConfIni.resolveIconUriPriority(
            dynamicThemeEnabled = dynamicEnabled,
            dynamicThemeIconUri = themeUri?.toString(),
            radioConfIconUri = confUri?.toString(),
            gen4NativeIconUri = nativeUri?.toString(),
            isGen4Series = group.isRpf9Group
        )
        return resolved?.let { Uri.parse(it) }
    }

    private fun resolveRpf9OrThemeIconUri(
        seriesTitle: String,
        archiveId: String?,
        vararg keys: String?
    ): Uri? {
        val matchedGroup = synchronized(this) {
            stationGroups.find { it.groupName.equals(seriesTitle, ignoreCase = true) }
        }
        if (matchedGroup != null) {
            return resolveSeriesItemIconUri(matchedGroup, archiveId, *keys)
        }
        val dynamicEnabled = DynamicThemeManager.isDynamicThemeEnabled(applicationContext)
        val primaryLabel = keys.firstOrNull { !it.isNullOrBlank() } ?: ""
        val themeUri = if (dynamicEnabled && primaryLabel.isNotBlank()) {
            DynamicThemeManager.resolveStationIconUriForSeries(applicationContext, seriesTitle, primaryLabel)
        } else {
            null
        }
        val nativeUri = if (!archiveId.isNullOrBlank()) {
            Rpf9TtpfIconLoader.getCachedIconUri(archiveId, *keys)
        } else {
            null
        }
        val resolved = RadioConfIni.resolveIconUriPriority(
            dynamicThemeEnabled = dynamicEnabled,
            dynamicThemeIconUri = themeUri?.toString(),
            radioConfIconUri = null,
            gen4NativeIconUri = nativeUri?.toString(),
            isGen4Series = !archiveId.isNullOrBlank()
        )
        return resolved?.let { Uri.parse(it) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun getOrBuildTracklistCatalog(group: StationGroup): TracklistCatalogCache.CatalogSnapshot? {
        if (group.isIndexing) {
            group.rpf9IndexDeferred?.await()
        }
        val groupId = group.mediaItem.mediaId
        val fp = TracklistCatalogCache.buildGroupFingerprint(applicationContext, group)
        TracklistCatalogCache.read(applicationContext, groupId, fp)?.let { return it }

        val deferred = synchronized(inFlightCatalogBuilds) {
            inFlightCatalogBuilds[groupId]?.takeIf { it.isActive } ?: serviceScope.async(Dispatchers.IO) {
                try {
                    buildTracklistCatalogSnapshotOnIo(group, fp).also { snap ->
                        if (snap.stations.isNotEmpty() || snap.talkShows.isNotEmpty() ||
                            snap.podcastShows.isNotEmpty() || snap.virtualCollections.isNotEmpty()
                        ) {
                            TracklistCatalogCache.write(applicationContext, snap)
                        }
                    }
                } finally {
                    inFlightCatalogBuilds.remove(groupId)
                }
            }.also { created ->
                inFlightCatalogBuilds[groupId] = created
            }
        }
        return deferred.await()
    }

    private suspend fun buildTracklistCatalogSnapshotOnIo(
        group: StationGroup,
        fingerprint: String
    ): TracklistCatalogCache.CatalogSnapshot {
        val rawGroupId = group.mediaItem.mediaId
        val rpf9Index = ensureRpf9IndexOnIo(group)
        if (rpf9Index != null) {
            Rpf9TtpfIconLoader.loadCachedIconsOnly(applicationContext, rpf9Index.archiveId)
        }
        val cachedStations: List<TracklistCatalogCache.CachedCatalogStation>
        val cachedTalkShows: List<TracklistCatalogCache.CachedCatalogTalkShow>

        if (group.isRpf9Group && rpf9Index != null) {
            // Build Gen4 Tracklist music & talk catalog directly from rpf9SeriesIndex (0 Rpf9RadioStation instances created!)
            TalkShowRepository.ensureLoaded(applicationContext)
            val stationsOut = ArrayList<TracklistCatalogCache.CachedCatalogStation>(group.stationList.size)
            val talkOut = ArrayList<TracklistCatalogCache.CachedCatalogTalkShow>()
            val seenShowIds = HashSet<String>()
            for (stMedia in group.stationList) {
                val stId = stMedia.mediaId
                val stTitle = stMedia.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() }
                val entry = resolveRpf9StationEntry(group, rpf9Index, stMedia) ?: continue
                val effectiveName = stTitle ?: entry.displayName
                val cachedInst = stationCache[stId] as? Rpf9RadioStation
                val tracks = if (cachedInst != null) {
                    if (cachedInst.supportsTracklist()) cachedInst.getCleanTracks() else emptyList()
                } else {
                    Rpf9RadioStation.buildCleanTracksForEntry(rpf9Index, entry, effectiveName)
                }
                if (tracks.isNotEmpty()) {
                    val stIconUri = stMedia.mediaMetadata.artworkUri
                        ?: resolveSeriesItemIconUri(group, rpf9Index.archiveId, group.stationEntryKey(stMedia), effectiveName)
                    stationsOut.add(
                        TracklistCatalogCache.CachedCatalogStation(
                            mediaId = stId,
                            stationName = effectiveName,
                            iconUri = stIconUri?.toString(),
                            tracks = tracks
                        )
                    )
                }
                if (entry.isTalkStation && entry.talkShows.isNotEmpty()) {
                    val rawShows = Rpf9RadioStation.buildTalkShowsForEntry(entry, effectiveName)
                    for (rawShow in rawShows) {
                        if (!seenShowIds.add(rawShow.showId)) continue
                        val show = enrichDynamicTalkShow(rawShow, allowIoLoad = true)
                        if (show.episodes.isEmpty()) continue
                        val totalDurSec = show.episodes.sumOf { it.durationSec }
                        val talkShowIconUri = resolveSeriesItemIconUri(
                            group = group,
                            archiveId = rpf9Index.archiveId,
                            show.showId,
                            show.showTitle,
                            show.stationLabel
                        ) ?: stMedia.mediaMetadata.artworkUri
                        talkOut.add(
                            TracklistCatalogCache.CachedCatalogTalkShow(
                                stationMediaId = stId,
                                showId = show.showId,
                                showTitle = show.showTitle,
                                host = show.host,
                                stationLabel = show.stationLabel,
                                description = show.description,
                                iconUri = talkShowIconUri?.toString(),
                                totalDurationSec = totalDurSec,
                                episodes = show.episodes.map { ep ->
                                    TracklistCatalogCache.CachedCatalogTalkEpisode(
                                        audioKey = ep.audioKey,
                                        episodeTitle = ep.episodeTitle,
                                        guests = ep.guests,
                                        durationSec = ep.durationSec,
                                        description = ep.description
                                    )
                                }
                            )
                        )
                    }
                }
            }
            cachedStations = stationsOut
            cachedTalkShows = talkOut
        } else {
            val dispatcher = Dispatchers.IO.limitedParallelism(3)
            cachedStations = coroutineScope {
                group.stationList.map { stMedia ->
                    async(dispatcher) {
                        val stId = stMedia.mediaId
                        val st = getRadioStation(group, stId)
                        if (st is TracklistCapableStation && st.supportsTracklist()) {
                            val tracks = st.getCleanTracks()
                            val stIconUri = stMedia.mediaMetadata.artworkUri
                                ?: resolveSeriesItemIconUri(group, rpf9Index?.archiveId, group.stationEntryKey(stMedia), st.stationName)
                            TracklistCatalogCache.CachedCatalogStation(
                                mediaId = stId,
                                stationName = st.stationName,
                                iconUri = stIconUri?.toString(),
                                tracks = tracks
                            )
                        } else {
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            val talkShows = findTalkShowsForGroup(group)
            cachedTalkShows = talkShows.map { (station, showPair) ->
                val (show, eps) = showPair
                val totalDurSec = eps.sumOf { station.getTalkEpisodeDurationSec(it.audioKey) ?: it.durationSec }
                val talkShowIconUri = resolveSeriesItemIconUri(
                    group = group,
                    archiveId = rpf9Index?.archiveId,
                    show.showId,
                    show.showTitle,
                    show.stationLabel
                ) ?: station.mediaItem.mediaMetadata.artworkUri
                TracklistCatalogCache.CachedCatalogTalkShow(
                    stationMediaId = station.mediaId,
                    showId = show.showId,
                    showTitle = show.showTitle,
                    host = show.host,
                    stationLabel = show.stationLabel,
                    description = show.description,
                    iconUri = talkShowIconUri?.toString(),
                    totalDurationSec = totalDurSec,
                    episodes = eps.map { ep ->
                        TracklistCatalogCache.CachedCatalogTalkEpisode(
                            audioKey = ep.audioKey,
                            episodeTitle = ep.episodeTitle,
                            guests = ep.guests,
                            durationSec = station.getTalkEpisodeDurationSec(ep.audioKey) ?: ep.durationSec,
                            description = ep.description
                        )
                    }
                )
            }
        }

        val podcastShows = if (rpf9Index != null && Rpf9MetadataRepository.shouldShowPodcastsSection(rpf9Index.podcasts)) {
            rpf9Index.podcasts.filter { it.episodes.isNotEmpty() }
        } else {
            emptyList()
        }
        val cachedPodcasts = podcastShows.map { show ->
            val enrichment = TalkShowRepository.getShowById(
                applicationContext,
                TalkShowRepository.rpf9PodcastShowId(show.channelId)
            )
            val showHost = enrichment?.host?.trim().orEmpty()
            val showDesc = enrichment?.description?.trim().orEmpty()
            val totalDurSec = show.episodes.sumOf { ((it.durationMs + 500L) / 1000L).toInt() }
            val podIconUri = resolveSeriesItemIconUri(
                group = group,
                archiveId = rpf9Index?.archiveId,
                show.channelId,
                show.displayName
            )
            val cachedEps = show.episodes.mapIndexed { idx, clip ->
                val resolved = Rpf9MetadataRepository.resolvePodcastEpisodeMeta(rpf9Index!!, show, idx)
                val enrichmentEp = TalkShowRepository.findPodcastEpisode(
                    context = applicationContext,
                    channelId = show.channelId,
                    trackId = resolved.trackId,
                    episodeOrder = idx + 1
                )
                TracklistCatalogCache.CachedCatalogPodcastEpisode(
                    episodeKey = clip.clipTrackId(),
                    title = resolved.title,
                    effectiveArtist = showHost.ifBlank { resolved.artist },
                    guests = enrichmentEp?.guests?.trim().orEmpty(),
                    durationSec = ((clip.durationMs + 500L) / 1000L).toInt(),
                    description = enrichmentEp?.description?.trim().orEmpty()
                )
            }
            TracklistCatalogCache.CachedCatalogPodcastShow(
                channelId = show.channelId,
                displayName = show.displayName,
                host = showHost,
                description = showDesc,
                iconUri = podIconUri?.toString(),
                totalDurationSec = totalDurSec,
                episodes = cachedEps
            )
        }

        val cachedVirtual = ArrayList<TracklistCatalogCache.CachedCatalogVirtualCollection>()
        val clubMixes = rpf9Index?.mixes?.filter { it.clips.isNotEmpty() || it.unmixedClips.isNotEmpty() }.orEmpty()
        for (mix in clubMixes) {
            val virtualStId = "${TracklistContract.RPF9_MIX_STATION_PREFIX}$rawGroupId|${mix.channelId}"
            val totalTracks = Rpf9CollectionTracklistStation.totalTrackCountForMix(mix)
            val subtitle = when {
                mix.unmixedClips.isNotEmpty() -> "1 mix • ${mix.unmixedClips.size} unmixed tracks"
                totalTracks == 1 -> "1 mix"
                else -> "$totalTracks tracks"
            }
            val mixIconUri = resolveSeriesItemIconUri(
                group = group,
                archiveId = rpf9Index?.archiveId,
                mix.channelId,
                mix.displayName
            )
            val mixTracks = Rpf9CollectionTracklistStation.forClubMix(
                stationGroupId = rawGroupId,
                virtualMediaId = virtualStId,
                seriesIndex = rpf9Index!!,
                mix = mix,
                iconUri = mixIconUri
            ).getCleanTracks()
            cachedVirtual.add(
                TracklistCatalogCache.CachedCatalogVirtualCollection(
                    virtualMediaId = virtualStId,
                    sectionKind = TracklistCatalogCache.VIRTUAL_KIND_MIX,
                    displayName = mix.displayName,
                    subtitle = subtitle,
                    iconUri = mixIconUri?.toString(),
                    tracks = mixTracks
                )
            )
        }

        val ambientPacks = rpf9Index?.ambientCollections?.filter { it.clips.isNotEmpty() }.orEmpty()
        if (ambientPacks.isNotEmpty()) {
            Rpf9VenueLabelRepository.ensureLoaded(applicationContext)
            for (amb in ambientPacks) {
                val virtualStId = "${TracklistContract.RPF9_AMBIENT_STATION_PREFIX}$rawGroupId|${amb.collectionId}"
                val trackCount = amb.clips.size
                val subtitle = if (trackCount == 1) "1 track" else "$trackCount tracks"
                val ambTracks = Rpf9CollectionTracklistStation.forAmbientCollection(
                    stationGroupId = rawGroupId,
                    virtualMediaId = virtualStId,
                    seriesIndex = rpf9Index!!,
                    collection = amb
                ).getCleanTracks()
                cachedVirtual.add(
                    TracklistCatalogCache.CachedCatalogVirtualCollection(
                        virtualMediaId = virtualStId,
                        sectionKind = TracklistCatalogCache.VIRTUAL_KIND_AMBIENT,
                        displayName = amb.displayName,
                        subtitle = subtitle,
                        iconUri = null,
                        tracks = ambTracks
                    )
                )
            }
        }

        // Gen3.1 (RPF3) non-radio venue & score Tracklist collections (when optional archives exist)
        if (group.isRpf3Group) {
            if (!Rpf3KeyManager.isUnlocked(applicationContext)) {
                Rpf3KeyManager.ensureKeyLoaded(applicationContext)
            }
            if (Rpf3KeyManager.isUnlocked(applicationContext)) {
                val archivesByRole = group.getRpf3VenueArchivesByRole()
                if (archivesByRole.values.any { it != null }) {
                    val colDefs = Rpf3VenueCatalog.getCollections(applicationContext)
                    for (colDef in colDefs) {
                        val virtualStId = "${TracklistContract.RPF3_AMBIENT_STATION_PREFIX}$rawGroupId|${colDef.collectionId}"
                        val station = Rpf3VenueCollectionStation.buildForCollection(
                            stationGroupId = rawGroupId,
                            virtualMediaId = virtualStId,
                            collectionDef = colDef,
                            archivesByRole = archivesByRole
                        ) ?: continue
                        val tracks = station.getCleanTracks()
                        if (tracks.isEmpty()) continue
                        val countLabel = if (tracks.size == 1) "1 track" else "${tracks.size} tracks"
                        val subtitle = if (colDef.collectionSubtitle.isNotBlank()) {
                            "${colDef.collectionSubtitle} • $countLabel"
                        } else {
                            countLabel
                        }
                        cachedVirtual.add(
                            TracklistCatalogCache.CachedCatalogVirtualCollection(
                                virtualMediaId = virtualStId,
                                sectionKind = TracklistCatalogCache.VIRTUAL_KIND_AMBIENT,
                                displayName = colDef.collectionTitle,
                                subtitle = subtitle,
                                iconUri = null,
                                tracks = tracks
                            )
                        )
                    }
                }
            }
        }

        // Gen3.2/3.3 (RPF7) non-radio venue, arcade & score Tracklist collections (when optional packs exist)
        if (group.isRpf7Group) {
            if (!Rpf7KeyManager.isUnlocked(applicationContext)) {
                Rpf7KeyManager.ensureKeysLoaded(applicationContext)
            }
            val venueArch = if (Rpf7KeyManager.isUnlocked(applicationContext)) {
                group.getOrCreateRpf7VenueArchive()
            } else {
                null
            }
            if (venueArch != null) {
                val colDefs = Rpf7VenueCatalog.getCollections(applicationContext)
                for (colDef in colDefs) {
                    val virtualStId = "${TracklistContract.RPF7_AMBIENT_STATION_PREFIX}$rawGroupId|${colDef.collectionId}"
                    val station = Rpf7VenueCollectionStation.buildForCollection(
                        context = applicationContext,
                        stationGroupId = rawGroupId,
                        virtualMediaId = virtualStId,
                        collectionDef = colDef,
                        venueArchive = venueArch
                    ) ?: continue
                    val tracks = station.getCleanTracks()
                    if (tracks.isEmpty()) continue
                    val countLabel = if (tracks.size == 1) "1 track" else "${tracks.size} tracks"
                    val subtitle = if (colDef.collectionSubtitle.isNotBlank()) {
                        "${colDef.collectionSubtitle} • $countLabel"
                    } else {
                        countLabel
                    }
                    cachedVirtual.add(
                        TracklistCatalogCache.CachedCatalogVirtualCollection(
                            virtualMediaId = virtualStId,
                            sectionKind = TracklistCatalogCache.VIRTUAL_KIND_AMBIENT,
                            displayName = colDef.collectionTitle,
                            subtitle = subtitle,
                            iconUri = null,
                            tracks = tracks
                        )
                    )
                }
            }
        }

        return TracklistCatalogCache.CatalogSnapshot(
            groupId = rawGroupId,
            groupName = group.groupName,
            fingerprint = fingerprint,
            stations = cachedStations,
            talkShows = cachedTalkShows,
            podcastShows = cachedPodcasts,
            virtualCollections = cachedVirtual
        )
    }

    private suspend fun buildTracklistGroupStations(rawGroupId: String): List<MediaItem> {
        val group = synchronized(this) {
            stationGroups.find { it.mediaItem.mediaId == rawGroupId }
        } ?: return emptyList()
        val snap = getOrBuildTracklistCatalog(group) ?: return emptyList()

        val items = ArrayList<MediaItem>(
            snap.stations.size + snap.talkShows.size + snap.podcastShows.size + snap.virtualCollections.size + 4
        )
        val rpf9ArchiveId = if (group.isRpf9Group) group.rpf9SeriesIndex?.archiveId else null
        for (st in snap.stations) {
            val trackCount = st.tracks.size
            val liveSt = group.stationList.find { it.mediaId == st.mediaId }
            val entryKey = liveSt?.let { group.stationEntryKey(it) } ?: RadioConfIni.normalizeEntryKey(st.stationName)
            val liveExtras = liveSt?.mediaMetadata?.extras
            val extras = Bundle().apply {
                putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_STATION)
                putString(TracklistContract.EXTRA_STATION_ID, st.mediaId)
                putString(TracklistContract.EXTRA_STATION_NAME, st.stationName)
                putInt(TracklistContract.EXTRA_STATION_TRACK_COUNT, trackCount)
                putInt(TracklistContract.EXTRA_TRACK_COUNT, trackCount)
                if (entryKey.isNotBlank()) putString(RadioConfIni.EXTRA_ENTRY_KEY, entryKey)
                liveExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID)?.let { putString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID, it) }
                liveExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_SERIES_ID)?.let { putString(Rpf3CombineMode.EXTRA_OWNING_SERIES_ID, it) }
                liveExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI)?.let { putString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI, it) }
                liveExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER)?.let { putString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER, it) }
                liveExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI)?.let { putString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI, it) }
            }
            val iconUri = liveSt?.mediaMetadata?.artworkUri
                ?: resolveSeriesItemIconUri(group, rpf9ArchiveId, entryKey, st.stationName)
                ?: st.iconUri?.let { Uri.parse(it) }
            val meta = MediaMetadata.Builder()
                .setTitle(st.stationName)
                .setSubtitle("$trackCount tracks")
                .setIsBrowsable(true)
                .setIsPlayable(false)
                .apply { if (iconUri != null) setArtworkUri(iconUri) }
                .setExtras(extras)
                .build()
            items.add(
                MediaItem.Builder()
                    .setMediaId(TracklistContract.STATION_PREFIX + st.mediaId)
                    .setMediaMetadata(meta)
                    .build()
            )
        }

        if (snap.talkShows.isNotEmpty()) {
            val divExtras = Bundle().apply {
                putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_TALK_DIVIDER)
            }
            val divMeta = MediaMetadata.Builder()
                .setTitle("Talk Radio")
                .setIsBrowsable(false)
                .setIsPlayable(false)
                .setExtras(divExtras)
                .build()
            items.add(
                MediaItem.Builder()
                    .setMediaId(TracklistContract.TALK_DIVIDER_PREFIX + rawGroupId)
                    .setMediaMetadata(divMeta)
                    .build()
            )
            for (show in snap.talkShows) {
                val entryKey = RadioConfIni.normalizeEntryKey(show.showId).ifEmpty { RadioConfIni.normalizeEntryKey(show.showTitle) }
                val ownerGroup = if (group.isCombinedVirtualGroup) {
                    val origin = Rpf3CombineMode.resolveOwningOriginForEntryKey(entryKey)
                    if (origin == Rpf3ContentOrigin.EPISODIC) group.combinedEpisodicGroup else group.combinedBaseGroup
                } else {
                    null
                }
                val extras = Bundle().apply {
                    putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_TALK_SHOW)
                    putString(TracklistContract.EXTRA_STATION_ID, show.stationMediaId)
                    if (show.host.isNotBlank()) {
                        putString(TracklistContract.EXTRA_SHOW_HOST, show.host)
                    }
                    if (show.description.isNotBlank()) {
                        putString(TracklistContract.EXTRA_SHOW_DESCRIPTION, show.description)
                    }
                    putString(TracklistContract.EXTRA_STATION_LABEL, show.stationLabel)
                    putString("series_title", group.groupName)
                    putInt(TracklistContract.EXTRA_EPISODE_COUNT, show.episodes.size)
                    putInt(TracklistContract.EXTRA_TOTAL_DURATION_SEC, show.totalDurationSec)
                    if (entryKey.isNotBlank()) putString(RadioConfIni.EXTRA_ENTRY_KEY, entryKey)
                    if (ownerGroup != null) {
                        putString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID, ownerGroup.mediaItem.mediaId)
                        putString(
                            Rpf3CombineMode.EXTRA_OWNING_SERIES_ID,
                            ownerGroup.canonicalSeriesId.ifBlank { ownerGroup.computeCanonicalSeriesId() }
                        )
                        putString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI, ownerGroup.folderDoc.uri.toString())
                        putString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER, ownerGroup.radioConfIconFolder)
                        ownerGroup.radioConfUri?.let {
                            putString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI, it.toString())
                        }
                    }
                }
                val iconUri = if (ownerGroup != null) {
                    ownerGroup.resolveRadioConfIconUri(show.showId, show.showTitle)
                        ?: resolveSeriesItemIconUri(group, rpf9ArchiveId, show.showId, show.showTitle, show.stationLabel)
                        ?: show.iconUri?.let { Uri.parse(it) }
                } else {
                    resolveSeriesItemIconUri(group, rpf9ArchiveId, show.showId, show.showTitle, show.stationLabel)
                        ?: show.iconUri?.let { Uri.parse(it) }
                }
                val meta = MediaMetadata.Builder()
                    .setTitle(show.showTitle)
                    .setSubtitle(show.host.ifBlank { show.stationLabel })
                    .setDescription(show.description)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .apply { if (iconUri != null) setArtworkUri(iconUri) }
                    .setExtras(extras)
                    .build()
                items.add(
                    MediaItem.Builder()
                        .setMediaId(TracklistContract.buildTalkShowBrowseId(show.stationMediaId, show.showId))
                        .setMediaMetadata(meta)
                        .build()
                )
            }
        }

        if (snap.podcastShows.isNotEmpty()) {
            val podDivExtras = Bundle().apply {
                putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_TALK_DIVIDER)
            }
            val podDivMeta = MediaMetadata.Builder()
                .setTitle("Podcasts")
                .setIsBrowsable(false)
                .setIsPlayable(false)
                .setExtras(podDivExtras)
                .build()
            items.add(
                MediaItem.Builder()
                    .setMediaId(TracklistContract.PODCAST_DIVIDER_PREFIX + rawGroupId)
                    .setMediaMetadata(podDivMeta)
                    .build()
            )
            for (show in snap.podcastShows) {
                val epWord = if (show.episodes.size == 1) "Episode" else "Episodes"
                val entryKey = RadioConfIni.normalizeEntryKey(show.channelId).ifEmpty { RadioConfIni.normalizeEntryKey(show.displayName) }
                val extras = Bundle().apply {
                    putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_TALK_SHOW)
                    putBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, true)
                    putString(TracklistContract.EXTRA_STATION_ID, rawGroupId)
                    if (show.host.isNotBlank()) {
                        putString(TracklistContract.EXTRA_SHOW_HOST, show.host)
                    }
                    if (show.description.isNotBlank()) {
                        putString(TracklistContract.EXTRA_SHOW_DESCRIPTION, show.description)
                    }
                    putString(TracklistContract.EXTRA_STATION_LABEL, show.displayName)
                    putString("series_title", group.groupName)
                    putInt(TracklistContract.EXTRA_EPISODE_COUNT, show.episodes.size)
                    putInt(TracklistContract.EXTRA_TOTAL_DURATION_SEC, show.totalDurationSec)
                    if (entryKey.isNotBlank()) putString(RadioConfIni.EXTRA_ENTRY_KEY, entryKey)
                }
                val iconUri = resolveSeriesItemIconUri(group, rpf9ArchiveId, show.channelId, show.displayName)
                    ?: show.iconUri?.let { Uri.parse(it) }
                val meta = MediaMetadata.Builder()
                    .setTitle(show.displayName)
                    .setSubtitle(show.host.ifBlank { "${show.episodes.size} $epWord" })
                    .setDescription(show.description)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .apply { if (iconUri != null) setArtworkUri(iconUri) }
                    .setExtras(extras)
                    .build()
                items.add(
                    MediaItem.Builder()
                        .setMediaId("${TracklistContract.PODCAST_SHOW_PREFIX}$rawGroupId::${show.channelId}")
                        .setMediaMetadata(meta)
                        .build()
                )
            }
        }

        val clubMixes = snap.virtualCollections.filter { it.sectionKind == TracklistCatalogCache.VIRTUAL_KIND_MIX }
        if (clubMixes.isNotEmpty()) {
            val mixDivExtras = Bundle().apply {
                putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_TALK_DIVIDER)
            }
            val mixDivMeta = MediaMetadata.Builder()
                .setTitle("Club & Venue Mixes")
                .setIsBrowsable(false)
                .setIsPlayable(false)
                .setExtras(mixDivExtras)
                .build()
            items.add(
                MediaItem.Builder()
                    .setMediaId(TracklistContract.MIX_DIVIDER_PREFIX + rawGroupId)
                    .setMediaMetadata(mixDivMeta)
                    .build()
            )
            for (mix in clubMixes) {
                val totalTracks = mix.tracks.size
                val mixKey = RadioConfIni.normalizeEntryKey(mix.virtualMediaId.substringAfter('|', mix.displayName))
                val extras = Bundle().apply {
                    putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_STATION)
                    putString(TracklistContract.EXTRA_STATION_ID, mix.virtualMediaId)
                    putString(TracklistContract.EXTRA_STATION_NAME, mix.displayName)
                    putInt(TracklistContract.EXTRA_STATION_TRACK_COUNT, totalTracks)
                    putInt(TracklistContract.EXTRA_TRACK_COUNT, totalTracks)
                    if (mixKey.isNotBlank()) putString(RadioConfIni.EXTRA_ENTRY_KEY, mixKey)
                }
                val iconUri = resolveSeriesItemIconUri(group, rpf9ArchiveId, mixKey, mix.displayName)
                    ?: mix.iconUri?.let { Uri.parse(it) }
                val meta = MediaMetadata.Builder()
                    .setTitle(mix.displayName)
                    .setSubtitle(mix.subtitle)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .apply { if (iconUri != null) setArtworkUri(iconUri) }
                    .setExtras(extras)
                    .build()
                items.add(
                    MediaItem.Builder()
                        .setMediaId(TracklistContract.STATION_PREFIX + mix.virtualMediaId)
                        .setMediaMetadata(meta)
                        .build()
                )
            }
        }

        val ambientPacks = snap.virtualCollections.filter { it.sectionKind == TracklistCatalogCache.VIRTUAL_KIND_AMBIENT }
        if (ambientPacks.isNotEmpty()) {
            val ambDivExtras = Bundle().apply {
                putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_TALK_DIVIDER)
            }
            val ambDivMeta = MediaMetadata.Builder()
                .setTitle("Ambient & Venue")
                .setIsBrowsable(false)
                .setIsPlayable(false)
                .setExtras(ambDivExtras)
                .build()
            items.add(
                MediaItem.Builder()
                    .setMediaId(TracklistContract.AMBIENT_DIVIDER_PREFIX + rawGroupId)
                    .setMediaMetadata(ambDivMeta)
                    .build()
            )
            for (amb in ambientPacks) {
                val trackCount = amb.tracks.size
                val extras = Bundle().apply {
                    putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_STATION)
                    putString(TracklistContract.EXTRA_STATION_ID, amb.virtualMediaId)
                    putString(TracklistContract.EXTRA_STATION_NAME, amb.displayName)
                    putInt(TracklistContract.EXTRA_STATION_TRACK_COUNT, trackCount)
                    putInt(TracklistContract.EXTRA_TRACK_COUNT, trackCount)
                }
                val meta = MediaMetadata.Builder()
                    .setTitle(amb.displayName)
                    .setSubtitle(amb.subtitle)
                    .setIsBrowsable(true)
                    .setIsPlayable(false)
                    .setExtras(extras)
                    .build()
                items.add(
                    MediaItem.Builder()
                        .setMediaId(TracklistContract.STATION_PREFIX + amb.virtualMediaId)
                        .setMediaMetadata(meta)
                        .build()
                )
            }
        }
        return items
    }

    private suspend fun buildTracklistPodcastShowEpisodes(payload: String): List<MediaItem> {
        val (rawGroupId, channelId) = TracklistContract.parseTwoPartFromEnd(payload) ?: return emptyList()

        val group = synchronized(this) {
            stationGroups.find { it.mediaItem.mediaId == rawGroupId }
        } ?: return emptyList()
        val snap = getOrBuildTracklistCatalog(group)
        val cachedPod = snap?.podcastShows?.find { it.channelId == channelId }
        if (cachedPod != null) {
            return cachedPod.episodes.map { ep ->
                val extras = Bundle().apply {
                    putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_TALK_EPISODE)
                    putBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, true)
                    putBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, true)
                    putString(TracklistContract.EXTRA_STATION_ID, rawGroupId)
                    if (cachedPod.host.isNotBlank()) {
                        putString(TracklistContract.EXTRA_SHOW_HOST, cachedPod.host)
                    }
                    if (ep.guests.isNotBlank()) {
                        putString(TracklistContract.EXTRA_EPISODE_GUESTS, ep.guests)
                    }
                    if (ep.description.isNotBlank()) {
                        putString(TracklistContract.EXTRA_SHOW_DESCRIPTION, ep.description)
                    }
                    putString(TracklistContract.EXTRA_STATION_LABEL, cachedPod.displayName)
                    putString("series_title", snap.groupName)
                    putInt(TracklistContract.EXTRA_EPISODE_DURATION_SEC, ep.durationSec)
                }
                val meta = MediaMetadata.Builder()
                    .setTitle(ep.title)
                    .setSubtitle(ep.effectiveArtist)
                    .setArtist(ep.effectiveArtist)
                    .setAlbumTitle(cachedPod.displayName)
                    .setDescription(ep.description)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setExtras(extras)
                    .build()
                MediaItem.Builder()
                    .setMediaId("${TracklistContract.PODCAST_EPISODE_PREFIX}$rawGroupId::${cachedPod.channelId}::${ep.episodeKey}")
                    .setMediaMetadata(meta)
                    .build()
            }
        }
        return emptyList()
    }

    private suspend fun buildTracklistTalkShowEpisodes(payload: String): List<MediaItem> {
        val (rawStationId, showId) = TracklistContract.parseTwoPartFromEnd(payload) ?: return emptyList()

        val group = getStationGroupContainingMedia(rawStationId) ?: return emptyList()
        if (!isTalkSupportedGroup(group)) return emptyList()
        val snap = getOrBuildTracklistCatalog(group)
        val cachedShow = snap?.talkShows?.find {
            it.stationMediaId == rawStationId && it.showId == showId
        }
        if (cachedShow != null) {
            return cachedShow.episodes.map { ep ->
                val extras = Bundle().apply {
                    putString(TracklistContract.EXTRA_ITEM_TYPE, TracklistContract.ITEM_TYPE_TALK_EPISODE)
                    putBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, true)
                    putString(TracklistContract.EXTRA_STATION_ID, rawStationId)
                    if (cachedShow.host.isNotBlank()) {
                        putString(TracklistContract.EXTRA_SHOW_HOST, cachedShow.host)
                    }
                    if (ep.guests.isNotBlank()) {
                        putString(TracklistContract.EXTRA_EPISODE_GUESTS, ep.guests)
                    }
                    if (ep.description.isNotBlank()) {
                        putString(TracklistContract.EXTRA_SHOW_DESCRIPTION, ep.description)
                    }
                    putString(TracklistContract.EXTRA_STATION_LABEL, cachedShow.stationLabel)
                    putString("series_title", snap.groupName)
                    putInt(TracklistContract.EXTRA_EPISODE_DURATION_SEC, ep.durationSec)
                }
                val meta = MediaMetadata.Builder()
                    .setTitle(ep.episodeTitle)
                    .setSubtitle(cachedShow.showTitle)
                    .setArtist(cachedShow.host.ifBlank { cachedShow.stationLabel })
                    .setAlbumTitle(cachedShow.showTitle)
                    .setDescription(ep.description)
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .setExtras(extras)
                    .build()
                MediaItem.Builder()
                    .setMediaId("${TracklistContract.TALK_EPISODE_PREFIX}$rawStationId::${cachedShow.showId}::${ep.audioKey}")
                    .setMediaMetadata(meta)
                    .build()
            }
        }
        return emptyList()
    }

    private suspend fun buildTracklistStationSongs(rawStationId: String): List<MediaItem> {
        val group = getStationGroupContainingMedia(rawStationId) ?: return emptyList()
        // Serve directly from TracklistCatalogCache (or await in-flight catalog build to prevent empty-list races)
        val snap = getOrBuildTracklistCatalog(group)
        val cachedTracks = snap?.stations?.find { it.mediaId == rawStationId }?.tracks
            ?: snap?.virtualCollections?.find { it.virtualMediaId == rawStationId }?.tracks
        val tracks = if (cachedTracks != null) {
            cachedTracks
        } else {
            val st = getRadioStation(group, rawStationId) as? TracklistCapableStation ?: return emptyList()
            if (!st.supportsTracklist()) return emptyList()
            st.getCleanTracks()
        }
        val items = ArrayList<MediaItem>(tracks.size)
        for ((idx, track) in tracks.withIndex()) {
            val extras = Bundle().apply {
                putString(TracklistContract.EXTRA_STATION_ID, rawStationId)
                putString(TracklistContract.EXTRA_TRACK_ID, track.id)
                putString(TracklistContract.EXTRA_TRACK_TITLE, track.title)
                putString(TracklistContract.EXTRA_TRACK_ARTIST, track.artist)
                putString(TracklistContract.EXTRA_TRACK_ALBUM, track.stationName)
                putInt(TracklistContract.EXTRA_TRACK_MAX_YEAR, track.maxYear)
                putInt(TracklistContract.EXTRA_TRACK_INDEX, idx)
                putInt(TracklistContract.EXTRA_TRACK_COUNT, tracks.size)
                putInt(TracklistContract.EXTRA_STATION_TRACK_COUNT, tracks.size)
                if (track.skipAlbumArt) {
                    putBoolean(TracklistContract.EXTRA_SKIP_ALBUM_ART, true)
                }
            }
            val meta = MediaMetadata.Builder()
                .setTitle(track.title)
                .setSubtitle(track.artist)
                .setArtist(track.artist)
                .setAlbumTitle(track.stationName)
                .setDescription(track.stationName)
                .setIsPlayable(true)
                .setIsBrowsable(false)
                .setExtras(extras)
                .build()
            items.add(
                MediaItem.Builder()
                    .setMediaId(TracklistContract.SONG_PREFIX + rawStationId + "::" + track.id)
                    .setMediaMetadata(meta)
                    .build()
            )
        }
        return items
    }

    private fun withStationReadyOnMain(
        group: StationGroup,
        mediaId: String,
        onReady: (RadioStation) -> Unit
    ) {
        // Only short-circuit synchronously on Main when the station is already instantiated in cache;
        // uncached Gen1/Gen2/RPF3/RPF7/RPF9 station creation and metadata init MUST run on Dispatchers.IO.
        val cachedStation = stationCache[mediaId]
        if (cachedStation != null && DynamicThemeManager.isThemeScanWarm()) {
            onReady(cachedStation)
            return
        }
        val expectedToken = ++stationSwitchToken
        serviceScope.launch(Dispatchers.IO) {
            if (!DynamicThemeManager.isThemeScanWarm()) {
                DynamicThemeManager.findNoisePackForSeries(applicationContext, group.groupName)
            }
            prewarmRpf9IndexOnceOnIo(group)
            val st = getRadioStation(group, mediaId) ?: return@launch
            withContext(Dispatchers.Main.immediate) {
                if (stationSwitchToken == expectedToken) {
                    onReady(st)
                }
            }
        }
    }

    private fun isVirtualTracklistStation(mediaId: String): Boolean =
        mediaId.startsWith(TracklistContract.RPF9_MIX_STATION_PREFIX) ||
            mediaId.startsWith(TracklistContract.RPF9_AMBIENT_STATION_PREFIX) ||
            mediaId.startsWith(TracklistContract.RPF3_AMBIENT_STATION_PREFIX) ||
            mediaId.startsWith(TracklistContract.RPF7_AMBIENT_STATION_PREFIX)

    private fun getRadioStation(group: StationGroup, mediaId: String): RadioStation? {
        if (mediaId.isBlank()) return null

        if (!isVirtualTracklistStation(mediaId) && !fullStationList.any { x -> x.mediaId == mediaId }) {
            return null
        }

        stationCache[mediaId]?.let { return it }

        val lock = stationCreationLocks.computeIfAbsent(mediaId) { Any() }
        return synchronized(lock) {
            stationCache[mediaId]?.let { return@synchronized it }

            val station = buildRadioStation(group, mediaId)
            if (station != null) {
                station.onMetadataChanged = { updatedMeta ->
                    val forward = {
                        if (activeStation?.mediaId == station.mediaId && pendingIncomingStation == null) {
                            radioPlayer.updateSessionMetadata(updatedMeta)
                        }
                    }
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        forward()
                    } else {
                        Handler(Looper.getMainLooper()).post { forward() }
                    }
                }
                stationCache[station.mediaItem.mediaId] = station
            }
            station
        }
    }

    private fun buildRadioStation(group: StationGroup, mediaId: String): RadioStation? {
        val sharedPref = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        val adsEnabled = sharedPref?.getBoolean(getString(R.string.ads_enabled_preference_key), false) ?: false
        val weatherChatterEnabled = sharedPref?.getBoolean(getString(R.string.weather_chatter_enabled_preference_key), false) ?: false
        val newsReportsEnabled = sharedPref?.getBoolean(getString(R.string.news_reports_preference_key), false) ?: false
        val gen2EngineMode = Gen2BroadcastEngineMode.fromPref(
            sharedPref?.getString(Gen2BroadcastEngineMode.PREF_KEY, Gen2BroadcastEngineMode.ENHANCED_RDHQ_HYBRID.prefValue)
        )
        val rpf3EngineMode = Rpf3BroadcastEngineMode.fromPref(
            sharedPref?.getString(Rpf3BroadcastEngineMode.PREF_KEY, Rpf3BroadcastEngineMode.ENHANCED_HYBRID.prefValue)
        )
        val rpf7EngineMode = Rpf7BroadcastEngineMode.fromPref(
            sharedPref?.getString(Rpf7BroadcastEngineMode.PREF_KEY, Rpf7BroadcastEngineMode.ENHANCED_HYBRID.prefValue)
        )

        if (group.isRpf9Group && (
                mediaId.startsWith(TracklistContract.RPF9_MIX_STATION_PREFIX) ||
                mediaId.startsWith(TracklistContract.RPF9_AMBIENT_STATION_PREFIX)
            )
        ) {
            val rpf9Index = ensureRpf9IndexOnIo(group) ?: return null
            if (mediaId.startsWith(TracklistContract.RPF9_MIX_STATION_PREFIX)) {
                val (_, channelId) = TracklistContract.parseVirtualStationGroupAndCollection(
                    mediaId,
                    TracklistContract.RPF9_MIX_STATION_PREFIX
                ) ?: return null
                val mix = rpf9Index.getMixByChannelId(channelId) ?: return null
                val iconUri = resolveSeriesItemIconUri(
                    group = group,
                    archiveId = rpf9Index.archiveId,
                    mix.channelId,
                    mix.displayName
                )
                return Rpf9CollectionTracklistStation.forClubMix(
                    stationGroupId = group.mediaItem.mediaId,
                    virtualMediaId = mediaId,
                    seriesIndex = rpf9Index,
                    mix = mix,
                    iconUri = iconUri
                )
            }
            if (mediaId.startsWith(TracklistContract.RPF9_AMBIENT_STATION_PREFIX)) {
                val (_, collectionId) = TracklistContract.parseVirtualStationGroupAndCollection(
                    mediaId,
                    TracklistContract.RPF9_AMBIENT_STATION_PREFIX
                ) ?: return null
                val amb = rpf9Index.getAmbientById(collectionId) ?: return null
                Rpf9VenueLabelRepository.ensureLoaded(applicationContext)
                return Rpf9CollectionTracklistStation.forAmbientCollection(
                    stationGroupId = group.mediaItem.mediaId,
                    virtualMediaId = mediaId,
                    seriesIndex = rpf9Index,
                    collection = amb
                )
            }
            return null
        }

        if (group.isRpf3Group && mediaId.startsWith(TracklistContract.RPF3_AMBIENT_STATION_PREFIX)) {
            if (!Rpf3KeyManager.isUnlocked(applicationContext)) {
                Rpf3KeyManager.ensureKeyLoaded(applicationContext)
            }
            if (!Rpf3KeyManager.isUnlocked(applicationContext)) return null
            val (_, collectionId) = TracklistContract.parseVirtualStationGroupAndCollection(
                mediaId,
                TracklistContract.RPF3_AMBIENT_STATION_PREFIX
            ) ?: return null
            val colDef = Rpf3VenueCatalog.getCollectionById(applicationContext, collectionId) ?: return null
            return Rpf3VenueCollectionStation.buildForCollection(
                stationGroupId = group.mediaItem.mediaId,
                virtualMediaId = mediaId,
                collectionDef = colDef,
                archivesByRole = group.getRpf3VenueArchivesByRole()
            )
        }

        if (group.isRpf7Group && mediaId.startsWith(TracklistContract.RPF7_AMBIENT_STATION_PREFIX)) {
            if (!Rpf7KeyManager.isUnlocked(applicationContext)) {
                Rpf7KeyManager.ensureKeysLoaded(applicationContext)
            }
            if (!Rpf7KeyManager.isUnlocked(applicationContext)) return null
            val (_, collectionId) = TracklistContract.parseVirtualStationGroupAndCollection(
                mediaId,
                TracklistContract.RPF7_AMBIENT_STATION_PREFIX
            ) ?: return null
            val colDef = Rpf7VenueCatalog.getCollectionById(applicationContext, collectionId) ?: return null
            val venueArch = group.getOrCreateRpf7VenueArchive() ?: return null
            return Rpf7VenueCollectionStation.buildForCollection(
                context = applicationContext,
                stationGroupId = group.mediaItem.mediaId,
                virtualMediaId = mediaId,
                collectionDef = colDef,
                venueArchive = venueArch
            )
        }

        val stationMedia = group.stationList.find { x -> x.mediaId == mediaId } ?: return null
        if (group.isRpf9Group) {
            GTRadioLogger.log("GTRadioMusicService: Creating RPF9 station for ${stationMedia.mediaMetadata.title}")
            return group.createRpf9Station(
                group.mediaItem.mediaId,
                stationMedia.mediaId,
                stationMedia,
                radioPlayer,
                applicationContext,
                adsEnabled,
                weatherChatterEnabled,
                newsReportsEnabled
            )
        }
        if (group.isGen1RawGroup) {
            GTRadioLogger.log("GTRadioMusicService: Creating Gen1 Raw station for ${stationMedia.mediaMetadata.title}")
            return group.createGen1RawStation(
                group.mediaItem.mediaId,
                stationMedia.mediaId,
                stationMedia,
                radioPlayer,
                applicationContext,
                adsEnabled,
                weatherChatterEnabled,
                newsReportsEnabled
            )
        }
        if (group.isRpf3Group) {
            if (!Rpf3KeyManager.isUnlocked(this)) {
                Rpf3KeyManager.ensureKeyLoaded(this)
            }
            if (!Rpf3KeyManager.isUnlocked(this)) {
                serviceScope.launch(Dispatchers.Main.immediate) {
                    Toast.makeText(
                        applicationContext,
                        "GTA IV/EFLC key not found. Select a folder containing GTAIV.exe, EFLC.exe, or a key .dat file in Settings -> Game Key Directory.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return null
            }
            GTRadioLogger.log("GTRadioMusicService: Creating GTA IV RPF station for ${stationMedia.mediaMetadata.title}")
            return group.createRpf3Station(
                group.mediaItem.mediaId,
                stationMedia.mediaId,
                stationMedia,
                radioPlayer,
                applicationContext,
                adsEnabled,
                weatherChatterEnabled,
                newsReportsEnabled,
                rpf3EngineMode
            )
        }
        if (group.isRpf7Group) {
            if (!Rpf7KeyManager.isUnlocked(this)) {
                Rpf7KeyManager.ensureKeysLoaded(this)
            }
            if (!Rpf7KeyManager.isUnlocked(this)) {
                serviceScope.launch(Dispatchers.Main.immediate) {
                    Toast.makeText(
                        applicationContext,
                        "GTA V keys not found. Select a folder with GTA5.exe or key files in Settings -> Game Key Directory.",
                        Toast.LENGTH_LONG
                    ).show()
                }
                return null
            }
            GTRadioLogger.log("GTRadioMusicService: Creating GTA V RPF station for ${stationMedia.mediaMetadata.title}")
            return group.createRpf7Station(
                group.mediaItem.mediaId,
                stationMedia.mediaId,
                stationMedia,
                radioPlayer,
                applicationContext,
                adsEnabled,
                weatherChatterEnabled,
                newsReportsEnabled,
                rpf7EngineMode
            )
        }
        if (group.isGen2RawGroup && mediaId.contains("#SA_RAW#")) {
            val code = mediaId.substringAfter("#SA_RAW#")
            val stationArch = group.getOrCreateArchive(code) ?: return null
            val advertsArch = group.getOrCreateArchive("ADVERTS")
            val stMeta = Gen2MetadataRepository.getByStreamCode(applicationContext, code) ?: return null
            return Gen2RawRadioStation(
                group.mediaItem.mediaId,
                stationMedia.mediaId,
                stationMedia,
                stationArch,
                advertsArch,
                stMeta,
                radioPlayer,
                applicationContext,
                adsEnabled,
                weatherChatterEnabled,
                gen2EngineMode
            )
        }
        val folderContents = group.folderDoc.listFiles()
        val stationDoc = folderContents.find { x -> x.isDirectory && x.uri.toString() == stationMedia.mediaId } ?: return null

        when (group.generation) {
            1 -> {
                return Gen1RadioStation(group.mediaItem.mediaId, stationMedia.mediaId, stationMedia, stationDoc, radioPlayer, applicationContext)
            }
            2 -> {
                val advertsDoc = folderContents.find { x -> x.name?.uppercase()?.contains("ADVERTS") == true } ?: return null
                return Gen2RadioStation(group.mediaItem.mediaId, stationMedia.mediaId, stationMedia, stationDoc, advertsDoc, radioPlayer, applicationContext, adsEnabled, weatherChatterEnabled, gen2EngineMode)
            }
            3 -> {
                val advertsDoc = folderContents.find { x -> x.name?.uppercase()?.contains("ADVERTS") == true } ?: return null
                val newsDoc = folderContents.find { x -> x.name?.uppercase()?.contains("NEWS") == true } ?: return null
                val weatherDoc = folderContents.find { x -> x.name?.uppercase()?.contains("WEATHER") == true } ?: return null
                return Gen3RadioStation(group.mediaItem.mediaId, stationMedia.mediaId, stationMedia, stationDoc, advertsDoc, newsDoc, weatherDoc, radioPlayer, applicationContext, adsEnabled, weatherChatterEnabled, newsReportsEnabled)
            }
            else -> {
                return null
            }
        }
    }

    private fun getStationGroupContainingMedia(mediaId: String): StationGroup? {
        TracklistContract.parseVirtualStationGroupAndCollection(mediaId, TracklistContract.RPF9_MIX_STATION_PREFIX)?.let {
            return getStationGroup(it.first)
        }
        TracklistContract.parseVirtualStationGroupAndCollection(mediaId, TracklistContract.RPF9_AMBIENT_STATION_PREFIX)?.let {
            return getStationGroup(it.first)
        }
        TracklistContract.parseVirtualStationGroupAndCollection(mediaId, TracklistContract.RPF3_AMBIENT_STATION_PREFIX)?.let {
            return getStationGroup(it.first)
        }
        TracklistContract.parseVirtualStationGroupAndCollection(mediaId, TracklistContract.RPF7_AMBIENT_STATION_PREFIX)?.let {
            return getStationGroup(it.first)
        }
        return stationGroups.find { x -> x.stationList.any { y -> y.mediaId == mediaId } }
    }

    private fun getStationGroup(stationGroupId: String): StationGroup? {
        return stationGroups.find { x -> x.mediaItem.mediaId == stationGroupId }
    }

    private inner class PlayerEventListener : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    RadioTelemetryBridge.setTuningOrPreparing(true)
                }
                Player.STATE_READY -> {
                    RadioTelemetryBridge.setTuningOrPreparing(false)
                    RadioTelemetryBridge.setPlaybackActive(exoPlayer.playWhenReady)
                }
                Player.STATE_IDLE, Player.STATE_ENDED -> {
                    RadioTelemetryBridge.setTuningOrPreparing(false)
                    RadioTelemetryBridge.setPlaybackActive(false)
                }
            }
            if (playbackState == Player.STATE_READY && exoPlayer.playWhenReady) {
                playerReadyForCurrentSwitch = true
            }
            if (playbackMode == PlaybackMode.TRACKLIST && playbackState == Player.STATE_READY) {
                if (isTalkPlayback) {
                    val currentEp = activeTalkEpisodes.getOrNull(activeTalkIndex)
                    if (currentEp != null) {
                        val isPod = isPodcastPlayback || currentEp.isPodcast
                        val expectedDur = if (isPod) {
                            activePodcastShow?.episodes?.getOrNull(activeTalkIndex)?.durationMs
                                ?: (currentEp.durationSec * 1000L)
                        } else {
                            currentEp.durationSec * 1000L
                        }
                        val playerDur = radioPlayer.getDurationMs()
                        val resolvedDur = TracklistContract.resolveEffectiveDurationMs(
                            playerDurationMs = playerDur,
                            sessionDurationMs = expectedDur,
                            metadataDurationMs = expectedDur
                        )
                        val st = activeTalkStation
                        val seriesGroup = if (isPod) {
                            activePodcastGroupId?.let { getStationGroup(it) }
                        } else {
                            st?.let { getStationGroupContainingMedia(it.mediaId) }
                        }
                        val seriesTitle = seriesGroup?.groupName ?: ""
                        val iconUri = resolveSpokenWordIconUri(
                            isPodcast = isPod,
                            ep = currentEp,
                            seriesGroup = seriesGroup,
                            station = st,
                            rpf9ArchiveId = if (isPod) {
                                activePodcastSeriesIndex?.archiveId
                            } else {
                                seriesGroup?.rpf9SeriesIndex?.archiveId
                            },
                            podcastShow = if (isPod) activePodcastShow else null
                        )
                        val art = DynamicThemeManager.getCachedBitmap(iconUri, 512)
                        publishTalkEpisodeMetadata(currentEp, seriesTitle, iconUri, art, resolvedDur)
                    } else {
                        mediaLibrarySession.setSessionExtras(buildSessionExtras())
                    }
                } else {
                    val currentTrack = activeTracklistTracks.getOrNull(activeTracklistIndex)
                    if (currentTrack != null) {
                        val dur = radioPlayer.getDurationMs()
                        val art = AlbumArtDownloader.getMemoryCachedAlbumArt(currentTrack.artist, currentTrack.title)
                        val changed = publishTracklistMetadataIfChanged(currentTrack, activeTracklistIndex, art, dur)
                        if (changed) {
                            mediaLibrarySession.setSessionExtras(buildSessionExtras())
                        }
                    } else {
                        mediaLibrarySession.setSessionExtras(buildSessionExtras())
                    }
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady && exoPlayer.playbackState == Player.STATE_READY) {
                playerReadyForCurrentSwitch = true
                RadioTelemetryBridge.setTuningOrPreparing(false)
                RadioTelemetryBridge.setPlaybackActive(true)
            } else if (!playWhenReady) {
                RadioTelemetryBridge.setTuningOrPreparing(false)
                RadioTelemetryBridge.setPlaybackActive(false)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            RadioTelemetryBridge.setTuningOrPreparing(false)
            RadioTelemetryBridge.setPlaybackActive(false)
            radioPlayer.setTransitionLoading(false)
            var message = R.string.generic_error
            when (error.errorCode) {
                ExoPlaybackException.TYPE_SOURCE -> {
                    message = R.string.error_media_not_found
                    Log.e("GTRadioMusicService", "TYPE_SOURCE: " + error.message)
                }
                ExoPlaybackException.TYPE_RENDERER -> {
                    Log.e("GTRadioMusicService", "TYPE_RENDERER: " + error.message)
                }
                ExoPlaybackException.TYPE_UNEXPECTED -> {
                    Log.e("GTRadioMusicService", "TYPE_UNEXPECTED: " + error.message)
                }
                ExoPlaybackException.TYPE_REMOTE -> {
                    Log.e("GTRadioMusicService", "TYPE_REMOTE: " + error.message)
                }
            }
            Toast.makeText(
                applicationContext,
                message,
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroy() {
        cancelSleepTimer()
        prewarmJob?.cancel()
        prewarmJob = null
        cancelNeighborPrewarm(discardSnapshots = true)
        cancelPendingSeamlessSwitch(restoreFadeGain = false)
        serviceScope.cancel()
        if (playbackMode == PlaybackMode.TRACKLIST) {
            activeTracklistStation?.stopCleanTrackPlayback()
            clearTalkPlaybackState()
            radioPlayer.stopCleanQueue()
            radioPlayer.isTracklistMode = false
        }
        for (st in stationCache.values) {
            st.release()
        }
        stationCache.clear()
        Gen3StreamBlockCache.clear()
        Rpf9StreamingDataSource.clearSeekableCache()
        Rpf9StreamingDataSource.clearPrewarmCache()
        mediaLibrarySession.run {
            release()
        }
        radioAudioProcessor.setRpf3EngineActive(false)
        radioPlayer.removeListener(playerListener)
        radioPlayer.release()
        djVoiceOverlayPlayer.release()
        super.onDestroy()
    }
}
