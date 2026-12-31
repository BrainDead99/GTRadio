package com.sc.gtradio.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.materialswitch.MaterialSwitch
import com.sc.gtradio.R
import com.sc.gtradio.media.core.AuroraEdge
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Zero-allocation procedural brand drawing helpers shared across the Revamped Splash,
 * First-Install Welcome, Continuous Logo Scanner, Hub, Detail, Settings, and Expanded Player.
 *
 * All [Paint], [RectF], [Matrix], [Path], and [Shader] instances are pre-allocated and
 * rebuilt only when viewport bounds change in [configure].
 */
internal object RevampedBrandPalette {
    val PEARL_TOP = Color.parseColor("#FFFFFF")
    val WHISPER_LAVENDER = Color.parseColor("#F8F5FF")
    val VIOLET = Color.parseColor("#7C3AED")
    val AURORA_VIOLET = Color.parseColor("#8B5CF6")
    val MAGENTA = Color.parseColor("#D946EF")
    val PINK = Color.parseColor("#EC4899")
    val SKY_CYAN = Color.parseColor("#38BDF8")
    val CORAL_ROSE = Color.parseColor("#FB7185")
    val OBSIDIAN = Color.parseColor("#0F0D1A")

    private val switchTrackTint: ColorStateList by lazy {
        ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked, -android.R.attr.state_enabled),
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_enabled),
                intArrayOf()
            ),
            intArrayOf(
                Color.parseColor("#C4B5FD"),
                Color.parseColor("#8B5CF6"),
                Color.parseColor("#F3EEFF"),
                Color.parseColor("#E8E1F5")
            )
        )
    }

    private val switchThumbTint: ColorStateList by lazy {
        ColorStateList(
            arrayOf(
                intArrayOf(-android.R.attr.state_enabled),
                intArrayOf()
            ),
            intArrayOf(
                Color.parseColor("#FAFAFF"),
                Color.parseColor("#FFFFFF")
            )
        )
    }

    private val switchTrackDecorationTint: ColorStateList by lazy {
        ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf(-android.R.attr.state_enabled),
                intArrayOf()
            ),
            intArrayOf(
                Color.TRANSPARENT,
                Color.parseColor("#E2D9F3"),
                Color.parseColor("#D4C8EC")
            )
        )
    }

    /**
     * Wraps [context] in the dedicated Material 3 Light Pearl-Aurora theme so Revamped views,
     * [MaterialSwitch] widgets, and bottom sheets always resolve Material 3 Light attributes even
     * when the device is in Dark Mode or hosted inside a non-Material3 activity theme.
     */
    fun wrapMaterial3LightContext(context: Context): Context =
        ContextThemeWrapper(context, R.style.Theme_GTRadio_Revamped_Light)

    /**
     * Creates a Material 3 Light [BottomSheetDialog] guaranteed to resolve all Material 3 surface,
     * shape, and elevation attributes on Android 16 regardless of the host activity theme.
     */
    fun createRevampedBottomSheetDialog(context: Context): BottomSheetDialog =
        BottomSheetDialog(
            wrapMaterial3LightContext(context),
            R.style.Theme_GTRadio_Revamped_BottomSheetDialog
        )

    /**
     * Explicitly styles a [MaterialSwitch] for the Pearl-Aurora theme (Aurora violet active track,
     * crisp white thumb, soft frosted lavender inactive track with subtle outline) and guards
     * against Android 16 SwitchCompat.makeLayout() null CharSequence crashes and missing drawables.
     */
    fun styleRevampedSwitch(sw: MaterialSwitch) {
        val density = sw.resources.displayMetrics.density
        sw.visibility = View.VISIBLE
        sw.text = ""
        sw.textOn = ""
        sw.textOff = ""
        sw.showText = false
        if (sw.trackDrawable == null) {
            sw.trackDrawable = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * density
                setSize((52f * density).roundToInt(), (32f * density).roundToInt())
                setColor(Color.WHITE)
            }
        }
        if (sw.thumbDrawable == null) {
            sw.thumbDrawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                val size = (24f * density).roundToInt()
                setSize(size, size)
                setColor(Color.WHITE)
            }
        }
        sw.trackTintList = switchTrackTint
        sw.thumbTintList = switchThumbTint
        sw.trackDecorationTintList = switchTrackDecorationTint
    }
}

internal enum class AuroraMode {
    TOP_AND_BOTTOM,
    TOP_ONLY,
    AMBIENT_OCCASIONAL,
    AMBIENT_CONTINUOUS
}

/**
 * Draws a Pearl-White -> Whisper-Lavender canvas with softly diffused drifting
 * [RadialGradient] aurora blobs and silky wave contours along the top (and optionally bottom)
 * edges, or calm pearl-white with occasional randomized top/bottom blurry aurora pulses.
 * Performs ZERO allocations in [draw] / [drawOccasionalPulse].
 */
internal class AuroraBackdropPainter(private val mode: AuroraMode) {

    private data class BlobSpec(
        val edge: AuroraEdge,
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
        val isAmbient = (mode == AuroraMode.AMBIENT_OCCASIONAL || mode == AuroraMode.AMBIENT_CONTINUOUS)
        val alphaScale = when (mode) {
            AuroraMode.AMBIENT_CONTINUOUS -> 0.44f
            AuroraMode.AMBIENT_OCCASIONAL -> 0.56f
            else -> 1.0f
        }
        fun scaled(a: Int, r: Int, g: Int, b: Int): Int =
            Color.argb((a * alphaScale).toInt().coerceIn(0, 255), r, g, b)

        // Top-left violet-magenta anchor
        add(
            BlobSpec(
                edge = AuroraEdge.TOP,
                anchorXFrac = 0.08f,
                anchorYFrac = 0.02f,
                radiusFrac = 0.78f,
                driftXFrac = 0.055f,
                driftYFrac = 0.03f,
                freqX = 0.55f,
                freqY = 0.42f,
                phaseOffset = 0.0f,
                centerColor = scaled(215, 124, 58, 237),   // #7C3AED
                midColor = scaled(125, 217, 70, 239)       // #D946EF
            )
        )
        // Top-center-left coral-rose warm glow
        add(
            BlobSpec(
                edge = AuroraEdge.TOP,
                anchorXFrac = 0.24f,
                anchorYFrac = 0.12f,
                radiusFrac = 0.58f,
                driftXFrac = 0.06f,
                driftYFrac = 0.03f,
                freqX = 0.48f,
                freqY = 0.62f,
                phaseOffset = 1.4f,
                centerColor = scaled(165, 251, 113, 133),  // #FB7185
                midColor = scaled(76, 236, 72, 153)        // #EC4899
            )
        )
        // Top-right sky-cyan silky wash
        add(
            BlobSpec(
                edge = AuroraEdge.TOP,
                anchorXFrac = 0.90f,
                anchorYFrac = 0.04f,
                radiusFrac = 0.76f,
                driftXFrac = 0.055f,
                driftYFrac = 0.03f,
                freqX = 0.44f,
                freqY = 0.58f,
                phaseOffset = 2.6f,
                centerColor = scaled(195, 56, 189, 248),   // #38BDF8
                midColor = scaled(85, 129, 140, 248)
            )
        )
        if (mode == AuroraMode.TOP_AND_BOTTOM ||
            mode == AuroraMode.AMBIENT_OCCASIONAL ||
            mode == AuroraMode.AMBIENT_CONTINUOUS
        ) {
            // Bottom-left violet-magenta wave
            add(
                BlobSpec(
                    edge = AuroraEdge.BOTTOM,
                    anchorXFrac = 0.12f,
                    anchorYFrac = 0.98f,
                    radiusFrac = 0.78f,
                    driftXFrac = 0.055f,
                    driftYFrac = 0.03f,
                    freqX = 0.50f,
                    freqY = 0.38f,
                    phaseOffset = 3.7f,
                    centerColor = scaled(210, 124, 58, 237),
                    midColor = scaled(115, 217, 70, 239)
                )
            )
            // Bottom-center-right magenta-pink glow
            add(
                BlobSpec(
                    edge = AuroraEdge.BOTTOM,
                    anchorXFrac = 0.62f,
                    anchorYFrac = 0.96f,
                    radiusFrac = 0.60f,
                    driftXFrac = 0.05f,
                    driftYFrac = 0.025f,
                    freqX = 0.46f,
                    freqY = 0.56f,
                    phaseOffset = 4.4f,
                    centerColor = scaled(175, 236, 72, 153),
                    midColor = scaled(82, 251, 113, 133)
                )
            )
            // Bottom-right coral-pink + cyan aurora
            add(
                BlobSpec(
                    edge = AuroraEdge.BOTTOM,
                    anchorXFrac = 0.90f,
                    anchorYFrac = 0.95f,
                    radiusFrac = 0.76f,
                    driftXFrac = 0.05f,
                    driftYFrac = 0.03f,
                    freqX = 0.42f,
                    freqY = 0.52f,
                    phaseOffset = 5.1f,
                    centerColor = scaled(188, 56, 189, 248),
                    midColor = scaled(95, 251, 113, 133)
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
                floatArrayOf(0f, 0.48f, 1f),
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
                Color.argb(54, 124, 58, 237),
                Color.argb(38, 236, 72, 153),
                Color.argb(46, 56, 189, 248)
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )

        if (mode == AuroraMode.TOP_AND_BOTTOM ||
            mode == AuroraMode.AMBIENT_OCCASIONAL ||
            mode == AuroraMode.AMBIENT_CONTINUOUS
        ) {
            wavePaintBottom.shader = LinearGradient(
                0f,
                viewHeight * 0.74f,
                viewWidth,
                viewHeight,
                intArrayOf(
                    Color.argb(50, 124, 58, 237),
                    Color.argb(36, 56, 189, 248),
                    Color.argb(46, 251, 113, 133)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    fun drawCalmCanvas(canvas: Canvas) {
        if (viewWidth <= 0f || viewHeight <= 0f) return
        canvas.drawRect(0f, 0f, viewWidth, viewHeight, bgPaint)
    }

    fun drawContinuousAmbient(
        canvas: Canvas,
        timeSeconds: Float,
        intensityMultiplier: Float
    ) {
        if (viewWidth <= 0f || viewHeight <= 0f) return
        canvas.drawRect(0f, 0f, viewWidth, viewHeight, bgPaint)

        // Slow organic ~18s top / ~20s bottom out-of-phase pastel breathing so the aurora stays softly alive
        val topBreath = 0.84f + 0.16f * sin(timeSeconds * (2f * PI.toFloat() / 18.0f))
        val bottomBreath = 0.82f + 0.18f * sin(timeSeconds * (2f * PI.toFloat() / 20.0f) + 2.15f)
        val slowT = timeSeconds * 0.42f
        val mult = intensityMultiplier.coerceIn(0.65f, 1.55f)

        for (i in blobSpecs.indices) {
            val spec = blobSpecs[i]
            val shader = blobShaders[i] ?: continue
            val cx = viewWidth * (spec.anchorXFrac + spec.driftXFrac * 1.15f * sin(slowT * spec.freqX + spec.phaseOffset))
            val cy = viewHeight * (spec.anchorYFrac + spec.driftYFrac * 1.15f * cos(slowT * spec.freqY + spec.phaseOffset))
            shaderMatrix.setTranslate(cx, cy)
            shader.setLocalMatrix(shaderMatrix)
            val edgeBreath = if (spec.edge == AuroraEdge.TOP) topBreath else bottomBreath
            val paint = blobPaints[i]
            paint.alpha = (edgeBreath * mult * 255f).toInt().coerceIn(0, 255)
            canvas.drawRect(0f, 0f, viewWidth, viewHeight, paint)
        }

        // Delicate breathing silk wash along top and bottom borders
        val topWaveY = viewHeight * 0.145f
        val botWaveY = viewHeight * 0.865f
        val waveAmp = viewHeight * 0.032f
        val drift1 = sin(slowT * 0.65f) * viewHeight * 0.012f
        val drift2 = cos(slowT * 0.55f) * viewHeight * 0.012f

        wavePathTop.reset()
        wavePathTop.moveTo(0f, 0f)
        wavePathTop.lineTo(0f, topWaveY + drift1)
        wavePathTop.cubicTo(
            viewWidth * 0.30f, topWaveY + waveAmp + drift2,
            viewWidth * 0.64f, topWaveY - waveAmp * 1.05f - drift1,
            viewWidth, topWaveY + waveAmp * 0.3f + drift2
        )
        wavePathTop.lineTo(viewWidth, 0f)
        wavePathTop.close()
        wavePaintTop.alpha = (topBreath * mult * 145f).toInt().coerceIn(0, 220)
        canvas.drawPath(wavePathTop, wavePaintTop)

        wavePathBottom.reset()
        wavePathBottom.moveTo(0f, viewHeight)
        wavePathBottom.lineTo(0f, botWaveY - drift2)
        wavePathBottom.cubicTo(
            viewWidth * 0.34f, botWaveY - waveAmp * 0.95f + drift1,
            viewWidth * 0.68f, botWaveY + waveAmp * 1.05f - drift2,
            viewWidth, botWaveY - waveAmp * 0.25f + drift1
        )
        wavePathBottom.lineTo(viewWidth, viewHeight)
        wavePathBottom.close()
        wavePaintBottom.alpha = (bottomBreath * mult * 140f).toInt().coerceIn(0, 215)
        canvas.drawPath(wavePathBottom, wavePaintBottom)
    }

    fun drawOccasionalPulse(canvas: Canvas, activeEdge: AuroraEdge, pulseAlpha: Float, timeSeconds: Float) {
        if (viewWidth <= 0f || viewHeight <= 0f) return
        canvas.drawRect(0f, 0f, viewWidth, viewHeight, bgPaint)
        val clamped = pulseAlpha.coerceIn(0f, 1f)
        if (clamped <= 0.002f) return
        val paintAlpha = (clamped * 255f).toInt().coerceIn(0, 255)

        for (i in blobSpecs.indices) {
            val spec = blobSpecs[i]
            if (spec.edge != activeEdge) continue
            val shader = blobShaders[i] ?: continue
            val cx = viewWidth * (spec.anchorXFrac + spec.driftXFrac * sin(timeSeconds * spec.freqX + spec.phaseOffset))
            val cy = viewHeight * (spec.anchorYFrac + spec.driftYFrac * cos(timeSeconds * spec.freqY + spec.phaseOffset))
            shaderMatrix.setTranslate(cx, cy)
            shader.setLocalMatrix(shaderMatrix)
            val paint = blobPaints[i]
            paint.alpha = paintAlpha
            canvas.drawRect(0f, 0f, viewWidth, viewHeight, paint)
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
            blobPaints[i].alpha = 255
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
 * Draws the bold 5-bar EQ + 3-arc GTRadio Revamped emblem matching
 * `gtradio_revamped_logo_transparent_alpha.png` using a single shared
 * `#6D28D9 -> #D946EF -> #EC4899` [LinearGradient] and zero per-frame allocations.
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

    // Proportions matching gtradio_revamped_logo_transparent_alpha.png (unit space normalized around 56u span)
    private val barOffsetsX = floatArrayOf(-16.0f, -8.0f, 0f, 8.0f, 16.0f)
    private val barBaseHeights = floatArrayOf(13.5f, 23.0f, 33.0f, 23.0f, 13.5f)
    private val arcBaseRadii = floatArrayOf(22.0f, 29.5f, 37.0f)

    private var centerX = 0f
    private var centerY = 0f
    private var unitScale = 1f

    fun configure(cx: Float, cy: Float, emblemSizePx: Float) {
        centerX = cx
        centerY = cy
        unitScale = (emblemSizePx / 56f).coerceAtLeast(0.5f)

        val gradLeft = cx - 26f * unitScale
        val gradRight = cx + 26f * unitScale
        val grad = LinearGradient(
            gradLeft,
            cy,
            gradRight,
            cy,
            intArrayOf(
                Color.parseColor("#6D28D9"),
                RevampedBrandPalette.MAGENTA,
                RevampedBrandPalette.PINK
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
        barPaint.shader = grad
        arcPaint.shader = grad
        arcPaint.strokeWidth = 4.4f * unitScale
    }

    fun draw(
        canvas: Canvas,
        barHeightMultipliers: FloatArray,
        arcAlphas: FloatArray,
        arcRadiusOffsetsUnits: FloatArray,
        overallAlpha: Float = 1f
    ) {
        val u = unitScale
        val baseBarCenterY = centerY + 10.5f * u
        val halfBarW = 2.55f * u
        val cornerR = halfBarW

        barPaint.alpha = (overallAlpha.coerceIn(0f, 1f) * 255f).toInt()
        for (i in 0 until 5) {
            val scale = barHeightMultipliers[i].coerceAtLeast(0.18f)
            val halfH = (barBaseHeights[i] * 0.5f * scale * u).coerceAtLeast(halfBarW)
            val bx = centerX + barOffsetsX[i] * u
            barRect.set(bx - halfBarW, baseBarCenterY - halfH, bx + halfBarW, baseBarCenterY + halfH)
            canvas.drawRoundRect(barRect, cornerR, cornerR, barPaint)
        }

        val arcCenterY = centerY + 10.5f * u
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
