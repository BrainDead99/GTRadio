package com.sc.gtradio.media.core

import android.os.SystemClock
import com.sc.gtradio.media.SeriesEra
import com.sc.gtradio.media.WeatherState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class RadioHardwareTelemetry(
    val era: SeriesEra? = null,
    val segmentType: RadioSegmentType = RadioSegmentType.None,
    val cueType: String? = null,
    val isTalkStation: Boolean = false,
    val isDjDucking: Boolean = false,
    val channelCount: Int = 2,
    val sampleRateHz: Int = 44100,
    val plannedWeatherState: WeatherState? = null,
    val activeStationId: String? = null,
    val liveHost: String? = null,
    val liveGenre: String? = null,
    val activeSubEra: String? = null,
    val activeSeriesId: String? = null,
    val isContinuousMix: Boolean = false,
    val songDurationMs: Long = 0L,
    val songClockAnchorElapsedMs: Long = 0L,
    val songClockAnchorPosMs: Long = 0L,
    val isSongClockRunning: Boolean = false,
    val isAmbientOrVenue: Boolean = false,
    val skipAlbumArt: Boolean = false
)

enum class LibraryScanStage(val progressFraction: Float) {
    IDLE(0f),
    SCANNING_STATIONS(0.28f),
    SCANNING_METADATA(0.66f),
    SCANNING_THEMES(0.88f),
    COMPLETE(1.0f)
}

/**
 * In-process telemetry and zero-allocation visualizer bridge between `:common` playback engine
 * and `:app` UI skins. Avoids Media3 `setSessionExtras()` Binder IPC overhead.
 */
object RadioTelemetryBridge {
    const val SPECTRUM_BANDS = 32
    const val METER_COUNT = 4
    private const val SLOT_COUNT = 4
    private const val STALE_TIMEOUT_MS = 400L

    private val _telemetry = MutableStateFlow(RadioHardwareTelemetry())
    val telemetry: StateFlow<RadioHardwareTelemetry> = _telemetry.asStateFlow()

    private val _isLibraryScanning = MutableStateFlow(false)
    val isLibraryScanning: StateFlow<Boolean> = _isLibraryScanning.asStateFlow()

    private val _scanStage = MutableStateFlow(LibraryScanStage.IDLE)
    val scanStage: StateFlow<LibraryScanStage> = _scanStage.asStateFlow()

    private val _manualRescanSequence = MutableStateFlow(0L)
    val manualRescanSequence: StateFlow<Long> = _manualRescanSequence.asStateFlow()

    private val _sleepTimer = MutableStateFlow(SleepTimerState())
    val sleepTimer: StateFlow<SleepTimerState> = _sleepTimer.asStateFlow()

    private val _rpf3CombineAvailable = MutableStateFlow(false)
    val rpf3CombineAvailable: StateFlow<Boolean> = _rpf3CombineAvailable.asStateFlow()

    fun setRpf3CombineAvailable(available: Boolean) {
        _rpf3CombineAvailable.value = available
    }

    fun updateSleepTimer(state: SleepTimerState) {
        _sleepTimer.value = state
    }

    fun clearSleepTimer() {
        _sleepTimer.value = SleepTimerState()
    }

    fun setLibraryScanning(scanning: Boolean) {
        _isLibraryScanning.value = scanning
        if (scanning) {
            if (_scanStage.value == LibraryScanStage.IDLE || _scanStage.value == LibraryScanStage.COMPLETE) {
                _scanStage.value = LibraryScanStage.SCANNING_STATIONS
            }
        } else {
            if (_scanStage.value != LibraryScanStage.IDLE) {
                _scanStage.value = LibraryScanStage.COMPLETE
            }
        }
    }

    fun updateScanStage(stage: LibraryScanStage) {
        _scanStage.value = stage
        when (stage) {
            LibraryScanStage.SCANNING_STATIONS,
            LibraryScanStage.SCANNING_METADATA,
            LibraryScanStage.SCANNING_THEMES -> _isLibraryScanning.value = true
            LibraryScanStage.IDLE,
            LibraryScanStage.COMPLETE -> _isLibraryScanning.value = false
        }
    }

    fun notifyManualRescanRequested(): Long {
        val next = _manualRescanSequence.value + 1L
        _manualRescanSequence.value = next
        _scanStage.value = LibraryScanStage.SCANNING_STATIONS
        _isLibraryScanning.value = true
        return next
    }

    fun resetScanTelemetry() {
        _isLibraryScanning.value = false
        _scanStage.value = LibraryScanStage.IDLE
    }

    // Cooperative playback-priority gate so background archive pre-warming immediately yields
    // whenever a station is preparing, switching, buffering, or actively playing audio.
    private val _isPlaybackOrTuneActive = MutableStateFlow(false)
    val isPlaybackOrTuneActiveFlow: StateFlow<Boolean> = _isPlaybackOrTuneActive.asStateFlow()
    val isPlaybackOrTuneActive = AtomicBoolean(false)

    @Volatile
    private var tuningOrPreparingFlag = false

    @Volatile
    private var activePlaybackFlag = false

    @Volatile
    private var playbackStartedAtMs = 0L

    private const val PLAYBACK_SETTLE_GRACE_MS = 10_000L

    private fun refreshPlaybackPriorityGate() {
        val active = tuningOrPreparingFlag || activePlaybackFlag
        isPlaybackOrTuneActive.set(active)
        _isPlaybackOrTuneActive.value = active
    }

    fun setTuningOrPreparing(active: Boolean) {
        tuningOrPreparingFlag = active
        if (active) {
            playbackStartedAtMs = safeElapsedMs()
        }
        refreshPlaybackPriorityGate()
    }

    fun setPlaybackActive(active: Boolean) {
        if (active && !activePlaybackFlag) {
            playbackStartedAtMs = safeElapsedMs()
        }
        activePlaybackFlag = active
        refreshPlaybackPriorityGate()
    }

    fun shouldYieldBackgroundPrewarm(): Boolean {
        if (tuningOrPreparingFlag) return true
        if (activePlaybackFlag) return true
        val started = playbackStartedAtMs
        if (started > 0L && (safeElapsedMs() - started) < 1_500L) return true
        return false
    }

    /**
     * Suspends background archive TOC pre-warming while playback or station tuning is active.
     * Resumes gently once playback pauses/stops (or after playback settles if [allowSettledPlayback]
     * is true) with small cooperative pauses so audio decode and SAF I/O are never starved.
     */
    suspend fun awaitPrewarmSlot(
        allowSettledPlayback: Boolean = false,
        settleGraceMs: Long = PLAYBACK_SETTLE_GRACE_MS
    ) {
        while (true) {
            if (!tuningOrPreparingFlag) {
                if (!activePlaybackFlag) return
                if (allowSettledPlayback) {
                    val elapsed = safeElapsedMs() - playbackStartedAtMs
                    if (elapsed >= settleGraceMs) {
                        return
                    }
                    delay((settleGraceMs - elapsed).coerceIn(100L, 1_000L))
                    continue
                }
            }
            // Wait reactively until playback/tuning clears rather than busy-spinning
            _isPlaybackOrTuneActive.first { !it }
            delay(250L)
        }
    }

    internal fun resetPlaybackGateForTest() {
        tuningOrPreparingFlag = false
        activePlaybackFlag = false
        playbackStartedAtMs = 0L
        refreshPlaybackPriorityGate()
    }

    private fun safeElapsedMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.currentTimeMillis()
    }

    private val consumerCount = AtomicInteger(0)

    @Volatile
    var isVisualizerActive: Boolean = false
        private set

    // Pre-allocated 4-slot lock-free ring for single-producer (ExoPlayer audio thread) -> UI consumer
    private val slotBands = Array(SLOT_COUNT) { FloatArray(SPECTRUM_BANDS) }
    private val slotMeters = Array(SLOT_COUNT) { FloatArray(METER_COUNT) }
    private val slotTimestampsMs = LongArray(SLOT_COUNT)
    private val publishedSlot = AtomicInteger(0)

    fun updateAudioFormat(channelCount: Int, sampleRateHz: Int) {
        val ch = channelCount.coerceAtLeast(1)
        val sr = sampleRateHz.coerceAtLeast(8000)
        _telemetry.update { cur ->
            if (cur.channelCount == ch && cur.sampleRateHz == sr) cur
            else cur.copy(channelCount = ch, sampleRateHz = sr)
        }
    }

    fun updateDjDucking(isDucking: Boolean) {
        _telemetry.update { cur ->
            if (cur.isDjDucking == isDucking) cur
            else cur.copy(isDjDucking = isDucking)
        }
    }

    fun updateBroadcastState(
        era: SeriesEra?,
        segmentType: RadioSegmentType,
        cueType: String? = null,
        isTalkStation: Boolean = false,
        activeStationId: String? = null,
        liveHost: String? = null,
        liveGenre: String? = null,
        activeSubEra: String? = null
    ) {
        val resolvedSeriesId = activeSubEra?.takeIf { it.isNotBlank() }
            ?: when (era) {
                SeriesEra.GEN4_RPF9 -> "gen4_rpf9"
                SeriesEra.GEN3_RPF7 -> "gen3_rpf7"
                SeriesEra.GEN3_RPF3 -> "gen3_rpf3"
                SeriesEra.GEN2 -> "gen2"
                null -> null
            }
        _telemetry.update { cur ->
            if (cur.era == era &&
                cur.segmentType == segmentType &&
                cur.cueType == cueType &&
                cur.isTalkStation == isTalkStation &&
                cur.activeStationId == activeStationId &&
                cur.liveHost == liveHost &&
                cur.liveGenre == liveGenre &&
                cur.activeSubEra == activeSubEra &&
                cur.activeSeriesId == resolvedSeriesId
            ) {
                cur
            } else {
                cur.copy(
                    era = era,
                    segmentType = segmentType,
                    cueType = cueType,
                    isTalkStation = isTalkStation,
                    activeStationId = activeStationId,
                    liveHost = liveHost,
                    liveGenre = liveGenre,
                    activeSubEra = activeSubEra,
                    activeSeriesId = resolvedSeriesId
                )
            }
        }
    }

    /**
     * Anchors the internal read-only song clock used by synced lyrics without exposing any
     * Radio Mode seek UI or polling Binder IPC on every frame.
     */
    fun updateSongClock(
        seriesId: String?,
        songDurationMs: Long,
        positionMs: Long,
        isRunning: Boolean,
        isContinuousMix: Boolean = false,
        isAmbientOrVenue: Boolean = false,
        skipAlbumArt: Boolean = false
    ) {
        val now = safeElapsedMs()
        val safeDur = songDurationMs.coerceAtLeast(0L)
        val safePos = if (safeDur > 0L) positionMs.coerceIn(0L, safeDur) else positionMs.coerceAtLeast(0L)
        _telemetry.update { cur ->
            cur.copy(
                activeSeriesId = seriesId ?: cur.activeSeriesId,
                isContinuousMix = isContinuousMix,
                songDurationMs = safeDur,
                songClockAnchorElapsedMs = now,
                songClockAnchorPosMs = safePos,
                isSongClockRunning = isRunning,
                isAmbientOrVenue = isAmbientOrVenue,
                skipAlbumArt = skipAlbumArt
            )
        }
    }

    /**
     * Freezes or resumes the internal song clock on pause/resume/seek while preserving exact
     * song elapsed timing.
     */
    fun setSongClockRunning(isRunning: Boolean, explicitPosMs: Long? = null) {
        val now = safeElapsedMs()
        _telemetry.update { cur ->
            if (cur.songDurationMs <= 0L && cur.songClockAnchorElapsedMs <= 0L && explicitPosMs == null) {
                return@update cur
            }
            val currentPos = explicitPosMs ?: computeSongPositionMs(cur, now)
            val clampedPos = if (cur.songDurationMs > 0L) {
                currentPos.coerceIn(0L, cur.songDurationMs)
            } else {
                currentPos.coerceAtLeast(0L)
            }
            cur.copy(
                songClockAnchorElapsedMs = now,
                songClockAnchorPosMs = clampedPos,
                isSongClockRunning = isRunning
            )
        }
    }

    fun clearSongClock() {
        _telemetry.update { cur ->
            if (cur.songDurationMs == 0L && !cur.isSongClockRunning && cur.songClockAnchorPosMs == 0L && !cur.isContinuousMix) {
                cur
            } else {
                cur.copy(
                    isContinuousMix = false,
                    songDurationMs = 0L,
                    songClockAnchorElapsedMs = 0L,
                    songClockAnchorPosMs = 0L,
                    isSongClockRunning = false,
                    isAmbientOrVenue = false,
                    skipAlbumArt = false
                )
            }
        }
    }

    fun currentSongPositionMs(nowElapsedMs: Long = safeElapsedMs()): Long {
        return computeSongPositionMs(_telemetry.value, nowElapsedMs)
    }

    fun computeSongPositionMs(snap: RadioHardwareTelemetry, nowElapsedMs: Long = safeElapsedMs()): Long {
        val base = snap.songClockAnchorPosMs.coerceAtLeast(0L)
        val delta = if (snap.isSongClockRunning && snap.songClockAnchorElapsedMs > 0L) {
            (nowElapsedMs - snap.songClockAnchorElapsedMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val raw = base + delta
        return if (snap.songDurationMs > 0L) raw.coerceIn(0L, snap.songDurationMs) else raw
    }

    fun updatePlannedWeather(weatherState: WeatherState?) {
        _telemetry.update { cur ->
            if (cur.plannedWeatherState == weatherState) cur
            else cur.copy(plannedWeatherState = weatherState)
        }
    }

    fun clearForStop() {
        _telemetry.update { cur ->
            cur.copy(
                segmentType = RadioSegmentType.None,
                cueType = null,
                isTalkStation = false,
                isDjDucking = false,
                plannedWeatherState = null,
                activeStationId = null,
                liveHost = null,
                liveGenre = null,
                activeSubEra = null,
                activeSeriesId = null,
                isContinuousMix = false,
                songDurationMs = 0L,
                songClockAnchorElapsedMs = 0L,
                songClockAnchorPosMs = 0L,
                isSongClockRunning = false,
                isAmbientOrVenue = false,
                skipAlbumArt = false
            )
        }
    }

    fun registerVisualizerConsumer() {
        if (consumerCount.incrementAndGet() > 0) {
            isVisualizerActive = true
        }
    }

    fun unregisterVisualizerConsumer() {
        while (true) {
            val cur = consumerCount.get()
            if (cur <= 0) {
                isVisualizerActive = false
                return
            }
            val next = cur - 1
            if (consumerCount.compareAndSet(cur, next)) {
                isVisualizerActive = next > 0
                return
            }
        }
    }

    /**
     * Called exclusively from ExoPlayer's audio rendering thread inside [RadioAudioProcessor].
     * Performs zero allocations and acquires zero locks.
     */
    fun publishVisualizerFrame(
        bands: FloatArray,
        rmsL: Float,
        rmsR: Float,
        peakL: Float,
        peakR: Float
    ) {
        val nextSlot = (publishedSlot.get() + 1) and (SLOT_COUNT - 1)
        val dstBands = slotBands[nextSlot]
        val count = minOf(SPECTRUM_BANDS, bands.size)
        for (i in 0 until count) {
            dstBands[i] = bands[i]
        }
        val dstMeters = slotMeters[nextSlot]
        dstMeters[0] = rmsL
        dstMeters[1] = rmsR
        dstMeters[2] = peakL
        dstMeters[3] = peakR
        slotTimestampsMs[nextSlot] = SystemClock.elapsedRealtime()
        publishedSlot.set(nextSlot)
    }

    /**
     * Copies the latest published visualizer frame into caller-provided pre-allocated arrays.
     * Returns `false` if no consumer is active or the latest frame is stale (> 400ms).
     */
    fun readVisualizerFrame(outBands: FloatArray, outMeters4: FloatArray): Boolean {
        if (!isVisualizerActive) return false
        val idx = publishedSlot.get()
        val ts = slotTimestampsMs[idx]
        if (ts <= 0L || (SystemClock.elapsedRealtime() - ts) > STALE_TIMEOUT_MS) {
            return false
        }
        val srcBands = slotBands[idx]
        val bandCount = minOf(SPECTRUM_BANDS, outBands.size)
        for (i in 0 until bandCount) {
            outBands[i] = srcBands[i]
        }
        val srcMeters = slotMeters[idx]
        val meterCount = minOf(METER_COUNT, outMeters4.size)
        for (i in 0 until meterCount) {
            outMeters4[i] = srcMeters[i]
        }
        return true
    }
}
