package com.sc.gtradio.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.sc.gtradio.media.core.RadioTelemetryBridge
import com.sc.gtradio.media.core.SilkWaveEnvelopeProcessor
import kotlin.math.PI
import kotlin.math.sin

/**
 * Mesh-style delicate bottom Silk-Wave visualizer for the Expanded Fullscreen Player.
 *
 * Renders 6 hair-thin translucent silk ribbons (`#7C3AED`, `#A855F7`, `#D946EF`, `#EC4899`,
 * `#38BDF8`, `#FB7185`) gliding over an ultra-subtle pastel ambient wash along the bottom edge,
 * fed live by [RadioTelemetryBridge] 32-band FFT magnitudes with ZERO allocations in [onDraw].
 */
class RevampedSilkWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        private const val RIBBON_COUNT = 6
        private const val SAMPLE_POINTS = 48
    }

    private val envelope = SilkWaveEnvelopeProcessor()
    private val rawBands = FloatArray(RadioTelemetryBridge.SPECTRUM_BANDS)
    private val rawMeters = FloatArray(RadioTelemetryBridge.METER_COUNT)

    private val sampleX = FloatArray(SAMPLE_POINTS)
    private val sampleTaper = FloatArray(SAMPLE_POINTS)
    private val samplePhaseBase = FloatArray(SAMPLE_POINTS)

    private val ribbonColors = intArrayOf(
        Color.argb(148, 124, 58, 237),  // #7C3AED violet
        Color.argb(122, 168, 85, 247),  // #A855F7 soft purple
        Color.argb(136, 217, 70, 239),  // #D946EF orchid
        Color.argb(158, 236, 72, 153),  // #EC4899 magenta
        Color.argb(132, 56, 189, 248),  // #38BDF8 luminous cyan
        Color.argb(114, 251, 113, 133)  // #FB7185 warm coral-rose
    )
    private val ribbonStrokeDp = floatArrayOf(1.55f, 1.25f, 1.45f, 1.60f, 1.30f, 1.15f)
    private val ribbonFreq1 = floatArrayOf(2.2f, 2.8f, 3.4f, 2.5f, 3.8f, 2.0f)
    private val ribbonFreq2 = floatArrayOf(4.5f, 5.4f, 4.2f, 6.0f, 5.0f, 3.7f)
    // ~2.0x livelier horizontal wave velocity for snappy musical motion at 60 fps
    private val ribbonSpeed = floatArrayOf(3.75f, -3.05f, 4.35f, -3.95f, 4.85f, -2.85f)
    private val ribbonPhaseOffset = floatArrayOf(0.0f, 1.1f, 2.2f, 3.3f, 4.4f, 5.5f)
    private val ribbonYOffsetFrac = floatArrayOf(0.04f, -0.05f, 0.08f, -0.02f, -0.08f, 0.06f)

    private val ribbonPaths = Array(RIBBON_COUNT) { Path() }
    private val ribbonPaints = Array(RIBBON_COUNT) { idx ->
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = ribbonColors[idx]
        }
    }
    private val ambientWashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var isPlaybackActive = false
    private var isRegisteredConsumer = false
    private var phaseTimeSec = 0f
    private var lastFrameNs = 0L

    init {
        val inv = 1f / (SAMPLE_POINTS - 1).toFloat()
        for (i in 0 until SAMPLE_POINTS) {
            val t = i * inv
            sampleTaper[i] = SilkWaveEnvelopeProcessor.edgeTaper(t)
            samplePhaseBase[i] = (t * 2.0 * PI).toFloat()
        }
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

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val density = resources.displayMetrics.density
        val wf = w.toFloat()
        val hf = h.toFloat()
        val inv = 1f / (SAMPLE_POINTS - 1).toFloat()
        for (i in 0 until SAMPLE_POINTS) {
            sampleX[i] = wf * (i * inv)
        }
        for (r in 0 until RIBBON_COUNT) {
            ribbonPaints[r].strokeWidth = ribbonStrokeDp[r] * density
        }
        ambientWashPaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            hf,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(18, 124, 58, 237),
                Color.argb(30, 236, 72, 153),
                Color.argb(24, 56, 189, 248)
            ),
            floatArrayOf(0f, 0.35f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val nowNs = System.nanoTime()
        val dt = if (lastFrameNs == 0L) {
            1f / 60f
        } else {
            ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        }
        lastFrameNs = nowNs

        val hasLiveFrame = isPlaybackActive && RadioTelemetryBridge.readVisualizerFrame(rawBands, rawMeters)
        envelope.update(if (hasLiveFrame) rawBands else null, isPlaybackActive, dt)

        // Advance time smoothly even when calm so whisper ribbons breathe gently
        val speedFactor = if (isPlaybackActive) 1.0f else 0.28f
        phaseTimeSec += dt * speedFactor

        // 1. Ultra-subtle pastel bottom ambient wash
        canvas.drawRect(0f, 0f, w, h, ambientWashPaint)

        // 2. Six hair-thin translucent silk ribbons
        val centerY = h * 0.56f
        val maxAmpPx = h * 0.44f
        val low = envelope.lowEnergy
        val mid = envelope.midEnergy
        val high = envelope.highEnergy

        for (r in 0 until RIBBON_COUNT) {
            val energy = when (r) {
                0 -> low
                1 -> low * 0.65f + mid * 0.35f
                2 -> mid
                3 -> mid * 0.60f + high * 0.40f
                4 -> high
                else -> low * 0.45f + high * 0.55f
            }
            val amp = maxAmpPx * (0.14f + energy * 0.86f)
            val baseY = centerY + h * ribbonYOffsetFrac[r]
            val f1 = ribbonFreq1[r]
            val f2 = ribbonFreq2[r]
            val ph = phaseTimeSec * ribbonSpeed[r] + ribbonPhaseOffset[r]

            val path = ribbonPaths[r]
            path.reset()

            var prevX = sampleX[0]
            var prevY = baseY
            path.moveTo(prevX, prevY)

            for (i in 1 until SAMPLE_POINTS) {
                val x = sampleX[i]
                val theta = samplePhaseBase[i]
                val wave = 0.64f * sin(theta * f1 + ph) + 0.36f * sin(theta * f2 - ph * 1.55f)
                val y = baseY + wave * amp * sampleTaper[i]
                val midX = (prevX + x) * 0.5f
                val midY = (prevY + y) * 0.5f
                path.quadTo(prevX, prevY, midX, midY)
                prevX = x
                prevY = y
            }
            path.lineTo(prevX, prevY)
            canvas.drawPath(path, ribbonPaints[r])
        }

        if (isRegisteredConsumer) {
            postInvalidateOnAnimation()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncSubscription()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncSubscription()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncSubscription()
    }

    override fun onDetachedFromWindow() {
        unregisterConsumer()
        lastFrameNs = 0L
        super.onDetachedFromWindow()
    }

    private fun syncSubscription() {
        val active = isAttachedToWindow && isShown && windowVisibility == VISIBLE
        if (active && !isRegisteredConsumer) {
            isRegisteredConsumer = true
            RadioTelemetryBridge.registerVisualizerConsumer()
            lastFrameNs = 0L
            postInvalidateOnAnimation()
        } else if (!active && isRegisteredConsumer) {
            unregisterConsumer()
        }
    }

    private fun unregisterConsumer() {
        if (isRegisteredConsumer) {
            isRegisteredConsumer = false
            RadioTelemetryBridge.unregisterVisualizerConsumer()
        }
    }
}
