package com.sc.gtradio.skins

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.WindowCompat
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import androidx.media3.common.MediaItem
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.sc.gtradio.R
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.databinding.ItemHeadUnitPresetBinding
import com.sc.gtradio.databinding.PageModernHeadUnitControlsBinding
import com.sc.gtradio.databinding.PageModernHeadUnitDeckBinding
import com.sc.gtradio.databinding.SkinModernHeadUnitBinding
import com.sc.gtradio.media.BroadcastAtmosphereClock
import com.sc.gtradio.media.TimeOfDayBucket
import com.sc.gtradio.media.WeatherState
import com.sc.gtradio.media.core.RadioHardwareTelemetry
import com.sc.gtradio.media.core.StationInfoRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class ModernHeadUnitSkinController : BuiltInSkinController {

    private var binding: SkinModernHeadUnitBinding? = null
    private var deckBinding: PageModernHeadUnitDeckBinding? = null
    private var controlsBinding: PageModernHeadUnitControlsBinding? = null
    private var hostWindow: android.view.Window? = null

    private var appContext: Context? = null
    private var callbacks: BuiltInSkinCallbacks? = null
    private var scope: CoroutineScope? = null
    private var clockJob: Job? = null
    private var volumeObserver: ContentObserver? = null
    private var audioRouteMonitor: AudioOutputRouteMonitor? = null
    private var prefs: SharedPreferences? = null

    private var stations: List<MediaItem> = emptyList()
    private val stationIconCache = HashMap<String, Bitmap?>()
    private var presetAdapter: PresetDockAdapter? = null
    private val skinChipViews = LinkedHashMap<BuiltInSkin, TextView>()

    private var currentTokens: SkinStyleTokens = SkinStyleTokens.MODERN_HEAD_UNIT_TOKENS
    private var lastTelemetry: RadioHardwareTelemetry = RadioHardwareTelemetry()
    private var lastAudioRoute: AudioRouteState = AudioRouteState(AudioRouteType.SPEAKER, "Phone Speaker")
    private var lastIsPlaying: Boolean = false
    private var lastActiveStationId: String? = null
    private var lastActiveStationName: String? = null
    private var lastTrackTitle: String? = null
    private var lastTrackArtist: String? = null
    private var lastArtwork: Bitmap? = null
    private var lastIsSongOrShow: Boolean = false
    private var lastSeriesTitle: String = ""
    private var lastScrolledStationId: String? = null
    private var currentPageIndex: Int = 0
    private var isSyncingControls: Boolean = false
    private var isLandscapeLayout: Boolean = false

    private var basePadH: Int = 0
    private var basePadTop: Int = 0
    private var basePadBottom: Int = 0

    private val pageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            currentPageIndex = position
            updatePageIndicator(position)
            if (position == 1) {
                appContext?.let { syncQuickControlsState(it) }
            }
        }
    }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val ctx = appContext ?: return@OnSharedPreferenceChangeListener
        when (key) {
            PREF_CAR_EQ, PREF_LOUDNESS -> {
                renderDspBadges(ctx)
                syncQuickControlsState(ctx)
            }
            ctx.getString(R.string.ads_enabled_preference_key) -> {
                syncQuickControlsState(ctx)
            }
            BroadcastAtmosphereClock.PREF_KEY_ATMOSPHERIC_CYCLE -> {
                renderClockAndWeather(ctx)
                syncQuickControlsState(ctx)
            }
            SkinStyleTokens.PREF_KEY_DAY_MODE -> {
                applyThemeTokens(ctx)
                syncQuickControlsState(ctx)
            }
            BuiltInSkin.PREF_KEY -> {
                syncQuickControlsState(ctx)
            }
        }
    }

    override fun attach(container: ViewGroup, seriesTitle: String, callbacks: BuiltInSkinCallbacks) {
        detach()
        val ctx = container.context.applicationContext
        appContext = ctx
        this.callbacks = callbacks
        hostWindow = findHostActivity(container.context)?.window
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = newScope

        val inflater = LayoutInflater.from(container.context)
        val b = SkinModernHeadUnitBinding.inflate(inflater, container, false)
        val deck = PageModernHeadUnitDeckBinding.inflate(inflater, b.skinDeckPager, false).apply {
            root.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val controls = PageModernHeadUnitControlsBinding.inflate(inflater, b.skinDeckPager, false).apply {
            root.layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        binding = b
        deckBinding = deck
        controlsBinding = controls
        container.removeAllViews()
        container.addView(b.root)

        basePadH = b.skinRoot.paddingLeft
        basePadTop = b.skinRoot.paddingTop
        basePadBottom = b.skinRoot.paddingBottom

        lastSeriesTitle = seriesTitle
        b.skinSeriesTitle.text = seriesTitle.ifBlank { ctx.getString(R.string.app_name) }
        b.skinHeaderSubtitle.text = "RADIO"

        deck.skinTrackTitle.isSelected = true
        deck.skinTrackSubtitle.isSelected = true
        deck.skinClockGenre.isSelected = true
        deck.skinClockDjHost.isSelected = true
        deck.skinWeatherHeader.isSelected = true
        deck.skinAudioRouteText.isSelected = true
        deck.skinSegmentBadge.visibility = View.GONE

        b.skinBackButton.setOnClickListener { callbacks.onBackClicked() }
        b.skinTracklistButton.setOnClickListener { callbacks.onTracklistClicked() }
        b.skinPageDot0Wrap.setOnClickListener { b.skinDeckPager.setCurrentItem(0, true) }
        b.skinPageDot1Wrap.setOnClickListener { b.skinDeckPager.setCurrentItem(1, true) }

        deck.skinPrevButton.setOnClickListener { callbacks.onPrevClicked() }
        deck.skinPowerButton.setOnClickListener { callbacks.onPowerToggleClicked() }
        deck.skinNextButton.setOnClickListener { callbacks.onNextClicked() }

        // Setup 2-Page Horizontal Swipe ViewPager2 (Deck ⇄ Quick Controls)
        b.skinDeckPager.adapter = DeckPagerAdapter(deck.root, controls.root)
        b.skinDeckPager.offscreenPageLimit = 1
        b.skinDeckPager.setPageTransformer { page, position ->
            val absPos = abs(position).coerceIn(0f, 1f)
            val scale = 1f - (0.03f * absPos)
            page.scaleX = scale
            page.scaleY = scale
            page.alpha = 1f - (0.15f * absPos)
        }
        b.skinDeckPager.registerOnPageChangeCallback(pageChangeCallback)
        currentPageIndex = 0

        val adapter = PresetDockAdapter { item ->
            callbacks.onStationSelected(item)
        }
        presetAdapter = adapter
        deck.skinStationDock.layoutManager = LinearLayoutManager(container.context, LinearLayoutManager.HORIZONTAL, false)
        deck.skinStationDock.adapter = adapter
        deck.skinStationDock.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        rv.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        rv.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                return false
            }
        })

        isLandscapeLayout = container.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscapeLayout) {
            val density = container.resources.displayMetrics.density
            controls.qcScrollRoot.updatePadding(
                top = (46 * density).roundToInt(),
                bottom = (8 * density).roundToInt()
            )
        }

        val sharedPrefs = PreferenceManager.getDefaultSharedPreferences(ctx)
        prefs = sharedPrefs
        sharedPrefs.registerOnSharedPreferenceChangeListener(prefListener)

        setupQuickControls(ctx, controls, sharedPrefs)
        setupVolumeBar(ctx, deck)
        applyThemeTokens(ctx)
        startClockTicker(ctx, newScope)

        audioRouteMonitor = AudioOutputRouteMonitor(ctx) { state ->
            lastAudioRoute = state
            renderAudioRoute(state)
        }.also { it.start() }

        renderDspBadges(ctx)
        renderClockAndWeather(ctx)
        renderTelemetry(lastTelemetry)
        syncQuickControlsState(ctx)
    }

    override fun applyInsets(left: Int, top: Int, right: Int, bottom: Int) {
        val b = binding ?: return
        b.skinRoot.updatePadding(
            left = basePadH + left,
            top = basePadTop + top,
            right = basePadH + right,
            bottom = basePadBottom + bottom
        )
    }

    override fun updateStations(stations: List<MediaItem>) {
        this.stations = stations
        presetAdapter?.submitStations(stations, lastActiveStationId, lastIsPlaying)
        refreshHeroArtwork()
        val ctx = appContext ?: return
        val activeScope = scope ?: return
        val missing = stations.filter { !stationIconCache.containsKey(it.mediaId) }
        if (missing.isNotEmpty()) {
            activeScope.launch(Dispatchers.IO) {
                for (item in missing) {
                    val stationTitle = item.mediaMetadata.title?.toString() ?: ""
                    val themeUri = if (DynamicThemeManager.isDynamicThemeEnabled(ctx)) {
                        DynamicThemeManager.resolveStationIconUriForSeries(ctx, lastSeriesTitle, stationTitle)
                    } else {
                        null
                    }
                    val uri = themeUri
                        ?: item.mediaMetadata.artworkUri
                        ?: DynamicThemeManager.resolveStationIconUriForSeries(ctx, lastSeriesTitle, stationTitle)
                    val bmp = uri?.let {
                        DynamicThemeManager.getCachedBitmap(it, 256)
                            ?: DynamicThemeManager.loadBitmap(ctx, it, 256)
                    }
                    stationIconCache[item.mediaId] = bmp
                }
                withContext(Dispatchers.Main.immediate) {
                    if (binding != null) {
                        presetAdapter?.notifyDataSetChanged()
                        refreshHeroArtwork()
                    }
                }
            }
        }
    }

    override fun updatePlayback(
        isPlaying: Boolean,
        activeStationId: String?,
        activeStationName: String?,
        title: String?,
        artist: String?,
        album: String?,
        artwork: Bitmap?,
        isSongOrShow: Boolean
    ) {
        val deck = deckBinding ?: return
        val ctx = appContext ?: return
        lastIsPlaying = isPlaying
        lastActiveStationId = activeStationId
        if (isPlaying) {
            lastTrackTitle = title
            lastTrackArtist = artist
            lastArtwork = artwork
            lastIsSongOrShow = isSongOrShow
        } else {
            // Clear any stale cover art / track metadata when idle or returning from Tracklist Mode
            lastTrackTitle = null
            lastTrackArtist = null
            lastArtwork = null
            lastIsSongOrShow = false
        }

        deck.skinVisualizer.setPlaybackActive(isPlaying)
        applyPowerButtonStyle(deck, isPlaying)

        val resolvedStationName = activeStationName?.takeIf { it.isNotBlank() }
            ?: stations.find { it.mediaId == activeStationId }?.mediaMetadata?.title?.toString()
            ?: if (isPlaying) "ON AIR" else "SELECT STATION"
        lastActiveStationName = if (isPlaying) {
            activeStationName?.takeIf { it.isNotBlank() }
                ?: stations.find { it.mediaId == activeStationId }?.mediaMetadata?.title?.toString()
        } else {
            null
        }
        setTextIfChanged(deck.skinStationName, resolvedStationName.uppercase(Locale.ROOT))

        if (isPlaying && !title.isNullOrBlank()) {
            setMarqueeTextIfChanged(deck.skinTrackTitle, title)
            val sub = buildString {
                if (!artist.isNullOrBlank()) append(artist)
                if (!album.isNullOrBlank() && !album.equals(artist, ignoreCase = true)) {
                    if (isNotEmpty()) append(" • ")
                    append(album)
                }
            }
            setMarqueeTextIfChanged(deck.skinTrackSubtitle, sub)
            deck.skinTrackSubtitle.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
        } else if (isPlaying) {
            setMarqueeTextIfChanged(deck.skinTrackTitle, resolvedStationName)
            setMarqueeTextIfChanged(deck.skinTrackSubtitle, "")
            deck.skinTrackSubtitle.visibility = View.GONE
        } else {
            setMarqueeTextIfChanged(deck.skinTrackTitle, ctx.getString(R.string.nothing_playing))
            setMarqueeTextIfChanged(deck.skinTrackSubtitle, "")
            deck.skinTrackSubtitle.visibility = View.GONE
        }

        refreshHeroArtwork()

        presetAdapter?.submitStations(stations, activeStationId, isPlaying)
        if (isPlaying && !activeStationId.isNullOrBlank() && activeStationId != lastScrolledStationId) {
            val idx = stations.indexOfFirst { it.mediaId == activeStationId }
            if (idx >= 0) {
                lastScrolledStationId = activeStationId
                deck.skinStationDock.smoothScrollToPosition(idx)
            }
        }

        renderTelemetry(lastTelemetry)
        renderClockAndWeather(ctx)
    }

    override fun updateTelemetry(telemetry: RadioHardwareTelemetry) {
        val eraChanged = lastTelemetry.era != telemetry.era
        val weatherChanged = lastTelemetry.plannedWeatherState != telemetry.plannedWeatherState
        val stationOrTalkChanged = lastTelemetry.activeStationId != telemetry.activeStationId ||
            lastTelemetry.isTalkStation != telemetry.isTalkStation
        lastTelemetry = telemetry
        val ctx = appContext ?: return
        renderTelemetry(telemetry)
        if (eraChanged || weatherChanged || stationOrTalkChanged) {
            renderClockAndWeather(ctx)
        }
    }

    override fun detach() {
        clockJob?.cancel()
        clockJob = null
        audioRouteMonitor?.stop()
        audioRouteMonitor = null
        prefs?.unregisterOnSharedPreferenceChangeListener(prefListener)
        prefs = null
        volumeObserver?.let { obs ->
            try {
                appContext?.contentResolver?.unregisterContentObserver(obs)
            } catch (_: Exception) {}
        }
        volumeObserver = null
        binding?.skinDeckPager?.unregisterOnPageChangeCallback(pageChangeCallback)
        scope?.cancel()
        scope = null
        deckBinding?.skinVisualizer?.setPlaybackActive(false)
        deckBinding = null
        controlsBinding = null
        binding = null
        skinChipViews.clear()
        hostWindow = null
        callbacks = null
        appContext = null
        presetAdapter = null
    }

    private fun refreshHeroArtwork() {
        val deck = deckBinding ?: return
        val ctx = appContext
        val density = deck.skinArtwork.resources.displayMetrics.density
        val logoStationId = lastActiveStationId?.takeIf { id -> stations.any { it.mediaId == id } }
            ?: lastTelemetry.activeStationId?.takeIf { id -> stations.any { it.mediaId == id } }
            ?: stations.firstOrNull()?.mediaId
        val albumArtEnabled = ctx?.let {
            PreferenceManager.getDefaultSharedPreferences(it).getBoolean("download_album_art_enabled", true)
        } ?: true
        val stationItem = logoStationId?.let { id -> stations.find { it.mediaId == id } }
        val stationLogoBmp = logoStationId?.let { id ->
            stationIconCache[id]
                ?: stationItem?.mediaMetadata?.artworkUri?.let { u -> DynamicThemeManager.getCachedBitmap(u, 256) }
        }

        val rawArt = lastArtwork
        val isNeutralPlaceholderSize = rawArt != null && rawArt.width == 96 && rawArt.height == 96
        val isRealSquareAlbumCover = lastIsPlaying &&
            lastIsSongOrShow &&
            albumArtEnabled &&
            rawArt != null &&
            !isNeutralPlaceholderSize &&
            abs(rawArt.width - rawArt.height) <= (minOf(rawArt.width, rawArt.height) * 0.15f)

        val displayBmp: Bitmap?
        val showingStationLogo: Boolean
        if (isRealSquareAlbumCover) {
            displayBmp = rawArt
            showingStationLogo = false
        } else if (stationLogoBmp != null) {
            displayBmp = stationLogoBmp
            showingStationLogo = true
        } else if (lastIsPlaying && rawArt != null && !isNeutralPlaceholderSize) {
            displayBmp = rawArt
            showingStationLogo = true
        } else {
            displayBmp = null
            showingStationLogo = true
        }

        if (showingStationLogo) {
            val logoPad = (9f * density).roundToInt()
            deck.skinArtwork.scaleType = ImageView.ScaleType.FIT_CENTER
            deck.skinArtwork.setPadding(logoPad, logoPad, logoPad, logoPad)
            deck.skinArtwork.setBackgroundColor(
                if (currentTokens.isDayMode && displayBmp != null) Color.parseColor("#1E293B") else currentTokens.windowBg
            )
        } else {
            deck.skinArtwork.scaleType = ImageView.ScaleType.CENTER_CROP
            deck.skinArtwork.setPadding(0, 0, 0, 0)
            deck.skinArtwork.setBackgroundColor(Color.TRANSPARENT)
        }

        if (displayBmp != null) {
            ImageViewCompat.setImageTintList(deck.skinArtwork, null)
            deck.skinArtwork.setImageBitmap(displayBmp)
        } else {
            deck.skinArtwork.setImageResource(R.drawable.outline_radio_24)
            ImageViewCompat.setImageTintList(deck.skinArtwork, ColorStateList.valueOf(currentTokens.textSecondary))
        }
    }

    private fun setupVolumeBar(ctx: Context, deck: PageModernHeadUnitDeckBinding) {
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        deck.skinVolumeBar.continuousMode = true

        fun syncBars() {
            val curDeck = deckBinding ?: return
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            curDeck.skinVolumeBar.currentBars =
                ((curVol.toFloat() / maxVol.toFloat()) * curDeck.skinVolumeBar.maxBars).roundToInt()
        }
        syncBars()

        deck.skinVolumeBar.onVolumeBarsChanged = { bars, maxBars ->
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val targetVol = ((bars.toFloat() / maxBars.toFloat()) * maxVol).roundToInt().coerceIn(0, maxVol)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
        }

        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                syncBars()
            }
        }
        ctx.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, obs)
        volumeObserver = obs
    }

    private fun setupQuickControls(
        ctx: Context,
        controls: PageModernHeadUnitControlsBinding,
        sharedPrefs: SharedPreferences
    ) {
        controls.qcNightBtn.setOnClickListener {
            if (SkinStyleTokens.isDayMode(ctx)) {
                sharedPrefs.edit().putBoolean(SkinStyleTokens.PREF_KEY_DAY_MODE, false).apply()
            }
        }
        controls.qcDayBtn.setOnClickListener {
            if (!SkinStyleTokens.isDayMode(ctx)) {
                sharedPrefs.edit().putBoolean(SkinStyleTokens.PREF_KEY_DAY_MODE, true).apply()
            }
        }

        controls.qcEqSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingControls) {
                sharedPrefs.edit().putBoolean(PREF_CAR_EQ, isChecked).apply()
            }
        }
        controls.qcNormSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingControls) {
                sharedPrefs.edit().putBoolean(PREF_LOUDNESS, isChecked).apply()
            }
        }
        val adsKey = ctx.getString(R.string.ads_enabled_preference_key)
        controls.qcAdsSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingControls) {
                sharedPrefs.edit().putBoolean(adsKey, isChecked).apply()
            }
        }
        controls.qcAtmosSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingControls) {
                sharedPrefs.edit().putBoolean(BroadcastAtmosphereClock.PREF_KEY_ATMOSPHERIC_CYCLE, isChecked).apply()
            }
        }

        controls.qcSkinChipsContainer.removeAllViews()
        skinChipViews.clear()
        val density = ctx.resources.displayMetrics.density
        val entries = BuiltInSkin.entries
        entries.forEachIndexed { idx, skin ->
            val chip = TextView(controls.root.context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    (36 * density).roundToInt(),
                    1f
                ).apply {
                    if (idx < entries.size - 1) {
                        marginEnd = (8 * density).roundToInt()
                    }
                }
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                text = skin.displayName
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding((10 * density).roundToInt(), 0, (10 * density).roundToInt(), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (BuiltInSkin.fromPrefs(ctx) != skin) {
                        sharedPrefs.edit().putString(BuiltInSkin.PREF_KEY, skin.prefValue).apply()
                    }
                }
            }
            skinChipViews[skin] = chip
            controls.qcSkinChipsContainer.addView(chip)
        }
    }

    private fun syncQuickControlsState(ctx: Context) {
        val controls = controlsBinding ?: return
        val sharedPrefs = prefs ?: PreferenceManager.getDefaultSharedPreferences(ctx)
        isSyncingControls = true
        try {
            controls.qcEqSwitch.isChecked = sharedPrefs.getBoolean(PREF_CAR_EQ, false)
            controls.qcNormSwitch.isChecked = sharedPrefs.getBoolean(PREF_LOUDNESS, true)
            val adsKey = ctx.getString(R.string.ads_enabled_preference_key)
            controls.qcAdsSwitch.isChecked = sharedPrefs.getBoolean(adsKey, true)
            controls.qcAtmosSwitch.isChecked = sharedPrefs.getBoolean(
                BroadcastAtmosphereClock.PREF_KEY_ATMOSPHERIC_CYCLE,
                true
            )
        } finally {
            isSyncingControls = false
        }
        styleQuickControlsSelection(ctx)
    }

    private fun applyThemeTokens(ctx: Context) {
        val b = binding ?: return
        val deck = deckBinding ?: return
        val controls = controlsBinding ?: return
        val tokens = SkinStyleTokens.forSkin(BuiltInSkin.MODERN_HEAD_UNIT, SkinStyleTokens.isDayMode(ctx))
            ?: SkinStyleTokens.MODERN_HEAD_UNIT_TOKENS
        currentTokens = tokens

        hostWindow?.let { win ->
            WindowCompat.getInsetsController(win, win.decorView).isAppearanceLightStatusBars = tokens.lightStatusBar
        }

        // Root canvas gradient
        b.skinRoot.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(tokens.canvasBgStart, tokens.canvasBgCenter, tokens.canvasBgEnd)
        )

        // Top Bar
        b.skinHeaderSubtitle.setTextColor(tokens.accentColor)
        b.skinSeriesTitle.setTextColor(tokens.textPrimary)
        val btnBg = makeRoundedDrawable(ctx, tokens.cardSurface, tokens.cardStroke, 12f, 1f)
        val btnBg2 = makeRoundedDrawable(ctx, tokens.cardSurface, tokens.cardStroke, 12f, 1f)
        b.skinBackButton.background = btnBg
        b.skinTracklistButton.background = btnBg2
        ImageViewCompat.setImageTintList(b.skinBackButton, ColorStateList.valueOf(tokens.iconTint))
        ImageViewCompat.setImageTintList(b.skinTracklistButton, ColorStateList.valueOf(tokens.iconTint))
        updatePageIndicator(currentPageIndex)

        // Page 0 Cards & Typography
        deck.skinClockCard.background = makeRoundedDrawable(ctx, tokens.cardSurface, tokens.cardStroke, 14f, 1f)
        deck.skinStatusCard.background = makeRoundedDrawable(ctx, tokens.cardSurface, tokens.cardStroke, 14f, 1f)
        deck.skinHeroCard.background = makeRoundedDrawable(ctx, tokens.cardSurface, tokens.cardStroke, 14f, 1f)
        deck.skinControlsContainer.background = makeRoundedDrawable(ctx, tokens.cardSurface, tokens.cardStroke, 14f, 1f)

        deck.skinClockTime.setTextColor(tokens.textPrimary)
        deck.skinClockBucket.setTextColor(tokens.textSecondary)
        deck.skinClockModeTag.background = makePillDrawable(ctx, tokens.badgeBg, tokens.badgeStroke)
        deck.skinClockModeTag.setTextColor(tokens.accentSecondary)
        deck.skinClockDivider.setBackgroundColor(tokens.dividerColor)
        deck.skinClockGenre.setTextColor(tokens.accentColor)
        deck.skinClockDjHost.setTextColor(tokens.textPrimary)

        deck.skinAudioSpecText.setTextColor(tokens.textSecondary)
        deck.skinWeatherHeader.setTextColor(tokens.textSecondary)
        deck.skinWeatherLabel.setTextColor(tokens.textPrimary)

        deck.skinAudioRouteChip.background = makePillDrawable(ctx, tokens.badgeBg, tokens.badgeStroke)
        renderAudioRoute(lastAudioRoute)

        deck.skinArtwork.setBackgroundColor(tokens.windowBg)
        deck.skinArtwork.strokeColor = ColorStateList.valueOf(tokens.cardStroke)
        refreshHeroArtwork()

        deck.skinStationName.setTextColor(tokens.accentColor)
        deck.skinTrackTitle.setTextColor(tokens.textPrimary)
        deck.skinTrackSubtitle.setTextColor(tokens.textSecondary)

        deck.skinVisualizer.applyThemeColors(
            baselineColor = tokens.visualizerTrackColor,
            barStart = tokens.visualizerBarStart,
            barMid = tokens.visualizerBarMid,
            barEnd = tokens.visualizerBarEnd,
            capColor = tokens.visualizerCapColor,
            glowStart = tokens.visualizerGlowStart,
            glowEnd = tokens.visualizerGlowEnd
        )

        deck.skinPrevButton.background = makeRoundedDrawable(ctx, tokens.surfaceBg, tokens.cardStroke, 12f, 1f)
        deck.skinNextButton.background = makeRoundedDrawable(ctx, tokens.surfaceBg, tokens.cardStroke, 12f, 1f)
        ImageViewCompat.setImageTintList(deck.skinPrevButton, ColorStateList.valueOf(tokens.iconTint))
        ImageViewCompat.setImageTintList(deck.skinNextButton, ColorStateList.valueOf(tokens.iconTint))
        applyPowerButtonStyle(deck, lastIsPlaying)

        ImageViewCompat.setImageTintList(deck.skinVolumeIcon, ColorStateList.valueOf(tokens.textSecondary))
        deck.skinVolumeBar.activeBarColor = tokens.accentColor
        deck.skinVolumeBar.inactiveBarColor = tokens.visualizerTrackColor

        // Page 1 Quick Controls Cards & Switches
        controls.qcSectionTitle.setTextColor(tokens.accentColor)
        listOf(
            controls.qcDisplayCard,
            controls.qcEqCard,
            controls.qcNormCard,
            controls.qcAdsCard,
            controls.qcAtmosCard,
            controls.qcSkinCard
        ).forEach { card ->
            card.background = makeRoundedDrawable(ctx, tokens.cardSurface, tokens.cardStroke, 14f, 1f)
        }
        listOf(
            controls.qcDisplayLabel,
            controls.qcEqLabel,
            controls.qcNormLabel,
            controls.qcAdsLabel,
            controls.qcAtmosLabel,
            controls.qcSkinLabel
        ).forEach { it.setTextColor(tokens.textPrimary) }
        listOf(
            controls.qcDisplaySub,
            controls.qcEqSub,
            controls.qcNormSub,
            controls.qcAdsSub,
            controls.qcAtmosSub,
            controls.qcSkinSub
        ).forEach { it.setTextColor(tokens.textSecondary) }

        controls.qcDisplaySegmentBg.background = makeRoundedDrawable(ctx, tokens.badgeBg, tokens.badgeStroke, 10f, 1f)
        listOf(controls.qcEqSwitch, controls.qcNormSwitch, controls.qcAdsSwitch, controls.qcAtmosSwitch).forEach { sw ->
            styleSwitch(sw, tokens)
        }
        styleQuickControlsSelection(ctx)

        renderDspBadges(ctx)
        presetAdapter?.updateTokens(tokens)
    }

    private fun styleQuickControlsSelection(ctx: Context) {
        val controls = controlsBinding ?: return
        val tokens = currentTokens
        val isDay = SkinStyleTokens.isDayMode(ctx)
        val activeFill = tokens.accentColor
        val activeText = if (tokens.isDayMode) Color.WHITE else Color.parseColor("#090D14")
        val inactiveText = tokens.textSecondary

        if (!isDay) {
            controls.qcNightBtn.background = makeRoundedDrawable(ctx, activeFill, activeFill, 8f, 0f)
            controls.qcNightBtn.setTextColor(activeText)
            controls.qcDayBtn.background = null
            controls.qcDayBtn.setTextColor(inactiveText)
        } else {
            controls.qcDayBtn.background = makeRoundedDrawable(ctx, activeFill, activeFill, 8f, 0f)
            controls.qcDayBtn.setTextColor(activeText)
            controls.qcNightBtn.background = null
            controls.qcNightBtn.setTextColor(inactiveText)
        }

        val activeSkin = BuiltInSkin.fromPrefs(ctx)
        for ((skin, chip) in skinChipViews) {
            val selected = skin == activeSkin
            if (selected) {
                chip.background = makeRoundedDrawable(ctx, tokens.presetActiveBg, tokens.accentColor, 10f, 1.5f)
                chip.setTextColor(tokens.textPrimary)
            } else {
                chip.background = makeRoundedDrawable(ctx, tokens.presetIdleBg, tokens.presetIdleStroke, 10f, 1f)
                chip.setTextColor(tokens.textSecondary)
            }
        }
    }

    private fun styleSwitch(sw: SwitchCompat, tokens: SkinStyleTokens) {
        val states = arrayOf(
            intArrayOf(android.R.attr.state_checked),
            intArrayOf(-android.R.attr.state_checked)
        )
        sw.thumbTintList = ColorStateList(
            states,
            intArrayOf(tokens.accentColor, tokens.textSecondary)
        )
        val checkedTrack = Color.argb(
            90,
            Color.red(tokens.accentColor),
            Color.green(tokens.accentColor),
            Color.blue(tokens.accentColor)
        )
        sw.trackTintList = ColorStateList(
            states,
            intArrayOf(checkedTrack, tokens.badgeStroke)
        )
    }

    private fun updatePageIndicator(selectedPage: Int) {
        val b = binding ?: return
        val ctx = appContext ?: return
        val tokens = currentTokens
        val density = ctx.resources.displayMetrics.density
        val activeW = (14 * density).roundToInt()
        val idleW = (6 * density).roundToInt()

        b.skinPageDot0.layoutParams = b.skinPageDot0.layoutParams.apply {
            width = if (selectedPage == 0) activeW else idleW
        }
        b.skinPageDot1.layoutParams = b.skinPageDot1.layoutParams.apply {
            width = if (selectedPage == 1) activeW else idleW
        }
        b.skinPageDot0.background = makePillDrawable(
            ctx,
            if (selectedPage == 0) tokens.accentColor else tokens.cardStroke,
            null
        )
        b.skinPageDot1.background = makePillDrawable(
            ctx,
            if (selectedPage == 1) tokens.accentColor else tokens.cardStroke,
            null
        )
    }

    private fun applyPowerButtonStyle(deck: PageModernHeadUnitDeckBinding, isPlaying: Boolean) {
        val ctx = appContext ?: return
        val tokens = currentTokens
        if (isPlaying) {
            deck.skinPowerButton.background = makeOvalDrawable(ctx, tokens.powerOnBg, tokens.accentColor, 2f)
            ImageViewCompat.setImageTintList(deck.skinPowerButton, ColorStateList.valueOf(tokens.accentColor))
        } else {
            deck.skinPowerButton.background = makeOvalDrawable(ctx, tokens.powerOffBg, tokens.powerOffStroke, 1.5f)
            ImageViewCompat.setImageTintList(deck.skinPowerButton, ColorStateList.valueOf(tokens.iconTint))
        }
    }

    private fun renderAudioRoute(route: AudioRouteState) {
        val deck = deckBinding ?: return
        if (route.type == AudioRouteType.WIRED_AUX) {
            deck.skinAudioRouteChip.visibility = View.GONE
            return
        }
        deck.skinAudioRouteChip.visibility = View.VISIBLE
        val tokens = currentTokens
        deck.skinAudioRouteIcon.setImageResource(route.iconRes())
        val iconColor = when (route.type) {
            AudioRouteType.BLUETOOTH -> tokens.accentSecondary
            AudioRouteType.USB, AudioRouteType.WIRED_AUX -> tokens.accentColor
            AudioRouteType.SPEAKER -> tokens.textSecondary
        }
        ImageViewCompat.setImageTintList(deck.skinAudioRouteIcon, ColorStateList.valueOf(iconColor))
        deck.skinAudioRouteText.setTextColor(tokens.textPrimary)
        setMarqueeTextIfChanged(deck.skinAudioRouteText, route.label)
    }

    private fun renderDspBadges(ctx: Context) {
        val deck = deckBinding ?: return
        val sharedPrefs = prefs ?: PreferenceManager.getDefaultSharedPreferences(ctx)
        val eqOn = sharedPrefs.getBoolean(PREF_CAR_EQ, false)
        val normOn = sharedPrefs.getBoolean(PREF_LOUDNESS, true)
        styleHardwareBadge(ctx, deck.skinBadgeFmEq, eqOn)
        styleHardwareBadge(ctx, deck.skinBadgeNorm, normOn)
    }

    private fun styleHardwareBadge(ctx: Context, badge: TextView, active: Boolean) {
        val tokens = currentTokens
        if (active) {
            val fill = Color.argb(
                if (tokens.isDayMode) 36 else 44,
                Color.red(tokens.accentColor),
                Color.green(tokens.accentColor),
                Color.blue(tokens.accentColor)
            )
            badge.background = makePillDrawable(ctx, fill, tokens.accentColor)
            badge.setTextColor(tokens.accentColor)
            badge.alpha = 1.0f
        } else {
            badge.background = makePillDrawable(ctx, tokens.badgeBg, tokens.badgeStroke)
            badge.setTextColor(tokens.textSecondary)
            badge.alpha = 0.58f
        }
    }

    private fun startClockTicker(ctx: Context, activeScope: CoroutineScope) {
        clockJob?.cancel()
        clockJob = activeScope.launch {
            while (isActive) {
                if (binding == null) break
                renderClockAndWeather(ctx)
                delay(1000L)
            }
        }
    }

    private fun setTextIfChanged(tv: TextView, newText: CharSequence) {
        if (tv.text?.toString() != newText.toString()) {
            tv.text = newText
        }
    }

    private fun setMarqueeTextIfChanged(tv: TextView, newText: CharSequence) {
        if (tv.text?.toString() != newText.toString()) {
            tv.text = newText
        }
        if (!tv.isSelected) {
            tv.isSelected = true
        }
    }

    private fun renderClockAndWeather(ctx: Context) {
        val deck = deckBinding ?: return
        val era = lastTelemetry.era
        val clock = BroadcastAtmosphereClock.getClockSnapshot(ctx, era)
        setTextIfChanged(deck.skinClockTime, String.format(Locale.US, "%02d:%02d", clock.hour, clock.minute))
        setTextIfChanged(deck.skinClockModeTag, if (clock.isSimulated) "IN-GAME" else "LOCAL")
        setTextIfChanged(
            deck.skinClockBucket,
            when (clock.bucket) {
                TimeOfDayBucket.MORNING -> "MORNING"
                TimeOfDayBucket.AFTERNOON -> "AFTERNOON"
                TimeOfDayBucket.EVENING -> "EVENING"
                TimeOfDayBucket.NIGHT -> "NIGHT"
                TimeOfDayBucket.GENERAL -> "DAYTIME"
            }
        )

        val isStationActive = lastIsPlaying
        val stationNameForInfo = if (isStationActive) {
            lastActiveStationName?.takeIf { it.isNotBlank() }
                ?: stations.find { it.mediaId == (lastTelemetry.activeStationId ?: lastActiveStationId) }
                    ?.mediaMetadata?.title?.toString()
        } else {
            null
        }
        val liveGenreOverride = lastTelemetry.liveGenre?.takeIf { it.isNotBlank() }
        val liveHostOverride = lastTelemetry.liveHost?.takeIf { it.isNotBlank() }
        val stationInfo = if (liveGenreOverride != null || liveHostOverride != null) {
            com.sc.gtradio.media.core.ResolvedStationInfo(
                genre = liveGenreOverride.orEmpty(),
                djHost = liveHostOverride.orEmpty()
            )
        } else if (!stationNameForInfo.isNullOrBlank()) {
            StationInfoRepository.lookup(
                context = ctx,
                stationName = stationNameForInfo.removeSuffix(" (Episodic)").trim(),
                era = era,
                seriesHint = lastSeriesTitle,
                currentTrackTitle = lastTrackTitle,
                currentTrackArtist = lastTrackArtist,
                timeBucket = clock.bucket,
                isTalkStation = lastTelemetry.isTalkStation,
                stationMediaId = lastTelemetry.activeStationId ?: lastActiveStationId,
                subEraHint = lastTelemetry.activeSubEra
            )
        } else {
            null
        }
        if (stationInfo != null) {
            if (deck.skinClockStationInfo.visibility != View.VISIBLE) {
                deck.skinClockStationInfo.visibility = View.VISIBLE
            }
            setMarqueeTextIfChanged(deck.skinClockGenre, stationInfo.genre)
            if (stationInfo.djHost.isNotBlank()) {
                if (deck.skinClockDjHost.visibility != View.VISIBLE) {
                    deck.skinClockDjHost.visibility = View.VISIBLE
                }
                val rolePrefix = if (lastTelemetry.isTalkStation) "HOST" else "DJ"
                setMarqueeTextIfChanged(deck.skinClockDjHost, "$rolePrefix • ${stationInfo.djHost}")
            } else if (deck.skinClockDjHost.visibility != View.GONE) {
                deck.skinClockDjHost.visibility = View.GONE
            }
        } else {
            if (deck.skinClockStationInfo.visibility != View.GONE) {
                deck.skinClockStationInfo.visibility = View.GONE
            }
        }

        if (era != null) {
            if (deck.skinClockDivider.visibility != View.VISIBLE) {
                deck.skinClockDivider.visibility = View.VISIBLE
            }
            if (deck.skinWeatherRow.visibility != View.VISIBLE) {
                deck.skinWeatherRow.visibility = View.VISIBLE
            }
            val weather = lastTelemetry.plannedWeatherState
                ?: BroadcastAtmosphereClock.getWeather(ctx, era, log = false)
            val isNight = clock.bucket == TimeOfDayBucket.NIGHT
            val displayWeatherHeader = BroadcastAtmosphereClock.formatWeatherHeader(
                context = ctx,
                era = era,
                isLandscape = isLandscapeLayout,
                isSimulated = clock.isSimulated
            )
            setMarqueeTextIfChanged(deck.skinWeatherHeader, displayWeatherHeader)

            val isDayUi = currentTokens.isDayMode
            val (iconRes, label, tintHex) = when (weather) {
                WeatherState.SUN -> if (isNight) {
                    Triple(R.drawable.ic_weather_moon, "Clear", if (isDayUi) "#2563EB" else "#93C5FD")
                } else {
                    Triple(R.drawable.ic_weather_sun_24, "Sunny", if (isDayUi) "#D97706" else "#FBBF24")
                }
                WeatherState.CLOUD -> Triple(R.drawable.ic_weather_cloud_24, "Cloudy", if (isDayUi) "#0284C7" else "#93C5FD")
                WeatherState.FOG -> Triple(R.drawable.ic_weather_fog_24, "Foggy", if (isDayUi) "#475569" else "#93C5FD")
                WeatherState.RAIN -> Triple(R.drawable.ic_weather_rain_24, "Rain", if (isDayUi) "#0284C7" else "#38BDF8")
                WeatherState.STORM -> Triple(R.drawable.ic_weather_storm_24, "Storm", if (isDayUi) "#7C3AED" else "#A78BFA")
                WeatherState.WIND -> Triple(R.drawable.ic_weather_wind_24, "Windy", if (isDayUi) "#0D9488" else "#2DD4BF")
            }
            deck.skinWeatherIcon.setImageResource(iconRes)
            ImageViewCompat.setImageTintList(
                deck.skinWeatherIcon,
                ColorStateList.valueOf(Color.parseColor(tintHex))
            )
            setTextIfChanged(deck.skinWeatherLabel, label)
        } else {
            if (deck.skinClockDivider.visibility != View.GONE) {
                deck.skinClockDivider.visibility = View.GONE
            }
            if (deck.skinWeatherRow.visibility != View.GONE) {
                deck.skinWeatherRow.visibility = View.GONE
            }
        }
    }

    private fun renderTelemetry(telemetry: RadioHardwareTelemetry) {
        val deck = deckBinding ?: return
        val khz = telemetry.sampleRateHz / 1000.0
        val srLabel = if (telemetry.sampleRateHz % 1000 == 0) {
            String.format(Locale.US, "%d kHz", telemetry.sampleRateHz / 1000)
        } else {
            String.format(Locale.US, "%.1f kHz", khz)
        }
        val chLabel = if (telemetry.channelCount <= 1) "MONO" else "STEREO"
        setTextIfChanged(deck.skinAudioSpecText, "$srLabel $chLabel")
    }

    private fun findHostActivity(context: Context): Activity? {
        var cur: Context? = context
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    private fun makeRoundedDrawable(
        ctx: Context,
        fillColor: Int,
        strokeColor: Int,
        radiusDp: Float,
        strokeWidthDp: Float
    ): GradientDrawable {
        val density = ctx.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = radiusDp * density
            if (strokeWidthDp > 0f) {
                setStroke((strokeWidthDp * density).roundToInt().coerceAtLeast(1), strokeColor)
            }
        }
    }

    private fun makePillDrawable(
        ctx: Context,
        fillColor: Int,
        strokeColor: Int?
    ): GradientDrawable {
        val density = ctx.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = 999f * density
            if (strokeColor != null) {
                setStroke((1f * density).roundToInt().coerceAtLeast(1), strokeColor)
            }
        }
    }

    private fun makeOvalDrawable(
        ctx: Context,
        fillColor: Int,
        strokeColor: Int,
        strokeWidthDp: Float
    ): GradientDrawable {
        val density = ctx.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke((strokeWidthDp * density).roundToInt().coerceAtLeast(1), strokeColor)
        }
    }

    private class DeckPagerAdapter(
        private val page0: View,
        private val page1: View
    ) : RecyclerView.Adapter<DeckPagerAdapter.PageHolder>() {

        override fun getItemCount(): Int = 2

        override fun getItemViewType(position: Int): Int = position

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
            val view = if (viewType == 0) page0 else page1
            (view.parent as? ViewGroup)?.removeView(view)
            return PageHolder(view)
        }

        override fun onBindViewHolder(holder: PageHolder, position: Int) = Unit

        class PageHolder(itemView: View) : RecyclerView.ViewHolder(itemView)
    }

    private inner class PresetDockAdapter(
        private val onSelected: (MediaItem) -> Unit
    ) : RecyclerView.Adapter<PresetDockAdapter.PresetViewHolder>() {

        private var items: List<MediaItem> = emptyList()
        private var activeId: String? = null
        private var playing: Boolean = false
        private var tokens: SkinStyleTokens = currentTokens

        fun updateTokens(newTokens: SkinStyleTokens) {
            tokens = newTokens
            notifyDataSetChanged()
        }

        fun submitStations(newItems: List<MediaItem>, activeId: String?, playing: Boolean) {
            val listChanged = items != newItems
            val stateChanged = this.activeId != activeId || this.playing != playing
            this.items = newItems
            this.activeId = activeId
            this.playing = playing
            if (listChanged || stateChanged) {
                notifyDataSetChanged()
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PresetViewHolder {
            val itemBinding = ItemHeadUnitPresetBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return PresetViewHolder(itemBinding)
        }

        override fun onBindViewHolder(holder: PresetViewHolder, position: Int) {
            val item = items[position]
            val ctx = holder.itemView.context
            val title = item.mediaMetadata.title?.toString() ?: ""
            val isActive = playing && !activeId.isNullOrBlank() && item.mediaId == activeId
            holder.binding.presetName.text = title
            holder.binding.presetName.setTextColor(
                if (isActive) tokens.textPrimary else tokens.textSecondary
            )
            holder.binding.presetTileRoot.background = if (isActive) {
                makeRoundedDrawable(ctx, tokens.presetActiveBg, tokens.accentColor, 12f, 1.5f)
            } else {
                makeRoundedDrawable(ctx, tokens.presetIdleBg, tokens.presetIdleStroke, 12f, 1f)
            }
            holder.binding.presetTileRoot.alpha = if (isActive || !playing) 1.0f else 0.78f

            val cached = stationIconCache[item.mediaId]
                ?: item.mediaMetadata.artworkUri?.let { DynamicThemeManager.getCachedBitmap(it, 256) }
            val density = ctx.resources.displayMetrics.density
            if (cached != null) {
                ImageViewCompat.setImageTintList(holder.binding.presetIcon, null)
                if (tokens.isDayMode) {
                    val pad = (4f * density).roundToInt()
                    holder.binding.presetIcon.setPadding(pad, pad, pad, pad)
                    holder.binding.presetIcon.background = makeRoundedDrawable(
                        ctx,
                        Color.parseColor("#1E293B"),
                        Color.parseColor("#334155"),
                        8f,
                        0.75f
                    )
                } else {
                    holder.binding.presetIcon.setPadding(0, 0, 0, 0)
                    holder.binding.presetIcon.background = null
                }
                holder.binding.presetIcon.setImageBitmap(cached)
            } else {
                holder.binding.presetIcon.setPadding(0, 0, 0, 0)
                holder.binding.presetIcon.background = null
                holder.binding.presetIcon.setImageResource(R.drawable.outline_radio_24)
                ImageViewCompat.setImageTintList(holder.binding.presetIcon, ColorStateList.valueOf(tokens.textSecondary))
            }

            holder.binding.presetTileRoot.setOnClickListener {
                onSelected(item)
            }
        }

        override fun getItemCount(): Int = items.size

        inner class PresetViewHolder(val binding: ItemHeadUnitPresetBinding) :
            RecyclerView.ViewHolder(binding.root)
    }

    companion object {
        private const val PREF_CAR_EQ = "car_stereo_eq_enabled"
        private const val PREF_LOUDNESS = "loudness_normalization_enabled"
    }
}
