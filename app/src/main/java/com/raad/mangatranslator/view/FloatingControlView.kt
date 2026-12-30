package com.raad.mangatranslator.view

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs

@SuppressLint("ViewConstructor")
class FloatingControlView(
    context: Context,
    private val windowManager: WindowManager,
    private val layoutParams: WindowManager.LayoutParams,
    private val onToggleStateChanged: (isActive: Boolean) -> Unit,
    private val onTranslateRequested: () -> Unit,
    private val onLongPress: () -> Unit,
    private val needsManualCapture: () -> Boolean = { false }
) : FrameLayout(context) {

    // Status: true = Running & Translating, false = Paused (Stopped)
    private var isActive = true
    private var isDocked = false

    private var initialX = 0
    private var initialY = 0
    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var isDragging = false
    private var isLongPressTriggered = false
    private var isTranslating = false

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pulseAnimator: ObjectAnimator? = null
    private val density = resources.displayMetrics.density

    // Dim slightly on idle without moving into system edge gestures.
    private val autoDockRunnable = Runnable {
        dockToEdge()
    }

    private val pillBackground = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
    }

    private val statusDot = View(context).apply {
        val dotDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize((7 * density).toInt(), (7 * density).toInt())
        }
        background = dotDrawable
    }

    private val iconView = TextView(context).apply {
        textSize = 20f
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        includeFontPadding = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val longPressRunnable = Runnable {
        if (!isDragging) {
            isLongPressTriggered = true
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            onLongPress()
        }
    }

    init {
        background = pillBackground
        // The WindowManager touch region stays 36dp; long status text cannot grow it.
        val size = (36 * density).toInt()
        layoutParams.width = size
        layoutParams.height = size
        setPadding(0, 0, 0, 0)
        elevation = 3f * density
        contentDescription = "تشغيل أو إيقاف الترجمة؛ اسحب لتحريك الفقاعة"
        addView(iconView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val dotSize = (5 * density).toInt()
        addView(statusDot, LayoutParams(dotSize, dotSize, Gravity.BOTTOM or Gravity.END).apply {
            bottomMargin = (5 * density).toInt()
            marginEnd = (5 * density).toInt()
        })
        updateVisualState(animate = false)
        scheduleAutoDock()
    }

    fun isServiceActive(): Boolean = isActive

    fun toggleState(): Boolean {
        isActive = !isActive
        updateVisualState(animate = true)
        onToggleStateChanged(isActive)
        return isActive
    }

    private fun scheduleAutoDock() {
        mainHandler.removeCallbacks(autoDockRunnable)
        mainHandler.postDelayed(autoDockRunnable, 2500)
    }

    private fun dockToEdge() {
        if (isDragging) return
        isDocked = true

        animate()
            .alpha(0.85f)
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(200)
            .start()
    }

    private fun undockFromEdge() {
        if (!isDocked) return
        isDocked = false

        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(150)
            .start()
    }

    fun setTranslating(translating: Boolean) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            post { setTranslating(translating) }
            return
        }
        if (isTranslating == translating) return
        isTranslating = translating
        updateVisualState(animate = false)
    }

    private fun updateVisualState(animate: Boolean) {
        pulseAnimator?.cancel()

        if (isActive) {
            // Idle stays static; animate only during actual translation.
            val bgColor = Color.parseColor("#EE0B291A")
            val strokeColor = Color.parseColor("#00E676")
            val dotColor = Color.parseColor("#00E676")

            pillBackground.setColor(bgColor)
            pillBackground.setStroke(2, strokeColor)
            (statusDot.background as? GradientDrawable)?.setColor(dotColor)
            iconView.text = if (isTranslating) "⏳" else "⚡"

            statusDot.alpha = 1f
            statusDot.scaleX = 1f
            statusDot.scaleY = 1f
            iconView.scaleX = if (isTranslating) 1.1f else 1f
            iconView.scaleY = if (isTranslating) 1.1f else 1f
            contentDescription = if (isTranslating) "جارٍ الترجمة" else "الترجمة مفعلة؛ انقر للإيقاف"
            if (isTranslating) {
                pulseAnimator = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 0.4f, 1f).apply {
                    duration = 650
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.REVERSE
                    interpolator = AccelerateDecelerateInterpolator()
                    start()
                }
            }
        } else {
            // PAUSED / STOPPED (OFF): Muted slate with red indicator
            val bgColor = Color.parseColor("#EE1B1E26")
            val strokeColor = Color.parseColor("#5A6578")
            val dotColor = Color.parseColor("#FF5252")

            pillBackground.setColor(bgColor)
            pillBackground.setStroke(2, strokeColor)
            (statusDot.background as? GradientDrawable)?.setColor(dotColor)
            statusDot.scaleX = 1f
            statusDot.scaleY = 1f
            statusDot.alpha = 0.8f
            iconView.text = "Ⅱ"
            iconView.scaleX = 1f
            iconView.scaleY = 1f
            contentDescription = "الترجمة متوقفة؛ انقر للتشغيل"
        }

        if (animate) {
            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
            animate().scaleX(1.2f).scaleY(1.2f).setDuration(100).withEndAction {
                animate().scaleX(1f).scaleY(1f).setDuration(100).start()
            }.start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                android.util.Log.i("FloatingControlView", "ACTION_DOWN received")
                mainHandler.removeCallbacks(autoDockRunnable)
                undockFromEdge()

                initialX = layoutParams.x
                initialY = layoutParams.y
                initialTouchX = event.rawX
                initialTouchY = event.rawY
                isDragging = false
                isLongPressTriggered = false

                postDelayed(longPressRunnable, longPressTimeout)
                animate().scaleX(0.92f).scaleY(0.92f).setDuration(60).start()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val deltaX = (event.rawX - initialTouchX).toInt()
                val deltaY = (event.rawY - initialTouchY).toInt()

                if (abs(deltaY) > touchSlop || abs(deltaX) > touchSlop) {
                    isDragging = true
                    removeCallbacks(longPressRunnable)
                }

                if (isDragging) {
                    val displayMetrics = resources.displayMetrics
                    val maxX = displayMetrics.widthPixels - (44 * density).toInt()
                    val minX = (8 * density).toInt()
                    val maxY = displayMetrics.heightPixels - (80 * density).toInt()
                    val minY = (40 * density).toInt()
                    // Gravity.END means x is offset from the right edge of the screen
                    val isEndGravity = (layoutParams.gravity and Gravity.END) == Gravity.END ||
                        (layoutParams.gravity and Gravity.RIGHT) == Gravity.RIGHT
                    val nextX = if (isEndGravity) initialX - deltaX else initialX + deltaX
                    layoutParams.x = nextX.coerceIn(minX, maxX)
                    layoutParams.y = (initialY + deltaY).coerceIn(minY, maxY)
                    windowManager.updateViewLayout(this, layoutParams)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                animate().scaleX(1f).scaleY(1f).setDuration(60).start()

                if (!isDragging && !isLongPressTriggered) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                    if (isActive && needsManualCapture()) onTranslateRequested() else toggleState()
                }

                scheduleAutoDock()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                animate().scaleX(1f).scaleY(1f).setDuration(60).start()
                scheduleAutoDock()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(longPressRunnable)
        mainHandler.removeCallbacksAndMessages(null)
        pulseAnimator?.cancel()
        pulseAnimator = null
        animate().cancel()
    }
}
