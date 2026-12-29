package com.sc.gtradio.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Zero-allocation procedural brand drawing helpers shared across the Revamped Splash,
 * First-Install Welcome, and Frequency-Radar Library Scanner screens.
 *
 * All [Paint], [RectF], [Matrix], [Path], and [Shader] instances are pre-allocated and
 * rebuilt only when viewport bounds change in [configure].
 */
internal object RevampedBrandPalette {
    val PEARL_TOP = Color.parseColor("#FFFFFF")
    val WHISPER_LAVENDER = Color.parseColor("#F8F5FF")
    val VIOLET = Color.parseColor("#7C3AED")
    val MAGENTA = Color.parseColor("#D946EF")
    val PINK = Color.parseColor("#EC4899")
    val SKY_CYAN = Color.parseColor("#38BDF8")
    val CORAL_ROSE = Color.parseColor("#FB7185")
    val OBSIDIAN = Color.parseColor("#0F0D1A")
}

internal enum class AuroraMode {
    TOP_AND_BOTTOM,
    TOP_ONLY
}

/**
 * Draws a Pearl-White -> Whisper-Lavender canvas with softly diffused drifting
 * [RadialGradient] aurora blobs and silky wave contours along the top (and optionally bottom)
 * edges. Performs zero allocations in [draw].
 */
internal class AuroraBackdropPainter(private val mode: AuroraMode) {

    private data class BlobSpec(
        val anchorXFrac: Float,
        val anchorYFrac: Float,
        val radiusFrac: Float,
        val driftXFrac: Float,
        val driftYFrac: Float,
        val freqX: Float,
        val freqY: Float,
        val phaseOffset: Float,
        val centerColor: Int,
        val midColor: Int
    )

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val blobSpecs: List<BlobSpec> = buildList {
        // Top-left violet-magenta anchor
        add(
            BlobSpec(
                anchorXFrac = 0.08f,
                anchorYFrac = 0.02f,
                radiusFrac = 0.74f,
                driftXFrac = 0.045f,
                driftYFrac = 0.025f,
                freqX = 0.55f,
                freqY = 0.42f,
                phaseOffset = 0.0f,
                centerColor = Color.argb(215, 124, 58, 237),   // #7C3AED
                midColor = Color.argb(125, 217, 70, 239)       // #D946EF
            )
        )
        // Top-left coral-rose warm glow
        add(
            BlobSpec(
                anchorXFrac = 0.16f,
                anchorYFrac = 0.15f,
                radiusFrac = 0.54f,
                driftXFrac = 0.055f,
                driftYFrac = 0.03f,
                freqX = 0.48f,
                freqY = 0.62f,
                phaseOffset = 1.4f,
                centerColor = Color.argb(165, 251, 113, 133),  // #FB7185
                midColor = Color.argb(72, 236, 72, 153)        // #EC4899
            )
        )
        // Top-right sky-cyan silky wash
        add(
            BlobSpec(
                anchorXFrac = 0.90f,
                anchorYFrac = 0.04f,
                radiusFrac = 0.72f,
                driftXFrac = 0.05f,
                driftYFrac = 0.028f,
                freqX = 0.44f,
                freqY = 0.58f,
                phaseOffset = 2.6f,
                centerColor = Color.argb(195, 56, 189, 248),   // #38BDF8
                midColor = Color.argb(85, 129, 140, 248)       // Soft indigo-cyan blend
            )
        )
        if (mode == AuroraMode.TOP_AND_BOTTOM) {
            // Bottom-left violet-magenta wave
            add(
                BlobSpec(
                    anchorXFrac = 0.10f,
                    anchorYFrac = 0.98f,
                    radiusFrac = 0.74f,
                    driftXFrac = 0.05f,
                    driftYFrac = 0.025f,
                    freqX = 0.50f,
                    freqY = 0.38f,
                    phaseOffset = 3.7f,
                    centerColor = Color.argb(210, 124, 58, 237),
                    midColor = Color.argb(110, 217, 70, 239)
                )
            )
            // Bottom-right coral-pink + cyan aurora
            add(
                BlobSpec(
                    anchorXFrac = 0.88f,
                    anchorYFrac = 0.96f,
                    radiusFrac = 0.72f,
                    driftXFrac = 0.045f,
                    driftYFrac = 0.03f,
                    freqX = 0.42f,
                    freqY = 0.52f,
                    phaseOffset = 5.1f,
                    centerColor = Color.argb(185, 251, 113, 133),
                    midColor = Color.argb(95, 56, 189, 248)
                )
            )
        }
    }

    private val blobPaints = Array(blobSpecs.size) { Paint(Paint.ANTI_ALIAS_FLAG) }
    private val blobShaders = arrayOfNulls<RadialGradient>(blobSpecs.size)
    private val shaderMatrix = Matrix()

    private val wavePaintTop = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wavePaintBottom = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wavePathTop = Path()
    private val wavePathBottom = Path()

    private var viewWidth = 0f
    private var viewHeight = 0f

    fun configure(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        viewWidth = width.toFloat()
        viewHeight = height.toFloat()
        val ref = min(viewWidth, viewHeight)

        bgPaint.shader = LinearGradient(
            0f,
            0f,
            0f,
            viewHeight,
            intArrayOf(
                RevampedBrandPalette.PEARL_TOP,
                RevampedBrandPalette.WHISPER_LAVENDER,
                RevampedBrandPalette.PEARL_TOP
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )

        for (i in blobSpecs.indices) {
            val spec = blobSpecs[i]
            val radius = (ref * spec.radiusFrac).coerceAtLeast(1f)
            val grad = RadialGradient(
                0f,
                0f,
                radius,
                intArrayOf(spec.centerColor, spec.midColor, Color.TRANSPARENT),
                floatArrayOf(0f, 0.46f, 1f),
                Shader.TileMode.CLAMP
            )
            blobShaders[i] = grad
            blobPaints[i].shader = grad
        }

        wavePaintTop.shader = LinearGradient(
            0f,
            0f,
            viewWidth,
            viewHeight * 0.28f,
            intArrayOf(
                Color.argb(56, 124, 58, 237),
                Color.argb(38, 236, 72, 153),
                Color.argb(46, 56, 189, 248)
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )

        if (mode == AuroraMode.TOP_AND_BOTTOM) {
            wavePaintBottom.shader = LinearGradient(
                0f,
                viewHeight * 0.76f,
                viewWidth,
                viewHeight,
                intArrayOf(
                    Color.argb(52, 124, 58, 237),
                    Color.argb(36, 56, 189, 248),
                    Color.argb(48, 251, 113, 133)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    fun draw(canvas: Canvas, timeSeconds: Float) {
        if (viewWidth <= 0f || viewHeight <= 0f) return
        canvas.drawRect(0f, 0f, viewWidth, viewHeight, bgPaint)

        for (i in blobSpecs.indices) {
            val spec = blobSpecs[i]
            val shader = blobShaders[i] ?: continue
            val cx = viewWidth * (spec.anchorXFrac + spec.driftXFrac * sin(timeSeconds * spec.freqX + spec.phaseOffset))
            val cy = viewHeight * (spec.anchorYFrac + spec.driftYFrac * cos(timeSeconds * spec.freqY + spec.phaseOffset))
            shaderMatrix.setTranslate(cx, cy)
            shader.setLocalMatrix(shaderMatrix)
            canvas.drawRect(0f, 0f, viewWidth, viewHeight, blobPaints[i])
        }

        // Subtle silky ribbon contours matching the pearl aurora mockups
        val topWaveY = viewHeight * 0.165f
        val waveAmp = viewHeight * 0.042f
        val drift1 = sin(timeSeconds * 0.7f) * viewHeight * 0.014f
        val drift2 = cos(timeSeconds * 0.6f) * viewHeight * 0.014f
        wavePathTop.reset()
        wavePathTop.moveTo(0f, 0f)
        wavePathTop.lineTo(0f, topWaveY + drift1)
        wavePathTop.cubicTo(
            viewWidth * 0.30f, topWaveY + waveAmp + drift2,
            viewWidth * 0.62f, topWaveY - waveAmp * 1.15f - drift1,
            viewWidth, topWaveY + waveAmp * 0.35f + drift2
        )
        wavePathTop.lineTo(viewWidth, 0f)
        wavePathTop.close()
        canvas.drawPath(wavePathTop, wavePaintTop)

        if (mode == AuroraMode.TOP_AND_BOTTOM) {
            val botWaveY = viewHeight * 0.845f
            wavePathBottom.reset()
            wavePathBottom.moveTo(0f, viewHeight)
            wavePathBottom.lineTo(0f, botWaveY - drift2)
            wavePathBottom.cubicTo(
                viewWidth * 0.34f, botWaveY - waveAmp * 1.05f + drift1,
                viewWidth * 0.68f, botWaveY + waveAmp * 1.1f - drift2,
                viewWidth, botWaveY - waveAmp * 0.3f + drift1
            )
            wavePathBottom.lineTo(viewWidth, viewHeight)
            wavePathBottom.close()
            canvas.drawPath(wavePathBottom, wavePaintBottom)
        }
    }
}

/**
 * Draws the locked 5-bar EQ + 3-arc GTRadio Revamped emblem using a single shared
 * `#7C3AED -> #D946EF -> #EC4899` [LinearGradient] and zero per-frame allocations.
 */
internal class EmblemCanvasPainter {
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val barRect = RectF()
    private val arcRect = RectF()

    // Base proportions matching the 108dp vector icon (unit space normalized around 56u span)
    private val barOffsetsX = floatArrayOf(-15.2f, -7.6f, 0f, 7.6f, 15.2f)
    private val barBaseHeights = floatArrayOf(14.0f, 24.0f, 34.0f, 24.0f, 14.0f)
    private val arcBaseRadii = floatArrayOf(22.5f, 29.5f, 36.5f)

    private var centerX = 0f
    private var centerY = 0f
    private var unitScale = 1f

    fun configure(cx: Float, cy: Float, emblemSizePx: Float) {
        centerX = cx
        centerY = cy
        // 56 units spans the emblem height cleanly
        unitScale = (emblemSizePx / 56f).coerceAtLeast(0.5f)

        val gradLeft = cx - 25f * unitScale
        val gradRight = cx + 25f * unitScale
        val grad = LinearGradient(
            gradLeft,
            cy,
            gradRight,
            cy,
            intArrayOf(
                RevampedBrandPalette.VIOLET,
                RevampedBrandPalette.MAGENTA,
                RevampedBrandPalette.PINK
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        barPaint.shader = grad
        arcPaint.shader = grad
        arcPaint.strokeWidth = 4.0f * unitScale
    }

    fun draw(
        canvas: Canvas,
        barHeightMultipliers: FloatArray,
        arcAlphas: FloatArray,
        arcRadiusOffsetsUnits: FloatArray,
        overallAlpha: Float = 1f
    ) {
        val u = unitScale
        val baseBarCenterY = centerY + 10.75f * u
        val halfBarW = 2.3f * u
        val cornerR = halfBarW

        barPaint.alpha = (overallAlpha.coerceIn(0f, 1f) * 255f).toInt()
        for (i in 0 until 5) {
            val scale = barHeightMultipliers[i].coerceAtLeast(0.18f)
            val halfH = (barBaseHeights[i] * 0.5f * scale * u).coerceAtLeast(halfBarW)
            val bx = centerX + barOffsetsX[i] * u
            barRect.set(bx - halfBarW, baseBarCenterY - halfH, bx + halfBarW, baseBarCenterY + halfH)
            canvas.drawRoundRect(barRect, cornerR, cornerR, barPaint)
        }

        val arcCenterY = centerY + 10.75f * u
        for (i in 0 until 3) {
            val a = (arcAlphas[i] * overallAlpha).coerceIn(0f, 1f)
            if (a <= 0.01f) continue
            arcPaint.alpha = (a * 255f).toInt()
            val radius = (arcBaseRadii[i] + arcRadiusOffsetsUnits[i]) * u
            arcRect.set(
                centerX - radius,
                arcCenterY - radius,
                centerX + radius,
                arcCenterY + radius
            )
            // Centered upward (-132 deg to -48 deg = 84 deg sweep)
            canvas.drawArc(arcRect, -132f, 84f, false, arcPaint)
        }
    }
}
