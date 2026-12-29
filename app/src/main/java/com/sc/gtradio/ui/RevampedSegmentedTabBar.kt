package com.sc.gtradio.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce

/**
 * Connected frosted-white segmented capsule with a `#7C3AED -> #EC4899` gradient sliding pill
 * indicator driven by AndroidX [SpringAnimation] (`TRANSLATION_X` + width interpolation).
 *
 * Used for the 3-tab Hub navigation (`Home | Radio | Tracklist`) and reusable for 2-tab
 * detail switchers (`Episodes | About the Show`).
 */
class RevampedSegmentedTabBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val insetPx = (3f * density).toInt()

    private val pillIndicator: View
    private val labelRow: LinearLayout
    private val labelViews = ArrayList<TextView>(4)

    private var selectedIndex = 0
    private var onTabSelectedListener: ((Int) -> Unit)? = null

    private var xSpring: SpringAnimation? = null
    private var widthSpring: SpringAnimation? = null
    private var currentIndicatorWidth = 0f

    init {
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.parseColor("#FAFFFFFF"))
            setStroke((1f * density).toInt().coerceAtLeast(1), Color.parseColor("#DDD6FE"))
            cornerRadius = 24f * density
        }
        elevation = 2f * density
        setPadding(insetPx, insetPx, insetPx, insetPx)

        pillIndicator = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(
                    RevampedBrandPalette.VIOLET,
                    RevampedBrandPalette.MAGENTA,
                    RevampedBrandPalette.PINK
                )
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 21f * density
            }
            layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT)
        }
        addView(pillIndicator)

        labelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        }
        addView(labelRow)
    }

    fun setTabs(labels: List<String>, initialIndex: Int = 0, onSelected: (Int) -> Unit) {
        onTabSelectedListener = onSelected
        labelRow.removeAllViews()
        labelViews.clear()
        selectedIndex = initialIndex.coerceIn(0, (labels.size - 1).coerceAtLeast(0))

        for (i in labels.indices) {
            val tv = TextView(context).apply {
                text = labels[i]
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener {
                    selectTab(i, animate = true, notify = true)
                }
            }
            labelViews.add(tv)
            labelRow.addView(tv)
        }
        updateLabelColors()
        post { positionIndicator(selectedIndex, animate = false) }
    }

    fun selectTab(index: Int, animate: Boolean = true, notify: Boolean = false) {
        if (labelViews.isEmpty()) return
        val clamped = index.coerceIn(0, labelViews.lastIndex)
        val changed = clamped != selectedIndex
        selectedIndex = clamped
        updateLabelColors()
        positionIndicator(clamped, animate = animate)
        if (notify && changed) {
            onTabSelectedListener?.invoke(clamped)
        }
    }

    fun getSelectedIndex(): Int = selectedIndex

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && labelViews.isNotEmpty()) {
            post { positionIndicator(selectedIndex, animate = false) }
        }
    }

    private fun updateLabelColors() {
        for (i in labelViews.indices) {
            val active = (i == selectedIndex)
            labelViews[i].setTextColor(
                if (active) Color.WHITE else Color.parseColor("#374151")
            )
        }
    }

    private fun positionIndicator(index: Int, animate: Boolean) {
        val target = labelViews.getOrNull(index) ?: return
        val targetWidth = target.width.toFloat()
        val targetX = target.left.toFloat()
        if (targetWidth <= 0f) return

        if (!animate || currentIndicatorWidth <= 0f) {
            xSpring?.cancel()
            widthSpring?.cancel()
            currentIndicatorWidth = targetWidth
            val lp = pillIndicator.layoutParams
            lp.width = targetWidth.toInt()
            pillIndicator.layoutParams = lp
            pillIndicator.translationX = targetX
            return
        }

        xSpring?.cancel()
        xSpring = SpringAnimation(pillIndicator, DynamicAnimation.TRANSLATION_X, targetX).apply {
            spring.dampingRatio = 0.72f
            spring.stiffness = 380f
            start()
        }

        widthSpring?.cancel()
        val widthHolder = FloatValueHolder(currentIndicatorWidth)
        widthSpring = SpringAnimation(widthHolder).apply {
            spring = SpringForce(targetWidth).apply {
                dampingRatio = 0.78f
                stiffness = 380f
            }
            minimumVisibleChange = 1f
            addUpdateListener { _, value, _ ->
                currentIndicatorWidth = value
                val lp = pillIndicator.layoutParams
                val newW = value.toInt().coerceAtLeast(1)
                if (lp.width != newW) {
                    lp.width = newW
                    pillIndicator.layoutParams = lp
                }
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        xSpring?.cancel()
        widthSpring?.cancel()
        super.onDetachedFromWindow()
    }
}
