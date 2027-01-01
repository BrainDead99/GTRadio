package com.sc.gtradio.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewAnimationUtils
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import androidx.transition.TransitionManager
import com.google.android.material.card.MaterialCardView
import com.google.android.material.transition.MaterialSharedAxis
import com.sc.gtradio.R
import com.sc.gtradio.SettingsActivity
import com.sc.gtradio.TracklistActivity
import com.sc.gtradio.databinding.ItemRevampedFeaturedShowPairBinding
import com.sc.gtradio.databinding.ItemRevampedTuneinCardPairBinding
import com.sc.gtradio.databinding.ViewRevampedHubBinding
import com.sc.gtradio.media.EMPTY_PLAYBACK_STATE
import com.sc.gtradio.media.GTRadioPlaybackState
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.NOTHING_PLAYING
import com.sc.gtradio.media.PlaybackMode
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.LiveOnAirBadgeState
import com.sc.gtradio.media.core.LiveOnAirTrackSlot
import com.sc.gtradio.media.core.RadioConfIni
import com.sc.gtradio.media.core.RadioConfKeySpec
import com.sc.gtradio.media.core.RadioSegmentType
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.RevampedHubLogic
import com.sc.gtradio.media.core.StationInfoRepository
import com.sc.gtradio.media.core.TracklistCatalogCache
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
import java.util.Calendar
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Coordinates the Phase R3.6A Pearl-Aurora 3-Tab Hub (`Home | Radio | Tracklist`),
 * Series Drill-Down overlays, and shared Floating Frosted-Glass Mini-Player.
 *
 * All data hydrates strictly from existing in-memory / zero-SAF caches via [MusicServiceConnection].
 */
class RevampedHubController(
    private val context: Context,
    private val binding: ViewRevampedHubBinding,
    private val scope: CoroutineScope,
    private val musicServiceConnection: MusicServiceConnection
) {
    companion object {
        private val sessionCacheLock = Any()
        private var cachedSeriesOrder: List<String> = emptyList()
        private var cachedSeriesMap: Map<String, RevampedSeriesCatalog> = emptyMap()
        private var cachedLiveGroupIds: Set<String> = emptySet()
        private var cachedTracklistGroupIds: Set<String> = emptySet()

        fun invalidateSessionCache() {
            synchronized(sessionCacheLock) {
                cachedSeriesOrder = emptyList()
                cachedSeriesMap = emptyMap()
                cachedLiveGroupIds = emptySet()
                cachedTracklistGroupIds = emptySet()
            }
        }
    }

    private val density = context.resources.displayMetrics.density
    private val sessionDiscoverySeed = System.currentTimeMillis() xor 0x5EEDBEEFL

    private var activeTab = RevampedHubTab.HOME
    private var tracklistFilter = RevampedTracklistFilter.MUSIC
    private var openDrillDownGroupId: String? = null
    private var openDrillDownMode: RevampedDrillDownMode? = null
    private var pendingStaggerDrillDown = false

    private val seriesOrder = ArrayList<String>()
    private val seriesMap = LinkedHashMap<String, RevampedSeriesCatalog>()
    private val fetchedLiveGroups = HashSet<String>()
    private val fetchedTracklistGroups = HashSet<String>()

    private var currentPlaybackState: GTRadioPlaybackState = EMPTY_PLAYBACK_STATE
    private var currentNowPlaying: MediaMetadata = NOTHING_PLAYING
    private var currentSessionExtras: Bundle? = null
    private var isMiniPlayerVisible = false
    private var isResumed = false
    private var bottomSystemInsetPx = 0
    private var progressTickerJob: Job? = null
    private var onAirClockJob: Job? = null
    private var headerAlternatorJob: Job? = null
    private var isShowingBrandHeader: Boolean = false
    private var isLaunchingSettings: Boolean = false
    private var homeFirstFrameDispatched: Boolean = false
    private var pendingRenderJob: Job? = null
    private var miniPlayerArtJob: Job? = null
    private var lastMiniPlayerTrackKey: String? = null

    private var sampledTuneIn: List<RevampedLiveStationItem> = emptyList()
    private var sampledFeaturedShows: List<RevampedShowItem> = emptyList()
    private var lastTuneInPoolSignature: String = ""
    private var lastShowsPoolSignature: String = ""

    // Zero-IO live On Air catalog cache & Sync-on-Tune memory for the 4 Tune In Now cards
    private val stationOnAirCatalogs = HashMap<String, List<LiveOnAirTrackSlot>>()
    private val fetchedOnAirCatalogIds = HashSet<String>()
    private val lastSyncedLiveContent = HashMap<String, Pair<Long, LiveOnAirBadgeState>>()
    private val activeMarqueeViews = ArrayList<TextView>(8)

    // Extension hooks wired by GroupList (Detail pages, Expanded Fullscreen Player & Customization Editor)
    var onOpenMusicStationDetail: ((RevampedTracklistStationItem, View?) -> Unit)? = null
    var onOpenShowDetail: ((RevampedShowItem, View?) -> Unit)? = null
    var onExpandMiniPlayer: (() -> Unit)? = null
    var onMiniPlayerDragStart: (() -> Unit)? = null
    var onMiniPlayerDragProgress: ((Float) -> Unit)? = null
    var onMiniPlayerDragEnd: ((Float) -> Unit)? = null
    var onCustomizeSeries: ((SeriesCustomizationTarget) -> Unit)? = null
    var onCustomizeItem: ((ItemCustomizationTarget) -> Unit)? = null
    var onHomeFirstFrameBound: (() -> Unit)? = null

    private val libraryCardsAdapter = RevampedLibraryCardsAdapter(
        imageScope = scope,
        onSeriesClicked = { series, anchor ->
            openDrillDown(series.groupId, RevampedDrillDownMode.RADIO, anchor)
        },
        onSeriesLongClicked = { series ->
            buildSeriesCustomizationTarget(series.groupId)?.let { onCustomizeSeries?.invoke(it) }
        }
    )

    private val radioFeedAdapter = RevampedFeedAdapter(
        imageScope = scope,
        onSeriesDrillDown = { gid, mode, anchor -> openDrillDown(gid, mode, anchor) },
        onCardClicked = { card, anchor -> handleGridCardClick(card, anchor) },
        onCardLongClicked = { card -> handleGridCardLongClick(card) }
    )

    private val tracklistFeedAdapter = RevampedFeedAdapter(
        imageScope = scope,
        onSeriesDrillDown = { gid, mode, anchor -> openDrillDown(gid, mode, anchor) },
        onCardClicked = { card, anchor -> handleGridCardClick(card, anchor) },
        onCardLongClicked = { card -> handleGridCardLongClick(card) }
    )

    private val drillDownAdapter = RevampedFeedAdapter(
        imageScope = scope,
        onSeriesDrillDown = { gid, mode, anchor -> openDrillDown(gid, mode, anchor) },
        onCardClicked = { card, anchor -> handleGridCardClick(card, anchor) },
        onCardLongClicked = { card -> handleGridCardLongClick(card) }
    )

    val detailHostContainer: FrameLayout get() = binding.revampedDetailHost
    val expandedPlayerHostContainer: FrameLayout get() = binding.revampedExpandedPlayerHost

    fun activeUnderlyingViewForDetail(): View =
        if (binding.drillDownLayer.visibility == View.VISIBLE) binding.drillDownLayer else binding.hubMainLayer

    init {
        binding.hubAuroraBackground.setAuroraMode(AuroraMode.AMBIENT_CONTINUOUS)
        binding.hubAuroraBackground.setStaticMode(false)
        binding.drillDownAuroraBackground.setAuroraMode(AuroraMode.AMBIENT_CONTINUOUS)
        binding.drillDownAuroraBackground.setStaticMode(false)

        binding.miniPlayerCard.clipToOutline = true
        RevampedArtworkLoader.applyRoundedCornerClip(binding.miniPlayerArt, 12f)
        binding.miniPlayerTitle.isSelected = true

        setupInsets()
        setupHeaderAndTabs()
        setupRecyclers()
        setupMiniPlayerControls()
        updateHeaderTitle(animate = false)
        restoreHydratedSessionCacheIfAvailable()
    }

    private fun restoreHydratedSessionCacheIfAvailable() {
        val (snapOrder, snapMap, snapLive, snapTl) = synchronized(sessionCacheLock) {
            if (cachedSeriesOrder.isEmpty() || cachedSeriesMap.isEmpty()) return
            Quad(
                ArrayList(cachedSeriesOrder),
                LinkedHashMap(cachedSeriesMap),
                HashSet(cachedLiveGroupIds),
                HashSet(cachedTracklistGroupIds)
            )
        }
        seriesOrder.clear()
        seriesOrder.addAll(snapOrder)
        seriesMap.clear()
        seriesMap.putAll(snapMap)
        fetchedLiveGroups.clear()
        fetchedLiveGroups.addAll(snapLive)
        fetchedTracklistGroups.clear()
        fetchedTracklistGroups.addAll(snapTl)
        if (hasHydratedSeries()) {
            renderVisibleSurfaceOnly()
        }
    }

    private fun persistHydratedSessionCache() {
        synchronized(sessionCacheLock) {
            cachedSeriesOrder = ArrayList(seriesOrder)
            cachedSeriesMap = LinkedHashMap(seriesMap)
            cachedLiveGroupIds = HashSet(fetchedLiveGroups)
            cachedTracklistGroupIds = HashSet(fetchedTracklistGroups)
        }
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun setupInsets() {
        val padH = (20f * density).roundToInt()
        val padTop = (14f * density).roundToInt()
        val padBottom = (10f * density).roundToInt()
        val miniPadH = (14f * density).roundToInt()
        val miniPadB = (12f * density).roundToInt()

        ViewCompat.setOnApplyWindowInsetsListener(binding.revampedHubRoot) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            bottomSystemInsetPx = sys.bottom
            binding.hubHeaderRow.updatePadding(
                left = padH + sys.left,
                top = padTop + sys.top,
                right = padH + sys.right,
                bottom = padBottom
            )
            binding.drillDownHeaderRow.updatePadding(
                left = padH + sys.left,
                top = padTop + sys.top,
                right = padH + sys.right,
                bottom = (12f * density).roundToInt()
            )
            binding.miniPlayerContainer.updatePadding(
                left = miniPadH + sys.left,
                right = miniPadH + sys.right,
                bottom = miniPadB + sys.bottom
            )
            syncScrollableBottomPadding()
            insets
        }
    }

    private fun setupHeaderAndTabs() {
        RevampedArtworkLoader.attachSpringPress(binding.hubSettingsBtn, 0.92f)
        binding.hubSettingsBtn.setOnClickListener {
            launchSettingsWithCircularReveal()
        }

        RevampedArtworkLoader.attachSpringPress(binding.drillDownBackBtn, 0.92f)
        binding.drillDownBackBtn.setOnClickListener {
            closeDrillDown()
        }
        RevampedArtworkLoader.attachSpringPress(binding.drillDownEditBtn, 0.92f)
        binding.drillDownEditBtn.setOnClickListener {
            openDrillDownGroupId?.let { gid ->
                buildSeriesCustomizationTarget(gid)?.let { onCustomizeSeries?.invoke(it) }
            }
        }

        binding.hubSegmentedTabs.setTabs(
            labels = listOf(
                context.getString(R.string.hub_tab_home),
                context.getString(R.string.hub_tab_radio),
                context.getString(R.string.hub_tab_tracklist)
            ),
            initialIndex = 0
        ) { idx ->
            val next = RevampedHubTab.entries.firstOrNull { it.index == idx } ?: RevampedHubTab.HOME
            switchTab(next)
        }

        RevampedArtworkLoader.attachSpringPress(binding.tracklistFilterMusic, 0.95f)
        RevampedArtworkLoader.attachSpringPress(binding.tracklistFilterShows, 0.95f)
        binding.tracklistFilterMusic.setOnClickListener {
            if (tracklistFilter != RevampedTracklistFilter.MUSIC) {
                tracklistFilter = RevampedTracklistFilter.MUSIC
                updateTracklistFilterPills()
                renderTracklistFeed()
            }
        }
        binding.tracklistFilterShows.setOnClickListener {
            if (tracklistFilter != RevampedTracklistFilter.PODCAST_TALK) {
                tracklistFilter = RevampedTracklistFilter.PODCAST_TALK
                updateTracklistFilterPills()
                renderTracklistFeed()
            }
        }
        updateTracklistFilterPills()
    }

    private fun setupRecyclers() {
        binding.homeLibrariesRecycler.apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            adapter = libraryCardsAdapter
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        binding.radioFeedRecycler.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = radioFeedAdapter
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        binding.tracklistFeedRecycler.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = tracklistFeedAdapter
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        binding.drillDownRecycler.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = drillDownAdapter
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupMiniPlayerControls() {
        RevampedArtworkLoader.attachSpringPress(binding.miniPlayerPlayPauseBtn, 0.88f)
        RevampedArtworkLoader.attachSpringPress(binding.miniPlayerNextBtn, 0.88f)

        var downRawY = 0f
        var downRawX = 0f
        var draggingUp = false
        var velocityTracker: VelocityTracker? = null
        val dragSlop = 14f * density

        binding.miniPlayerCard.setOnTouchListener { v, event ->
            if (onMiniPlayerDragStart == null) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawY = event.rawY
                    downRawX = event.rawX
                    draggingUp = false
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val dy = event.rawY - downRawY
                    val dx = event.rawX - downRawX
                    if (!draggingUp && dy < -dragSlop && abs(dy) > abs(dx)) {
                        draggingUp = true
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        onMiniPlayerDragStart?.invoke()
                    }
                    if (draggingUp) {
                        val travel = binding.revampedHubRoot.height.takeIf { it > 0 }?.toFloat()
                            ?: (640f * density)
                        val progress = ((-dy) / travel).coerceIn(0f, 1f)
                        onMiniPlayerDragProgress?.invoke(progress)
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
                    if (draggingUp) {
                        draggingUp = false
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        onMiniPlayerDragEnd?.invoke(velY)
                        true
                    } else {
                        false
                    }
                }
                else -> false
            }
        }

        binding.miniPlayerCard.setOnClickListener {
            val expandHook = onExpandMiniPlayer
            if (expandHook != null) {
                expandHook.invoke()
            } else {
                if (isCurrentModeTracklist()) {
                    context.startActivity(Intent(context, TracklistActivity::class.java))
                } else {
                    val gid = currentSessionExtras?.getString(TracklistContract.EXTRA_STATION_GROUP_ID)
                        ?.takeIf { it.isNotBlank() }
                        ?: seriesOrder.firstOrNull()
                    if (!gid.isNullOrBlank()) {
                        openDrillDown(gid, RevampedDrillDownMode.RADIO, it)
                    }
                }
            }
        }

        binding.miniPlayerPlayPauseBtn.setOnClickListener {
            if (currentPlaybackState.isPlaying) {
                musicServiceConnection.transportControls.pause()
            } else {
                musicServiceConnection.transportControls.play()
            }
        }

        binding.miniPlayerNextBtn.setOnClickListener {
            musicServiceConnection.transportControls.skipToNext()
        }
    }

    /**
     * Applies continuous `0f -> 1f` layered depth scale to the underlying Hub/Drill-Down/Detail
     * surfaces as the Expanded Player slides up and down.
     */
    fun applyExpandedPlayerDepth(rawProgress: Float) {
        val p = rawProgress.coerceIn(0f, 1f)
        val depthScale = 1f - (0.052f * p)
        val depthTranslateY = -6f * density * p
        val depthAlpha = 1f - (0.10f * p)

        fun applyToLayer(layer: View) {
            if (layer.visibility == View.VISIBLE || p == 0f) {
                layer.scaleX = depthScale
                layer.scaleY = depthScale
                layer.translationY = depthTranslateY
                layer.alpha = depthAlpha
            }
        }

        applyToLayer(binding.hubMainLayer)
        if (binding.drillDownLayer.visibility == View.VISIBLE) {
            applyToLayer(binding.drillDownLayer)
        }
        if (binding.revampedDetailHost.visibility == View.VISIBLE) {
            applyToLayer(binding.revampedDetailHost)
        }

        if (isMiniPlayerVisible) {
            val miniAlpha = (1f - p * 2.8f).coerceIn(0f, 1f)
            binding.miniPlayerContainer.alpha = miniAlpha
            binding.miniPlayerContainer.translationY = -14f * density * p
        }
    }

    fun hasHydratedSeries(): Boolean = seriesOrder.isNotEmpty() && seriesMap.values.any { it.liveStations.isNotEmpty() }

    fun onRootGroupsUpdated(groupItems: List<MediaItem>) {
        val nextIds = groupItems.map { it.mediaId }
        val removed = seriesOrder.filter { it !in nextIds }
        for (rid in removed) {
            seriesMap.remove(rid)
            fetchedLiveGroups.remove(rid)
            fetchedTracklistGroups.remove(rid)
            if (openDrillDownGroupId == rid) {
                closeDrillDown()
            }
        }
        seriesOrder.clear()
        seriesOrder.addAll(nextIds)

        for (item in groupItems) {
            val gid = item.mediaId
            val extras = item.mediaMetadata.extras
            val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: gid
            val indexing = extras?.getBoolean("is_indexing", false) == true
            val subEra = extras?.getString("series_sub_era").orEmpty()
            val format = extras?.getString("series_format").orEmpty()
            val seriesId = extras?.getString(RadioConfIni.EXTRA_SERIES_ID)
                ?.takeIf { it.isNotBlank() }
                ?: RadioConfIni.canonicalSeriesId(seriesSubEra = subEra, formatType = format)
            val folderUri = extras?.getString(RadioConfIni.EXTRA_SERIES_FOLDER_URI).orEmpty()
            val baseName = extras?.getString(RadioConfIni.EXTRA_BASE_DISPLAY_NAME).orEmpty().ifBlank { title }
            val customName = extras?.getString(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME)?.takeIf { it.isNotBlank() }
            val radioConfUri = extras?.getString(RadioConfIni.EXTRA_RADIOCONF_URI)?.takeIf { it.isNotBlank() }
            val iconFolder = extras?.getString(RadioConfIni.EXTRA_ICON_FOLDER)
                ?.takeIf { it.isNotBlank() }
                ?: RadioConfIni.DEFAULT_ICON_FOLDER
            val owningGroupId = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID).orEmpty()
            val epOwningGroupId = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_GROUP_ID).orEmpty()
            val epOwningSeriesId = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_SERIES_ID).orEmpty()
            val epOwningFolderUri = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_FOLDER_URI).orEmpty()
            val epOwningIconFolder = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_ICON_FOLDER)
                ?.takeIf { it.isNotBlank() }
                ?: RadioConfIni.DEFAULT_ICON_FOLDER
            val epOwningRadioConfUri = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_RADIOCONF_URI)
                ?.takeIf { it.isNotBlank() }
            val reportedCount = extras?.getInt("station_count", -1) ?: -1
            val logoUri = item.mediaMetadata.artworkUri
            val existing = seriesMap[gid]

            // Preserve last-known station count & stations during hydration so "0 Stations" never flashes
            val preservedCount = when {
                reportedCount > 0 -> reportedCount
                existing != null && existing.liveStations.isNotEmpty() -> existing.liveStations.size
                existing != null && existing.knownStationCount >= 0 -> existing.knownStationCount
                else -> reportedCount
            }
            val effectiveIndexing = indexing && preservedCount <= 0 && existing?.liveStations.isNullOrEmpty()

            seriesMap[gid] = existing?.copy(
                seriesName = title,
                isIndexing = effectiveIndexing,
                logoUri = logoUri,
                seriesSubEra = subEra.ifBlank { existing.seriesSubEra },
                seriesFormat = format.ifBlank { existing.seriesFormat },
                seriesId = seriesId.ifBlank { existing.seriesId },
                folderUri = folderUri.ifBlank { existing.folderUri },
                baseDisplayName = baseName.ifBlank { existing.baseDisplayName },
                customDisplayName = customName,
                radioConfUri = radioConfUri ?: existing.radioConfUri,
                iconFolder = iconFolder,
                owningGroupId = owningGroupId.ifBlank { existing.owningGroupId },
                episodicOwningGroupId = epOwningGroupId.ifBlank { existing.episodicOwningGroupId },
                episodicOwningSeriesId = epOwningSeriesId.ifBlank { existing.episodicOwningSeriesId },
                episodicOwningFolderUri = epOwningFolderUri.ifBlank { existing.episodicOwningFolderUri },
                episodicOwningIconFolder = epOwningIconFolder,
                episodicOwningRadioConfUri = epOwningRadioConfUri ?: existing.episodicOwningRadioConfUri,
                knownStationCount = preservedCount
            ) ?: RevampedSeriesCatalog(
                groupId = gid,
                seriesName = title,
                isIndexing = effectiveIndexing,
                logoUri = logoUri,
                seriesSubEra = subEra,
                seriesFormat = format,
                seriesId = seriesId,
                folderUri = folderUri,
                baseDisplayName = baseName,
                customDisplayName = customName,
                radioConfUri = radioConfUri,
                iconFolder = iconFolder,
                owningGroupId = owningGroupId,
                episodicOwningGroupId = epOwningGroupId,
                episodicOwningSeriesId = epOwningSeriesId,
                episodicOwningFolderUri = epOwningFolderUri,
                episodicOwningIconFolder = epOwningIconFolder,
                episodicOwningRadioConfUri = epOwningRadioConfUri,
                knownStationCount = preservedCount
            )

            // Only fetch live stations when not already hydrated (or when indexing/title changed)
            val needsLiveFetch = gid !in fetchedLiveGroups ||
                existing == null ||
                existing.liveStations.isEmpty() ||
                existing.isIndexing != indexing ||
                existing.seriesName != title
            if (needsLiveFetch) {
                fetchLiveStationsForSeries(gid, title)
            }
            if (!indexing) {
                fetchTracklistForSeries(gid, title, force = existing?.isIndexing == true || existing?.seriesName != title)
            }
        }

        persistHydratedSessionCache()
        scheduleRenderVisibleSurfaces()
    }

    private fun fetchLiveStationsForSeries(groupId: String, seriesName: String) {
        fetchedLiveGroups.add(groupId)
        musicServiceConnection.fetchChildrenOnce(groupId, onResult = { children ->
            scope.launch(Dispatchers.IO) {
                StationInfoRepository.ensureLoaded(context.applicationContext)
                val mapped = children.map { st ->
                    val name = st.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: st.mediaId
                    val stExtras = st.mediaMetadata.extras
                    val subEra = stExtras?.getString("series_sub_era").orEmpty()
                    val format = stExtras?.getString("series_format").orEmpty()
                    val confKey = stExtras?.getString(RadioConfIni.EXTRA_ENTRY_KEY)
                        ?.takeIf { it.isNotBlank() }
                        ?: RadioConfIni.normalizeEntryKey(name)
                    val info = StationInfoRepository.lookup(
                        context = context.applicationContext,
                        stationName = name.removeSuffix(" (Episodic)").trim(),
                        seriesHint = seriesName,
                        stationMediaId = st.mediaId,
                        subEraHint = subEra.ifBlank { null }
                    )
                    val formattedGenre = RevampedHubLogic.formatGenreTitleCase(info?.genre)
                    val djHost = info?.djHost?.trim().orEmpty()
                    val subtitle = RevampedHubLogic.formatStationSubtitle(formattedGenre, djHost)
                    val isTalk = info?.genre?.contains("talk", ignoreCase = true) == true
                    RevampedLiveStationItem(
                        mediaId = st.mediaId,
                        groupId = groupId,
                        seriesName = seriesName,
                        stationName = name,
                        subtitle = subtitle,
                        iconUri = st.mediaMetadata.artworkUri,
                        isTalkStation = isTalk,
                        djHost = djHost,
                        genre = formattedGenre,
                        seriesSubEra = subEra,
                        seriesFormat = format,
                        radioConfKey = confKey,
                        owningGroupId = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID).orEmpty(),
                        owningSeriesId = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_SERIES_ID).orEmpty(),
                        owningFolderUri = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI).orEmpty(),
                        owningIconFolder = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER).orEmpty(),
                        owningRadioConfUri = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI)
                    )
                }
                withContext(Dispatchers.Main.immediate) {
                    val cur = seriesMap[groupId] ?: return@withContext
                    val effectiveSubEra = cur.seriesSubEra.ifBlank { mapped.firstOrNull()?.seriesSubEra.orEmpty() }
                    val effectiveFmt = cur.seriesFormat.ifBlank { mapped.firstOrNull()?.seriesFormat.orEmpty() }
                    val preservedStations = if (mapped.isNotEmpty() || !cur.isIndexing) mapped else cur.liveStations
                    val nextCount = if (preservedStations.isNotEmpty()) preservedStations.size else cur.knownStationCount
                    seriesMap[groupId] = cur.copy(
                        isIndexing = if (preservedStations.isNotEmpty()) false else cur.isIndexing,
                        seriesSubEra = effectiveSubEra,
                        seriesFormat = effectiveFmt,
                        knownStationCount = nextCount,
                        liveStationsLoaded = true,
                        liveStations = preservedStations
                    )
                    // Keep Home sampled Tune In Now cards synchronized with updated icons/titles
                    if (sampledTuneIn.isNotEmpty()) {
                        val byId = preservedStations.associateBy { it.mediaId }
                        sampledTuneIn = sampledTuneIn.map { old -> byId[old.mediaId] ?: old }
                    }
                    persistHydratedSessionCache()
                    scheduleRenderVisibleSurfaces()
                }
            }
        }, onError = {
            fetchedLiveGroups.remove(groupId)
        })
    }

    private fun fetchTracklistForSeries(groupId: String, seriesName: String, force: Boolean = false) {
        if (!force && groupId in fetchedTracklistGroups) return
        fetchedTracklistGroups.add(groupId)
        val browseId = TracklistContract.GROUP_PREFIX + groupId
        musicServiceConnection.fetchChildrenOnce(browseId, onResult = { items ->
            scope.launch(Dispatchers.IO) {
                StationInfoRepository.ensureLoaded(context.applicationContext)
                val curSeriesSnap = seriesMap[groupId]
                val seriesSubEra = curSeriesSnap?.seriesSubEra.orEmpty()
                val seriesFormat = curSeriesSnap?.seriesFormat.orEmpty()

                val musicList = ArrayList<RevampedTracklistStationItem>()
                val mixList = ArrayList<RevampedTracklistStationItem>()
                val ambientList = ArrayList<RevampedTracklistStationItem>()
                val talkList = ArrayList<RevampedShowItem>()
                val podList = ArrayList<RevampedShowItem>()

                var currentSection = "STATION"
                for (item in items) {
                    val id = item.mediaId
                    val meta = item.mediaMetadata
                    val extras = meta.extras
                    val itemType = extras?.getString(TracklistContract.EXTRA_ITEM_TYPE) ?: ""

                    when {
                        id.startsWith(TracklistContract.TALK_DIVIDER_PREFIX) -> currentSection = "TALK"
                        id.startsWith(TracklistContract.PODCAST_DIVIDER_PREFIX) -> currentSection = "PODCAST"
                        id.startsWith(TracklistContract.MIX_DIVIDER_PREFIX) -> currentSection = "MIX"
                        id.startsWith(TracklistContract.AMBIENT_DIVIDER_PREFIX) -> currentSection = "AMBIENT"
                        itemType == TracklistContract.ITEM_TYPE_TALK_SHOW ||
                            id.startsWith(TracklistContract.TALK_SHOW_PREFIX) ||
                            id.startsWith(TracklistContract.PODCAST_SHOW_PREFIX) -> {
                            val isPod = extras?.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false) == true ||
                                id.startsWith(TracklistContract.PODCAST_SHOW_PREFIX) ||
                                currentSection == "PODCAST"
                            val epCount = extras?.getInt(TracklistContract.EXTRA_EPISODE_COUNT, 0) ?: 0
                            val totalSec = extras?.getInt(TracklistContract.EXTRA_TOTAL_DURATION_SEC, 0) ?: 0
                            val host = extras?.getString(TracklistContract.EXTRA_SHOW_HOST).orEmpty()
                            val network = extras?.getString(TracklistContract.EXTRA_STATION_LABEL).orEmpty()
                            val desc = extras?.getString(TracklistContract.EXTRA_SHOW_DESCRIPTION)
                                ?: meta.description?.toString().orEmpty()
                            val confKey = extras?.getString(RadioConfIni.EXTRA_ENTRY_KEY)
                                ?.takeIf { it.isNotBlank() }
                                ?: RadioConfIni.normalizeEntryKey(id.substringAfterLast("::", meta.title?.toString().orEmpty()))
                            val show = RevampedShowItem(
                                showBrowseId = id,
                                groupId = groupId,
                                seriesName = seriesName,
                                title = meta.title?.toString().orEmpty(),
                                host = host,
                                networkLabel = network,
                                description = desc,
                                episodeCount = epCount,
                                totalDurationSec = totalSec,
                                isPodcast = isPod,
                                iconUri = meta.artworkUri,
                                seriesSubEra = seriesSubEra,
                                seriesFormat = seriesFormat,
                                radioConfKey = confKey,
                                owningGroupId = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID).orEmpty(),
                                owningSeriesId = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_SERIES_ID).orEmpty(),
                                owningFolderUri = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI).orEmpty(),
                                owningIconFolder = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER).orEmpty(),
                                owningRadioConfUri = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI)
                            )
                            if (isPod) podList.add(show) else talkList.add(show)
                        }
                        itemType == TracklistContract.ITEM_TYPE_STATION ||
                            id.startsWith(TracklistContract.STATION_PREFIX) -> {
                            val rawStationId = extras?.getString(TracklistContract.EXTRA_STATION_ID)
                                ?: id.removePrefix(TracklistContract.STATION_PREFIX)
                            val stName = meta.title?.toString().orEmpty()
                            val trackCount = extras?.getInt(TracklistContract.EXTRA_STATION_TRACK_COUNT, 0)
                                ?: extras?.getInt(TracklistContract.EXTRA_TRACK_COUNT, 0)
                                ?: 0
                            val info = StationInfoRepository.lookup(
                                context = context.applicationContext,
                                stationName = stName.removeSuffix(" (Episodic)").trim(),
                                seriesHint = seriesName,
                                stationMediaId = rawStationId,
                                subEraHint = seriesSubEra.ifBlank { null }
                            )
                            val genre = info?.genre.orEmpty()
                            val subtitle = when (currentSection) {
                                "MIX" -> meta.subtitle?.toString()?.takeIf { it.isNotBlank() }
                                    ?: RevampedHubLogic.formatMusicStationTrackSubtitle("Club Mix", trackCount)
                                "AMBIENT" -> meta.subtitle?.toString()?.takeIf { it.isNotBlank() }
                                    ?: RevampedHubLogic.formatMusicStationTrackSubtitle("Ambient", trackCount)
                                else -> RevampedHubLogic.formatMusicStationTrackSubtitle(genre, trackCount)
                            }
                            val confKey = extras?.getString(RadioConfIni.EXTRA_ENTRY_KEY)
                                ?.takeIf { it.isNotBlank() }
                                ?: RadioConfIni.normalizeEntryKey(stName)
                            val entry = RevampedTracklistStationItem(
                                stationBrowseId = id,
                                rawStationId = rawStationId,
                                groupId = groupId,
                                seriesName = seriesName,
                                stationName = stName,
                                genre = genre,
                                trackCount = trackCount,
                                subtitle = subtitle,
                                iconUri = meta.artworkUri,
                                sectionKind = currentSection,
                                seriesSubEra = seriesSubEra,
                                seriesFormat = seriesFormat,
                                radioConfKey = confKey,
                                owningGroupId = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID).orEmpty(),
                                owningSeriesId = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_SERIES_ID).orEmpty(),
                                owningFolderUri = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI).orEmpty(),
                                owningIconFolder = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER).orEmpty(),
                                owningRadioConfUri = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI)
                            )
                            when (currentSection) {
                                "MIX" -> mixList.add(entry)
                                "AMBIENT" -> ambientList.add(entry)
                                else -> musicList.add(entry)
                            }
                        }
                    }
                }

                withContext(Dispatchers.Main.immediate) {
                    val cur = seriesMap[groupId] ?: return@withContext
                    seriesMap[groupId] = cur.copy(
                        musicStations = musicList,
                        clubMixes = mixList,
                        ambientCollections = ambientList,
                        talkShows = talkList,
                        podcastShows = podList,
                        tracklistLoaded = true
                    )
                    if (sampledFeaturedShows.isNotEmpty()) {
                        val showsById = (podList + talkList).associateBy { it.showBrowseId }
                        sampledFeaturedShows = sampledFeaturedShows.map { old -> showsById[old.showBrowseId] ?: old }
                    }
                    persistHydratedSessionCache()
                    scheduleRenderVisibleSurfaces()
                }
            }
        }, onError = {
            fetchedTracklistGroups.remove(groupId)
        })
    }

    /**
     * Coalesces bursts of multi-series hydration callbacks into a single UI render pass on the
     * currently visible tab so resume/startup never stalls the main thread.
     */
    private fun scheduleRenderVisibleSurfaces() {
        if (pendingRenderJob?.isActive == true) return
        pendingRenderJob = scope.launch(Dispatchers.Main.immediate) {
            delay(28L)
            renderVisibleSurfaceOnly()
        }
    }

    private fun renderVisibleSurfaceOnly() {
        when (activeTab) {
            RevampedHubTab.HOME -> renderHomeTab()
            RevampedHubTab.RADIO -> renderRadioFeed()
            RevampedHubTab.TRACKLIST -> renderTracklistFeed()
        }
        if (openDrillDownGroupId != null && openDrillDownMode != null) {
            renderDrillDown(openDrillDownGroupId!!, openDrillDownMode!!)
        }
    }

    fun onPlaybackSnapshotUpdated(
        state: GTRadioPlaybackState,
        metadata: MediaMetadata,
        extras: Bundle?
    ) {
        currentPlaybackState = state
        currentNowPlaying = metadata
        currentSessionExtras = extras
        binding.hubAuroraBackground.setPlaybackActive(state.isPlaying)
        binding.drillDownAuroraBackground.setPlaybackActive(state.isPlaying)
        recordSyncOnTuneLiveBadgeIfApplicable()
        updateMiniPlayerUi()
        renderActiveHighlights()
        syncProgressTicker()
    }

    fun onPlaybackStateUpdated(state: GTRadioPlaybackState) {
        currentPlaybackState = state
        binding.hubAuroraBackground.setPlaybackActive(state.isPlaying)
        binding.drillDownAuroraBackground.setPlaybackActive(state.isPlaying)
        updateMiniPlayerUi()
        renderActiveHighlights()
        syncProgressTicker()
    }

    fun onNowPlayingUpdated(metadata: MediaMetadata) {
        currentNowPlaying = metadata
        recordSyncOnTuneLiveBadgeIfApplicable()
        updateMiniPlayerUi()
        renderActiveHighlights()
    }

    fun onSessionExtrasUpdated(extras: Bundle?) {
        currentSessionExtras = extras
        recordSyncOnTuneLiveBadgeIfApplicable()
        updateMiniPlayerUi()
        renderActiveHighlights()
        syncProgressTicker()
    }

    fun handleBackPress(): Boolean {
        if (openDrillDownGroupId != null) {
            closeDrillDown()
            return true
        }
        return false
    }

    fun onResume() {
        isResumed = true
        binding.hubAuroraBackground.resumeAnimation()
        binding.drillDownAuroraBackground.resumeAnimation()
        resetSettingsRevealOnResume()
        if (activeTab == RevampedHubTab.HOME) {
            updateHeaderTitle(animate = false)
            refreshMarqueeStates(true)
        }
        syncHeaderAlternator()
        syncProgressTicker()
        syncOnAirClockTicker()
    }

    fun onPause() {
        isResumed = false
        binding.hubAuroraBackground.pauseAnimation()
        binding.drillDownAuroraBackground.pauseAnimation()
        refreshMarqueeStates(false)
        headerAlternatorJob?.cancel()
        headerAlternatorJob = null
        progressTickerJob?.cancel()
        progressTickerJob = null
        onAirClockJob?.cancel()
        onAirClockJob = null
    }

    fun destroy() {
        pendingRenderJob?.cancel()
        pendingRenderJob = null
        miniPlayerArtJob?.cancel()
        miniPlayerArtJob = null
        headerAlternatorJob?.cancel()
        headerAlternatorJob = null
        progressTickerJob?.cancel()
        progressTickerJob = null
        onAirClockJob?.cancel()
        onAirClockJob = null
    }

    private fun launchSettingsWithCircularReveal() {
        if (isLaunchingSettings) return
        isLaunchingSettings = true

        val interp = FastOutSlowInInterpolator()
        val gear = binding.hubSettingsIcon
        gear.animate().cancel()
        gear.animate()
            .rotation(120f)
            .scaleX(0.90f)
            .scaleY(0.90f)
            .setDuration(130L)
            .setInterpolator(interp)
            .withEndAction {
                gear.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(130L)
                    .setInterpolator(interp)
                    .start()
            }
            .start()

        val overlay = binding.hubSettingsRevealOverlay
        val root = binding.revampedHubRoot
        val startIntent = Intent(context, SettingsActivity::class.java)

        fun openSettingsNow() {
            val activity = context as? Activity
            if (activity != null) {
                val opts = ActivityOptions.makeCustomAnimation(activity, android.R.anim.fade_in, 0)
                activity.startActivity(startIntent, opts.toBundle())
            } else {
                context.startActivity(startIntent)
            }
        }

        if (!overlay.isAttachedToWindow || root.width <= 0 || root.height <= 0) {
            isLaunchingSettings = false
            openSettingsNow()
            return
        }

        val btnLoc = IntArray(2)
        val rootLoc = IntArray(2)
        binding.hubSettingsBtn.getLocationInWindow(btnLoc)
        root.getLocationInWindow(rootLoc)
        val cx = (btnLoc[0] - rootLoc[0]) + (binding.hubSettingsBtn.width / 2)
        val cy = (btnLoc[1] - rootLoc[1]) + (binding.hubSettingsBtn.height / 2)
        val startRadius = (binding.hubSettingsBtn.width * 0.45f).coerceAtLeast(16f * density)
        val maxDx = max(cx, root.width - cx).toDouble()
        val maxDy = max(cy, root.height - cy).toDouble()
        val finalRadius = hypot(maxDx, maxDy).toFloat()

        overlay.animate().cancel()
        overlay.alpha = 1f
        overlay.visibility = View.VISIBLE
        val reveal = ViewAnimationUtils.createCircularReveal(overlay, cx, cy, startRadius, finalRadius).apply {
            duration = 280L
            interpolator = interp
            addListener(object : AnimatorListenerAdapter() {
                private var launched = false
                override fun onAnimationEnd(animation: Animator) {
                    if (launched) return
                    launched = true
                    openSettingsNow()
                }
            })
        }
        reveal.start()
    }

    private fun resetSettingsRevealOnResume() {
        val overlay = binding.hubSettingsRevealOverlay
        val gear = binding.hubSettingsIcon
        val wasLaunching = isLaunchingSettings || overlay.visibility == View.VISIBLE || gear.rotation != 0f
        isLaunchingSettings = false
        if (!wasLaunching) return

        val interp = FastOutSlowInInterpolator()
        gear.animate().cancel()
        gear.animate()
            .rotation(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(240L)
            .setInterpolator(interp)
            .start()

        if (overlay.visibility == View.VISIBLE) {
            overlay.animate().cancel()
            overlay.animate()
                .alpha(0f)
                .setDuration(220L)
                .setInterpolator(interp)
                .withEndAction {
                    overlay.visibility = View.GONE
                    overlay.alpha = 1f
                }
                .start()
        }
    }

    private fun syncHeaderAlternator() {
        val shouldAlternate = isResumed &&
            activeTab == RevampedHubTab.HOME &&
            binding.drillDownLayer.visibility != View.VISIBLE
        if (!shouldAlternate) {
            headerAlternatorJob?.cancel()
            headerAlternatorJob = null
            if (isShowingBrandHeader || binding.hubHeaderBrandStack.visibility == View.VISIBLE) {
                isShowingBrandHeader = false
                binding.hubHeaderBrandStack.animate().cancel()
                binding.hubHeaderBrandStack.visibility = View.GONE
                binding.hubHeaderBrandStack.alpha = 0f
                binding.hubHeaderBrandStack.translationY = 0f
                binding.hubHeaderTitle.animate().cancel()
                binding.hubHeaderTitle.visibility = View.VISIBLE
                binding.hubHeaderTitle.alpha = 1f
                binding.hubHeaderTitle.translationY = 0f
            }
            return
        }
        if (headerAlternatorJob?.isActive == true) return
        headerAlternatorJob = scope.launch {
            while (isActive) {
                val holdMs = if (isShowingBrandHeader) {
                    RevampedHubLogic.HEADER_BRAND_DURATION_MS
                } else {
                    RevampedHubLogic.HEADER_GREETING_DURATION_MS
                }
                delay(holdMs)
                if (!isResumed || activeTab != RevampedHubTab.HOME || binding.drillDownLayer.visibility == View.VISIBLE) {
                    break
                }
                val showBrandNext = !isShowingBrandHeader
                animateHeaderSlotSwap(showBrandNext)
            }
        }
    }

    private fun animateHeaderSlotSwap(showBrand: Boolean) {
        isShowingBrandHeader = showBrand
        val interp = FastOutSlowInInterpolator()
        val shiftPx = 14f * density
        val dur = RevampedHubLogic.HEADER_TRANSITION_MS

        if (!showBrand) {
            binding.hubHeaderTitle.text = RevampedHubLogic.greetingForHourOfDay(
                Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            )
        }

        val outgoing: View = if (showBrand) binding.hubHeaderTitle else binding.hubHeaderBrandStack
        val incoming: View = if (showBrand) binding.hubHeaderBrandStack else binding.hubHeaderTitle

        outgoing.animate().cancel()
        incoming.animate().cancel()

        outgoing.animate()
            .alpha(0f)
            .translationY(-shiftPx)
            .setDuration(dur)
            .setInterpolator(interp)
            .withEndAction {
                outgoing.visibility = View.GONE
                outgoing.translationY = 0f
            }
            .start()

        incoming.visibility = View.VISIBLE
        incoming.alpha = 0f
        incoming.translationY = shiftPx
        incoming.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(dur)
            .setInterpolator(interp)
            .start()
    }

    private fun switchTab(tab: RevampedHubTab) {
        if (tab == activeTab) return
        val movingRight = tab.index > activeTab.index
        val outgoing = containerForTab(activeTab)
        val incoming = containerForTab(tab)
        activeTab = tab

        updateHeaderTitle(animate = true)
        syncHeaderAlternator()

        // Material 3 directional horizontal slide synchronized with the spring-sliding tab capsule
        TransitionManager.endTransitions(binding.hubTabContentHost)
        val sharedAxis = MaterialSharedAxis(MaterialSharedAxis.X, movingRight).apply {
            duration = 230L
        }
        TransitionManager.beginDelayedTransition(binding.hubTabContentHost, sharedAxis)
        outgoing.visibility = View.GONE
        incoming.visibility = View.VISIBLE

        when (tab) {
            RevampedHubTab.HOME -> {
                renderHomeTab()
                refreshMarqueeStates(isResumed)
            }
            RevampedHubTab.RADIO -> {
                refreshMarqueeStates(false)
                renderRadioFeed()
            }
            RevampedHubTab.TRACKLIST -> {
                refreshMarqueeStates(false)
                renderTracklistFeed()
            }
        }
        syncOnAirClockTicker()
    }

    private fun containerForTab(tab: RevampedHubTab): View = when (tab) {
        RevampedHubTab.HOME -> binding.homeTabContainer
        RevampedHubTab.RADIO -> binding.radioFeedRecycler
        RevampedHubTab.TRACKLIST -> binding.tracklistTabContainer
    }

    private fun updateHeaderTitle(animate: Boolean) {
        val nextTitle = when (activeTab) {
            RevampedHubTab.HOME -> RevampedHubLogic.greetingForHourOfDay(Calendar.getInstance().get(Calendar.HOUR_OF_DAY))
            RevampedHubTab.RADIO -> context.getString(R.string.hub_tab_radio)
            RevampedHubTab.TRACKLIST -> context.getString(R.string.hub_tab_tracklist)
        }
        if (activeTab != RevampedHubTab.HOME) {
            isShowingBrandHeader = false
            binding.hubHeaderBrandStack.animate().cancel()
            binding.hubHeaderBrandStack.visibility = View.GONE
            binding.hubHeaderBrandStack.alpha = 0f
            binding.hubHeaderBrandStack.translationY = 0f
            binding.hubHeaderTitle.visibility = View.VISIBLE
            binding.hubHeaderTitle.translationY = 0f
        } else if (isShowingBrandHeader) {
            // Keep current brand display uninterrupted during Home tab redraws
            binding.hubHeaderTitle.text = nextTitle
            return
        }
        if (binding.hubHeaderTitle.text.toString() == nextTitle) return
        if (!animate) {
            binding.hubHeaderTitle.text = nextTitle
            binding.hubHeaderTitle.alpha = 1f
            return
        }
        binding.hubHeaderTitle.animate()
            .alpha(0f)
            .setDuration(90L)
            .withEndAction {
                binding.hubHeaderTitle.text = nextTitle
                binding.hubHeaderTitle.animate().alpha(1f).setDuration(140L).start()
            }
            .start()
    }

    private fun updateTracklistFilterPills() {
        val isMusic = tracklistFilter == RevampedTracklistFilter.MUSIC
        binding.tracklistFilterMusic.setBackgroundResource(
            if (isMusic) R.drawable.bg_revamped_filter_active else R.drawable.bg_revamped_filter_idle
        )
        binding.tracklistFilterMusicText.setTextColor(
            Color.parseColor(if (isMusic) "#7C3AED" else "#374151")
        )
        ImageViewCompat.setImageTintList(
            binding.tracklistFilterMusicIcon,
            ColorStateList.valueOf(Color.parseColor(if (isMusic) "#7C3AED" else "#4B5563"))
        )

        binding.tracklistFilterShows.setBackgroundResource(
            if (!isMusic) R.drawable.bg_revamped_filter_active else R.drawable.bg_revamped_filter_idle
        )
        binding.tracklistFilterShowsText.setTextColor(
            Color.parseColor(if (!isMusic) "#7C3AED" else "#374151")
        )
        ImageViewCompat.setImageTintList(
            binding.tracklistFilterShowsIcon,
            ColorStateList.valueOf(Color.parseColor(if (!isMusic) "#7C3AED" else "#4B5563"))
        )
    }

    private fun orderedSeries(): List<RevampedSeriesCatalog> =
        seriesOrder.mapNotNull { seriesMap[it] }

    private fun renderActiveHighlights() {
        when (activeTab) {
            RevampedHubTab.HOME -> {
                renderHomeTuneInGrid()
                renderFeaturedShows()
            }
            RevampedHubTab.RADIO -> renderRadioFeed()
            RevampedHubTab.TRACKLIST -> renderTracklistFeed()
        }
        if (openDrillDownGroupId != null && openDrillDownMode != null) {
            renderDrillDown(openDrillDownGroupId!!, openDrillDownMode!!)
        }
    }

    private fun renderHomeTab() {
        val allSeries = orderedSeries()
        libraryCardsAdapter.submitList(allSeries)

        val stationBuckets = allSeries.map { it.liveStations }.filter { it.isNotEmpty() }
        val poolSig = stationBuckets.joinToString("|") { b -> b.joinToString(",") { it.mediaId } }
        if (poolSig != lastTuneInPoolSignature) {
            lastTuneInPoolSignature = poolSig
            sampledTuneIn = RevampedHubLogic.sampleAcrossSeries(
                buckets = stationBuckets,
                count = 4,
                seed = sessionDiscoverySeed,
                keySelector = { it.mediaId }
            )
            prefetchOnAirCatalogsForTuneIn()
        }
        renderHomeTuneInGrid()

        val talkBuckets = allSeries.map { it.talkShows }.filter { it.isNotEmpty() }
        val podcastBuckets = allSeries.map { it.podcastShows }.filter { it.isNotEmpty() }
        val showSig = (talkBuckets + podcastBuckets).joinToString("|") { b -> b.joinToString(",") { it.showBrowseId } }
        if (showSig != lastShowsPoolSignature) {
            lastShowsPoolSignature = showSig
            sampledFeaturedShows = RevampedHubLogic.selectFeaturedShowsGrid(
                talkShowBuckets = talkBuckets,
                podcastBuckets = podcastBuckets,
                targetCount = 4,
                seed = sessionDiscoverySeed xor 0x2F6E2B1L,
                keySelector = { it.showBrowseId }
            )
        }
        renderFeaturedShows()
        syncOnAirClockTicker()
        if (!homeFirstFrameDispatched && allSeries.isNotEmpty()) {
            homeFirstFrameDispatched = true
            binding.revampedHubRoot.post {
                onHomeFirstFrameBound?.invoke()
            }
        }
    }

    /**
     * Hydrates zero-IO in-memory song/show catalogs for the 4 Tune In Now stations so the
     * deterministic live broadcast clock can populate 3-line On Air pills cleanly.
     */
    private fun prefetchOnAirCatalogsForTuneIn() {
        for (st in sampledTuneIn) {
            if (stationOnAirCatalogs.containsKey(st.mediaId)) continue
            if (st.isTalkStation) {
                val talkSlots = seriesMap[st.groupId]?.talkShows
                    ?.filter { show ->
                        show.networkLabel.isBlank() ||
                            show.networkLabel.equals(st.stationName, ignoreCase = true) ||
                            st.stationName.contains(show.networkLabel, ignoreCase = true)
                    }
                    ?.map { show ->
                        LiveOnAirTrackSlot(
                            title = show.title,
                            artistOrHost = show.host.ifBlank { st.djHost.ifBlank { st.stationName } }
                        )
                    }
                    .orEmpty()
                if (talkSlots.isNotEmpty()) {
                    stationOnAirCatalogs[st.mediaId] = talkSlots
                    continue
                }
            }

            // Fast RAM check from TracklistCatalogCache (zero disk/SAF IO)
            val memTracks = TracklistCatalogCache.getCachedStationTracks(st.mediaId)
            if (!memTracks.isNullOrEmpty()) {
                stationOnAirCatalogs[st.mediaId] = memTracks.map { LiveOnAirTrackSlot(it.title, it.artist) }
                continue
            }

            if (st.mediaId in fetchedOnAirCatalogIds) continue
            fetchedOnAirCatalogIds.add(st.mediaId)
            musicServiceConnection.fetchChildrenOnce(
                TracklistContract.STATION_PREFIX + st.mediaId,
                onResult = { songs ->
                    if (songs.isNotEmpty()) {
                        val slots = songs.mapNotNull { item ->
                            val t = item.mediaMetadata.title?.toString()?.trim().orEmpty()
                            val a = item.mediaMetadata.artist?.toString()?.trim()
                                ?: item.mediaMetadata.subtitle?.toString()?.trim().orEmpty()
                            if (t.isNotEmpty()) LiveOnAirTrackSlot(t, a) else null
                        }
                        if (slots.isNotEmpty()) {
                            stationOnAirCatalogs[st.mediaId] = slots
                            if (activeTab == RevampedHubTab.HOME) {
                                renderHomeTuneInGrid()
                            }
                        }
                    }
                },
                onError = {
                    fetchedOnAirCatalogIds.remove(st.mediaId)
                }
            )
        }
    }

    private fun recordSyncOnTuneLiveBadgeIfApplicable() {
        val activeId = activeLiveStationId() ?: return
        val badge = resolveLiveActiveStationBadge(activeId)
        lastSyncedLiveContent[activeId] = System.currentTimeMillis() to badge
    }

    private fun resolveLiveActiveStationBadge(stationMediaId: String): LiveOnAirBadgeState {
        val segType = RadioTelemetryBridge.telemetry.value.segmentType
        val isBreakSeg = segType == RadioSegmentType.Commercial ||
            segType == RadioSegmentType.Announcer ||
            segType == RadioSegmentType.DJChatter ||
            segType == RadioSegmentType.NewsReport ||
            segType == RadioSegmentType.WeatherReport
        if (isBreakSeg) {
            return LiveOnAirBadgeState(isLiveProgramContent = false)
        }
        val title = currentNowPlaying.title?.toString()?.trim().orEmpty()
        val stationName = currentNowPlaying.stationName?.trim().orEmpty()
        val isSong = currentNowPlaying.extras?.getBoolean("is_song", false) == true || currentNowPlaying.trackNumber == 1
        val isLiveContent = isSong && title.isNotEmpty() && !title.equals(stationName, ignoreCase = true)
        if (!isLiveContent) {
            return LiveOnAirBadgeState(isLiveProgramContent = false)
        }
        val artist = currentNowPlaying.artist?.toString()?.trim().orEmpty()
            .ifBlank { currentNowPlaying.subtitle?.toString()?.trim().orEmpty() }
            .takeUnless { it.equals(stationName, ignoreCase = true) }
            .orEmpty()
        return LiveOnAirBadgeState(
            isLiveProgramContent = true,
            primaryLine = title,
            secondaryLine = artist
        )
    }

    private fun resolveOnAirBadgeForStation(
        item: RevampedLiveStationItem,
        activeId: String?
    ): LiveOnAirBadgeState {
        // 1. Sync-on-Tune: currently tuned station reflects real-time live playback segment directly
        if (activeId == item.mediaId) {
            return resolveLiveActiveStationBadge(item.mediaId)
        }
        // 2. Recently tuned station (within 75s) retains its observed live state cleanly
        val nowMs = System.currentTimeMillis()
        lastSyncedLiveContent[item.mediaId]?.let { (ts, cachedState) ->
            if (nowMs - ts <= 75_000L) {
                return cachedState
            }
        }
        // 3. Deterministic zero-IO live broadcast clock for all non-active Tune In Now cards
        var catalog = stationOnAirCatalogs[item.mediaId]
        if (catalog.isNullOrEmpty() && item.isTalkStation) {
            catalog = seriesMap[item.groupId]?.talkShows?.map { show ->
                LiveOnAirTrackSlot(show.title, show.host.ifBlank { item.djHost })
            }
            if (!catalog.isNullOrEmpty()) {
                stationOnAirCatalogs[item.mediaId] = catalog
            }
        }
        if (catalog.isNullOrEmpty()) {
            val mem = TracklistCatalogCache.getCachedStationTracks(item.mediaId)
            if (!mem.isNullOrEmpty()) {
                catalog = mem.map { LiveOnAirTrackSlot(it.title, it.artist) }
                stationOnAirCatalogs[item.mediaId] = catalog
            }
        }
        if (catalog.isNullOrEmpty()) {
            return LiveOnAirBadgeState(isLiveProgramContent = false)
        }
        return RevampedHubLogic.computeDeterministicOnAirState(
            stationId = item.mediaId,
            catalog = catalog,
            epochMs = nowMs,
            isTalkStation = item.isTalkStation
        )
    }

    private fun syncOnAirClockTicker() {
        val shouldTick = isResumed && activeTab == RevampedHubTab.HOME && sampledTuneIn.isNotEmpty()
        if (shouldTick) {
            if (onAirClockJob?.isActive != true) {
                onAirClockJob = scope.launch {
                    while (isActive) {
                        delay(5_000L)
                        if (isResumed && activeTab == RevampedHubTab.HOME && sampledTuneIn.isNotEmpty()) {
                            renderHomeTuneInGrid()
                        }
                    }
                }
            }
        } else {
            onAirClockJob?.cancel()
            onAirClockJob = null
        }
    }

    private fun refreshMarqueeStates(enable: Boolean) {
        for (tv in activeMarqueeViews) {
            tv.isSelected = enable && tv.visibility == View.VISIBLE && tv.text.isNotEmpty()
        }
    }

    private fun renderHomeTuneInGrid() {
        if (sampledTuneIn.isEmpty()) {
            binding.homeTuneInTitle.visibility = View.GONE
            binding.homeTuneInContainer.visibility = View.GONE
            return
        }
        binding.homeTuneInTitle.visibility = View.VISIBLE
        binding.homeTuneInContainer.visibility = View.VISIBLE

        val activeId = activeLiveStationId()
        val playing = currentPlaybackState.isPlaying
        activeMarqueeViews.clear()

        bindHomeTuneInPairRow(
            binding.homeTuneInRow1,
            sampledTuneIn.getOrNull(0),
            sampledTuneIn.getOrNull(1),
            activeId,
            playing
        )
        val row2Left = sampledTuneIn.getOrNull(2)
        val row2Right = sampledTuneIn.getOrNull(3)
        if (row2Left != null) {
            binding.homeTuneInRow2.root.visibility = View.VISIBLE
            bindHomeTuneInPairRow(binding.homeTuneInRow2, row2Left, row2Right, activeId, playing)
        } else {
            binding.homeTuneInRow2.root.visibility = View.GONE
        }
    }

    private fun bindHomeTuneInPairRow(
        rowBinding: ItemRevampedTuneinCardPairBinding,
        left: RevampedLiveStationItem?,
        right: RevampedLiveStationItem?,
        activeId: String?,
        playing: Boolean
    ) {
        fun bindSide(
            card: MaterialCardView,
            artContainer: View,
            artView: ImageView,
            signalIcon: ImageView,
            miniEq: RevampedMiniEqView,
            titleView: TextView,
            line2View: TextView,
            line3View: TextView,
            item: RevampedLiveStationItem?
        ) {
            if (item == null) {
                card.visibility = View.INVISIBLE
                miniEq.setAnimating(false)
                line2View.isSelected = false
                line3View.isSelected = false
                return
            }
            card.visibility = View.VISIBLE
            val isActive = (activeId == item.mediaId)
            card.strokeColor = Color.parseColor(if (isActive) "#8B5CF6" else "#E9D5FF")
            card.strokeWidth = ((if (isActive) 1.6f else 1f) * density).roundToInt().coerceAtLeast(1)
            card.setCardBackgroundColor(Color.parseColor(if (isActive) "#FBF8FF" else "#FAFFFFFF"))

            val (cleanStationName, _) = RevampedHubLogic.parseEpisodicStationTitle(item.stationName)
            titleView.text = cleanStationName

            if (isActive) {
                signalIcon.visibility = View.GONE
                miniEq.visibility = View.VISIBLE
                miniEq.setAnimating(playing)
            } else {
                miniEq.visibility = View.GONE
                miniEq.setAnimating(false)
                signalIcon.visibility = View.VISIBLE
            }

            // Footer Lines 2 & 3: Live Song/Show + Artist/Host (falling back cleanly to Genre + DJ/Host during breaks)
            val badge = resolveOnAirBadgeForStation(item, activeId)
            val footerLine2: String
            val footerLine3: String
            if (badge.isExpanded) {
                footerLine2 = badge.primaryLine
                footerLine3 = badge.secondaryLine.ifBlank {
                    item.djHost.ifBlank {
                        item.genre.ifBlank { if (item.isTalkStation) "Talk Radio" else "Live Radio" }
                    }
                }
            } else {
                footerLine2 = item.genre.ifBlank {
                    if (item.isTalkStation) "Talk Radio" else "Live Radio"
                }
                footerLine3 = RevampedHubLogic.formatHostLine(item.djHost, item.isTalkStation)
            }
            if (line2View.text.toString() != footerLine2) {
                line2View.text = footerLine2
            }
            if (line3View.text.toString() != footerLine3) {
                line3View.text = footerLine3
            }
            val allowMarquee = isResumed && activeTab == RevampedHubTab.HOME
            line2View.isSelected = allowMarquee
            line3View.isSelected = allowMarquee
            activeMarqueeViews.add(line2View)
            activeMarqueeViews.add(line3View)

            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = artView,
                scope = scope,
                explicitUri = item.iconUri,
                seriesName = item.seriesName,
                label = item.stationName,
                fallbackRes = if (item.isTalkStation) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
                maxDimPx = 320,
                isWideHeader = true,
                backingContainer = artContainer,
                seriesSubEra = item.seriesSubEra,
                seriesFormat = item.seriesFormat,
                mediaId = item.mediaId
            )
            RevampedArtworkLoader.attachSpringPress(card, 0.96f)
            card.setOnClickListener {
                val tapBadge = resolveOnAirBadgeForStation(item, activeLiveStationId())
                tuneLiveStation(item, tapBadge)
            }
            card.setOnLongClickListener {
                buildItemTargetForLiveStation(item)?.let { onCustomizeItem?.invoke(it) }
                true
            }
        }

        bindSide(
            rowBinding.tuneInLeftCard,
            rowBinding.tuneInLeftArtContainer,
            rowBinding.tuneInLeftArt,
            rowBinding.tuneInLeftSignalIcon,
            rowBinding.tuneInLeftMiniEq,
            rowBinding.tuneInLeftTitle,
            rowBinding.tuneInLeftHost,
            rowBinding.tuneInLeftGenre,
            left
        )
        bindSide(
            rowBinding.tuneInRightCard,
            rowBinding.tuneInRightArtContainer,
            rowBinding.tuneInRightArt,
            rowBinding.tuneInRightSignalIcon,
            rowBinding.tuneInRightMiniEq,
            rowBinding.tuneInRightTitle,
            rowBinding.tuneInRightHost,
            rowBinding.tuneInRightGenre,
            right
        )
    }

    private fun renderFeaturedShows() {
        if (sampledFeaturedShows.isEmpty()) {
            binding.homeFeaturedSection.visibility = View.GONE
            return
        }
        binding.homeFeaturedSection.visibility = View.VISIBLE

        val activeShowId = activeTracklistShowBrowseId()
        val playing = currentPlaybackState.isPlaying

        bindFeaturedShowPairRow(
            binding.homeFeaturedRow1,
            sampledFeaturedShows.getOrNull(0),
            sampledFeaturedShows.getOrNull(1),
            activeShowId,
            playing
        )
        val row2Left = sampledFeaturedShows.getOrNull(2)
        val row2Right = sampledFeaturedShows.getOrNull(3)
        if (row2Left != null) {
            binding.homeFeaturedRow2.root.visibility = View.VISIBLE
            bindFeaturedShowPairRow(binding.homeFeaturedRow2, row2Left, row2Right, activeShowId, playing)
        } else {
            binding.homeFeaturedRow2.root.visibility = View.GONE
        }
    }

    private fun bindFeaturedShowPairRow(
        rowBinding: ItemRevampedFeaturedShowPairBinding,
        left: RevampedShowItem?,
        right: RevampedShowItem?,
        activeShowId: String?,
        playing: Boolean
    ) {
        fun bindSide(
            card: MaterialCardView,
            artContainer: View,
            artView: ImageView,
            badgeIcon: ImageView,
            miniEq: RevampedMiniEqView,
            badgeText: TextView,
            titleView: TextView,
            hostView: TextView,
            metaView: TextView,
            show: RevampedShowItem?
        ) {
            if (show == null) {
                card.visibility = View.INVISIBLE
                miniEq.setAnimating(false)
                return
            }
            card.visibility = View.VISIBLE
            val isActive = (activeShowId == show.showBrowseId)
            card.strokeColor = Color.parseColor(if (isActive) "#8B5CF6" else "#E9D5FF")
            card.strokeWidth = ((if (isActive) 1.6f else 1f) * density).roundToInt().coerceAtLeast(1)
            card.setCardBackgroundColor(Color.parseColor(if (isActive) "#FBF8FF" else "#FAFFFFFF"))

            titleView.text = show.title
            hostView.text = if (show.host.isNotBlank()) {
                RevampedHubLogic.formatHostLine(show.host, isTalkStation = true)
            } else {
                show.networkLabel.ifBlank {
                    if (show.isPodcast) "Podcast Series" else "Talk Radio"
                }
            }
            metaView.text = RevampedHubLogic.formatShowCardSubtitle(
                isPodcast = show.isPodcast,
                networkLabel = show.networkLabel,
                episodeCount = show.episodeCount,
                totalDurationSec = show.totalDurationSec,
                includeRuntime = show.totalDurationSec > 0
            )

            badgeText.text = if (show.isPodcast) "Podcast" else "Talk Radio"
            if (isActive) {
                badgeIcon.visibility = View.GONE
                miniEq.visibility = View.VISIBLE
                miniEq.setAnimating(playing)
            } else {
                miniEq.visibility = View.GONE
                miniEq.setAnimating(false)
                badgeIcon.visibility = View.VISIBLE
                badgeIcon.setImageResource(
                    if (show.isPodcast) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20
                )
            }

            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = artView,
                scope = scope,
                explicitUri = show.iconUri,
                seriesName = show.seriesName,
                label = show.title,
                fallbackRes = if (show.isPodcast) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
                maxDimPx = 320,
                isWideHeader = true,
                backingContainer = artContainer,
                seriesSubEra = show.seriesSubEra,
                seriesFormat = show.seriesFormat,
                mediaId = show.showBrowseId
            )
            RevampedArtworkLoader.attachSpringPress(card, 0.96f)
            card.setOnClickListener { v -> openShow(show, v) }
            card.setOnLongClickListener {
                buildItemTargetForShow(show)?.let { onCustomizeItem?.invoke(it) }
                true
            }
        }

        bindSide(
            rowBinding.featuredLeftCard,
            rowBinding.featuredLeftArtContainer,
            rowBinding.featuredLeftArt,
            rowBinding.featuredLeftBadgeIcon,
            rowBinding.featuredLeftMiniEq,
            rowBinding.featuredLeftBadgeText,
            rowBinding.featuredLeftTitle,
            rowBinding.featuredLeftHost,
            rowBinding.featuredLeftMeta,
            left
        )
        bindSide(
            rowBinding.featuredRightCard,
            rowBinding.featuredRightArtContainer,
            rowBinding.featuredRightArt,
            rowBinding.featuredRightBadgeIcon,
            rowBinding.featuredRightMiniEq,
            rowBinding.featuredRightBadgeText,
            rowBinding.featuredRightTitle,
            rowBinding.featuredRightHost,
            rowBinding.featuredRightMeta,
            right
        )
    }

    private fun renderRadioFeed() {
        val allSeries = orderedSeries().filter { it.liveStations.isNotEmpty() }
        if (allSeries.isEmpty()) {
            radioFeedAdapter.submitList(
                listOf(RevampedFeedRow.EmptyMessage(context.getString(R.string.hub_empty_radio)))
            )
            return
        }
        val rows = ArrayList<RevampedFeedRow>()
        val activeId = activeLiveStationId()
        val playing = currentPlaybackState.isPlaying

        rows.add(RevampedFeedRow.Eyebrow(context.getString(R.string.hub_eyebrow_series)))
        for ((idx, series) in allSeries.withIndex()) {
            if (idx > 0) rows.add(RevampedFeedRow.Divider("radio_div_${series.groupId}"))
            rows.add(
                RevampedFeedRow.SeriesHeader(
                    groupId = series.groupId,
                    seriesName = series.seriesName,
                    subLeft = context.getString(R.string.hub_sub_stations),
                    subRight = "${series.liveStations.size} On Air",
                    drillDownMode = RevampedDrillDownMode.RADIO
                )
            )
            val preview = series.liveStations.take(6).map { st ->
                buildRadioGridCard(
                    stablePrefix = "radio",
                    st = st,
                    series = series,
                    isActive = activeId == st.mediaId,
                    isPlaying = playing
                )
            }
            appendPairs(rows, "radio_${series.groupId}", preview)
            if (series.liveStations.size > 6) {
                rows.add(RevampedFeedRow.MorePill(series.groupId, RevampedDrillDownMode.RADIO))
            }
        }
        radioFeedAdapter.submitList(rows)
    }

    private fun renderTracklistFeed() {
        val rows = ArrayList<RevampedFeedRow>()
        val activeStId = activeTracklistStationId()
        val activeShowId = activeTracklistShowBrowseId()
        val playing = currentPlaybackState.isPlaying

        if (tracklistFilter == RevampedTracklistFilter.MUSIC) {
            val musicSeries = orderedSeries().filter {
                it.musicStations.isNotEmpty() || it.clubMixes.isNotEmpty() || it.ambientCollections.isNotEmpty()
            }
            if (musicSeries.isEmpty()) {
                tracklistFeedAdapter.submitList(
                    listOf(RevampedFeedRow.EmptyMessage(context.getString(R.string.hub_empty_tracklist_music)))
                )
                return
            }
            rows.add(RevampedFeedRow.Eyebrow(context.getString(R.string.hub_eyebrow_series)))
            for ((idx, series) in musicSeries.withIndex()) {
                if (idx > 0) rows.add(RevampedFeedRow.Divider("tlm_div_${series.groupId}"))
                val musicCount = series.musicStations.size
                val collectionCount = series.clubMixes.size + series.ambientCollections.size
                rows.add(
                    RevampedFeedRow.SeriesHeader(
                        groupId = series.groupId,
                        seriesName = series.seriesName,
                        subLeft = context.getString(R.string.hub_sub_stations),
                        subRight = RevampedHubLogic.formatTracklistMusicStationCountLabel(
                            musicStationCount = musicCount,
                            collectionCount = collectionCount
                        ),
                        drillDownMode = RevampedDrillDownMode.TRACKLIST_MUSIC
                    )
                )
                val primaryPool = series.musicStations.ifEmpty { series.clubMixes + series.ambientCollections }
                val preview = primaryPool.take(6).map { st ->
                    buildTracklistMusicGridCard(
                        stablePrefix = "tlm",
                        st = st,
                        series = series,
                        isActive = activeStId == st.rawStationId,
                        isPlaying = playing
                    )
                }
                appendPairs(rows, "tlm_${series.groupId}", preview)
                if (musicCount > 6 || collectionCount > 0) {
                    rows.add(RevampedFeedRow.MorePill(series.groupId, RevampedDrillDownMode.TRACKLIST_MUSIC))
                }
            }
        } else {
            val showSeries = orderedSeries().filter { it.allShows.isNotEmpty() }
            if (showSeries.isEmpty()) {
                tracklistFeedAdapter.submitList(
                    listOf(RevampedFeedRow.EmptyMessage(context.getString(R.string.hub_empty_tracklist_shows)))
                )
                return
            }
            rows.add(RevampedFeedRow.Eyebrow(context.getString(R.string.hub_eyebrow_series)))
            for ((idx, series) in showSeries.withIndex()) {
                if (idx > 0) rows.add(RevampedFeedRow.Divider("tls_div_${series.groupId}"))
                val hasBoth = series.podcastShows.isNotEmpty() && series.talkShows.isNotEmpty()
                val subLeft = when {
                    hasBoth -> context.getString(R.string.hub_sub_podcasts_and_talk)
                    series.podcastShows.isNotEmpty() -> context.getString(R.string.hub_sub_podcasts)
                    else -> context.getString(R.string.hub_sub_talk_radio)
                }
                val totalShows = series.allShows.size
                val showWord = if (totalShows == 1) "Show" else "Shows"
                rows.add(
                    RevampedFeedRow.SeriesHeader(
                        groupId = series.groupId,
                        seriesName = series.seriesName,
                        subLeft = subLeft,
                        subRight = "$totalShows $showWord",
                        drillDownMode = RevampedDrillDownMode.TRACKLIST_PODCAST_TALK
                    )
                )
                val preview = series.allShows.take(6).map { show ->
                    buildShowGridCard(
                        stablePrefix = "tls",
                        show = show,
                        series = series,
                        isActive = activeShowId == show.showBrowseId,
                        isPlaying = playing
                    )
                }
                appendPairs(rows, "tls_${series.groupId}", preview)
                if (totalShows > 6 || hasBoth) {
                    rows.add(RevampedFeedRow.MorePill(series.groupId, RevampedDrillDownMode.TRACKLIST_PODCAST_TALK))
                }
            }
        }
        tracklistFeedAdapter.submitList(rows)
    }

    fun openDrillDown(groupId: String, mode: RevampedDrillDownMode, anchorView: View? = null) {
        val series = seriesMap[groupId] ?: return
        val wasClosed = binding.drillDownLayer.visibility != View.VISIBLE
        openDrillDownGroupId = groupId
        openDrillDownMode = mode
        pendingStaggerDrillDown = wasClosed

        if (mode != RevampedDrillDownMode.RADIO && !series.tracklistLoaded) {
            fetchTracklistForSeries(groupId, series.seriesName, force = true)
        }

        renderDrillDown(groupId, mode)

        if (wasClosed) {
            RevampedMotionHelper.animateAnchoredOpen(
                overlay = binding.drillDownLayer,
                anchorView = anchorView,
                underlyingView = binding.hubMainLayer
            )
            syncHeaderAlternator()
        }
        binding.drillDownRecycler.scrollToPosition(0)
    }

    private fun closeDrillDown() {
        openDrillDownGroupId = null
        openDrillDownMode = null
        RevampedMotionHelper.animateAnchoredClose(
            overlay = binding.drillDownLayer,
            underlyingView = binding.hubMainLayer
        ) {
            syncHeaderAlternator()
        }
    }

    private fun buildRadioGridCard(
        stablePrefix: String,
        st: RevampedLiveStationItem,
        series: RevampedSeriesCatalog,
        isActive: Boolean,
        isPlaying: Boolean
    ): RevampedGridCard {
        val (cleanTitle, isEpisodic) = RevampedHubLogic.parseEpisodicStationTitle(st.stationName)
        val genreLine = st.genre.ifBlank {
            if (st.isTalkStation) "Talk Radio" else "Live Radio"
        }
        val hostLine = RevampedHubLogic.formatHostLine(st.djHost, st.isTalkStation)
        return RevampedGridCard(
            stableKey = "$stablePrefix|${st.mediaId}",
            title = cleanTitle,
            subtitle = genreLine,
            metaLine = hostLine,
            seriesName = st.seriesName,
            iconUri = st.iconUri,
            fallbackIconRes = if (st.isTalkStation) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
            showLiveDot = false,
            isEpisodic = isEpisodic,
            activeBadgeText = "On Air",
            isActive = isActive,
            isPlaying = isPlaying,
            payload = st,
            seriesSubEra = st.seriesSubEra.ifBlank { series.seriesSubEra },
            seriesFormat = st.seriesFormat.ifBlank { series.seriesFormat },
            mediaId = st.mediaId
        )
    }

    private fun buildTracklistMusicGridCard(
        stablePrefix: String,
        st: RevampedTracklistStationItem,
        series: RevampedSeriesCatalog,
        isActive: Boolean,
        isPlaying: Boolean
    ): RevampedGridCard {
        val (cleanTitle, isEpisodic) = RevampedHubLogic.parseEpisodicStationTitle(st.stationName)
        val genreLine = RevampedHubLogic.formatGenreTitleCase(st.genre).ifBlank {
            when (st.sectionKind) {
                "MIX" -> "Club Mix"
                "AMBIENT" -> "Ambient"
                else -> "Music"
            }
        }
        val trackCountLine = if (st.trackCount > 0) {
            if (st.trackCount == 1) "1 Track" else "${st.trackCount} Tracks"
        } else {
            st.subtitle
        }
        return RevampedGridCard(
            stableKey = "$stablePrefix|${st.stationBrowseId}",
            title = cleanTitle,
            subtitle = genreLine,
            metaLine = trackCountLine,
            seriesName = st.seriesName,
            iconUri = st.iconUri,
            fallbackIconRes = R.drawable.ic_revamped_music_note_20,
            showLiveDot = false,
            isEpisodic = isEpisodic,
            activeBadgeText = "Playing",
            isActive = isActive,
            isPlaying = isPlaying,
            payload = st,
            seriesSubEra = st.seriesSubEra.ifBlank { series.seriesSubEra },
            seriesFormat = st.seriesFormat.ifBlank { series.seriesFormat },
            mediaId = st.rawStationId
        )
    }

    private fun buildShowGridCard(
        stablePrefix: String,
        show: RevampedShowItem,
        series: RevampedSeriesCatalog,
        isActive: Boolean,
        isPlaying: Boolean,
        includeRuntime: Boolean = show.totalDurationSec > 0
    ): RevampedGridCard {
        val (cleanTitle, isEpisodic) = RevampedHubLogic.parseEpisodicStationTitle(show.title)
        val hostOrNetwork = if (show.host.isNotBlank()) {
            RevampedHubLogic.formatHostLine(show.host, isTalkStation = true)
        } else {
            show.networkLabel.ifBlank {
                if (show.isPodcast) "Podcast Series" else "Talk Radio"
            }
        }
        val epMeta = RevampedHubLogic.formatShowCardSubtitle(
            isPodcast = show.isPodcast,
            networkLabel = show.networkLabel,
            episodeCount = show.episodeCount,
            totalDurationSec = show.totalDurationSec,
            includeRuntime = includeRuntime
        )
        return RevampedGridCard(
            stableKey = "$stablePrefix|${show.showBrowseId}",
            title = cleanTitle,
            subtitle = hostOrNetwork,
            metaLine = epMeta,
            seriesName = show.seriesName,
            iconUri = show.iconUri,
            fallbackIconRes = if (show.isPodcast) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
            showLiveDot = false,
            isEpisodic = isEpisodic,
            activeBadgeText = "Playing",
            isActive = isActive,
            isPlaying = isPlaying,
            payload = show,
            seriesSubEra = show.seriesSubEra.ifBlank { series.seriesSubEra },
            seriesFormat = show.seriesFormat.ifBlank { series.seriesFormat },
            mediaId = show.showBrowseId
        )
    }

    private fun renderDrillDown(groupId: String, mode: RevampedDrillDownMode) {
        val series = seriesMap[groupId] ?: return
        val (cleanSeriesTitle, modeTag) = RevampedHubLogic.parseSeriesHeaderTitleAndTag(series.seriesName)
        val tagPrefix = if (modeTag.isNotEmpty()) "$modeTag • " else ""
        binding.drillDownTitle.text = cleanSeriesTitle

        val rows = ArrayList<RevampedFeedRow>()
        val playing = currentPlaybackState.isPlaying

        when (mode) {
            RevampedDrillDownMode.RADIO -> {
                val count = series.liveStations.size
                binding.drillDownSubtitle.text = "${tagPrefix}Live Radio • $count ${if (count == 1) "Station" else "Stations"}"
                val activeId = activeLiveStationId()
                val cards = series.liveStations.map { st ->
                    buildRadioGridCard(
                        stablePrefix = "dd_r",
                        st = st,
                        series = series,
                        isActive = activeId == st.mediaId,
                        isPlaying = playing
                    )
                }
                appendPairs(rows, "dd_radio_$groupId", cards)
            }

            RevampedDrillDownMode.TRACKLIST_MUSIC -> {
                val musicCount = series.musicStations.size
                val collectionCount = series.clubMixes.size + series.ambientCollections.size
                binding.drillDownSubtitle.text = RevampedHubLogic.formatTracklistMusicDrillDownSubtitle(
                    tagPrefix = tagPrefix,
                    musicStationCount = musicCount,
                    collectionCount = collectionCount
                )
                val activeStId = activeTracklistStationId()
                if (series.musicStations.isNotEmpty()) {
                    val cards = series.musicStations.map { st ->
                        buildTracklistMusicGridCard(
                            stablePrefix = "dd_m",
                            st = st,
                            series = series,
                            isActive = activeStId == st.rawStationId,
                            isPlaying = playing
                        )
                    }
                    appendPairs(rows, "dd_music_$groupId", cards)
                }
                if (series.clubMixes.isNotEmpty()) {
                    if (rows.isNotEmpty()) rows.add(RevampedFeedRow.Divider("dd_mix_div_$groupId"))
                    rows.add(
                        RevampedFeedRow.SectionHeader(
                            key = "dd_mix_hdr_$groupId",
                            title = context.getString(R.string.hub_sub_club_mixes),
                            countLabel = "${series.clubMixes.size} ${if (series.clubMixes.size == 1) "Mix" else "Mixes"}",
                            iconRes = R.drawable.ic_revamped_music_note_20,
                            iconTintColor = RevampedBrandPalette.VIOLET
                        )
                    )
                    val cards = series.clubMixes.map { st ->
                        buildTracklistMusicGridCard(
                            stablePrefix = "dd_mix",
                            st = st,
                            series = series,
                            isActive = activeStId == st.rawStationId,
                            isPlaying = playing
                        )
                    }
                    appendPairs(rows, "dd_mix_$groupId", cards)
                }
                if (series.ambientCollections.isNotEmpty()) {
                    if (rows.isNotEmpty()) rows.add(RevampedFeedRow.Divider("dd_amb_div_$groupId"))
                    rows.add(
                        RevampedFeedRow.SectionHeader(
                            key = "dd_amb_hdr_$groupId",
                            title = context.getString(R.string.hub_sub_ambient_venue),
                            countLabel = "${series.ambientCollections.size} ${if (series.ambientCollections.size == 1) "Set" else "Sets"}",
                            iconRes = R.drawable.ic_revamped_radio_20,
                            iconTintColor = RevampedBrandPalette.PINK
                        )
                    )
                    val cards = series.ambientCollections.map { st ->
                        buildTracklistMusicGridCard(
                            stablePrefix = "dd_amb",
                            st = st,
                            series = series,
                            isActive = activeStId == st.rawStationId,
                            isPlaying = playing
                        )
                    }
                    appendPairs(rows, "dd_amb_$groupId", cards)
                }
            }

            RevampedDrillDownMode.TRACKLIST_PODCAST_TALK -> {
                val totalShows = series.allShows.size
                val label = when {
                    series.talkShows.isNotEmpty() && series.podcastShows.isNotEmpty() -> "Talk Radio & Podcasts"
                    series.podcastShows.isNotEmpty() -> "Podcasts"
                    else -> "Talk Radio"
                }
                binding.drillDownSubtitle.text = "$tagPrefix$label • $totalShows ${if (totalShows == 1) "Show" else "Shows"}"
                val activeShowId = activeTracklistShowBrowseId()

                if (series.talkShows.isNotEmpty()) {
                    rows.add(
                        RevampedFeedRow.SectionHeader(
                            key = "dd_talk_hdr_$groupId",
                            title = context.getString(R.string.hub_sub_talk_radio),
                            countLabel = "${series.talkShows.size} ${if (series.talkShows.size == 1) "Show" else "Shows"}",
                            iconRes = R.drawable.ic_revamped_radio_20,
                            iconTintColor = RevampedBrandPalette.VIOLET
                        )
                    )
                    val cards = series.talkShows.map { show ->
                        buildShowGridCard(
                            stablePrefix = "dd_talk",
                            show = show,
                            series = series,
                            isActive = activeShowId == show.showBrowseId,
                            isPlaying = playing,
                            includeRuntime = false
                        )
                    }
                    appendPairs(rows, "dd_talk_$groupId", cards)
                }

                if (series.podcastShows.isNotEmpty()) {
                    if (rows.isNotEmpty()) rows.add(RevampedFeedRow.Divider("dd_pod_div_$groupId"))
                    rows.add(
                        RevampedFeedRow.SectionHeader(
                            key = "dd_pod_hdr_$groupId",
                            title = context.getString(R.string.hub_sub_podcasts),
                            countLabel = "${series.podcastShows.size} ${if (series.podcastShows.size == 1) "Show" else "Shows"}",
                            iconRes = R.drawable.ic_revamped_mic_20,
                            iconTintColor = RevampedBrandPalette.PINK
                        )
                    )
                    val cards = series.podcastShows.map { show ->
                        buildShowGridCard(
                            stablePrefix = "dd_pod",
                            show = show,
                            series = series,
                            isActive = activeShowId == show.showBrowseId,
                            isPlaying = playing,
                            includeRuntime = true
                        )
                    }
                    appendPairs(rows, "dd_pod_$groupId", cards)
                }
            }
        }
        val shouldStagger = pendingStaggerDrillDown && rows.isNotEmpty()
        pendingStaggerDrillDown = false
        drillDownAdapter.submitList(rows) {
            if (shouldStagger) {
                RevampedMotionHelper.runStaggeredListEntrance(binding.drillDownRecycler)
            }
        }
    }

    private fun appendPairs(out: MutableList<RevampedFeedRow>, prefix: String, cards: List<RevampedGridCard>) {
        var i = 0
        while (i < cards.size) {
            val left = cards[i]
            val right = cards.getOrNull(i + 1)
            out.add(RevampedFeedRow.CardPair("${prefix}_$i", left, right))
            i += 2
        }
    }

    private fun handleGridCardClick(card: RevampedGridCard, anchorView: View?) {
        when (val payload = card.payload) {
            is RevampedLiveStationItem -> tuneLiveStation(payload)
            is RevampedTracklistStationItem -> openMusicStation(payload, anchorView)
            is RevampedShowItem -> openShow(payload, anchorView)
        }
    }

    private fun handleGridCardLongClick(card: RevampedGridCard) {
        when (val payload = card.payload) {
            is RevampedLiveStationItem -> buildItemTargetForLiveStation(payload)?.let { onCustomizeItem?.invoke(it) }
            is RevampedTracklistStationItem -> buildItemTargetForTracklistStation(payload)?.let { onCustomizeItem?.invoke(it) }
            is RevampedShowItem -> buildItemTargetForShow(payload)?.let { onCustomizeItem?.invoke(it) }
        }
    }

    private fun buildFallbackKeySpecs(series: RevampedSeriesCatalog): List<RadioConfKeySpec> {
        val out = ArrayList<RadioConfKeySpec>(series.liveStations.size + series.allShows.size + 4)
        val seen = HashSet<String>()
        for (st in series.liveStations) {
            val k = st.radioConfKey.ifBlank { RadioConfIni.normalizeEntryKey(st.stationName) }
            if (k.isNotEmpty() && seen.add(k)) out.add(RadioConfKeySpec(k, st.stationName))
        }
        for (show in series.allShows) {
            val k = show.radioConfKey.ifBlank { RadioConfIni.normalizeEntryKey(show.title) }
            if (k.isNotEmpty() && seen.add(k)) out.add(RadioConfKeySpec(k, show.title))
        }
        for (mix in series.clubMixes) {
            val k = mix.radioConfKey.ifBlank { RadioConfIni.normalizeEntryKey(mix.stationName) }
            if (k.isNotEmpty() && seen.add(k)) out.add(RadioConfKeySpec(k, mix.stationName))
        }
        return out
    }

    fun buildSeriesCustomizationTarget(groupId: String): SeriesCustomizationTarget? {
        val series = seriesMap[groupId] ?: return null
        if (series.folderUri.isBlank()) return null
        val seenKeys = HashSet<String>()
        val items = ArrayList<ItemCustomizationTarget>()
        for (st in series.liveStations) {
            val t = buildItemTargetForLiveStation(st) ?: continue
            if (seenKeys.add("${t.folderUri}|${t.entryKey}")) items.add(t)
        }
        for (show in series.allShows) {
            val t = buildItemTargetForShow(show) ?: continue
            if (seenKeys.add("${t.folderUri}|${t.entryKey}")) items.add(t)
        }
        for (mix in series.clubMixes) {
            val t = buildItemTargetForTracklistStation(mix) ?: continue
            if (seenKeys.add("${t.folderUri}|${t.entryKey}")) items.add(t)
        }
        return SeriesCustomizationTarget(
            groupId = series.owningGroupId.ifBlank { series.groupId },
            seriesId = series.seriesId.ifBlank {
                RadioConfIni.canonicalSeriesId(seriesSubEra = series.seriesSubEra, formatType = series.seriesFormat)
            },
            folderUri = series.folderUri,
            currentDisplayName = series.seriesName,
            baseDisplayName = series.baseDisplayName.ifBlank { series.seriesName },
            customDisplayName = series.customDisplayName,
            currentLogoUri = series.logoUri,
            iconFolder = series.iconFolder.ifBlank { RadioConfIni.DEFAULT_ICON_FOLDER },
            radioConfUri = series.radioConfUri,
            seriesSubEra = series.seriesSubEra,
            seriesFormat = series.seriesFormat,
            fallbackKeySpecs = buildFallbackKeySpecs(series),
            episodicGroupId = series.episodicOwningGroupId,
            episodicSeriesId = series.episodicOwningSeriesId,
            episodicFolderUri = series.episodicOwningFolderUri,
            episodicIconFolder = series.episodicOwningIconFolder.ifBlank { RadioConfIni.DEFAULT_ICON_FOLDER },
            episodicRadioConfUri = series.episodicOwningRadioConfUri,
            items = items
        )
    }

    fun buildItemTargetForLiveStation(station: RevampedLiveStationItem): ItemCustomizationTarget? {
        val series = seriesMap[station.groupId] ?: return null
        val effectiveFolderUri = station.owningFolderUri.ifBlank { series.folderUri }
        if (effectiveFolderUri.isBlank()) return null
        val key = station.radioConfKey.ifBlank { RadioConfIni.normalizeEntryKey(station.stationName) }
        return ItemCustomizationTarget(
            groupId = station.owningGroupId.ifBlank { series.owningGroupId.ifBlank { series.groupId } },
            seriesId = station.owningSeriesId.ifBlank {
                series.seriesId.ifBlank {
                    RadioConfIni.canonicalSeriesId(seriesSubEra = series.seriesSubEra, formatType = series.seriesFormat)
                }
            },
            folderUri = effectiveFolderUri,
            seriesName = series.seriesName,
            entryKey = key,
            itemTitle = station.stationName,
            itemKindLabel = if (station.isTalkStation) "Talk Radio" else "Radio Station",
            currentIconUri = station.iconUri,
            fallbackIconRes = if (station.isTalkStation) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
            iconFolder = station.owningIconFolder.ifBlank { series.iconFolder.ifBlank { RadioConfIni.DEFAULT_ICON_FOLDER } },
            radioConfUri = station.owningRadioConfUri ?: series.radioConfUri,
            seriesSubEra = station.seriesSubEra.ifBlank { series.seriesSubEra },
            seriesFormat = station.seriesFormat.ifBlank { series.seriesFormat },
            mediaId = station.mediaId,
            fallbackKeySpecs = buildFallbackKeySpecs(series)
        )
    }

    fun buildItemTargetForTracklistStation(station: RevampedTracklistStationItem): ItemCustomizationTarget? {
        val series = seriesMap[station.groupId] ?: return null
        val liveMatch = series.liveStations.find { it.mediaId == station.rawStationId }
        val effectiveFolderUri = liveMatch?.owningFolderUri?.takeIf { it.isNotBlank() } ?: series.folderUri
        if (effectiveFolderUri.isBlank()) return null
        val key = station.radioConfKey
            .ifBlank { liveMatch?.radioConfKey.orEmpty() }
            .ifBlank { RadioConfIni.normalizeEntryKey(station.stationName) }
        val kindLabel = when (station.sectionKind) {
            "MIX" -> "Club Mix"
            "AMBIENT" -> "Ambient Set"
            else -> "Radio Station"
        }
        return ItemCustomizationTarget(
            groupId = liveMatch?.owningGroupId?.takeIf { it.isNotBlank() }
                ?: series.owningGroupId.ifBlank { series.groupId },
            seriesId = liveMatch?.owningSeriesId?.takeIf { it.isNotBlank() }
                ?: series.seriesId.ifBlank {
                    RadioConfIni.canonicalSeriesId(seriesSubEra = series.seriesSubEra, formatType = series.seriesFormat)
                },
            folderUri = effectiveFolderUri,
            seriesName = series.seriesName,
            entryKey = key,
            itemTitle = station.stationName,
            itemKindLabel = kindLabel,
            currentIconUri = station.iconUri ?: liveMatch?.iconUri,
            fallbackIconRes = R.drawable.ic_revamped_music_note_20,
            iconFolder = liveMatch?.owningIconFolder?.takeIf { it.isNotBlank() }
                ?: series.iconFolder.ifBlank { RadioConfIni.DEFAULT_ICON_FOLDER },
            radioConfUri = liveMatch?.owningRadioConfUri ?: series.radioConfUri,
            seriesSubEra = station.seriesSubEra.ifBlank { series.seriesSubEra },
            seriesFormat = station.seriesFormat.ifBlank { series.seriesFormat },
            mediaId = station.rawStationId,
            fallbackKeySpecs = buildFallbackKeySpecs(series)
        )
    }

    fun buildItemTargetForShow(show: RevampedShowItem): ItemCustomizationTarget? {
        val series = seriesMap[show.groupId] ?: return null
        val key = show.radioConfKey.ifBlank { RadioConfIni.normalizeEntryKey(show.title) }
        val isCombined = Rpf3CombineMode.isCombinedGroupId(series.groupId)
        val routeToEpisodic = isCombined &&
            series.episodicOwningFolderUri.isNotBlank() &&
            Rpf3CombineMode.resolveOwningOriginForEntryKey(key) == com.sc.gtradio.media.rpf3.Rpf3ContentOrigin.EPISODIC
        val effectiveFolderUri = show.owningFolderUri.ifBlank {
            if (routeToEpisodic) series.episodicOwningFolderUri else series.folderUri
        }
        if (effectiveFolderUri.isBlank()) return null
        val effectiveGroupId = show.owningGroupId.ifBlank {
            if (routeToEpisodic) series.episodicOwningGroupId.ifBlank { series.groupId }
            else series.owningGroupId.ifBlank { series.groupId }
        }
        val effectiveSeriesId = show.owningSeriesId.ifBlank {
            if (routeToEpisodic) series.episodicOwningSeriesId.ifBlank { "gen3_eflc" }
            else series.seriesId.ifBlank {
                RadioConfIni.canonicalSeriesId(seriesSubEra = series.seriesSubEra, formatType = series.seriesFormat)
            }
        }
        val effectiveIconFolder = show.owningIconFolder.ifBlank {
            if (routeToEpisodic) series.episodicOwningIconFolder else series.iconFolder
        }.ifBlank { RadioConfIni.DEFAULT_ICON_FOLDER }
        val effectiveConfUri = show.owningRadioConfUri ?: if (routeToEpisodic) {
            series.episodicOwningRadioConfUri
        } else {
            series.radioConfUri
        }
        return ItemCustomizationTarget(
            groupId = effectiveGroupId,
            seriesId = effectiveSeriesId,
            folderUri = effectiveFolderUri,
            seriesName = series.seriesName,
            entryKey = key,
            itemTitle = show.title,
            itemKindLabel = if (show.isPodcast) "Podcast" else "Talk Radio",
            currentIconUri = show.iconUri,
            fallbackIconRes = if (show.isPodcast) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
            iconFolder = effectiveIconFolder,
            radioConfUri = effectiveConfUri,
            seriesSubEra = show.seriesSubEra.ifBlank { series.seriesSubEra },
            seriesFormat = show.seriesFormat.ifBlank { series.seriesFormat },
            mediaId = show.showBrowseId,
            fallbackKeySpecs = buildFallbackKeySpecs(series)
        )
    }

    /**
     * Immediately refreshes a single customized series in memory & re-fetches its children from
     * the live service (zero SAF rescan!).
     */
    fun refreshSeriesAfterCustomization(
        groupId: String,
        newDisplayName: String? = null,
        updateDisplayName: Boolean = false,
        newLogoUri: Uri? = null,
        updateLogo: Boolean = false
    ) {
        val resolvedEntry = seriesMap[groupId]?.let { groupId to it }
            ?: seriesMap.entries.firstOrNull { (_, s) ->
                s.owningGroupId == groupId || s.episodicOwningGroupId == groupId
            }?.let { it.key to it.value }
            ?: return
        val activeGroupId = resolvedEntry.first
        val cur = resolvedEntry.second
        val effectiveName = if (updateDisplayName && !newDisplayName.isNullOrBlank()) newDisplayName else cur.seriesName
        seriesMap[activeGroupId] = cur.copy(
            seriesName = effectiveName,
            customDisplayName = if (updateDisplayName) {
                newDisplayName?.takeIf { it.isNotBlank() && it != cur.baseDisplayName }
            } else {
                cur.customDisplayName
            },
            logoUri = if (updateLogo) newLogoUri else cur.logoUri
        )
        fetchedLiveGroups.remove(activeGroupId)
        fetchedTracklistGroups.remove(activeGroupId)
        scope.launch {
            delay(80L)
            fetchLiveStationsForSeries(activeGroupId, effectiveName)
            fetchTracklistForSeries(activeGroupId, effectiveName, force = true)
        }
        persistHydratedSessionCache()
        scheduleRenderVisibleSurfaces()
    }

    private fun tuneLiveStation(
        station: RevampedLiveStationItem,
        syncBadge: LiveOnAirBadgeState? = null
    ) {
        musicServiceConnection.sendCommand(
            "setActiveStationGroupId",
            Bundle().apply {
                putString("stationGroupId", station.groupId)
                putString("groupName", station.seriesName)
            }
        )
        musicServiceConnection.transportControls.playFromMediaId(
            station.mediaId,
            Bundle().apply {
                putString("stationGroupId", station.groupId)
                putString("groupName", station.seriesName)
                if (syncBadge != null && syncBadge.isExpanded) {
                    putString(TracklistContract.EXTRA_SYNC_TRACK_TITLE, syncBadge.primaryLine)
                    putString(TracklistContract.EXTRA_SYNC_TRACK_ARTIST, syncBadge.secondaryLine)
                    putLong(TracklistContract.EXTRA_SYNC_OFFSET_MS, syncBadge.offsetMs)
                }
            }
        )
    }

    private fun openMusicStation(station: RevampedTracklistStationItem, anchorView: View? = null) {
        val hook = onOpenMusicStationDetail
        if (hook != null) {
            hook.invoke(station, anchorView)
            return
        }
        musicServiceConnection.fetchChildrenOnce(station.stationBrowseId, onResult = { songs ->
            val first = songs.firstOrNull() ?: return@fetchChildrenOnce
            musicServiceConnection.transportControls.playFromMediaId(first.mediaId, null)
        })
    }

    private fun openShow(show: RevampedShowItem, anchorView: View? = null) {
        val hook = onOpenShowDetail
        if (hook != null) {
            hook.invoke(show, anchorView)
            return
        }
        musicServiceConnection.fetchChildrenOnce(show.showBrowseId, onResult = { episodes ->
            val first = episodes.firstOrNull() ?: return@fetchChildrenOnce
            musicServiceConnection.transportControls.playFromMediaId(first.mediaId, null)
        })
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

    private fun activeLiveStationId(): String? {
        if (isCurrentModeTracklist()) return null
        val extrasStId = currentSessionExtras?.getString(TracklistContract.EXTRA_STATION_ID)?.takeIf { it.isNotBlank() }
        val metaId = currentNowPlaying.mediaId?.takeIf { it.isNotBlank() }
        return if (currentPlaybackState.isPlaying || !metaId.isNullOrBlank()) extrasStId ?: metaId else null
    }

    private fun activeTracklistStationId(): String? {
        if (!isCurrentModeTracklist()) return null
        val mId = currentNowPlaying.mediaId.orEmpty()
        if (mId.startsWith(TracklistContract.SONG_PREFIX)) {
            return TracklistContract.parseSongMediaId(mId)?.first
                ?: mId.removePrefix(TracklistContract.SONG_PREFIX).substringBefore("::")
        }
        return currentSessionExtras?.getString(TracklistContract.EXTRA_STATION_ID)?.takeIf { it.isNotBlank() }
    }

    private fun activeTracklistShowBrowseId(): String? {
        if (!isCurrentModeTracklist()) return null
        val mId = currentNowPlaying.mediaId.orEmpty()
        return when {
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
            else -> null
        }
    }

    private fun updateMiniPlayerUi() {
        val mId = currentNowPlaying.mediaId
        val hasPlayback = !mId.isNullOrBlank() || currentPlaybackState.isPlaying
        if (!hasPlayback) {
            if (isMiniPlayerVisible) {
                isMiniPlayerVisible = false
                binding.miniPlayerContainer.visibility = View.GONE
                syncScrollableBottomPadding()
            }
            return
        }

        if (!isMiniPlayerVisible) {
            isMiniPlayerVisible = true
            binding.miniPlayerContainer.visibility = View.VISIBLE
            binding.miniPlayerContainer.alpha = 0f
            binding.miniPlayerContainer.translationY = 40f * density
            binding.miniPlayerContainer.animate().alpha(1f).setDuration(200L).start()
            SpringAnimation(binding.miniPlayerContainer, DynamicAnimation.TRANSLATION_Y, 0f).apply {
                spring.dampingRatio = 0.72f
                spring.stiffness = 340f
                start()
            }
            syncScrollableBottomPadding()
        }

        val title = currentNowPlaying.title?.toString()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.nothing_playing)
        val isTracklist = isCurrentModeTracklist()
        val (isTalk, isPodcast) = resolveSpokenWordFlags()

        val stationLabel = currentNowPlaying.stationName?.takeIf { it.isNotBlank() }
            ?: currentNowPlaying.albumTitle?.toString()?.takeIf { it.isNotBlank() }
            ?: currentNowPlaying.groupName?.takeIf { it.isNotBlank() }
            ?: ""
        val artist = currentNowPlaying.artist?.toString()?.trim().orEmpty()
        val showHost = currentNowPlaying.extras?.getString(TracklistContract.EXTRA_SHOW_HOST)?.trim().orEmpty()
        val showTitle = currentNowPlaying.albumTitle?.toString()?.trim().orEmpty()

        binding.miniPlayerTitle.text = title
        binding.miniPlayerSubtitle.text = RevampedHubLogic.formatMiniPlayerSubtitle(
            isTracklist = isTracklist,
            isTalkOrPodcast = isTalk || isPodcast,
            artist = artist,
            host = showHost,
            showTitle = showTitle,
            stationName = stationLabel
        )
        binding.miniPlayerPlayPauseBtn.setImageResource(
            if (currentPlaybackState.isPlaying) R.drawable.pause_24px else R.drawable.play_arrow_24px
        )

        // Artwork: enforce explicit rounded-corner clip, preserve resolved show/station iconUri,
        // and immediately clear stale Tracklist song covers on track switch.
        RevampedArtworkLoader.applyRoundedCornerClip(binding.miniPlayerArt, 12f)
        val trackKey = "${mId.orEmpty()}|$title|$artist"
        val trackChanged = trackKey != lastMiniPlayerTrackKey
        if (trackChanged) {
            lastMiniPlayerTrackKey = trackKey
            miniPlayerArtJob?.cancel()
            miniPlayerArtJob = null
        }

        val isSong = currentNowPlaying.extras?.getBoolean("is_song", false) == true || currentNowPlaying.trackNumber == 1
        val albumArtPref = PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean("download_album_art_enabled", true)
        val isPlaceholder = currentNowPlaying.extras?.getBoolean("is_placeholder_art", false) == true
        val artUri = currentNowPlaying.artworkUri

        fun applyMiniFallback() {
            val pad = (10f * density).roundToInt()
            binding.miniPlayerArt.setBackgroundResource(R.drawable.bg_revamped_icon_tile)
            binding.miniPlayerArt.setPadding(pad, pad, pad, pad)
            binding.miniPlayerArt.scaleType = ImageView.ScaleType.CENTER_INSIDE
            binding.miniPlayerArt.setImageResource(
                if (isPodcast || isTalk) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20
            )
            ImageViewCompat.setImageTintList(
                binding.miniPlayerArt,
                ColorStateList.valueOf(Color.parseColor("#E9D5FF"))
            )
        }

        fun applyMiniBitmap(bmp: android.graphics.Bitmap, cachedAnalysis: com.sc.gtradio.media.core.ArtworkEdgeAnalysis? = null) {
            val analysis = cachedAnalysis ?: RevampedArtworkLoader.analyzeBitmap(bmp)
            RevampedArtworkLoader.applySmartFit(
                imageView = binding.miniPlayerArt,
                bitmap = bmp,
                analysis = analysis,
                isWideHeader = false,
                squareCutoutPadDp = 3.5f,
                cornerRadiusDp = 12f
            )
        }

        val cachedSongEntry = if (isSong && !isTalk && !isPodcast && albumArtPref && artist.isNotBlank()) {
            RevampedArtworkLoader.getCached("song|${AlbumArtDownloader.cacheKey(artist, title)}")
        } else null
        val cachedSongArt = cachedSongEntry?.bitmap
            ?: if (isSong && !isTalk && !isPodcast && albumArtPref && artist.isNotBlank()) {
                AlbumArtDownloader.getMemoryCachedAlbumArt(artist, title)
            } else null
        val cachedUriEntry = if (cachedSongArt == null) RevampedArtworkLoader.findCachedByUri(artUri) else null
        val rawMetaArtBytes = if (!isPlaceholder) currentNowPlaying.artworkData?.takeIf { it.isNotEmpty() } else null
        val metaArtKey = if (rawMetaArtBytes != null) "meta_bytes|${rawMetaArtBytes.contentHashCode()}" else null
        val cachedMetaEntry = if (cachedSongArt == null && cachedUriEntry == null && metaArtKey != null) {
            RevampedArtworkLoader.getCached(metaArtKey)
        } else null

        when {
            cachedSongArt != null -> {
                RevampedArtworkLoader.clearViewTag(binding.miniPlayerArt)
                applyMiniBitmap(cachedSongArt, cachedSongEntry?.analysis)
            }
            cachedMetaEntry != null -> {
                RevampedArtworkLoader.clearViewTag(binding.miniPlayerArt)
                applyMiniBitmap(cachedMetaEntry.bitmap, cachedMetaEntry.analysis)
            }
            cachedUriEntry != null -> {
                RevampedArtworkLoader.clearViewTag(binding.miniPlayerArt)
                applyMiniBitmap(cachedUriEntry.bitmap, cachedUriEntry.analysis)
            }
            rawMetaArtBytes != null && metaArtKey != null -> {
                // Decode embedded metadata JPEG off the Main thread to prevent ActivityThread$H msg 159 stalls
                if (trackChanged) {
                    RevampedArtworkLoader.clearViewTag(binding.miniPlayerArt)
                    applyMiniFallback()
                }
                miniPlayerArtJob?.cancel()
                val expectedKey = trackKey
                val bytesRef = rawMetaArtBytes
                miniPlayerArtJob = scope.launch(Dispatchers.IO) {
                    val bmp = runCatching {
                        android.graphics.BitmapFactory.decodeByteArray(bytesRef, 0, bytesRef.size)
                    }.getOrNull()
                    if (bmp != null && !bmp.isRecycled) {
                        val analysis = RevampedArtworkLoader.analyzeBitmap(bmp)
                        RevampedArtworkLoader.putCached(metaArtKey, bmp, analysis)
                        withContext(Dispatchers.Main.immediate) {
                            if (lastMiniPlayerTrackKey == expectedKey) {
                                RevampedArtworkLoader.clearViewTag(binding.miniPlayerArt)
                                applyMiniBitmap(bmp, analysis)
                            }
                        }
                    }
                }
            }
            artUri != null -> {
                RevampedArtworkLoader.bindStationOrShowIcon(
                    imageView = binding.miniPlayerArt,
                    scope = scope,
                    explicitUri = artUri,
                    seriesName = currentNowPlaying.groupName.orEmpty(),
                    label = showTitle.ifBlank { stationLabel.ifBlank { title } },
                    fallbackRes = if (isPodcast || isTalk) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
                    maxDimPx = RevampedArtworkLoader.TARGET_TILE_DIM_PX,
                    mediaId = mId,
                    cornerRadiusDp = 12f
                )
            }
            else -> {
                RevampedArtworkLoader.clearViewTag(binding.miniPlayerArt)
                applyMiniFallback()
            }
        }

        // If Tracklist music song cover wasn't in RAM yet, check disk cache asynchronously without keeping old song art
        if (isSong && !isTalk && !isPodcast && albumArtPref && cachedSongArt == null && rawMetaArtBytes == null && artist.isNotBlank() && title.isNotBlank()) {
            miniPlayerArtJob?.cancel()
            val expectedKey = trackKey
            miniPlayerArtJob = scope.launch(Dispatchers.IO) {
                val diskArt = AlbumArtDownloader.getCachedAlbumArt(context.applicationContext, artist, title)
                if (diskArt != null && !diskArt.isRecycled) {
                    RevampedArtworkLoader.putCached("song|${AlbumArtDownloader.cacheKey(artist, title)}", diskArt)
                    withContext(Dispatchers.Main.immediate) {
                        if (lastMiniPlayerTrackKey == expectedKey) {
                            RevampedArtworkLoader.clearViewTag(binding.miniPlayerArt)
                            applyMiniBitmap(diskArt)
                        }
                    }
                }
            }
        }

        // Strict Mode Distinction: NO progress bar in Live Radio; slim 3dp bar in Tracklist / Podcast
        binding.miniPlayerProgressTrack.visibility = if (isTracklist) View.VISIBLE else View.GONE
        if (isTracklist) {
            updateMiniPlayerProgressBar()
        }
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

    private fun updateMiniPlayerProgressBar() {
        val trackW = binding.miniPlayerProgressTrack.width
        if (trackW <= 0) {
            binding.miniPlayerProgressTrack.post { updateMiniPlayerProgressBar() }
            return
        }
        val dur = musicServiceConnection.durationMs()
        val pos = musicServiceConnection.currentPositionMs()
        val frac = if (dur > 0L) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
        val targetW = (trackW * frac).roundToInt()
        val lp = binding.miniPlayerProgressFill.layoutParams
        if (lp.width != targetW) {
            lp.width = targetW
            binding.miniPlayerProgressFill.layoutParams = lp
        }
    }

    private fun syncProgressTicker() {
        val shouldTick = isResumed && isMiniPlayerVisible && isCurrentModeTracklist() && currentPlaybackState.isPlaying
        if (shouldTick) {
            if (progressTickerJob?.isActive != true) {
                progressTickerJob = scope.launch {
                    while (isActive) {
                        updateMiniPlayerProgressBar()
                        delay(500L)
                    }
                }
            }
        } else {
            progressTickerJob?.cancel()
            progressTickerJob = null
        }
    }

    private fun syncScrollableBottomPadding() {
        val basePad = (24f * density).roundToInt()
        val extraMini = if (isMiniPlayerVisible) (92f * density).roundToInt() else 0
        val totalBottom = basePad + bottomSystemInsetPx + extraMini
        binding.homeTabContainer.updatePadding(bottom = totalBottom)
        binding.radioFeedRecycler.updatePadding(bottom = totalBottom)
        binding.tracklistFeedRecycler.updatePadding(bottom = totalBottom)
        binding.drillDownRecycler.updatePadding(bottom = totalBottom)
    }

    fun getSeriesCatalog(groupId: String): RevampedSeriesCatalog? = seriesMap[groupId]
    fun getCurrentBottomInsetPx(): Int = bottomSystemInsetPx
    fun isMiniPlayerShown(): Boolean = isMiniPlayerVisible
}
