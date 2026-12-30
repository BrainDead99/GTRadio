package com.sc.gtradio.media.core

import kotlin.math.ceil

enum class SleepTimerMode {
    OFF,
    DURATION,
    END_OF_TRACK
}

data class SleepTimerState(
    val mode: SleepTimerMode = SleepTimerMode.OFF,
    val totalDurationMs: Long = 0L,
    val remainingMs: Long = 0L,
    val endsAtElapsedMs: Long = 0L,
    val isFadingOut: Boolean = false
) {
    val isActive: Boolean
        get() = mode != SleepTimerMode.OFF

    fun formattedBadge(isSpokenWord: Boolean = false): String = when (mode) {
        SleepTimerMode.OFF -> ""
        SleepTimerMode.DURATION -> SleepTimerLogic.formatRemaining(remainingMs)
        SleepTimerMode.END_OF_TRACK -> if (isSpokenWord) "End of Ep" else "End of Song"
    }

    fun formattedSummary(isSpokenWord: Boolean = false): String = when (mode) {
        SleepTimerMode.OFF -> "Off"
        SleepTimerMode.DURATION -> "${SleepTimerLogic.formatRemaining(remainingMs)} remaining"
        SleepTimerMode.END_OF_TRACK -> if (isSpokenWord) "Stops after current episode" else "Stops after current song"
    }
}

/**
 * Pure JVM-testable math and protocol constants for the service-backed Sleep Timer.
 */
object SleepTimerLogic {
    const val FADE_OUT_WINDOW_MS = 8_000L
    val PRESET_MINUTES = intArrayOf(15, 30, 45, 60)

    const val ACTION_SET_SLEEP_TIMER = "com.sc.gtradio.ACTION_SET_SLEEP_TIMER"
    const val ACTION_CANCEL_SLEEP_TIMER = "com.sc.gtradio.ACTION_CANCEL_SLEEP_TIMER"
    const val EXTRA_SLEEP_MODE = "sleep_timer_mode"
    const val EXTRA_SLEEP_DURATION_MS = "sleep_timer_duration_ms"

    fun minutesToDurationMs(minutes: Int): Long {
        if (minutes <= 0) return 0L
        return minutes.toLong() * 60_000L
    }

    fun isEndOfTrackAvailable(isTracklistMode: Boolean): Boolean = isTracklistMode

    /**
     * Smooth gain ramp over the final [fadeWindowMs] (default 8 seconds):
     * - `>= fadeWindowMs`: `1.0f`
     * - `<= 0`: `0.0f`
     * - In between: smooth ease-out curve (`t * t`) so volume fades gently without an abrupt drop.
     */
    fun computeFadeGain(remainingMs: Long, fadeWindowMs: Long = FADE_OUT_WINDOW_MS): Float {
        if (fadeWindowMs <= 0L) return if (remainingMs > 0L) 1.0f else 0.0f
        if (remainingMs >= fadeWindowMs) return 1.0f
        if (remainingMs <= 0L) return 0.0f
        val t = (remainingMs.toFloat() / fadeWindowMs.toFloat()).coerceIn(0f, 1f)
        return (t * t).coerceIn(0f, 1f)
    }

    /**
     * Formats remaining duration as `M:SS` / `MM:SS` (ceiling to the nearest second so `15:00`
     * displays cleanly and `0:01` doesn't prematurely show `0:00` while fading out).
     */
    fun formatRemaining(remainingMs: Long): String {
        if (remainingMs <= 0L) return "0:00"
        val totalSeconds = ceil(remainingMs / 1000.0).toLong().coerceAtLeast(1L)
        val mins = totalSeconds / 60L
        val secs = totalSeconds % 60L
        return "$mins:${secs.toString().padStart(2, '0')}"
    }
}
