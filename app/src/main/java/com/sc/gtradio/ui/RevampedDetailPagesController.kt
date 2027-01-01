package com.sc.gtradio.ui

import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.sc.gtradio.R
import com.sc.gtradio.databinding.ItemRevampedEpisodeCardBinding
import com.sc.gtradio.databinding.ItemRevampedSongRowBinding
import com.sc.gtradio.databinding.ViewRevampedShowDetailBinding
import com.sc.gtradio.databinding.ViewRevampedStationDetailBinding
import com.sc.gtradio.media.EMPTY_PLAYBACK_STATE
import com.sc.gtradio.media.GTRadioPlaybackState
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.NOTHING_PLAYING
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.RevampedHubLogic
import com.sc.gtradio.media.core.RevampedPlayerLogic
import com.sc.gtradio.media.core.TracklistContract
import com.sc.gtradio.media.mediaId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Coordinates the Phase R3 detail pages inside `revampedDetailHost`:
 * 1. Station Song List Detail Page (tapping a Music station in Tracklist / Series Drill-Down)
 * 2. Luminary + Pearl-Aurora Talk Radio & Podcast Show Detail Page (tapping any Show/Podcast)
 *
 * Shares the Floating Frosted-Glass Mini-Player at the bottom and supports Predictive Back.
 */
class RevampedDetailPagesController(
    private val context: Context,
    private val detailHost: FrameLayout,
    private val scope: CoroutineScope,
    private val musicServiceConnection: MusicServiceConnection,
    private val onVisibilityChanged: (Boolean) -> Unit,
    private val underlyingViewProvider: () -> View? = { null }
) {
    private val density = context.resources.displayMetrics.density

    private var _stationBinding: ViewRevampedStationDetailBinding? = null
    private var _showBinding: ViewRevampedShowDetailBinding? = null
    private val stationBinding: ViewRevampedStationDetailBinding get() = ensureStationInflated()
    private val showBinding: ViewRevampedShowDetailBinding get() = ensureShowInflated()

    private var activeDetailKind: DetailKind = DetailKind.NONE
    private var activeStation: RevampedTracklistStationItem? = null
    private var activeShow: RevampedShowItem? = null
    private var loadedSongs: List<MediaItem> = emptyList()
    private var loadedEpisodes: List<MediaItem> = emptyList()

    private var currentPlaybackState: GTRadioPlaybackState = EMPTY_PLAYBACK_STATE
    private var currentNowPlaying: MediaMetadata = NOTHING_PLAYING
    private var currentShuffleEnabled = false
    private var leftInsetPx = 0
    private var topInsetPx = 0
    private var rightInsetPx = 0
    private var bottomInsetPx = 0
    private var isMiniPlayerShown = false
    private var lastArtworkRefreshSig: String? = null
    private var songArtVersionCounter = 0
    private var pendingStaggerSongs = false
    private var pendingStaggerEpisodes = false

    var onCustomizeStation: ((RevampedTracklistStationItem) -> Unit)? = null
    var onCustomizeShow: ((RevampedShowItem) -> Unit)? = null

    private enum class DetailKind { NONE, STATION, SHOW }

    private data class SongRowModel(
        val mediaId: String,
        val index: Int,
        val title: String,
        val artist: String,
        val subtitle: String,
        val durationText: String,
        val artVersion: Int,
        val skipAlbumArt: Boolean,
        val isActive: Boolean,
        val isPlaying: Boolean
    )

    private data class EpisodeCardModel(
        val mediaId: String,
        val title: String,
        val guestsLine: String,
        val synopsis: String,
        val durationPill: String,
        val isActive: Boolean,
        val isPlaying: Boolean
    )

    private val songsAdapter = SongsAdapter(
        imageScope = scope,
        stationProvider = { activeStation },
        onSongClick = { song ->
            musicServiceConnection.transportControls.playFromMediaId(song.mediaId, null)
        }
    )

    private val episodesAdapter = EpisodesAdapter { ep ->
        musicServiceConnection.transportControls.playFromMediaId(ep.mediaId, null)
    }

    init {
        detailHost.visibility = View.GONE
        setupInsets()
    }

    private fun ensureStationInflated(): ViewRevampedStationDetailBinding {
        _stationBinding?.let { return it }
        val b = ViewRevampedStationDetailBinding.inflate(LayoutInflater.from(context), detailHost, false)
        _stationBinding = b
        detailHost.addView(b.root)
        b.root.visibility = View.GONE
        b.stationDetailAurora.setAuroraMode(AuroraMode.AMBIENT_CONTINUOUS)
        b.stationDetailAurora.setStaticMode(false)
        b.stationDetailAurora.setPlaybackActive(currentPlaybackState.isPlaying)
        RevampedArtworkLoader.applyRoundedCornerClip(b.stationDetailLogo, 16f)
        setupStationDetail(b)
        applyStationInsets(b)
        syncBottomPadding()
        return b
    }

    private fun ensureShowInflated(): ViewRevampedShowDetailBinding {
        _showBinding?.let { return it }
        val b = ViewRevampedShowDetailBinding.inflate(LayoutInflater.from(context), detailHost, false)
        _showBinding = b
        detailHost.addView(b.root)
        b.root.visibility = View.GONE
        b.showDetailAurora.setAuroraMode(AuroraMode.AMBIENT_CONTINUOUS)
        b.showDetailAurora.setStaticMode(false)
        b.showDetailAurora.setPlaybackActive(currentPlaybackState.isPlaying)
        RevampedArtworkLoader.applyRoundedCornerClip(b.showHeroArt, 24f)
        setupShowDetail(b)
        applyShowInsets(b)
        syncBottomPadding()
        return b
    }

    fun onResume() {
        _stationBinding?.stationDetailAurora?.resumeAnimation()
        _showBinding?.showDetailAurora?.resumeAnimation()
    }

    fun onPause() {
        _stationBinding?.stationDetailAurora?.pauseAnimation()
        _showBinding?.showDetailAurora?.pauseAnimation()
    }

    private fun applyStationInsets(b: ViewRevampedStationDetailBinding) {
        val padH = (20f * density).roundToInt()
        val padTop = (14f * density).roundToInt()
        b.stationDetailHeader.updatePadding(
            left = padH + leftInsetPx,
            top = padTop + topInsetPx,
            right = padH + rightInsetPx,
            bottom = padTop
        )
    }

    private fun applyShowInsets(b: ViewRevampedShowDetailBinding) {
        val padH = (20f * density).roundToInt()
        val padTop = (14f * density).roundToInt()
        val backLp = b.showDetailBackBtn.layoutParams as? FrameLayout.LayoutParams
        if (backLp != null) {
            backLp.leftMargin = padH + leftInsetPx
            backLp.topMargin = padTop + topInsetPx
            b.showDetailBackBtn.layoutParams = backLp
        }
        val editLp = b.showDetailEditBtn.layoutParams as? FrameLayout.LayoutParams
        if (editLp != null) {
            editLp.rightMargin = padH + rightInsetPx
            editLp.topMargin = padTop + topInsetPx
            b.showDetailEditBtn.layoutParams = editLp
        }
        val heroLp = b.showHeroBanner.layoutParams
        val targetHeroH = (272f * density).roundToInt() + topInsetPx
        if (heroLp.height != targetHeroH) {
            heroLp.height = targetHeroH
            b.showHeroBanner.layoutParams = heroLp
        }
        b.showDetailBody.updatePadding(
            left = padH + leftInsetPx,
            right = padH + rightInsetPx
        )
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(detailHost) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            leftInsetPx = sys.left
            topInsetPx = sys.top
            rightInsetPx = sys.right
            bottomInsetPx = sys.bottom
            _stationBinding?.let { applyStationInsets(it) }
            _showBinding?.let { applyShowInsets(it) }
            syncBottomPadding()
            insets
        }
    }

    private fun setupStationDetail(b: ViewRevampedStationDetailBinding) {
        RevampedArtworkLoader.attachSpringPress(b.stationDetailBackBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(b.stationDetailEditBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(b.stationDetailPlayAllBtn, 0.95f)
        RevampedArtworkLoader.attachSpringPress(b.stationDetailShuffleBtn, 0.95f)

        b.stationDetailBackBtn.setOnClickListener { closeDetail() }
        b.stationDetailEditBtn.setOnClickListener {
            activeStation?.let { onCustomizeStation?.invoke(it) }
        }

        b.stationDetailPlayAllBtn.setOnClickListener {
            val first = loadedSongs.firstOrNull() ?: return@setOnClickListener
            if (currentShuffleEnabled) {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_TOGGLE_SHUFFLE, null)
            }
            musicServiceConnection.transportControls.playFromMediaId(first.mediaId, null)
        }

        b.stationDetailShuffleBtn.setOnClickListener {
            if (loadedSongs.isEmpty()) return@setOnClickListener
            if (!currentShuffleEnabled) {
                musicServiceConnection.transportControls.sendCustomAction(TracklistContract.ACTION_TOGGLE_SHUFFLE, null)
            }
            val pick = loadedSongs[Random.nextInt(loadedSongs.size)]
            musicServiceConnection.transportControls.playFromMediaId(pick.mediaId, null)
        }

        b.stationDetailRecycler.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = songsAdapter
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
    }

    private fun setupShowDetail(b: ViewRevampedShowDetailBinding) {
        RevampedArtworkLoader.attachSpringPress(b.showDetailBackBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(b.showDetailEditBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(b.showHeroPlayCta, 0.95f)

        b.showDetailBackBtn.setOnClickListener { closeDetail() }
        b.showDetailEditBtn.setOnClickListener {
            activeShow?.let { onCustomizeShow?.invoke(it) }
        }

        b.showHeroPlayCta.setOnClickListener {
            if (loadedEpisodes.isEmpty()) return@setOnClickListener
            val activeId = currentNowPlaying.mediaId
            val resumeTarget = loadedEpisodes.firstOrNull { it.mediaId == activeId } ?: loadedEpisodes.first()
            if (resumeTarget.mediaId == activeId && !currentPlaybackState.isPlaying) {
                musicServiceConnection.transportControls.play()
            } else {
                musicServiceConnection.transportControls.playFromMediaId(resumeTarget.mediaId, null)
            }
        }

        b.showDetailTabs.setTabs(
            labels = listOf("Episodes", "About the Show"),
            initialIndex = 0
        ) { idx ->
            val showEpisodes = (idx == 0)
            b.showEpisodesRecycler.visibility = if (showEpisodes) View.VISIBLE else View.GONE
            b.showAboutCard.visibility = if (showEpisodes) View.GONE else View.VISIBLE
        }

        b.showEpisodesRecycler.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = episodesAdapter
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }
    }

    fun refreshActiveStationIcon(newIconUri: android.net.Uri?) {
        val st = activeStation ?: return
        val updated = st.copy(iconUri = newIconUri)
        activeStation = updated
        if (activeDetailKind == DetailKind.STATION) {
            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = stationBinding.stationDetailLogo,
                scope = scope,
                explicitUri = updated.iconUri,
                seriesName = updated.seriesName,
                label = updated.stationName,
                fallbackRes = R.drawable.ic_revamped_music_note_20,
                maxDimPx = RevampedArtworkLoader.TARGET_HERO_DIM_PX,
                seriesSubEra = updated.seriesSubEra,
                seriesFormat = updated.seriesFormat,
                mediaId = updated.rawStationId,
                cornerRadiusDp = 16f,
                forceRebind = true
            )
        }
    }

    fun refreshActiveShowIcon(newIconUri: android.net.Uri?) {
        val show = activeShow ?: return
        val updated = show.copy(iconUri = newIconUri)
        activeShow = updated
        if (activeDetailKind == DetailKind.SHOW) {
            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = showBinding.showHeroArt,
                scope = scope,
                explicitUri = updated.iconUri,
                seriesName = updated.seriesName,
                label = updated.title,
                fallbackRes = if (updated.isPodcast) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
                maxDimPx = RevampedArtworkLoader.TARGET_HERO_DIM_PX,
                seriesSubEra = updated.seriesSubEra,
                seriesFormat = updated.seriesFormat,
                mediaId = updated.showBrowseId,
                cornerRadiusDp = 24f,
                forceRebind = true
            )
        }
    }

    fun openStationDetail(station: RevampedTracklistStationItem, anchorView: View? = null) {
        activeDetailKind = DetailKind.STATION
        activeStation = station
        activeShow = null
        loadedSongs = emptyList()
        pendingStaggerSongs = true

        stationBinding.stationDetailTitle.text = station.stationName
        stationBinding.stationDetailSubtitle.text = station.subtitle
        RevampedArtworkLoader.bindStationOrShowIcon(
            imageView = stationBinding.stationDetailLogo,
            scope = scope,
            explicitUri = station.iconUri,
            seriesName = station.seriesName,
            label = station.stationName,
            fallbackRes = R.drawable.ic_revamped_music_note_20,
            maxDimPx = 320,
            seriesSubEra = station.seriesSubEra,
            seriesFormat = station.seriesFormat,
            mediaId = station.rawStationId,
            cornerRadiusDp = 16f
        )

        songsAdapter.submitList(emptyList())
        stationBinding.stationDetailLoading.visibility = View.VISIBLE

        _showBinding?.root?.visibility = View.GONE
        stationBinding.root.visibility = View.VISIBLE
        animateHostIn(anchorView)

        musicServiceConnection.fetchChildrenOnce(station.stationBrowseId, onResult = { songs ->
            if (activeDetailKind != DetailKind.STATION || activeStation?.stationBrowseId != station.stationBrowseId) {
                return@fetchChildrenOnce
            }
            stationBinding.stationDetailLoading.visibility = View.GONE
            loadedSongs = songs
            renderSongList()
        }, onError = {
            stationBinding.stationDetailLoading.visibility = View.GONE
        })
    }

    fun openShowDetail(show: RevampedShowItem, anchorView: View? = null) {
        activeDetailKind = DetailKind.SHOW
        activeShow = show
        activeStation = null
        loadedEpisodes = emptyList()
        pendingStaggerEpisodes = true

        // Clear previous show state synchronously before binding new show so old episodes/hero NEVER flash
        episodesAdapter.submitList(null)
        RevampedArtworkLoader.clearViewTag(showBinding.showHeroArt)
        showBinding.showHeroArt.setImageDrawable(null)
        showBinding.showHeroBackdropArt.setImageDrawable(null)
        showBinding.showHeroTitle.text = ""
        showBinding.showHeroBadgePill.text = ""
        showBinding.showHeroStats.text = ""
        showBinding.showHeroPlayCtaText.text = "Play Episode 1"

        showBinding.showHeroTitle.text = show.title
        showBinding.showHeroBadgePill.text = RevampedPlayerLogic.formatShowBadgePill(
            host = show.host,
            networkLabel = show.networkLabel,
            isPodcast = show.isPodcast
        )
        val statsText = RevampedPlayerLogic.formatShowHeaderSummary(show.episodeCount, show.totalDurationSec)
        showBinding.showHeroStats.text = statsText
        showBinding.showHeroDecor.setImageResource(
            if (show.isPodcast) R.drawable.ic_revamped_decor_waves else R.drawable.ic_revamped_decor_broadcast
        )
        showBinding.showHeroBanner.setBackgroundResource(R.drawable.bg_revamped_show_hero_backdrop)
        showBinding.showHeroArtCard.setCardBackgroundColor(Color.parseColor("#240A4E"))
        RevampedArtworkLoader.bindStationOrShowIcon(
            imageView = showBinding.showHeroArt,
            scope = scope,
            explicitUri = show.iconUri,
            seriesName = show.seriesName,
            label = show.title,
            fallbackRes = if (show.isPodcast) R.drawable.ic_revamped_mic_20 else R.drawable.ic_revamped_radio_20,
            maxDimPx = RevampedArtworkLoader.TARGET_HERO_DIM_PX,
            seriesSubEra = show.seriesSubEra,
            seriesFormat = show.seriesFormat,
            mediaId = show.showBrowseId,
            cornerRadiusDp = 24f,
            forceRebind = true,
            onAnalysisReady = { analysis ->
                // Mirror hero artwork into the full-bleed soft top banner backdrop so it dissolves smoothly downward
                val drawable = showBinding.showHeroArt.drawable
                if (drawable != null && analysis.isOpaqueEdge) {
                    showBinding.showHeroBackdropArt.setImageDrawable(drawable)
                    showBinding.showHeroBanner.setBackgroundColor(analysis.edgeColor)
                    showBinding.showHeroArtCard.setCardBackgroundColor(analysis.edgeColor)
                } else {
                    showBinding.showHeroBackdropArt.setImageDrawable(null)
                    showBinding.showHeroBanner.setBackgroundResource(R.drawable.bg_revamped_show_hero_backdrop)
                    showBinding.showHeroArtCard.setCardBackgroundColor(Color.parseColor("#240A4E"))
                }
            }
        )

        // Populate About the Show card
        showBinding.showAboutSynopsis.text = show.description.ifBlank {
            "Enjoy full-length episodes from ${show.title}, curated cleanly from your local audio library."
        }
        val cleanHost = show.host.trim()
        showBinding.showAboutHost.text = if (cleanHost.isNotEmpty()) "Host: $cleanHost" else "Host: Various"
        showBinding.showAboutNetwork.text = if (show.isPodcast) {
            "Format: Podcast Series"
        } else {
            "Network: ${show.networkLabel.ifBlank { "Talk Radio" }}"
        }
        showBinding.showAboutSeries.text = "Library: ${show.seriesName}"
        showBinding.showAboutRuntime.text = "Catalog: $statsText"

        showBinding.showDetailTabs.selectTab(0, animate = false, notify = false)
        showBinding.showEpisodesRecycler.visibility = View.VISIBLE
        showBinding.showAboutCard.visibility = View.GONE
        showBinding.showDetailScroll.scrollTo(0, 0)

        showBinding.showDetailLoading.visibility = View.VISIBLE

        _stationBinding?.root?.visibility = View.GONE
        showBinding.root.visibility = View.VISIBLE
        animateHostIn(anchorView)

        musicServiceConnection.fetchChildrenOnce(show.showBrowseId, onResult = { episodes ->
            if (activeDetailKind != DetailKind.SHOW || activeShow?.showBrowseId != show.showBrowseId) {
                return@fetchChildrenOnce
            }
            showBinding.showDetailLoading.visibility = View.GONE
            loadedEpisodes = episodes
            renderEpisodesList()
        }, onError = {
            showBinding.showDetailLoading.visibility = View.GONE
        })
    }

    private fun animateHostIn(anchorView: View?) {
        syncBottomPadding()
        RevampedMotionHelper.animateAnchoredOpen(
            overlay = detailHost,
            anchorView = anchorView,
            underlyingView = underlyingViewProvider()
        )
        onVisibilityChanged(true)
    }

    fun closeDetail() {
        if (activeDetailKind == DetailKind.NONE) return
        activeDetailKind = DetailKind.NONE
        activeShow = null
        activeStation = null
        loadedEpisodes = emptyList()
        loadedSongs = emptyList()
        RevampedMotionHelper.animateAnchoredClose(
            overlay = detailHost,
            underlyingView = underlyingViewProvider()
        ) {
            _stationBinding?.root?.visibility = View.GONE
            _showBinding?.root?.visibility = View.GONE
            episodesAdapter.submitList(null)
            songsAdapter.submitList(null)
            _showBinding?.let { sb ->
                RevampedArtworkLoader.clearViewTag(sb.showHeroArt)
                sb.showHeroArt.setImageDrawable(null)
                sb.showHeroBackdropArt.setImageDrawable(null)
            }
            onVisibilityChanged(false)
        }
    }

    fun handleBackPress(): Boolean {
        if (activeDetailKind != DetailKind.NONE) {
            closeDetail()
            return true
        }
        return false
    }

    fun isOpen(): Boolean = activeDetailKind != DetailKind.NONE

    fun onPlaybackUpdated(
        state: GTRadioPlaybackState,
        nowPlaying: MediaMetadata,
        shuffleEnabled: Boolean,
        miniPlayerShown: Boolean
    ) {
        currentPlaybackState = state
        currentNowPlaying = nowPlaying
        currentShuffleEnabled = shuffleEnabled
        _stationBinding?.stationDetailAurora?.setPlaybackActive(state.isPlaying)
        _showBinding?.showDetailAurora?.setPlaybackActive(state.isPlaying)
        if (isMiniPlayerShown != miniPlayerShown) {
            isMiniPlayerShown = miniPlayerShown
            syncBottomPadding()
        }
        // Detect freshly downloaded album art for the active song so its Station Detail thumbnail updates visibly
        val npTitle = nowPlaying.title?.toString().orEmpty()
        val npArtist = nowPlaying.artist?.toString().orEmpty()
        val artSize = nowPlaying.artworkData?.size ?: 0
        val isPlaceholder = nowPlaying.extras?.getBoolean("is_placeholder_art", false) == true
        val artSig = "${nowPlaying.mediaId}|$artSize|$isPlaceholder"
        if (artSig != lastArtworkRefreshSig) {
            lastArtworkRefreshSig = artSig
            if (!isPlaceholder && artSize > 0 && npArtist.isNotBlank() && npTitle.isNotBlank()) {
                RevampedArtworkLoader.invalidateSongArt(npArtist, npTitle)
                songArtVersionCounter++
            }
        }
        when (activeDetailKind) {
            DetailKind.STATION -> if (loadedSongs.isNotEmpty()) renderSongList()
            DetailKind.SHOW -> if (loadedEpisodes.isNotEmpty()) renderEpisodesList()
            DetailKind.NONE -> Unit
        }
    }

    private fun syncBottomPadding() {
        val base = (28f * density).roundToInt()
        val miniExtra = if (isMiniPlayerShown) (92f * density).roundToInt() else 0
        val total = base + bottomInsetPx + miniExtra
        _stationBinding?.stationDetailRecycler?.updatePadding(bottom = total)
        _showBinding?.showDetailScroll?.updatePadding(bottom = total)
    }

    private fun renderSongList() {
        val station = activeStation ?: return
        val activeId = currentNowPlaying.mediaId
        val playing = currentPlaybackState.isPlaying
        val appCtx = context.applicationContext

        scope.launch(Dispatchers.IO) {
            val rows = loadedSongs.mapIndexed { idx, item ->
                val meta = item.mediaMetadata
                val title = meta.title?.toString().orEmpty()
                val artist = meta.artist?.toString().orEmpty().ifBlank { meta.subtitle?.toString().orEmpty() }
                val skipArt = meta.extras?.getBoolean(TracklistContract.EXTRA_SKIP_ALBUM_ART, false) == true
                val cachedAlbum = if (!skipArt && artist.isNotBlank() && title.isNotBlank()) {
                    AlbumArtDownloader.getCachedAlbumName(appCtx, artist, title)
                } else null
                val sub = if (!cachedAlbum.isNullOrBlank() && !cachedAlbum.equals(station.stationName, ignoreCase = true)) {
                    "$artist • $cachedAlbum"
                } else {
                    artist
                }
                val durMs = meta.extras?.getLong(TracklistContract.EXTRA_DURATION_MS, 0L)
                    ?.takeIf { it > 0L }
                    ?: (meta.extras?.getInt(TracklistContract.EXTRA_EPISODE_DURATION_SEC, 0)?.toLong()?.times(1000L) ?: 0L)
                val durationLabel = if (durMs > 0L) RevampedHubLogic.formatDurationMmSs(durMs) else ""
                SongRowModel(
                    mediaId = item.mediaId,
                    index = idx,
                    title = title,
                    artist = artist,
                    subtitle = sub,
                    durationText = durationLabel,
                    artVersion = songArtVersionCounter,
                    skipAlbumArt = skipArt,
                    isActive = item.mediaId == activeId,
                    isPlaying = playing
                )
            }
            withContext(Dispatchers.Main.immediate) {
                if (activeDetailKind == DetailKind.STATION) {
                    val shouldStagger = pendingStaggerSongs && rows.isNotEmpty()
                    pendingStaggerSongs = false
                    songsAdapter.submitList(rows) {
                        if (shouldStagger) {
                            RevampedMotionHelper.runStaggeredListEntrance(stationBinding.stationDetailRecycler)
                        }
                    }
                }
            }
        }
    }

    private fun renderEpisodesList() {
        val activeId = currentNowPlaying.mediaId
        val playing = currentPlaybackState.isPlaying
        val isAnyEpActive = loadedEpisodes.any { it.mediaId == activeId }

        showBinding.showHeroPlayCtaText.text = when {
            isAnyEpActive && playing -> "Playing Now"
            isAnyEpActive -> "Resume Episode"
            else -> "Play Episode 1"
        }

        val models = loadedEpisodes.map { item ->
            val meta = item.mediaMetadata
            val extras = meta.extras
            val guestsRaw = extras?.getString(TracklistContract.EXTRA_EPISODE_GUESTS).orEmpty()
            val guestsLine = TracklistContract.formatTalkEpisodeGuestsLine(guestsRaw)
            val desc = extras?.getString(TracklistContract.EXTRA_SHOW_DESCRIPTION)
                ?: meta.description?.toString().orEmpty()
            val durSec = extras?.getInt(TracklistContract.EXTRA_EPISODE_DURATION_SEC, 0) ?: 0
            EpisodeCardModel(
                mediaId = item.mediaId,
                title = meta.title?.toString().orEmpty(),
                guestsLine = guestsLine,
                synopsis = desc,
                durationPill = RevampedPlayerLogic.formatEpisodeDurationPill(durSec),
                isActive = item.mediaId == activeId,
                isPlaying = playing
            )
        }
        val shouldStagger = pendingStaggerEpisodes && models.isNotEmpty()
        pendingStaggerEpisodes = false
        episodesAdapter.submitList(models) {
            if (shouldStagger) {
                RevampedMotionHelper.runStaggeredListEntrance(showBinding.showEpisodesRecycler)
            }
        }
    }

    private class SongsAdapter(
        private val imageScope: CoroutineScope,
        private val stationProvider: () -> RevampedTracklistStationItem?,
        private val onSongClick: (SongRowModel) -> Unit
    ) : ListAdapter<SongRowModel, SongsAdapter.SongVH>(SONG_DIFF) {

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = getItem(position).mediaId.hashCode().toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SongVH {
            val b = ItemRevampedSongRowBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return SongVH(b, imageScope, stationProvider, onSongClick)
        }

        override fun onBindViewHolder(holder: SongVH, position: Int) {
            holder.bind(getItem(position))
        }

        override fun onBindViewHolder(holder: SongVH, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it == RevampedFeedAdapter.PAYLOAD_ACTIVE_STATE }) {
                holder.bindActiveStateOnly(getItem(position))
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        class SongVH(
            private val b: ItemRevampedSongRowBinding,
            private val imageScope: CoroutineScope,
            private val stationProvider: () -> RevampedTracklistStationItem?,
            private val onSongClick: (SongRowModel) -> Unit
        ) : RecyclerView.ViewHolder(b.root) {
            private var row: SongRowModel? = null

            init {
                RevampedArtworkLoader.applyRoundedCornerClip(b.songRowArt, 12f)
                RevampedArtworkLoader.attachSpringPress(b.songRowRoot, 0.97f)
                b.songRowRoot.setOnClickListener { row?.let(onSongClick) }
            }

            fun bindActiveStateOnly(model: SongRowModel) {
                row = model
                b.songRowRoot.setBackgroundResource(
                    if (model.isActive) R.drawable.bg_revamped_card_active else R.drawable.bg_revamped_card_idle
                )
                b.songRowSubtitle.setTextColor(Color.parseColor(if (model.isActive) "#7C3AED" else "#6B7280"))
                if (model.isActive) {
                    b.songRowIndexOrDuration.visibility = View.GONE
                    b.songRowMiniEq.visibility = View.VISIBLE
                    b.songRowMiniEq.setAnimating(model.isPlaying)
                } else {
                    b.songRowMiniEq.visibility = View.GONE
                    b.songRowMiniEq.setAnimating(false)
                    if (model.durationText.isNotEmpty()) {
                        b.songRowIndexOrDuration.visibility = View.VISIBLE
                        b.songRowIndexOrDuration.text = model.durationText
                    } else {
                        b.songRowIndexOrDuration.visibility = View.GONE
                    }
                }
            }

            fun bind(model: SongRowModel) {
                bindActiveStateOnly(model)
                b.songRowTitle.text = model.title
                b.songRowSubtitle.text = model.subtitle

                val st = stationProvider()
                RevampedArtworkLoader.bindSongAlbumArt(
                    imageView = b.songRowArt,
                    scope = imageScope,
                    artist = model.artist,
                    songTitle = model.title,
                    skipAlbumArt = model.skipAlbumArt,
                    fallbackStationUri = st?.iconUri,
                    seriesName = st?.seriesName.orEmpty(),
                    stationName = st?.stationName.orEmpty()
                )
            }
        }

        companion object {
            private val SONG_DIFF = object : DiffUtil.ItemCallback<SongRowModel>() {
                override fun areItemsTheSame(a: SongRowModel, b: SongRowModel): Boolean = a.mediaId == b.mediaId
                override fun areContentsTheSame(a: SongRowModel, b: SongRowModel): Boolean = a == b
                override fun getChangePayload(oldItem: SongRowModel, newItem: SongRowModel): Any? {
                    return if (oldItem.title == newItem.title &&
                        oldItem.subtitle == newItem.subtitle &&
                        oldItem.artist == newItem.artist &&
                        oldItem.artVersion == newItem.artVersion &&
                        oldItem.skipAlbumArt == newItem.skipAlbumArt
                    ) {
                        RevampedFeedAdapter.PAYLOAD_ACTIVE_STATE
                    } else {
                        null
                    }
                }
            }
        }
    }

    private class EpisodesAdapter(
        private val onEpisodeClick: (EpisodeCardModel) -> Unit
    ) : ListAdapter<EpisodeCardModel, EpisodesAdapter.EpVH>(EP_DIFF) {

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = getItem(position).mediaId.hashCode().toLong()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): EpVH {
            val b = ItemRevampedEpisodeCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return EpVH(b, onEpisodeClick)
        }

        override fun onBindViewHolder(holder: EpVH, position: Int) {
            holder.bind(getItem(position))
        }

        class EpVH(
            private val b: ItemRevampedEpisodeCardBinding,
            private val onEpisodeClick: (EpisodeCardModel) -> Unit
        ) : RecyclerView.ViewHolder(b.root) {
            private var model: EpisodeCardModel? = null

            init {
                RevampedArtworkLoader.attachSpringPress(b.episodeCardRoot, 0.97f)
                b.episodeCardRoot.setOnClickListener { model?.let(onEpisodeClick) }
            }

            fun bind(ep: EpisodeCardModel) {
                model = ep
                b.episodeCardRoot.setBackgroundResource(
                    if (ep.isActive) R.drawable.bg_revamped_card_active else R.drawable.bg_revamped_card_idle
                )
                b.episodeCardTitle.text = ep.title
                if (ep.durationPill.isNotEmpty()) {
                    b.episodeCardDurationPill.visibility = View.VISIBLE
                    b.episodeCardDurationPill.text = ep.durationPill
                } else {
                    b.episodeCardDurationPill.visibility = View.GONE
                }
                if (ep.guestsLine.isNotEmpty()) {
                    b.episodeCardGuests.visibility = View.VISIBLE
                    b.episodeCardGuests.text = ep.guestsLine
                } else {
                    b.episodeCardGuests.visibility = View.GONE
                }
                b.episodeCardSynopsis.text = ep.synopsis.ifBlank { "Tap to play this episode." }

                if (ep.isActive) {
                    b.episodePlayBadge.visibility = View.GONE
                    b.episodeMiniEq.visibility = View.VISIBLE
                    b.episodeMiniEq.setAnimating(ep.isPlaying)
                } else {
                    b.episodeMiniEq.visibility = View.GONE
                    b.episodeMiniEq.setAnimating(false)
                    b.episodePlayBadge.visibility = View.VISIBLE
                }
            }
        }

        companion object {
            private val EP_DIFF = object : DiffUtil.ItemCallback<EpisodeCardModel>() {
                override fun areItemsTheSame(a: EpisodeCardModel, b: EpisodeCardModel): Boolean = a.mediaId == b.mediaId
                override fun areContentsTheSame(a: EpisodeCardModel, b: EpisodeCardModel): Boolean = a == b
            }
        }
    }
}
