package com.sc.gtradio.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import com.sc.gtradio.R
import kotlin.math.min

/**
 * Stage 2 Animated Launch Splash (Pearl-White + Aurora Light).
 *
 * Procedurally renders the drifting aurora mesh, 5 spring-animated EQ bars, 3 rippling
 * broadcast arcs, and the rising `GTRadio / REVAMPED` wordmark via 60 fps Android [Canvas]
 * + AndroidX [SpringAnimation] with zero per-frame allocations and zero video/Lottie bloat.
 */
class RevampedSplashView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val auroraPainter = AuroraBackdropPainter(AuroraMode.TOP_AND_BOTTOM)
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

    private val barMultipliers = floatArrayOf(0.45f, 0.45f, 0.45f, 0.45f, 0.45f)
    private val arcAlphas = floatArrayOf(0f, 0f, 0f)
    private val arcRadiusOffsets = floatArrayOf(-5.5f, -5.5f, -5.5f)

    private var wordmarkAlpha = 0f
    private var wordmarkOffsetDp = 18f

    private var centerX = 0f
    private var emblemCenterY = 0f
    private var titleBaselineY = 0f
    private var subtitleBaselineY = 0f

    private var animTimeSeconds = 0f
    private var lastFrameMs = 0L
    private var hasStarted = false
    private var isDismissing = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeSprings = ArrayList<SpringAnimation>(12)
    private val scheduledRunnables = ArrayList<Runnable>(10)

    private val frameTicker = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 12_000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = SystemClock.uptimeMillis()
            if (lastFrameMs == 0L) lastFrameMs = now
            val dt = ((now - lastFrameMs).coerceIn(0L, 64L)) / 1000f
            lastFrameMs = now
            animTimeSeconds += dt
            invalidate()
        }
    }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        auroraPainter.configure(w, h)

        val density = resources.displayMetrics.density
        centerX = w * 0.5f
        val emblemSize = min(w * 0.38f, 152f * density)
        emblemCenterY = h * 0.455f
        emblemPainter.configure(centerX, emblemCenterY, emblemSize)

        titlePaint.textSize = (min(w * 0.105f, 44f * density)).coerceAtLeast(30f * density)
        subtitlePaint.textSize = (titlePaint.textSize * 0.34f).coerceAtLeast(12.5f * density)

        titleBaselineY = emblemCenterY + emblemSize * 0.56f + titlePaint.textSize * 0.72f
        subtitleBaselineY = titleBaselineY + subtitlePaint.textSize * 1.65f
    }

    override fun onDraw(canvas: Canvas) {
        auroraPainter.draw(canvas, animTimeSeconds)
        emblemPainter.draw(canvas, barMultipliers, arcAlphas, arcRadiusOffsets, overallAlpha = 1f)

        if (wordmarkAlpha > 0.01f) {
            val density = resources.displayMetrics.density
            val yOffsetPx = wordmarkOffsetDp * density
            val alphaInt = (wordmarkAlpha.coerceIn(0f, 1f) * 255f).toInt()
            titlePaint.alpha = alphaInt
            subtitlePaint.alpha = alphaInt
            canvas.drawText(brandTitle, centerX, titleBaselineY + yOffsetPx, titlePaint)
            canvas.drawText(brandSubtitle, centerX, subtitleBaselineY + yOffsetPx, subtitlePaint)
        }
    }

    /**
     * Runs the relaxed ~2.25 s staggered spring EQ bloom -> rippling arcs -> rising
     * `GTRadio / REVAMPED` wordmark -> calm hold choreography before signaling completion.
     */
    fun startChoreography(onChoreographyFinished: () -> Unit) {
        if (hasStarted) return
        hasStarted = true
        lastFrameMs = 0L
        frameTicker.start()

        // Phase 1 (0..680ms): 5 EQ bars bloom in gentle staggered spring rhythm
        val barStaggerMs = longArrayOf(0L, 95L, 190L, 285L, 380L)
        val barLaunchVelocities = floatArrayOf(4.2f, 5.0f, 5.8f, 5.0f, 4.2f)
        for (i in 0 until 5) {
            scheduleAt(barStaggerMs[i]) {
                val holder = FloatValueHolder(0.32f)
                val spring = SpringAnimation(holder).apply {
                    spring = SpringForce(1.0f).apply {
                        dampingRatio = 0.52f
                        stiffness = 175f
                    }
                    setStartVelocity(barLaunchVelocities[i])
                    minimumVisibleChange = 0.005f
                    addUpdateListener { _, value, _ ->
                        barMultipliers[i] = value
                    }
                }
                activeSprings.add(spring)
                spring.start()
            }
        }

        // Phase 2 (540..1080ms): 3 radio broadcast arcs ripple outward sequentially (~135ms stagger)
        val arcStaggerMs = longArrayOf(540L, 675L, 810L)
        for (i in 0 until 3) {
            scheduleAt(arcStaggerMs[i]) {
                val alphaHolder = FloatValueHolder(0f)
                val alphaSpring = SpringAnimation(alphaHolder).apply {
                    spring = SpringForce(1f).apply {
                        dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                        stiffness = 160f
                    }
                    minimumVisibleChange = 0.01f
                    addUpdateListener { _, value, _ ->
                        arcAlphas[i] = value.coerceIn(0f, 1f)
                    }
                }
                val radiusHolder = FloatValueHolder(-5.2f)
                val radiusSpring = SpringAnimation(radiusHolder).apply {
                    spring = SpringForce(0f).apply {
                        dampingRatio = 0.62f
                        stiffness = 165f
                    }
                    setStartVelocity(16f)
                    minimumVisibleChange = 0.05f
                    addUpdateListener { _, value, _ ->
                        arcRadiusOffsets[i] = value
                    }
                }
                activeSprings.add(alphaSpring)
                activeSprings.add(radiusSpring)
                alphaSpring.start()
                radiusSpring.start()
            }
        }

        // Phase 3 (960..1680ms): GTRadio + REVAMPED glide upward and settle clearly below the emblem
        scheduleAt(960L) {
            val offsetHolder = FloatValueHolder(18f)
            val offsetSpring = SpringAnimation(offsetHolder).apply {
                spring = SpringForce(0f).apply {
                    dampingRatio = 0.78f
                    stiffness = 145f
                }
                minimumVisibleChange = 0.1f
                addUpdateListener { _, value, _ ->
                    wordmarkOffsetDp = value
                }
            }
            val alphaHolder = FloatValueHolder(0f)
            val alphaSpring = SpringAnimation(alphaHolder).apply {
                spring = SpringForce(1f).apply {
                    dampingRatio = SpringForce.DAMPING_RATIO_NO_BOUNCY
                    stiffness = 135f
                }
                minimumVisibleChange = 0.01f
                addUpdateListener { _, value, _ ->
                    wordmarkAlpha = value.coerceIn(0f, 1f)
                }
            }
            activeSprings.add(offsetSpring)
            activeSprings.add(alphaSpring)
            offsetSpring.start()
            alphaSpring.start()
        }

        // Calm hold on settled wordmark so launch feels unhurried (~2.25s total)
        scheduleAt(2250L) {
            onChoreographyFinished()
        }
    }

    fun fadeOutAndDismiss(onDismissed: () -> Unit) {
        if (isDismissing) return
        isDismissing = true
        var finished = false
        fun completeOnce() {
            if (finished) return
            finished = true
            cleanupAnimators()
            alpha = 0f
            visibility = GONE
            onDismissed()
        }
        animate()
            .alpha(0f)
            .setDuration(280L)
            .setListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    animate().setListener(null)
                    completeOnce()
                }

                override fun onAnimationCancel(animation: android.animation.Animator) {
                    animate().setListener(null)
                    completeOnce()
                }
            })
            .start()
    }

    fun dismissImmediately() {
        isDismissing = true
        animate().setListener(null).cancel()
        cleanupAnimators()
        alpha = 0f
        visibility = GONE
    }

    private fun scheduleAt(delayMs: Long, block: () -> Unit) {
        val r = Runnable {
            if (!isAttachedToWindow) return@Runnable
            block()
        }
        scheduledRunnables.add(r)
        mainHandler.postDelayed(r, delayMs)
    }

    private fun cleanupAnimators() {
        for (r in scheduledRunnables) {
            mainHandler.removeCallbacks(r)
        }
        scheduledRunnables.clear()
        for (s in activeSprings) {
            s.cancel()
        }
        activeSprings.clear()
        if (frameTicker.isStarted) {
            frameTicker.cancel()
        }
    }

    override fun onDetachedFromWindow() {
        cleanupAnimators()
        super.onDetachedFromWindow()
    }
}
