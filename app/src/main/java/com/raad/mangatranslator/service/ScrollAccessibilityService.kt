package com.raad.mangatranslator.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

class ScrollAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "ScrollAccessibility"
        private const val WINDOW_STATE_SETTLE_DELAY_MS = 180L
        private const val CONTENT_CHANGE_DEBOUNCE_MS = 180L
        private const val DELIVERY_WINDOW_MS = 40L

        internal fun remainingQuietMs(window: Long, eventTime: Long, now: Long): Long {
            val age = if (eventTime > 0 && now >= eventTime) now - eventTime else 0L
            return window - age.coerceAtMost(minOf(DELIVERY_WINDOW_MS, window))
        }

        @Volatile
        var isServiceRunning = false
            private set

        @Volatile
        var instance: ScrollAccessibilityService? = null
            private set

        /**
         * Pure, unit-testable filter for Accessibility content change events.
         * Uses explicit left/top/right/bottom coordinates so it works identically on device
         * and in JVM unit tests (where android.graphics.Rect methods are stubs).
         */
        fun isRelevantContentChange(
            packageName: String,
            selfPackageName: String,
            contentChangeTypes: Int,
            viewIdResourceName: String?,
            className: String?,
            contentDescription: String?,
            boundsLeft: Int = 0,
            boundsTop: Int = 0,
            boundsRight: Int = 0,
            boundsBottom: Int = 0,
            screenWidth: Int,
            screenHeight: Int,
            topDeadZonePercent: Int = 14,
            bottomDeadZonePercent: Int = 7
        ): Boolean {
            if (packageName.isEmpty() || packageName == selfPackageName) return false
            if (packageName == "com.android.systemui" || packageName.contains("inputmethod", ignoreCase = true)) {
                return false
            }

            // Content change type mask (CONTENT_CHANGE_TYPE_PANE_TITLE = 8, CONTENT_CHANGE_TYPE_TEXT = 2, CONTENT_CHANGE_TYPE_SUBTREE = 1)
            val relevantTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT or
                AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE or
                8
            if ((contentChangeTypes and relevantTypes) == 0) return false

            val cls = className.orEmpty().lowercase()
            if (cls.contains("progressbar") || cls.contains("seekbar")) {
                return false
            }

            val id = viewIdResourceName.orEmpty().lowercase()
            if (id.isNotEmpty()) {
                val ignoredIdTokens = listOf(
                    "url_bar", "location_bar", "toolbar", "omnibox", "progress",
                    "status_bar", "navigation_bar", "tab_switcher", "ad_view",
                    "ad_container", "adview", "banner_ad", "google_ads"
                )
                if (ignoredIdTokens.any { id.contains(it) }) return false
            }

            val desc = contentDescription.orEmpty().lowercase()
            if (desc == "advertisement" || desc == "sponsored" || desc == "adchoices" || desc == "إعلان") {
                return false
            }

            val bWidth = boundsRight - boundsLeft
            val bHeight = boundsBottom - boundsTop
            if (bWidth > 0 && bHeight > 0 && screenHeight > 0) {
                val topLimit = screenHeight * (topDeadZonePercent.coerceIn(0, 40) / 100f)
                val bottomLimit = screenHeight * (1f - (bottomDeadZonePercent.coerceIn(0, 30) / 100f))
                if (boundsBottom <= topLimit || boundsTop >= bottomLimit) {
                    return false
                }
                // Filter tiny status/ticker badges (< 12px tall) that constantly pulse in web pages
                if (bHeight in 1..11 && bWidth < screenWidth * 0.25f) {
                    return false
                }
            }

            return true
        }
    }

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var isScrolling = false
    var following = true
        private set

    fun setFollowing(enabled: Boolean) {
        if (following == enabled) return
        following = enabled
        resetMotion()
        ScreenCaptureService.instance?.onFollowChoiceChanged()
    }

    private fun resetMotion() {
        handler.removeCallbacks(scrollStopRunnable)
        handler.removeCallbacks(contentChangeRunnable)
        isScrolling = false
        offsetY = 0L
    }
    private val motion = MotionWindow()
    private var workAt = 0L
    private var offsetY = 0L

    private val scrollStopRunnable = Runnable {
        isScrolling = false
        val shift = offsetY.takeIf { it in -100_000L..100_000L }?.toInt() ?: 0
        ScreenCaptureService.instance?.onScrollStopped(workAt, shift)
    }

    private val contentChangeRunnable = Runnable {
        if (!isScrolling) {
            ScreenCaptureService.instance?.onContentChanged(clearOverlay = false)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        following = getSharedPreferences(ReadingSession.PREFS, Context.MODE_PRIVATE)
            .getBoolean(ReadingSession.FOLLOW, true)
        instance = this
        isServiceRunning = true

        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_VIEW_SCROLLED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = DELIVERY_WINDOW_MS
            flags = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        serviceInfo = info
        ScreenCaptureService.instance?.onAccessibilityServiceConnected(this)
        ReadingSession.update()
        Log.i(TAG, "ScrollAccessibilityService connected and ready.")
    }

    // A touch plus a changed frame is a hint, never a separate translation.
    // Allow two delivery windows for a normal accessibility callback to take
    // ownership. Both paths use the same removable runnable.
    internal fun onVerifiedMotion() {
        if (isScrolling || !following || instance !== this) return
        val service = ScreenCaptureService.instance ?: return
        val now = SystemClock.uptimeMillis()
        service.notePageSignal(now)
        isScrolling = true
        offsetY = 0L
        service.onScrollStarted()
        workAt = now + CONTENT_CHANGE_DEBOUNCE_MS
        handler.removeCallbacks(contentChangeRunnable)
        handler.removeCallbacks(scrollStopRunnable)
        handler.postDelayed(scrollStopRunnable, DELIVERY_WINDOW_MS * 2)
        Log.i("MangaPopPerf", "stage=motion_hint")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!following || instance !== this || event == null || ScreenCaptureService.instance == null) return

        // Prevent self-triggering from our own overlay windows
        val pkg = event.packageName?.toString() ?: ""
        if (pkg.isEmpty() || pkg == packageName) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                ScreenCaptureService.instance?.notePageSignal(event.eventTime)
                if (!isScrolling) {
                    isScrolling = true
                    offsetY = 0L
                    ScreenCaptureService.instance?.onScrollStarted()
                }
                // A delta is only a proposed position. Screen pixels must verify it.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) offsetY -= event.scrollDeltaY.toLong()
                handler.removeCallbacks(scrollStopRunnable)
                handler.removeCallbacks(contentChangeRunnable)
                val plan = motion.plan(event.eventTime, SystemClock.uptimeMillis())
                workAt = plan.workAtMs
                handler.postDelayed(scrollStopRunnable, ScrollGuard.captureDelay(plan.captureInMs))
            }

            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                // Page turn, tab switch, chapter navigation
                if (isScrolling) return
                ScreenCaptureService.instance?.notePageSignal(event.eventTime)
                ScreenCaptureService.instance?.invalidateContent(clearOverlay = true)
                handler.removeCallbacks(contentChangeRunnable)
                handler.postDelayed(contentChangeRunnable,
                    remainingQuietMs(WINDOW_STATE_SETTLE_DELAY_MS, event.eventTime, SystemClock.uptimeMillis()))
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (isScrolling) return

                val svc = ScreenCaptureService.instance
                val topDeadZone = svc?.getTopDeadZonePercent() ?: 14
                val bottomDeadZone = svc?.getBottomDeadZonePercent() ?: 7
                val dm = resources.displayMetrics

                var viewId: String? = null
                var bLeft = 0
                var bTop = 0
                var bRight = 0
                var bBottom = 0
                val source = event.source
                if (source != null) {
                    try {
                        viewId = source.viewIdResourceName
                        val b = Rect()
                        source.getBoundsInScreen(b)
                        bLeft = b.left
                        bTop = b.top
                        bRight = b.right
                        bBottom = b.bottom
                    } finally {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            @Suppress("DEPRECATION")
                            source.recycle()
                        }
                    }
                }

                val isRelevant = isRelevantContentChange(
                    packageName = pkg,
                    selfPackageName = packageName,
                    contentChangeTypes = event.contentChangeTypes,
                    viewIdResourceName = viewId,
                    className = event.className?.toString(),
                    contentDescription = event.contentDescription?.toString(),
                    boundsLeft = bLeft,
                    boundsTop = bTop,
                    boundsRight = bRight,
                    boundsBottom = bBottom,
                    screenWidth = dm.widthPixels,
                    screenHeight = dm.heightPixels,
                    topDeadZonePercent = topDeadZone,
                    bottomDeadZonePercent = bottomDeadZone
                )
                if (!isRelevant) return
                svc?.notePageSignal(event.eventTime)

                // Debounce in-page content changes: do NOT cancel an in-flight OCR/translation job
                // on every noisy DOM mutation; let `contentChangeRunnable` invalidate and capture
                // when the page settles.
                handler.removeCallbacks(contentChangeRunnable)
                handler.postDelayed(contentChangeRunnable,
                    remainingQuietMs(CONTENT_CHANGE_DEBOUNCE_MS, event.eventTime, SystemClock.uptimeMillis()))
            }
            else -> Unit
        }
    }

    fun isCurrentlyScrolling(): Boolean = isScrolling

    fun attachAccessibilityOverlay(view: View, params: WindowManager.LayoutParams): Boolean {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.addView(view, params)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach view via TYPE_ACCESSIBILITY_OVERLAY", e)
            false
        }
    }

    fun removeAccessibilityOverlay(view: View): Boolean {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeView(view)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove view via TYPE_ACCESSIBILITY_OVERLAY", e)
            false
        }
    }

    override fun onInterrupt() {
        handler.removeCallbacks(scrollStopRunnable)
        handler.removeCallbacks(contentChangeRunnable)
        if (isScrolling) {
            isScrolling = false
            ScreenCaptureService.instance?.onScrollStopped()
        }
    }

    private fun disconnected() {
        resetMotion()
        if (instance !== this) return
        instance = null
        isServiceRunning = false
        ScreenCaptureService.instance?.onAccessibilityServiceDisconnected()
        ReadingSession.update()
    }

    override fun onUnbind(intent: android.content.Intent): Boolean {
        disconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnected()
        super.onDestroy()
    }
}
