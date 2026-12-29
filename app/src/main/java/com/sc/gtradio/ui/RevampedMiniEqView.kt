package com.sc.gtradio.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

/**
 * Lightweight, zero-allocation 3-bar magenta/violet animated equalizer indicator shown on the
 * currently playing card across Radio, Tracklist, Series Drill-Down, and Detail views.
 */
class RevampedMiniEqView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val phaseOffsets = floatArrayOf(0.0f, 1.9f, 3.6f)
    private val speedMults = floatArrayOf(6.2f, 7.4f, 5.6f)

    private var animTimeSec = 0f
    private var lastFrameMs = 0L
    private var isPlayingState = true

    private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 8_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = SystemClock.uptimeMillis()
            if (lastFrameMs == 0L) lastFrameMs = now
            val dt = ((now - lastFrameMs).coerceIn(0L, 64L)) / 1000f
            lastFrameMs = now
            animTimeSec += dt
            invalidate()
        }
    }

    fun setAnimating(playing: Boolean) {
        if (isPlayingState == playing) return
        isPlayingState = playing
        syncTicker()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        barPaint.shader = LinearGradient(
            0f,
            h.toFloat(),
            w.toFloat(),
            0f,
            intArrayOf(
                RevampedBrandPalette.VIOLET,
                RevampedBrandPalette.MAGENTA,
                RevampedBrandPalette.PINK
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val barW = (w * 0.22f).coerceAtLeast(2f)
        val gap = (w - barW * 3f) * 0.5f
        val cornerR = barW * 0.5f

        for (i in 0 until 3) {
            val frac = if (isPlayingState) {
                0.30f + 0.70f * (0.5f + 0.5f * sin(animTimeSec * speedMults[i] + phaseOffsets[i]))
            } else {
                when (i) {
                    0 -> 0.42f
                    1 -> 0.72f
                    else -> 0.50f
                }
            }
            val barH = (h * frac).coerceAtLeast(barW)
            val left = i * (barW + gap)
            barRect.set(left, h - barH, left + barW, h)
            canvas.drawRoundRect(barRect, cornerR, cornerR, barPaint)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncTicker()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncTicker()
    }

    override fun onDetachedFromWindow() {
        if (ticker.isStarted) ticker.cancel()
        super.onDetachedFromWindow()
    }

    private fun syncTicker() {
        val shouldRun = isPlayingState && isAttachedToWindow && visibility == VISIBLE && isShown
        if (shouldRun) {
            if (!ticker.isStarted) {
                lastFrameMs = 0L
                ticker.start()
            }
        } else {
            if (ticker.isStarted) ticker.cancel()
        }
    }
}
