package com.sc.gtradio.media.artwork

import android.content.Context
import com.sc.gtradio.common.GTRadioLogger
import com.sc.gtradio.media.gen2.Gen2MetadataRepository
import com.sc.gtradio.media.rpf3.Rpf3MetadataRepository
import com.sc.gtradio.media.rpf7.Rpf7MetadataRepository
import com.sc.gtradio.media.rpf9.Rpf9MetadataRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class BulkScanState(
    val isScanning: Boolean = false,
    val progressCurrent: Int = 0,
    val progressTotal: Int = 0,
    val currentTrackLabel: String = "",
    val statusMessage: String? = null,
    val completedVersion: Int = 0
)

private data class BulkScanTrackItem(
    val artist: String,
    val title: String,
    val preferredYear: Int,
    val maxYear: Int
)

/**
 * Process-scoped controller for bulk album art scanning so navigating into nested
 * preference screens or recreating SettingsActivity on skin changes never cancels
 * or soft-locks an active scan.
 */
object AlbumArtBulkScanner {
    private val scannerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var cancelReason: String? = null

    private val _state = MutableStateFlow(BulkScanState())
    val state: StateFlow<BulkScanState> = _state.asStateFlow()

    fun startScan(context: Context) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            if (_state.value.isScanning || activeJob?.isActive == true) return
            cancelReason = null
            AlbumArtDownloader.setBulkScanRunning(true)
            _state.value = _state.value.copy(
                isScanning = true,
                progressCurrent = 0,
                progressTotal = 0,
                currentTrackLabel = "",
                statusMessage = "Preparing tracklists... tap to cancel"
            )

            activeJob = scannerScope.launch {
                var okCount = 0
                var total = 0
                var done = 0
                var finalMessage: String? = null
                try {
                    Gen2MetadataRepository.ensureLoaded(appCtx)
                    Rpf3MetadataRepository.ensureLoaded(appCtx)
                    Rpf7MetadataRepository.ensureLoaded(appCtx)

                    val allSongs = ArrayList<BulkScanTrackItem>()
                    val codes = listOf("CH", "CO", "CR", "DS", "HC", "MH", "MR", "NJ", "RE", "RG")
                    for (code in codes) {
                        if (!isActive || AlbumArtDownloader.isBulkScanCancelled()) break
                        val st = Gen2MetadataRepository.getByStreamCode(appCtx, code) ?: continue
                        for (s in st.songGroups) {
                            allSongs.add(BulkScanTrackItem(s.artist, s.cleanTitle, 1993, 2004))
                        }
                    }
                    if (isActive && !AlbumArtDownloader.isBulkScanCancelled()) {
                        for ((artist, title) in Rpf3MetadataRepository.getAllMusicSongs(appCtx)) {
                            allSongs.add(BulkScanTrackItem(artist, title, 2009, 2009))
                        }
                    }
                    if (isActive && !AlbumArtDownloader.isBulkScanCancelled()) {
                        for ((artist, title) in Rpf7MetadataRepository.getAllMusicSongs()) {
                            allSongs.add(BulkScanTrackItem(artist, title, 2013, 2021))
                        }
                    }
                    var rpf9SongCount = 0
                    if (isActive && !AlbumArtDownloader.isBulkScanCancelled()) {
                        val rpf9Songs = Rpf9MetadataRepository.getAllCachedMusicSongs(appCtx)
                        rpf9SongCount = rpf9Songs.size
                        for ((artist, title) in rpf9Songs) {
                            allSongs.add(
                                BulkScanTrackItem(
                                    artist = artist,
                                    title = title,
                                    preferredYear = Rpf9MetadataRepository.ERA_MAX_YEAR,
                                    maxYear = Rpf9MetadataRepository.ERA_MAX_YEAR
                                )
                            )
                        }
                    }

                    total = allSongs.size
                    val eraSummary = if (rpf9SongCount > 0) {
                        "Gen2, RPF3, RPF7, and RPF9 ($rpf9SongCount RPF9 tracks)"
                    } else {
                        "Gen2, RPF3, and RPF7"
                    }
                    GTRadioLogger.log("AlbumArtScan: Starting bulk scan for $total tracks across $eraSummary...")

                    var cancelled = false
                    for (item in allSongs) {
                        if (!isActive || AlbumArtDownloader.isBulkScanCancelled()) {
                            cancelled = true
                            GTRadioLogger.log("AlbumArtScan: Bulk scan cancelled by user at track $done / $total.")
                            break
                        }
                        done++
                        _state.value = _state.value.copy(
                            isScanning = true,
                            progressCurrent = done,
                            progressTotal = total,
                            currentTrackLabel = "${item.artist} - ${item.title}",
                            statusMessage = null
                        )
                        val fetched = AlbumArtDownloader.fetchEraAccurateArtSync(
                            context = appCtx,
                            artist = item.artist,
                            songTitle = item.title,
                            preferredYear = item.preferredYear,
                            maxYear = item.maxYear
                        )
                        if (fetched) {
                            okCount++
                        }
                    }
                    val wasCancelled = cancelled || !isActive || AlbumArtDownloader.isBulkScanCancelled()
                    finalMessage = if (wasCancelled) {
                        cancelReason ?: "Scan cancelled. Cached $okCount album covers offline."
                    } else {
                        "Complete! Cached $okCount / $total era-accurate album covers offline."
                    }
                } catch (e: CancellationException) {
                    finalMessage = cancelReason ?: "Scan cancelled. Cached $okCount album covers offline."
                    GTRadioLogger.log("AlbumArtScan: Bulk scan coroutine cancelled at $done / $total.")
                } catch (e: Exception) {
                    GTRadioLogger.log("AlbumArtScan: Error during bulk scan", e)
                    finalMessage = "Scan failed or interrupted."
                } finally {
                    synchronized(lock) {
                        AlbumArtDownloader.setBulkScanRunning(false)
                        activeJob = null
                        cancelReason = null
                        _state.value = _state.value.copy(
                            isScanning = false,
                            progressCurrent = done,
                            progressTotal = total,
                            currentTrackLabel = "",
                            statusMessage = finalMessage,
                            completedVersion = _state.value.completedVersion + 1
                        )
                    }
                }
            }
        }
    }

    fun cancelScan(reason: String? = null) {
        synchronized(lock) {
            cancelReason = reason
            AlbumArtDownloader.cancelBulkScan()
            activeJob?.cancel()
            if (activeJob == null && _state.value.isScanning) {
                AlbumArtDownloader.setBulkScanRunning(false)
                _state.value = _state.value.copy(
                    isScanning = false,
                    currentTrackLabel = "",
                    statusMessage = reason ?: "Scan cancelled.",
                    completedVersion = _state.value.completedVersion + 1
                )
            }
        }
    }
}
