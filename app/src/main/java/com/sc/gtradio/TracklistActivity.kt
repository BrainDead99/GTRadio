package com.sc.gtradio

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.SeekBar
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.databinding.ActivityTracklistBinding
import com.sc.gtradio.databinding.ItemTracklistRowBinding
import com.sc.gtradio.databinding.ItemTracklistTalkDividerBinding
import com.sc.gtradio.databinding.ItemTracklistTalkEpisodeBinding
import com.sc.gtradio.databinding.ItemTracklistTalkShowBinding
import com.sc.gtradio.media.*
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.TracklistContract
import com.sc.gtradio.skins.AudioOutputRouteMonitor
import com.sc.gtradio.skins.AudioRouteState
import com.sc.gtradio.skins.AudioRouteType
import com.sc.gtradio.skins.BuiltInSkin
import com.sc.gtradio.skins.SkinStyleTokens
import com.sc.gtradio.utils.InjectorUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

class TracklistActivity : AppCompatActivity() {

    enum class NavLevel {
        SERIES,
        STATIONS,
        SONGS,
        EPISODES
    }

    private lateinit var binding: ActivityTracklistBinding
    private lateinit var musicServiceConnection: MusicServiceConnection
    private var tickerJob: Job? = null

    private var currentLevel = NavLevel.SERIES
    private var currentGroupId: String? = null
    private var currentGroupName: String? = null
    private var currentStationId: String? = null
    private var currentStationName: String? = null
    private var currentSubscribedId: String? = null

    private val currentItems = mutableListOf<MediaItem>()
    private lateinit var adapter: TracklistAdapter

    private var currentPlaybackState: GTRadioPlaybackState = EMPTY_PLAYBACK_STATE
    private var currentNowPlaying: MediaMetadata = NOTHING_PLAYING
    private var isUserSeeking = false
    private var isActivityResumed = false
    private var lastSeekRequestTimeMs: Long = 0L
    private var appliedSkin: BuiltInSkin = BuiltInSkin.CLASSIC
    private var appliedDayMode: Boolean = false
    private var skinTokens: SkinStyleTokens? = null

    private var isFullscreenPlayerOpen = false
    private var audioRouteMonitor: AudioOutputRouteMonitor? = null
    private var latestAudioRoute: AudioRouteState = AudioRouteState(AudioRouteType.SPEAKER, "Phone Speaker")
    private var fsBasePadLeft = 0
    private var fsBasePadRight = 0
    private var fsBasePadBottom = 0

    private fun Int.dpToPx(): Int = (this * resources.displayMetrics.density).toInt()

    private val subscriptionCallback = object : SubscriptionCallback() {
        override fun onChildrenLoaded(parentId: String, children: List<MediaItem>) {
            if (parentId != currentSubscribedId) return
            binding.progressBar.visibility = View.GONE
            adapter.submitItems(children)

            if (children.isEmpty()) {
                val emptyText = when (currentLevel) {
                    NavLevel.SERIES -> getString(R.string.tracklist_empty_series)
                    NavLevel.STATIONS -> getString(R.string.tracklist_empty_stations)
                    NavLevel.SONGS -> getString(R.string.tracklist_empty_songs)
                    NavLevel.EPISODES -> if (currentSubscribedId?.startsWith(TracklistContract.PODCAST_SHOW_PREFIX) == true) {
                        "No podcast episodes found for this show."
                    } else {
                        "No talk episodes found for this show."
                    }
                }
                binding.emptyView.text = emptyText
                binding.emptyView.visibility = View.VISIBLE
            } else {
                binding.emptyView.visibility = View.GONE
            }
        }

        override fun onError(parentId: String) {
            if (parentId != currentSubscribedId) return
            binding.progressBar.visibility = View.GONE
            val emptyText = when (currentLevel) {
                NavLevel.SERIES -> getString(R.string.tracklist_empty_series)
                NavLevel.STATIONS -> getString(R.string.tracklist_empty_stations)
                NavLevel.SONGS -> getString(R.string.tracklist_empty_songs)
                NavLevel.EPISODES -> "No talk episodes found for this show."
            }
            binding.emptyView.text = emptyText
            binding.emptyView.visibility = View.VISIBLE
        }
    }

    private var lastActiveSongMediaId: String? = null
    private var lastBoundMediaId: String? = null
    private var lastBoundTitle: CharSequence? = null
    private var lastBoundSubtitle: CharSequence? = null
    private var lastBoundArtHash: Int? = null

    private val connectionObserver = Observer<Boolean> { connected ->
        if (connected == true && currentSubscribedId == null) {
            navigateTo(NavLevel.SERIES)
        }
    }

    private val playbackStateObserver = Observer<GTRadioPlaybackState> { state ->
        currentPlaybackState = state ?: EMPTY_PLAYBACK_STATE
        updatePlaybackState(currentPlaybackState)
    }

    private val nowPlayingObserver = Observer<MediaMetadata> { metadata ->
        currentNowPlaying = metadata ?: NOTHING_PLAYING
        updateNowPlaying(currentNowPlaying)
        val newMediaId = currentNowPlaying.mediaId
        if (newMediaId != lastActiveSongMediaId) {
            val oldId = lastActiveSongMediaId
            lastActiveSongMediaId = newMediaId
            if (currentLevel == NavLevel.SONGS || currentLevel == NavLevel.EPISODES) {
                if (!oldId.isNullOrBlank()) {
                    val oldIdx = currentItems.indexOfFirst { it.mediaId == oldId }
                    if (oldIdx >= 0) adapter.notifyItemChanged(oldIdx)
                }
                if (!newMediaId.isNullOrBlank()) {
                    val newIdx = currentItems.indexOfFirst { it.mediaId == newMediaId }
                    if (newIdx >= 0) adapter.notifyItemChanged(newIdx)
                }
            }
        }
    }

    private val sessionExtrasObserver = Observer<Bundle?> {
        updateFullscreenModeSubtitle()
        updateTransportRowMode(currentPlaybackState)
        updateDurationAndPosition()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        appliedSkin = BuiltInSkin.fromPrefs(this)
        appliedDayMode = SkinStyleTokens.isDayMode(this)
        skinTokens = SkinStyleTokens.forSkin(appliedSkin, appliedDayMode)
        skinTokens?.let { setTheme(it.settingsThemeOverlayRes) }
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null && appliedSkin == BuiltInSkin.REVAMPED) {
            finish()
            return
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        AlbumArtDownloader.init(applicationContext)

        binding = ActivityTracklistBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val fsRoot = binding.fullscreenPlayer.fullscreenPlayerRoot
        fsBasePadLeft = fsRoot.paddingLeft
        fsBasePadRight = fsRoot.paddingRight
        fsBasePadBottom = fsRoot.paddingBottom

        applySkinTokens()
        applyFullscreenPlayerTheme()

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.root.updatePadding(top = systemBars.top)
            binding.bottomPlayerPanel.updatePadding(bottom = systemBars.bottom)
            fsRoot.updatePadding(
                left = fsBasePadLeft + systemBars.left,
                right = fsBasePadRight + systemBars.right,
                bottom = fsBasePadBottom + systemBars.bottom
            )
            insets
        }

        onBackPressedDispatcher.addCallback(this) {
            handleBackPress()
        }

        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        applyActionBarTitle(getString(R.string.title_activity_tracklist))

        adapter = TracklistAdapter()
        binding.tracklistRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.tracklistRecyclerView.adapter = adapter
        (binding.tracklistRecyclerView.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        setupPlayerControls()

        musicServiceConnection = InjectorUtils.provideMusicServiceConnection(this)
        musicServiceConnection.isConnected.observe(this, connectionObserver)
        musicServiceConnection.playbackState.observe(this, playbackStateObserver)
        musicServiceConnection.nowPlaying.observe(this, nowPlayingObserver)
        musicServiceConnection.sessionExtras.observe(this, sessionExtrasObserver)

        if (musicServiceConnection.isConnected.value == true) {
            navigateTo(NavLevel.SERIES)
        }

        if (savedInstanceState?.getBoolean(KEY_FULLSCREEN_OPEN, false) == true) {
            isFullscreenPlayerOpen = true
            fsRoot.visibility = View.VISIBLE
            supportActionBar?.hide()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_FULLSCREEN_OPEN, isFullscreenPlayerOpen)
    }

    override fun onStart() {
        super.onStart()
        audioRouteMonitor = AudioOutputRouteMonitor(this) { route ->
            latestAudioRoute = route
            renderFullscreenAudioRoute(route)
        }.also { it.start() }
    }

    override fun onStop() {
        audioRouteMonitor?.stop()
        audioRouteMonitor = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val curSkin = BuiltInSkin.fromPrefs(this)
        val curDay = SkinStyleTokens.isDayMode(this)
        if (curSkin != appliedSkin || (curSkin != BuiltInSkin.CLASSIC && curDay != appliedDayMode)) {
            recreate()
            return
        }
        isActivityResumed = true
        binding.fullscreenPlayer.fullscreenVisualizer.setPlaybackActive(
            isFullscreenPlayerOpen && currentPlaybackState.isPlaying
        )
        startTicker()
    }

    private fun applyActionBarTitle(rawTitle: CharSequence) {
        val tokens = skinTokens
        if (tokens != null) {
            val span = SpannableString(rawTitle)
            span.setSpan(ForegroundColorSpan(tokens.toolbarTitleColor), 0, span.length, 0)
            supportActionBar?.title = span
        } else {
            supportActionBar?.title = rawTitle
        }
    }

    private fun applySkinTokens() {
        val tokens = skinTokens ?: return
        window.decorView.setBackgroundColor(tokens.windowBg)
        binding.tracklistRoot.setBackgroundColor(tokens.windowBg)
        binding.bottomPlayerPanel.setBackgroundColor(tokens.miniBarSurface)
        binding.playerDivider.setBackgroundColor(tokens.dividerColor)
        binding.playerTrackTitle.setTextColor(tokens.textPrimary)
        binding.playerTrackSubtitle.setTextColor(tokens.textSecondary)
        binding.elapsedTimeText.setTextColor(tokens.textSecondary)
        binding.totalTimeText.setTextColor(tokens.textSecondary)
        binding.emptyView.setTextColor(tokens.textSecondary)
        binding.progressBar.indeterminateTintList = ColorStateList.valueOf(tokens.accentColor)
        binding.scrubSeekBar.progressTintList = ColorStateList.valueOf(tokens.accentColor)
        binding.scrubSeekBar.thumbTintList = ColorStateList.valueOf(tokens.accentColor)
        binding.scrubSeekBar.progressBackgroundTintList = ColorStateList.valueOf(tokens.cardStroke)
        ImageViewCompat.setImageTintList(binding.prevButton, ColorStateList.valueOf(tokens.iconTint))
        ImageViewCompat.setImageTintList(binding.playPauseButton, ColorStateList.valueOf(tokens.accentColor))
        ImageViewCompat.setImageTintList(binding.nextButton, ColorStateList.valueOf(tokens.iconTint))
        @Suppress("DEPRECATION")
        window.statusBarColor = tokens.statusBarColor
        @Suppress("DEPRECATION")
        window.navigationBarColor = tokens.navBarColor
        WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = tokens.lightStatusBar
        supportActionBar?.setBackgroundDrawable(ColorDrawable(tokens.toolbarBg))
        ContextCompat.getDrawable(this, R.drawable.ic_skin_back_24)?.let { arrow ->
            val wrapped = DrawableCompat.wrap(arrow).mutate()
            DrawableCompat.setTint(wrapped, tokens.toolbarTitleColor)
            supportActionBar?.setHomeAsUpIndicator(wrapped)
        }
        applyActionBarTitle(supportActionBar?.title ?: getString(R.string.title_activity_tracklist))
    }

    private fun applyFullscreenPlayerTheme() {
        val fs = binding.fullscreenPlayer
        val tokens = skinTokens
        val isNightSystem = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        val bgColor: Int
        val artSurface: Int
        val strokeColor: Int
        val chipBg: Int
        val textPrimary: Int
        val textSecondary: Int
        val accentColor: Int
        val playIconTint: Int
        val iconTint: Int

        if (tokens != null) {
            bgColor = tokens.windowBg
            artSurface = tokens.cardSurface
            strokeColor = tokens.cardStroke
            chipBg = tokens.badgeBg
            textPrimary = tokens.textPrimary
            textSecondary = tokens.textSecondary
            accentColor = tokens.accentColor
            playIconTint = if (tokens.isDayMode) Color.WHITE else Color.parseColor("#090D14")
            iconTint = tokens.iconTint
            fs.fullscreenVisualizer.applyThemeColors(
                baselineColor = tokens.visualizerTrackColor,
                barStart = tokens.visualizerBarStart,
                barMid = tokens.visualizerBarMid,
                barEnd = tokens.visualizerBarEnd,
                capColor = tokens.visualizerCapColor,
                glowStart = tokens.visualizerGlowStart,
                glowEnd = tokens.visualizerGlowEnd
            )
        } else {
            accentColor = ContextCompat.getColor(this, R.color.yellow_500)
            playIconTint = Color.parseColor("#111827")
            if (isNightSystem) {
                bgColor = Color.parseColor("#121212")
                artSurface = Color.parseColor("#1E1E1E")
                strokeColor = Color.parseColor("#2E2E2E")
                chipBg = Color.parseColor("#262626")
                textPrimary = Color.parseColor("#F8FAFC")
                textSecondary = Color.parseColor("#9CA3AF")
                iconTint = Color.parseColor("#E5E7EB")
                fs.fullscreenVisualizer.applyThemeColors(
                    baselineColor = Color.parseColor("#2E2E2E"),
                    barStart = Color.parseColor("#D97706"),
                    barMid = accentColor,
                    barEnd = Color.parseColor("#FEF08A"),
                    capColor = Color.parseColor("#FEF9C3"),
                    glowStart = Color.parseColor("#18D97706"),
                    glowEnd = Color.parseColor("#34FCBD1C")
                )
            } else {
                bgColor = Color.parseColor("#FAFAFA")
                artSurface = Color.WHITE
                strokeColor = Color.parseColor("#E2E8F0")
                chipBg = Color.parseColor("#F1F5F9")
                textPrimary = Color.parseColor("#111827")
                textSecondary = Color.parseColor("#4B5563")
                iconTint = Color.parseColor("#1F2937")
                fs.fullscreenVisualizer.applyThemeColors(
                    baselineColor = Color.parseColor("#E5E7EB"),
                    barStart = Color.parseColor("#D97706"),
                    barMid = accentColor,
                    barEnd = Color.parseColor("#FDE047"),
                    capColor = Color.parseColor("#111827"),
                    glowStart = Color.parseColor("#18D97706"),
                    glowEnd = Color.parseColor("#2EFCBD1C")
                )
            }
        }

        val density = resources.displayMetrics.density
        fs.fullscreenPlayerRoot.setBackgroundColor(bgColor)
        ImageViewCompat.setImageTintList(fs.fullscreenCollapseButton, ColorStateList.valueOf(iconTint))
        fs.fullscreenModeSubtitle.setTextColor(accentColor)
        fs.fullscreenStationName.setTextColor(textPrimary)

        fs.fullscreenAudioRouteChip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(chipBg)
            cornerRadius = 999f * density
            setStroke((1f * density).roundToInt().coerceAtLeast(1), strokeColor)
        }
        renderFullscreenAudioRoute(latestAudioRoute)

        fs.fullscreenAlbumArt.setBackgroundColor(artSurface)
        fs.fullscreenAlbumArt.strokeColor = ColorStateList.valueOf(strokeColor)
        fs.fullscreenTrackTitle.setTextColor(textPrimary)
        fs.fullscreenTrackSubtitle.setTextColor(textSecondary)
        fs.fullscreenElapsedTime.setTextColor(textSecondary)
        fs.fullscreenTotalTime.setTextColor(textSecondary)

        fs.fullscreenSeekBar.progressTintList = ColorStateList.valueOf(accentColor)
        fs.fullscreenSeekBar.thumbTintList = ColorStateList.valueOf(accentColor)
        fs.fullscreenSeekBar.progressBackgroundTintList = ColorStateList.valueOf(strokeColor)

        ImageViewCompat.setImageTintList(fs.fullscreenPrevButton, ColorStateList.valueOf(iconTint))
        ImageViewCompat.setImageTintList(fs.fullscreenNextButton, ColorStateList.valueOf(iconTint))

        fs.fullscreenPlayPauseButton.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accentColor)
        }
        ImageViewCompat.setImageTintList(fs.fullscreenPlayPauseButton, ColorStateList.valueOf(playIconTint))
    }

    private fun renderFullscreenAudioRoute(route: AudioRouteState) {
        val fs = binding.fullscreenPlayer
        if (route.type == AudioRouteType.WIRED_AUX) {
            fs.fullscreenAudioRouteChip.visibility = View.GONE
            return
        }
        fs.fullscreenAudioRouteChip.visibility = View.VISIBLE
        val tokens = skinTokens
        val isNightSystem = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val textPrimary = tokens?.textPrimary ?: if (isNightSystem) Color.parseColor("#F8FAFC") else Color.parseColor("#111827")
        val textSecondary = tokens?.textSecondary ?: if (isNightSystem) Color.parseColor("#9CA3AF") else Color.parseColor("#4B5563")
        val accent = tokens?.accentColor ?: ContextCompat.getColor(this, R.color.yellow_500)
        val accentSec = tokens?.accentSecondary ?: accent

        fs.fullscreenAudioRouteIcon.setImageResource(route.iconRes())
        val iconColor = when (route.type) {
            AudioRouteType.BLUETOOTH -> accentSec
            AudioRouteType.USB, AudioRouteType.WIRED_AUX -> accent
            AudioRouteType.SPEAKER -> textSecondary
        }
        ImageViewCompat.setImageTintList(fs.fullscreenAudioRouteIcon, ColorStateList.valueOf(iconColor))
        fs.fullscreenAudioRouteText.setTextColor(textPrimary)
        if (fs.fullscreenAudioRouteText.text?.toString() != route.label) {
            fs.fullscreenAudioRouteText.text = route.label
        }
        fs.fullscreenAudioRouteText.isSelected = true
    }

    override fun onPause() {
        super.onPause()
        isActivityResumed = false
        binding.fullscreenPlayer.fullscreenVisualizer.setPlaybackActive(false)
        stopTicker()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTicker()
        currentSubscribedId?.let { musicServiceConnection.unsubscribe(it, subscriptionCallback) }
    }

    private fun startTicker() {
        stopTicker()
        if (currentPlaybackState.isPlaying) {
            tickerJob = lifecycleScope.launch {
                while (isActive && isActivityResumed && currentPlaybackState.isPlaying) {
                    updateFullscreenModeSubtitle()
                    updateTransportRowMode(currentPlaybackState)
                    updateDurationAndPosition()
                    delay(500L)
                }
            }
        }
    }

    private fun stopTicker() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun navigateTo(level: NavLevel, id: String? = null, name: String? = null) {
        currentSubscribedId?.let { musicServiceConnection.unsubscribe(it, subscriptionCallback) }

        when (level) {
            NavLevel.SERIES -> {
                currentLevel = NavLevel.SERIES
                currentGroupId = null
                currentGroupName = null
                currentStationId = null
                currentStationName = null
                applyActionBarTitle(getString(R.string.title_activity_tracklist))
                currentSubscribedId = TracklistContract.ROOT_ID
            }
            NavLevel.STATIONS -> {
                currentLevel = NavLevel.STATIONS
                currentGroupId = id
                currentGroupName = name
                currentStationId = null
                currentStationName = null
                applyActionBarTitle(name ?: getString(R.string.title_activity_tracklist))
                currentSubscribedId = TracklistContract.GROUP_PREFIX + (id ?: "")
            }
            NavLevel.SONGS -> {
                currentLevel = NavLevel.SONGS
                currentStationId = id
                currentStationName = name
                applyActionBarTitle(name ?: currentGroupName ?: getString(R.string.title_activity_tracklist))
                currentSubscribedId = TracklistContract.STATION_PREFIX + (id ?: "")
            }
            NavLevel.EPISODES -> {
                currentLevel = NavLevel.EPISODES
                val fullSubId = when {
                    id == null -> TracklistContract.TALK_SHOW_PREFIX
                    id.startsWith(TracklistContract.PODCAST_SHOW_PREFIX) -> id
                    id.startsWith(TracklistContract.TALK_SHOW_PREFIX) -> id
                    else -> TracklistContract.TALK_SHOW_PREFIX + id
                }
                val rawPayload = fullSubId
                    .removePrefix(TracklistContract.PODCAST_SHOW_PREFIX)
                    .removePrefix(TracklistContract.TALK_SHOW_PREFIX)
                currentStationId = TracklistContract.parseTwoPartFromEnd(rawPayload)?.first
                    ?: rawPayload.substringBefore("::")
                currentStationName = name
                applyActionBarTitle(name ?: currentGroupName ?: getString(R.string.title_activity_tracklist))
                currentSubscribedId = fullSubId
            }
        }

        adapter.submitItems(emptyList())
        binding.progressBar.visibility = View.VISIBLE
        binding.emptyView.visibility = View.GONE

        currentSubscribedId?.let { subId ->
            musicServiceConnection.subscribe(subId, subscriptionCallback)
        }
    }

    private fun handleBackPress(): Boolean {
        if (isFullscreenPlayerOpen) {
            collapseFullscreenPlayer()
            return true
        }
        return when (currentLevel) {
            NavLevel.SONGS, NavLevel.EPISODES -> {
                navigateTo(NavLevel.STATIONS, currentGroupId, currentGroupName)
                true
            }
            NavLevel.STATIONS -> {
                navigateTo(NavLevel.SERIES)
                true
            }
            NavLevel.SERIES -> {
                finish()
                true
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                handleBackPress()
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        return handleBackPress() || super.onSupportNavigateUp()
    }

    private fun expandFullscreenPlayer() {
        if (isFullscreenPlayerOpen) return
        if (currentNowPlaying.mediaId.isNullOrBlank() && currentStationName.isNullOrBlank()) return

        isFullscreenPlayerOpen = true
        supportActionBar?.hide()

        val fs = binding.fullscreenPlayer
        val fsRoot = fs.fullscreenPlayerRoot
        fsRoot.animate().cancel()
        val slideOffset = (resources.displayMetrics.heightPixels * 0.14f).coerceAtLeast(80f)
        fsRoot.alpha = 0f
        fsRoot.translationY = slideOffset
        fsRoot.visibility = View.VISIBLE
        fsRoot.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(260L)
            .setInterpolator(FastOutSlowInInterpolator())
            .start()

        fs.fullscreenTrackTitle.isSelected = true
        fs.fullscreenTrackSubtitle.isSelected = true
        fs.fullscreenAudioRouteText.isSelected = true
        if (currentNowPlaying.mediaId.isNullOrBlank() && !currentStationName.isNullOrBlank()) {
            fs.fullscreenStationName.text = currentStationName
        }
        fs.fullscreenVisualizer.setPlaybackActive(currentPlaybackState.isPlaying)
        updateDurationAndPosition()
    }

    private fun collapseFullscreenPlayer() {
        if (!isFullscreenPlayerOpen) return
        isFullscreenPlayerOpen = false
        val fs = binding.fullscreenPlayer
        val fsRoot = fs.fullscreenPlayerRoot
        fs.fullscreenVisualizer.setPlaybackActive(false)
        supportActionBar?.show()

        fsRoot.animate().cancel()
        val slideOffset = (resources.displayMetrics.heightPixels * 0.14f).coerceAtLeast(80f)
        fsRoot.animate()
            .alpha(0f)
            .translationY(slideOffset)
            .setDuration(240L)
            .setInterpolator(FastOutSlowInInterpolator())
            .withEndAction {
                if (!isFullscreenPlayerOpen) {
                    fsRoot.visibility = View.GONE
                    fsRoot.alpha = 1f
                    fsRoot.translationY = 0f
                }
            }
            .start()
    }

    private fun triggerPlayPause() {
        if (currentPlaybackState.isPlaying) {
            musicServiceConnection.transportControls.pause()
        } else {
            val curMediaId = currentNowPlaying.mediaId
            if (!curMediaId.isNullOrBlank()) {
                musicServiceConnection.transportControls.play()
            } else if ((currentLevel == NavLevel.SONGS || currentLevel == NavLevel.EPISODES) && currentItems.isNotEmpty()) {
                currentItems.firstOrNull()?.mediaId?.let { firstId ->
                    musicServiceConnection.transportControls.playFromMediaId(firstId, null)
                }
            }
        }
    }

    private fun setupPlayerControls() {
        val fs = binding.fullscreenPlayer
        binding.playerTrackTitle.isSelected = true
        fs.fullscreenTrackTitle.isSelected = true
        fs.fullscreenTrackSubtitle.isSelected = true
        fs.fullscreenAudioRouteText.isSelected = true

        binding.bottomPlayerPanel.setOnClickListener {
            expandFullscreenPlayer()
        }
        fs.fullscreenCollapseButton.setOnClickListener {
            collapseFullscreenPlayer()
        }

        binding.playPauseButton.setOnClickListener { triggerPlayPause() }
        fs.fullscreenPlayPauseButton.setOnClickListener { triggerPlayPause() }

        binding.prevButton.setOnClickListener {
            if (isCurrentMediaTalkEpisode()) {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_SEEK_BACK_15, null)
            } else {
                musicServiceConnection.transportControls.skipToPrevious()
            }
        }
        fs.fullscreenPrevButton.setOnClickListener {
            if (isCurrentMediaTalkEpisode()) {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_SEEK_BACK_15, null)
            } else {
                musicServiceConnection.transportControls.skipToPrevious()
            }
        }

        binding.nextButton.setOnClickListener {
            if (isCurrentMediaTalkEpisode()) {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_SEEK_FORWARD_15, null)
            } else {
                musicServiceConnection.transportControls.skipToNext()
            }
        }
        fs.fullscreenNextButton.setOnClickListener {
            if (isCurrentMediaTalkEpisode()) {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_SEEK_FORWARD_15, null)
            } else {
                musicServiceConnection.transportControls.skipToNext()
            }
        }

        binding.shuffleButton.setOnClickListener {
            if (isCurrentMediaTalkEpisode()) {
                musicServiceConnection.transportControls.skipToPrevious()
            } else {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_TOGGLE_SHUFFLE, null)
            }
        }
        fs.fullscreenShuffleButton.setOnClickListener {
            if (isCurrentMediaTalkEpisode()) {
                musicServiceConnection.transportControls.skipToPrevious()
            } else {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_TOGGLE_SHUFFLE, null)
            }
        }

        binding.repeatButton.setOnClickListener {
            if (isCurrentMediaTalkEpisode()) {
                musicServiceConnection.transportControls.skipToNext()
            } else {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_CYCLE_REPEAT, null)
            }
        }
        fs.fullscreenRepeatButton.setOnClickListener {
            if (isCurrentMediaTalkEpisode()) {
                musicServiceConnection.transportControls.skipToNext()
            } else {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_CYCLE_REPEAT, null)
            }
        }

        val sharedSeekListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val formatted = formatDurationMs(progress.toLong())
                    binding.elapsedTimeText.text = formatted
                    fs.fullscreenElapsedTime.text = formatted
                    if (seekBar === binding.scrubSeekBar) {
                        fs.fullscreenSeekBar.progress = progress
                    } else {
                        binding.scrubSeekBar.progress = progress
                    }
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                lastSeekRequestTimeMs = SystemClock.elapsedRealtime()
                val targetMs = (seekBar?.progress ?: 0).toLong()
                musicServiceConnection.transportControls.seekTo(targetMs)
            }
        }
        binding.scrubSeekBar.setOnSeekBarChangeListener(sharedSeekListener)
        fs.fullscreenSeekBar.setOnSeekBarChangeListener(sharedSeekListener)
    }

    private fun updateDurationAndPosition() {
        val fs = binding.fullscreenPlayer
        val currentMode = musicServiceConnection.sessionExtras.value?.getString(TracklistContract.EXTRA_PLAYBACK_MODE)
            ?: currentPlaybackState.extras?.getString(TracklistContract.EXTRA_PLAYBACK_MODE)
        val durationMs = musicServiceConnection.durationMs()
        val isRadio = currentMode == PlaybackMode.RADIO.name || (currentPlaybackState.isPlaying && durationMs <= 0L && currentMode != PlaybackMode.TRACKLIST.name)

        if (isRadio) {
            binding.scrubSeekBar.isEnabled = false
            binding.scrubSeekBar.max = 0
            binding.scrubSeekBar.progress = 0
            binding.totalTimeText.text = "LIVE"
            binding.elapsedTimeText.text = ""
            fs.fullscreenSeekBar.isEnabled = false
            fs.fullscreenSeekBar.max = 0
            fs.fullscreenSeekBar.progress = 0
            fs.fullscreenTotalTime.text = "LIVE"
            fs.fullscreenElapsedTime.text = ""
            return
        }

        if (durationMs > 0L) {
            binding.scrubSeekBar.isEnabled = true
            fs.fullscreenSeekBar.isEnabled = true
            val maxInt = durationMs.toInt()
            if (binding.scrubSeekBar.max != maxInt) {
                binding.scrubSeekBar.max = maxInt
            }
            if (fs.fullscreenSeekBar.max != maxInt) {
                fs.fullscreenSeekBar.max = maxInt
            }
            val totalStr = formatDurationMs(durationMs)
            binding.totalTimeText.text = totalStr
            fs.fullscreenTotalTime.text = totalStr
        } else {
            binding.scrubSeekBar.isEnabled = false
            binding.scrubSeekBar.max = 0
            binding.totalTimeText.text = "-:--"
            fs.fullscreenSeekBar.isEnabled = false
            fs.fullscreenSeekBar.max = 0
            fs.fullscreenTotalTime.text = "-:--"
        }
        val isSeekingOrSettling = isUserSeeking || (SystemClock.elapsedRealtime() - lastSeekRequestTimeMs < 800L)
        if (!isSeekingOrSettling) {
            val currentPos = musicServiceConnection.currentPositionMs()
            val clampedPos = if (durationMs > 0L) currentPos.coerceIn(0L, durationMs) else currentPos.coerceAtLeast(0L)
            val clampedInt = clampedPos.toInt()
            val elapsedStr = formatDurationMs(clampedPos)
            binding.scrubSeekBar.progress = clampedInt
            binding.elapsedTimeText.text = elapsedStr
            fs.fullscreenSeekBar.progress = clampedInt
            fs.fullscreenElapsedTime.text = elapsedStr
        }
    }

    private fun updateNowPlaying(metadata: MediaMetadata) {
        val fs = binding.fullscreenPlayer
        val mediaId = metadata.mediaId
        if (!mediaId.isNullOrBlank()) {
            val title = metadata.title ?: getString(R.string.nothing_playing)
            val sub = metadata.subtitle?.toString() ?: ""
            val artBytes = metadata.artworkData
            val artHash = artBytes?.contentHashCode() ?: 0

            val metadataUnchanged = mediaId == lastBoundMediaId &&
                title == lastBoundTitle &&
                sub == lastBoundSubtitle &&
                artHash == lastBoundArtHash

            if (!metadataUnchanged) {
                lastBoundMediaId = mediaId
                lastBoundTitle = title
                lastBoundSubtitle = sub
                lastBoundArtHash = artHash

                binding.playerTrackTitle.text = title
                binding.playerTrackSubtitle.text = sub
                binding.playerTrackSubtitle.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE

                val stationName = metadata.stationName?.takeIf { it.isNotBlank() }
                    ?: metadata.extras?.getString("station_title")?.takeIf { it.isNotBlank() }
                    ?: metadata.extras?.getString(TracklistContract.EXTRA_TRACK_ALBUM)?.takeIf { it.isNotBlank() }
                    ?: metadata.description?.toString()?.takeIf { it.isNotBlank() }
                    ?: currentStationName
                    ?: getString(R.string.title_activity_tracklist)
                fs.fullscreenStationName.text = stationName
                fs.fullscreenTrackTitle.text = title

                val artistStr = metadata.artist?.toString()?.takeIf { it.isNotBlank() } ?: sub.takeIf { it.isNotBlank() }
                val albumStr = metadata.albumTitle?.toString()?.takeIf {
                    it.isNotBlank() && !it.equals(artistStr, ignoreCase = true) && !it.equals(stationName, ignoreCase = true)
                } ?: metadata.albumArtist?.toString()?.takeIf {
                    it.isNotBlank() && !it.equals(artistStr, ignoreCase = true) && !it.equals(stationName, ignoreCase = true)
                }
                val fsSub = listOfNotNull(artistStr, albumStr).joinToString(" • ")
                fs.fullscreenTrackSubtitle.text = fsSub
                fs.fullscreenTrackSubtitle.visibility = if (fsSub.isBlank()) View.GONE else View.VISIBLE

                val isTalkEpisode = isCurrentMediaTalkEpisode()
                updateFullscreenModeSubtitle()

                val bmp = metadata.iconBitmap
                val albumArtEnabled = PreferenceManager.getDefaultSharedPreferences(this)
                    .getBoolean("download_album_art_enabled", true)
                val isRealSquareCover = !isTalkEpisode &&
                    bmp != null &&
                    albumArtEnabled &&
                    kotlin.math.abs(bmp.width - bmp.height) <= (minOf(bmp.width, bmp.height) * 0.15f)
                val density = resources.displayMetrics.density
                val logoPad = (10f * density).roundToInt()
                val artPad = (1.5f * density).roundToInt()

                if (isRealSquareCover) {
                    fs.fullscreenAlbumArt.scaleType = ImageView.ScaleType.CENTER_CROP
                    fs.fullscreenAlbumArt.setPadding(artPad, artPad, artPad, artPad)
                    val artBg = skinTokens?.windowBg ?: if ((resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) Color.parseColor("#0B111C") else Color.parseColor("#F1F5F9")
                    fs.fullscreenAlbumArt.setBackgroundColor(artBg)
                } else {
                    fs.fullscreenAlbumArt.scaleType = ImageView.ScaleType.FIT_CENTER
                    fs.fullscreenAlbumArt.setPadding(logoPad, logoPad, logoPad, logoPad)
                    if (skinTokens?.isDayMode == true && bmp != null) {
                        fs.fullscreenAlbumArt.setBackgroundColor(Color.parseColor("#1E293B"))
                    } else {
                        val artBg = skinTokens?.windowBg ?: if ((resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) Color.parseColor("#0B111C") else Color.parseColor("#F1F5F9")
                        fs.fullscreenAlbumArt.setBackgroundColor(artBg)
                    }
                }

                if (bmp != null) {
                    binding.playerAlbumArt.setImageBitmap(bmp)
                    ImageViewCompat.setImageTintList(fs.fullscreenAlbumArt, null)
                    fs.fullscreenAlbumArt.setImageBitmap(bmp)
                } else {
                    binding.playerAlbumArt.setImageResource(R.drawable.music_note_24px)
                    val fallbackTint = skinTokens?.textSecondary ?: Color.GRAY
                    fs.fullscreenAlbumArt.setImageResource(R.drawable.music_note_24px)
                    ImageViewCompat.setImageTintList(fs.fullscreenAlbumArt, ColorStateList.valueOf(fallbackTint))
                }
            }

            updateFullscreenModeSubtitle()
            updateTransportRowMode(currentPlaybackState)
            updateDurationAndPosition()
        } else {
            if (lastBoundMediaId != null) {
                lastBoundMediaId = null
                lastBoundTitle = null
                lastBoundSubtitle = null
                lastBoundArtHash = null

                binding.playerTrackTitle.text = "Select a song to play"
                binding.playerTrackSubtitle.text = ""
                binding.playerTrackSubtitle.visibility = View.GONE
                binding.playerAlbumArt.setImageResource(R.drawable.music_note_24px)
                binding.scrubSeekBar.isEnabled = false
                binding.scrubSeekBar.progress = 0
                binding.scrubSeekBar.max = 0
                binding.elapsedTimeText.text = ""
                binding.totalTimeText.text = "-:--"

                fs.fullscreenStationName.text = currentStationName ?: getString(R.string.title_activity_tracklist)
                fs.fullscreenTrackTitle.text = getString(R.string.nothing_playing)
                fs.fullscreenTrackSubtitle.text = ""
                fs.fullscreenTrackSubtitle.visibility = View.GONE
                val fallbackTint = skinTokens?.textSecondary ?: Color.GRAY
                fs.fullscreenAlbumArt.setImageResource(R.drawable.music_note_24px)
                ImageViewCompat.setImageTintList(fs.fullscreenAlbumArt, ColorStateList.valueOf(fallbackTint))
                fs.fullscreenSeekBar.isEnabled = false
                fs.fullscreenSeekBar.progress = 0
                fs.fullscreenSeekBar.max = 0
                fs.fullscreenElapsedTime.text = ""
                fs.fullscreenTotalTime.text = "-:--"
            }
        }
    }

    private fun updateFullscreenModeSubtitle() {
        val (isTalkEpisode, isPodcastEpisode) = resolveCurrentSpokenWordFlags()
        binding.fullscreenPlayer.fullscreenModeSubtitle.text = when {
            isPodcastEpisode -> "PODCAST"
            isTalkEpisode -> "TALK RADIO"
            else -> "TRACKLIST"
        }
    }

    private fun resolveCurrentSpokenWordFlags(): Pair<Boolean, Boolean> {
        val nowExtras = currentNowPlaying.extras
        val nowIsTalk = if (nowExtras?.containsKey(TracklistContract.EXTRA_IS_TALK_EPISODE) == true) {
            nowExtras.getBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, false)
        } else {
            null
        }
        val nowIsPodcast = if (nowExtras?.containsKey(TracklistContract.EXTRA_IS_PODCAST_EPISODE) == true) {
            nowExtras.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false)
        } else {
            null
        }
        val sessExtras = musicServiceConnection.sessionExtras.value
        val stateExtras = currentPlaybackState.extras
        return TracklistContract.resolveSpokenWordFlags(
            nowPlayingMediaId = currentNowPlaying.mediaId,
            nowPlayingIsTalk = nowIsTalk,
            nowPlayingIsPodcast = nowIsPodcast,
            sessionIsTalk = sessExtras?.getBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, false) == true,
            sessionIsPodcast = sessExtras?.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false) == true,
            stateIsTalk = stateExtras?.getBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, false) == true,
            stateIsPodcast = stateExtras?.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false) == true
        )
    }

    private fun isCurrentMediaPodcastEpisode(): Boolean = resolveCurrentSpokenWordFlags().second

    private fun isCurrentMediaTalkEpisode(): Boolean = resolveCurrentSpokenWordFlags().first

    private fun updateTransportRowMode(state: GTRadioPlaybackState) {
        val fs = binding.fullscreenPlayer
        val activeAccent = skinTokens?.accentColor ?: ContextCompat.getColor(this, R.color.yellow_500)
        val inactiveControl = skinTokens?.textSecondary ?: Color.GRAY
        val primaryControl = skinTokens?.iconTint
            ?: if ((resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES) {
                Color.parseColor("#E5E7EB")
            } else {
                Color.parseColor("#1F2937")
            }

        if (isCurrentMediaTalkEpisode()) {
            // Talk Radio 5-button row: [Prev | -15s | Play/Pause | +15s | Next]
            binding.shuffleButton.setImageResource(R.drawable.skip_previous_24px)
            binding.shuffleButton.contentDescription = "Previous Episode"
            binding.shuffleButton.setColorFilter(primaryControl)
            binding.shuffleButton.alpha = 1.0f
            fs.fullscreenShuffleButton.setImageResource(R.drawable.skip_previous_24px)
            fs.fullscreenShuffleButton.contentDescription = "Previous Episode"
            fs.fullscreenShuffleButton.setColorFilter(primaryControl)
            fs.fullscreenShuffleButton.alpha = 1.0f

            binding.prevButton.setImageResource(R.drawable.replay_15_24px)
            binding.prevButton.contentDescription = "Rewind 15 seconds"
            binding.prevButton.setColorFilter(primaryControl)
            binding.prevButton.alpha = 1.0f
            fs.fullscreenPrevButton.setImageResource(R.drawable.replay_15_24px)
            fs.fullscreenPrevButton.contentDescription = "Rewind 15 seconds"
            fs.fullscreenPrevButton.setColorFilter(primaryControl)
            fs.fullscreenPrevButton.alpha = 1.0f

            binding.nextButton.setImageResource(R.drawable.forward_15_24px)
            binding.nextButton.contentDescription = "Forward 15 seconds"
            binding.nextButton.setColorFilter(primaryControl)
            binding.nextButton.alpha = 1.0f
            fs.fullscreenNextButton.setImageResource(R.drawable.forward_15_24px)
            fs.fullscreenNextButton.contentDescription = "Forward 15 seconds"
            fs.fullscreenNextButton.setColorFilter(primaryControl)
            fs.fullscreenNextButton.alpha = 1.0f

            binding.repeatButton.setImageResource(R.drawable.skip_next_24px)
            binding.repeatButton.contentDescription = "Next Episode"
            binding.repeatButton.setColorFilter(primaryControl)
            binding.repeatButton.alpha = if (state.isSkipToNextEnabled) 1.0f else 0.45f
            fs.fullscreenRepeatButton.setImageResource(R.drawable.skip_next_24px)
            fs.fullscreenRepeatButton.contentDescription = "Next Episode"
            fs.fullscreenRepeatButton.setColorFilter(primaryControl)
            fs.fullscreenRepeatButton.alpha = if (state.isSkipToNextEnabled) 1.0f else 0.45f
            return
        }

        // Music Tracklist 5-button row: [Shuffle | Prev | Play/Pause | Next | Repeat]
        binding.prevButton.setImageResource(R.drawable.skip_previous_24px)
        binding.prevButton.contentDescription = "Previous"
        binding.prevButton.setColorFilter(primaryControl)
        binding.prevButton.alpha = 1.0f
        fs.fullscreenPrevButton.setImageResource(R.drawable.skip_previous_24px)
        fs.fullscreenPrevButton.contentDescription = "Previous"
        fs.fullscreenPrevButton.setColorFilter(primaryControl)
        fs.fullscreenPrevButton.alpha = 1.0f

        binding.nextButton.setImageResource(R.drawable.skip_next_24px)
        binding.nextButton.contentDescription = "Next"
        binding.nextButton.setColorFilter(primaryControl)
        binding.nextButton.alpha = 1.0f
        fs.fullscreenNextButton.setImageResource(R.drawable.skip_next_24px)
        fs.fullscreenNextButton.contentDescription = "Next"
        fs.fullscreenNextButton.setColorFilter(primaryControl)
        fs.fullscreenNextButton.alpha = 1.0f

        binding.shuffleButton.setImageResource(R.drawable.shuffle_24px)
        binding.shuffleButton.contentDescription = "Shuffle"
        fs.fullscreenShuffleButton.setImageResource(R.drawable.shuffle_24px)
        fs.fullscreenShuffleButton.contentDescription = "Shuffle"
        val shuffleOn = state.extras?.getBoolean(TracklistContract.EXTRA_SHUFFLE_ENABLED, false) ?: false
        if (shuffleOn) {
            binding.shuffleButton.setColorFilter(activeAccent)
            binding.shuffleButton.alpha = 1.0f
            fs.fullscreenShuffleButton.setColorFilter(activeAccent)
            fs.fullscreenShuffleButton.alpha = 1.0f
        } else {
            binding.shuffleButton.setColorFilter(inactiveControl)
            binding.shuffleButton.alpha = 0.5f
            fs.fullscreenShuffleButton.setColorFilter(inactiveControl)
            fs.fullscreenShuffleButton.alpha = 0.5f
        }

        binding.repeatButton.contentDescription = "Repeat"
        fs.fullscreenRepeatButton.contentDescription = "Repeat"
        val repeatMode = state.extras?.getInt(TracklistContract.EXTRA_REPEAT_MODE, TracklistContract.REPEAT_MODE_NONE)
            ?: TracklistContract.REPEAT_MODE_NONE
        when (repeatMode) {
            TracklistContract.REPEAT_MODE_ONE -> {
                binding.repeatButton.setImageResource(R.drawable.repeat_one_24px)
                binding.repeatButton.setColorFilter(activeAccent)
                binding.repeatButton.alpha = 1.0f
                fs.fullscreenRepeatButton.setImageResource(R.drawable.repeat_one_24px)
                fs.fullscreenRepeatButton.setColorFilter(activeAccent)
                fs.fullscreenRepeatButton.alpha = 1.0f
            }
            TracklistContract.REPEAT_MODE_ALL -> {
                binding.repeatButton.setImageResource(R.drawable.repeat_24px)
                binding.repeatButton.setColorFilter(activeAccent)
                binding.repeatButton.alpha = 1.0f
                fs.fullscreenRepeatButton.setImageResource(R.drawable.repeat_24px)
                fs.fullscreenRepeatButton.setColorFilter(activeAccent)
                fs.fullscreenRepeatButton.alpha = 1.0f
            }
            else -> {
                binding.repeatButton.setImageResource(R.drawable.repeat_24px)
                binding.repeatButton.setColorFilter(inactiveControl)
                binding.repeatButton.alpha = 0.5f
                fs.fullscreenRepeatButton.setImageResource(R.drawable.repeat_24px)
                fs.fullscreenRepeatButton.setColorFilter(inactiveControl)
                fs.fullscreenRepeatButton.alpha = 0.5f
            }
        }
    }

    private fun updatePlaybackState(state: GTRadioPlaybackState) {
        val fs = binding.fullscreenPlayer
        if (state.isPlaying) {
            binding.playPauseButton.setImageResource(R.drawable.pause_24px)
            fs.fullscreenPlayPauseButton.setImageResource(R.drawable.pause_24px)
            startTicker()
        } else {
            binding.playPauseButton.setImageResource(R.drawable.play_arrow_24px)
            fs.fullscreenPlayPauseButton.setImageResource(R.drawable.play_arrow_24px)
            stopTicker()
        }
        fs.fullscreenVisualizer.setPlaybackActive(isFullscreenPlayerOpen && state.isPlaying)

        updateTransportRowMode(state)
        updateDurationAndPosition()
    }

    private fun formatDurationMs(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L) / 1000).toInt()
        val min = totalSec / 60
        val sec = totalSec % 60
        return String.format(Locale.ROOT, "%d:%02d", min, sec)
    }

    private inner class TracklistAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long {
            return currentItems[position].mediaId.hashCode().toLong()
        }

        fun submitItems(newItems: List<MediaItem>) {
            val oldItems = ArrayList(currentItems)
            val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldItems.size
                override fun getNewListSize(): Int = newItems.size
                override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                    oldItems[oldPos].mediaId == newItems[newPos].mediaId
                override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean {
                    val o = oldItems[oldPos].mediaMetadata
                    val n = newItems[newPos].mediaMetadata
                    return o.title == n.title &&
                        o.subtitle == n.subtitle &&
                        o.artworkUri == n.artworkUri &&
                        o.extras?.getInt(TracklistContract.EXTRA_TRACK_COUNT, -1) ==
                        n.extras?.getInt(TracklistContract.EXTRA_TRACK_COUNT, -1) &&
                        o.extras?.getInt(TracklistContract.EXTRA_EPISODE_COUNT, -1) ==
                        n.extras?.getInt(TracklistContract.EXTRA_EPISODE_COUNT, -1)
                }
            })
            currentItems.clear()
            currentItems.addAll(newItems)
            diff.dispatchUpdatesTo(this)
        }

        override fun getItemViewType(position: Int): Int {
            val itemType = currentItems[position].mediaMetadata.extras?.getString(TracklistContract.EXTRA_ITEM_TYPE)
            return when (itemType) {
                TracklistContract.ITEM_TYPE_TALK_DIVIDER -> VIEW_TYPE_TALK_DIVIDER
                TracklistContract.ITEM_TYPE_TALK_SHOW -> VIEW_TYPE_TALK_SHOW
                TracklistContract.ITEM_TYPE_TALK_EPISODE -> VIEW_TYPE_TALK_EPISODE
                else -> VIEW_TYPE_DEFAULT
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                VIEW_TYPE_TALK_DIVIDER -> TalkDividerViewHolder(
                    ItemTracklistTalkDividerBinding.inflate(inflater, parent, false)
                )
                VIEW_TYPE_TALK_SHOW -> TalkShowViewHolder(
                    ItemTracklistTalkShowBinding.inflate(inflater, parent, false)
                )
                VIEW_TYPE_TALK_EPISODE -> TalkEpisodeViewHolder(
                    ItemTracklistTalkEpisodeBinding.inflate(inflater, parent, false)
                )
                else -> TracklistViewHolder(
                    ItemTracklistRowBinding.inflate(inflater, parent, false)
                )
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = currentItems[position]
            val meta = item.mediaMetadata
            val tokens = skinTokens

            when (holder) {
                is TalkDividerViewHolder -> {
                    val accent = tokens?.accentColor ?: ContextCompat.getColor(this@TracklistActivity, R.color.yellow_500)
                    val dividerColor = tokens?.dividerColor ?: Color.parseColor("#33888888")
                    holder.binding.talkDividerLabel.text = meta.title ?: "TALK RADIO"
                    holder.binding.talkDividerLabel.setTextColor(accent)
                    holder.binding.talkDividerLineLeft.setBackgroundColor(dividerColor)
                    holder.binding.talkDividerLineRight.setBackgroundColor(dividerColor)
                }

                is TalkShowViewHolder -> {
                    val extras = meta.extras
                    val host = extras?.getString(TracklistContract.EXTRA_SHOW_HOST) ?: ""
                    val epCount = extras?.getInt(TracklistContract.EXTRA_EPISODE_COUNT, 0) ?: 0
                    val totalSec = extras?.getInt(TracklistContract.EXTRA_TOTAL_DURATION_SEC, 0) ?: 0
                    val stationLabel = extras?.getString(TracklistContract.EXTRA_STATION_LABEL) ?: ""
                    val seriesTitle = extras?.getString("series_title") ?: currentGroupName ?: ""
                    val showDesc = extras?.getString(TracklistContract.EXTRA_SHOW_DESCRIPTION) ?: ""

                    val isPodcastShow = extras?.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false) == true ||
                        item.mediaId.startsWith(TracklistContract.PODCAST_SHOW_PREFIX)
                    holder.binding.rowShowTitle.text = meta.title
                    holder.binding.rowShowMeta.text = TracklistContract.formatTalkShowMetaLine(
                        host = host,
                        stationLabel = stationLabel,
                        isPodcastShow = isPodcastShow,
                        episodeCount = epCount,
                        formattedDuration = formatDurationMs(totalSec * 1000L)
                    )
                    holder.binding.rowShowDescription.text = showDesc
                    holder.binding.rowShowDescription.visibility = if (showDesc.isBlank()) View.GONE else View.VISIBLE

                    if (tokens != null) {
                        val density = resources.displayMetrics.density
                        holder.binding.cardView.setCardBackgroundColor(tokens.cardSurface)
                        holder.binding.cardView.radius = tokens.cardCornerRadiusDp * density
                        holder.binding.cardView.strokeWidth = tokens.cardStrokeWidthDp.dpToPx()
                        holder.binding.cardView.strokeColor = tokens.cardStroke
                        holder.binding.rowShowTitle.setTextColor(tokens.textPrimary)
                        holder.binding.rowShowMeta.setTextColor(tokens.accentColor)
                        holder.binding.rowShowDescription.setTextColor(tokens.textSecondary)
                    } else {
                        holder.binding.cardView.strokeWidth = 0
                    }

                    val iconKey = item.mediaId
                    holder.binding.rowShowIcon.tag = iconKey
                    val dynamicEnabled = DynamicThemeManager.isDynamicThemeEnabled(this@TracklistActivity)
                    val themeIconUri = if (dynamicEnabled) {
                        DynamicThemeManager.resolveCachedStationIconUriForSeries(
                            this@TracklistActivity,
                            seriesTitle,
                            stationLabel
                        )
                    } else {
                        null
                    }
                    val cachedIconUri = themeIconUri
                        ?: meta.artworkUri
                        ?: DynamicThemeManager.resolveCachedStationIconUriForSeries(
                            this@TracklistActivity,
                            seriesTitle,
                            stationLabel
                        )
                    val memBmp = DynamicThemeManager.getCachedBitmap(cachedIconUri, 256)
                    if (memBmp != null) {
                        ImageViewCompat.setImageTintList(holder.binding.rowShowIcon, null)
                        holder.binding.rowShowIcon.setImageBitmap(memBmp)
                        holder.binding.rowShowIcon.setBackgroundColor(
                            if (tokens?.isDayMode == true) Color.parseColor("#1E293B") else Color.TRANSPARENT
                        )
                    } else {
                        holder.binding.rowShowIcon.setImageResource(R.drawable.outline_radio_24)
                        holder.binding.rowShowIcon.setBackgroundColor(Color.TRANSPARENT)
                        tokens?.let {
                            ImageViewCompat.setImageTintList(holder.binding.rowShowIcon, ColorStateList.valueOf(it.iconTint))
                        }
                        if (cachedIconUri != null || !DynamicThemeManager.isThemeScanWarm()) {
                            lifecycleScope.launch(Dispatchers.IO) {
                                val resolvedUri = cachedIconUri ?: run {
                                    val ioTheme = if (dynamicEnabled) {
                                        DynamicThemeManager.resolveStationIconUriForSeries(
                                            this@TracklistActivity,
                                            seriesTitle,
                                            stationLabel
                                        )
                                    } else null
                                    ioTheme ?: DynamicThemeManager.resolveStationIconUriForSeries(
                                        this@TracklistActivity,
                                        seriesTitle,
                                        stationLabel
                                    )
                                } ?: return@launch
                                val diskBmp = DynamicThemeManager.loadBitmap(this@TracklistActivity, resolvedUri, 256)
                                if (diskBmp != null) {
                                    withContext(Dispatchers.Main.immediate) {
                                        if (holder.binding.rowShowIcon.tag == iconKey) {
                                            ImageViewCompat.setImageTintList(holder.binding.rowShowIcon, null)
                                            holder.binding.rowShowIcon.setImageBitmap(diskBmp)
                                            holder.binding.rowShowIcon.setBackgroundColor(
                                                if (tokens?.isDayMode == true) Color.parseColor("#1E293B") else Color.TRANSPARENT
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    holder.itemView.setOnClickListener {
                        val title = meta.title?.toString()
                        if (item.mediaId.startsWith(TracklistContract.PODCAST_SHOW_PREFIX)) {
                            navigateTo(NavLevel.EPISODES, item.mediaId, title)
                        } else {
                            val showPayload = item.mediaId.removePrefix(TracklistContract.TALK_SHOW_PREFIX)
                            navigateTo(NavLevel.EPISODES, showPayload, title)
                        }
                    }
                }

                is TalkEpisodeViewHolder -> {
                    val extras = meta.extras
                    val guests = extras?.getString(TracklistContract.EXTRA_EPISODE_GUESTS) ?: ""
                    val durSec = extras?.getInt(TracklistContract.EXTRA_EPISODE_DURATION_SEC, 0) ?: 0
                    val desc = extras?.getString(TracklistContract.EXTRA_SHOW_DESCRIPTION) ?: ""

                    holder.binding.rowEpisodeTitle.text = meta.title
                    holder.binding.rowEpisodeDuration.text = formatDurationMs(durSec * 1000L)
                    val formattedGuests = TracklistContract.formatTalkEpisodeGuestsLine(guests)
                    if (formattedGuests.isNotBlank()) {
                        holder.binding.rowEpisodeGuests.text = formattedGuests
                        holder.binding.rowEpisodeGuests.visibility = View.VISIBLE
                    } else {
                        holder.binding.rowEpisodeGuests.visibility = View.GONE
                    }
                    holder.binding.rowEpisodeDescription.text = desc
                    holder.binding.rowEpisodeDescription.visibility = if (desc.isBlank()) View.GONE else View.VISIBLE

                    val curMediaId = currentNowPlaying.mediaId ?: ""
                    val isPlayingThis = curMediaId.isNotBlank() && curMediaId == item.mediaId
                    val accent = tokens?.accentColor ?: ContextCompat.getColor(this@TracklistActivity, R.color.yellow_500)

                    if (tokens != null) {
                        val density = resources.displayMetrics.density
                        holder.binding.cardView.setCardBackgroundColor(tokens.cardSurface)
                        holder.binding.cardView.radius = tokens.cardCornerRadiusDp * density
                        holder.binding.rowEpisodeTitle.setTextColor(tokens.textPrimary)
                        holder.binding.rowEpisodeGuests.setTextColor(tokens.accentColor)
                        holder.binding.rowEpisodeDescription.setTextColor(tokens.textSecondary)
                        holder.binding.rowEpisodeDuration.setTextColor(tokens.textPrimary)
                        holder.binding.rowEpisodeDuration.background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            setColor(tokens.badgeBg)
                            cornerRadius = 6f * density
                        }
                        ImageViewCompat.setImageTintList(holder.binding.rowEpisodePlayingIndicator, ColorStateList.valueOf(tokens.accentColor))
                    }

                    if (isPlayingThis) {
                        holder.binding.rowEpisodePlayingIndicator.visibility = View.VISIBLE
                        holder.binding.cardView.strokeWidth = 2.dpToPx()
                        holder.binding.cardView.strokeColor = accent
                    } else {
                        holder.binding.rowEpisodePlayingIndicator.visibility = View.GONE
                        if (tokens != null) {
                            holder.binding.cardView.strokeWidth = tokens.cardStrokeWidthDp.dpToPx()
                            holder.binding.cardView.strokeColor = tokens.cardStroke
                        } else {
                            holder.binding.cardView.strokeWidth = 0
                        }
                    }

                    holder.itemView.setOnClickListener {
                        musicServiceConnection.transportControls.playFromMediaId(item.mediaId, null)
                    }
                }

                is TracklistViewHolder -> {
                    holder.binding.rowTitle.text = meta.title
                    holder.binding.rowSubtitle.text = meta.subtitle ?: ""

                    if (tokens != null) {
                        val density = resources.displayMetrics.density
                        holder.binding.cardView.setCardBackgroundColor(tokens.cardSurface)
                        holder.binding.cardView.radius = tokens.cardCornerRadiusDp * density
                        holder.binding.rowTitle.setTextColor(tokens.textPrimary)
                        holder.binding.rowSubtitle.setTextColor(tokens.textSecondary)
                        ImageViewCompat.setImageTintList(holder.binding.rowPlayingIndicator, ColorStateList.valueOf(tokens.accentColor))
                    }

                    when (currentLevel) {
                        NavLevel.SERIES -> {
                            holder.binding.rowIcon.tag = null
                            holder.binding.rowIcon.setImageResource(R.drawable.outline_radio_24)
                            holder.binding.rowIcon.setBackgroundColor(Color.TRANSPARENT)
                            holder.binding.rowPlayingIndicator.visibility = View.GONE
                            if (tokens != null) {
                                holder.binding.cardView.strokeWidth = tokens.cardStrokeWidthDp.dpToPx()
                                holder.binding.cardView.strokeColor = tokens.cardStroke
                            } else {
                                holder.binding.cardView.strokeWidth = 0
                            }
                        }
                        NavLevel.STATIONS -> {
                            holder.binding.rowPlayingIndicator.visibility = View.GONE
                            if (tokens != null) {
                                holder.binding.cardView.strokeWidth = tokens.cardStrokeWidthDp.dpToPx()
                                holder.binding.cardView.strokeColor = tokens.cardStroke
                            } else {
                                holder.binding.cardView.strokeWidth = 0
                            }
                            val stName = meta.title?.toString() ?: ""
                            val seriesName = currentGroupName ?: ""
                            val iconKey = item.mediaId
                            holder.binding.rowIcon.tag = iconKey
                            val dynamicEnabled = DynamicThemeManager.isDynamicThemeEnabled(this@TracklistActivity)
                            val themeIconUri = if (dynamicEnabled) {
                                DynamicThemeManager.resolveCachedStationIconUriForSeries(
                                    this@TracklistActivity,
                                    seriesName,
                                    stName
                                )
                            } else {
                                null
                            }
                            val cachedIconUri = themeIconUri
                                ?: meta.artworkUri
                                ?: DynamicThemeManager.resolveCachedStationIconUriForSeries(
                                    this@TracklistActivity,
                                    seriesName,
                                    stName
                                )
                            val memBmp = DynamicThemeManager.getCachedBitmap(cachedIconUri, 256)
                            if (memBmp != null) {
                                ImageViewCompat.setImageTintList(holder.binding.rowIcon, null)
                                holder.binding.rowIcon.setImageBitmap(memBmp)
                            } else {
                                holder.binding.rowIcon.setImageResource(R.drawable.outline_radio_24)
                                if (cachedIconUri != null || !DynamicThemeManager.isThemeScanWarm()) {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val resolvedUri = cachedIconUri ?: run {
                                            val ioTheme = if (dynamicEnabled) {
                                                DynamicThemeManager.resolveStationIconUriForSeries(
                                                    this@TracklistActivity,
                                                    seriesName,
                                                    stName
                                                )
                                            } else null
                                            ioTheme ?: DynamicThemeManager.resolveStationIconUriForSeries(
                                                this@TracklistActivity,
                                                seriesName,
                                                stName
                                            )
                                        } ?: return@launch
                                        val diskBmp = DynamicThemeManager.loadBitmap(this@TracklistActivity, resolvedUri, 256)
                                        if (diskBmp != null) {
                                            withContext(Dispatchers.Main.immediate) {
                                                if (holder.binding.rowIcon.tag == iconKey) {
                                                    ImageViewCompat.setImageTintList(holder.binding.rowIcon, null)
                                                    holder.binding.rowIcon.setImageBitmap(diskBmp)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        NavLevel.SONGS, NavLevel.EPISODES -> {
                            val curMediaId = currentNowPlaying.mediaId ?: ""
                            val isPlayingThis = curMediaId.isNotBlank() && curMediaId == item.mediaId
                            if (isPlayingThis) {
                                holder.binding.rowPlayingIndicator.visibility = View.VISIBLE
                                holder.binding.cardView.strokeWidth = 2.dpToPx()
                                holder.binding.cardView.strokeColor = tokens?.accentColor ?: ContextCompat.getColor(this@TracklistActivity, R.color.yellow_500)
                            } else {
                                holder.binding.rowPlayingIndicator.visibility = View.GONE
                                if (tokens != null) {
                                    holder.binding.cardView.strokeWidth = tokens.cardStrokeWidthDp.dpToPx()
                                    holder.binding.cardView.strokeColor = tokens.cardStroke
                                } else {
                                    holder.binding.cardView.strokeWidth = 0
                                }
                            }

                            val artist = meta.extras?.getString(TracklistContract.EXTRA_TRACK_ARTIST)
                                ?: meta.subtitle?.toString() ?: ""
                            val title = meta.extras?.getString(TracklistContract.EXTRA_TRACK_TITLE)
                                ?: meta.title?.toString() ?: ""
                            val skipArt = meta.extras?.getBoolean(TracklistContract.EXTRA_SKIP_ALBUM_ART, false) == true ||
                                AlbumArtDownloader.shouldSkip(artist, title)
                            val key = "$artist - $title"
                            holder.binding.rowIcon.tag = key

                            val memArt = if (skipArt) null else AlbumArtDownloader.getMemoryCachedAlbumArt(artist, title)
                            if (memArt != null) {
                                holder.binding.rowIcon.setImageBitmap(memArt)
                            } else {
                                holder.binding.rowIcon.setImageResource(R.drawable.music_note_24px)
                                if (!skipArt) {
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val diskArt = AlbumArtDownloader.getCachedAlbumArt(this@TracklistActivity, artist, title)
                                        if (diskArt != null) {
                                            withContext(Dispatchers.Main.immediate) {
                                                if (holder.binding.rowIcon.tag == key) {
                                                    holder.binding.rowIcon.setImageBitmap(diskArt)
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    holder.itemView.setOnClickListener {
                        when (currentLevel) {
                            NavLevel.SERIES -> {
                                val groupId = item.mediaId.removePrefix(TracklistContract.GROUP_PREFIX)
                                val name = meta.title?.toString()
                                navigateTo(NavLevel.STATIONS, groupId, name)
                            }
                            NavLevel.STATIONS -> {
                                val stationId = item.mediaId.removePrefix(TracklistContract.STATION_PREFIX)
                                val name = meta.title?.toString()
                                navigateTo(NavLevel.SONGS, stationId, name)
                            }
                            NavLevel.SONGS, NavLevel.EPISODES -> {
                                musicServiceConnection.transportControls.playFromMediaId(item.mediaId, null)
                            }
                        }
                    }
                }
            }
        }

        override fun getItemCount(): Int = currentItems.size
    }

    private class TracklistViewHolder(val binding: ItemTracklistRowBinding) :
        RecyclerView.ViewHolder(binding.root)

    private class TalkDividerViewHolder(val binding: ItemTracklistTalkDividerBinding) :
        RecyclerView.ViewHolder(binding.root)

    private class TalkShowViewHolder(val binding: ItemTracklistTalkShowBinding) :
        RecyclerView.ViewHolder(binding.root)

    private class TalkEpisodeViewHolder(val binding: ItemTracklistTalkEpisodeBinding) :
        RecyclerView.ViewHolder(binding.root)

    companion object {
        private const val KEY_FULLSCREEN_OPEN = "fullscreen_player_open"
        private const val VIEW_TYPE_DEFAULT = 0
        private const val VIEW_TYPE_TALK_DIVIDER = 1
        private const val VIEW_TYPE_TALK_SHOW = 2
        private const val VIEW_TYPE_TALK_EPISODE = 3
    }
}
