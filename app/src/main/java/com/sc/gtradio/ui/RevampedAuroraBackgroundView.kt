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
 * - [AuroraMode.TOP_AND_BOTTOM] / [AuroraMode.TOP_ONLY]: Continuous gentle aurora wash
 * - [AuroraMode.AMBIENT_OCCASIONAL]: Calm pearl-white canvas with randomized top-or-bottom
 *   soft blurry aurora appearances every 10–18 seconds (~5–7s fade/drift pulse), sleeping with
 *   zero per-frame invalidation between pulses and pausing automatically when hidden/detached.
 */
class RevampedAuroraBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var currentMode: AuroraMode = AuroraMode.TOP_ONLY
    private var auroraPainter = AuroraBackdropPainter(AuroraMode.TOP_ONLY)
    private var animTimeSeconds = 0f
    private var lastFrameMs = 0L
    private var isStaticOnly = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val occasionalScheduler = OccasionalAuroraScheduler(System.nanoTime() xor hashCode().toLong())
    private var occasionalSnap: OccasionalAuroraSnapshot = occasionalScheduler.currentSnapshot()
    private var lastOccasionalTickMs = 0L

    private val wakeOccasionalRunnable = Runnable {
        if (!isAttachedToWindow || visibility != VISIBLE || windowVisibility != VISIBLE) return@Runnable
        if (currentMode != AuroraMode.AMBIENT_OCCASIONAL || isStaticOnly) return@Runnable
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
        duration = 16_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = SystemClock.uptimeMillis()
            if (lastFrameMs == 0L) lastFrameMs = now
            val dt = ((now - lastFrameMs).coerceIn(0L, 64L)) / 1000f
            lastFrameMs = now
            animTimeSeconds += dt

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

    internal fun setAuroraMode(mode: AuroraMode) {
        currentMode = mode
        auroraPainter = AuroraBackdropPainter(mode)
        if (width > 0 && height > 0) {
            auroraPainter.configure(width, height)
        }
        stopAllAnimation()
        if (visibility == VISIBLE && isAttachedToWindow && windowVisibility == VISIBLE) {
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
        } else if (visibility == VISIBLE && isAttachedToWindow && windowVisibility == VISIBLE) {
            startModeLoop()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        auroraPainter.configure(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        if (currentMode == AuroraMode.AMBIENT_OCCASIONAL) {
            val snap = occasionalSnap
            if (snap.isVisible && !isStaticOnly) {
                auroraPainter.drawOccasionalPulse(canvas, snap.activeEdge, snap.alpha, animTimeSeconds)
            } else {
                auroraPainter.drawCalmCanvas(canvas)
            }
        } else {
            auroraPainter.draw(canvas, animTimeSeconds)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE && windowVisibility == VISIBLE) {
            startModeLoop()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow && windowVisibility == VISIBLE) {
            startModeLoop()
        } else {
            stopAllAnimation()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && isAttachedToWindow && this.visibility == VISIBLE) {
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
        if (isStaticOnly) return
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
