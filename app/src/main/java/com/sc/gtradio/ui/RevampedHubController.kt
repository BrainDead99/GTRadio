package com.sc.gtradio.ui

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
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
import com.sc.gtradio.MainActivity
import com.sc.gtradio.R
import com.sc.gtradio.SettingsActivity
import com.sc.gtradio.TracklistActivity
import com.sc.gtradio.databinding.ItemRevampedFeaturedShowBinding
import com.sc.gtradio.databinding.ItemRevampedTuneinCardPairBinding
import com.sc.gtradio.databinding.ViewRevampedHubBinding
import com.sc.gtradio.media.EMPTY_PLAYBACK_STATE
import com.sc.gtradio.media.GTRadioPlaybackState
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.NOTHING_PLAYING
import com.sc.gtradio.media.PlaybackMode
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.RevampedHubLogic
import com.sc.gtradio.media.core.StationInfoRepository
import com.sc.gtradio.media.core.TracklistContract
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
import kotlin.math.roundToInt

/**
 * Coordinates the Phase R2 Pearl-Aurora 3-Tab Hub (`Home | Radio | Tracklist`),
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
    private val density = context.resources.displayMetrics.density
    private val sessionDiscoverySeed = System.currentTimeMillis() xor 0x5EEDBEEFL

    private var activeTab = RevampedHubTab.HOME
    private var tracklistFilter = RevampedTracklistFilter.MUSIC
    private var openDrillDownGroupId: String? = null
    private var openDrillDownMode: RevampedDrillDownMode? = null

    private val seriesOrder = ArrayList<String>()
    private val seriesMap = LinkedHashMap<String, RevampedSeriesCatalog>()
    private val fetchedTracklistGroups = HashSet<String>()

    private var currentPlaybackState: GTRadioPlaybackState = EMPTY_PLAYBACK_STATE
    private var currentNowPlaying: MediaMetadata = NOTHING_PLAYING
    private var currentSessionExtras: Bundle? = null
    private var isMiniPlayerVisible = false
    private var bottomSystemInsetPx = 0
    private var progressTickerJob: Job? = null

    private var sampledTuneIn: List<RevampedLiveStationItem> = emptyList()
    private var sampledFeaturedShows: List<RevampedShowItem> = emptyList()
    private var lastTuneInPoolSignature: String = ""
    private var lastShowsPoolSignature: String = ""

    // Extension hooks wired by Phase R3 (Detail pages & Expanded Fullscreen Player)
    var onOpenMusicStationDetail: ((RevampedTracklistStationItem) -> Unit)? = null
    var onOpenShowDetail: ((RevampedShowItem) -> Unit)? = null
    var onExpandMiniPlayer: (() -> Unit)? = null

    private val libraryCardsAdapter = RevampedLibraryCardsAdapter { series ->
        openDrillDown(series.groupId, RevampedDrillDownMode.RADIO)
    }

    private val radioFeedAdapter = RevampedFeedAdapter(
        imageScope = scope,
        onSeriesDrillDown = { gid, mode -> openDrillDown(gid, mode) },
        onCardClicked = { card -> handleGridCardClick(card) }
    )

    private val tracklistFeedAdapter = RevampedFeedAdapter(
        imageScope = scope,
        onSeriesDrillDown = { gid, mode -> openDrillDown(gid, mode) },
        onCardClicked = { card -> handleGridCardClick(card) }
    )

    private val drillDownAdapter = RevampedFeedAdapter(
        imageScope = scope,
        onSeriesDrillDown = { gid, mode -> openDrillDown(gid, mode) },
        onCardClicked = { card -> handleGridCardClick(card) }
    )

    val detailHostContainer: FrameLayout get() = binding.revampedDetailHost
    val expandedPlayerHostContainer: FrameLayout get() = binding.revampedExpandedPlayerHost

    init {
        binding.hubAuroraBackground.setAuroraMode(AuroraMode.AMBIENT_OCCASIONAL)
        binding.hubAuroraBackground.setStaticMode(false)
        binding.drillDownAuroraBackground.setAuroraMode(AuroraMode.AMBIENT_OCCASIONAL)
        binding.drillDownAuroraBackground.setStaticMode(false)

        binding.miniPlayerCard.clipToOutline = true
        binding.miniPlayerArt.clipToOutline = true
        binding.miniPlayerTitle.isSelected = true

        setupInsets()
        setupHeaderAndTabs()
        setupRecyclers()
        setupMiniPlayerControls()
        updateHeaderTitle(animate = false)
    }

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
            context.startActivity(Intent(context, SettingsActivity::class.java))
        }

        RevampedArtworkLoader.attachSpringPress(binding.drillDownBackBtn, 0.92f)
        binding.drillDownBackBtn.setOnClickListener {
            closeDrillDown()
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

    private fun setupMiniPlayerControls() {
        RevampedArtworkLoader.attachSpringPress(binding.miniPlayerPlayPauseBtn, 0.88f)
        RevampedArtworkLoader.attachSpringPress(binding.miniPlayerNextBtn, 0.88f)

        binding.miniPlayerCard.setOnClickListener {
            val expandHook = onExpandMiniPlayer
            if (expandHook != null) {
                expandHook.invoke()
            } else {
                // Commit 1 clean fallback until Phase R3 Expanded Player lands in Commit 2
                if (isCurrentModeTracklist()) {
                    context.startActivity(Intent(context, TracklistActivity::class.java))
                } else {
                    val gid = currentSessionExtras?.getString(TracklistContract.EXTRA_STATION_GROUP_ID)
                        ?.takeIf { it.isNotBlank() }
                        ?: seriesOrder.firstOrNull()
                    if (!gid.isNullOrBlank()) {
                        openDrillDown(gid, RevampedDrillDownMode.RADIO)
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

    fun onRootGroupsUpdated(groupItems: List<MediaItem>) {
        val nextIds = groupItems.map { it.mediaId }
        val removed = seriesOrder.filter { it !in nextIds }
        for (rid in removed) {
            seriesMap.remove(rid)
            fetchedTracklistGroups.remove(rid)
        }
        seriesOrder.clear()
        seriesOrder.addAll(nextIds)

        for (item in groupItems) {
            val gid = item.mediaId
            val title = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: gid
            val indexing = item.mediaMetadata.extras?.getBoolean("is_indexing", false) == true
            val logoUri = item.mediaMetadata.artworkUri
            val existing = seriesMap[gid]
            seriesMap[gid] = existing?.copy(
                seriesName = title,
                isIndexing = indexing,
                logoUri = logoUri ?: existing.logoUri
            ) ?: RevampedSeriesCatalog(
                groupId = gid,
                seriesName = title,
                isIndexing = indexing,
                logoUri = logoUri
            )

            // Hydrate live radio stations (zero-SAF in-memory group.stationList)
            fetchLiveStationsForSeries(gid, title)
            // Hydrate Tracklist / Shows / Podcasts (zero-SAF TracklistCatalogCache)
            if (!indexing) {
                fetchTracklistForSeries(gid, title, force = existing?.isIndexing == true)
            }
        }

        renderAllVisibleSurfaces()
    }

    private fun fetchLiveStationsForSeries(groupId: String, seriesName: String) {
        musicServiceConnection.fetchChildrenOnce(groupId, onResult = { children ->
            scope.launch(Dispatchers.IO) {
                StationInfoRepository.ensureLoaded(context.applicationContext)
                val mapped = children.map { st ->
                    val name = st.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: st.mediaId
                    val subEra = st.mediaMetadata.extras?.getString("series_sub_era")
                    val info = StationInfoRepository.lookup(
                        context = context.applicationContext,
                        stationName = name,
                        seriesHint = seriesName,
                        stationMediaId = st.mediaId,
                        subEraHint = subEra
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
                        genre = formattedGenre
                    )
                }
                withContext(Dispatchers.Main.immediate) {
                    val cur = seriesMap[groupId] ?: return@withContext
                    seriesMap[groupId] = cur.copy(liveStations = mapped)
                    renderAllVisibleSurfaces()
                }
            }
        })
    }

    private fun fetchTracklistForSeries(groupId: String, seriesName: String, force: Boolean = false) {
        if (!force && groupId in fetchedTracklistGroups) return
        fetchedTracklistGroups.add(groupId)
        val browseId = TracklistContract.GROUP_PREFIX + groupId
        musicServiceConnection.fetchChildrenOnce(browseId, onResult = { items ->
            scope.launch(Dispatchers.IO) {
                StationInfoRepository.ensureLoaded(context.applicationContext)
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
                                iconUri = meta.artworkUri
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
                                stationName = stName,
                                seriesHint = seriesName,
                                stationMediaId = rawStationId
                            )
                            val genre = info?.genre.orEmpty()
                            val subtitle = when (currentSection) {
                                "MIX" -> meta.subtitle?.toString()?.takeIf { it.isNotBlank() }
                                    ?: RevampedHubLogic.formatMusicStationTrackSubtitle("Club Mix", trackCount)
                                "AMBIENT" -> meta.subtitle?.toString()?.takeIf { it.isNotBlank() }
                                    ?: RevampedHubLogic.formatMusicStationTrackSubtitle("Ambient", trackCount)
                                else -> RevampedHubLogic.formatMusicStationTrackSubtitle(genre, trackCount)
                            }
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
                                sectionKind = currentSection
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
                    renderAllVisibleSurfaces()
                }
            }
        }, onError = {
            fetchedTracklistGroups.remove(groupId)
        })
    }

    fun onPlaybackStateUpdated(state: GTRadioPlaybackState) {
        currentPlaybackState = state
        updateMiniPlayerUi()
        renderActiveHighlights()
        syncProgressTicker()
    }

    fun onNowPlayingUpdated(metadata: MediaMetadata) {
        currentNowPlaying = metadata
        updateMiniPlayerUi()
        renderActiveHighlights()
    }

    fun onSessionExtrasUpdated(extras: Bundle?) {
        currentSessionExtras = extras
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
        if (activeTab == RevampedHubTab.HOME) {
            updateHeaderTitle(animate = false)
        }
        syncProgressTicker()
    }

    fun onPause() {
        progressTickerJob?.cancel()
        progressTickerJob = null
    }

    fun destroy() {
        progressTickerJob?.cancel()
        progressTickerJob = null
    }

    private fun switchTab(tab: RevampedHubTab) {
        if (tab == activeTab) return
        val movingRight = tab.index > activeTab.index
        val outgoing = containerForTab(activeTab)
        val incoming = containerForTab(tab)
        activeTab = tab

        updateHeaderTitle(animate = true)

        val slidePx = 14f * density * (if (movingRight) 1f else -1f)
        outgoing.animate().cancel()
        outgoing.visibility = View.GONE
        outgoing.alpha = 1f
        outgoing.translationX = 0f

        incoming.animate().cancel()
        incoming.visibility = View.VISIBLE
        incoming.alpha = 0.86f
        incoming.translationX = slidePx
        incoming.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(150L)
            .setInterpolator(FastOutSlowInInterpolator())
            .start()

        when (tab) {
            RevampedHubTab.HOME -> renderHomeTab()
            RevampedHubTab.RADIO -> renderRadioFeed()
            RevampedHubTab.TRACKLIST -> renderTracklistFeed()
        }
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
        if (binding.hubHeaderTitle.text.toString() == nextTitle) return
        if (!animate) {
            binding.hubHeaderTitle.text = nextTitle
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

    private fun renderAllVisibleSurfaces() {
        renderHomeTab()
        renderRadioFeed()
        renderTracklistFeed()
        if (openDrillDownGroupId != null && openDrillDownMode != null) {
            renderDrillDown(openDrillDownGroupId!!, openDrillDownMode!!)
        }
    }

    private fun renderActiveHighlights() {
        when (activeTab) {
            RevampedHubTab.HOME -> renderHomeTuneInGrid()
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
        }
        renderHomeTuneInGrid()

        val showBuckets = allSeries.map { it.allShows }.filter { it.isNotEmpty() }
        val showSig = showBuckets.joinToString("|") { b -> b.joinToString(",") { it.showBrowseId } }
        if (showSig != lastShowsPoolSignature) {
            lastShowsPoolSignature = showSig
            sampledFeaturedShows = RevampedHubLogic.sampleAcrossSeries(
                buckets = showBuckets,
                count = 2,
                seed = sessionDiscoverySeed xor 0x2F6E2B1L,
                keySelector = { it.showBrowseId }
            )
        }
        renderFeaturedShows()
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
            card: com.google.android.material.card.MaterialCardView,
            artContainer: View,
            artView: ImageView,
            signalIcon: ImageView,
            miniEq: RevampedMiniEqView,
            titleView: android.widget.TextView,
            hostView: android.widget.TextView,
            genreView: android.widget.TextView,
            item: RevampedLiveStationItem?
        ) {
            if (item == null) {
                card.visibility = View.INVISIBLE
                miniEq.setAnimating(false)
                return
            }
            card.visibility = View.VISIBLE
            val isActive = (activeId == item.mediaId)
            card.strokeColor = Color.parseColor(if (isActive) "#8B5CF6" else "#E9D5FF")
            card.strokeWidth = ((if (isActive) 1.6f else 1f) * density).roundToInt().coerceAtLeast(1)
            card.setCardBackgroundColor(Color.parseColor(if (isActive) "#FBF8FF" else "#FAFFFFFF"))

            titleView.text = item.stationName
            hostView.text = RevampedHubLogic.formatHostLine(item.djHost, item.isTalkStation)
            genreView.text = item.genre.ifBlank {
                if (item.isTalkStation) "Talk Radio" else "Live Radio"
            }

            if (isActive) {
                signalIcon.visibility = View.GONE
                miniEq.visibility = View.VISIBLE
                miniEq.setAnimating(playing)
            } else {
                miniEq.visibility = View.GONE
                miniEq.setAnimating(false)
                signalIcon.visibility = View.VISIBLE
            }

            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = artView,
                scope = scope,
                explicitUri = item.iconUri,
                seriesName = item.seriesName,
                label = item.stationName,
                fallbackRes = if (item.isTalkStation) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
                maxDimPx = 320,
                isWideHeader = true,
                backingContainer = artContainer
            )
            RevampedArtworkLoader.attachSpringPress(card, 0.96f)
            card.setOnClickListener { tuneLiveStation(item) }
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
        bindFeaturedCard(
            binding.homeFeaturedLeft,
            sampledFeaturedShows[0],
            intArrayOf(Color.parseColor("#2E1065"), Color.parseColor("#4C1D95")),
            R.drawable.ic_revamped_decor_waves
        )
        val second = sampledFeaturedShows.getOrNull(1)
        if (second != null) {
            binding.homeFeaturedRight.root.visibility = View.VISIBLE
            bindFeaturedCard(
                binding.homeFeaturedRight,
                second,
                intArrayOf(Color.parseColor("#581C87"), Color.parseColor("#9D174D")),
                R.drawable.ic_revamped_decor_broadcast
            )
        } else {
            binding.homeFeaturedRight.root.visibility = View.INVISIBLE
        }
    }

    private fun bindFeaturedCard(
        cardBinding: ItemRevampedFeaturedShowBinding,
        show: RevampedShowItem,
        gradientColors: IntArray,
        decorRes: Int
    ) {
        cardBinding.featuredShowRoot.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            gradientColors
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18f * density
        }
        cardBinding.featuredShowRoot.clipToOutline = true
        cardBinding.featuredShowDecor.setImageResource(decorRes)
        cardBinding.featuredShowTitle.text = show.title
        cardBinding.featuredShowSubtitle.text = if (show.isPodcast) {
            context.getString(R.string.hub_sub_podcasts).removeSuffix("s")
        } else {
            context.getString(R.string.hub_sub_talk_radio)
        }
        RevampedArtworkLoader.attachSpringPress(cardBinding.featuredShowRoot, 0.96f)
        cardBinding.featuredShowRoot.setOnClickListener { openShow(show) }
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
                RevampedGridCard(
                    stableKey = "radio|${st.mediaId}",
                    title = st.stationName,
                    subtitle = st.subtitle,
                    seriesName = st.seriesName,
                    iconUri = st.iconUri,
                    fallbackIconRes = if (st.isTalkStation) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
                    showLiveDot = true,
                    isActive = activeId == st.mediaId,
                    isPlaying = playing,
                    payload = st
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
                val combinedCount = series.musicStations.size + series.clubMixes.size + series.ambientCollections.size
                val stationWord = if (combinedCount == 1) "Station" else "Stations"
                rows.add(
                    RevampedFeedRow.SeriesHeader(
                        groupId = series.groupId,
                        seriesName = series.seriesName,
                        subLeft = context.getString(R.string.hub_sub_stations),
                        subRight = "$combinedCount $stationWord",
                        drillDownMode = RevampedDrillDownMode.TRACKLIST_MUSIC
                    )
                )
                val primaryPool = series.musicStations.ifEmpty { series.clubMixes + series.ambientCollections }
                val preview = primaryPool.take(6).map { st ->
                    RevampedGridCard(
                        stableKey = "tlm|${st.stationBrowseId}",
                        title = st.stationName,
                        subtitle = st.subtitle,
                        seriesName = st.seriesName,
                        iconUri = st.iconUri,
                        fallbackIconRes = R.drawable.ic_revamped_music_note_20,
                        showLiveDot = false,
                        isActive = activeStId == st.rawStationId,
                        isPlaying = playing,
                        payload = st
                    )
                }
                appendPairs(rows, "tlm_${series.groupId}", preview)
                if (combinedCount > 6 || series.clubMixes.isNotEmpty() || series.ambientCollections.isNotEmpty()) {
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
                    RevampedGridCard(
                        stableKey = "tls|${show.showBrowseId}",
                        title = show.title,
                        subtitle = RevampedHubLogic.formatShowCardSubtitle(
                            isPodcast = show.isPodcast,
                            networkLabel = show.networkLabel,
                            episodeCount = show.episodeCount
                        ),
                        seriesName = show.seriesName,
                        iconUri = show.iconUri,
                        fallbackIconRes = if (show.isPodcast) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
                        showLiveDot = false,
                        isActive = activeShowId == show.showBrowseId,
                        isPlaying = playing,
                        payload = show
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

    fun openDrillDown(groupId: String, mode: RevampedDrillDownMode) {
        val series = seriesMap[groupId] ?: return
        openDrillDownGroupId = groupId
        openDrillDownMode = mode

        if (mode != RevampedDrillDownMode.RADIO && !series.tracklistLoaded) {
            fetchTracklistForSeries(groupId, series.seriesName, force = true)
        }

        renderDrillDown(groupId, mode)

        if (binding.drillDownLayer.visibility != View.VISIBLE) {
            binding.drillDownLayer.visibility = View.VISIBLE
            binding.drillDownLayer.alpha = 0f
            binding.drillDownLayer.translationX = 48f * density
            binding.drillDownLayer.animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(240L)
                .setInterpolator(FastOutSlowInInterpolator())
                .start()
        }
        binding.drillDownRecycler.scrollToPosition(0)
    }

    private fun closeDrillDown() {
        openDrillDownGroupId = null
        openDrillDownMode = null
        binding.drillDownLayer.animate()
            .alpha(0f)
            .translationX(36f * density)
            .setDuration(190L)
            .setInterpolator(FastOutSlowInInterpolator())
            .withEndAction {
                binding.drillDownLayer.visibility = View.GONE
                binding.drillDownLayer.alpha = 1f
                binding.drillDownLayer.translationX = 0f
            }
            .start()
    }

    private fun renderDrillDown(groupId: String, mode: RevampedDrillDownMode) {
        val series = seriesMap[groupId] ?: return
        binding.drillDownTitle.text = series.seriesName

        val rows = ArrayList<RevampedFeedRow>()
        val playing = currentPlaybackState.isPlaying

        when (mode) {
            RevampedDrillDownMode.RADIO -> {
                val count = series.liveStations.size
                binding.drillDownSubtitle.text = "Live Radio • $count ${if (count == 1) "Station" else "Stations"}"
                val activeId = activeLiveStationId()
                val cards = series.liveStations.map { st ->
                    RevampedGridCard(
                        stableKey = "dd_r|${st.mediaId}",
                        title = st.stationName,
                        subtitle = st.subtitle,
                        seriesName = st.seriesName,
                        iconUri = st.iconUri,
                        fallbackIconRes = if (st.isTalkStation) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
                        showLiveDot = true,
                        isActive = activeId == st.mediaId,
                        isPlaying = playing,
                        payload = st
                    )
                }
                appendPairs(rows, "dd_radio_$groupId", cards)
            }

            RevampedDrillDownMode.TRACKLIST_MUSIC -> {
                val total = series.musicStations.size + series.clubMixes.size + series.ambientCollections.size
                binding.drillDownSubtitle.text = "Tracklist • $total ${if (total == 1) "Station" else "Stations"}"
                val activeStId = activeTracklistStationId()
                if (series.musicStations.isNotEmpty()) {
                    val cards = series.musicStations.map { st ->
                        RevampedGridCard(
                            stableKey = "dd_m|${st.stationBrowseId}",
                            title = st.stationName,
                            subtitle = st.subtitle,
                            seriesName = st.seriesName,
                            iconUri = st.iconUri,
                            fallbackIconRes = R.drawable.ic_revamped_music_note_20,
                            showLiveDot = false,
                            isActive = activeStId == st.rawStationId,
                            isPlaying = playing,
                            payload = st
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
                        RevampedGridCard(
                            stableKey = "dd_mix|${st.stationBrowseId}",
                            title = st.stationName,
                            subtitle = st.subtitle,
                            seriesName = st.seriesName,
                            iconUri = st.iconUri,
                            fallbackIconRes = R.drawable.ic_revamped_music_note_20,
                            showLiveDot = false,
                            isActive = activeStId == st.rawStationId,
                            isPlaying = playing,
                            payload = st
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
                        RevampedGridCard(
                            stableKey = "dd_amb|${st.stationBrowseId}",
                            title = st.stationName,
                            subtitle = st.subtitle,
                            seriesName = st.seriesName,
                            iconUri = st.iconUri,
                            fallbackIconRes = R.drawable.ic_revamped_music_note_20,
                            showLiveDot = false,
                            isActive = activeStId == st.rawStationId,
                            isPlaying = playing,
                            payload = st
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
                binding.drillDownSubtitle.text = "$label • $totalShows ${if (totalShows == 1) "Show" else "Shows"}"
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
                        RevampedGridCard(
                            stableKey = "dd_talk|${show.showBrowseId}",
                            title = show.title,
                            subtitle = RevampedHubLogic.formatShowCardSubtitle(
                                isPodcast = false,
                                networkLabel = show.networkLabel,
                                episodeCount = show.episodeCount
                            ),
                            seriesName = show.seriesName,
                            iconUri = show.iconUri,
                            fallbackIconRes = R.drawable.ic_revamped_radio_20,
                            showLiveDot = false,
                            isActive = activeShowId == show.showBrowseId,
                            isPlaying = playing,
                            payload = show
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
                        RevampedGridCard(
                            stableKey = "dd_pod|${show.showBrowseId}",
                            title = show.title,
                            subtitle = RevampedHubLogic.formatShowCardSubtitle(
                                isPodcast = true,
                                networkLabel = show.networkLabel,
                                episodeCount = show.episodeCount,
                                totalDurationSec = show.totalDurationSec,
                                includeRuntime = true
                            ),
                            seriesName = show.seriesName,
                            iconUri = show.iconUri,
                            fallbackIconRes = R.drawable.ic_revamped_mic_20,
                            showLiveDot = false,
                            isActive = activeShowId == show.showBrowseId,
                            isPlaying = playing,
                            payload = show
                        )
                    }
                    appendPairs(rows, "dd_pod_$groupId", cards)
                }
            }
        }
        drillDownAdapter.submitList(rows)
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

    private fun handleGridCardClick(card: RevampedGridCard) {
        when (val payload = card.payload) {
            is RevampedLiveStationItem -> tuneLiveStation(payload)
            is RevampedTracklistStationItem -> openMusicStation(payload)
            is RevampedShowItem -> openShow(payload)
        }
    }

    private fun tuneLiveStation(station: RevampedLiveStationItem) {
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
            }
        )
    }

    private fun openMusicStation(station: RevampedTracklistStationItem) {
        val hook = onOpenMusicStationDetail
        if (hook != null) {
            hook.invoke(station)
            return
        }
        // Commit 1 functional playback: fetch first track and play immediately until Phase R3 Detail page lands
        musicServiceConnection.fetchChildrenOnce(station.stationBrowseId, onResult = { songs ->
            val first = songs.firstOrNull() ?: return@fetchChildrenOnce
            musicServiceConnection.transportControls.playFromMediaId(first.mediaId, null)
        })
    }

    private fun openShow(show: RevampedShowItem) {
        val hook = onOpenShowDetail
        if (hook != null) {
            hook.invoke(show)
            return
        }
        // Commit 1 functional playback: fetch first episode and play immediately until Phase R3 Show Detail lands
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
            return mId.removePrefix(TracklistContract.SONG_PREFIX).substringBefore("::")
        }
        return currentSessionExtras?.getString(TracklistContract.EXTRA_STATION_ID)?.takeIf { it.isNotBlank() }
    }

    private fun activeTracklistShowBrowseId(): String? {
        if (!isCurrentModeTracklist()) return null
        val mId = currentNowPlaying.mediaId.orEmpty()
        return when {
            mId.startsWith(TracklistContract.PODCAST_EPISODE_PREFIX) -> {
                val parts = mId.removePrefix(TracklistContract.PODCAST_EPISODE_PREFIX).split("::", limit = 3)
                if (parts.size >= 2) "${TracklistContract.PODCAST_SHOW_PREFIX}${parts[0]}::${parts[1]}" else null
            }
            mId.startsWith(TracklistContract.TALK_EPISODE_PREFIX) -> {
                val parts = mId.removePrefix(TracklistContract.TALK_EPISODE_PREFIX).split("::", limit = 3)
                if (parts.size >= 2) "${TracklistContract.TALK_SHOW_PREFIX}${parts[0]}::${parts[1]}" else null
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

        val modeSuffix = when {
            !isTracklist -> "On Air"
            isPodcast -> "Podcast"
            isTalk -> "Talk Radio"
            else -> "Tracklist"
        }

        binding.miniPlayerTitle.text = title
        binding.miniPlayerSubtitle.text = if (stationLabel.isNotBlank()) {
            "$stationLabel • $modeSuffix"
        } else {
            modeSuffix
        }
        binding.miniPlayerPlayPauseBtn.setImageResource(
            if (currentPlaybackState.isPlaying) R.drawable.pause_24px else R.drawable.play_arrow_24px
        )

        // Artwork: crisp 600px cached cover for real songs when available, dark-violet backing tile for logos
        val artist = currentNowPlaying.artist?.toString().orEmpty()
        val isSong = currentNowPlaying.extras?.getBoolean("is_song", false) == true || currentNowPlaying.trackNumber == 1
        val albumArtPref = PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean("download_album_art_enabled", true)
        val cachedSongArt = if (isSong && !isTalk && albumArtPref && artist.isNotBlank()) {
            AlbumArtDownloader.getMemoryCachedAlbumArt(artist, title)
        } else null
        val metaBmp = cachedSongArt ?: currentNowPlaying.iconBitmap
        val isPlaceholder = currentNowPlaying.extras?.getBoolean("is_placeholder_art", false) == true

        if (metaBmp != null && !isPlaceholder) {
            val analysis = RevampedArtworkLoader.analyzeBitmap(metaBmp)
            RevampedArtworkLoader.applySmartFit(
                imageView = binding.miniPlayerArt,
                bitmap = metaBmp,
                analysis = analysis,
                isWideHeader = false,
                squareCutoutPadDp = 3.5f
            )
        } else {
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
        val shouldTick = isMiniPlayerVisible && isCurrentModeTracklist() && currentPlaybackState.isPlaying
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
