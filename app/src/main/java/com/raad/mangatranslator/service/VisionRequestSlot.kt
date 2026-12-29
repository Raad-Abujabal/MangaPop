package com.raad.mangatranslator.service

import com.raad.mangatranslator.engine.CompletionLease
import com.raad.mangatranslator.engine.PageTrace
import com.raad.mangatranslator.model.TranslatedBubble
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Main-thread ownership, one physical request at most. A debounced DOM hint
 * detaches the renderer immediately but permits one exact frame recheck.
 * A real scroll, resize, pause or window switch always cancels the call.
 */
internal class VisionRequestSlot(private val scope: CoroutineScope) {
    private class Pending(val frame: FrameSignature, val credential: String, val origin: Int) {
        val previews = MutableStateFlow<List<TranslatedBubble>>(emptyList())
        lateinit var result: Deferred<List<TranslatedBubble>?>
    }

    private var pending: Pending? = null
    var rechecking = false
        private set

    fun invalidate(contentHint: Boolean) {
        if (contentHint && pending != null) {
            rechecking = true
        } else {
            rechecking = false
            val old = pending
            pending = null
            old?.result?.cancel()
        }
    }

    fun checkFrame(frame: FrameSignature, credential: String) {
        val prior = pending ?: return
        if (!rechecking || frame.exactDigest == null || !prior.frame.isVisuallyIdentical(frame) ||
            prior.credential != credential) invalidate(false)
    }

    suspend fun translate(
        frame: FrameSignature,
        credential: String,
        trace: PageTrace,
        lease: CompletionLease,
        preview: suspend (List<TranslatedBubble>) -> Unit,
        request: suspend (suspend (List<TranslatedBubble>) -> Unit) -> List<TranslatedBubble>?
    ): List<TranslatedBubble>? {
        checkFrame(frame, credential)
        val prior = pending
        rechecking = false
        val flight = prior ?: Pending(frame, credential, trace.id).also { next ->
            // The original capture can outlive the generation that started its upload.
            lease.retain()
            next.result = scope.async(trace, start = CoroutineStart.LAZY) {
                request { next.previews.value = it }
            }
            next.result.invokeOnCompletion { lease.finish() }
            pending = next
        }
        if (prior != null) trace.record("vision_join", System.nanoTime(), "origin_page=${prior.origin}")
        try {
            return coroutineScope {
                // The subscriber owns enrichment and drawing, never the shared call.
                // It cannot keep using a new frame after its lease has been released.
                val observer = launch {
                    flight.previews.collect { if (it.isNotEmpty()) preview(it) }
                }
                try { flight.result.await() } finally { observer.cancel() }
            }
        } finally {
            if (pending === flight && !rechecking) invalidate(false)
        }
    }
}
