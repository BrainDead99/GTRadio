package com.sc.gtradio.skins

import android.graphics.Bitmap
import android.view.ViewGroup
import androidx.media3.common.MediaItem
import com.sc.gtradio.media.core.RadioHardwareTelemetry

interface BuiltInSkinCallbacks {
    fun onBackClicked()
    fun onTracklistClicked()
    fun onSettingsClicked()
    fun onStationSelected(item: MediaItem)
    fun onPrevClicked()
    fun onPowerToggleClicked()
    fun onNextClicked()
}

interface BuiltInSkinController {
    fun attach(container: ViewGroup, seriesTitle: String, callbacks: BuiltInSkinCallbacks)
    fun applyInsets(left: Int, top: Int, right: Int, bottom: Int)
    fun updateStations(stations: List<MediaItem>)
    fun updatePlayback(
        isPlaying: Boolean,
        activeStationId: String?,
        activeStationName: String?,
        title: String?,
        artist: String?,
        album: String?,
        artwork: Bitmap?,
        isSongOrShow: Boolean
    )
    fun updateTelemetry(telemetry: RadioHardwareTelemetry)
    fun detach()
}
