package com.sc.gtradio.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import com.sc.gtradio.media.core.OccasionalAuroraScheduler
import com.sc.gtradio.media.core.OccasionalAuroraSnapshot

/**
 * Lightweight 60 fps Pearl-White + Aurora mesh backdrop view.
 *
 * Supports:
 * - [AuroraMode.AMBIENT_CONTINUOUS]: Continuous slow organic drifting pastel aurora gradients
 *   along the top and bottom edges (~18-20s breathing cycle) so the Pearl-Aurora glow remains
 *   softly alive instead of vanishing into flat white. Slightly enriches bloom opacity during
 *   active audio playback or inside the Expanded Player, and cleanly pauses/resumes on lifecycle
 *   pause, visibility loss, or window detach.
 * - [AuroraMode.TOP_AND_BOTTOM] / [AuroraMode.TOP_ONLY]: Continuous gentle aurora wash for
 *   Splash / Welcome / Scanner.
 * - [AuroraMode.AMBIENT_OCCASIONAL]: Legacy occasional pulse mode (kept for compatibility).
 */
class RevampedAuroraBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var currentMode: AuroraMode = AuroraMode.AMBIENT_CONTINUOUS
    private var auroraPainter = AuroraBackdropPainter(AuroraMode.AMBIENT_CONTINUOUS)
    private var animTimeSeconds = ((System.nanoTime() xor hashCode().toLong()) and 0xFFL) / 16f
    private var lastFrameMs = 0L
    private var isStaticOnly = false
    private var isLifecyclePaused = false
    private var isPlaybackActive = false
    private var isExpandedEmphasis = false
    private var currentIntensity = 1.0f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val occasionalScheduler = OccasionalAuroraScheduler(System.nanoTime() xor hashCode().toLong())
    private var occasionalSnap: OccasionalAuroraSnapshot = occasionalScheduler.currentSnapshot()
    private var lastOccasionalTickMs = 0L

    private val wakeOccasionalRunnable = Runnable {
        if (!canAnimateNow()) return@Runnable
        if (currentMode != AuroraMode.AMBIENT_OCCASIONAL) return@Runnable
        val now = SystemClock.uptimeMillis()
        val elapsedSec = if (lastOccasionalTickMs > 0L) ((now - lastOccasionalTickMs).coerceAtLeast(0L)) / 1000f else 0f
        lastOccasionalTickMs = now
        occasionalSnap = occasionalScheduler.advance(elapsedSec + 0.05f)
        if (occasionalSnap.isVisible) {
            lastFrameMs = now
            startDriftAnimator()
            invalidate()
        } else {
            scheduleNextOccasionalWake()
        }
    }

    private val driftAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 18_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = SystemClock.uptimeMillis()
            if (lastFrameMs == 0L) lastFrameMs = now
            val dt = ((now - lastFrameMs).coerceIn(0L, 64L)) / 1000f
            lastFrameMs = now
            animTimeSeconds += dt

            val targetIntensity = computeTargetIntensity()
            if (currentIntensity != targetIntensity) {
                val step = (dt * 2.4f).coerceIn(0f, 1f)
                currentIntensity += (targetIntensity - currentIntensity) * step
                if (kotlin.math.abs(targetIntensity - currentIntensity) < 0.004f) {
                    currentIntensity = targetIntensity
                }
            }

            if (currentMode == AuroraMode.AMBIENT_OCCASIONAL) {
                lastOccasionalTickMs = now
                occasionalSnap = occasionalScheduler.advance(dt)
                invalidate()
                if (!occasionalSnap.isVisible) {
                    stopDriftAnimator()
                    scheduleNextOccasionalWake()
                }
            } else {
                invalidate()
            }
        }
    }

    private fun computeTargetIntensity(): Float {
        var mult = 1.0f
        if (isExpandedEmphasis) mult += 0.22f
        if (isPlaybackActive) mult += 0.16f
        return mult
    }

    internal fun setAuroraMode(mode: AuroraMode) {
        currentMode = mode
        auroraPainter = AuroraBackdropPainter(mode)
        if (width > 0 && height > 0) {
            auroraPainter.configure(width, height)
        }
        currentIntensity = computeTargetIntensity()
        stopAllAnimation()
        if (canAnimateNow()) {
            startModeLoop()
        }
        invalidate()
    }

    fun setStaticMode(staticOnly: Boolean) {
        if (isStaticOnly == staticOnly) return
        isStaticOnly = staticOnly
        if (staticOnly) {
            stopAllAnimation()
            animTimeSeconds = 0.85f
            invalidate()
        } else if (canAnimateNow()) {
            startModeLoop()
        }
    }

    fun setPlaybackActive(active: Boolean) {
        if (isPlaybackActive == active) return
        isPlaybackActive = active
        if (!driftAnimator.isStarted) {
            currentIntensity = computeTargetIntensity()
            invalidate()
        }
    }

    fun setExpandedEmphasis(expanded: Boolean) {
        if (isExpandedEmphasis == expanded) return
        isExpandedEmphasis = expanded
        if (!driftAnimator.isStarted) {
            currentIntensity = computeTargetIntensity()
            invalidate()
        }
    }

    fun pauseAnimation() {
        isLifecyclePaused = true
        stopAllAnimation()
    }

    fun resumeAnimation() {
        isLifecyclePaused = false
        if (canAnimateNow()) {
            startModeLoop()
        }
    }

    private fun canAnimateNow(): Boolean =
        !isStaticOnly && !isLifecyclePaused && isAttachedToWindow &&
            visibility == VISIBLE && windowVisibility == VISIBLE

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        auroraPainter.configure(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        when (currentMode) {
            AuroraMode.AMBIENT_CONTINUOUS -> {
                auroraPainter.drawContinuousAmbient(canvas, animTimeSeconds, currentIntensity)
            }
            AuroraMode.AMBIENT_OCCASIONAL -> {
                val snap = occasionalSnap
                if (snap.isVisible && !isStaticOnly) {
                    auroraPainter.drawOccasionalPulse(canvas, snap.activeEdge, snap.alpha, animTimeSeconds)
                } else {
                    auroraPainter.drawCalmCanvas(canvas)
                }
            }
            else -> {
                auroraPainter.draw(canvas, animTimeSeconds)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (canAnimateNow()) {
            startModeLoop()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (canAnimateNow()) {
            startModeLoop()
        } else {
            stopAllAnimation()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (canAnimateNow()) {
            startModeLoop()
        } else {
            stopAllAnimation()
        }
    }

    override fun onDetachedFromWindow() {
        stopAllAnimation()
        super.onDetachedFromWindow()
    }

    private fun startModeLoop() {
        if (!canAnimateNow()) return
        if (currentMode == AuroraMode.AMBIENT_OCCASIONAL) {
            lastOccasionalTickMs = SystemClock.uptimeMillis()
            occasionalSnap = occasionalScheduler.currentSnapshot()
            if (occasionalSnap.isVisible) {
                startDriftAnimator()
            } else {
                scheduleNextOccasionalWake()
            }
        } else {
            startDriftAnimator()
        }
    }

    private fun scheduleNextOccasionalWake() {
        mainHandler.removeCallbacks(wakeOccasionalRunnable)
        val delayMs = ((occasionalSnap.nextSleepRemainingSec * 1000f).toLong()).coerceIn(500L, 20_000L)
        mainHandler.postDelayed(wakeOccasionalRunnable, delayMs)
    }

    private fun startDriftAnimator() {
        if (!driftAnimator.isStarted) {
            lastFrameMs = 0L
            driftAnimator.start()
        }
    }

    private fun stopDriftAnimator() {
        if (driftAnimator.isStarted) {
            driftAnimator.cancel()
        }
    }

    private fun stopAllAnimation() {
        mainHandler.removeCallbacks(wakeOccasionalRunnable)
        stopDriftAnimator()
    }
}
