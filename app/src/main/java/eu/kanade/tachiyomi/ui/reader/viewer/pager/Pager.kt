package eu.kanade.tachiyomi.ui.reader.viewer.pager

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Shader
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import androidx.viewpager.widget.DirectionalViewPager
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.GestureDetectorWithLongTap
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.NavigationRegion
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pager implementation that listens for tap, long tap, and swipe gestures, supporting
 * E-Ink water ripple wipe transitions and drag suppression.
 */
open class Pager(
    context: Context,
    isHorizontal: Boolean = true,
) : DirectionalViewPager(context, isHorizontal) {

    enum class SwipeDirection {
        LEFT,
        RIGHT,
        UP,
        DOWN,
    }

    enum class RippleDirection {
        RIGHT_TO_LEFT,
        LEFT_TO_RIGHT,
        BOTTOM_TO_TOP,
        TOP_TO_BOTTOM,
    }

    /**
     * Whether E-Ink water ripple page turn animation and swipe gesture direct-turning are enabled.
     */
    var pageTurnRippleEnabled: Boolean = false
        set(value) {
            field = value
            if (!value) cancelRipple()
        }
    var rippleMode: ReaderPreferences.PageTurnRippleMode = ReaderPreferences.PageTurnRippleMode.SHADOW_LINE

    internal var tapListener: ((NavigationRegion) -> Unit)? = null
    private var tapConfig: PagerConfig? = null
    private var turnOnRelease: NavigationRegion? = null
    private var pendingConfirmation = false

    internal fun bindTapNavigation(config: PagerConfig, listener: (NavigationRegion) -> Unit) {
        tapConfig = config
        tapListener = listener
    }

    private fun tapRegion(config: PagerConfig, event: MotionEvent): NavigationRegion {
        val screen = IntArray(2)
        getLocationOnScreen(screen)
        val window = IntArray(2)
        getLocationInWindow(window)
        val pos = PointF(
            (event.rawX - screen[0] + window[0]) / width,
            (event.rawY - screen[1] + window[1]) / height,
        )
        return config.navigator.getAction(pos)
    }

    /**
     * Long tap listener function to execute when a long tap is detected.
     */
    var longTapListener: ((MotionEvent) -> Boolean)? = null

    /**
     * Swipe listener function to execute when a swipe gesture is detected.
     */
    var swipeListener: ((SwipeDirection) -> Unit)? = null

    internal var currentRippleBitmap: Bitmap? = null
    internal var rippleDirection: RippleDirection = RippleDirection.RIGHT_TO_LEFT
    internal var rippleProgress: Float = 1f
    internal var rippleRunnable: Runnable? = null
    private val smoothDecelerateInterpolator = DecelerateInterpolator(1.2f)

    private val density = context.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var swipeDispatched = false

    private val waveLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC000000.toInt()
        strokeWidth = 2.5f * density
        style = Paint.Style.STROKE
    }
    private val waveShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * Gesture listener that implements tap, long tap, and fling gestures.
     */
    private val gestureListener = object : GestureDetectorWithLongTap.Listener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (swipeDispatched) return true
            val action = turnOnRelease
            pendingConfirmation = action == null
            if (action == null) return false
            tapListener?.invoke(action)
            return true
        }

        override fun onSingleTapConfirmed(ev: MotionEvent): Boolean {
            pendingConfirmation = false
            if (swipeDispatched) return true
            tapConfig?.let { tapListener?.invoke(tapRegion(it, ev)) }
            return true
        }

        override fun onLongTapConfirmed(ev: MotionEvent) {
            if (swipeDispatched) return
            val listener = longTapListener
            if (listener != null && listener.invoke(ev)) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            }
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float,
        ): Boolean {
            if (pageTurnRippleEnabled && !swipeDispatched) {
                val startX = e1?.x ?: downX
                val startY = e1?.y ?: downY
                val dx = e2.x - startX
                val dy = e2.y - startY
                val minFlingDistance = touchSlop * 2
                if (isHorizontal) {
                    if (abs(dx) >= minFlingDistance && abs(dx) > abs(dy)) {
                        swipeDispatched = true
                        val direction = if (dx > 0) SwipeDirection.RIGHT else SwipeDirection.LEFT
                        swipeListener?.invoke(direction)
                        return true
                    }
                } else {
                    if (abs(dy) >= minFlingDistance && abs(dy) > abs(dx)) {
                        swipeDispatched = true
                        val direction = if (dy > 0) SwipeDirection.DOWN else SwipeDirection.UP
                        swipeListener?.invoke(direction)
                        return true
                    }
                }
            }
            return super.onFling(e1, e2, velocityX, velocityY)
        }
    }

    /**
     * Gesture detector which handles motion events.
     */
    private val gestureDetector = GestureDetectorWithLongTap(context, gestureListener)

    /**
     * Whether the gesture detector is currently enabled.
     */
    private var isGestureDetectorEnabled = true

    private fun prepareTap(event: MotionEvent) {
        // Keep the original DOWN coordinates. Only a recognised tap can commit this turn on UP.
        val config = tapConfig
        turnOnRelease = if (config != null && !config.doubleTapZoomEnabled) {
            tapRegion(config, event).takeUnless { it == NavigationRegion.MENU }
        } else {
            null
        }
        if (turnOnRelease != null && pendingConfirmation) {
            // Removing a double-tap listener alone leaves the previous menu's TAP message queued.
            val cancel = MotionEvent.obtain(event)
            try {
                cancel.action = MotionEvent.ACTION_CANCEL
                gestureDetector.onTouchEvent(cancel)
            } finally {
                cancel.recycle()
            }
        }
        pendingConfirmation = false
        // With no double-tap listener Android reports each nearby tap, even within the timeout.
        gestureDetector.setOnDoubleTapListener(if (turnOnRelease == null) gestureListener else null)
    }

    /**
     * Dispatches a touch event.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                swipeDispatched = false
            }
            MotionEvent.ACTION_UP -> {
                if (pageTurnRippleEnabled && !swipeDispatched) {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    val minSwipeDistance = touchSlop * 3
                    if (isHorizontal) {
                        if (abs(dx) >= minSwipeDistance && abs(dx) > abs(dy)) {
                            swipeDispatched = true
                            val direction = if (dx > 0) SwipeDirection.RIGHT else SwipeDirection.LEFT
                            swipeListener?.invoke(direction)
                        }
                    } else {
                        if (abs(dy) >= minSwipeDistance && abs(dy) > abs(dx)) {
                            swipeDispatched = true
                            val direction = if (dy > 0) SwipeDirection.DOWN else SwipeDirection.UP
                            swipeListener?.invoke(direction)
                        }
                    }
                }
            }
        }
        val handled = super.dispatchTouchEvent(ev)
        if (isGestureDetectorEnabled) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) prepareTap(ev)
            gestureDetector.onTouchEvent(ev)
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            turnOnRelease = null
        }
        return handled
    }

    /**
     * Whether the given [ev] should be intercepted. When [pageTurnRippleEnabled] is true,
     * dragging is suppressed so pages do not track the user's finger.
     */
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (pageTurnRippleEnabled) {
            return false
        }
        return try {
            super.onInterceptTouchEvent(ev)
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /** Start the pager's distance/velocity history where a zoomed direct child yields its drag. */
    internal fun rebaseDragFromChild(child: View, event: MotionEvent) {
        require(child.parent === this)
        val down = MotionEvent.obtain(event)
        try {
            down.action = MotionEvent.ACTION_DOWN
            down.offsetLocation((child.left - scrollX).toFloat(), (child.top - scrollY).toFloat())
            super.onInterceptTouchEvent(down)
        } finally {
            down.recycle()
        }
    }

    /**
     * Handles a touch event. When [pageTurnRippleEnabled] is true, touches are consumed directly
     * without calling ViewPager's dragging implementation.
     */
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (pageTurnRippleEnabled) {
            return true
        }
        return try {
            super.onTouchEvent(ev)
        } catch (e: NullPointerException) {
            false
        } catch (e: IndexOutOfBoundsException) {
            false
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    /**
     * Executes the given key event when this pager has focus.
     */
    override fun executeKeyEvent(event: KeyEvent): Boolean {
        return false
    }

    /**
     * Enables or disables the gesture detector.
     */
    fun setGestureDetectorEnabled(enabled: Boolean) {
        isGestureDetectorEnabled = enabled
    }

    /**
     * Prepares the ripple transition by capturing the current pager snapshot before page/layout changes occur.
     */
    fun prepareRipple(direction: RippleDirection): Boolean {
        cancelRipple()
        if (!pageTurnRippleEnabled || width <= 0 || height <= 0) return false
        val snapshot = captureSnapshot() ?: return false
        currentRippleBitmap = snapshot
        rippleDirection = direction
        rippleProgress = 0f
        return true
    }

    /**
     * Captures a snapshot bitmap of the visible pager viewport.
     */
    fun captureSnapshot(): Bitmap? {
        if (width <= 0 || height <= 0) return null
        return try {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.save()
            canvas.translate(-scrollX.toFloat(), -scrollY.toFloat())
            draw(canvas)
            canvas.restore()
            bitmap
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Navigates to [targetItem] with a water ripple wipe animation.
     */
    fun setCurrentItemWithRipple(targetItem: Int, direction: RippleDirection) {
        if (targetItem < 0 || targetItem >= (adapter?.count ?: 0) ||
            (targetItem == currentItem && currentRippleBitmap == null)
        ) {
            cancelRipple()
            return
        }
        if (width <= 0 || height <= 0) {
            cancelRipple()
            setCurrentItem(targetItem, false)
            return
        }

        if (currentRippleBitmap == null) {
            if (!prepareRipple(direction)) {
                setCurrentItem(targetItem, false)
                return
            }
        } else {
            rippleDirection = direction
            rippleProgress = 0f
        }

        setCurrentItem(targetItem, false)

        startRippleAnimation()
    }

    fun startRippleAnimation() {
        if (currentRippleBitmap == null) return
        stopRippleAnimation()
        rippleProgress = 0f
        invalidate()

        if (rippleMode == ReaderPreferences.PageTurnRippleMode.SMOOTH) {
            val totalDurationMs = 280L
            val frameIntervalMs = 16L
            val startTime = SystemClock.uptimeMillis()

            val runnable = object : Runnable {
                override fun run() {
                    val elapsed = SystemClock.uptimeMillis() - startTime
                    if (elapsed >= totalDurationMs) {
                        cleanupRipple()
                    } else {
                        val fraction = (elapsed.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f)
                        rippleProgress = smoothDecelerateInterpolator.getInterpolation(fraction)
                        invalidate()
                        postDelayed(this, frameIntervalMs)
                    }
                }
            }
            rippleRunnable = runnable
            postDelayed(runnable, frameIntervalMs)
        } else {
            // Discrete 8 steps via Handler for maximum compatibility on E-Ink / zero-animator devices
            val totalSteps = 8
            val stepDurationMs = 40L // ~320ms total duration, 8 discrete wipe steps (KOReader default)
            var currentStep = 0

            val runnable = object : Runnable {
                override fun run() {
                    currentStep++
                    if (currentStep >= totalSteps) {
                        cleanupRipple()
                    } else {
                        rippleProgress = currentStep.toFloat() / totalSteps.toFloat()
                        invalidate()
                        postDelayed(this, stepDurationMs)
                    }
                }
            }
            rippleRunnable = runnable
            postDelayed(runnable, stepDurationMs)
        }
    }

    private fun stopRippleAnimation() {
        rippleRunnable?.let(::removeCallbacks)
        rippleRunnable = null
    }

    fun cancelRipple() {
        stopRippleAnimation()
        cleanupRipple()
    }

    private fun cleanupRipple() {
        stopRippleAnimation()
        currentRippleBitmap?.recycle()
        currentRippleBitmap = null
        rippleProgress = 1f
        invalidate()
    }

    public override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)

        val bitmap = currentRippleBitmap
        if (bitmap != null && !bitmap.isRecycled && rippleProgress < 1f) {
            val w = width.toFloat()
            val h = height.toFloat()
            val sx = scrollX.toFloat()
            val sy = scrollY.toFloat()
            val p = rippleProgress
            val isClean = rippleMode == ReaderPreferences.PageTurnRippleMode.CLEAN
            val shadowWidth = 16f * density

            canvas.save()
            canvas.translate(sx, sy)

            when (rippleDirection) {
                RippleDirection.RIGHT_TO_LEFT -> {
                    val splitX = w * (1f - p)
                    canvas.save()
                    canvas.clipRect(0f, 0f, splitX, h)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)

                    if (!isClean && splitX > 0f) {
                        waveShadowPaint.shader = LinearGradient(
                            max(0f, splitX - shadowWidth),
                            0f,
                            splitX,
                            0f,
                            Color.TRANSPARENT,
                            0x55000000.toInt(),
                            Shader.TileMode.CLAMP,
                        )
                        canvas.drawRect(max(0f, splitX - shadowWidth), 0f, splitX, h, waveShadowPaint)
                    }
                    canvas.restore()

                    if (!isClean) {
                        canvas.drawLine(splitX, 0f, splitX, h, waveLinePaint)
                    }
                }
                RippleDirection.LEFT_TO_RIGHT -> {
                    val splitX = w * p
                    canvas.save()
                    canvas.clipRect(splitX, 0f, w, h)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)

                    if (!isClean && splitX < w) {
                        waveShadowPaint.shader = LinearGradient(
                            splitX,
                            0f,
                            min(w, splitX + shadowWidth),
                            0f,
                            0x55000000.toInt(),
                            Color.TRANSPARENT,
                            Shader.TileMode.CLAMP,
                        )
                        canvas.drawRect(splitX, 0f, min(w, splitX + shadowWidth), h, waveShadowPaint)
                    }
                    canvas.restore()

                    if (!isClean) {
                        canvas.drawLine(splitX, 0f, splitX, h, waveLinePaint)
                    }
                }
                RippleDirection.BOTTOM_TO_TOP -> {
                    val splitY = h * (1f - p)
                    canvas.save()
                    canvas.clipRect(0f, 0f, w, splitY)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)

                    if (!isClean && splitY > 0f) {
                        waveShadowPaint.shader = LinearGradient(
                            0f,
                            max(0f, splitY - shadowWidth),
                            0f,
                            splitY,
                            Color.TRANSPARENT,
                            0x55000000.toInt(),
                            Shader.TileMode.CLAMP,
                        )
                        canvas.drawRect(0f, max(0f, splitY - shadowWidth), w, splitY, waveShadowPaint)
                    }
                    canvas.restore()

                    if (!isClean) {
                        canvas.drawLine(0f, splitY, w, splitY, waveLinePaint)
                    }
                }
                RippleDirection.TOP_TO_BOTTOM -> {
                    val splitY = h * p
                    canvas.save()
                    canvas.clipRect(0f, splitY, w, h)
                    canvas.drawBitmap(bitmap, 0f, 0f, null)

                    if (!isClean && splitY < h) {
                        waveShadowPaint.shader = LinearGradient(
                            0f,
                            splitY,
                            0f,
                            min(h, splitY + shadowWidth),
                            0x55000000.toInt(),
                            Color.TRANSPARENT,
                            Shader.TileMode.CLAMP,
                        )
                        canvas.drawRect(0f, splitY, w, min(h, splitY + shadowWidth), waveShadowPaint)
                    }
                    canvas.restore()

                    if (!isClean) {
                        canvas.drawLine(0f, splitY, w, splitY, waveLinePaint)
                    }
                }
            }

            canvas.restore()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelRipple()
    }
}
