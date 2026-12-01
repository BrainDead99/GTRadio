package com.sc.gtradio.skins

import android.content.Context
import android.content.res.ColorStateList
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.updatePadding
import androidx.core.widget.ImageViewCompat
import androidx.media3.common.MediaItem
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.sc.gtradio.R
import com.sc.gtradio.common.DynamicThemeManager
import com.sc.gtradio.databinding.ItemHeadUnitPresetBinding
import com.sc.gtradio.databinding.SkinModernHeadUnitBinding
import com.sc.gtradio.media.BroadcastAtmosphereClock
import com.sc.gtradio.media.TimeOfDayBucket
import com.sc.gtradio.media.WeatherState
import com.sc.gtradio.media.core.RadioHardwareTelemetry
import com.sc.gtradio.media.core.RadioSegmentType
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
import kotlin.math.roundToInt

class ModernHeadUnitSkinController : BuiltInSkinController {

    private var binding: SkinModernHeadUnitBinding? = null
    private var appContext: Context? = null
    private var callbacks: BuiltInSkinCallbacks? = null
    private var scope: CoroutineScope? = null
    private var clockJob: Job? = null
    private var volumeObserver: ContentObserver? = null

    private var stations: List<MediaItem> = emptyList()
    private val stationIconCache = HashMap<String, Bitmap?>()
    private var presetAdapter: PresetDockAdapter? = null

    private var lastTelemetry: RadioHardwareTelemetry = RadioHardwareTelemetry()
    private var lastIsPlaying: Boolean = false
    private var lastActiveStationId: String? = null
    private var lastActiveStationName: String? = null
    private var lastTrackTitle: String? = null
    private var lastTrackArtist: String? = null
    private var lastSeriesTitle: String = ""
    private var lastScrolledStationId: String? = null
    private var basePadH: Int = 0
    private var basePadTop: Int = 0
    private var basePadBottom: Int = 0

    override fun attach(container: ViewGroup, seriesTitle: String, callbacks: BuiltInSkinCallbacks) {
        detach()
        val ctx = container.context.applicationContext
        appContext = ctx
        this.callbacks = callbacks
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = newScope

        val b = SkinModernHeadUnitBinding.inflate(LayoutInflater.from(container.context), container, false)
        binding = b
        container.removeAllViews()
        container.addView(b.root)

        basePadH = b.skinRoot.paddingLeft
        basePadTop = b.skinRoot.paddingTop
        basePadBottom = b.skinRoot.paddingBottom

        lastSeriesTitle = seriesTitle
        b.skinSeriesTitle.text = seriesTitle.ifBlank { ctx.getString(R.string.app_name) }
        b.skinTrackTitle.isSelected = true
        b.skinTrackSubtitle.isSelected = true
        b.skinClockGenre.isSelected = true
        b.skinClockDjHost.isSelected = true
        b.skinWeatherHeader.isSelected = true
        b.skinHeaderSubtitle.text = "RADIO"

        b.skinBackButton.setOnClickListener { callbacks.onBackClicked() }
        b.skinTracklistButton.setOnClickListener { callbacks.onTracklistClicked() }
        b.skinSettingsButton.setOnClickListener { callbacks.onSettingsClicked() }
        b.skinPrevButton.setOnClickListener { callbacks.onPrevClicked() }
        b.skinPowerButton.setOnClickListener { callbacks.onPowerToggleClicked() }
        b.skinNextButton.setOnClickListener { callbacks.onNextClicked() }

        val adapter = PresetDockAdapter { item ->
            callbacks.onStationSelected(item)
        }
        presetAdapter = adapter
        b.skinStationDock.layoutManager = LinearLayoutManager(container.context, LinearLayoutManager.HORIZONTAL, false)
        b.skinStationDock.adapter = adapter

        setupVolumeBar(ctx, b)
        startClockTicker(ctx, newScope)
        renderClockAndWeather(ctx, b)
        renderTelemetry(ctx, b, lastTelemetry, lastIsPlaying)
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
        val ctx = appContext ?: return
        val activeScope = scope ?: return
        val missing = stations.filter { !stationIconCache.containsKey(it.mediaId) }
        if (missing.isNotEmpty()) {
            activeScope.launch(Dispatchers.IO) {
                for (item in missing) {
                    val uri = item.mediaMetadata.artworkUri
                    val bmp = uri?.let {
                        DynamicThemeManager.getCachedBitmap(it, 256)
                            ?: DynamicThemeManager.loadBitmap(ctx, it, 256)
                    }
                    stationIconCache[item.mediaId] = bmp
                }
                withContext(Dispatchers.Main.immediate) {
                    if (binding != null) {
                        presetAdapter?.notifyDataSetChanged()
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
        val b = binding ?: return
        val ctx = appContext ?: return
        lastIsPlaying = isPlaying
        lastActiveStationId = activeStationId
        lastTrackTitle = title
        lastTrackArtist = artist

        b.skinVisualizer.setPlaybackActive(isPlaying)

        if (isPlaying) {
            b.skinPowerButton.setBackgroundResource(R.drawable.bg_head_unit_power_on)
            ImageViewCompat.setImageTintList(b.skinPowerButton, ColorStateList.valueOf(Color.parseColor("#2DD4BF")))
        } else {
            b.skinPowerButton.setBackgroundResource(R.drawable.bg_head_unit_power_off)
            ImageViewCompat.setImageTintList(b.skinPowerButton, ColorStateList.valueOf(Color.parseColor("#E2E8F0")))
        }

        val resolvedStationName = activeStationName?.takeIf { it.isNotBlank() }
            ?: stations.find { it.mediaId == activeStationId }?.mediaMetadata?.title?.toString()
            ?: if (isPlaying) "ON AIR" else "SELECT STATION"
        lastActiveStationName = if (isPlaying || !lastTelemetry.activeStationId.isNullOrBlank()) {
            activeStationName?.takeIf { it.isNotBlank() }
                ?: stations.find { it.mediaId == activeStationId }?.mediaMetadata?.title?.toString()
        } else {
            null
        }
        setTextIfChanged(b.skinStationName, resolvedStationName.uppercase(Locale.ROOT))

        if (isPlaying && !title.isNullOrBlank()) {
            setMarqueeTextIfChanged(b.skinTrackTitle, title)
            val sub = buildString {
                if (!artist.isNullOrBlank()) append(artist)
                if (!album.isNullOrBlank() && !album.equals(artist, ignoreCase = true)) {
                    if (isNotEmpty()) append(" • ")
                    append(album)
                }
            }
            setMarqueeTextIfChanged(b.skinTrackSubtitle, sub)
            b.skinTrackSubtitle.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
        } else if (isPlaying) {
            setMarqueeTextIfChanged(b.skinTrackTitle, resolvedStationName)
            setMarqueeTextIfChanged(b.skinTrackSubtitle, "")
            b.skinTrackSubtitle.visibility = View.GONE
        } else {
            setMarqueeTextIfChanged(b.skinTrackTitle, ctx.getString(R.string.nothing_playing))
            setMarqueeTextIfChanged(b.skinTrackSubtitle, "")
            b.skinTrackSubtitle.visibility = View.GONE
        }

        val displayBmp = when {
            isPlaying && isSongOrShow && artwork != null -> artwork
            !activeStationId.isNullOrBlank() && stationIconCache[activeStationId] != null -> stationIconCache[activeStationId]
            artwork != null -> artwork
            else -> null
        }
        if (displayBmp != null) {
            b.skinArtwork.setImageBitmap(displayBmp)
        } else {
            b.skinArtwork.setImageResource(R.drawable.outline_radio_24)
        }

        presetAdapter?.submitStations(stations, activeStationId, isPlaying)
        if (isPlaying && !activeStationId.isNullOrBlank() && activeStationId != lastScrolledStationId) {
            val idx = stations.indexOfFirst { it.mediaId == activeStationId }
            if (idx >= 0) {
                lastScrolledStationId = activeStationId
                b.skinStationDock.smoothScrollToPosition(idx)
            }
        }

        renderTelemetry(ctx, b, lastTelemetry, isPlaying)
        renderClockAndWeather(ctx, b)
    }

    override fun updateTelemetry(telemetry: RadioHardwareTelemetry) {
        val eraChanged = lastTelemetry.era != telemetry.era
        val weatherChanged = lastTelemetry.plannedWeatherState != telemetry.plannedWeatherState
        val stationOrTalkChanged = lastTelemetry.activeStationId != telemetry.activeStationId ||
            lastTelemetry.isTalkStation != telemetry.isTalkStation
        lastTelemetry = telemetry
        val b = binding ?: return
        val ctx = appContext ?: return
        renderTelemetry(ctx, b, telemetry, lastIsPlaying)
        if (eraChanged || weatherChanged || stationOrTalkChanged) {
            renderClockAndWeather(ctx, b)
        }
    }

    override fun detach() {
        clockJob?.cancel()
        clockJob = null
        volumeObserver?.let { obs ->
            try {
                appContext?.contentResolver?.unregisterContentObserver(obs)
            } catch (_: Exception) {}
        }
        volumeObserver = null
        scope?.cancel()
        scope = null
        binding?.skinVisualizer?.setPlaybackActive(false)
        binding = null
        callbacks = null
        appContext = null
        presetAdapter = null
    }

    private fun setupVolumeBar(ctx: Context, b: SkinModernHeadUnitBinding) {
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        b.skinVolumeBar.continuousMode = true
        b.skinVolumeBar.activeBarColor = Color.parseColor("#2DD4BF")
        b.skinVolumeBar.inactiveBarColor = Color.parseColor("#1E2D42")

        fun syncBars() {
            val curBinding = binding ?: return
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            curBinding.skinVolumeBar.currentBars =
                ((curVol.toFloat() / maxVol.toFloat()) * curBinding.skinVolumeBar.maxBars).roundToInt()
        }
        syncBars()

        b.skinVolumeBar.onVolumeBarsChanged = { bars, maxBars ->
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

    private fun startClockTicker(ctx: Context, activeScope: CoroutineScope) {
        clockJob?.cancel()
        clockJob = activeScope.launch {
            while (isActive) {
                val b = binding ?: break
                renderClockAndWeather(ctx, b)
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

    private fun renderClockAndWeather(ctx: Context, b: SkinModernHeadUnitBinding) {
        val era = lastTelemetry.era
        val clock = BroadcastAtmosphereClock.getClockSnapshot(ctx, era)
        setTextIfChanged(b.skinClockTime, String.format(Locale.US, "%02d:%02d", clock.hour, clock.minute))
        setTextIfChanged(b.skinClockModeTag, if (clock.isSimulated) "IN-GAME" else "LOCAL")
        setTextIfChanged(
            b.skinClockBucket,
            when (clock.bucket) {
                TimeOfDayBucket.MORNING -> "MORNING"
                TimeOfDayBucket.AFTERNOON -> "AFTERNOON"
                TimeOfDayBucket.EVENING -> "EVENING"
                TimeOfDayBucket.NIGHT -> "NIGHT"
                TimeOfDayBucket.GENERAL -> "DAYTIME"
            }
        )

        val isStationActive = lastIsPlaying || !lastTelemetry.activeStationId.isNullOrBlank()
        val stationNameForInfo = if (isStationActive) {
            lastActiveStationName?.takeIf { it.isNotBlank() }
                ?: stations.find { it.mediaId == (lastTelemetry.activeStationId ?: lastActiveStationId) }
                    ?.mediaMetadata?.title?.toString()
        } else {
            null
        }
        val stationInfo = if (!stationNameForInfo.isNullOrBlank()) {
            StationInfoRepository.lookup(
                context = ctx,
                stationName = stationNameForInfo,
                era = era,
                seriesHint = lastSeriesTitle,
                currentTrackTitle = lastTrackTitle,
                currentTrackArtist = lastTrackArtist,
                timeBucket = clock.bucket,
                isTalkStation = lastTelemetry.isTalkStation
            )
        } else {
            null
        }
        if (stationInfo != null) {
            if (b.skinClockDivider.visibility != View.VISIBLE) {
                b.skinClockDivider.visibility = View.VISIBLE
            }
            if (b.skinClockStationInfo.visibility != View.VISIBLE) {
                b.skinClockStationInfo.visibility = View.VISIBLE
            }
            setMarqueeTextIfChanged(b.skinClockGenre, stationInfo.genre)
            val rolePrefix = if (lastTelemetry.isTalkStation) "HOST" else "DJ"
            setMarqueeTextIfChanged(b.skinClockDjHost, "$rolePrefix • ${stationInfo.djHost}")
        } else {
            if (b.skinClockDivider.visibility != View.GONE) {
                b.skinClockDivider.visibility = View.GONE
            }
            if (b.skinClockStationInfo.visibility != View.GONE) {
                b.skinClockStationInfo.visibility = View.GONE
            }
        }

        if (era != null) {
            if (b.skinWeatherRow.visibility != View.VISIBLE) {
                b.skinWeatherRow.visibility = View.VISIBLE
            }
            val weather = lastTelemetry.plannedWeatherState
                ?: BroadcastAtmosphereClock.getWeather(ctx, era)
            val isNight = clock.bucket == TimeOfDayBucket.NIGHT
            val cityHeader = when (era) {
                com.sc.gtradio.media.SeriesEra.GEN2 -> "WEATHER IN SAN ANDREAS"
                com.sc.gtradio.media.SeriesEra.GEN3_RPF3 -> "WEATHER IN LIBERTY CITY"
                com.sc.gtradio.media.SeriesEra.GEN3_RPF7 -> "WEATHER IN LOS SANTOS"
            }
            setMarqueeTextIfChanged(b.skinWeatherHeader, cityHeader)

            val (iconRes, label, tintHex) = when (weather) {
                WeatherState.SUN -> if (isNight) {
                    Triple(R.drawable.ic_weather_moon, "Clear", "#93C5FD")
                } else {
                    Triple(R.drawable.ic_weather_sun_24, "Sunny", "#FBBF24")
                }
                WeatherState.CLOUD -> Triple(R.drawable.ic_weather_cloud_24, "Cloudy", "#93C5FD")
                WeatherState.FOG -> Triple(R.drawable.ic_weather_fog_24, "Foggy", "#93C5FD")
                WeatherState.RAIN -> Triple(R.drawable.ic_weather_rain_24, "Rain", "#38BDF8")
                WeatherState.STORM -> Triple(R.drawable.ic_weather_storm_24, "Storm", "#A78BFA")
                WeatherState.WIND -> Triple(R.drawable.ic_weather_wind_24, "Windy", "#2DD4BF")
            }
            b.skinWeatherIcon.setImageResource(iconRes)
            ImageViewCompat.setImageTintList(
                b.skinWeatherIcon,
                ColorStateList.valueOf(Color.parseColor(tintHex))
            )
            setTextIfChanged(b.skinWeatherLabel, label)
        } else {
            if (b.skinWeatherRow.visibility != View.GONE) {
                b.skinWeatherRow.visibility = View.GONE
            }
        }
    }

    private fun renderTelemetry(
        ctx: Context,
        b: SkinModernHeadUnitBinding,
        telemetry: RadioHardwareTelemetry,
        isPlaying: Boolean
    ) {
        val khz = telemetry.sampleRateHz / 1000.0
        val srLabel = if (telemetry.sampleRateHz % 1000 == 0) {
            String.format(Locale.US, "%d kHz", telemetry.sampleRateHz / 1000)
        } else {
            String.format(Locale.US, "%.1f kHz", khz)
        }
        val chLabel = if (telemetry.channelCount <= 1) "MONO" else "STEREO"
        setTextIfChanged(b.skinAudioSpecText, "$srLabel $chLabel")

        val (badgeText, badgeColor) = when {
            !isPlaying -> "STANDBY" to Color.parseColor("#94A3B8")
            telemetry.segmentType == RadioSegmentType.WeatherReport -> "WEATHER" to Color.parseColor("#38BDF8")
            telemetry.segmentType == RadioSegmentType.NewsReport -> "NEWS" to Color.parseColor("#38BDF8")
            telemetry.segmentType == RadioSegmentType.Commercial -> "AD BREAK" to Color.parseColor("#FBBF24")
            telemetry.isTalkStation || telemetry.cueType == "TALK" -> "TALK" to Color.parseColor("#A78BFA")
            telemetry.isDjDucking -> "DJ LIVE" to Color.parseColor("#2DD4BF")
            telemetry.segmentType == RadioSegmentType.DJChatter ||
                telemetry.segmentType == RadioSegmentType.Announcer -> "DJ LIVE" to Color.parseColor("#2DD4BF")
            else -> "ON AIR" to Color.parseColor("#F43F5E")
        }
        setTextIfChanged(b.skinSegmentBadge, badgeText)
        b.skinSegmentBadge.setTextColor(badgeColor)
    }

    private inner class PresetDockAdapter(
        private val onSelected: (MediaItem) -> Unit
    ) : RecyclerView.Adapter<PresetDockAdapter.PresetViewHolder>() {

        private var items: List<MediaItem> = emptyList()
        private var activeId: String? = null
        private var playing: Boolean = false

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
            val title = item.mediaMetadata.title?.toString() ?: ""
            val isActive = playing && !activeId.isNullOrBlank() && item.mediaId == activeId
            holder.binding.presetName.text = title
            holder.binding.presetName.setTextColor(
                if (isActive) Color.parseColor("#F8FAFC") else Color.parseColor("#94A3B8")
            )
            holder.binding.presetTileRoot.setBackgroundResource(
                if (isActive) R.drawable.bg_head_unit_preset_active else R.drawable.bg_head_unit_preset_idle
            )
            holder.binding.presetTileRoot.alpha = if (isActive || !playing) 1.0f else 0.78f

            val cached = stationIconCache[item.mediaId]
                ?: item.mediaMetadata.artworkUri?.let { DynamicThemeManager.getCachedBitmap(it, 256) }
            if (cached != null) {
                holder.binding.presetIcon.setImageBitmap(cached)
            } else {
                holder.binding.presetIcon.setImageResource(R.drawable.outline_radio_24)
            }

            holder.binding.presetTileRoot.setOnClickListener {
                onSelected(item)
            }
        }

        override fun getItemCount(): Int = items.size

        inner class PresetViewHolder(val binding: ItemHeadUnitPresetBinding) :
            RecyclerView.ViewHolder(binding.root)
    }
}
