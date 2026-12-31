package com.sc.gtradio.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.preference.PreferenceManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import com.sc.gtradio.R
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.databinding.ViewRevampedSettingsBinding
import com.sc.gtradio.media.MusicServiceConnection
import com.sc.gtradio.media.PlaybackMode
import com.sc.gtradio.media.Rpf3HeadsetPolishMode
import com.sc.gtradio.media.artwork.AlbumArtBulkScanner
import com.sc.gtradio.media.artwork.AlbumArtDownloader
import com.sc.gtradio.media.core.LibraryIndexCache
import com.sc.gtradio.media.core.RadioConfIni
import com.sc.gtradio.media.core.RadioConfKeySpec
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.RevampedHubLogic
import com.sc.gtradio.media.core.SleepTimerMode
import com.sc.gtradio.media.core.SleepTimerState
import com.sc.gtradio.media.core.TracklistCatalogCache
import com.sc.gtradio.media.core.TracklistContract
import com.sc.gtradio.media.lyrics.LyricsRepository
import com.sc.gtradio.media.rpf3.Rpf3CombineMode
import com.sc.gtradio.media.rpf3.Rpf3ContentOrigin
import com.sc.gtradio.media.rpf3.Rpf3KeyManager
import com.sc.gtradio.media.rpf3.Rpf3LibraryCombineMode
import com.sc.gtradio.media.rpf7.Rpf7KeyManager
import com.sc.gtradio.skins.BuiltInSkin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Bespoke Pearl-White + Aurora Settings controller rendered exclusively when
 * [BuiltInSkin.REVAMPED] is active (preserving legacy `PreferenceFragmentCompat` untouched for
 * Modern Car Head Unit and Classic skins).
 */
class RevampedSettingsController(
    private val activity: AppCompatActivity,
    private val binding: ViewRevampedSettingsBinding,
    private val musicServiceConnection: MusicServiceConnection,
    private val onPickAudioFolder: () -> Unit,
    private val onPickKeyFolder: () -> Unit,
    private val onPickThemeFolder: () -> Unit,
    private val onSkinChanged: () -> Unit,
    private val onRequestImagePick: (onPicked: (Uri) -> Unit) -> Unit = {},
    private val onRequestGrantWriteAccess: (initialTreeUri: Uri?, onGranted: () -> Unit) -> Unit = { _, _ -> },
    private val onRequestFolderPick: (onPicked: (Uri) -> Unit) -> Unit = {}
) {
    private val appCtx = activity.applicationContext
    private val prefs = PreferenceManager.getDefaultSharedPreferences(appCtx)
    private val density = activity.resources.displayMetrics.density
    private var lastCompletedArtVersion = -1
    private var latestSleepState: SleepTimerState = SleepTimerState()
    private var activeSleepSheetUpdater: ((SleepTimerState) -> Unit)? = null
    private var isBindingSwitches = false
    private var hasPopulatedCustomLibraries = false
    private val customizationSheet = RevampedCustomizationSheet(
        context = activity,
        scope = activity.lifecycleScope,
        musicServiceConnection = musicServiceConnection,
        onRequestImagePick = onRequestImagePick,
        onRequestGrantWriteAccess = onRequestGrantWriteAccess,
        onRequestFolderPick = onRequestFolderPick
    )

    private data class ChoiceOption(
        val value: String,
        val title: String,
        val description: String
    )

    init {
        binding.settingsAuroraBackground.setAuroraMode(AuroraMode.AMBIENT_CONTINUOUS)
        binding.settingsAuroraBackground.setStaticMode(false)

        setupInsets()
        setupVersionInfo()
        guardAllSwitches()
        bindInteractions()
        refreshAllSummaries()
        refreshStorageBreakdown()
        refreshCustomLibrariesSection()
        observeLiveFlows()
    }

    fun onResume(skipInitialRefresh: Boolean = false) {
        binding.settingsAuroraBackground.resumeAnimation()
        if (!skipInitialRefresh) {
            refreshAllSummaries()
            refreshStorageBreakdown()
            if (!hasPopulatedCustomLibraries) {
                refreshCustomLibrariesSection()
            }
        }
    }

    fun onPause() {
        binding.settingsAuroraBackground.pauseAnimation()
    }

    fun onDestroy() {
        activeSleepSheetUpdater = null
        binding.settingsAuroraBackground.pauseAnimation()
    }

    private fun setupInsets() {
        val padH = (20f * density).roundToInt()
        val padTop = (14f * density).roundToInt()
        val padBottom = (32f * density).roundToInt()
        ViewCompat.setOnApplyWindowInsetsListener(binding.revampedSettingsRoot) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            binding.settingsHeaderRow.updatePadding(
                left = padH + sys.left,
                top = padTop + sys.top,
                right = padH + sys.right,
                bottom = (10f * density).roundToInt()
            )
            binding.settingsScrollView.updatePadding(
                left = padH + sys.left,
                right = padH + sys.right,
                bottom = padBottom + sys.bottom
            )
            insets
        }
    }

    private fun setupVersionInfo() {
        val versionName = runCatching {
            val pi = appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
            pi.versionName ?: "1.0"
        }.getOrDefault("1.0")
        val versionCode = runCatching {
            val pi = appCtx.packageManager.getPackageInfo(appCtx.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        }.getOrDefault(1L)
        binding.settingsVersionPill.text = "v$versionName"
        binding.settingsAboutTitle.text = "GTRadio Revamped • v$versionName ($versionCode)"
    }

    private fun guardAllSwitches() {
        val switches: List<MaterialSwitch> = listOf(
            binding.settingsDynamicThemeSwitch,
            binding.settingsLoudnessSwitch,
            binding.settingsCarEqSwitch,
            binding.settingsAtmosphericSwitch,
            binding.settingsAdsSwitch,
            binding.settingsWeatherSwitch,
            binding.settingsNewsSwitch,
            binding.settingsShowMetadataSwitch,
            binding.settingsDownloadArtSwitch,
            binding.settingsOnlineLyricsSwitch,
            binding.settingsVerboseLoggingSwitch
        )
        for (sw in switches) {
            RevampedBrandPalette.styleRevampedSwitch(sw)
        }
    }

    private fun bindInteractions() {
        RevampedArtworkLoader.attachSpringPress(binding.settingsBackBtn, 0.90f)
        RevampedArtworkLoader.attachSpringPress(binding.settingsHeroSkinCard, 0.96f)
        RevampedArtworkLoader.attachSpringPress(binding.settingsHeroSleepCard, 0.96f)
        RevampedArtworkLoader.attachSpringPress(binding.settingsClearCacheBtn, 0.94f)

        binding.settingsBackBtn.setOnClickListener { activity.finish() }
        binding.settingsHeroSkinCard.setOnClickListener { showSkinPickerSheet() }
        binding.settingsHeroSleepCard.setOnClickListener { showSleepTimerSheet() }

        binding.settingsAudioFolderRow.setOnClickListener { onPickAudioFolder() }
        binding.settingsKeyFolderRow.setOnClickListener { onPickKeyFolder() }
        binding.settingsThemeFolderRow.setOnClickListener { onPickThemeFolder() }
        RevampedArtworkLoader.attachSpringPress(binding.settingsGrantWriteAccessBtn, 0.95f)
        binding.settingsGrantWriteAccessBtn.setOnClickListener {
            val rootUri = prefs.getString(appCtx.getString(R.string.radio_folders_uri_key), null)
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Uri.parse(it) }.getOrNull() }
            onRequestGrantWriteAccess(rootUri) {
                refreshCustomLibrariesSection()
            }
        }

        binding.settingsRescanRow.setOnClickListener {
            binding.settingsRescanSummary.text = "Rescanning audio library & themes..."
            RadioTelemetryBridge.notifyManualRescanRequested()
            activity.lifecycleScope.launch(Dispatchers.IO) {
                LibraryIndexCache.invalidate(appCtx)
                DynamicThemeManager.invalidateCache(appCtx)
                TracklistCatalogCache.invalidateAll(appCtx)
                prefs.edit().putLong("library_rescan_requested_at", System.currentTimeMillis()).apply()
                withContext(Dispatchers.Main.immediate) {
                    activity.finish()
                }
            }
        }

        binding.settingsClearCacheBtn.setOnClickListener { confirmClearCaches() }

        // Switches (guarded so programmatic state sync in refreshAllSummaries never triggers writes)
        binding.settingsDynamicThemeSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(appCtx.getString(R.string.enable_dynamic_theme_key), isChecked).apply()
        }
        binding.settingsLoudnessSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean("loudness_normalization_enabled", isChecked).apply()
        }
        binding.settingsCarEqSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean("car_stereo_eq_enabled", isChecked).apply()
        }
        binding.settingsAtmosphericSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(appCtx.getString(R.string.atmospheric_time_weather_cycle_key), isChecked).apply()
        }
        binding.settingsAdsSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(appCtx.getString(R.string.ads_enabled_preference_key), isChecked).apply()
        }
        binding.settingsWeatherSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(appCtx.getString(R.string.weather_chatter_enabled_preference_key), isChecked).apply()
        }
        binding.settingsNewsSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(appCtx.getString(R.string.news_reports_preference_key), isChecked).apply()
        }
        binding.settingsShowMetadataSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(appCtx.getString(R.string.show_song_metadata_key), isChecked).apply()
        }
        binding.settingsDownloadArtSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(appCtx.getString(R.string.download_album_art_key), isChecked).apply()
        }
        binding.settingsOnlineLyricsSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            LyricsRepository.setEnabled(appCtx, isChecked)
        }
        binding.settingsVerboseLoggingSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isBindingSwitches) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(appCtx.getString(R.string.verbose_logging_key), isChecked).apply()
            GTRadioLogger.setVerboseEnabled(isChecked)
            GTRadioLogger.syncMainThreadWatchdog()
        }

        // Bottom-sheet pickers with live dynamic summaries
        binding.settingsRpf3PolishRow.setOnClickListener { showRpf3PolishSheet() }
        binding.settingsGen2EngineRow.setOnClickListener { showGen2EngineSheet() }
        binding.settingsRpf3EngineRow.setOnClickListener { showRpf3EngineSheet() }
        binding.settingsRpf3CombineModeRow.setOnClickListener {
            if (RadioTelemetryBridge.rpf3CombineAvailable.value) {
                showRpf3CombineModeSheet()
            } else {
                Toast.makeText(activity, appCtx.getString(R.string.rpf3_library_combine_mode_requires_both), Toast.LENGTH_SHORT).show()
            }
        }
        binding.settingsRpf7EngineRow.setOnClickListener { showRpf7EngineSheet() }

        binding.settingsBulkArtScanRow.setOnClickListener {
            if (AlbumArtBulkScanner.state.value.isScanning) {
                AlbumArtBulkScanner.cancelScan()
                Toast.makeText(activity, "Album art scan cancelled.", Toast.LENGTH_SHORT).show()
            } else {
                AlbumArtBulkScanner.startScan(activity)
            }
        }
        binding.settingsClearLyricsCacheRow.setOnClickListener { confirmClearLyricsCache() }

        binding.settingsDiagnosticLogsRow.setOnClickListener { showDiagnosticReportSheet() }
    }

    fun refreshCustomLibrariesSection() {
        val rootAudioUri = prefs.getString(appCtx.getString(R.string.radio_folders_uri_key), "").orEmpty()
        val hasWrite = rootAudioUri.isBlank() || RadioConfIni.hasSafWritePermission(appCtx, rootAudioUri)
        binding.settingsWriteAccessBanner.visibility = if (rootAudioUri.isNotBlank() && !hasWrite) View.VISIBLE else View.GONE

        musicServiceConnection.fetchChildrenOnce("root", onResult = { groups ->
            hasPopulatedCustomLibraries = groups.isNotEmpty()
            populateCustomSeriesRows(groups)
        }, onError = {
            if (binding.settingsSeriesCustomizeList.childCount == 0) {
                binding.settingsSeriesCustomizeEmpty.visibility = View.VISIBLE
            }
        })
    }

    private fun populateCustomSeriesRows(groups: List<MediaItem>) {
        val container = binding.settingsSeriesCustomizeList
        container.removeAllViews()
        if (groups.isEmpty()) {
            binding.settingsSeriesCustomizeEmpty.visibility = View.VISIBLE
            return
        }
        binding.settingsSeriesCustomizeEmpty.visibility = View.GONE

        for ((idx, item) in groups.withIndex()) {
            if (idx > 0) {
                val divider = View(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (1f * density).roundToInt().coerceAtLeast(1)
                    ).apply {
                        marginStart = (68f * density).roundToInt()
                        marginEnd = (16f * density).roundToInt()
                    }
                    setBackgroundColor(Color.parseColor("#F3EEFF"))
                }
                container.addView(divider)
            }

            val extras = item.mediaMetadata.extras
            val groupId = item.mediaId
            val displayName = item.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: groupId
            val subEra = extras?.getString("series_sub_era").orEmpty()
            val format = extras?.getString("series_format").orEmpty()
            val seriesId = extras?.getString(RadioConfIni.EXTRA_SERIES_ID)
                ?.takeIf { it.isNotBlank() }
                ?: RadioConfIni.canonicalSeriesId(seriesSubEra = subEra, formatType = format)
            val folderUri = extras?.getString(RadioConfIni.EXTRA_SERIES_FOLDER_URI).orEmpty()
            val baseName = extras?.getString(RadioConfIni.EXTRA_BASE_DISPLAY_NAME).orEmpty().ifBlank { displayName }
            val customName = extras?.getString(RadioConfIni.EXTRA_CUSTOM_DISPLAY_NAME)?.takeIf { it.isNotBlank() }
            val confUri = extras?.getString(RadioConfIni.EXTRA_RADIOCONF_URI)?.takeIf { it.isNotBlank() }
            val iconFolder = extras?.getString(RadioConfIni.EXTRA_ICON_FOLDER)
                ?.takeIf { it.isNotBlank() }
                ?: RadioConfIni.DEFAULT_ICON_FOLDER
            val owningGroupId = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID).orEmpty()
            val epGroupId = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_GROUP_ID).orEmpty()
            val epSeriesId = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_SERIES_ID).orEmpty()
            val epFolderUri = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_FOLDER_URI).orEmpty()
            val epIconFolder = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_ICON_FOLDER)
                ?.takeIf { it.isNotBlank() }
                ?: RadioConfIni.DEFAULT_ICON_FOLDER
            val epConfUri = extras?.getString(Rpf3CombineMode.EXTRA_EPISODIC_OWNING_RADIOCONF_URI)
                ?.takeIf { it.isNotBlank() }
            val stCount = extras?.getInt("station_count", 0) ?: 0
            val logoUri = item.mediaMetadata.artworkUri

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val ph = (16f * density).roundToInt()
                val pv = (11f * density).roundToInt()
                setPadding(ph, pv, ph, pv)
                val tv = TypedValue()
                if (activity.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                    setBackgroundResource(tv.resourceId)
                }
            }

            val iconIv = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    (42f * density).roundToInt(),
                    (42f * density).roundToInt()
                )
                setBackgroundResource(R.drawable.bg_revamped_icon_tile)
            }
            RevampedArtworkLoader.applyRoundedCornerClip(iconIv, 10f)
            RevampedArtworkLoader.bindStationOrShowIcon(
                imageView = iconIv,
                scope = activity.lifecycleScope,
                explicitUri = logoUri,
                seriesName = displayName,
                label = displayName,
                fallbackRes = R.drawable.ic_revamped_radio_20,
                maxDimPx = RevampedArtworkLoader.TARGET_TILE_DIM_PX,
                seriesSubEra = subEra,
                seriesFormat = format,
                cornerRadiusDp = 10f
            )

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = (12f * density).roundToInt()
                    marginEnd = (8f * density).roundToInt()
                }
            }
            val titleTv = TextView(activity).apply {
                text = displayName
                setTextColor(Color.parseColor("#0F0D1A"))
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
            }
            val subTv = TextView(activity).apply {
                val stWord = if (stCount == 1) "Station" else "Stations"
                text = "$seriesId • $stCount $stWord"
                setTextColor(Color.parseColor("#6B7280"))
                textSize = 12f
                maxLines = 1
            }
            textCol.addView(titleTv)
            textCol.addView(subTv)

            val pill = TextView(activity).apply {
                text = "Customize"
                setTextColor(Color.parseColor("#7C3AED"))
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_revamped_filter_active)
                val ph = (11f * density).roundToInt()
                val pv = (5f * density).roundToInt()
                setPadding(ph, pv, ph, pv)
            }

            row.addView(iconIv)
            row.addView(textCol)
            row.addView(pill)

            row.setOnClickListener {
                if (folderUri.isBlank()) {
                    Toast.makeText(activity, "Rescan library once to enable radioconf.ini editing for this series.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                openSeriesBrowserForSettings(
                    browseGroupId = groupId,
                    seriesTarget = SeriesCustomizationTarget(
                        groupId = owningGroupId.ifBlank { groupId },
                        seriesId = seriesId,
                        folderUri = folderUri,
                        currentDisplayName = displayName,
                        baseDisplayName = baseName,
                        customDisplayName = customName,
                        currentLogoUri = logoUri,
                        iconFolder = iconFolder,
                        radioConfUri = confUri,
                        seriesSubEra = subEra,
                        seriesFormat = format,
                        episodicGroupId = epGroupId,
                        episodicSeriesId = epSeriesId,
                        episodicFolderUri = epFolderUri,
                        episodicIconFolder = epIconFolder,
                        episodicRadioConfUri = epConfUri
                    )
                )
            }
            container.addView(row)
        }
    }

    private fun openSeriesBrowserForSettings(
        browseGroupId: String,
        seriesTarget: SeriesCustomizationTarget
    ) {
        musicServiceConnection.fetchChildrenOnce(browseGroupId, onResult = { liveItems ->
            musicServiceConnection.fetchChildrenOnce(
                TracklistContract.GROUP_PREFIX + browseGroupId,
                onResult = { tlItems ->
                    launchSeriesBrowserSheet(browseGroupId, seriesTarget, liveItems, tlItems)
                },
                onError = {
                    launchSeriesBrowserSheet(browseGroupId, seriesTarget, liveItems, emptyList())
                }
            )
        }, onError = {
            launchSeriesBrowserSheet(browseGroupId, seriesTarget, emptyList(), emptyList())
        })
    }

    private fun launchSeriesBrowserSheet(
        browseGroupId: String,
        seriesTarget: SeriesCustomizationTarget,
        liveItems: List<MediaItem>,
        tlItems: List<MediaItem>
    ) {
        val isCombinedSeries = Rpf3CombineMode.isCombinedGroupId(browseGroupId) ||
            seriesTarget.episodicFolderUri.isNotBlank()
        val seenCompositeKeys = HashSet<String>()
        val targets = ArrayList<ItemCustomizationTarget>()
        val keySpecsByFolder = HashMap<String, MutableList<RadioConfKeySpec>>()

        fun addKeySpec(folderUri: String, key: String, title: String) {
            keySpecsByFolder.getOrPut(folderUri) { ArrayList() }.add(RadioConfKeySpec(key, title))
        }

        for (st in liveItems) {
            val stExtras = st.mediaMetadata.extras
            val title = st.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: st.mediaId
            val key = stExtras?.getString(RadioConfIni.EXTRA_ENTRY_KEY)
                ?.takeIf { it.isNotBlank() }
                ?: RadioConfIni.normalizeEntryKey(title)
            val isEpSplit = title.endsWith(" (Episodic)", ignoreCase = true)
            val routeToEp = isCombinedSeries && seriesTarget.episodicFolderUri.isNotBlank() &&
                Rpf3CombineMode.resolveOwningOriginForEntryKey(key, isEpSplit) == Rpf3ContentOrigin.EPISODIC
            val ownerFolderUri = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicFolderUri else seriesTarget.folderUri
            val ownerGroupId = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicGroupId.ifBlank { seriesTarget.groupId } else seriesTarget.groupId
            val ownerSeriesId = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_SERIES_ID)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicSeriesId.ifBlank { "gen3_eflc" } else seriesTarget.seriesId
            val ownerIconFolder = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicIconFolder else seriesTarget.iconFolder
            val ownerConfUri = stExtras?.getString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicRadioConfUri else seriesTarget.radioConfUri

            if (key.isNotEmpty() && seenCompositeKeys.add("$ownerFolderUri|$key")) {
                addKeySpec(ownerFolderUri, key, title)
                targets.add(
                    ItemCustomizationTarget(
                        groupId = ownerGroupId,
                        seriesId = ownerSeriesId,
                        folderUri = ownerFolderUri,
                        seriesName = seriesTarget.currentDisplayName,
                        entryKey = key,
                        itemTitle = title,
                        itemKindLabel = "Radio Station",
                        currentIconUri = st.mediaMetadata.artworkUri,
                        fallbackIconRes = R.drawable.ic_revamped_radio_20,
                        iconFolder = ownerIconFolder,
                        radioConfUri = ownerConfUri,
                        seriesSubEra = stExtras?.getString("series_sub_era").orEmpty().ifBlank { seriesTarget.seriesSubEra },
                        seriesFormat = seriesTarget.seriesFormat,
                        mediaId = st.mediaId
                    )
                )
            }
        }

        for (tl in tlItems) {
            val id = tl.mediaId
            val extras = tl.mediaMetadata.extras
            val isTalkOrPod = id.startsWith(TracklistContract.TALK_SHOW_PREFIX) ||
                id.startsWith(TracklistContract.PODCAST_SHOW_PREFIX)
            val isMix = id.startsWith(TracklistContract.STATION_PREFIX + TracklistContract.RPF9_MIX_STATION_PREFIX)
            if (!isTalkOrPod && !isMix) continue

            val rawTitle = tl.mediaMetadata.title?.toString()?.takeIf { it.isNotBlank() } ?: id
            val key = extras?.getString(RadioConfIni.EXTRA_ENTRY_KEY)
                ?.takeIf { it.isNotBlank() }
                ?: RadioConfIni.normalizeEntryKey(id.substringAfterLast("::", rawTitle))
            val isPod = extras?.getBoolean(TracklistContract.EXTRA_IS_PODCAST_EPISODE, false) == true ||
                id.startsWith(TracklistContract.PODCAST_SHOW_PREFIX)
            val isEpisodicTalk = isCombinedSeries && !isPod && !isMix &&
                key.startsWith("eflc_", ignoreCase = true)
            // Tag episodic talk show rows clearly in Combined Mode (e.g. "Integrity 2.0 (Episodic)")
            val displayTitle = if (isEpisodicTalk && !rawTitle.endsWith("(Episodic)", ignoreCase = true)) {
                "$rawTitle (Episodic)"
            } else {
                rawTitle
            }
            val routeToEp = isCombinedSeries && seriesTarget.episodicFolderUri.isNotBlank() &&
                Rpf3CombineMode.resolveOwningOriginForEntryKey(key, isEpisodicTalk) == Rpf3ContentOrigin.EPISODIC
            val ownerFolderUri = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_FOLDER_URI)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicFolderUri else seriesTarget.folderUri
            val ownerGroupId = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_GROUP_ID)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicGroupId.ifBlank { seriesTarget.groupId } else seriesTarget.groupId
            val ownerSeriesId = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_SERIES_ID)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicSeriesId.ifBlank { "gen3_eflc" } else seriesTarget.seriesId
            val ownerIconFolder = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_ICON_FOLDER)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicIconFolder else seriesTarget.iconFolder
            val ownerConfUri = extras?.getString(Rpf3CombineMode.EXTRA_OWNING_RADIOCONF_URI)
                ?.takeIf { it.isNotBlank() }
                ?: if (routeToEp) seriesTarget.episodicRadioConfUri else seriesTarget.radioConfUri

            if (key.isNotEmpty() && seenCompositeKeys.add("$ownerFolderUri|$key")) {
                val kind = when {
                    isMix -> "Club Mix"
                    isPod -> "Podcast"
                    else -> "Talk Radio"
                }
                val fallback = when {
                    isMix -> R.drawable.ic_revamped_music_note_20
                    isPod -> R.drawable.ic_revamped_mic_20
                    else -> R.drawable.ic_revamped_radio_20
                }
                addKeySpec(ownerFolderUri, key, displayTitle)
                targets.add(
                    ItemCustomizationTarget(
                        groupId = ownerGroupId,
                        seriesId = ownerSeriesId,
                        folderUri = ownerFolderUri,
                        seriesName = seriesTarget.currentDisplayName,
                        entryKey = key,
                        itemTitle = displayTitle,
                        itemKindLabel = kind,
                        currentIconUri = tl.mediaMetadata.artworkUri,
                        fallbackIconRes = fallback,
                        iconFolder = ownerIconFolder,
                        radioConfUri = ownerConfUri,
                        seriesSubEra = if (routeToEp) "gen3_eflc" else seriesTarget.seriesSubEra,
                        seriesFormat = seriesTarget.seriesFormat,
                        mediaId = id
                    )
                )
            }
        }

        val enrichedTargets = targets.map { t ->
            t.copy(fallbackKeySpecs = keySpecsByFolder[t.folderUri].orEmpty())
        }
        val baseKeySpecs = keySpecsByFolder[seriesTarget.folderUri].orEmpty()
        customizationSheet.showSeriesCatalogBrowser(
            seriesTarget = seriesTarget.copy(
                fallbackKeySpecs = baseKeySpecs,
                items = enrichedTargets
            ),
            items = enrichedTargets,
            onAnyChanged = {
                activity.lifecycleScope.launch {
                    kotlinx.coroutines.delay(120L)
                    refreshCustomLibrariesSection()
                }
            }
        )
    }

    fun refreshAllSummaries() {
        val activeSkin = BuiltInSkin.fromPrefs(appCtx)
        binding.settingsHeroSkinValue.text = activeSkin.displayName.replace(" (Default)", "")

        val audioUri = prefs.getString(appCtx.getString(R.string.radio_folders_uri_key), "").orEmpty()
        binding.settingsAudioFolderSummary.text = if (audioUri.isBlank()) {
            "Tap to select your root audio folder"
        } else {
            formatUriLabel(audioUri)
        }

        val themeUri = prefs.getString(appCtx.getString(R.string.dynamic_theme_uri_key), "").orEmpty()
        binding.settingsThemeFolderSummary.text = if (themeUri.isBlank()) {
            "Auto-detected inside library root"
        } else {
            formatUriLabel(themeUri)
        }

        updateKeyStatusSummary()

        isBindingSwitches = true
        try {
            binding.settingsDynamicThemeSwitch.isChecked = DynamicThemeManager.isDynamicThemeEnabled(appCtx)
            binding.settingsLoudnessSwitch.isChecked = prefs.getBoolean("loudness_normalization_enabled", true)
            binding.settingsCarEqSwitch.isChecked = prefs.getBoolean("car_stereo_eq_enabled", false)
            binding.settingsAtmosphericSwitch.isChecked =
                prefs.getBoolean(appCtx.getString(R.string.atmospheric_time_weather_cycle_key), true)
            binding.settingsAdsSwitch.isChecked =
                prefs.getBoolean(appCtx.getString(R.string.ads_enabled_preference_key), true)
            binding.settingsWeatherSwitch.isChecked =
                prefs.getBoolean(appCtx.getString(R.string.weather_chatter_enabled_preference_key), true)
            binding.settingsNewsSwitch.isChecked =
                prefs.getBoolean(appCtx.getString(R.string.news_reports_preference_key), true)
            binding.settingsShowMetadataSwitch.isChecked =
                prefs.getBoolean(appCtx.getString(R.string.show_song_metadata_key), true)
            binding.settingsDownloadArtSwitch.isChecked =
                prefs.getBoolean(appCtx.getString(R.string.download_album_art_key), true)
            binding.settingsOnlineLyricsSwitch.isChecked = LyricsRepository.isEnabled(appCtx)
            binding.settingsVerboseLoggingSwitch.isChecked =
                prefs.getBoolean(appCtx.getString(R.string.verbose_logging_key), true)
        } finally {
            isBindingSwitches = false
        }

        refreshLyricsCacheSummary()
        updateEngineAndPolishSummaries()
        updateSleepHero(latestSleepState)
    }

    fun updateKeyStatusSummary(customStatus: String? = null) {
        if (customStatus != null) {
            binding.settingsKeyFolderSummary.text = customStatus
            return
        }
        val rpf3Status = Rpf3KeyManager.getStatusLabel(appCtx)
        val rpf7Status = if (Rpf7KeyManager.isUnlocked(appCtx)) "Unlocked" else "Locked"
        binding.settingsKeyFolderSummary.text = "Gen3.1 (RPF3): $rpf3Status • Gen3.2 (RPF7): $rpf7Status"
    }

    private fun updateEngineAndPolishSummaries() {
        val polishPref = prefs.getString(Rpf3HeadsetPolishMode.PREF_KEY, Rpf3HeadsetPolishMode.OFF.prefValue)
        binding.settingsRpf3PolishSummary.text = when (Rpf3HeadsetPolishMode.fromPref(polishPref)) {
            Rpf3HeadsetPolishMode.OFF -> appCtx.getString(R.string.rpf3_headset_polish_mode_off)
            Rpf3HeadsetPolishMode.SUBTLE -> appCtx.getString(R.string.rpf3_headset_polish_mode_subtle)
            Rpf3HeadsetPolishMode.WARM -> appCtx.getString(R.string.rpf3_headset_polish_mode_warm)
        }

        val gen2Val = prefs.getString(appCtx.getString(R.string.gen2_broadcast_engine_mode_key), "enhanced_rdhq_hybrid")
        binding.settingsGen2EngineSummary.text = if (gen2Val == "authentic_1to1") {
            appCtx.getString(R.string.gen2_broadcast_engine_mode_authentic)
        } else {
            appCtx.getString(R.string.gen2_broadcast_engine_mode_hybrid)
        }

        val rpf3Val = prefs.getString(appCtx.getString(R.string.rpf3_broadcast_engine_mode_key), "enhanced_hybrid")
        binding.settingsRpf3EngineSummary.text = if (rpf3Val == "authentic_1to1") {
            appCtx.getString(R.string.rpf3_broadcast_engine_mode_authentic)
        } else {
            appCtx.getString(R.string.rpf3_broadcast_engine_mode_hybrid)
        }

        updateRpf3CombineModeRow(RadioTelemetryBridge.rpf3CombineAvailable.value)

        val rpf7Val = prefs.getString(appCtx.getString(R.string.rpf7_broadcast_engine_mode_key), "enhanced_hybrid")
        binding.settingsRpf7EngineSummary.text = if (rpf7Val == "authentic_1to1") {
            appCtx.getString(R.string.rpf7_broadcast_engine_mode_authentic)
        } else {
            appCtx.getString(R.string.rpf7_broadcast_engine_mode_hybrid)
        }
    }

    private fun updateRpf3CombineModeRow(available: Boolean) {
        val mode = Rpf3LibraryCombineMode.fromPref(prefs.getString(Rpf3LibraryCombineMode.PREF_KEY, null))
        binding.settingsRpf3CombineModeRow.isEnabled = available
        binding.settingsRpf3CombineModeRow.alpha = if (available) 1.0f else 0.48f
        if (!available) {
            binding.settingsRpf3CombineModeSummary.text = appCtx.getString(R.string.rpf3_library_combine_mode_requires_both)
            binding.settingsRpf3CombineModeSummary.setTextColor(Color.parseColor("#6B7280"))
        } else {
            binding.settingsRpf3CombineModeSummary.text = when (mode) {
                Rpf3LibraryCombineMode.SEPARATED -> appCtx.getString(R.string.rpf3_library_combine_mode_separated)
                Rpf3LibraryCombineMode.COMBINED_UNIFIED -> appCtx.getString(R.string.rpf3_library_combine_mode_unified)
                Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT -> appCtx.getString(R.string.rpf3_library_combine_mode_smart_split)
            }
            binding.settingsRpf3CombineModeSummary.setTextColor(Color.parseColor("#7C3AED"))
        }
    }

    private fun showRpf3CombineModeSheet() {
        val current = Rpf3LibraryCombineMode.fromPref(prefs.getString(Rpf3LibraryCombineMode.PREF_KEY, null)).prefValue
        val options = listOf(
            ChoiceOption(
                value = Rpf3LibraryCombineMode.SEPARATED.prefValue,
                title = appCtx.getString(R.string.rpf3_library_combine_mode_separated),
                description = "Keep Base and Episodic Gen3.1 folders as separate library cards."
            ),
            ChoiceOption(
                value = Rpf3LibraryCombineMode.COMBINED_UNIFIED.prefValue,
                title = appCtx.getString(R.string.rpf3_library_combine_mode_unified),
                description = "Merge Base + Episodic into one 22-station dial with origin-isolated hosts and pooled broadcasts."
            ),
            ChoiceOption(
                value = Rpf3LibraryCombineMode.COMBINED_SMART_SPLIT.prefValue,
                title = appCtx.getString(R.string.rpf3_library_combine_mode_smart_split),
                description = "Merge the 5 same-host shared stations while splitting the 5 dual-personality stations into Base and (Episodic) channels."
            )
        )
        showChoiceSheet(
            title = appCtx.getString(R.string.rpf3_library_combine_mode_title),
            subtitle = "Merges purely in memory — physical folders and radioconf.ini stay untouched.",
            options = options,
            selectedValue = current
        ) { picked ->
            prefs.edit().putString(Rpf3LibraryCombineMode.PREF_KEY, picked).apply()
            updateRpf3CombineModeRow(RadioTelemetryBridge.rpf3CombineAvailable.value)
            activity.lifecycleScope.launch {
                kotlinx.coroutines.delay(100L)
                refreshCustomLibrariesSection()
            }
        }
    }

    fun refreshStorageBreakdown() {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val stats = RevampedHubLogic.computeOfflineStorageStats(appCtx.filesDir, appCtx.cacheDir)
            val artBytes = stats.albumArtBytes
            val iconBytes = stats.gen4IconsBytes
            val decodedBytes = stats.decodedAndIndexBytes
            val grandTotal = stats.totalBytes

            withContext(Dispatchers.Main.immediate) {
                val totalMb = formatMb(grandTotal)
                val artMb = formatMb(artBytes)
                val iconMb = formatMb(iconBytes)
                val decMb = formatMb(decodedBytes)

                binding.settingsCacheTotalLabel.text = "$totalMb used offline"
                binding.settingsCacheBreakdownText.text =
                    "Album Art $artMb • Gen4 Icons $iconMb • Decoded & Index $decMb"

                fun setWeight(v: View, w: Float) {
                    val lp = v.layoutParams as? LinearLayout.LayoutParams ?: return
                    lp.weight = w.coerceAtLeast(0.08f)
                    v.layoutParams = lp
                }
                if (grandTotal > 0L) {
                    setWeight(binding.settingsCacheBarArt, artBytes.toFloat() / grandTotal.toFloat())
                    setWeight(binding.settingsCacheBarIcons, iconBytes.toFloat() / grandTotal.toFloat())
                    setWeight(binding.settingsCacheBarDecoded, decodedBytes.toFloat() / grandTotal.toFloat())
                } else {
                    setWeight(binding.settingsCacheBarArt, 1f)
                    setWeight(binding.settingsCacheBarIcons, 1f)
                    setWeight(binding.settingsCacheBarDecoded, 1f)
                }
            }
        }
    }

    private fun refreshLyricsCacheSummary() {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val (count, bytes) = LyricsRepository.getCacheStats(appCtx)
            val label = if (count == 0) {
                "0 tracks • 0 KB"
            } else {
                val unit = if (count == 1) "file" else "files"
                val sizeStr = if (bytes < 1024L * 1024L) {
                    "${((bytes + 512L) / 1024L).coerceAtLeast(1L)} KB"
                } else {
                    formatMb(bytes)
                }
                "$count cached $unit • $sizeStr"
            }
            withContext(Dispatchers.Main.immediate) {
                binding.settingsClearLyricsCacheSummary.text = label
            }
        }
    }

    private fun confirmClearLyricsCache() {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val (count, _) = LyricsRepository.getCacheStats(appCtx)
            withContext(Dispatchers.Main.immediate) {
                if (count == 0) {
                    Toast.makeText(activity, "Lyrics cache is already empty.", Toast.LENGTH_SHORT).show()
                    return@withContext
                }
                AlertDialog.Builder(activity)
                    .setTitle("Clear Lyrics Cache")
                    .setMessage("Delete cached LRCLIB lyrics files? Your saved per-track sync offsets will be kept.")
                    .setPositiveButton("Clear") { _, _ ->
                        activity.lifecycleScope.launch(Dispatchers.IO) {
                            val (deleted, freedBytes) = LyricsRepository.clearCache(appCtx, clearOffsets = false)
                            val sizeStr = if (freedBytes < 1024L * 1024L) {
                                "${((freedBytes + 512L) / 1024L).coerceAtLeast(0L)} KB"
                            } else {
                                formatMb(freedBytes)
                            }
                            withContext(Dispatchers.Main.immediate) {
                                refreshLyricsCacheSummary()
                                refreshStorageBreakdown()
                                Toast.makeText(activity, "Cleared $deleted cached lyrics file(s) ($sizeStr).", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }
    }

    private fun confirmClearCaches() {
        AlertDialog.Builder(activity)
            .setTitle("Clear Offline Caches")
            .setMessage("Delete cached album covers and temporary decoded audio files? Your library folders, keys, and settings are untouched.")
            .setPositiveButton("Clear") { _, _ ->
                AlbumArtBulkScanner.cancelScan("Scan cancelled due to cache clear.")
                activity.lifecycleScope.launch(Dispatchers.IO) {
                    val (_, artFreed) = AlbumArtDownloader.clearAlbumArtCache(appCtx)
                    val tempFreed = clearTempDecodedCache(appCtx.cacheDir)
                    val totalFreed = formatMb(artFreed + tempFreed)
                    withContext(Dispatchers.Main.immediate) {
                        refreshStorageBreakdown()
                        Toast.makeText(activity, "Cleared $totalFreed of cached data.", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun observeLiveFlows() {
        lastCompletedArtVersion = AlbumArtBulkScanner.state.value.completedVersion
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    RadioTelemetryBridge.rpf3CombineAvailable.collect { available ->
                        updateRpf3CombineModeRow(available)
                    }
                }
                launch {
                    RadioTelemetryBridge.sleepTimer.collect { state ->
                        latestSleepState = state
                        updateSleepHero(state)
                        activeSleepSheetUpdater?.invoke(state)
                    }
                }
                launch {
                    AlbumArtBulkScanner.state.collect { scanState ->
                        if (scanState.isScanning) {
                            binding.settingsBulkArtScanTitle.text = "Cancel Album Art Scan"
                            binding.settingsBulkArtScanSummary.text = if (scanState.progressTotal > 0) {
                                "Scanning (${scanState.progressCurrent}/${scanState.progressTotal}): ${scanState.currentTrackLabel}"
                            } else {
                                scanState.statusMessage ?: "Preparing tracklists... tap to cancel"
                            }
                        } else {
                            binding.settingsBulkArtScanTitle.text = appCtx.getString(R.string.scan_album_art_title)
                            binding.settingsBulkArtScanSummary.text =
                                scanState.statusMessage ?: appCtx.getString(R.string.scan_album_art_summary)
                            if (scanState.completedVersion != lastCompletedArtVersion) {
                                lastCompletedArtVersion = scanState.completedVersion
                                refreshStorageBreakdown()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun updateSleepHero(state: SleepTimerState) {
        val isSpoken = musicServiceConnection.sessionExtras.value
            ?.getBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, false) == true
        if (state.isActive) {
            binding.settingsHeroSleepValue.text = state.formattedSummary(isSpoken)
            binding.settingsHeroSleepValue.setTextColor(Color.parseColor("#7C3AED"))
        } else {
            binding.settingsHeroSleepValue.text = "Off"
            binding.settingsHeroSleepValue.setTextColor(Color.parseColor("#0F0D1A"))
        }
    }

    private fun showSkinPickerSheet() {
        val current = BuiltInSkin.fromPrefs(appCtx).prefValue
        val options = listOf(
            ChoiceOption(
                value = BuiltInSkin.REVAMPED.prefValue,
                title = "GTRadio Revamped",
                description = "Pearl-white & aurora 3-tab hub, tall Tune In cards, and fullscreen silk visualizer."
            ),
            ChoiceOption(
                value = BuiltInSkin.MODERN_HEAD_UNIT.prefValue,
                title = "Modern Car Head Unit",
                description = "Automotive dashboard tuner with live spectrum meters and day/night presets."
            ),
            ChoiceOption(
                value = BuiltInSkin.CLASSIC.prefValue,
                title = "Classic (Original)",
                description = "Original lightweight GTRadio series & station list layout."
            )
        )
        showChoiceSheet(
            title = "Built-In UI Skin",
            subtitle = "Choose your preferred GTRadio visual experience.",
            options = options,
            selectedValue = current
        ) { picked ->
            if (picked != current) {
                prefs.edit().putString(BuiltInSkin.PREF_KEY, picked).apply()
                onSkinChanged()
            }
        }
    }

    private fun showRpf3PolishSheet() {
        val current = prefs.getString(Rpf3HeadsetPolishMode.PREF_KEY, Rpf3HeadsetPolishMode.OFF.prefValue)
            ?: Rpf3HeadsetPolishMode.OFF.prefValue
        val options = listOf(
            ChoiceOption("off", appCtx.getString(R.string.rpf3_headset_polish_mode_off), "Bit-exact original Gen3.1 audio with no headset EQ."),
            ChoiceOption("subtle", appCtx.getString(R.string.rpf3_headset_polish_mode_subtle), "Gently tames harsh 32 kHz upper-mid grain on headphones."),
            ChoiceOption("warm", appCtx.getString(R.string.rpf3_headset_polish_mode_warm), "De-harsh smoothing plus gentle low-end warmth for headsets.")
        )
        showChoiceSheet(
            title = appCtx.getString(R.string.rpf3_headset_polish_mode_title),
            subtitle = "Applies live mid-song on Gen3.1 (RPF3) stations only.",
            options = options,
            selectedValue = current
        ) { picked ->
            prefs.edit().putString(Rpf3HeadsetPolishMode.PREF_KEY, picked).apply()
            updateEngineAndPolishSummaries()
        }
    }

    private fun showGen2EngineSheet() {
        val key = appCtx.getString(R.string.gen2_broadcast_engine_mode_key)
        val current = prefs.getString(key, "enhanced_rdhq_hybrid") ?: "enhanced_rdhq_hybrid"
        val options = listOf(
            ChoiceOption("enhanced_rdhq_hybrid", appCtx.getString(R.string.gen2_broadcast_engine_mode_hybrid), "Anti-repeat RDHQ queues, station advert rules, and clean intro/outro preservation."),
            ChoiceOption("authentic_1to1", appCtx.getString(R.string.gen2_broadcast_engine_mode_authentic), "Original per-category ring buffers, max 2 songs/break, and mid-song tune-in.")
        )
        showChoiceSheet(
            title = appCtx.getString(R.string.gen2_broadcast_engine_mode_title),
            subtitle = "Changes apply live on Gen2 stations.",
            options = options,
            selectedValue = current
        ) { picked ->
            prefs.edit().putString(key, picked).apply()
            updateEngineAndPolishSummaries()
        }
    }

    private fun showRpf3EngineSheet() {
        val key = appCtx.getString(R.string.rpf3_broadcast_engine_mode_key)
        val current = prefs.getString(key, "enhanced_hybrid") ?: "enhanced_hybrid"
        val options = listOf(
            ChoiceOption("enhanced_hybrid", appCtx.getString(R.string.rpf3_broadcast_engine_mode_hybrid), "Age-biased anti-repeat selection, balanced -6 dB ducking, 12m TOD cooldown."),
            ChoiceOption("authentic_1to1", appCtx.getString(R.string.rpf3_broadcast_engine_mode_authentic), "10-slot song & 5-slot DJ history, continuous mixes, -8 dB symmetric ducking.")
        )
        showChoiceSheet(
            title = appCtx.getString(R.string.rpf3_broadcast_engine_mode_title),
            subtitle = "Changes apply live on Gen3.1 (RPF3) stations.",
            options = options,
            selectedValue = current
        ) { picked ->
            prefs.edit().putString(key, picked).apply()
            updateEngineAndPolishSummaries()
        }
    }

    private fun showRpf7EngineSheet() {
        val key = appCtx.getString(R.string.rpf7_broadcast_engine_mode_key)
        val current = prefs.getString(key, "enhanced_hybrid") ?: "enhanced_hybrid"
        val options = listOf(
            ChoiceOption("enhanced_hybrid", appCtx.getString(R.string.rpf7_broadcast_engine_mode_hybrid), "RDHQ anti-starvation queues, pre-roll intro fallback, smooth -4.4 dB ducking."),
            ChoiceOption("authentic_1to1", appCtx.getString(R.string.rpf7_broadcast_engine_mode_authentic), "10-slot ring buffers, strict original cooldowns, -6 dB equal-power ducking.")
        )
        showChoiceSheet(
            title = appCtx.getString(R.string.rpf7_broadcast_engine_mode_title),
            subtitle = "Changes apply live on Gen3.2 / Gen3.3 (RPF7) stations.",
            options = options,
            selectedValue = current
        ) { picked ->
            prefs.edit().putString(key, picked).apply()
            updateEngineAndPolishSummaries()
        }
    }

    private fun showChoiceSheet(
        title: String,
        subtitle: String,
        options: List<ChoiceOption>,
        selectedValue: String,
        onSelected: (String) -> Unit
    ) {
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(activity)
        val ctx = dialog.context
        fun dp(v: Float): Int = (v * density).roundToInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(22f), dp(14f), dp(22f), dp(28f))
        }
        root.addView(View(ctx).apply {
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16f)
            }
        })
        root.addView(TextView(ctx).apply {
            text = title
            setTextColor(Color.parseColor("#0F0D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(ctx).apply {
            text = subtitle
            setTextColor(Color.parseColor("#6B7280"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3f)
                bottomMargin = dp(14f)
            }
        })

        for (opt in options) {
            val isSelected = opt.value == selectedValue
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(
                    if (isSelected) R.drawable.bg_revamped_card_active else R.drawable.bg_revamped_card_idle
                )
                setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(10f)
                }
            }
            card.addView(TextView(ctx).apply {
                text = if (isSelected) "${opt.title}  •  Active" else opt.title
                setTextColor(Color.parseColor(if (isSelected) "#7C3AED" else "#0F0D1A"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                setTypeface(null, Typeface.BOLD)
            })
            card.addView(TextView(ctx).apply {
                text = opt.description
                setTextColor(Color.parseColor("#6B7280"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(3f) }
            })
            card.setOnClickListener {
                onSelected(opt.value)
                dialog.dismiss()
            }
            root.addView(card)
        }

        dialog.setContentView(root)
        dialog.show()
    }

    private fun showSleepTimerSheet() {
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(activity)
        val ctx = dialog.context
        fun dp(v: Float): Int = (v * density).roundToInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(22f), dp(14f), dp(22f), dp(28f))
        }
        root.addView(View(ctx).apply {
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16f)
            }
        })
        root.addView(TextView(ctx).apply {
            text = "Sleep Timer"
            setTextColor(Color.parseColor("#0F0D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(null, Typeface.BOLD)
        })
        val statusTv = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(3f)
                bottomMargin = dp(16f)
            }
        }
        root.addView(statusTv)

        val presetsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val presetViews = LinkedHashMap<Int, TextView>()
        for (min in intArrayOf(15, 30, 45, 60)) {
            val btn = TextView(ctx).apply {
                text = "$min min"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(null, Typeface.BOLD)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(42f), 1f).apply {
                    marginEnd = if (min == 60) 0 else dp(8f)
                }
                setOnClickListener { musicServiceConnection.setSleepTimerMinutes(min) }
            }
            presetViews[min] = btn
            presetsRow.addView(btn)
        }
        root.addView(presetsRow)

        val eotBtn = TextView(ctx).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42f)
            ).apply { topMargin = dp(10f) }
            setOnClickListener { musicServiceConnection.setSleepTimerEndOfTrack() }
        }
        root.addView(eotBtn)

        val cancelBtn = TextView(ctx).apply {
            text = "Turn Off Sleep Timer"
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            setTextColor(Color.parseColor("#DC2626"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42f)
            ).apply { topMargin = dp(12f) }
            setOnClickListener {
                musicServiceConnection.cancelSleepTimer()
                dialog.dismiss()
            }
        }
        root.addView(cancelBtn)

        val updater: (SleepTimerState) -> Unit = { state ->
            val modeStr = musicServiceConnection.sessionExtras.value?.getString(TracklistContract.EXTRA_PLAYBACK_MODE)
            val isTracklist = modeStr == PlaybackMode.TRACKLIST.name
            val isSpoken = musicServiceConnection.sessionExtras.value?.getBoolean(TracklistContract.EXTRA_IS_TALK_EPISODE, false) == true

            statusTv.text = if (state.isActive) {
                state.formattedSummary(isSpoken)
            } else {
                "Gently fades audio out over 8 seconds before pausing."
            }
            statusTv.setTextColor(Color.parseColor(if (state.isActive) "#7C3AED" else "#6B7280"))

            val activeMin = if (state.mode == SleepTimerMode.DURATION) (state.totalDurationMs / 60_000L).toInt() else -1
            for ((min, tv) in presetViews) {
                val sel = (min == activeMin)
                tv.setBackgroundResource(if (sel) R.drawable.bg_revamped_filter_active else R.drawable.bg_revamped_filter_idle)
                tv.setTextColor(Color.parseColor(if (sel) "#7C3AED" else "#374151"))
            }

            if (isTracklist) {
                eotBtn.visibility = View.VISIBLE
                eotBtn.text = if (isSpoken) "End of Current Episode" else "End of Current Song"
                val sel = state.mode == SleepTimerMode.END_OF_TRACK
                eotBtn.setBackgroundResource(if (sel) R.drawable.bg_revamped_filter_active else R.drawable.bg_revamped_filter_idle)
                eotBtn.setTextColor(Color.parseColor(if (sel) "#7C3AED" else "#374151"))
            } else {
                eotBtn.visibility = View.GONE
            }
            cancelBtn.visibility = if (state.isActive) View.VISIBLE else View.GONE
        }

        activeSleepSheetUpdater = updater
        dialog.setOnDismissListener {
            if (activeSleepSheetUpdater === updater) activeSleepSheetUpdater = null
        }
        updater(latestSleepState)
        dialog.setContentView(root)
        dialog.show()
    }

    private fun showDiagnosticReportSheet() {
        val dialog = RevampedBrandPalette.createRevampedBottomSheetDialog(activity)
        val ctx = dialog.context
        fun dp(v: Float): Int = (v * density).roundToInt()

        var reportText = "Loading diagnostic report..."

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(20f), dp(14f), dp(20f), dp(24f))
        }
        root.addView(View(ctx).apply {
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            layoutParams = LinearLayout.LayoutParams(dp(36f), dp(4f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14f)
            }
        })
        root.addView(TextView(ctx).apply {
            text = "Diagnostic Report"
            setTextColor(Color.parseColor("#0F0D1A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(null, Typeface.BOLD)
        })

        val logView = TextView(ctx).apply {
            text = reportText
            setTextColor(Color.parseColor("#1F2937"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(12f), dp(12f), dp(12f), dp(12f))
        }
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val built = GTRadioLogger.buildDiagnosticReport(appCtx)
            withContext(Dispatchers.Main.immediate) {
                reportText = built
                if (dialog.isShowing) {
                    logView.text = built
                }
            }
        }
        val scroll = ScrollView(ctx).apply {
            setBackgroundResource(R.drawable.bg_revamped_card_idle)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(320f)
            ).apply {
                topMargin = dp(12f)
                bottomMargin = dp(14f)
            }
            addView(logView)
        }
        root.addView(scroll)

        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val copyBtn = TextView(ctx).apply {
            text = "Copy Report"
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_revamped_cta_pill)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginEnd = dp(8f) }
            setOnClickListener {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("GTRadio Diagnostic Report", reportText))
                Toast.makeText(activity, "Diagnostic report copied to clipboard!", Toast.LENGTH_SHORT).show()
            }
        }
        val clearBtn = TextView(ctx).apply {
            text = "Clear Logs"
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_revamped_more_pill)
            setTextColor(Color.parseColor("#7C3AED"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginStart = dp(8f) }
            setOnClickListener {
                GTRadioLogger.clearLogs(appCtx)
                reportText = GTRadioLogger.buildDiagnosticReport(appCtx)
                logView.text = reportText
                Toast.makeText(activity, "Diagnostic logs cleared.", Toast.LENGTH_SHORT).show()
            }
        }
        actionRow.addView(copyBtn)
        actionRow.addView(clearBtn)
        root.addView(actionRow)

        dialog.setContentView(root)
        dialog.show()
    }

    private fun formatUriLabel(uriStr: String): String {
        return runCatching {
            val seg = Uri.parse(uriStr).lastPathSegment.orEmpty()
            val cleaned = Uri.decode(seg).substringAfter(':').ifBlank { seg }
            cleaned.ifBlank { uriStr }
        }.getOrDefault(uriStr)
    }

    private fun folderSizeBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        val stack = ArrayDeque<File>()
        stack.add(dir)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            val children = cur.listFiles() ?: continue
            for (c in children) {
                if (c.isDirectory) stack.add(c) else sum += c.length()
            }
        }
        return sum
    }

    private fun fileBytes(f: File): Long = if (f.isFile) f.length() else 0L

    private fun clearTempDecodedCache(cacheDir: File): Long {
        var freed = 0L
        val keepDirs = setOf("rpf9_icons", "album_art_cache")
        cacheDir.listFiles()?.forEach { child ->
            if (child.name in keepDirs) return@forEach
            val sz = if (child.isDirectory) folderSizeBytes(child) else child.length()
            if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                freed += sz
            }
        }
        return freed
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
