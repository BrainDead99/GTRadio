package com.sc.gtradio.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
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
import com.sc.gtradio.R
import com.sc.gtradio.media.core.LibraryScanStage
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Animated Library Scanner shown when scanning a newly selected root audio folder or running
 * a manual Settings -> Rescan Library & Themes pass.
 *
 * Features:
 * - Continuous 60 fps procedural Canvas looping animation of the full `GTRadio REVAMPED` logo
 *   (5 EQ bars pulsing smoothly + 3 broadcast signal arcs rippling outward above the steady wordmark)
 * - All 3 frosted soft-lavender checklist pills visible upfront (active pulsing pill + dimmed
 *   pending pills + green-checked completed pills with live status copy)
 * - Single glowing bottom audio-waveform progress bar
 */
class RevampedLibraryScannerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val auroraView: RevampedAuroraBackgroundView
    private val contentColumn: LinearLayout
    private val animatedLogoView: AnimatedLogoLoopView
    private val waveformBar: WaveformProgressBarView

    private val pillContainers = ArrayList<LinearLayout>(3)
    private val pillStatusTexts = ArrayList<TextView>(3)
    private val pillBadgeCircles = ArrayList<FrameLayout>(3)
    private val pillPendingDots = ArrayList<View>(3)
    private val pillChecked = BooleanArray(3)

    private var activeDotAnimator: ValueAnimator? = null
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

        // Continuous 60 fps Animated GTRadio REVAMPED Logo Loop (replaces radar & static emblem)
        animatedLogoView = AnimatedLogoLoopView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(196f)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        contentColumn.addView(animatedLogoView)

        // Heading
        val heading = TextView(context).apply {
            text = context.getString(R.string.scanner_title)
            setTextColor(RevampedBrandPalette.OBSIDIAN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10f)
                bottomMargin = dp(20f)
            }
        }
        contentColumn.addView(heading)

        // All 3 Frosted Soft-Lavender Checklist Pills visible upfront
        val stageLabels = arrayOf(
            context.getString(R.string.scanner_stage_stations),
            context.getString(R.string.scanner_stage_metadata),
            context.getString(R.string.scanner_stage_themes)
        )
        val initialSubtitles = arrayOf(
            "Waiting to scan...",
            "Waiting to index...",
            "Waiting to load..."
        )

        for (i in 0 until 3) {
            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_scanner_stage_pill)
                elevation = dp(3f).toFloat()
                setPadding(dp(18f), dp(13f), dp(16f), dp(13f))
                alpha = 0.58f
                layoutParams = LinearLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(11f)
                }
            }

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            }

            val label = TextView(context).apply {
                text = stageLabels[i]
                setTextColor(RevampedBrandPalette.OBSIDIAN)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            }
            textCol.addView(label)

            val statusTv = TextView(context).apply {
                text = initialSubtitles[i]
                setTextColor(Color.parseColor("#6B7280"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT,
                    LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(2f)
                }
            }
            textCol.addView(statusTv)
            pill.addView(textCol)

            val badgeHolder = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(30f), dp(30f))
            }

            val pendingDot = View(context).apply {
                setBackgroundResource(R.drawable.bg_scanner_pending_dot)
                layoutParams = LayoutParams(dp(10f), dp(10f), Gravity.CENTER)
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
            pillStatusTexts.add(statusTv)
            pillBadgeCircles.add(checkCircle)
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
        stopActiveDotPulse()
        for (i in 0 until 3) {
            pillChecked[i] = false
            pillContainers[i].alpha = 0.58f
            pillContainers[i].setBackgroundResource(R.drawable.bg_scanner_stage_pill)
            pillBadgeCircles[i].apply {
                scaleX = 0f
                scaleY = 0f
                alpha = 0f
            }
            pillPendingDots[i].visibility = View.VISIBLE
            pillPendingDots[i].scaleX = 1f
            pillPendingDots[i].scaleY = 1f
            pillPendingDots[i].alpha = 0.45f
        }
        pillStatusTexts[0].text = "Discovering series folders..."
        pillStatusTexts[1].text = "Queued"
        pillStatusTexts[2].text = "Queued"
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
                markActive(0, "Discovering stations & audio archives...")
                markPending(1, "Queued")
                markPending(2, "Queued")
                waveformBar.setTargetProgress(stage.progressFraction)
            }
            LibraryScanStage.SCANNING_METADATA -> {
                checkOffPill(0, "Stations discovered")
                markActive(1, "Indexing tracklists, shows & schedules...")
                markPending(2, "Queued")
                waveformBar.setTargetProgress(stage.progressFraction)
            }
            LibraryScanStage.SCANNING_THEMES -> {
                checkOffPill(0, "Stations discovered")
                checkOffPill(1, "Tracklists & metadata ready")
                markActive(2, "Matching series themes & icons...")
                waveformBar.setTargetProgress(stage.progressFraction)
            }
            LibraryScanStage.COMPLETE -> {
                stopActiveDotPulse()
                checkOffPill(0, "Stations discovered")
                checkOffPill(1, "Tracklists & metadata ready")
                checkOffPill(2, "Themes & icons ready")
                waveformBar.setTargetProgress(1.0f)
            }
        }
    }

    private fun markPending(index: Int, statusText: String) {
        if (pillChecked[index]) return
        pillContainers[index].animate().alpha(0.58f).setDuration(180L).start()
        pillContainers[index].setBackgroundResource(R.drawable.bg_scanner_stage_pill)
        pillStatusTexts[index].text = statusText
        pillStatusTexts[index].setTextColor(Color.parseColor("#6B7280"))
        pillPendingDots[index].visibility = View.VISIBLE
        pillPendingDots[index].alpha = 0.45f
    }

    private fun markActive(index: Int, statusText: String) {
        if (pillChecked[index]) return
        pillContainers[index].animate().alpha(1f).setDuration(180L).start()
        pillContainers[index].setBackgroundResource(R.drawable.bg_revamped_card_active)
        pillStatusTexts[index].text = statusText
        pillStatusTexts[index].setTextColor(Color.parseColor("#7C3AED"))
        val dot = pillPendingDots[index]
        dot.visibility = View.VISIBLE
        stopActiveDotPulse()
        activeDotAnimator = ValueAnimator.ofFloat(0.65f, 1.35f).apply {
            duration = 650L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val s = anim.animatedValue as Float
                dot.scaleX = s
                dot.scaleY = s
                dot.alpha = (0.55f + (s - 0.65f) * 0.65f).coerceIn(0.45f, 1f)
            }
            start()
        }
    }

    private fun checkOffPill(index: Int, doneText: String) {
        pillContainers[index].animate().alpha(1f).setDuration(180L).start()
        pillContainers[index].setBackgroundResource(R.drawable.bg_scanner_stage_pill)
        pillStatusTexts[index].text = doneText
        pillStatusTexts[index].setTextColor(Color.parseColor("#16A34A"))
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

    private fun stopActiveDotPulse() {
        activeDotAnimator?.cancel()
        activeDotAnimator = null
    }

    override fun onDetachedFromWindow() {
        stopActiveDotPulse()
        super.onDetachedFromWindow()
    }

    /**
     * Continuous 60 fps procedural Canvas looping animation of the full `GTRadio REVAMPED` logo:
     * 5 EQ bars pulsing smoothly in a continuous wave + 3 broadcast signal arcs rippling outward
     * continuously above the steady `GTRadio / REVAMPED` wordmark. Zero allocations in [onDraw].
     */
    private class AnimatedLogoLoopView(context: Context) : View(context) {
        private val emblemPainter = EmblemCanvasPainter()
        private val brandTitle = context.getString(R.string.revamped_brand_title)
        private val brandSubtitle = context.getString(R.string.revamped_brand_subtitle)

        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = RevampedBrandPalette.VIOLET
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        private val subtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = RevampedBrandPalette.PINK
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.28f
        }

        private val barMultipliers = floatArrayOf(1f, 1f, 1f, 1f, 1f)
        private val arcAlphas = floatArrayOf(1f, 1f, 1f)
        private val arcRadiusOffsets = floatArrayOf(0f, 0f, 0f)

        private var cx = 0f
        private var titleBaselineY = 0f
        private var subtitleBaselineY = 0f
        private var timeSec = 0f
        private var lastMs = 0L

        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 12_000L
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
            val emblemSize = min(w * 0.34f, h * 0.56f).coerceAtLeast(88f * density)
            val emblemCy = h * 0.33f
            emblemPainter.configure(cx, emblemCy, emblemSize)

            titlePaint.textSize = (min(w * 0.095f, 34f * density)).coerceAtLeast(26f * density)
            subtitlePaint.textSize = (titlePaint.textSize * 0.34f).coerceAtLeast(11.5f * density)
            titleBaselineY = emblemCy + emblemSize * 0.58f + titlePaint.textSize * 0.68f
            subtitleBaselineY = titleBaselineY + subtitlePaint.textSize * 1.62f
        }

        override fun onDraw(canvas: Canvas) {
            // Smooth continuous traveling EQ bar wave
            for (i in 0 until 5) {
                barMultipliers[i] = 0.78f + 0.30f * sin(timeSec * 5.6f - i * 0.85f)
            }
            // Smooth outward-rippling 3 broadcast arcs
            for (i in 0 until 3) {
                val wave = 0.5f + 0.5f * sin(timeSec * 4.2f - i * 0.95f)
                arcAlphas[i] = 0.42f + 0.58f * wave
                arcRadiusOffsets[i] = (wave - 0.5f) * 2.2f
            }
            emblemPainter.draw(canvas, barMultipliers, arcAlphas, arcRadiusOffsets, overallAlpha = 1f)
            canvas.drawText(brandTitle, cx, titleBaselineY, titlePaint)
            canvas.drawText(brandSubtitle, cx, subtitleBaselineY, subtitlePaint)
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

            canvas.drawRoundRect(trackRect, radius, radius, trackPaint)
            canvas.drawRoundRect(trackRect, radius, radius, trackBorderPaint)

            val fillWidth = (trackRect.width() * displayedProgress).coerceAtLeast(trackRect.height())
            fillRect.set(
                trackRect.left,
                trackRect.top,
                (trackRect.left + fillWidth).coerceAtMost(trackRect.right),
                trackRect.bottom
            )
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)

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
