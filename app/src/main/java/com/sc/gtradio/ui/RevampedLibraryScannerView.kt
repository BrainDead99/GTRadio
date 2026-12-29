package com.sc.gtradio.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.sc.gtradio.R
import com.sc.gtradio.media.core.LibraryScanStage
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Animated Frequency-Radar Library Scanner shown when scanning a newly selected root audio
 * folder or running a manual Settings -> Library -> Rescan Library & Themes pass.
 *
 * Renders ONLY ONE clean bottom audio-waveform progress bar (no secondary upper bar),
 * a procedural 60 fps Frequency Radar dial with bouncing 5-bar EQ + 3-arc emblem, and
 * 3 frosted soft-lavender checklist pills that glide in with spring physics and check off
 * sequentially with live [LibraryScanStage] progress telemetry.
 */
class RevampedLibraryScannerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val auroraView: RevampedAuroraBackgroundView
    private val contentColumn: LinearLayout
    private val radarView: FrequencyRadarCanvasView
    private val waveformBar: WaveformProgressBarView

    private val pillContainers = ArrayList<LinearLayout>(3)
    private val pillBadgeCircles = ArrayList<FrameLayout>(3)
    private val pillCheckIcons = ArrayList<ImageView>(3)
    private val pillPendingDots = ArrayList<View>(3)
    private val pillChecked = BooleanArray(3)
    private val pillRevealed = BooleanArray(3)

    private var currentStage: LibraryScanStage = LibraryScanStage.IDLE

    init {
        isClickable = true
        isFocusable = true
        val density = resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density).toInt()

        auroraView = RevampedAuroraBackgroundView(context).apply {
            setAuroraMode(AuroraMode.TOP_AND_BOTTOM)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        addView(auroraView)

        contentColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            setPadding(dp(24f), dp(24f), dp(24f), dp(28f))
        }
        addView(contentColumn)

        // Top flexible spacer
        contentColumn.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 0.7f)
        })

        // Procedural Frequency Radar Dial + Bouncing Emblem
        radarView = FrequencyRadarCanvasView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(228f), dp(228f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        contentColumn.addView(radarView)

        // Heading
        val heading = TextView(context).apply {
            text = context.getString(R.string.scanner_title)
            setTextColor(RevampedBrandPalette.OBSIDIAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(18f)
                bottomMargin = dp(20f)
            }
        }
        contentColumn.addView(heading)

        // 3 Frosted Soft-Lavender Checklist Pills
        val stageLabels = arrayOf(
            context.getString(R.string.scanner_stage_stations),
            context.getString(R.string.scanner_stage_metadata),
            context.getString(R.string.scanner_stage_themes)
        )

        for (i in 0 until 3) {
            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_scanner_stage_pill)
                elevation = dp(4f).toFloat()
                setPadding(dp(20f), dp(14f), dp(16f), dp(14f))
                alpha = 0f
                translationY = dp(18f).toFloat()
                layoutParams = LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(12f)
                }
            }

            val label = TextView(context).apply {
                text = stageLabels[i]
                setTextColor(RevampedBrandPalette.OBSIDIAN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
                layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            }
            pill.addView(label)

            val badgeHolder = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f))
            }

            val pendingDot = View(context).apply {
                setBackgroundResource(R.drawable.bg_scanner_pending_dot)
                layoutParams = LayoutParams(dp(9f), dp(9f), Gravity.CENTER)
            }
            badgeHolder.addView(pendingDot)

            val checkCircle = FrameLayout(context).apply {
                setBackgroundResource(R.drawable.bg_scanner_check_circle)
                layoutParams = LayoutParams(dp(30f), dp(30f), Gravity.CENTER)
                scaleX = 0f
                scaleY = 0f
                alpha = 0f
            }
            val checkIcon = ImageView(context).apply {
                setImageResource(R.drawable.ic_check_white_24)
                layoutParams = LayoutParams(dp(18f), dp(18f), Gravity.CENTER)
            }
            checkCircle.addView(checkIcon)
            badgeHolder.addView(checkCircle)

            pill.addView(badgeHolder)
            contentColumn.addView(pill)

            pillContainers.add(pill)
            pillBadgeCircles.add(checkCircle)
            pillCheckIcons.add(checkIcon)
            pillPendingDots.add(pendingDot)
        }

        // Bottom flexible spacer
        contentColumn.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1.0f)
        })

        // Single clean horizontal glowing audio-waveform progress bar at bottom
        waveformBar = WaveformProgressBarView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(42f)).apply {
                topMargin = dp(12f)
                bottomMargin = dp(12f)
            }
        }
        contentColumn.addView(waveformBar)

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            contentColumn.updatePadding(
                left = dp(24f) + sys.left,
                top = dp(20f) + sys.top,
                right = dp(24f) + sys.right,
                bottom = dp(20f) + sys.bottom
            )
            insets
        }
    }

    fun resetForNewScan() {
        currentStage = LibraryScanStage.IDLE
        val offsetPx = 18f * resources.displayMetrics.density
        for (i in 0 until 3) {
            pillChecked[i] = false
            pillRevealed[i] = false
            pillContainers[i].alpha = 0f
            pillContainers[i].translationY = offsetPx
            pillBadgeCircles[i].apply {
                scaleX = 0f
                scaleY = 0f
                alpha = 0f
            }
            pillPendingDots[i].visibility = View.VISIBLE
            pillPendingDots[i].alpha = 0.6f
        }
        waveformBar.resetProgress()
        setScanStage(LibraryScanStage.SCANNING_STATIONS)
    }

    fun setScanStage(stage: LibraryScanStage) {
        if (stage == currentStage && stage != LibraryScanStage.SCANNING_STATIONS) return
        currentStage = stage

        when (stage) {
            LibraryScanStage.IDLE -> {
                waveformBar.setTargetProgress(0.08f)
            }
            LibraryScanStage.SCANNING_STATIONS -> {
                revealPill(0)
                waveformBar.setTargetProgress(stage.progressFraction)
            }
            LibraryScanStage.SCANNING_METADATA -> {
                revealPill(0)
                checkOffPill(0)
                revealPill(1)
                waveformBar.setTargetProgress(stage.progressFraction)
            }
            LibraryScanStage.SCANNING_THEMES -> {
                revealPill(0)
                checkOffPill(0)
                revealPill(1)
                checkOffPill(1)
                revealPill(2)
                waveformBar.setTargetProgress(stage.progressFraction)
            }
            LibraryScanStage.COMPLETE -> {
                for (i in 0 until 3) {
                    revealPill(i)
                    checkOffPill(i)
                }
                waveformBar.setTargetProgress(1.0f)
            }
        }
    }

    private fun revealPill(index: Int) {
        if (pillRevealed[index]) return
        pillRevealed[index] = true
        val pill = pillContainers[index]
        pill.animate().alpha(1f).setDuration(240L).start()
        SpringAnimation(pill, DynamicAnimation.TRANSLATION_Y, 0f).apply {
            spring.dampingRatio = 0.68f
            spring.stiffness = 260f
            start()
        }
    }

    private fun checkOffPill(index: Int) {
        if (pillChecked[index]) return
        pillChecked[index] = true
        pillPendingDots[index].visibility = View.INVISIBLE
        val badge = pillBadgeCircles[index]
        badge.alpha = 1f
        SpringAnimation(badge, DynamicAnimation.SCALE_X, 1f).apply {
            spring.dampingRatio = 0.48f
            spring.stiffness = 320f
            start()
        }
        SpringAnimation(badge, DynamicAnimation.SCALE_Y, 1f).apply {
            spring.dampingRatio = 0.48f
            spring.stiffness = 320f
            start()
        }
    }

    /**
     * Procedural 60 fps Frequency Radar Dial + Radiating Sonar Pulse Rings + Bouncing Emblem.
     * Performs zero allocations in [onDraw].
     */
    private class FrequencyRadarCanvasView(context: Context) : View(context) {
        private val emblemPainter = EmblemCanvasPainter()
        private val sweepMatrix = Matrix()
        private var sweepShader: SweepGradient? = null

        private val dialRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(85, 124, 58, 237)
        }
        private val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(145, 124, 58, 237)
        }
        private val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(72, 148, 122, 214)
        }
        private val sweepFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val sweepNeedlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(185, 124, 58, 237)
        }
        private val pulseRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val centerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(225, 255, 255, 255)
        }

        private val barMultipliers = floatArrayOf(1f, 1f, 1f, 1f, 1f)
        private val arcAlphas = floatArrayOf(1f, 1f, 1f)
        private val arcRadiusOffsets = floatArrayOf(0f, 0f, 0f)

        private var cx = 0f
        private var cy = 0f
        private var dialRadius = 0f

        private var timeSec = 0f
        private var lastMs = 0L

        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 10_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                if (lastMs == 0L) lastMs = now
                val dt = ((now - lastMs).coerceIn(0L, 64L)) / 1000f
                lastMs = now
                timeSec += dt
                invalidate()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            val density = resources.displayMetrics.density
            cx = w * 0.5f
            cy = h * 0.5f
            dialRadius = min(w, h) * 0.38f

            dialRingPaint.strokeWidth = 1.25f * density
            majorTickPaint.strokeWidth = 1.6f * density
            minorTickPaint.strokeWidth = 1.0f * density
            sweepNeedlePaint.strokeWidth = 2.0f * density
            pulseRingPaint.strokeWidth = 1.8f * density

            val sweep = SweepGradient(
                cx,
                cy,
                intArrayOf(
                    Color.TRANSPARENT,
                    Color.TRANSPARENT,
                    Color.argb(38, 217, 70, 239),
                    Color.argb(92, 124, 58, 237),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.78f, 0.90f, 0.992f, 1f)
            )
            sweepShader = sweep
            sweepFillPaint.shader = sweep

            emblemPainter.configure(cx, cy, dialRadius * 1.18f)
        }

        override fun onDraw(canvas: Canvas) {
            if (dialRadius <= 0f) return

            // 1. Radiating translucent sonar pulse rings
            for (p in 0 until 2) {
                val cycle = ((timeSec * 0.55f + p * 0.5f) % 1f)
                val r = dialRadius * (0.94f + cycle * 0.34f)
                val alpha = ((1f - cycle) * 90f).toInt().coerceIn(0, 90)
                pulseRingPaint.color = if (p == 0) {
                    Color.argb(alpha, 124, 58, 237)
                } else {
                    Color.argb(alpha, 236, 72, 153)
                }
                canvas.drawCircle(cx, cy, r, pulseRingPaint)
            }

            // 2. Soft frosted white inner dial disc
            canvas.drawCircle(cx, cy, dialRadius, centerHaloPaint)

            // 3. Rotating radar sweep sector
            val sweepDeg = (timeSec * 115f) % 360f
            sweepShader?.let { shader ->
                sweepMatrix.setRotate(sweepDeg, cx, cy)
                shader.setLocalMatrix(sweepMatrix)
                canvas.drawCircle(cx, cy, dialRadius, sweepFillPaint)
            }

            // Leading sweep needle
            val rad = (sweepDeg * PI / 180.0).toFloat()
            val innerNeedleR = dialRadius * 0.58f
            canvas.drawLine(
                cx + cos(rad) * innerNeedleR,
                cy + sin(rad) * innerNeedleR,
                cx + cos(rad) * dialRadius,
                cy + sin(rad) * dialRadius,
                sweepNeedlePaint
            )

            // 4. Outer hairline dial ring + 72 crisp radial frequency ticks
            canvas.drawCircle(cx, cy, dialRadius, dialRingPaint)
            val tickCount = 72
            val tickStep = (2.0 * PI / tickCount).toFloat()
            for (i in 0 until tickCount) {
                val a = i * tickStep
                val isMajor = (i % 6 == 0)
                val cosA = cos(a)
                val sinA = sin(a)
                val innerR = dialRadius * (if (isMajor) 0.86f else 0.915f)
                canvas.drawLine(
                    cx + cosA * innerR,
                    cy + sinA * innerR,
                    cx + cosA * dialRadius,
                    cy + sinA * dialRadius,
                    if (isMajor) majorTickPaint else minorTickPaint
                )
            }

            // 5. Gently bouncing 5-bar EQ + rippling 3-arc emblem in center
            for (i in 0 until 5) {
                barMultipliers[i] = 0.86f + 0.24f * sin(timeSec * 5.2f + i * 0.85f)
            }
            for (i in 0 until 3) {
                val wave = 0.5f + 0.5f * sin(timeSec * 3.6f - i * 0.75f)
                arcAlphas[i] = 0.72f + 0.28f * wave
                arcRadiusOffsets[i] = (wave - 0.5f) * 1.4f
            }
            emblemPainter.draw(canvas, barMultipliers, arcAlphas, arcRadiusOffsets, overallAlpha = 1f)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (isShown && !animator.isStarted) {
                lastMs = 0L
                animator.start()
            }
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == VISIBLE && isAttachedToWindow) {
                if (!animator.isStarted) {
                    lastMs = 0L
                    animator.start()
                }
            } else {
                if (animator.isStarted) animator.cancel()
            }
        }

        override fun onDetachedFromWindow() {
            if (animator.isStarted) animator.cancel()
            super.onDetachedFromWindow()
        }
    }

    /**
     * Single glowing horizontal audio-waveform progress bar (`#7C3AED -> #EC4899`).
     * Zero allocations in [onDraw].
     */
    private class WaveformProgressBarView(context: Context) : View(context) {
        private val trackRect = RectF()
        private val fillRect = RectF()

        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(195, 245, 240, 255)
        }
        private val trackBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#E9D5FF")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val waveActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(210, 255, 255, 255)
        }
        private val waveIdlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(72, 124, 58, 237)
        }
        private val percentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.RIGHT
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        // Precomputed organic audio waveform envelope (52 vertical bars)
        private val barEnvelope = FloatArray(52) { idx ->
            val t = idx / 51f
            val base = 0.28f + 0.45f * kotlin.math.abs(sin(t * PI * 4.5 + 0.4)).toFloat()
            val mod = 0.65f + 0.35f * cos(t * PI * 11.0).toFloat()
            (base * mod).coerceIn(0.18f, 0.88f)
        }

        private var displayedProgress = 0.08f
        private var targetProgress = 0.25f
        private var timeSec = 0f
        private var lastMs = 0L

        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 10_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                val now = SystemClock.uptimeMillis()
                if (lastMs == 0L) lastMs = now
                val dt = ((now - lastMs).coerceIn(0L, 64L)) / 1000f
                lastMs = now
                timeSec += dt
                val lerp = (dt * 4.5f).coerceIn(0f, 1f)
                displayedProgress += (targetProgress - displayedProgress) * lerp
                invalidate()
            }
        }

        fun resetProgress() {
            displayedProgress = 0.08f
            targetProgress = 0.25f
            invalidate()
        }

        fun setTargetProgress(progress: Float) {
            targetProgress = progress.coerceIn(0.05f, 1f)
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w <= 0 || h <= 0) return
            val density = resources.displayMetrics.density
            val inset = 1.5f * density
            trackRect.set(inset, inset, w - inset, h - inset)
            trackBorderPaint.strokeWidth = 1.2f * density
            waveActivePaint.strokeWidth = 2.0f * density
            waveIdlePaint.strokeWidth = 1.8f * density
            percentPaint.textSize = 13f * density

            fillPaint.shader = LinearGradient(
                0f,
                0f,
                w.toFloat(),
                0f,
                intArrayOf(
                    RevampedBrandPalette.VIOLET,
                    RevampedBrandPalette.MAGENTA,
                    RevampedBrandPalette.PINK
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        override fun onDraw(canvas: Canvas) {
            if (trackRect.width() <= 0f || trackRect.height() <= 0f) return
            val radius = trackRect.height() * 0.5f

            // Background frosted track pill
            canvas.drawRoundRect(trackRect, radius, radius, trackPaint)
            canvas.drawRoundRect(trackRect, radius, radius, trackBorderPaint)

            // Gradient progress fill pill
            val fillWidth = (trackRect.width() * displayedProgress).coerceAtLeast(trackRect.height())
            fillRect.set(
                trackRect.left,
                trackRect.top,
                (trackRect.left + fillWidth).coerceAtMost(trackRect.right),
                trackRect.bottom
            )
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)

            // Animated audio waveform bars inside the pill
            val padX = radius * 0.68f
            val innerLeft = trackRect.left + padX
            val innerRight = trackRect.right - padX
            val innerWidth = (innerRight - innerLeft).coerceAtLeast(1f)
            val centerY = trackRect.centerY()
            val maxHalfH = trackRect.height() * 0.30f
            val showCompleteLabel = displayedProgress >= 0.985f
            val waveformEnd = if (showCompleteLabel) innerRight - 46f * resources.displayMetrics.density else innerRight
            val barCount = barEnvelope.size
            val step = innerWidth / (barCount - 1).coerceAtLeast(1)

            for (i in 0 until barCount) {
                val x = innerLeft + i * step
                if (x > waveformEnd) break
                val isFilled = x <= fillRect.right - 2f
                val pulse = if (showCompleteLabel) {
                    0.22f
                } else {
                    val waveMod = 0.72f + 0.28f * sin(timeSec * 6.5f - i * 0.35f)
                    barEnvelope[i] * waveMod
                }
                val halfH = (maxHalfH * pulse).coerceAtLeast(2.2f)
                canvas.drawLine(
                    x,
                    centerY - halfH,
                    x,
                    centerY + halfH,
                    if (isFilled) waveActivePaint else waveIdlePaint
                )
            }

            if (showCompleteLabel) {
                val textY = centerY - (percentPaint.descent() + percentPaint.ascent()) * 0.5f
                canvas.drawText("100%", trackRect.right - padX * 0.85f, textY, percentPaint)
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (isShown && !animator.isStarted) {
                lastMs = 0L
                animator.start()
            }
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            if (visibility == VISIBLE && isAttachedToWindow) {
                if (!animator.isStarted) {
                    lastMs = 0L
                    animator.start()
                }
            } else {
                if (animator.isStarted) animator.cancel()
            }
        }

        override fun onDetachedFromWindow() {
            if (animator.isStarted) animator.cancel()
            super.onDetachedFromWindow()
        }
    }
}
