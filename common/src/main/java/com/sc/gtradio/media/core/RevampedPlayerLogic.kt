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
        private const val RISE_RATE = 12.5f
        private const val FALL_RATE = 4.2f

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
                showAudioOutputPill = true,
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
                showAudioOutputPill = true,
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
            showAudioOutputPill = true,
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
