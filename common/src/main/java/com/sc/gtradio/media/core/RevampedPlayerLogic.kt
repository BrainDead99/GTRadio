package com.sc.gtradio.media.core

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

enum class ExpandedPlayerMode {
    LIVE_RADIO,
    TRACKLIST_MUSIC,
    PODCAST_TALK
}

data class ExpandedPlayerModeVisibility(
    val mode: ExpandedPlayerMode,
    val showSeekBarAndTimestamps: Boolean,
    val showShuffleAndRepeat: Boolean,
    val showSkip15Buttons: Boolean,
    val showQueueButton: Boolean,
    val showHeartButton: Boolean,
    val showAudioOutputPill: Boolean,
    val showBottomSilkVisualizer: Boolean,
    val modeBadgeText: String
)

/**
 * Pure JVM-testable audio-reactive envelope processor for the Mesh-style Bottom Silk-Wave
 * visualizer. Splits 32-band FFT magnitudes into smoothed low/mid/high energy envelopes with
 * zero allocations per update and strict NaN/Infinity clamping.
 */
class SilkWaveEnvelopeProcessor {
    var lowEnergy: Float = REST_ENERGY
        private set
    var midEnergy: Float = REST_ENERGY
        private set
    var highEnergy: Float = REST_ENERGY
        private set

    fun update(bands32: FloatArray?, isPlaybackActive: Boolean, dtSeconds: Float) {
        val dt = if (dtSeconds.isFinite()) dtSeconds.coerceIn(0.001f, 0.1f) else (1f / 60f)
        val riseAlpha = 1f - exp(-RISE_RATE * dt)
        val fallAlpha = 1f - exp(-FALL_RATE * dt)

        val targetLow: Float
        val targetMid: Float
        val targetHigh: Float

        if (isPlaybackActive && bands32 != null && bands32.isNotEmpty()) {
            targetLow = averageClamped(bands32, 0, minOf(6, bands32.size))
            targetMid = averageClamped(bands32, minOf(6, bands32.size), minOf(17, bands32.size))
            targetHigh = averageClamped(bands32, minOf(17, bands32.size), bands32.size)
        } else {
            targetLow = REST_ENERGY
            targetMid = REST_ENERGY
            targetHigh = REST_ENERGY
        }

        lowEnergy = smoothStep(lowEnergy, targetLow, riseAlpha, fallAlpha)
        midEnergy = smoothStep(midEnergy, targetMid, riseAlpha, fallAlpha)
        highEnergy = smoothStep(highEnergy, targetHigh, riseAlpha, fallAlpha)
    }

    fun reset() {
        lowEnergy = REST_ENERGY
        midEnergy = REST_ENERGY
        highEnergy = REST_ENERGY
    }

    private fun averageClamped(arr: FloatArray, start: Int, endExclusive: Int): Float {
        if (endExclusive <= start) return REST_ENERGY
        var sum = 0f
        var count = 0
        for (i in start until endExclusive) {
            val v = arr[i]
            val safe = if (v.isFinite()) v.coerceIn(0f, 1f) else 0f
            sum += safe
            count++
        }
        return if (count > 0) (sum / count).coerceIn(REST_ENERGY, 1f) else REST_ENERGY
    }

    private fun smoothStep(current: Float, target: Float, riseAlpha: Float, fallAlpha: Float): Float {
        val alpha = if (target > current) riseAlpha else fallAlpha
        val next = current + (target - current) * alpha
        return if (next.isFinite()) next.coerceIn(0f, 1f) else REST_ENERGY
    }

    companion object {
        const val REST_ENERGY = 0.055f
        const val VELOCITY_MULTIPLIER = 2.0f
        internal const val RISE_RATE = 22.0f
        internal const val FALL_RATE = 8.4f

        /**
         * Smooth edge taper `sin(pi * x)^1.5` pinching silk ribbons gracefully at left & right edges.
         */
        fun edgeTaper(xNormalized: Float): Float {
            if (!xNormalized.isFinite()) return 0f
            val x = xNormalized.coerceIn(0f, 1f)
            val s = sin(PI * x.toDouble()).coerceAtLeast(0.0)
            return s.pow(1.5).toFloat().coerceIn(0f, 1f)
        }
    }
}

/**
 * Pure state-machine & editorial metadata formatting helpers for the Phase R3 Expanded Player,
 * Station Song List, and Luminary Show Detail pages.
 */
object RevampedPlayerLogic {

    fun resolveExpandedPlayerVisibility(
        isTracklistMode: Boolean,
        isTalkEpisode: Boolean,
        isPodcastEpisode: Boolean
    ): ExpandedPlayerModeVisibility {
        if (!isTracklistMode) {
            return ExpandedPlayerModeVisibility(
                mode = ExpandedPlayerMode.LIVE_RADIO,
                showSeekBarAndTimestamps = false,
                showShuffleAndRepeat = false,
                showSkip15Buttons = false,
                showQueueButton = false,
                showHeartButton = false,
                showAudioOutputPill = false,
                showBottomSilkVisualizer = true,
                modeBadgeText = "ON AIR"
            )
        }
        if (isTalkEpisode || isPodcastEpisode) {
            return ExpandedPlayerModeVisibility(
                mode = ExpandedPlayerMode.PODCAST_TALK,
                showSeekBarAndTimestamps = true,
                showShuffleAndRepeat = false,
                showSkip15Buttons = true,
                showQueueButton = true,
                showHeartButton = false,
                showAudioOutputPill = false,
                showBottomSilkVisualizer = true,
                modeBadgeText = if (isPodcastEpisode) "PODCAST" else "TALK RADIO"
            )
        }
        return ExpandedPlayerModeVisibility(
            mode = ExpandedPlayerMode.TRACKLIST_MUSIC,
            showSeekBarAndTimestamps = true,
            showShuffleAndRepeat = true,
            showSkip15Buttons = false,
            showQueueButton = true,
            showHeartButton = false,
            showAudioOutputPill = false,
            showBottomSilkVisualizer = true,
            modeBadgeText = "TRACKLIST"
        )
    }

    fun formatShowHeaderSummary(episodeCount: Int, totalDurationSec: Int): String {
        val epLabel = if (episodeCount == 1) "1 Episode" else "$episodeCount Episodes"
        val runtime = RevampedHubLogic.formatTotalRuntimeMinutes(totalDurationSec)
        return if (runtime.isNotEmpty()) "$epLabel • $runtime" else epLabel
    }

    fun formatShowBadgePill(host: String, networkLabel: String, isPodcast: Boolean): String {
        val cleanHost = host.trim()
        val cleanNet = networkLabel.trim()
        return when {
            cleanHost.isNotEmpty() && !isPodcast && cleanNet.isNotEmpty() && !cleanHost.equals(cleanNet, ignoreCase = true) ->
                "$cleanHost • $cleanNet"
            cleanHost.isNotEmpty() && isPodcast -> "$cleanHost • Podcast"
            cleanHost.isNotEmpty() -> cleanHost
            isPodcast -> "Podcast"
            cleanNet.isNotEmpty() -> cleanNet
            else -> "Talk Radio"
        }
    }

    fun formatEpisodeDurationPill(durationSec: Int): String {
        if (durationSec <= 0) return ""
        return RevampedHubLogic.formatDurationMmSs(durationSec.toLong() * 1000L)
    }
}

enum class ArtworkFitMode {
    TRANSPARENT_CUTOUT,
    OPAQUE_FULL_BLEED_CROP,
    OPAQUE_EDGE_EXTEND
}

data class ArtworkEdgeAnalysis(
    val isOpaqueEdge: Boolean,
    val isOpaqueSquare: Boolean,
    val edgeColor: Int,
    val squareTileMode: ArtworkFitMode,
    val wideHeaderMode: ArtworkFitMode
)

/**
 * Pure JVM-testable pixel classifier for Smart Opaque Icon Fit + Edge-Color Seamless Extend.
 */
object ArtworkFitClassifier {
    const val OPAQUE_ALPHA_THRESHOLD = 240
    const val SQUARE_MIN_ASPECT = 0.80f
    const val SQUARE_MAX_ASPECT = 1.25f
    private const val DEFAULT_DARK_VIOLET = 0xFF240A4E.toInt()

    fun classify(
        width: Int,
        height: Int,
        cornerAlphas: IntArray,
        borderArgbPixels: IntArray
    ): ArtworkEdgeAnalysis {
        if (width <= 0 || height <= 0 || cornerAlphas.isEmpty() || borderArgbPixels.isEmpty()) {
            return ArtworkEdgeAnalysis(
                isOpaqueEdge = false,
                isOpaqueSquare = false,
                edgeColor = DEFAULT_DARK_VIOLET,
                squareTileMode = ArtworkFitMode.TRANSPARENT_CUTOUT,
                wideHeaderMode = ArtworkFitMode.TRANSPARENT_CUTOUT
            )
        }
        val cornersOpaque = cornerAlphas.all { it >= OPAQUE_ALPHA_THRESHOLD }
        var opaqueBorderCount = 0
        for (px in borderArgbPixels) {
            val a = (px ushr 24) and 0xFF
            if (a >= OPAQUE_ALPHA_THRESHOLD) opaqueBorderCount++
        }
        val borderOpaqueRatio = opaqueBorderCount.toFloat() / borderArgbPixels.size.toFloat()
        val isOpaqueEdge = cornersOpaque && borderOpaqueRatio >= 0.90f

        if (!isOpaqueEdge) {
            return ArtworkEdgeAnalysis(
                isOpaqueEdge = false,
                isOpaqueSquare = false,
                edgeColor = DEFAULT_DARK_VIOLET,
                squareTileMode = ArtworkFitMode.TRANSPARENT_CUTOUT,
                wideHeaderMode = ArtworkFitMode.TRANSPARENT_CUTOUT
            )
        }

        val aspect = width.toFloat() / height.toFloat()
        val isOpaqueSquare = aspect in SQUARE_MIN_ASPECT..SQUARE_MAX_ASPECT

        // Compute median R/G/B across opaque outer border pixels so anti-aliasing outliers don't skew fill
        val rs = IntArray(opaqueBorderCount)
        val gs = IntArray(opaqueBorderCount)
        val bs = IntArray(opaqueBorderCount)
        var k = 0
        for (px in borderArgbPixels) {
            val a = (px ushr 24) and 0xFF
            if (a >= OPAQUE_ALPHA_THRESHOLD) {
                rs[k] = (px ushr 16) and 0xFF
                gs[k] = (px ushr 8) and 0xFF
                bs[k] = px and 0xFF
                k++
            }
        }
        val edgeColor = if (k > 0) {
            rs.sort(0, k)
            gs.sort(0, k)
            bs.sort(0, k)
            val mid = k / 2
            (0xFF shl 24) or (rs[mid] shl 16) or (gs[mid] shl 8) or bs[mid]
        } else {
            DEFAULT_DARK_VIOLET
        }

        return ArtworkEdgeAnalysis(
            isOpaqueEdge = true,
            isOpaqueSquare = isOpaqueSquare,
            edgeColor = edgeColor,
            squareTileMode = if (isOpaqueSquare) ArtworkFitMode.OPAQUE_FULL_BLEED_CROP else ArtworkFitMode.OPAQUE_EDGE_EXTEND,
            wideHeaderMode = ArtworkFitMode.OPAQUE_EDGE_EXTEND
        )
    }
}

enum class AuroraEdge {
    TOP,
    BOTTOM
}

data class OccasionalAuroraSnapshot(
    val isVisible: Boolean,
    val activeEdge: AuroraEdge,
    val alpha: Float,
    val phaseSeconds: Float,
    val nextSleepRemainingSec: Float
)

/**
 * Pure JVM-testable scheduler for the Occasional Random Top/Bottom Ambient Blurry Aurora.
 * Keeps a calm pearl-white canvas between appearances; every 10–18 seconds (randomized),
 * smoothly fades in soft aurora clouds along TOP or BOTTOM for ~5–7 seconds before fading out.
 */
class OccasionalAuroraScheduler(seed: Long = System.nanoTime()) {

    companion object {
        const val MIN_SLEEP_SEC = 10.0f
        const val MAX_SLEEP_SEC = 18.0f
        const val FADE_IN_SEC = 1.6f
        const val MIN_HOLD_SEC = 2.2f
        const val MAX_HOLD_SEC = 3.8f
        const val FADE_OUT_SEC = 1.6f
    }

    private enum class Phase { SLEEPING, PULSING }

    private val rng = java.util.Random(seed)
    private var phase: Phase = Phase.SLEEPING
    private var activeEdge: AuroraEdge = if (rng.nextBoolean()) AuroraEdge.TOP else AuroraEdge.BOTTOM
    private var sleepDurationSec: Float = nextSleepDuration()
    private var pulseDurationSec: Float = nextPulseDuration()
    private var elapsedInPhaseSec: Float = 0f

    private fun nextSleepDuration(): Float =
        MIN_SLEEP_SEC + rng.nextFloat() * (MAX_SLEEP_SEC - MIN_SLEEP_SEC)

    private fun nextPulseDuration(): Float =
        FADE_IN_SEC + MIN_HOLD_SEC + rng.nextFloat() * (MAX_HOLD_SEC - MIN_HOLD_SEC) + FADE_OUT_SEC

    fun advance(dtSeconds: Float): OccasionalAuroraSnapshot {
        val dt = if (dtSeconds.isFinite()) dtSeconds.coerceAtLeast(0f) else 0f
        elapsedInPhaseSec += dt

        while (true) {
            if (phase == Phase.SLEEPING) {
                if (elapsedInPhaseSec >= sleepDurationSec) {
                    elapsedInPhaseSec -= sleepDurationSec
                    phase = Phase.PULSING
                    activeEdge = if (rng.nextBoolean()) AuroraEdge.TOP else AuroraEdge.BOTTOM
                    pulseDurationSec = nextPulseDuration()
                } else {
                    break
                }
            } else {
                if (elapsedInPhaseSec >= pulseDurationSec) {
                    elapsedInPhaseSec -= pulseDurationSec
                    phase = Phase.SLEEPING
                    sleepDurationSec = nextSleepDuration()
                } else {
                    break
                }
            }
        }

        return currentSnapshot()
    }

    fun currentSnapshot(): OccasionalAuroraSnapshot {
        if (phase == Phase.SLEEPING) {
            return OccasionalAuroraSnapshot(
                isVisible = false,
                activeEdge = activeEdge,
                alpha = 0f,
                phaseSeconds = 0f,
                nextSleepRemainingSec = (sleepDurationSec - elapsedInPhaseSec).coerceAtLeast(0f)
            )
        }
        val t = elapsedInPhaseSec
        val rawAlpha = when {
            t < FADE_IN_SEC -> smoothstep(t / FADE_IN_SEC)
            t > pulseDurationSec - FADE_OUT_SEC -> smoothstep((pulseDurationSec - t) / FADE_OUT_SEC)
            else -> 1f
        }.coerceIn(0f, 1f)
        return OccasionalAuroraSnapshot(
            isVisible = rawAlpha > 0.002f,
            activeEdge = activeEdge,
            alpha = rawAlpha,
            phaseSeconds = t,
            nextSleepRemainingSec = 0f
        )
    }

    private fun smoothstep(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }
}
