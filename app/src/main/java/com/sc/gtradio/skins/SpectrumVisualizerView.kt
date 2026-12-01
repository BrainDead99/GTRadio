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
import kotlin.math.abs
import kotlin.math.exp

/**
 * Zero-allocation adaptive-density 32-band perceptual FFT spectrum visualizer
 * with cyan-to-teal gradient, subtle halo, and gravity-decayed floating peak-hold caps.
 */
class SpectrumVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val MAX_BANDS = RadioTelemetryBridge.SPECTRUM_BANDS
        private const val MIN_BARS = 18
        private const val BASELINE_LEVEL = 0.03f
        private const val RISE_RATE = 18f
        private const val FALL_RATE = 5.8f
        private const val PEAK_HANG_SECONDS = 0.140f
        private const val PEAK_GRAVITY = 1.65f
    }

    private val rawBands = FloatArray(MAX_BANDS)
    private val rawMeters = FloatArray(RadioTelemetryBridge.METER_COUNT)
    private val resampledTargets = FloatArray(MAX_BANDS)
    private val spatialTargets = FloatArray(MAX_BANDS)
    private val displayBands = FloatArray(MAX_BANDS) { BASELINE_LEVEL }
    private val peakCaps = FloatArray(MAX_BANDS) { BASELINE_LEVEL }
    private val peakHoldTimer = FloatArray(MAX_BANDS)
    private val peakVel = FloatArray(MAX_BANDS)

    private var activeBarCount = MAX_BANDS
    private var isRegisteredConsumer = false
    private var isPlaybackActive = false
    private var lastGradientHeight = -1
    private var lastFrameNs = 0L

    private var barStartColor = Color.parseColor("#0284C7")
    private var barMidColor = Color.parseColor("#2DD4BF")
    private var barEndColor = Color.parseColor("#99F6E4")
    private var glowStartColor = Color.parseColor("#180284C7")
    private var glowEndColor = Color.parseColor("#342DD4BF")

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

    fun applyThemeColors(
        baselineColor: Int,
        barStart: Int,
        barMid: Int,
        barEnd: Int,
        capColor: Int,
        glowStart: Int,
        glowEnd: Int
    ) {
        baselinePaint.color = baselineColor
        capPaint.color = capColor
        barStartColor = barStart
        barMidColor = barMid
        barEndColor = barEnd
        glowStartColor = glowStart
        glowEndColor = glowEnd
        lastGradientHeight = -1
        if (height > 0) {
            rebuildShaders(height)
        }
        invalidate()
    }

    private fun rebuildShaders(h: Int) {
        if (h <= 0) return
        lastGradientHeight = h
        val hf = h.toFloat()
        barPaint.shader = LinearGradient(
            0f, hf, 0f, 0f,
            intArrayOf(barStartColor, barMidColor, barEndColor),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP
        )
        glowPaint.shader = LinearGradient(
            0f, hf, 0f, 0f,
            glowStartColor,
            glowEndColor,
            Shader.TileMode.CLAMP
        )
    }

    fun setPlaybackActive(active: Boolean) {
        if (isPlaybackActive != active) {
            isPlaybackActive = active
            if (active) {
                lastFrameNs = 0L
            }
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
        lastFrameNs = 0L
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
        val density = resources.displayMetrics.density
        val availW = (w - paddingLeft - paddingRight).toFloat().coerceAtLeast(1f)
        val targetBarW = 4.5f * density
        val targetGap = 2.75f * density
        activeBarCount = ((availW + targetGap) / (targetBarW + targetGap))
            .toInt()
            .coerceIn(MIN_BARS, MAX_BANDS)

        if (h > 0 && h != lastGradientHeight) {
            rebuildShaders(h)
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
        val barCount = activeBarCount.coerceIn(MIN_BARS, MAX_BANDS)

        val nowNs = System.nanoTime()
        val dt = if (lastFrameNs == 0L) {
            1f / 60f
        } else {
            ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        }
        lastFrameNs = nowNs

        val hasLiveFrame = isPlaybackActive && RadioTelemetryBridge.readVisualizerFrame(rawBands, rawMeters)
        if (hasLiveFrame) {
            if (barCount == MAX_BANDS) {
                for (i in 0 until MAX_BANDS) {
                    resampledTargets[i] = rawBands[i]
                }
            } else {
                val scale = (MAX_BANDS - 1).toFloat() / (barCount - 1).coerceAtLeast(1).toFloat()
                for (i in 0 until barCount) {
                    val pos = i * scale
                    val lo = pos.toInt().coerceIn(0, MAX_BANDS - 1)
                    val hi = (lo + 1).coerceAtMost(MAX_BANDS - 1)
                    val frac = pos - lo
                    resampledTargets[i] = rawBands[lo] + (rawBands[hi] - rawBands[lo]) * frac
                }
            }

            // 3-tap spatial neighbor smoothing pass ([0.16, 0.68, 0.16], edges [0.78, 0.22])
            if (barCount >= 2) {
                spatialTargets[0] = resampledTargets[0] * 0.78f + resampledTargets[1] * 0.22f
                for (i in 1 until barCount - 1) {
                    spatialTargets[i] =
                        resampledTargets[i - 1] * 0.16f +
                        resampledTargets[i] * 0.68f +
                        resampledTargets[i + 1] * 0.16f
                }
                spatialTargets[barCount - 1] =
                    resampledTargets[barCount - 2] * 0.22f + resampledTargets[barCount - 1] * 0.78f
            } else {
                spatialTargets[0] = resampledTargets[0]
            }
        }

        val riseAlpha = 1f - exp(-RISE_RATE * dt)
        val fallAlpha = 1f - exp(-FALL_RATE * dt)

        var needsNextFrame = isPlaybackActive
        for (i in 0 until barCount) {
            val target = if (hasLiveFrame) spatialTargets[i].coerceIn(BASELINE_LEVEL, 1f) else BASELINE_LEVEL
            val cur = displayBands[i]
            val alpha = if (target > cur) riseAlpha else fallAlpha
            var next = cur + (target - cur) * alpha
            if (!hasLiveFrame && abs(next - BASELINE_LEVEL) < 0.0025f) {
                next = BASELINE_LEVEL
            } else if (next > BASELINE_LEVEL + 0.0025f) {
                needsNextFrame = true
            }
            displayBands[i] = next

            if (next >= peakCaps[i]) {
                peakCaps[i] = next
                peakHoldTimer[i] = PEAK_HANG_SECONDS
                peakVel[i] = 0f
            } else if (peakHoldTimer[i] > 0f) {
                peakHoldTimer[i] = (peakHoldTimer[i] - dt).coerceAtLeast(0f)
                needsNextFrame = true
            } else if (peakCaps[i] > BASELINE_LEVEL + 0.003f) {
                peakVel[i] += PEAK_GRAVITY * dt
                val decayed = (peakCaps[i] - peakVel[i] * dt).coerceAtLeast(next)
                peakCaps[i] = decayed
                if (decayed <= next) {
                    peakVel[i] = 0f
                }
                if (decayed > BASELINE_LEVEL + 0.003f) {
                    needsNextFrame = true
                } else {
                    peakCaps[i] = BASELINE_LEVEL
                    peakVel[i] = 0f
                }
            } else {
                peakCaps[i] = BASELINE_LEVEL
                peakVel[i] = 0f
            }
        }

        val density = resources.displayMetrics.density
        val gap = (availW / barCount.toFloat() * 0.36f).coerceIn(2.5f * density, 5.5f * density)
        val barW = ((availW - gap * (barCount - 1)) / barCount.toFloat()).coerceAtLeast(2f * density)
        val cornerR = (barW * 0.40f).coerceAtLeast(1.5f * density)
        val capH = (1.75f * density).coerceIn(1.5f * density, 2.25f * density)
        val maxUsableH = (availH - capH - 2f * density).coerceAtLeast(3f * density)

        // Minimal baseline track
        baselinePaint.alpha = 185
        canvas.drawRect(padL, bottomY - density, padL + availW, bottomY, baselinePaint)

        for (i in 0 until barCount) {
            val left = padL + i * (barW + gap)
            val right = left + barW
            val barH = (displayBands[i] * maxUsableH).coerceAtLeast(2f * density)
            val top = bottomY - barH

            // Subtle glow halo behind active bar
            if (displayBands[i] > BASELINE_LEVEL + 0.02f) {
                glowRect.set(
                    (left - 1.25f * density).coerceAtLeast(padL),
                    (top - 1.5f * density).coerceAtLeast(padT),
                    (right + 1.25f * density).coerceAtMost(padL + availW),
                    bottomY
                )
                canvas.drawRoundRect(glowRect, cornerR, cornerR, glowPaint)
            }

            // Main rounded slim bar
            barRect.set(left, top, right, bottomY)
            canvas.drawRoundRect(barRect, cornerR, cornerR, barPaint)

            // Thin floating peak-hold cap
            val capVal = peakCaps[i]
            if (capVal > BASELINE_LEVEL + 0.025f) {
                val capBottom = (bottomY - capVal * maxUsableH).coerceIn(padT + capH, bottomY - capH)
                capRect.set(left, capBottom - capH, right, capBottom)
                canvas.drawRoundRect(capRect, cornerR * 0.5f, cornerR * 0.5f, capPaint)
            }
        }

        if (needsNextFrame && isRegisteredConsumer) {
            postInvalidateOnAnimation()
        } else if (!needsNextFrame) {
            lastFrameNs = 0L
        }
    }
}
