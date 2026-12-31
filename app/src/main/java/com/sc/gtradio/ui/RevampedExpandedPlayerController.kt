package com.sc.gtradio.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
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
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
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
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.RevampedHubLogic
import com.sc.gtradio.media.core.RevampedPlayerLogic
import com.sc.gtradio.media.core.SleepTimerMode
import com.sc.gtradio.media.core.SleepTimerState
import com.sc.gtradio.media.core.StationInfoRepository
import com.sc.gtradio.media.core.TracklistContract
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
    private val binding: ViewRevampedExpandedPlayerBinding = ViewRevampedExpandedPlayerBinding.inflate(
        LayoutInflater.from(context),
        hostContainer,
        true
    )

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
    private var hasBoundRealArtwork: Boolean = false
    private var seekTickerJob: Job? = null
    private var sleepTimerJob: Job? = null
    private var latestSleepTimerState: SleepTimerState = SleepTimerState()
    private var activeDspSheetBinding: SheetRevampedDspOptionsBinding? = null

    init {
        hostContainer.visibility = View.GONE
        binding.expandedAuroraBackground.setAuroraMode(AuroraMode.AMBIENT_CONTINUOUS)
        binding.expandedAuroraBackground.setExpandedEmphasis(true)
        binding.expandedAuroraBackground.setStaticMode(false)
        binding.expandedPlayPauseBtn.background = playPauseBgDrawable
        binding.expandedTrackTitle.isSelected = true
        binding.expandedTrackSubtitle.isSelected = true
        binding.expandedArtCard.clipToOutline = true
        RevampedArtworkLoader.applyRoundedCornerClip(binding.expandedHeroArt, 24f)

        setupInsets()
        setupControls()
        setupSwipeDownGesture()
    }

    private fun setupInsets() {
        val basePadH = (18f * density).roundToInt()
        val basePadTop = (12f * density).roundToInt()
        val basePadBottom = (84f * density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.expandedPlayerRoot) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.expandedContentColumn.updatePadding(
                left = basePadH + sys.left,
                top = basePadTop + sys.top,
                right = basePadH + sys.right,
                bottom = basePadBottom + sys.bottom
            )
            val waveLp = binding.expandedSilkWave.layoutParams
            val targetWaveH = (92f * density).roundToInt() + sys.bottom
            if (waveLp.height != targetWaveH) {
                waveLp.height = targetWaveH
                binding.expandedSilkWave.layoutParams = waveLp
            }
            insets
        }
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
        binding.expandedPlayerRoot.translationY = (1f - p) * travel * 0.94f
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
            syncSilkWaveAndTicker()
            if (!wasOpen) {
                animateArtworkPop()
                onVisibilityChanged(true)
            }
        } else {
            isOpen = false
            binding.expandedSilkWave.setPlaybackActive(false)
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

    @SuppressLint("ClickableViewAccessibility")
    private fun setupSwipeDownGesture() {
        var downRawY = 0f
        var dragging = false
        var startProgress = 1f
        var velocityTracker: VelocityTracker? = null
        val slopPx = 12f * density

        val dragListener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = event.rawY
                    dragging = false
                    startProgress = expansionProgress
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val dy = event.rawY - downRawY
                    if (!dragging && dy > slopPx) {
                        dragging = true
                        expansionSpring?.cancel()
                    }
                    if (dragging) {
                        val travel = effectiveTravelHeightPx()
                        val nextP = (startProgress - (dy / travel)).coerceIn(0f, 1f)
                        applyExpansionVisuals(nextP)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val vt = velocityTracker
                    var velY = 0f
                    if (vt != null) {
                        vt.addMovement(event)
                        vt.computeCurrentVelocity(1000)
                        velY = vt.yVelocity
                        vt.recycle()
                        velocityTracker = null
                    }
                    if (dragging) {
                        dragging = false
                        val shouldDismiss = velY > 750f * density || (velY >= -500f * density && expansionProgress < 0.72f)
                        val velProg = (-velY / effectiveTravelHeightPx()).coerceIn(-6f, 6f)
                        animateToProgress(if (shouldDismiss) 0f else 1f, velProg)
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }
        binding.expandedDragHeader.setOnTouchListener(dragListener)
        binding.expandedArtCard.setOnTouchListener(dragListener)
        binding.expandedContentColumn.setOnTouchListener(dragListener)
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
    }

    fun onStop() {
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        binding.expandedSilkWave.setPlaybackActive(false)
        binding.expandedAuroraBackground.pauseAnimation()
        seekTickerJob?.cancel()
        seekTickerJob = null
    }

    fun onResume() {
        binding.expandedAuroraBackground.resumeAnimation()
        syncSilkWaveAndTicker()
    }

    fun onPause() {
        binding.expandedSilkWave.setPlaybackActive(false)
        binding.expandedAuroraBackground.pauseAnimation()
        seekTickerJob?.cancel()
        seekTickerJob = null
    }

    fun onPlaybackStateUpdated(state: GTRadioPlaybackState) {
        currentPlaybackState = state
        binding.expandedAuroraBackground.setPlaybackActive(state.isPlaying)
        if (isOpen) {
            renderTransportState()
            syncSilkWaveAndTicker()
        }
    }

    fun onNowPlayingUpdated(metadata: MediaMetadata) {
        currentNowPlaying = metadata
        if (isOpen) {
            renderFullState()
            syncSilkWaveAndTicker()
        }
    }

    fun onSessionExtrasUpdated(extras: Bundle?) {
        currentSessionExtras = extras
        if (isOpen) {
            renderFullState()
            syncSilkWaveAndTicker()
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
    }

    private fun renderSleepTimerUi(state: SleepTimerState) {
        val (isTalk, isPod) = resolveSpokenWordFlags()
        val isSpoken = isTalk || isPod
        if (state.isActive) {
            binding.expandedSleepTimerPill.visibility = View.VISIBLE
            binding.expandedSleepTimerPill.text = "Sleep • ${state.formattedBadge(isSpoken)}"
        } else {
            binding.expandedSleepTimerPill.visibility = View.GONE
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
        if (popKey != lastArtPopKey) {
            lastArtPopKey = popKey
            animateArtworkPop()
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
        }

        fun applyLogoBitmap(bmp: Bitmap) {
            hasBoundRealArtwork = true
            val pad = (22f * density).roundToInt()
            binding.expandedArtCard.setCardBackgroundColor(Color.parseColor("#240A4E"))
            ImageViewCompat.setImageTintList(binding.expandedHeroArt, null)
            binding.expandedHeroArt.setPadding(pad, pad, pad, pad)
            binding.expandedHeroArt.scaleType = ImageView.ScaleType.FIT_CENTER
            binding.expandedHeroArt.setImageBitmap(bmp)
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
            } else if (analysis.isOpaqueEdge) {
                hasBoundRealArtwork = true
                binding.expandedArtCard.setCardBackgroundColor(analysis.edgeColor)
                ImageViewCompat.setImageTintList(binding.expandedHeroArt, null)
                val pad = (10f * density).roundToInt()
                binding.expandedHeroArt.setPadding(0, pad, 0, pad)
                binding.expandedHeroArt.scaleType = ImageView.ScaleType.FIT_CENTER
                binding.expandedHeroArt.setImageBitmap(bmp)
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
        }

        val artUri = currentNowPlaying.artworkUri
        val cachedUriEntry = RevampedArtworkLoader.findCachedByUri(artUri)
        val cachedThemeBmp = if (cachedUriEntry == null && artUri != null) {
            DynamicThemeManager.getCachedBitmap(artUri, 0)
        } else null

        // Prefer full crisp 600x600 disk/memory cover for songs
        if (isSong && !isTalk && albumArtEnabled && artist.isNotBlank() && title.isNotBlank()) {
            val memArt = AlbumArtDownloader.getMemoryCachedAlbumArt(artist, title)
            if (memArt != null && !memArt.isRecycled) {
                applySquareCover(memArt)
                return
            }
            val reqTag = "hero|$popKey"
            binding.expandedHeroArt.tag = reqTag
            val metaBmp = currentNowPlaying.iconBitmap
            when {
                metaBmp != null && !isPlaceholder -> applySmartBitmap(metaBmp)
                cachedUriEntry != null -> applySmartBitmap(cachedUriEntry.bitmap, cachedUriEntry.analysis)
                cachedThemeBmp != null -> applySmartBitmap(cachedThemeBmp)
                !hasBoundRealArtwork -> applyFallbackGlyph()
            }
            scope.launch(Dispatchers.IO) {
                val diskBmp = AlbumArtDownloader.getCachedAlbumArt(context.applicationContext, artist, title)
                if (diskBmp != null && !diskBmp.isRecycled) {
                    withContext(Dispatchers.Main.immediate) {
                        if (binding.expandedHeroArt.tag == reqTag) {
                            applySquareCover(diskBmp)
                        }
                    }
                } else if (artUri != null && cachedUriEntry == null && cachedThemeBmp == null) {
                    val uriBmp = DynamicThemeManager.loadBitmap(context.applicationContext, artUri, 0)
                    if (uriBmp != null && !uriBmp.isRecycled) {
                        val analysis = RevampedArtworkLoader.analyzeBitmap(uriBmp)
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

        val metaBmp = currentNowPlaying.iconBitmap
        when {
            metaBmp != null && !isPlaceholder -> applySmartBitmap(metaBmp)
            cachedUriEntry != null -> applySmartBitmap(cachedUriEntry.bitmap, cachedUriEntry.analysis)
            cachedThemeBmp != null -> applySmartBitmap(cachedThemeBmp)
            artUri != null -> {
                val reqTag = "hero_uri|$popKey"
                binding.expandedHeroArt.tag = reqTag
                if (!hasBoundRealArtwork) {
                    applyFallbackGlyph()
                }
                scope.launch(Dispatchers.IO) {
                    val uriBmp = DynamicThemeManager.loadBitmap(context.applicationContext, artUri, 0)
                    if (uriBmp != null && !uriBmp.isRecycled) {
                        val analysis = RevampedArtworkLoader.analyzeBitmap(uriBmp)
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

    private fun syncSilkWaveAndTicker() {
        binding.expandedSilkWave.setPlaybackActive(isOpen && currentPlaybackState.isPlaying)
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
                val parts = mId.removePrefix(TracklistContract.PODCAST_EPISODE_PREFIX).split("::", limit = 3)
                if (parts.size >= 2) "${TracklistContract.PODCAST_SHOW_PREFIX}${parts[0]}::${parts[1]}" else null
            }
            mId.startsWith(TracklistContract.TALK_EPISODE_PREFIX) -> {
                val parts = mId.removePrefix(TracklistContract.TALK_EPISODE_PREFIX).split("::", limit = 3)
                if (parts.size >= 2) "${TracklistContract.TALK_SHOW_PREFIX}${parts[0]}::${parts[1]}" else null
            }
            mId.startsWith(TracklistContract.SONG_PREFIX) -> {
                val stationId = mId.removePrefix(TracklistContract.SONG_PREFIX).substringBefore("::")
                if (stationId.isNotBlank()) TracklistContract.STATION_PREFIX + stationId else null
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
