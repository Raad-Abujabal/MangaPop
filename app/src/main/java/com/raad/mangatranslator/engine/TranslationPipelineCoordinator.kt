package com.raad.mangatranslator.engine

import com.raad.mangatranslator.model.TranslatedBubble
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

sealed class PipelineResult {
    data class Success(
        val bubbles: List<TranslatedBubble>,
        val contentHash: Long = 0,
        val hasPartialFailures: Boolean = false
    ) : PipelineResult()

    object NoTextOnPage : PipelineResult()
    data class TransientFailure(val error: Throwable? = null) : PipelineResult()
    object ContentUnchanged : PipelineResult()
}

interface TranslationRenderer {
    fun renderBubbles(bubbles: List<TranslatedBubble>)
    fun renderResult(bubbles: List<TranslatedBubble>, complete: Boolean) = renderBubbles(bubbles)
    fun clearOverlay()
}

/**
 * Deterministic lifecycle coordinator for real-time screen translation:
 * - State transitions are confined to the Main thread; job ownership is protected by a lock
 * - Eliminates 'stuck isCapturing' state by binding capture activity to Job lifecycle
 * - Prevents concurrent job execution during cancellation by keeping activeJob non-null until invokeOnCompletion
 * - Guards pending capture coalescing so completed/cancelled stale jobs cannot steal newer pending requests
 * - Immediate generation invalidation on content, scroll, visibility, or reading mode changes, AND when a new capture is queued while busy
 * - Cancels any pending partial-retry timer whenever a manual or event-driven capture is requested
 * - Never swallows CancellationException
 */
@androidx.annotation.MainThread
class TranslationPipelineCoordinator(
    private val scope: CoroutineScope,
    private val renderer: TranslationRenderer,
    private val fetcher: suspend (generation: Long) -> PipelineResult
) {
    companion object {
        private const val TAG = "PipelineCoordinator"
        private const val MAX_PARTIAL_RETRIES = 2
        private const val PARTIAL_RETRY_DELAY_MS = 1500L
    }

    private fun log(msg: String) {
        try {
            android.util.Log.i(TAG, msg)
        } catch (ignored: Throwable) {}
    }

    val currentGeneration = AtomicLong(0)
    val isActive = AtomicBoolean(true)
    val isScrolling = AtomicBoolean(false)
    val isContentVisible = AtomicBoolean(true)

    private val lock = Any()
    private var retryJob: Job? = null
    private var retryCount = 0

    // A content hint may preserve only the transport during an exact frame
    // recheck. Subscriber cancellation and generation invalidation are unconditional.
    internal var onInvalidate: (Boolean) -> Unit = {}

    private fun invalidate(contentHint: Boolean = false) {
        onInvalidate(contentHint && isCapturing)
        synchronized(lock) {
            retryJob?.cancel()
            retryJob = null
            retryCount = 0
            currentGeneration.incrementAndGet()
            hasPendingCapture = false
            internalActiveJob?.cancel()
        }
    }

    /** Invalidates results immediately; capture can wait for the content debounce. */
    fun invalidateContent() {
        invalidate()
    }

    @Volatile
    private var internalActiveJob: Job? = null

    @Volatile
    var hasPendingCapture: Boolean = false
        private set

    val isCapturing: Boolean
        get() = synchronized(lock) { internalActiveJob != null }

    val activeJob: Job?
        get() = synchronized(lock) { internalActiveJob }

    /**
     * User began a genuine touch scroll gesture.
     * Clears overlay and invalidates current generation.
     */
    fun onScrollStarted() {
        log("Event: onScrollStarted")
        isScrolling.set(true)
        invalidate()
        renderer.clearOverlay()
    }

    /**
     * Touch scroll gesture settled.
     */
    fun onScrollStopped() {
        log("Event: onScrollStopped")
        isScrolling.set(false)
        if (isActive.get() && isContentVisible.get()) {
            triggerCapture("scroll_stopped")
        }
    }

    /**
     * Explicit content change (e.g. novel page turn or chapter switch).
     * Immediately invalidates generation so stale translations can NEVER reach the screen.
     */
    fun onContentChanged(clearOverlay: Boolean = false) {
        log("Event: onContentChanged (clearOverlay=$clearOverlay)")
        if (!isActive.get() || isScrolling.get()) return

        invalidate(contentHint = !clearOverlay)
        if (clearOverlay) renderer.clearOverlay()

        triggerCapture("content_changed")
    }

    /**
     * Screen or window was resized (e.g. orientation change or split screen).
     * Does NOT poison the isScrolling state.
     */
    fun onResizeCompleted() {
        log("Event: onResizeCompleted")
        invalidate()
        renderer.clearOverlay()

        if (isActive.get() && !isScrolling.get() && isContentVisible.get()) {
            triggerCapture("resize_completed")
        }
    }

    /**
     * Screen capture target visibility changed (e.g. app minimized or covered).
     */
    fun onContentVisibilityChanged(visible: Boolean) {
        log("Event: onContentVisibilityChanged (visible=$visible)")
        isContentVisible.set(visible)
        if (!visible) {
            invalidate()
            renderer.clearOverlay()
        } else {
            if (isActive.get() && !isScrolling.get()) {
                triggerCapture("visibility_restored")
            }
        }
    }

    /**
     * User pressed manual clear button.
     */
    fun manualClear() {
        isScrolling.set(false)
        log("Event: manualClear")
        invalidate()
        renderer.clearOverlay()
    }

    /**
     * Power ON / OFF toggle.
     */
    fun setPowerState(active: Boolean) {
        log("Event: setPowerState(active=$active)")
        isActive.set(active)
        if (!active) {
            invalidate()
            renderer.clearOverlay()
        } else {
            if (!isScrolling.get() && isContentVisible.get()) {
                triggerCapture("power_on")
            }
        }
    }

    fun triggerCapture(reason: String = "") {
        synchronized(lock) {
            val effectiveVisible = isContentVisible.get()
            if (!isActive.get() || isScrolling.get() || !effectiveVisible) {
                log("triggerCapture skipped (reason=$reason, active=${isActive.get()}, scrolling=${isScrolling.get()}, visible=$effectiveVisible)")
                return
            }

            if (reason != "partial_retry") {
                retryJob?.cancel()
                retryJob = null
                if (reason != "pending_coalesced") {
                    retryCount = 0
                }
            }

            if (internalActiveJob != null) {
                hasPendingCapture = true
                // Advance generation when superseded by a non-retry request so an in-flight job
                // finishing during cancellation cleanup can never pass `gen == currentGeneration.get()`.
                if (reason != "partial_retry" && reason != "pending_coalesced") {
                    currentGeneration.incrementAndGet()
                    // Stop cancellable OCR/network work immediately; completion still owns
                    // starting the coalesced replacement after native cleanup finishes.
                    internalActiveJob?.cancel()
                }
                log("triggerCapture queued as pending (reason=$reason, gen=${currentGeneration.get()})")
                return
            }

            hasPendingCapture = false
            val gen = currentGeneration.incrementAndGet()
            log("triggerCapture starting (reason=$reason, gen=$gen)")

            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val runVisible = isContentVisible.get()
                    if (gen != currentGeneration.get() || !isActive.get() || isScrolling.get() || !runVisible) {
                        return@launch
                    }

                    val result = try {
                        fetcher(gen)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("Unhandled exception inside fetcher for gen=$gen: ${e.javaClass.simpleName}")
                        PipelineResult.TransientFailure(e)
                    }

                    // Render result only if generation strictly matches and conditions are met
                    val renderVisible = isContentVisible.get()
                    if (gen == currentGeneration.get() && isActive.get() && !isScrolling.get() && renderVisible) {
                        when (result) {
                            is PipelineResult.Success -> {
                                val renderStartedAt = android.os.SystemClock.elapsedRealtime()
                                try {
                                    renderer.renderResult(result.bubbles, !result.hasPartialFailures)
                                } finally {
                                    android.util.Log.i("MangaPopPerf", "gen=$gen stage=render_submit elapsed_ms=${android.os.SystemClock.elapsedRealtime() - renderStartedAt}")
                                }
                                synchronized(lock) {
                                    if (result.hasPartialFailures && retryCount < MAX_PARTIAL_RETRIES && gen == currentGeneration.get()) {
                                        retryCount++
                                        retryJob?.cancel()
                                        retryJob = scope.launch {
                                            delay(PARTIAL_RETRY_DELAY_MS)
                                            if (gen == currentGeneration.get() && isActive.get() && !isScrolling.get() && isContentVisible.get()) {
                                                triggerCapture("partial_retry")
                                            }
                                        }
                                    }
                                }
                            }
                            is PipelineResult.NoTextOnPage -> {
                                renderer.renderBubbles(emptyList())
                            }
                            is PipelineResult.ContentUnchanged,
                            is PipelineResult.TransientFailure -> {
                                // Preserve existing translation calmly without flickering!
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    // Cooperative coroutine cancellation
                    throw e
                }
            }

            internalActiveJob = job

            // invokeOnCompletion is GUARANTEED to fire by Kotlin coroutines even if
            // the job is cancelled before its coroutine body begins execution!
            job.invokeOnCompletion {
                var shouldTriggerPending = false
                synchronized(lock) {
                    if (internalActiveJob === job) {
                        internalActiveJob = null
                        // ONLY the active job can process pending capture (prevents stale superseded jobs from stealing it!)
                        if (hasPendingCapture && isActive.get() && !isScrolling.get() && isContentVisible.get()) {
                            hasPendingCapture = false
                            shouldTriggerPending = true
                        }
                    }
                }
                if (shouldTriggerPending) {
                    scope.launch {
                        triggerCapture("pending_coalesced")
                    }
                }
            }
            job.start()
        }
    }
}
