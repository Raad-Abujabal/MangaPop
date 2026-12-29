package com.raad.mangatranslator.service

import android.graphics.Rect
import com.raad.mangatranslator.engine.*
import com.raad.mangatranslator.model.TranslatedBubble
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runTest
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class VisionRequestSlotTest {
    private val frame = FrameSignature("proj|341|model|ar", 1080, 1925, "manga", "en",
        0L, intArrayOf(), exactDigest = "one")
    private val row = TranslatedBubble(Rect(20, 30, 250, 180), "", "ما الأمر؟")

    private class Renderer : TranslationRenderer {
        val rendered = mutableListOf<String>()
        override fun renderBubbles(bubbles: List<TranslatedBubble>) {
            rendered.addAll(bubbles.map { it.translatedText })
        }
        override fun clearOverlay() {}
    }

    @Test fun pendingResultWaitsForProofAndLeasesFinishOnce() = runTest {
        val slot = VisionRequestSlot(this)
        val release = CompletableDeferred<Unit>()
        val verified = CompletableDeferred<Unit>()
        val renderer = Renderer()
        var captures = 0
        var calls = 0
        var released = 0
        val c = TranslationPipelineCoordinator(this, renderer) { gen ->
            if (++captures == 2) verified.await()
            val lease = CompletionLease { released++ }
            try {
                val translated = slot.translate(frame, "test", PageTrace(gen), lease, {}) {
                    calls++
                    release.await()
                    listOf(row)
                }
                PipelineResult.Success(translated!!)
            } finally { lease.finish() }
        }
        c.onInvalidate = slot::invalidate
        c.triggerCapture()
        testScheduler.runCurrent()
        c.onContentChanged()
        testScheduler.runCurrent()
        assertTrue(slot.rechecking)
        assertEquals(0, released)
        release.complete(Unit)
        testScheduler.runCurrent()
        assertEquals(1, released)
        assertTrue(renderer.rendered.isEmpty())
        verified.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(2, captures)
        assertEquals(1, calls)
        assertEquals(2, released)
        assertEquals(listOf(row.translatedText), renderer.rendered)
    }

    @Test fun changedViewportOrAccountCannotReceiveOldPreview() = runTest {
        val changes = listOf(frame.copy(exactDigest = "one-pixel-edit"), frame.copy(language = "ja"),
            frame.copy(sessionId = "second"), frame.copy(width = 999),
            frame.copy(readingMode = "novel"), frame.copy(exactDigest = null), frame)
        for (next in changes) {
            val slot = VisionRequestSlot(this)
            var cancelled = 0
            val seen = mutableListOf<String>()
            val old = launch {
                slot.translate(frame, "first", PageTrace(1), CompletionLease {}, {}) { send ->
                    send(listOf(row))
                    try { awaitCancellation() } finally { cancelled++ }
                }
            }
            testScheduler.runCurrent()
            slot.invalidate(true)
            old.cancelAndJoin()
            val items = slot.translate(next, if (next === frame) "second" else "first",
                PageTrace(2), CompletionLease {}, { seen.add(it.single().translatedText) }) {
                listOf(row.copy(translatedText = "جديد"))
            }
            testScheduler.runCurrent()
            assertEquals(1, cancelled)
            assertTrue(seen.isEmpty())
            assertEquals("جديد", items!!.single().translatedText)
        }
    }

    @Test fun scrollOrPauseDuringRecheckReleasesTheInFlightCall() = runTest {
        for (scroll in listOf(true, false)) {
            val slot = VisionRequestSlot(this)
            val renderer = Renderer()
            var stopped = 0
            var captures = 0
            val c = TranslationPipelineCoordinator(this, renderer) { gen ->
                if (++captures > 1) awaitCancellation()
                slot.translate(frame, "test", PageTrace(gen), CompletionLease {}, {}) {
                    try { awaitCancellation() } finally { stopped++ }
                }
                PipelineResult.NoTextOnPage
            }
            c.onInvalidate = slot::invalidate
            c.triggerCapture()
            testScheduler.runCurrent()
            c.onContentChanged()
            testScheduler.runCurrent()
            if (scroll) c.onScrollStarted() else c.setPowerState(false)
            testScheduler.advanceUntilIdle()
            assertEquals(1, stopped)
            assertFalse(slot.rechecking)
            assertTrue(renderer.rendered.isEmpty())
        }
    }

    // Real OkHttp cancellation and real SSE on loopback. Only the three content
    // hints, an unchanged capture and the server's delay are synthetic.
    @Test fun repeatedBrowserHintsUseOneUploadOverLoopback() = runBlocking<Unit> {
        val engine = TranslationEngine()
        val payload = """[{"box_2d":[60,10,150,300],"translation":"ما الأمر؟"}]"""
        val quoted = com.google.gson.Gson().toJson(payload)
        val event = """data: {"candidates":[{"content":{"parts":[{"text":$quoted}]},"finishReason":"STOP"}]}"""
        MockWebServer().use { server ->
            val url = server.url("/stream")
            val upload = ByteArray(92_000).toRequestBody()
            suspend fun trial(join: Boolean): Long = coroutineScope {
                val attempts = if (join) 1 else 4
                repeat(attempts) {
                    server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setHeadersDelay(1200, TimeUnit.MILLISECONDS).setBody(event + "\n\n"))
                }
                val initial = server.requestCount
                val renderer = Renderer()
                val slot = VisionRequestSlot(this)
                val captures = Channel<Long>(Channel.UNLIMITED)
                val done = CompletableDeferred<Unit>()
                val c = TranslationPipelineCoordinator(this, renderer) { gen ->
                    captures.trySend(gen)
                    val lease = CompletionLease {}
                    try {
                        val trace = PageTrace(gen)
                        suspend fun load(onPreview: suspend (List<TranslatedBubble>) -> Unit) =
                            engine.streamVision(Request.Builder().url(url).post(upload).build(), 1080, 1925, 341, onPreview).items
                        val result = if (join) slot.translate(frame, "test", trace, lease, {}) { load(it) }
                            else load {}
                        done.complete(Unit)
                        PipelineResult.Success(checkNotNull(result))
                    } finally { lease.finish() }
                }
                if (join) c.onInvalidate = slot::invalidate
                val start = System.nanoTime()
                withTimeout(6_000) {
                    c.triggerCapture()
                    repeat(4) { i ->
                        if (i != 0) { delay(200); c.onContentChanged() }
                        captures.receive()
                        if (!join || i == 0) withContext(Dispatchers.IO) {
                            assertEquals(92_000L, server.takeRequest(2, TimeUnit.SECONDS)?.bodySize)
                        }
                    }
                    done.await()
                    c.activeJob?.join()
                }
                val elapsed = (System.nanoTime() - start) / 1_000_000L
                assertEquals(attempts, server.requestCount - initial)
                assertEquals(listOf(row.translatedText), renderer.rendered)
                elapsed
            }
            repeat(5) { i ->
                val first = trial(i % 2 != 0)
                val second = trial(i % 2 == 0)
                val before = if (i % 2 == 0) first else second
                val after = if (i % 2 == 0) second else first
                println("DOM pair=$i beforeMs=$before afterMs=$after beforeCalls=4 afterCalls=1")
            }
        }
    }
}
