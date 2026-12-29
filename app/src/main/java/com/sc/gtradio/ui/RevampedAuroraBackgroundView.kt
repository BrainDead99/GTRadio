package com.sc.gtradio.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator

/**
 * Lightweight 60 fps Pearl-White + Aurora mesh backdrop view.
 * Defaults to [AuroraMode.TOP_ONLY] for the First-Install Welcome screen,
 * with zero per-frame object allocations.
 */
class RevampedAuroraBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var auroraPainter = AuroraBackdropPainter(AuroraMode.TOP_ONLY)
    private var animTimeSeconds = 0f
    private var lastFrameMs = 0L
    private var isStaticOnly = false

    private val driftAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 16_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = android.os.SystemClock.uptimeMillis()
            if (lastFrameMs == 0L) lastFrameMs = now
            val dt = ((now - lastFrameMs).coerceIn(0L, 64L)) / 1000f
            lastFrameMs = now
            animTimeSeconds += dt
            invalidate()
        }
    }

    internal fun setAuroraMode(mode: AuroraMode) {
        auroraPainter = AuroraBackdropPainter(mode)
        if (width > 0 && height > 0) {
            auroraPainter.configure(width, height)
        }
        invalidate()
    }

    /**
     * Locks the aurora backdrop into a zero-CPU static wash (used on browsing hub tabs and
     * expanded player headers to guarantee 60 fps scrolling on budget devices).
     */
    fun setStaticMode(staticOnly: Boolean) {
        if (isStaticOnly == staticOnly) return
        isStaticOnly = staticOnly
        if (staticOnly) {
            stopDrift()
            animTimeSeconds = 0.85f
            invalidate()
        } else if (visibility == VISIBLE && isAttachedToWindow) {
            startDrift()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        auroraPainter.configure(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        auroraPainter.draw(canvas, animTimeSeconds)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) {
            startDrift()
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAttachedToWindow) {
            startDrift()
        } else {
            stopDrift()
        }
    }

    override fun onDetachedFromWindow() {
        stopDrift()
        super.onDetachedFromWindow()
    }

    private fun startDrift() {
        if (isStaticOnly) return
        if (!driftAnimator.isStarted) {
            lastFrameMs = 0L
            driftAnimator.start()
        }
    }

    private fun stopDrift() {
        if (driftAnimator.isStarted) {
            driftAnimator.cancel()
        }
    }
}
