package com.sc.gtradio.ui

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * Custom root [FrameLayout] for the Revamped Expanded Player that reliably intercepts downward
 * pull-to-collapse drags (`dy > touchSlop && dy > abs(dx) * 1.2f`) across the grab bar, header,
 * and hero artwork while automatically yielding to horizontal [android.widget.SeekBar] drags and
 * scrollable child containers (such as the Lyrics [androidx.recyclerview.widget.RecyclerView]).
 */
class RevampedPullDownFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat().coerceAtLeast(8f)

    private var downRawX = 0f
    private var downRawY = 0f
    private var dragStartRawY = 0f
    private var canDragCurrentGesture = false
    private var isDragging = false
    private var velocityTracker: VelocityTracker? = null

    /**
     * Optional predicate invoked on `ACTION_DOWN` to decide whether a pull-down gesture is allowed
     * to start from the initial touch point (e.g. returns `false` on the Tracklist SeekBar or when
     * the Lyrics list can still scroll upward).
     */
    var canStartPullDown: ((MotionEvent) -> Boolean)? = null
    var onPullStart: (() -> Unit)? = null
    var onPullMove: ((dyPx: Float) -> Unit)? = null
    var onPullEnd: ((dyPx: Float, velocityYPxPerSec: Float) -> Unit)? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                dragStartRawY = ev.rawY
                isDragging = false
                canDragCurrentGesture = canStartPullDown?.invoke(ev) ?: true
                resetVelocityTracker()
                if (canDragCurrentGesture) {
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                }
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (!canDragCurrentGesture) return false
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (dy > touchSlop && dy > abs(dx) * 1.2f) {
                    isDragging = true
                    dragStartRawY = ev.rawY
                    parent?.requestDisallowInterceptTouchEvent(true)
                    onPullStart?.invoke()
                    return true
                }
                // Cancel drag tracking for this gesture if user clearly dragged horizontally or upward
                if (abs(dx) > touchSlop * 1.4f && abs(dx) > abs(dy)) {
                    canDragCurrentGesture = false
                }
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                canDragCurrentGesture = false
                resetVelocityTracker()
                return false
            }
        }
        return super.onInterceptTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isDragging) {
            return super.onTouchEvent(event)
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dy = (event.rawY - dragStartRawY).coerceAtLeast(0f)
                onPullMove?.invoke(dy)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val dy = (event.rawY - dragStartRawY).coerceAtLeast(0f)
                var velY = 0f
                velocityTracker?.let { vt ->
                    vt.addMovement(event)
                    vt.computeCurrentVelocity(1000)
                    velY = vt.yVelocity
                }
                resetVelocityTracker()
                isDragging = false
                canDragCurrentGesture = false
                parent?.requestDisallowInterceptTouchEvent(false)
                onPullEnd?.invoke(dy, velY)
                return true
            }
        }
        return true
    }

    private fun resetVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
