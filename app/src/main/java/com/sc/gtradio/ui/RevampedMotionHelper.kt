package com.sc.gtradio.ui

import android.view.View
import androidx.core.view.doOnPreDraw
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.recyclerview.widget.RecyclerView

/**
 * Lightweight 60 fps GPU-composited spatial motion helpers for Phase R3.6A:
 * - Anchored card-to-detail spring scale + translation + fade morphs (no offscreen bitmap copies)
 * - Subtle staggered entrance animation for detail lists (runs once per open on first ~8 visible items)
 */
internal object RevampedMotionHelper {

    private val easeOutInterpolator = FastOutSlowInInterpolator()

    fun animateAnchoredOpen(
        overlay: View,
        anchorView: View?,
        underlyingView: View? = null
    ) {
        overlay.animate().cancel()
        overlay.visibility = View.VISIBLE

        val density = overlay.resources.displayMetrics.density
        var startDx = 0f
        var startDy = 36f * density
        var startScale = 0.90f

        if (anchorView != null && anchorView.isAttachedToWindow && anchorView.width > 0 && anchorView.height > 0) {
            val anchorLoc = IntArray(2)
            val overlayLoc = IntArray(2)
            anchorView.getLocationInWindow(anchorLoc)
            overlay.getLocationInWindow(overlayLoc)

            val hostW = overlay.width.takeIf { it > 0 } ?: overlay.resources.displayMetrics.widthPixels
            val hostH = overlay.height.takeIf { it > 0 } ?: overlay.resources.displayMetrics.heightPixels

            val anchorCx = (anchorLoc[0] - overlayLoc[0]) + anchorView.width * 0.5f
            val anchorCy = (anchorLoc[1] - overlayLoc[1]) + anchorView.height * 0.5f
            startDx = ((anchorCx - hostW * 0.5f) * 0.32f).coerceIn(-96f * density, 96f * density)
            startDy = ((anchorCy - hostH * 0.5f) * 0.28f).coerceIn(-110f * density, 110f * density)
            startScale = 0.88f
        }

        overlay.alpha = 0f
        overlay.translationX = startDx
        overlay.translationY = startDy
        overlay.scaleX = startScale
        overlay.scaleY = startScale

        overlay.animate()
            .alpha(1f)
            .setDuration(190L)
            .setInterpolator(easeOutInterpolator)
            .start()

        SpringAnimation(overlay, DynamicAnimation.TRANSLATION_X, 0f).apply {
            spring.dampingRatio = 0.84f
            spring.stiffness = 430f
            start()
        }
        SpringAnimation(overlay, DynamicAnimation.TRANSLATION_Y, 0f).apply {
            spring.dampingRatio = 0.84f
            spring.stiffness = 430f
            start()
        }
        SpringAnimation(overlay, DynamicAnimation.SCALE_X, 1f).apply {
            spring.dampingRatio = 0.82f
            spring.stiffness = 410f
            start()
        }
        SpringAnimation(overlay, DynamicAnimation.SCALE_Y, 1f).apply {
            spring.dampingRatio = 0.82f
            spring.stiffness = 410f
            start()
        }

        underlyingView?.let { bg ->
            bg.animate().cancel()
            bg.animate()
                .scaleX(0.965f)
                .scaleY(0.965f)
                .alpha(0.92f)
                .setDuration(220L)
                .setInterpolator(easeOutInterpolator)
                .start()
        }
    }

    fun animateAnchoredClose(
        overlay: View,
        underlyingView: View? = null,
        onComplete: () -> Unit
    ) {
        val density = overlay.resources.displayMetrics.density
        overlay.animate().cancel()
        overlay.animate()
            .alpha(0f)
            .scaleX(0.93f)
            .scaleY(0.93f)
            .translationY(26f * density)
            .setDuration(185L)
            .setInterpolator(easeOutInterpolator)
            .withEndAction {
                overlay.visibility = View.GONE
                overlay.alpha = 1f
                overlay.scaleX = 1f
                overlay.scaleY = 1f
                overlay.translationX = 0f
                overlay.translationY = 0f
                onComplete()
            }
            .start()

        underlyingView?.let { bg ->
            bg.animate().cancel()
            bg.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(200L)
                .setInterpolator(easeOutInterpolator)
                .start()
        }
    }

    fun runStaggeredListEntrance(recyclerView: RecyclerView, maxItems: Int = 8) {
        val density = recyclerView.resources.displayMetrics.density
        recyclerView.doOnPreDraw {
            val count = minOf(recyclerView.childCount, maxItems)
            for (i in 0 until count) {
                val child = recyclerView.getChildAt(i) ?: continue
                child.animate().cancel()
                child.alpha = 0f
                child.translationY = 16f * density
                child.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setStartDelay(i * 22L)
                    .setDuration(210L)
                    .setInterpolator(easeOutInterpolator)
                    .start()
            }
        }
    }
}
