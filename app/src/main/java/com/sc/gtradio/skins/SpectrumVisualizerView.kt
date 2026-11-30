package com.sc.gtradio.skins

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.sc.gtradio.media.core.RadioTelemetryBridge

/**
 * Zero-allocation 16-band audio spectrum visualizer with cyan-to-teal gradient,
 * subtle glow, and falling peak-hold caps.
 */
class SpectrumVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val bandCount = RadioTelemetryBridge.SPECTRUM_BANDS
    private val rawBands = FloatArray(bandCount)
    private val rawMeters = FloatArray(RadioTelemetryBridge.METER_COUNT)
    private val displayBands = FloatArray(bandCount)
    private val peakCaps = FloatArray(bandCount)
    private val peakHoldFrames = IntArray(bandCount)

    private var isRegisteredConsumer = false
    private var isPlaybackActive = false
    private var lastGradientHeight = -1

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CCFBF1")
    }
    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#1E2D42")
    }

    private val barRect = RectF()
    private val glowRect = RectF()
    private val capRect = RectF()

    fun setPlaybackActive(active: Boolean) {
        if (isPlaybackActive != active) {
            isPlaybackActive = active
            if (isAttachedToWindow && visibility == VISIBLE) {
                postInvalidateOnAnimation()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncVisualizerSubscription()
    }

    override fun onDetachedFromWindow() {
        unregisterConsumerIfNeeded()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncVisualizerSubscription()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncVisualizerSubscription()
    }

    private fun syncVisualizerSubscription() {
        val shouldRegister = isAttachedToWindow && isShown && windowVisibility == VISIBLE
        if (shouldRegister && !isRegisteredConsumer) {
            isRegisteredConsumer = true
            RadioTelemetryBridge.registerVisualizerConsumer()
            postInvalidateOnAnimation()
        } else if (!shouldRegister && isRegisteredConsumer) {
            unregisterConsumerIfNeeded()
        }
    }

    private fun unregisterConsumerIfNeeded() {
        if (isRegisteredConsumer) {
            isRegisteredConsumer = false
            RadioTelemetryBridge.unregisterVisualizerConsumer()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && h != lastGradientHeight) {
            lastGradientHeight = h
            val hf = h.toFloat()
            barPaint.shader = LinearGradient(
                0f, hf, 0f, 0f,
                intArrayOf(
                    Color.parseColor("#0EA5E9"),
                    Color.parseColor("#2DD4BF"),
                    Color.parseColor("#5EEAD4")
                ),
                floatArrayOf(0f, 0.65f, 1f),
                Shader.TileMode.CLAMP
            )
            glowPaint.shader = LinearGradient(
                0f, hf, 0f, 0f,
                Color.parseColor("#220EA5E9"),
                Color.parseColor("#442DD4BF"),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val padL = paddingLeft.toFloat()
        val padR = paddingRight.toFloat()
        val padT = paddingTop.toFloat()
        val padB = paddingBottom.toFloat()
        val availW = (w - padL - padR).coerceAtLeast(1f)
        val availH = (h - padT - padB).coerceAtLeast(4f)
        val bottomY = h - padB

        val hasLiveFrame = isPlaybackActive && RadioTelemetryBridge.readVisualizerFrame(rawBands, rawMeters)

        var needsNextFrame = isPlaybackActive
        for (i in 0 until bandCount) {
            val target = if (hasLiveFrame) rawBands[i].coerceIn(0.04f, 1f) else 0.04f
            val cur = displayBands[i]
            val next = if (target > cur) {
                cur + (target - cur) * 0.55f
            } else {
                (cur * 0.84f).coerceAtLeast(0.04f)
            }
            displayBands[i] = next
            if (next > 0.045f) needsNextFrame = true

            if (next >= peakCaps[i]) {
                peakCaps[i] = next
                peakHoldFrames[i] = 10
            } else if (peakHoldFrames[i] > 0) {
                peakHoldFrames[i]--
                needsNextFrame = true
            } else if (peakCaps[i] > 0.05f) {
                peakCaps[i] = (peakCaps[i] - 0.018f).coerceAtLeast(next)
                needsNextFrame = true
            }
        }

        val density = resources.displayMetrics.density
        val gap = (4f * density).coerceAtMost(availW / (bandCount * 2.5f))
        val barW = ((availW - gap * (bandCount - 1)) / bandCount.toFloat()).coerceAtLeast(2f)
        val cornerR = (barW * 0.35f).coerceAtLeast(2f)
        val capH = (2f * density).coerceAtLeast(2f)

        // Subtle baseline track
        baselinePaint.alpha = 180
        canvas.drawRect(padL, bottomY - density, padL + availW, bottomY, baselinePaint)

        for (i in 0 until bandCount) {
            val left = padL + i * (barW + gap)
            val right = left + barW
            val barH = (displayBands[i] * (availH - capH - 2f * density)).coerceAtLeast(3f * density)
            val top = bottomY - barH

            // Glow halo behind bar
            glowRect.set(left - 1.5f * density, (top - 2f * density).coerceAtLeast(padT), right + 1.5f * density, bottomY)
            canvas.drawRoundRect(glowRect, cornerR, cornerR, glowPaint)

            // Main bar
            barRect.set(left, top, right, bottomY)
            canvas.drawRoundRect(barRect, cornerR, cornerR, barPaint)

            // Peak-hold cap
            val capVal = peakCaps[i]
            if (capVal > 0.06f) {
                val capBottom = (bottomY - capVal * (availH - capH - 2f * density)).coerceIn(padT + capH, bottomY - capH)
                capRect.set(left, capBottom - capH, right, capBottom)
                canvas.drawRoundRect(capRect, cornerR * 0.5f, cornerR * 0.5f, capPaint)
            }
        }

        if (needsNextFrame && isRegisteredConsumer) {
            postInvalidateOnAnimation()
        }
    }
}
