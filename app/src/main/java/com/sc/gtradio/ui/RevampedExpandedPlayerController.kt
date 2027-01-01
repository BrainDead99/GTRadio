package com.sc.gtradio.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sc.gtradio.R
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.databinding.ItemRevampedSongRowBinding
import com.sc.gtradio.databinding.SheetRevampedDspOptionsBinding
import com.sc.gtradio.databinding.SheetRevampedQueueBinding
import com.sc.gtradio.databinding.ViewRevampedExpandedPlayerBinding
import com.sc.gtradio.media.EMPTY_PLAYBACK_STATE
import com.sc.gtradio.media.GTRadioPlaybackState
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.NOTHING_PLAYING
import com.sc.gtradio.media.PlaybackMode
import com.sc.gtradio.media.Rpf3HeadsetPolishMode
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.ExpandedPlayerMode
import com.sc.gtradio.media.core.RadioHardwareTelemetry
import com.sc.gtradio.media.core.RadioSegmentType
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.RevampedHubLogic
import com.sc.gtradio.media.core.RevampedPlayerLogic
import com.sc.gtradio.media.core.SleepTimerMode
import com.sc.gtradio.media.core.SleepTimerState
import com.sc.gtradio.media.core.StationInfoRepository
import com.sc.gtradio.media.core.TracklistContract
import com.sc.gtradio.media.lyrics.LrcParser
import com.sc.gtradio.media.lyrics.LyricsDocument
import com.sc.gtradio.media.lyrics.LyricsFetchResult
import com.sc.gtradio.media.lyrics.LyricsRepository
import com.sc.gtradio.media.rpf3.Rpf3CombineMode
import com.sc.gtradio.media.groupName
import com.sc.gtradio.media.iconBitmap
import com.sc.gtradio.media.mediaId
import com.sc.gtradio.media.stationName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Phase R3 Expanded Fullscreen Player controller.
 *
 * Features:
 * - Pearl-White + static top Aurora canvas with Mesh-style bottom Silk-Wave visualizer
 * - Material 3 Expressive 68dp Play/Pause button morphing between 20dp squircle & 34dp circle
 * - Strict mode distinction: Live Radio hides SeekBar, timestamps, Shuffle/Repeat, and Queue
 * - Zero Heart button; every visible button performs a real working action
 * - Interactive rubber-band swipe-down dismissal + Android 16 Predictive Back support
 */
class RevampedExpandedPlayerController(
    private val context: Context,
    private val hostContainer: FrameLayout,
    private val scope: CoroutineScope,
    private val musicServiceConnection: MusicServiceConnection,
    private val onVisibilityChanged: (Boolean) -> Unit,
    private val onExpansionProgressChanged: (Float) -> Unit = {}
) {
    private val density = context.resources.displayMetrics.density
    private var _binding: ViewRevampedExpandedPlayerBinding? = null
    private val binding: ViewRevampedExpandedPlayerBinding
        get() = ensureInflated()

    private val playPauseBgDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(
            RevampedBrandPalette.VIOLET,
            RevampedBrandPalette.MAGENTA,
            RevampedBrandPalette.PINK
        )
    ).apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 34f * density
    }
    private var playPauseCornerAnim: ValueAnimator? = null
    private var lastMorphIsPlaying: Boolean? = null

    private var isOpen = false
    private var expansionProgress = 0f
    private var expansionSpring: SpringAnimation? = null
    private var isUserSeeking = false
    private var lastSeekRequestMs = 0L
    private var currentPlaybackState: GTRadioPlaybackState = EMPTY_PLAYBACK_STATE
    private var currentNowPlaying: MediaMetadata = NOTHING_PLAYING
    private var currentSessionExtras: Bundle? = null
    private var lastArtPopKey: String? = null
    private var lastBoundTrackKey: String? = null
    private var hasBoundRealArtwork: Boolean = false
    private var heroArtLoadJob: Job? = null
    private var pullDragStartProgress = 1f
    private var seekTickerJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var telemetryJob: Job? = null
    private var latestSleepTimerState: SleepTimerState = SleepTimerState()
    private var latestTelemetry: RadioHardwareTelemetry = RadioTelemetryBridge.telemetry.value
    private var activeDspSheetBinding: SheetRevampedDspOptionsBinding? = null

    // Pearl-Aurora Opt-In Gen4 Synced Lyrics State
    private var systemLeftInsetPx = 0
    private var systemTopInsetPx = 0
    private var systemRightInsetPx = 0
    private var systemBottomInsetPx = 0
    private var isLyricsPanelOpen = false
    private var isLyricsFullscreen = false
    private var isSyncBarOpen = false
    private var activeLyricsTrackKey: String? = null
    private var activeLyricsArtist: String = ""
    private var activeLyricsTitle: String = ""
    private var activeLyricsAlbum: String = ""
    private var activeLyricsResult: LyricsFetchResult? = null
    private var activeLyricsDoc: LyricsDocument? = null
    private var activeOffsetMs: Long = 0L
    private var activeHasManualOffset: Boolean = false
    private var userForcedPlain: Boolean = false
    private var isSyncedModeActive: Boolean = false
    private var activeLyricLineIndex: Int = -1
    private var lastPreviewLineText: String? = null
    private var manualScrollPauseUntilMs: Long = 0L
    private var lyricsFetchJob: Job? = null
    private var lyricsSyncTickerJob: Job? = null
    private lateinit var lyricsAdapter: RevampedLyricsAdapter
    private lateinit var lyricsLayoutManager: LinearLayoutManager

    init {
        hostContainer.visibility = View.GONE
        setupHostInsets()
    }

    private fun ensureInflated(): ViewRevampedExpandedPlayerBinding {
        _binding?.let { return it }
        val b = ViewRevampedExpandedPlayerBinding.inflate(
            LayoutInflater.from(context),
            hostContainer,
            true
        )
        _binding = b
        b.expandedAuroraBackground.setAuroraMode(AuroraMode.AMBIENT_CONTINUOUS)
        b.expandedAuroraBackground.setExpandedEmphasis(true)
        b.expandedAuroraBackground.setStaticMode(false)
        b.expandedAuroraBackground.setPlaybackActive(currentPlaybackState.isPlaying)
        b.expandedPlayPauseBtn.background = playPauseBgDrawable
        b.expandedTrackTitle.isSelected = true
        b.expandedTrackSubtitle.isSelected = true
        b.expandedArtCard.clipToOutline = true
        RevampedArtworkLoader.applyRoundedCornerClip(b.expandedHeroArt, 24f)
        RevampedArtworkLoader.applyRoundedCornerClip(b.lyricsHeaderArt, 12f)

        applyContentColumnInsets()
        setupControls()
        setupLyricsUi()
        setupSwipeDownGesture()
        ViewCompat.requestApplyInsets(hostContainer)
        return b
    }

    private fun setupHostInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(hostContainer) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            systemLeftInsetPx = sys.left
            systemTopInsetPx = sys.top
            systemRightInsetPx = sys.right
            systemBottomInsetPx = sys.bottom
            if (_binding != null) {
                applyContentColumnInsets()
            }
            insets
        }
    }

    private fun applyContentColumnInsets() {
        val b = _binding ?: return
        val basePadH = (18f * density).roundToInt()
        val basePadTop = (4f * density).roundToInt()
        val basePadBottom = if (isLyricsPanelOpen && isLyricsFullscreen) {
            (16f * density).roundToInt()
        } else {
            (24f * density).roundToInt()
        }
        b.expandedContentColumn.updatePadding(
            left = basePadH + systemLeftInsetPx,
            top = basePadTop + systemTopInsetPx,
            right = basePadH + systemRightInsetPx,
            bottom = basePadBottom + systemBottomInsetPx
        )
    }

    private fun setupControls() {
        RevampedArtworkLoader.attachSpringPress(binding.expandedMoreBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(binding.expandedPlayPauseBtn, 0.91f)
        RevampedArtworkLoader.attachSpringPress(binding.expandedInnerLeftBtn, 0.88f)
        RevampedArtworkLoader.attachSpringPress(binding.expandedInnerRightBtn, 0.88f)
        RevampedArtworkLoader.attachSpringPress(binding.expandedOuterLeftBtn, 0.88f)
        RevampedArtworkLoader.attachSpringPress(binding.expandedOuterRightBtn, 0.88f)
        RevampedArtworkLoader.attachSpringPress(binding.expandedDspQuickBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(binding.expandedQueueBtn, 0.90f)

        binding.expandedMoreBtn.setOnClickListener { showDspOptionsSheet() }
        binding.expandedDspQuickBtn.setOnClickListener { showDspOptionsSheet() }
        binding.expandedSleepTimerPill.setOnClickListener { showDspOptionsSheet() }
        binding.expandedQueueBtn.setOnClickListener { showQueueBottomSheet() }

        binding.expandedPlayPauseBtn.setOnClickListener {
            if (currentPlaybackState.isPlaying) {
                musicServiceConnection.transportControls.pause()
            } else {
                musicServiceConnection.transportControls.play()
            }
        }

        binding.expandedInnerLeftBtn.setOnClickListener {
            when (resolveCurrentMode()) {
                ExpandedPlayerMode.PODCAST_TALK ->
                    musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_SEEK_BACK_15, null)
                else -> musicServiceConnection.transportControls.skipToPrevious()
            }
        }

        binding.expandedInnerRightBtn.setOnClickListener {
            when (resolveCurrentMode()) {
                ExpandedPlayerMode.PODCAST_TALK ->
                    musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_SEEK_FORWARD_15, null)
                else -> musicServiceConnection.transportControls.skipToNext()
            }
        }

        binding.expandedOuterLeftBtn.setOnClickListener {
            when (resolveCurrentMode()) {
                ExpandedPlayerMode.PODCAST_TALK -> musicServiceConnection.transportControls.skipToPrevious()
                ExpandedPlayerMode.TRACKLIST_MUSIC ->
                    musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_TOGGLE_SHUFFLE, null)
                ExpandedPlayerMode.LIVE_RADIO -> Unit
            }
        }

        binding.expandedOuterRightBtn.setOnClickListener {
            when (resolveCurrentMode()) {
                ExpandedPlayerMode.PODCAST_TALK -> musicServiceConnection.transportControls.skipToNext()
                ExpandedPlayerMode.TRACKLIST_MUSIC ->
                    musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_CYCLE_REPEAT, null)
                ExpandedPlayerMode.LIVE_RADIO -> Unit
            }
        }

        binding.expandedSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.expandedElapsedTime.text = RevampedHubLogic.formatDurationMmSs(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                lastSeekRequestMs = SystemClock.elapsedRealtime()
                musicServiceConnection.transportControls.seekTo((seekBar?.progress ?: 0).toLong())
            }
        })
    }

    private fun effectiveTravelHeightPx(): Float {
        return hostContainer.height.takeIf { it > 0 }?.toFloat()
            ?: context.resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(480f * density)
    }

    private fun applyExpansionVisuals(rawProgress: Float) {
        val p = rawProgress.coerceIn(0f, 1f)
        expansionProgress = p
        val travel = effectiveTravelHeightPx()
        binding.expandedPlayerRoot.translationY = (1f - p) * travel
        val scale = 0.975f + 0.025f * p
        binding.expandedPlayerRoot.scaleX = scale
        binding.expandedPlayerRoot.scaleY = scale
        // Keep the Pearl-Aurora backdrop opaque during programmatic open/close so underlying Hub text never bleeds through
        binding.expandedPlayerRoot.alpha = 1f
        onExpansionProgressChanged(p)
    }

    /**
     * Supports continuous `0f -> 1f` finger-tracking directly from the Mini-Player drag-up gesture.
     */
    fun beginInteractiveExpand() {
        expansionSpring?.cancel()
        if (hostContainer.visibility != View.VISIBLE) {
            renderFullState()
            applyExpansionVisuals(expansionProgress)
            hostContainer.visibility = View.VISIBLE
        } else {
            applyExpansionVisuals(expansionProgress)
        }
    }

    fun updateInteractiveDragProgress(progress: Float) {
        expansionSpring?.cancel()
        if (hostContainer.visibility != View.VISIBLE) {
            renderFullState()
            applyExpansionVisuals(progress)
            hostContainer.visibility = View.VISIBLE
        } else {
            applyExpansionVisuals(progress)
        }
    }

    fun finishInteractiveDrag(velocityY: Float) {
        val shouldOpen = velocityY < -650f * density || (velocityY <= 650f * density && expansionProgress >= 0.34f)
        if (shouldOpen) {
            animateToProgress(target = 1f, initialVelocityProgressPerSec = (-velocityY / effectiveTravelHeightPx()).coerceIn(-4f, 6f))
        } else {
            animateToProgress(target = 0f, initialVelocityProgressPerSec = (-velocityY / effectiveTravelHeightPx()).coerceIn(-6f, 4f))
        }
    }

    private fun animateToProgress(target: Float, initialVelocityProgressPerSec: Float = 0f) {
        expansionSpring?.cancel()
        val opening = target >= 0.5f
        if (opening) {
            val wasOpen = isOpen
            isOpen = true
            // Pre-bind artwork & initial offscreen position BEFORE revealing hostContainer to eliminate mid-morph flashes
            renderFullState()
            applyExpansionVisuals(expansionProgress)
            if (hostContainer.visibility != View.VISIBLE) {
                hostContainer.visibility = View.VISIBLE
            }
            syncPlaybackTickers()
            if (!wasOpen) {
                animateArtworkPop()
                onVisibilityChanged(true)
            }
        } else {
            isOpen = false
            seekTickerJob?.cancel()
            seekTickerJob = null
        }

        val holder = FloatValueHolder(expansionProgress * 1000f)
        val springAnim = SpringAnimation(holder).apply {
            spring = SpringForce(target * 1000f).apply {
                dampingRatio = if (opening) 0.84f else 0.90f
                stiffness = if (opening) 380f else 440f
            }
            setStartVelocity(initialVelocityProgressPerSec * 1000f)
            minimumVisibleChange = 1f
            addUpdateListener { _, value, _ ->
                applyExpansionVisuals((value / 1000f).coerceIn(0f, 1f))
            }
            addEndListener { _, canceled, _, _ ->
                if (!canceled && !opening) {
                    applyExpansionVisuals(0f)
                    hostContainer.visibility = View.GONE
                    onVisibilityChanged(false)
                } else if (!canceled && opening) {
                    applyExpansionVisuals(1f)
                }
            }
        }
        expansionSpring = springAnim
        springAnim.start()
    }

    private fun isTouchInsideView(view: View, ev: MotionEvent): Boolean {
        if (view.visibility != View.VISIBLE || !view.isShown) return false
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val x = ev.rawX
        val y = ev.rawY
        return x >= loc[0] && x <= loc[0] + view.width && y >= loc[1] && y <= loc[1] + view.height
    }

    private fun setupSwipeDownGesture() {
        // Generous 48dp full-width top grab bar also collapses cleanly on tap
        binding.expandedGrabBarHitbox.setOnClickListener { collapse() }

        binding.expandedPlayerRoot.canStartPullDown = { ev ->
            when {
                // Always yield to horizontal drags on the Tracklist SeekBar
                isTouchInsideView(binding.expandedSeekContainer, ev) -> false
                // Yield to vertical scrolling inside the Lyrics list unless already at top
                isLyricsPanelOpen && binding.lyricsRecyclerView.canScrollVertically(-1) -> false
                else -> true
            }
        }
        binding.expandedPlayerRoot.onPullStart = {
            expansionSpring?.cancel()
            pullDragStartProgress = expansionProgress
        }
        binding.expandedPlayerRoot.onPullMove = { dyPx ->
            val travel = effectiveTravelHeightPx()
            val nextP = (pullDragStartProgress - (dyPx / travel)).coerceIn(0f, 1f)
            applyExpansionVisuals(nextP)
        }
        binding.expandedPlayerRoot.onPullEnd = { dyPx, velY ->
            val travel = effectiveTravelHeightPx()
            val draggedFrac = if (travel > 0f) dyPx / travel else 0f
            val shouldDismiss = velY > 650f * density ||
                (velY >= -500f * density && (draggedFrac >= 0.19f || expansionProgress < 0.81f))
            val velProg = (-velY / travel).coerceIn(-6f, 6f)
            animateToProgress(if (shouldDismiss) 0f else 1f, velProg)
        }
    }

    fun expand() {
        if (isOpen && expansionProgress >= 0.99f) return
        if (hostContainer.visibility != View.VISIBLE) {
            applyExpansionVisuals(0f)
        }
        animateToProgress(target = 1f)
    }

    fun collapse() {
        if (!isOpen && hostContainer.visibility != View.VISIBLE) return
        animateToProgress(target = 0f)
    }

    fun isExpanded(): Boolean = isOpen

    fun handleBackPress(): Boolean {
        if (isOpen && isLyricsPanelOpen) {
            closeLyricsPanel()
            return true
        }
        if (isOpen) {
            collapse()
            return true
        }
        return false
    }

    fun onStart() {
        sleepTimerJob?.cancel()
        sleepTimerJob = scope.launch {
            RadioTelemetryBridge.sleepTimer.collect { state ->
                latestSleepTimerState = state
                renderSleepTimerUi(state)
            }
        }
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            RadioTelemetryBridge.telemetry.collect { snap ->
                latestTelemetry = snap
                if (isOpen) {
                    syncLyricsForCurrentTrack()
                }
            }
        }
    }

    fun onStop() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        heroArtLoadJob?.cancel()
        heroArtLoadJob = null
        _binding?.expandedAuroraBackground?.pauseAnimation()
        seekTickerJob?.cancel()
        seekTickerJob = null
        lyricsSyncTickerJob?.cancel()
        lyricsSyncTickerJob = null
    }

    fun onResume() {
        _binding?.expandedAuroraBackground?.resumeAnimation()
        syncPlaybackTickers()
        if (isOpen) {
            syncLyricsForCurrentTrack()
        }
    }

    fun onPause() {
        _binding?.expandedAuroraBackground?.pauseAnimation()
        seekTickerJob?.cancel()
        seekTickerJob = null
        lyricsSyncTickerJob?.cancel()
        lyricsSyncTickerJob = null
    }

    fun onPlaybackStateUpdated(state: GTRadioPlaybackState) {
        currentPlaybackState = state
        _binding?.expandedAuroraBackground?.setPlaybackActive(state.isPlaying)
        if (isOpen) {
            renderTransportState()
            syncPlaybackTickers()
        }
    }

    fun onNowPlayingUpdated(metadata: MediaMetadata) {
        currentNowPlaying = metadata
        if (isOpen) {
            renderFullState()
            syncPlaybackTickers()
        }
    }

    fun onSessionExtrasUpdated(extras: Bundle?) {
        currentSessionExtras = extras
        if (isOpen) {
            renderFullState()
            syncPlaybackTickers()
        }
    }

    private fun isCurrentModeTracklist(): Boolean {
        val mode = currentSessionExtras?.getString(TracklistContract.EXTRA_PLAYBACK_MODE)
            ?: currentPlaybackState.extras?.getString(TracklistContract.EXTRA_PLAYBACK_MODE)
        if (mode == PlaybackMode.TRACKLIST.name) return true
        val mId = currentNowPlaying.mediaId.orEmpty()
        return mId.startsWith(TracklistContract.SONG_PREFIX) ||
            mId.startsWith(TracklistContract.TALK_EPISODE_PREFIX) ||
            mId.startsWith(TracklistContract.PODCAST_EPISODE_PREFIX)
    }

    private fun resolveSpokenWordFlags(): Pair<Boolean, Boolean> {
        val nowExtras = currentNowPlaying.extras
        val nowIsTalk = if (nowExtras?.containsKey(TracklistContract.EXTRA_IS_TALK_EPISODE) == true) {
            nowExtras.getBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, false)
        } else null
        val nowIsPod = if (nowExtras?.containsKey(TracklistContract.EXTRA_IS_PODCAST_EPISODE) == true) {
            nowExtras.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false)
        } else null
        return TracklistContract.resolveSpokenWordFlags(
            nowPlayingMediaId = currentNowPlaying.mediaId,
            nowPlayingIsTalk = nowIsTalk,
            nowPlayingIsPodcast = nowIsPod,
            sessionIsTalk = currentSessionExtras?.getBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, false) == true,
            sessionIsPodcast = currentSessionExtras?.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false) == true,
            stateIsTalk = currentPlaybackState.extras?.getBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, false) == true,
            stateIsPodcast = currentPlaybackState.extras?.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false) == true
        )
    }

    private fun resolveCurrentMode(): ExpandedPlayerMode {
        val (isTalk, isPod) = resolveSpokenWordFlags()
        return RevampedPlayerLogic.resolveExpandedPlayerVisibility(
            isTracklistMode = isCurrentModeTracklist(),
            isTalkEpisode = isTalk,
            isPodcastEpisode = isPod
        ).mode
    }

    private fun renderFullState() {
        val (isTalk, isPod) = resolveSpokenWordFlags()
        val vis = RevampedPlayerLogic.resolveExpandedPlayerVisibility(
            isTracklistMode = isCurrentModeTracklist(),
            isTalkEpisode = isTalk,
            isPodcastEpisode = isPod
        )

        val stationLabel = currentNowPlaying.stationName?.takeIf { it.isNotBlank() }
            ?: currentNowPlaying.albumTitle?.toString()?.takeIf { it.isNotBlank() }
            ?: currentNowPlaying.groupName?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.app_name)
        val title = currentNowPlaying.title?.toString()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.nothing_playing)

        binding.expandedStationName.text = stationLabel
        binding.expandedModeBadge.text = vis.modeBadgeText
        binding.expandedTrackTitle.text = title

        val artist = currentNowPlaying.artist?.toString()?.trim().orEmpty()
        val album = currentNowPlaying.albumTitle?.toString()?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals(artist, ignoreCase = true) && !it.equals(stationLabel, ignoreCase = true)
        }.orEmpty()
        val rawSub = currentNowPlaying.subtitle?.toString()?.trim().orEmpty()

        val displaySubtitle = when (vis.mode) {
            ExpandedPlayerMode.PODCAST_TALK -> {
                listOf(artist, stationLabel).filter { it.isNotBlank() }.distinct().joinToString(" • ")
            }
            ExpandedPlayerMode.TRACKLIST_MUSIC -> {
                listOf(artist.ifBlank { rawSub }, album).filter { it.isNotBlank() }.joinToString(" • ")
            }
            ExpandedPlayerMode.LIVE_RADIO -> {
                val isSong = currentNowPlaying.extras?.getBoolean("is_song", false) == true || currentNowPlaying.trackNumber == 1
                if (isSong && artist.isNotBlank()) {
                    listOf(artist, album).filter { it.isNotBlank() }.joinToString(" • ")
                } else {
                    val liveGenre = currentNowPlaying.extras?.getString(Rpf3CombineMode.EXTRA_LIVE_GENRE)
                        ?.takeIf { it.isNotBlank() }
                        ?: RadioTelemetryBridge.telemetry.value.liveGenre
                    val liveHost = currentNowPlaying.extras?.getString(Rpf3CombineMode.EXTRA_LIVE_HOST)
                        ?.takeIf { it.isNotBlank() }
                        ?: RadioTelemetryBridge.telemetry.value.liveHost
                    if (!liveGenre.isNullOrBlank() || !liveHost.isNullOrBlank()) {
                        RevampedHubLogic.formatStationSubtitle(liveGenre.orEmpty(), liveHost.orEmpty())
                    } else {
                        val subEraHint = currentNowPlaying.extras?.getString(Rpf3CombineMode.EXTRA_ACTIVE_SUB_ERA)
                            ?: currentNowPlaying.extras?.getString("series_sub_era")
                            ?: RadioTelemetryBridge.telemetry.value.activeSubEra
                        val info = StationInfoRepository.lookup(
                            context = context.applicationContext,
                            stationName = stationLabel.removeSuffix(" (Episodic)").trim(),
                            seriesHint = currentNowPlaying.groupName,
                            subEraHint = subEraHint
                        )
                        if (info != null) {
                            RevampedHubLogic.formatStationSubtitle(info.genre, info.djHost)
                        } else {
                            rawSub.ifBlank { artist }
                        }
                    }
                }
            }
        }
        binding.expandedTrackSubtitle.text = displaySubtitle
        binding.expandedTrackSubtitle.visibility = if (displaySubtitle.isBlank()) View.GONE else View.VISIBLE

        // Strict Mode Visibility
        binding.expandedSeekContainer.visibility = if (vis.showSeekBarAndTimestamps) View.VISIBLE else View.GONE
        binding.expandedQueueBtn.visibility = if (vis.showQueueButton) View.VISIBLE else View.INVISIBLE
        binding.expandedDspQuickBtn.visibility = if (vis.showQueueButton) View.VISIBLE else View.INVISIBLE

        when (vis.mode) {
            ExpandedPlayerMode.LIVE_RADIO -> {
                binding.expandedOuterLeftBtn.visibility = View.GONE
                binding.expandedOuterRightBtn.visibility = View.GONE
                binding.expandedInnerLeftBtn.setImageResource(R.drawable.skip_previous_24px)
                binding.expandedInnerRightBtn.setImageResource(R.drawable.skip_next_24px)
            }
            ExpandedPlayerMode.TRACKLIST_MUSIC -> {
                binding.expandedOuterLeftBtn.visibility = View.VISIBLE
                binding.expandedOuterRightBtn.visibility = View.VISIBLE
                binding.expandedOuterLeftBtn.setImageResource(R.drawable.shuffle_24px)
                binding.expandedInnerLeftBtn.setImageResource(R.drawable.skip_previous_24px)
                binding.expandedInnerRightBtn.setImageResource(R.drawable.skip_next_24px)
                val repeatMode = currentSessionExtras?.getInt(TracklistContract.EXTRA_REPEAT_MODE, TracklistContract.REPEAT_MODE_NONE)
                    ?: TracklistContract.REPEAT_MODE_NONE
                binding.expandedOuterRightBtn.setImageResource(
                    if (repeatMode == TracklistContract.REPEAT_MODE_ONE) R.drawable.repeat_one_24px else R.drawable.repeat_24px
                )
            }
            ExpandedPlayerMode.PODCAST_TALK -> {
                binding.expandedOuterLeftBtn.visibility = View.VISIBLE
                binding.expandedOuterRightBtn.visibility = View.VISIBLE
                binding.expandedOuterLeftBtn.setImageResource(R.drawable.skip_previous_24px)
                binding.expandedInnerLeftBtn.setImageResource(R.drawable.replay_15_24px)
                binding.expandedInnerRightBtn.setImageResource(R.drawable.forward_15_24px)
                binding.expandedOuterRightBtn.setImageResource(R.drawable.skip_next_24px)
            }
        }

        renderHeroArtwork(title = title, artist = artist, isTalk = isTalk, isPod = isPod)
        renderTransportState()
        renderSleepTimerUi(latestSleepTimerState)
        if (vis.showSeekBarAndTimestamps) {
            updateSeekBarAndTimestamps()
        }
        syncLyricsForCurrentTrack()
    }

    private fun renderSleepTimerUi(state: SleepTimerState) {
        val b = _binding ?: return
        val (isTalk, isPod) = resolveSpokenWordFlags()
        val isSpoken = isTalk || isPod
        if (state.isActive) {
            b.expandedSleepTimerPill.visibility = View.VISIBLE
            b.expandedSleepTimerPill.text = "Sleep • ${state.formattedBadge(isSpoken)}"
        } else {
            b.expandedSleepTimerPill.visibility = View.GONE
        }
        activeDspSheetBinding?.let { bindSleepTimerInSheet(it, state) }
    }

    private fun bindSleepTimerInSheet(
        sheetBinding: SheetRevampedDspOptionsBinding,
        state: SleepTimerState
    ) {
        val isTracklist = isCurrentModeTracklist()
        val (isTalk, isPod) = resolveSpokenWordFlags()
        val isSpoken = isTalk || isPod

        sheetBinding.dspSleepStatusText.text = if (state.isActive) {
            state.formattedSummary(isSpoken)
        } else {
            "Off — fades out gently before pausing"
        }
        sheetBinding.dspSleepStatusText.setTextColor(
            Color.parseColor(if (state.isActive) "#7C3AED" else "#6B7280")
        )
        sheetBinding.dspSleepCancelBtn.visibility = if (state.isActive) View.VISIBLE else View.GONE

        val activePresetMin = if (state.mode == SleepTimerMode.DURATION) {
            (state.totalDurationMs / 60_000L).toInt()
        } else -1

        fun styleChip(tv: android.widget.TextView, selected: Boolean) {
            tv.setBackgroundResource(
                if (selected) R.drawable.bg_revamped_filter_active else R.drawable.bg_revamped_filter_idle
            )
            tv.setTextColor(Color.parseColor(if (selected) "#7C3AED" else "#374151"))
        }
        styleChip(sheetBinding.dspSleepPreset15, activePresetMin == 15)
        styleChip(sheetBinding.dspSleepPreset30, activePresetMin == 30)
        styleChip(sheetBinding.dspSleepPreset45, activePresetMin == 45)
        styleChip(sheetBinding.dspSleepPreset60, activePresetMin == 60)

        if (isTracklist) {
            sheetBinding.dspSleepEndOfTrackBtn.visibility = View.VISIBLE
            sheetBinding.dspSleepEndOfTrackBtn.text = if (isSpoken) {
                "End of Current Episode"
            } else {
                "End of Current Song"
            }
            styleChip(sheetBinding.dspSleepEndOfTrackBtn, state.mode == SleepTimerMode.END_OF_TRACK)
        } else {
            sheetBinding.dspSleepEndOfTrackBtn.visibility = View.GONE
        }
    }

    private fun renderHeroArtwork(title: String, artist: String, isTalk: Boolean, isPod: Boolean) {
        val popKey = "${currentNowPlaying.mediaId}|$title|$artist"
        val trackChanged = (popKey != lastBoundTrackKey)
        if (popKey != lastArtPopKey) {
            lastArtPopKey = popKey
            animateArtworkPop()
        }
        if (trackChanged) {
            lastBoundTrackKey = popKey
            // Cancel any in-flight artwork load from the previous song so stale art never overwrites
            heroArtLoadJob?.cancel()
            heroArtLoadJob = null
            hasBoundRealArtwork = false
        }

        val isSong = currentNowPlaying.extras?.getBoolean("is_song", false) == true || currentNowPlaying.trackNumber == 1
        val albumArtEnabled = PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean("download_album_art_enabled", true)
        val isPlaceholder = currentNowPlaying.extras?.getBoolean("is_placeholder_art", false) == true

        fun applySquareCover(bmp: Bitmap) {
            hasBoundRealArtwork = true
            binding.expandedArtCard.setCardBackgroundColor(Color.parseColor("#180A33"))
            ImageViewCompat.setImageTintList(binding.expandedHeroArt, null)
            binding.expandedHeroArt.setPadding(0, 0, 0, 0)
            binding.expandedHeroArt.scaleType = ImageView.ScaleType.CENTER_CROP
            binding.expandedHeroArt.setImageBitmap(bmp)
            binding.lyricsHeaderArt.setPadding(0, 0, 0, 0)
            binding.lyricsHeaderArt.scaleType = ImageView.ScaleType.CENTER_CROP
            ImageViewCompat.setImageTintList(binding.lyricsHeaderArt, null)
            binding.lyricsHeaderArt.setImageBitmap(bmp)
        }

        fun applyLogoBitmap(bmp: Bitmap) {
            hasBoundRealArtwork = true
            val pad = (22f * density).roundToInt()
            binding.expandedArtCard.setCardBackgroundColor(Color.parseColor("#240A4E"))
            ImageViewCompat.setImageTintList(binding.expandedHeroArt, null)
            binding.expandedHeroArt.setPadding(pad, pad, pad, pad)
            binding.expandedHeroArt.scaleType = ImageView.ScaleType.FIT_CENTER
            binding.expandedHeroArt.setImageBitmap(bmp)
            val thumbPad = (4f * density).roundToInt()
            binding.lyricsHeaderArt.setPadding(thumbPad, thumbPad, thumbPad, thumbPad)
            binding.lyricsHeaderArt.scaleType = ImageView.ScaleType.FIT_CENTER
            ImageViewCompat.setImageTintList(binding.lyricsHeaderArt, null)
            binding.lyricsHeaderArt.setImageBitmap(bmp)
        }

        fun applySmartBitmap(bmp: Bitmap, cachedAnalysis: com.sc.gtradio.media.core.ArtworkEdgeAnalysis? = null) {
            val analysis = cachedAnalysis ?: RevampedArtworkLoader.analyzeBitmap(bmp)
            if (analysis.isOpaqueSquare) {
                hasBoundRealArtwork = true
                binding.expandedArtCard.setCardBackgroundColor(analysis.edgeColor)
                ImageViewCompat.setImageTintList(binding.expandedHeroArt, null)
                binding.expandedHeroArt.setPadding(0, 0, 0, 0)
                binding.expandedHeroArt.scaleType = ImageView.ScaleType.CENTER_CROP
                binding.expandedHeroArt.setImageBitmap(bmp)
                binding.lyricsHeaderArt.setPadding(0, 0, 0, 0)
                binding.lyricsHeaderArt.scaleType = ImageView.ScaleType.CENTER_CROP
                ImageViewCompat.setImageTintList(binding.lyricsHeaderArt, null)
                binding.lyricsHeaderArt.setImageBitmap(bmp)
            } else if (analysis.isOpaqueEdge) {
                hasBoundRealArtwork = true
                binding.expandedArtCard.setCardBackgroundColor(analysis.edgeColor)
                ImageViewCompat.setImageTintList(binding.expandedHeroArt, null)
                val pad = (10f * density).roundToInt()
                binding.expandedHeroArt.setPadding(0, pad, 0, pad)
                binding.expandedHeroArt.scaleType = ImageView.ScaleType.FIT_CENTER
                binding.expandedHeroArt.setImageBitmap(bmp)
                binding.lyricsHeaderArt.setPadding(0, 0, 0, 0)
                binding.lyricsHeaderArt.scaleType = ImageView.ScaleType.CENTER_CROP
                ImageViewCompat.setImageTintList(binding.lyricsHeaderArt, null)
                binding.lyricsHeaderArt.setImageBitmap(bmp)
            } else {
                applyLogoBitmap(bmp)
            }
        }

        fun applyFallbackGlyph() {
            hasBoundRealArtwork = false
            val pad = (52f * density).roundToInt()
            binding.expandedArtCard.setCardBackgroundColor(Color.parseColor("#240A4E"))
            binding.expandedHeroArt.setPadding(pad, pad, pad, pad)
            binding.expandedHeroArt.scaleType = ImageView.ScaleType.FIT_CENTER
            binding.expandedHeroArt.setImageResource(
                if (isPod || isTalk) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20
            )
            ImageViewCompat.setImageTintList(
                binding.expandedHeroArt,
                ColorStateList.valueOf(Color.parseColor("#E9D5FF"))
            )
            val thumbPad = (10f * density).roundToInt()
            binding.lyricsHeaderArt.setBackgroundResource(R.drawable.bg_revamped_icon_tile)
            binding.lyricsHeaderArt.setPadding(thumbPad, thumbPad, thumbPad, thumbPad)
            binding.lyricsHeaderArt.scaleType = ImageView.ScaleType.CENTER_INSIDE
            binding.lyricsHeaderArt.setImageResource(
                if (isPod || isTalk) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_music_note_20
            )
            ImageViewCompat.setImageTintList(
                binding.lyricsHeaderArt,
                ColorStateList.valueOf(Color.parseColor("#E9D5FF"))
            )
        }

        val artUri = currentNowPlaying.artworkUri
        val cachedUriEntry = RevampedArtworkLoader.findCachedByUri(artUri)
        val cachedThemeBmp = if (cachedUriEntry == null && artUri != null) {
            DynamicThemeManager.getCachedBitmap(artUri, RevampedArtworkLoader.TARGET_HERO_DIM_PX)
                ?: DynamicThemeManager.getCachedBitmap(artUri, 512)
        } else null

        // Prefer full crisp 600x600 disk/memory cover for music songs
        if (isSong && !isTalk && !isPod && albumArtEnabled && artist.isNotBlank() && title.isNotBlank()) {
            val memArt = AlbumArtDownloader.getMemoryCachedAlbumArt(artist, title)
                ?: RevampedArtworkLoader.getCached("song|${AlbumArtDownloader.cacheKey(artist, title)}")?.bitmap
            if (memArt != null && !memArt.isRecycled) {
                applySquareCover(memArt)
                return
            }
            val reqTag = "hero|$popKey"
            binding.expandedHeroArt.tag = reqTag
            val metaBmp = currentNowPlaying.iconBitmap
            // On track switch, ALWAYS replace previous song's cover immediately with new song meta,
            // station icon fallback, or clean glyph so old album art NEVER stays stuck behind new title/lyrics.
            when {
                metaBmp != null && !isPlaceholder -> applySmartBitmap(metaBmp)
                cachedUriEntry != null -> applySmartBitmap(cachedUriEntry.bitmap, cachedUriEntry.analysis)
                cachedThemeBmp != null -> applySmartBitmap(cachedThemeBmp)
                trackChanged || !hasBoundRealArtwork -> applyFallbackGlyph()
            }
            heroArtLoadJob?.cancel()
            heroArtLoadJob = scope.launch(Dispatchers.IO) {
                val diskBmp = AlbumArtDownloader.getCachedAlbumArt(context.applicationContext, artist, title)
                if (diskBmp != null && !diskBmp.isRecycled) {
                    RevampedArtworkLoader.putCached("song|${AlbumArtDownloader.cacheKey(artist, title)}", diskBmp)
                    withContext(Dispatchers.Main.immediate) {
                        if (binding.expandedHeroArt.tag == reqTag) {
                            applySquareCover(diskBmp)
                        }
                    }
                } else if (artUri != null && cachedUriEntry == null && cachedThemeBmp == null) {
                    val uriBmp = RevampedArtworkLoader.decodeDownsampledBitmap(
                        context.applicationContext,
                        artUri,
                        RevampedArtworkLoader.TARGET_HERO_DIM_PX
                    )
                    if (uriBmp != null && !uriBmp.isRecycled) {
                        val analysis = RevampedArtworkLoader.analyzeBitmap(uriBmp)
                        RevampedArtworkLoader.putCached("hero_uri|$artUri", uriBmp, analysis)
                        withContext(Dispatchers.Main.immediate) {
                            if (binding.expandedHeroArt.tag == reqTag) {
                                applySmartBitmap(uriBmp, analysis)
                            }
                        }
                    }
                }
            }
            return
        }

        // Talk Radio, Podcasts, and Live Radio non-song segments:
        // Prefer real bitmap OR resolved show/station artworkUri (NEVER overwrite with grey placeholder).
        val metaBmp = currentNowPlaying.iconBitmap
        when {
            metaBmp != null && !isPlaceholder -> applySmartBitmap(metaBmp)
            cachedUriEntry != null -> applySmartBitmap(cachedUriEntry.bitmap, cachedUriEntry.analysis)
            cachedThemeBmp != null -> applySmartBitmap(cachedThemeBmp)
            artUri != null -> {
                val reqTag = "hero_uri|$popKey"
                binding.expandedHeroArt.tag = reqTag
                if (trackChanged || !hasBoundRealArtwork) {
                    applyFallbackGlyph()
                }
                heroArtLoadJob?.cancel()
                heroArtLoadJob = scope.launch(Dispatchers.IO) {
                    val uriBmp = RevampedArtworkLoader.decodeDownsampledBitmap(
                        context.applicationContext,
                        artUri,
                        RevampedArtworkLoader.TARGET_HERO_DIM_PX
                    )
                    if (uriBmp != null && !uriBmp.isRecycled) {
                        val analysis = RevampedArtworkLoader.analyzeBitmap(uriBmp)
                        RevampedArtworkLoader.putCached("hero_uri|$artUri", uriBmp, analysis)
                        withContext(Dispatchers.Main.immediate) {
                            if (binding.expandedHeroArt.tag == reqTag) {
                                applySmartBitmap(uriBmp, analysis)
                            }
                        }
                    } else {
                        withContext(Dispatchers.Main.immediate) {
                            if (binding.expandedHeroArt.tag == reqTag && !hasBoundRealArtwork) {
                                applyFallbackGlyph()
                            }
                        }
                    }
                }
            }
            else -> applyFallbackGlyph()
        }
    }

    private fun animateArtworkPop() {
        binding.expandedArtCard.scaleX = 0.94f
        binding.expandedArtCard.scaleY = 0.94f
        SpringAnimation(binding.expandedArtCard, DynamicAnimation.SCALE_X, 1.0f).apply {
            spring.dampingRatio = 0.62f
            spring.stiffness = 320f
            start()
        }
        SpringAnimation(binding.expandedArtCard, DynamicAnimation.SCALE_Y, 1.0f).apply {
            spring.dampingRatio = 0.62f
            spring.stiffness = 320f
            start()
        }
    }

    private fun renderTransportState() {
        val playing = currentPlaybackState.isPlaying
        binding.expandedPlayPauseIcon.setImageResource(
            if (playing) R.drawable.pause_24px else R.drawable.play_arrow_24px
        )
        animatePlayPauseMorph(playing)

        val mode = resolveCurrentMode()
        if (mode == ExpandedPlayerMode.TRACKLIST_MUSIC) {
            val shuffleOn = currentSessionExtras?.getBoolean(TracklistContract.EXTRA_SHUFFLE_ENABLED, false) == true
            val repeatMode = currentSessionExtras?.getInt(TracklistContract.EXTRA_REPEAT_MODE, TracklistContract.REPEAT_MODE_NONE)
                ?: TracklistContract.REPEAT_MODE_NONE
            ImageViewCompat.setImageTintList(
                binding.expandedOuterLeftBtn,
                ColorStateList.valueOf(Color.parseColor(if (shuffleOn) "#7C3AED" else "#6B7280"))
            )
            ImageViewCompat.setImageTintList(
                binding.expandedOuterRightBtn,
                ColorStateList.valueOf(Color.parseColor(if (repeatMode != TracklistContract.REPEAT_MODE_NONE) "#7C3AED" else "#6B7280"))
            )
        } else if (mode == ExpandedPlayerMode.PODCAST_TALK) {
            ImageViewCompat.setImageTintList(
                binding.expandedOuterLeftBtn,
                ColorStateList.valueOf(Color.parseColor("#374151"))
            )
            ImageViewCompat.setImageTintList(
                binding.expandedOuterRightBtn,
                ColorStateList.valueOf(Color.parseColor("#374151"))
            )
        }
    }

    private fun animatePlayPauseMorph(isPlaying: Boolean) {
        if (lastMorphIsPlaying == isPlaying) return
        lastMorphIsPlaying = isPlaying
        val targetRadius = (if (isPlaying) 20f else 34f) * density
        val currentRadius = playPauseBgDrawable.cornerRadius
        playPauseCornerAnim?.cancel()
        playPauseCornerAnim = ValueAnimator.ofFloat(currentRadius, targetRadius).apply {
            duration = 220L
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                playPauseBgDrawable.cornerRadius = anim.animatedValue as Float
            }
            start()
        }
    }

    private fun updateSeekBarAndTimestamps() {
        val dur = musicServiceConnection.durationMs()
        if (dur > 0L) {
            binding.expandedSeekBar.isEnabled = true
            val maxInt = dur.toInt()
            if (binding.expandedSeekBar.max != maxInt) {
                binding.expandedSeekBar.max = maxInt
            }
            binding.expandedTotalTime.text = RevampedHubLogic.formatDurationMmSs(dur)

            val settling = isUserSeeking || (SystemClock.elapsedRealtime() - lastSeekRequestMs < 800L)
            if (!settling) {
                val pos = musicServiceConnection.currentPositionMs().coerceAtLeast(0L)
                val clamped = pos.coerceIn(0L, dur)
                binding.expandedSeekBar.progress = clamped.toInt()
                binding.expandedElapsedTime.text = RevampedHubLogic.formatDurationMmSs(clamped)
            }
        } else {
            // Avoid flashing "0:00 — --:--" while the track duration is still populating
            binding.expandedSeekBar.isEnabled = false
            binding.expandedSeekBar.max = 0
            binding.expandedSeekBar.progress = 0
            binding.expandedElapsedTime.text = ""
            binding.expandedTotalTime.text = ""
        }
    }

    private fun syncPlaybackTickers() {
        val shouldTick = isOpen && isCurrentModeTracklist()
        if (shouldTick) {
            if (seekTickerJob?.isActive != true) {
                seekTickerJob = scope.launch {
                    while (isActive) {
                        updateSeekBarAndTimestamps()
                        delay(500L)
                    }
                }
            }
        } else {
            seekTickerJob?.cancel()
            seekTickerJob = null
        }
        syncLyricsTicker()
    }

    // ── Pearl-Aurora Opt-In Gen4 Synced Lyrics UI ───────────────────────

    private fun setupLyricsUi() {
        lyricsLayoutManager = LinearLayoutManager(context)
        lyricsAdapter = RevampedLyricsAdapter { _, timeMs ->
            handleLyricLineTapped(timeMs)
        }
        binding.lyricsRecyclerView.layoutManager = lyricsLayoutManager
        binding.lyricsRecyclerView.adapter = lyricsAdapter
        binding.lyricsRecyclerView.itemAnimator = null
        binding.lyricsRecyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    manualScrollPauseUntilMs = SystemClock.uptimeMillis() + 4_000L
                }
            }
        })

        RevampedArtworkLoader.attachSpringPress(binding.expandedLyricsBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(binding.lyricsSyncPillBtn, 0.93f)
        RevampedArtworkLoader.attachSpringPress(binding.lyricsFullscreenBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(binding.lyricsCloseBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(binding.lyricsRetryBtn, 0.94f)

        binding.revampedLyricsPreviewRow.setOnClickListener {
            openLyricsPanel()
        }

        binding.expandedLyricsBtn.setOnClickListener {
            if (isLyricsPanelOpen) {
                closeLyricsPanel()
            } else if (!LyricsRepository.isEnabled(context)) {
                showEnableLyricsPromptSheet()
            } else {
                openLyricsPanel()
            }
        }

        binding.lyricsCloseBtn.setOnClickListener { closeLyricsPanel() }
        binding.lyricsFullscreenBtn.setOnClickListener { toggleLyricsFullscreen() }
        binding.lyricsSyncPillBtn.setOnClickListener { toggleLyricsSyncBar() }
        binding.lyricsPlainModePill.setOnClickListener {
            val doc = activeLyricsDoc
            if (doc != null && doc.syncedLines.isNotEmpty() && !latestTelemetry.isContinuousMix) {
                if (!isSyncBarOpen) toggleLyricsSyncBar()
            }
        }

        binding.lyricsOffsetMinus500Btn.setOnClickListener { nudgeLyricsOffset(-500L) }
        binding.lyricsOffsetMinus100Btn.setOnClickListener { nudgeLyricsOffset(-100L) }
        binding.lyricsOffsetPlus100Btn.setOnClickListener { nudgeLyricsOffset(100L) }
        binding.lyricsOffsetPlus500Btn.setOnClickListener { nudgeLyricsOffset(500L) }
        binding.lyricsOffsetResetBtn.setOnClickListener { setLyricsOffset(0L, markManual = false) }
        binding.lyricsModeToggleBtn.setOnClickListener { toggleLyricsPlainSyncedMode() }

        binding.lyricsRetryBtn.setOnClickListener {
            if (activeLyricsArtist.isNotBlank() && activeLyricsTitle.isNotBlank()) {
                fetchLyricsForCurrentTrack(forceRefresh = true)
            }
        }
    }

    private fun resolveCurrentSongPosMs(): Long {
        if (isCurrentModeTracklist()) {
            val pos = musicServiceConnection.currentPositionMs()
            if (pos > 0L) return pos
        }
        return RadioTelemetryBridge.currentSongPositionMs()
    }

    private fun resolveCurrentSongDurationMs(): Long {
        val telDur = latestTelemetry.songDurationMs
        if (telDur > 0L) return telDur
        if (isCurrentModeTracklist()) {
            val d = musicServiceConnection.durationMs()
            if (d > 0L) return d
        }
        return 0L
    }

    private fun syncLyricsForCurrentTrack() {
        val (isTalk, isPod) = resolveSpokenWordFlags()
        val tel = latestTelemetry
        val title = currentNowPlaying.title?.toString()?.trim().orEmpty()
        val artist = currentNowPlaying.artist?.toString()?.trim().orEmpty()
        val stationLabel = currentNowPlaying.stationName?.trim().orEmpty()
        val album = currentNowPlaying.albumTitle?.toString()?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals(artist, ignoreCase = true) && !it.equals(stationLabel, ignoreCase = true)
        }.orEmpty()
        val isSongMeta = currentNowPlaying.extras?.getBoolean("is_song", false) == true ||
            currentNowPlaying.trackNumber == 1 ||
            isCurrentModeTracklist()
        val effectiveSegment = if (tel.segmentType == RadioSegmentType.None && isSongMeta && isCurrentModeTracklist()) {
            RadioSegmentType.Song
        } else {
            tel.segmentType
        }
        val effectiveSeriesId = tel.activeSeriesId ?: tel.activeSubEra
        val skipArt = tel.skipAlbumArt ||
            currentNowPlaying.extras?.getBoolean(TracklistContract.EXTRA_SKIP_ALBUM_ART, false) == true

        val trackEligible = LyricsRepository.isEligibleTrackMetadata(
            seriesId = effectiveSeriesId,
            segmentType = effectiveSegment,
            isTalkStation = tel.isTalkStation,
            isTalkOrPodcastEpisode = isTalk || isPod,
            isAmbientOrVenue = tel.isAmbientOrVenue,
            skipAlbumArt = skipArt,
            artist = artist,
            title = title
        )

        binding.expandedLyricsBtn.visibility = if (trackEligible) View.VISIBLE else View.GONE
        val lyricsOptIn = LyricsRepository.isEnabled(context)
        val btnTint = if (isLyricsPanelOpen || (trackEligible && lyricsOptIn && activeLyricsDoc != null)) {
            Color.parseColor("#7C3AED")
        } else {
            Color.parseColor("#4B5563")
        }
        ImageViewCompat.setImageTintList(binding.expandedLyricsBtn, ColorStateList.valueOf(btnTint))

        if (!trackEligible || !lyricsOptIn) {
            resetActiveLyricsState()
            if (isLyricsPanelOpen) {
                if (!lyricsOptIn) {
                    closeLyricsPanel()
                } else {
                    renderLyricsPanelContent()
                }
            }
            return
        }

        binding.lyricsHeaderTitle.text = title
        binding.lyricsHeaderArtist.text = artist

        val trackKey = LyricsRepository.trackCacheKey(artist, title)
        if (trackKey != activeLyricsTrackKey) {
            activeLyricsTrackKey = trackKey
            activeLyricsArtist = artist
            activeLyricsTitle = title
            activeLyricsAlbum = album
            activeLyricsResult = null
            activeLyricsDoc = null
            activeLyricLineIndex = -1
            lastPreviewLineText = null
            userForcedPlain = false
            manualScrollPauseUntilMs = 0L
            fetchLyricsForCurrentTrack(forceRefresh = false)
        } else if (activeLyricsDoc != null) {
            recomputeSyncedModeAndRender(scrollToActive = false)
        }
    }

    private fun resetActiveLyricsState() {
        lyricsFetchJob?.cancel()
        lyricsFetchJob = null
        lyricsSyncTickerJob?.cancel()
        lyricsSyncTickerJob = null
        activeLyricsTrackKey = null
        activeLyricsArtist = ""
        activeLyricsTitle = ""
        activeLyricsAlbum = ""
        activeLyricsResult = null
        activeLyricsDoc = null
        activeOffsetMs = 0L
        activeHasManualOffset = false
        userForcedPlain = false
        isSyncedModeActive = false
        activeLyricLineIndex = -1
        lastPreviewLineText = null
        hideInlinePreviewRow()
        if (::lyricsAdapter.isInitialized) {
            lyricsAdapter.clear()
        }
    }

    private fun fetchLyricsForCurrentTrack(forceRefresh: Boolean) {
        val artist = activeLyricsArtist
        val title = activeLyricsTitle
        val album = activeLyricsAlbum.takeIf { it.isNotBlank() }
        val trackKey = activeLyricsTrackKey ?: return
        val durMs = resolveCurrentSongDurationMs()

        lyricsFetchJob?.cancel()
        if (isLyricsPanelOpen) {
            binding.lyricsLoadingState.visibility = View.VISIBLE
            binding.lyricsStatusState.visibility = View.GONE
            binding.lyricsRecyclerView.visibility = View.GONE
        }

        lyricsFetchJob = scope.launch {
            val (savedOffset, hasManual) = withContext(Dispatchers.IO) {
                LyricsRepository.getOffsetMs(context, artist, title) to
                    LyricsRepository.hasManualOffset(context, artist, title)
            }
            val result = LyricsRepository.getLyrics(
                context = context,
                artist = artist,
                title = title,
                album = album,
                actualDurationMs = durMs,
                forceRefresh = forceRefresh
            )
            if (activeLyricsTrackKey != trackKey) return@launch

            activeOffsetMs = savedOffset
            activeHasManualOffset = hasManual
            activeLyricsResult = result
            activeLyricsDoc = (result as? LyricsFetchResult.Found)?.document

            recomputeSyncedModeAndRender(scrollToActive = isLyricsPanelOpen)
        }
    }

    private fun recomputeSyncedModeAndRender(scrollToActive: Boolean) {
        val doc = activeLyricsDoc
        if (doc == null) {
            isSyncedModeActive = false
            activeLyricLineIndex = -1
            hideInlinePreviewRow()
            renderLyricsPanelContent()
            syncLyricsTicker()
            return
        }

        val durMs = resolveCurrentSongDurationMs()
        val prevSynced = isSyncedModeActive
        isSyncedModeActive = LrcParser.shouldUseSyncedMode(
            doc = doc,
            actualDurationMs = durMs,
            isContinuousMix = latestTelemetry.isContinuousMix,
            userForcedPlain = userForcedPlain,
            hasManualOffset = activeHasManualOffset
        )

        val currentPos = resolveCurrentSongPosMs()
        activeLyricLineIndex = if (isSyncedModeActive) {
            LrcParser.findActiveLineIndex(doc.syncedLines, currentPos, activeOffsetMs)
        } else {
            -1
        }

        if (isSyncedModeActive) {
            lyricsAdapter.submitSynced(doc.syncedLines, activeLyricLineIndex)
        } else {
            lyricsAdapter.submitPlain(doc.plainLines)
        }

        updateInlinePreviewLine()
        renderLyricsPanelContent()
        updateSyncBarUi()
        syncLyricsTicker()

        if ((scrollToActive || prevSynced != isSyncedModeActive) && isLyricsPanelOpen && isSyncedModeActive && activeLyricLineIndex >= 0) {
            scrollLyricsToLine(activeLyricLineIndex, smooth = false)
        }
    }

    private fun renderLyricsPanelContent() {
        val doc = activeLyricsDoc
        binding.lyricsLoadingState.visibility = View.GONE

        if (activeLyricsTrackKey == null) {
            binding.lyricsRecyclerView.visibility = View.GONE
            binding.lyricsPlainModePill.visibility = View.GONE
            binding.lyricsSyncPillBtn.visibility = View.GONE
            binding.lyricsSyncBarContainer.visibility = View.GONE
            binding.lyricsStatusState.visibility = View.VISIBLE
            binding.lyricsStatusTitle.text = "Waiting for music"
            binding.lyricsStatusSubtitle.text = "Synced lyrics appear automatically during Gen4 songs."
            binding.lyricsRetryBtn.visibility = View.GONE
            return
        }

        if (doc != null) {
            binding.lyricsStatusState.visibility = View.GONE
            binding.lyricsRecyclerView.visibility = View.VISIBLE
            val hasSyncedSource = doc.syncedLines.isNotEmpty() && !latestTelemetry.isContinuousMix
            binding.lyricsSyncPillBtn.visibility = if (hasSyncedSource) View.VISIBLE else View.GONE
            if (!hasSyncedSource) {
                isSyncBarOpen = false
                binding.lyricsSyncBarContainer.visibility = View.GONE
            }
            binding.lyricsPlainModePill.visibility = if (!isSyncedModeActive) View.VISIBLE else View.GONE
            binding.lyricsPlainModePill.text = if (hasSyncedSource) {
                "Plain Lyrics • Tap to sync"
            } else {
                context.getString(R.string.lyrics_plain_badge)
            }
            updateSyncBarUi()
            return
        }

        binding.lyricsRecyclerView.visibility = View.GONE
        binding.lyricsPlainModePill.visibility = View.GONE
        binding.lyricsSyncPillBtn.visibility = View.GONE
        binding.lyricsSyncBarContainer.visibility = View.GONE

        when (val res = activeLyricsResult) {
            null -> {
                binding.lyricsLoadingState.visibility = View.VISIBLE
                binding.lyricsStatusState.visibility = View.GONE
            }
            is LyricsFetchResult.Instrumental -> {
                binding.lyricsStatusState.visibility = View.VISIBLE
                binding.lyricsStatusTitle.text = "Instrumental track"
                binding.lyricsStatusSubtitle.text = "No vocals detected for this track."
                binding.lyricsRetryBtn.visibility = View.GONE
            }
            is LyricsFetchResult.NotFound -> {
                binding.lyricsStatusState.visibility = View.VISIBLE
                binding.lyricsStatusTitle.text = "No lyrics found"
                binding.lyricsStatusSubtitle.text = "LRCLIB does not have lyrics for this song yet."
                binding.lyricsRetryBtn.visibility = View.VISIBLE
            }
            is LyricsFetchResult.Error -> {
                binding.lyricsStatusState.visibility = View.VISIBLE
                binding.lyricsStatusTitle.text = "Unable to load lyrics"
                binding.lyricsStatusSubtitle.text = "Check your connection and try again."
                binding.lyricsRetryBtn.visibility = View.VISIBLE
            }
            is LyricsFetchResult.Found -> Unit
        }
    }

    private fun syncLyricsTicker() {
        val shouldTick = isOpen && isSyncedModeActive && currentPlaybackState.isPlaying && activeLyricsDoc != null
        if (shouldTick) {
            if (lyricsSyncTickerJob?.isActive != true) {
                lyricsSyncTickerJob = scope.launch {
                    while (isActive) {
                        tickActiveLyricLine()
                        delay(120L)
                    }
                }
            }
        } else {
            lyricsSyncTickerJob?.cancel()
            lyricsSyncTickerJob = null
        }
    }

    private fun tickActiveLyricLine() {
        val doc = activeLyricsDoc ?: return
        if (!isSyncedModeActive || doc.syncedLines.isEmpty()) return
        val posMs = resolveCurrentSongPosMs()
        val nextIdx = LrcParser.findActiveLineIndex(doc.syncedLines, posMs, activeOffsetMs)
        if (nextIdx != activeLyricLineIndex) {
            activeLyricLineIndex = nextIdx
            lyricsAdapter.updateActiveIndex(nextIdx)
            updateInlinePreviewLine()
            if (isLyricsPanelOpen && nextIdx >= 0 && SystemClock.uptimeMillis() >= manualScrollPauseUntilMs) {
                scrollLyricsToLine(nextIdx, smooth = true)
            }
        }
    }

    private fun updateInlinePreviewLine() {
        val doc = activeLyricsDoc
        val lineText = if (!isLyricsPanelOpen && isSyncedModeActive && doc != null && activeLyricLineIndex in doc.syncedLines.indices) {
            doc.syncedLines[activeLyricLineIndex].text
        } else {
            null
        }

        if (lineText.isNullOrBlank()) {
            hideInlinePreviewRow()
            return
        }

        if (binding.revampedLyricsPreviewRow.visibility != View.VISIBLE) {
            binding.revampedLyricsPreviewRow.visibility = View.VISIBLE
        }
        if (lineText != lastPreviewLineText) {
            lastPreviewLineText = lineText
            binding.revampedLyricsPreviewText.animate().cancel()
            binding.revampedLyricsPreviewText.alpha = 0.35f
            binding.revampedLyricsPreviewText.text = lineText
            binding.revampedLyricsPreviewText.animate()
                .alpha(1f)
                .setDuration(140L)
                .start()
        }
    }

    private fun hideInlinePreviewRow() {
        lastPreviewLineText = null
        if (binding.revampedLyricsPreviewRow.visibility != View.GONE) {
            binding.revampedLyricsPreviewRow.visibility = View.GONE
        }
    }

    private fun scrollLyricsToLine(index: Int, smooth: Boolean) {
        val rv = binding.lyricsRecyclerView
        if (index < 0 || index >= lyricsAdapter.itemCount) return
        val targetOffsetPx = ((rv.height.takeIf { it > 0 } ?: (420f * density).roundToInt()) * 0.32f).roundToInt()
        if (!smooth) {
            lyricsLayoutManager.scrollToPositionWithOffset(index, targetOffsetPx)
            return
        }
        val scroller = object : LinearSmoothScroller(context) {
            override fun calculateDtToFit(
                viewStart: Int,
                viewEnd: Int,
                boxStart: Int,
                boxEnd: Int,
                snapPreference: Int
            ): Int = (boxStart + targetOffsetPx) - viewStart

            override fun calculateSpeedPerPixel(displayMetrics: android.util.DisplayMetrics): Float {
                return 85f / displayMetrics.densityDpi
            }
        }
        scroller.targetPosition = index
        lyricsLayoutManager.startSmoothScroll(scroller)
    }

    private fun openLyricsPanel() {
        if (isLyricsPanelOpen) return
        isLyricsPanelOpen = true
        isLyricsFullscreen = false
        binding.expandedMainPlayerContent.visibility = View.GONE
        binding.expandedLyricsContainer.visibility = View.VISIBLE
        binding.expandedLyricsContainer.alpha = 0f
        binding.expandedLyricsContainer.animate()
            .alpha(1f)
            .setDuration(180L)
            .setInterpolator(FastOutSlowInInterpolator())
            .start()
        hideInlinePreviewRow()
        applyLyricsFullscreenState()
        ImageViewCompat.setImageTintList(
            binding.expandedLyricsBtn,
            ColorStateList.valueOf(Color.parseColor("#7C3AED"))
        )
        renderLyricsPanelContent()
        if (isSyncedModeActive && activeLyricLineIndex >= 0) {
            binding.lyricsRecyclerView.post {
                scrollLyricsToLine(activeLyricLineIndex, smooth = false)
            }
        }
        syncLyricsTicker()
    }

    private fun closeLyricsPanel() {
        if (!isLyricsPanelOpen) return
        isLyricsPanelOpen = false
        isLyricsFullscreen = false
        isSyncBarOpen = false
        binding.lyricsSyncBarContainer.visibility = View.GONE
        binding.expandedLyricsContainer.visibility = View.GONE
        binding.expandedMainPlayerContent.visibility = View.VISIBLE
        binding.expandedMainPlayerContent.alpha = 0f
        binding.expandedMainPlayerContent.animate()
            .alpha(1f)
            .setDuration(170L)
            .setInterpolator(FastOutSlowInInterpolator())
            .start()
        applyLyricsFullscreenState()
        updateInlinePreviewLine()
        syncLyricsForCurrentTrack()
    }

    private fun toggleLyricsFullscreen() {
        isLyricsFullscreen = !isLyricsFullscreen
        applyLyricsFullscreenState()
    }

    private fun applyLyricsFullscreenState() {
        val full = isLyricsPanelOpen && isLyricsFullscreen
        binding.expandedBottomControlsContainer.visibility = if (full) View.GONE else View.VISIBLE
        binding.lyricsFullscreenBtn.setImageResource(
            if (full) R.drawable.ic_revamped_fullscreen_exit_24 else R.drawable.ic_revamped_fullscreen_24
        )
        applyContentColumnInsets()
        syncPlaybackTickers()
    }

    private fun toggleLyricsSyncBar() {
        isSyncBarOpen = !isSyncBarOpen
        binding.lyricsSyncBarContainer.visibility = if (isSyncBarOpen) View.VISIBLE else View.GONE
        binding.lyricsSyncPillBtn.setBackgroundResource(
            if (isSyncBarOpen) R.drawable.bg_revamped_filter_active else R.drawable.bg_revamped_filter_idle
        )
        updateSyncBarUi()
    }

    private fun formatOffsetSeconds(offsetMs: Long): String {
        val sec = offsetMs / 1000.0
        return when {
            offsetMs > 0L -> String.format(Locale.US, "+%.1fs", sec)
            offsetMs < 0L -> String.format(Locale.US, "%.1fs", sec)
            else -> "±0.0s"
        }
    }

    private fun updateSyncBarUi() {
        val label = formatOffsetSeconds(activeOffsetMs)
        binding.lyricsSyncPillText.text = label
        binding.lyricsSyncPillText.setTextColor(
            Color.parseColor(if (isSyncBarOpen || activeOffsetMs != 0L) "#7C3AED" else "#4B5563")
        )
        binding.lyricsOffsetValueText.text = if (activeOffsetMs == 0L) "0.0s" else label
        binding.lyricsModeToggleBtn.text = if (isSyncedModeActive) "Synced" else "Plain"
        binding.lyricsModeToggleBtn.setBackgroundResource(
            if (isSyncedModeActive) R.drawable.bg_revamped_filter_active else R.drawable.bg_revamped_filter_idle
        )
        binding.lyricsModeToggleBtn.setTextColor(
            Color.parseColor(if (isSyncedModeActive) "#7C3AED" else "#4B5563")
        )
    }

    private fun nudgeLyricsOffset(deltaMs: Long) {
        val next = (activeOffsetMs + deltaMs).coerceIn(-30_000L, 30_000L)
        setLyricsOffset(next, markManual = true)
    }

    private fun setLyricsOffset(newOffsetMs: Long, markManual: Boolean) {
        val artist = activeLyricsArtist
        val title = activeLyricsTitle
        if (artist.isBlank() || title.isBlank()) return
        activeOffsetMs = newOffsetMs
        activeHasManualOffset = markManual && newOffsetMs != 0L
        if (markManual) {
            userForcedPlain = false
        }
        scope.launch(Dispatchers.IO) {
            LyricsRepository.saveOffsetMs(context, artist, title, newOffsetMs)
        }
        recomputeSyncedModeAndRender(scrollToActive = true)
    }

    private fun toggleLyricsPlainSyncedMode() {
        val doc = activeLyricsDoc ?: return
        if (doc.syncedLines.isEmpty() || latestTelemetry.isContinuousMix) return
        if (isSyncedModeActive) {
            userForcedPlain = true
        } else {
            userForcedPlain = false
            // If duration differed by >5s, allow user-initiated Synced mode via manual-offset flag
            activeHasManualOffset = true
        }
        recomputeSyncedModeAndRender(scrollToActive = true)
    }

    private fun handleLyricLineTapped(lineTimeMs: Long?) {
        val targetMs = lineTimeMs ?: return
        if (isSyncBarOpen) {
            val currentPos = resolveCurrentSongPosMs()
            val computedOffset = (targetMs - currentPos).coerceIn(-30_000L, 30_000L)
            setLyricsOffset(computedOffset, markManual = true)
            Toast.makeText(
                context,
                "Synced lyrics (${formatOffsetSeconds(computedOffset)})",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (isCurrentModeTracklist()) {
            lastSeekRequestMs = SystemClock.elapsedRealtime()
            musicServiceConnection.transportControls.seekTo(targetMs)
            RadioTelemetryBridge.setSongClockRunning(
                isRunning = currentPlaybackState.isPlaying,
                explicitPosMs = targetMs
            )
            manualScrollPauseUntilMs = 0L
            tickActiveLyricLine()
        }
    }

    private fun showEnableLyricsPromptSheet() {
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val ctx = dialog.context
        fun dp(v: Float): Int = (v * density).roundToInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(22f), dp(14f), dp(22f), dp(26f))
        }
        root.addView(View(ctx).apply {
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16f)
            }
        })
        root.addView(TextView(ctx).apply {
            text = context.getString(R.string.lyrics_enable_prompt_title)
            setTextColor(Color.parseColor("#0F0D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(ctx).apply {
            text = context.getString(R.string.lyrics_enable_prompt_body)
            setTextColor(Color.parseColor("#6B7280"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setLineSpacing(0f, 1.2f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8f)
                bottomMargin = dp(18f)
            }
        })

        val enableBtn = TextView(ctx).apply {
            text = context.getString(R.string.lyrics_enable_prompt_cta)
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(RevampedBrandPalette.VIOLET, RevampedBrandPalette.AURORA_VIOLET)
            ).apply { cornerRadius = 14f * density }
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46f)
            )
            setOnClickListener {
                LyricsRepository.setEnabled(context, true)
                dialog.dismiss()
                openLyricsPanel()
                syncLyricsForCurrentTrack()
            }
        }
        root.addView(enableBtn)

        val cancelBtn = TextView(ctx).apply {
            text = context.getString(R.string.lyrics_enable_prompt_cancel)
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#6B7280"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42f)
            ).apply { topMargin = dp(8f) }
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(cancelBtn)

        dialog.setContentView(root)
        dialog.show()
    }

    private fun showDspOptionsSheet() {
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val sheetBinding = SheetRevampedDspOptionsBinding.inflate(LayoutInflater.from(dialog.context))
        dialog.setContentView(sheetBinding.root)
        activeDspSheetBinding = sheetBinding
        dialog.setOnDismissListener {
            if (activeDspSheetBinding === sheetBinding) {
                activeDspSheetBinding = null
            }
        }

        // Style switches explicitly for Pearl-Aurora and guard against Android 16 null CharSequence crash
        listOf(sheetBinding.dspCarEqSwitch, sheetBinding.dspLoudnessSwitch).forEach { sw ->
            RevampedBrandPalette.styleRevampedSwitch(sw)
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        sheetBinding.dspCarEqSwitch.isChecked = prefs.getBoolean("car_stereo_eq_enabled", false)
        sheetBinding.dspLoudnessSwitch.isChecked = prefs.getBoolean("loudness_normalization_enabled", true)

        sheetBinding.dspCarEqSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("car_stereo_eq_enabled", isChecked).apply()
        }
        sheetBinding.dspLoudnessSwitch.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("loudness_normalization_enabled", isChecked).apply()
        }

        val isRpf3 = RadioTelemetryBridge.telemetry.value.era == SeriesEra.GEN3_RPF3
        if (isRpf3) {
            sheetBinding.dspRpf3PolishSection.visibility = View.VISIBLE
            val curMode = Rpf3HeadsetPolishMode.fromPref(
                prefs.getString(Rpf3HeadsetPolishMode.PREF_KEY, Rpf3HeadsetPolishMode.OFF.prefValue)
            )
            val initIdx = when (curMode) {
                Rpf3HeadsetPolishMode.OFF -> 0
                Rpf3HeadsetPolishMode.SUBTLE -> 1
                Rpf3HeadsetPolishMode.WARM -> 2
            }
            sheetBinding.dspRpf3PolishBar.setTabs(
                labels = listOf("Off", "Subtle", "Warm"),
                initialIndex = initIdx
            ) { idx ->
                val next = when (idx) {
                    1 -> Rpf3HeadsetPolishMode.SUBTLE
                    2 -> Rpf3HeadsetPolishMode.WARM
                    else -> Rpf3HeadsetPolishMode.OFF
                }
                prefs.edit().putString(Rpf3HeadsetPolishMode.PREF_KEY, next.prefValue).apply()
            }
        } else {
            sheetBinding.dspRpf3PolishSection.visibility = View.GONE
        }

        sheetBinding.dspSleepPreset15.setOnClickListener { musicServiceConnection.setSleepTimerMinutes(15) }
        sheetBinding.dspSleepPreset30.setOnClickListener { musicServiceConnection.setSleepTimerMinutes(30) }
        sheetBinding.dspSleepPreset45.setOnClickListener { musicServiceConnection.setSleepTimerMinutes(45) }
        sheetBinding.dspSleepPreset60.setOnClickListener { musicServiceConnection.setSleepTimerMinutes(60) }
        sheetBinding.dspSleepEndOfTrackBtn.setOnClickListener { musicServiceConnection.setSleepTimerEndOfTrack() }
        sheetBinding.dspSleepCancelBtn.setOnClickListener { musicServiceConnection.cancelSleepTimer() }
        bindSleepTimerInSheet(sheetBinding, latestSleepTimerState)

        dialog.show()
    }

    private fun showQueueBottomSheet() {
        val mId = currentNowPlaying.mediaId.orEmpty()
        val (isTalk, isPod) = resolveSpokenWordFlags()
        val browseId = when {
            mId.startsWith(TracklistContract.PODCAST_EPISODE_PREFIX) -> {
                TracklistContract.parsePodcastEpisodeMediaId(mId)?.let { (gid, cid, _) ->
                    TracklistContract.buildPodcastShowBrowseId(gid, cid)
                }
            }
            mId.startsWith(TracklistContract.TALK_EPISODE_PREFIX) -> {
                TracklistContract.parseTalkEpisodeMediaId(mId)?.let { (stId, showId, _) ->
                    TracklistContract.buildTalkShowBrowseId(stId, showId)
                }
            }
            mId.startsWith(TracklistContract.SONG_PREFIX) -> {
                TracklistContract.parseSongMediaId(mId)?.first?.let { stationId ->
                    TracklistContract.STATION_PREFIX + stationId
                }
            }
            else -> {
                val stId = currentSessionExtras?.getString(TracklistContract.EXTRA_STATION_ID).orEmpty()
                if (stId.isNotBlank()) TracklistContract.STATION_PREFIX + stId else null
            }
        } ?: return

        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(context)
        val sheetBinding = SheetRevampedQueueBinding.inflate(LayoutInflater.from(dialog.context))
        dialog.setContentView(sheetBinding.root)

        sheetBinding.queueSheetTitle.text = if (isTalk || isPod) "Episodes Queue" else "Up Next"
        sheetBinding.queueSheetSubtitle.text = "Loading..."

        val queueAdapter = QueueSheetAdapter(
            imageScope = scope,
            activeMediaId = mId,
            isPlaying = currentPlaybackState.isPlaying,
            isSpokenWord = isTalk || isPod
        ) { clicked ->
            musicServiceConnection.transportControls.playFromMediaId(clicked.mediaId, null)
            dialog.dismiss()
        }
        sheetBinding.queueSheetRecycler.layoutManager = LinearLayoutManager(context)
        sheetBinding.queueSheetRecycler.adapter = queueAdapter

        musicServiceConnection.fetchChildrenOnce(browseId, onResult = { items ->
            val unit = if (isTalk || isPod) {
                if (items.size == 1) "Episode" else "Episodes"
            } else {
                if (items.size == 1) "Track" else "Tracks"
            }
            sheetBinding.queueSheetSubtitle.text = "${items.size} $unit"
            queueAdapter.submitList(items)
            val curIdx = items.indexOfFirst { it.mediaId == mId }
            if (curIdx > 0) {
                sheetBinding.queueSheetRecycler.scrollToPosition((curIdx - 1).coerceAtLeast(0))
            }
        })

        dialog.show()
    }

    private class QueueSheetAdapter(
        private val imageScope: CoroutineScope,
        private val activeMediaId: String,
        private val isPlaying: Boolean,
        private val isSpokenWord: Boolean,
        private val onItemClick: (MediaItem) -> Unit
    ) : ListAdapter<MediaItem, QueueSheetAdapter.QueueVH>(QUEUE_DIFF) {

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = getItem(position).mediaId.hashCode().toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): QueueVH {
            val b = ItemRevampedSongRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return QueueVH(b, imageScope, activeMediaId, isPlaying, isSpokenWord, onItemClick)
        }

        override fun onBindViewHolder(holder: QueueVH, position: Int) {
            holder.bind(getItem(position), position)
        }

        class QueueVH(
            private val b: ItemRevampedSongRowBinding,
            private val imageScope: CoroutineScope,
            private val activeMediaId: String,
            private val isPlaying: Boolean,
            private val isSpokenWord: Boolean,
            private val onItemClick: (MediaItem) -> Unit
        ) : RecyclerView.ViewHolder(b.root) {
            private var item: MediaItem? = null

            init {
                RevampedArtworkLoader.applyRoundedCornerClip(b.songRowArt, 12f)
                b.songRowRoot.setOnClickListener { item?.let(onItemClick) }
            }

            fun bind(mediaItem: MediaItem, position: Int) {
                item = mediaItem
                val meta = mediaItem.mediaMetadata
                val title = meta.title?.toString().orEmpty()
                val artist = meta.artist?.toString().orEmpty()
                val isActive = mediaItem.mediaId == activeMediaId

                b.songRowRoot.setBackgroundResource(
                    if (isActive) R.drawable.bg_revamped_card_active else R.drawable.bg_revamped_card_idle
                )
                b.songRowTitle.text = title
                b.songRowSubtitle.text = artist.ifBlank { meta.subtitle?.toString().orEmpty() }
                b.songRowSubtitle.setTextColor(Color.parseColor(if (isActive) "#7C3AED" else "#6B7280"))

                val durSec = meta.extras?.getInt(TracklistContract.EXTRA_EPISODE_DURATION_SEC, 0) ?: 0
                if (isActive) {
                    b.songRowIndexOrDuration.visibility = View.GONE
                    b.songRowMiniEq.visibility = View.VISIBLE
                    b.songRowMiniEq.setAnimating(isPlaying)
                } else {
                    b.songRowMiniEq.visibility = View.GONE
                    b.songRowMiniEq.setAnimating(false)
                    b.songRowIndexOrDuration.visibility = View.VISIBLE
                    b.songRowIndexOrDuration.text = if (durSec > 0) {
                        RevampedPlayerLogic.formatEpisodeDurationPill(durSec)
                    } else {
                        String.format("%02d", position + 1)
                    }
                }

                if (isSpokenWord) {
                    RevampedArtworkLoader.bindStationOrShowIcon(
                        imageView = b.songRowArt,
                        scope = imageScope,
                        explicitUri = meta.artworkUri,
                        seriesName = meta.extras?.getString("series_title").orEmpty(),
                        label = meta.albumTitle?.toString() ?: title,
                        fallbackRes = R.drawable.ic_revamped_mic_20,
                        seriesSubEra = meta.extras?.getString("series_sub_era"),
                        seriesFormat = meta.extras?.getString("series_format"),
                        mediaId = mediaItem.mediaId,
                        cornerRadiusDp = 12f
                    )
                } else {
                    val skipArt = meta.extras?.getBoolean(TracklistContract.EXTRA_SKIP_ALBUM_ART, false) == true
                    RevampedArtworkLoader.bindSongAlbumArt(
                        imageView = b.songRowArt,
                        scope = imageScope,
                        artist = artist,
                        songTitle = title,
                        skipAlbumArt = skipArt,
                        fallbackStationUri = meta.artworkUri,
                        seriesName = "",
                        stationName = meta.albumTitle?.toString().orEmpty()
                    )
                }
            }
        }

        companion object {
            private val QUEUE_DIFF = object : DiffUtil.ItemCallback<MediaItem>() {
                override fun areItemsTheSame(a: MediaItem, b: MediaItem): Boolean = a.mediaId == b.mediaId
                override fun areContentsTheSame(a: MediaItem, b: MediaItem): Boolean =
                    a.mediaId == b.mediaId && a.mediaMetadata.title == b.mediaMetadata.title
            }
        }
    }
}
