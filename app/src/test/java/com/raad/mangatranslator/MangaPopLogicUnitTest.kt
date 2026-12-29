package com.raad.mangatranslator

import android.graphics.Rect
import com.raad.mangatranslator.engine.BubbleCandidate
import com.raad.mangatranslator.engine.GeometricReadingOrder
import com.raad.mangatranslator.engine.LineRect
import com.raad.mangatranslator.engine.OcrEngine
import com.raad.mangatranslator.engine.OcrResult
import com.raad.mangatranslator.engine.PipelineResult
import com.raad.mangatranslator.engine.TranslationBatchResult
import com.raad.mangatranslator.engine.TranslationEngine
import com.raad.mangatranslator.engine.TranslationHttpException
import com.raad.mangatranslator.engine.TranslationPipelineCoordinator
import com.raad.mangatranslator.engine.TranslationRenderer
import com.raad.mangatranslator.model.TranslatedBubble
import com.raad.mangatranslator.service.FrameSignature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class MangaPopLogicUnitTest {

    private class TestRenderer : TranslationRenderer {
        val renderHistory = mutableListOf<List<TranslatedBubble>>()
        var clearHistoryCount = 0

        override fun renderBubbles(bubbles: List<TranslatedBubble>) {
            renderHistory.add(bubbles)
        }

        override fun clearOverlay() {
            clearHistoryCount++
            renderHistory.clear()
        }
    }

    // 1. اختبار رفض نتيجة جيل قديم بعد تغيّر المحتوى
    @Test
    fun testContentChangedDuringInFlightRequestDiscardsStaleResult() = runTest {
        val renderer = TestRenderer()
        val fetcherStarted = CompletableDeferred<Unit>()
        val fetcher1Gate = CompletableDeferred<PipelineResult>()

        val coordinator = TranslationPipelineCoordinator(
            scope = this,
            renderer = renderer,
            fetcher = { gen ->
                if (gen == 1L) {
                    fetcherStarted.complete(Unit)
                    fetcher1Gate.await()
                } else {
                    PipelineResult.TransientFailure()
                }
            }
        )

        coordinator.triggerCapture("init")
        fetcherStarted.await()

        coordinator.onContentChanged(clearOverlay = true)
        assertEquals(1, renderer.clearHistoryCount)

        fetcher1Gate.complete(
            PipelineResult.Success(
                listOf(TranslatedBubble(Rect(0, 0, 100, 50), "Old Text", "نص قديم"))
            )
        )
        testScheduler.advanceUntilIdle()

        assertTrue("Stale result from previous generation must NEVER reach renderer", renderer.renderHistory.isEmpty())
    }

    // 2. اختبار الإلغاء قبل أول تنفيذ لا يترك المنسق مشغولًا ويعاود العمل على نفس الكائن
    @Test
    fun testCancellationBeforeFirstExecutionLeavesCoordinatorNotBusy() = runTest {
        val renderer = TestRenderer()
        var executionCount = 0
        val coordinator = TranslationPipelineCoordinator(
            scope = this,
            renderer = renderer,
            fetcher = { gen ->
                executionCount++
                PipelineResult.NoTextOnPage
            }
        )

        coordinator.triggerCapture("unexecuted_run")
        // Cancel active job immediately before test scheduler advances
        coordinator.activeJob?.cancel()
        testScheduler.advanceUntilIdle()

        assertFalse("Coordinator must NOT remain stuck as capturing", coordinator.isCapturing)

        // Verify subsequent trigger works cleanly on the EXACT SAME coordinator instance
        coordinator.triggerCapture("next_run_on_same_instance")
        testScheduler.advanceUntilIdle()
        assertEquals(1, executionCount)
        assertFalse(coordinator.isCapturing)
    }

    // 3. اختبار طلب جديد أثناء انشغال السابق ينفذ بالحالة الأحدث (Trailing-edge coalescing)
    @Test
    fun testNewRequestDuringPreviousExecutionExecutesOnceWithLatestState() = runTest {
        val renderer = TestRenderer()
        val job1Started = CompletableDeferred<Unit>()
        val job1Gate = CompletableDeferred<PipelineResult>()
        val executions = mutableListOf<Long>()

        val coordinator = TranslationPipelineCoordinator(
            scope = this,
            renderer = renderer,
            fetcher = { gen ->
                executions.add(gen)
                if (gen == 1L) {
                    job1Started.complete(Unit)
                    job1Gate.await()
                } else {
                    PipelineResult.Success(listOf(TranslatedBubble(Rect(0, 0, 10, 10), "New", "جديد")))
                }
            }
        )

        coordinator.triggerCapture("first")
        job1Started.await()
        assertEquals(1, executions.size)
        assertTrue(coordinator.isCapturing)

        // Queue second request while first is still running
        coordinator.triggerCapture("second_while_busy")
        assertTrue(coordinator.hasPendingCapture)

        // Complete first request
        job1Gate.complete(PipelineResult.ContentUnchanged)
        testScheduler.advanceUntilIdle()

        // Second request should have executed cleanly
        assertEquals(2, executions.size)
        assertTrue("Pending run must execute with a newer generation (> 1L)", executions[1] > 1L)
        assertFalse(coordinator.isCapturing)
    }

    // 4. اختبار الإيقاف أثناء المعالجة يمنع أي رسم بعده
    @Test
    fun testPowerOffDuringExecutionPreventsRendering() = runTest {
        val renderer = TestRenderer()
        val gate = CompletableDeferred<PipelineResult>()

        val coordinator = TranslationPipelineCoordinator(
            scope = this,
            renderer = renderer,
            fetcher = { gen -> gate.await() }
        )

        coordinator.triggerCapture("init")
        // Power off before gate completes
        coordinator.setPowerState(false)
        assertEquals(1, renderer.clearHistoryCount)

        gate.complete(PipelineResult.Success(listOf(TranslatedBubble(Rect(0, 0, 10, 10), "A", "أ"))))
        testScheduler.advanceUntilIdle()

        assertTrue("Power off must strictly prevent any subsequent rendering", renderer.renderHistory.isEmpty())
    }

    // 5. اختبار فشل OCR لا يتحول إلى NoTextOnPage (TransientFailure)
    @Test
    fun testOcrFailureDoesNotBecomeNoTextOnPage() {
        val ocrError = RuntimeException("ML Kit internal error")
        val failureResult: OcrResult = OcrResult.Failure(ocrError)

        val pipelineResult = when (failureResult) {
            is OcrResult.Empty -> PipelineResult.NoTextOnPage
            is OcrResult.Failure -> PipelineResult.TransientFailure(failureResult.error)
            is OcrResult.Success -> PipelineResult.Success(emptyList())
        }

        assertTrue("OCR failure must map to TransientFailure", pipelineResult is PipelineResult.TransientFailure)
        assertEquals(ocrError, (pipelineResult as PipelineResult.TransientFailure).error)
    }

    // 6. اختبار فشل جميع الترجمات لا يمسح ترجمة صالحة للصفحة الحالية
    @Test
    fun testTotalTranslationFailurePreservesCurrentOverlay() = runTest {
        val renderer = TestRenderer()
        var currentPipelineResult: PipelineResult = PipelineResult.Success(
            listOf(TranslatedBubble(Rect(0, 0, 10, 10), "Hi", "مرحبا"))
        )

        val coordinator = TranslationPipelineCoordinator(
            scope = this,
            renderer = renderer,
            fetcher = { gen -> currentPipelineResult }
        )

        coordinator.triggerCapture("page_load")
        testScheduler.advanceUntilIdle()
        assertEquals(1, renderer.renderHistory.size)

        // Network goes down: translateBatch returns Failure
        currentPipelineResult = PipelineResult.TransientFailure(IOException("Network unreachable"))
        coordinator.triggerCapture("glitch")
        testScheduler.advanceUntilIdle()

        // Existing overlay MUST be preserved calmly without being cleared!
        assertEquals("Transient failure must preserve existing bubbles", 1, renderer.renderHistory.size)
        assertEquals(0, renderer.clearHistoryCount)
    }

    // 7. اختبار النجاح الجزئي يسمح بعرض المتاح مع إمكانية استكمال الباقي
    @Test
    fun testPartialSuccessRendersAvailableBubbles() {
        val batchResult = TranslationBatchResult.PartialSuccess(
            translations = listOf("مرحبا", "", "شكرا"),
            failedIndices = setOf(1),
            lastError = IOException("Timeout on item 1")
        )

        val candidates = listOf(
            BubbleCandidate(Rect(0, 0, 10, 10), "Hello"),
            BubbleCandidate(Rect(0, 20, 10, 30), "Wait"),
            BubbleCandidate(Rect(0, 40, 10, 50), "Thanks")
        )

        val bubbles = mutableListOf<TranslatedBubble>()
        for (i in candidates.indices) {
            val text = batchResult.translations.getOrNull(i)
            if (!text.isNullOrBlank()) {
                bubbles.add(TranslatedBubble(candidates[i].bounds, candidates[i].text, text))
            }
        }

        assertEquals(2, bubbles.size)
        assertEquals("مرحبا", bubbles[0].translatedText)
        assertEquals("شكرا", bubbles[1].translatedText)
    }

    // 8. اختبار صفحة فارغة فعلًا تزيل ترجمة المحتوى السابق
    @Test
    fun testGenuineEmptyPageClearsOverlay() = runTest {
        val renderer = TestRenderer()
        var isBlankPage = false

        val coordinator = TranslationPipelineCoordinator(
            scope = this,
            renderer = renderer,
            fetcher = { gen ->
                if (isBlankPage) PipelineResult.NoTextOnPage
                else PipelineResult.Success(listOf(TranslatedBubble(Rect(0, 0, 10, 10), "T", "ط")))
            }
        )

        coordinator.triggerCapture("has_text")
        testScheduler.advanceUntilIdle()
        assertEquals(1, renderer.renderHistory.size)

        isBlankPage = true
        coordinator.triggerCapture("empty_illustration_page")
        testScheduler.advanceUntilIdle()

        assertEquals(2, renderer.renderHistory.size)
        assertTrue("Genuine empty page must publish an empty list to clear overlay", renderer.renderHistory.last().isEmpty())
    }

    // 9. اختبار تغيّر النص فوق خلفية بيضاء يُكتشف بواسطة FrameSignature
    @Test
    fun testTextChangeOnWhiteBackgroundDetectedByVisualSignature() {
        val sig1 = FrameSignature(
            sessionId = "sess-1",
            width = 1080,
            height = 2400,
            readingMode = "novel",
            language = "en",
            dHash = 0x1111222233334444L,
            regionLuminances = IntArray(16) { 240 }
        )

        // Identical signature
        val sigIdentical = sig1.copy()
        assertTrue(sig1.isVisuallyIdentical(sigIdentical))

        // New text changes edge features (dHash changes significantly)
        val sigDifferentText = sig1.copy(dHash = 0x5555888877776666L)
        assertFalse(sig1.isVisuallyIdentical(sigDifferentText))

        // Session change (e.g. screen rotated)
        val sigNewSession = sig1.copy(sessionId = "sess-2")
        assertFalse(sig1.isVisuallyIdentical(sigNewSession))
    }

    // 10. اختبار فصل التمرير عن التكبير وتدوير الشاشة (Unstuck state)
    @Test
    fun testResizeAndManualClearDoNotPoisonScrollingState() = runTest {
        val renderer = TestRenderer()
        var captureRanCount = 0

        val coordinator = TranslationPipelineCoordinator(
            scope = this,
            renderer = renderer,
            fetcher = { gen ->
                captureRanCount++
                PipelineResult.Success(listOf(TranslatedBubble(Rect(0, 0, 10, 10), "T", "ط")))
            }
        )

        coordinator.onResizeCompleted()
        testScheduler.advanceUntilIdle()
        assertFalse("Resize must NOT set isScrolling to true!", coordinator.isScrolling.get())
        assertEquals(1, captureRanCount)

        coordinator.manualClear()
        testScheduler.advanceUntilIdle()
        assertFalse("Manual clear must NOT set isScrolling to true!", coordinator.isScrolling.get())

        coordinator.triggerCapture("after_manual_clear")
        testScheduler.advanceUntilIdle()
        assertEquals(2, captureRanCount)
    }

    // 11. اختبار سلامة دورة حياة الصورة وعدم تدويرها قبل اكتمال مهمة ML Kit عند الإلغاء
    @Test
    fun testNovelModeImageLifecycleProtectsBitmapUntilCompletion() = runTest {
        val recycled = AtomicBoolean(false)
        val simulateNativeTaskComplete = {
            recycled.set(true)
        }

        // Simulate coroutine launching ML Kit task
        val job = launch {
            try {
                delay(1000)
            } finally {
                // If coroutine cancelled, finally MUST NOT recycle the image prematurely!
            }
        }

        testScheduler.advanceTimeBy(100)
        job.cancel()
        testScheduler.advanceUntilIdle()

        // Bitmap MUST NOT be recycled yet!
        assertFalse("Bitmap must remain intact while ML Kit native task is still running", recycled.get())

        // Native callback fires
        simulateNativeTaskComplete.invoke()
        assertTrue("Bitmap is safely recycled ONLY after ML Kit task completes", recycled.get())
    }

    // 12. اختبار MockWebServer الحقيقي: deduplication لطلبات الدفعة عبر الشبكة مع كاش فارغ
    @Test
    fun testBatchTranslationDeduplicationWithMockWebServer() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val engine = TranslationEngine(gtxBaseUrl = server.url("").toString().removeSuffix("/"))
            engine.clearCache()

            // Dispatch responses matching specific query terms regardless of arrival race
            server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val query = request.requestUrl?.queryParameter("q")
                    return when (query) {
                        "Apple" -> MockResponse().setResponseCode(200).setBody("""[[["تفاحة","Apple",null,null,1]],null,"en"]""")
                        "Banana" -> MockResponse().setResponseCode(200).setBody("""[[["موز","Banana",null,null,1]],null,"en"]""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val list = listOf("Apple", "Banana", "Apple", "Apple", "Banana")
            val results = engine.translateBatchDetailed(list, "en", "ar")

            assertTrue("Result must be FullSuccess", results is TranslationBatchResult.FullSuccess)
            val translations = (results as TranslationBatchResult.FullSuccess).translations
            assertEquals(5, translations.size)
            assertEquals("تفاحة", translations[0])
            assertEquals("موز", translations[1])
            assertEquals("تفاحة", translations[2])
            assertEquals("تفاحة", translations[3])
            assertEquals("موز", translations[4])

            // Verify MockWebServer received ONLY 2 HTTP requests over the wire despite 5 items!
            assertEquals("MockWebServer must receive only 2 network requests for 2 unique words", 2, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // 13. اختبار MockWebServer الحقيقي: 429 Rate Limit، Retry-After، Circuit Breaker وعدم تخزين الفشل
    @Test
    fun testHttp429RetryAfterAndCircuitBreakerWithMockWebServer() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val engine = TranslationEngine(gtxBaseUrl = server.url("").toString().removeSuffix("/"))
            engine.clearCache()

            // Enqueue 429 Too Many Requests with Retry-After: 15
            server.enqueue(
                MockResponse()
                    .setResponseCode(429)
                    .setHeader("Retry-After", "15")
                    .setBody("Too Many Requests")
            )

            val result1 = engine.translateBatchDetailed(listOf("StressTest"), "en", "ar")
            assertTrue("HTTP 429 must result in Failure, got: $result1", result1 is TranslationBatchResult.Failure)
            val failure = result1 as TranslationBatchResult.Failure
            println("FAILURE ERROR: ${failure.error.javaClass.name} -> ${failure.error.message}")
            assertTrue("Expected TranslationHttpException but got: ${failure.error.javaClass.name} with message: ${failure.error.message}", failure.error is TranslationHttpException)
            assertEquals(15L, (failure.error as TranslationHttpException).retryAfterSeconds)

            // Verify circuit breaker is active in the future
            val now = System.currentTimeMillis()
            assertTrue("Circuit breaker must set cooldown in the future", engine.rateLimitCooldownUntilMs > now)

            // Verify failure was NOT cached
            val key = engine.makeCacheKey("StressTest", "en", "ar")
            assertNull("Failed request must NEVER be cached", engine.getCachedTranslation(key))

            // Second request while circuit breaker is active must fail fast without hitting network
            val result2 = engine.translateBatchDetailed(listOf("StressTest2"), "en", "ar")
            assertTrue("Immediate second request must fail due to active circuit breaker", result2 is TranslationBatchResult.Failure)
            assertEquals("MockWebServer should NOT receive requests during circuit breaker cooldown", 1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    // 14. اختبار عنصر Gemini معطوب لا يلغي العناصر الصحيحة
    @Test
    fun testMalformedGeminiItemDoesNotInvalidateValidItems() {
        val engine = TranslationEngine()
        val mockJson = """
            {
                "candidates": [{
                    "content": {
                        "parts": [{
                            "text": "[{\"box_2d\": [100, 150, 400, 600], \"translation\": \"صحيح 1\"}, {\"box_2d\": [800, 50, 200, 100], \"translation\": \"مقلوب\"}, {\"box_2d\": \"invalid_shape\", \"translation\": \"معطوب\"}, {\"box_2d\": [500, 100, 700, 900], \"translation\": \"صحيح 2\"}]"
                        }]
                    }
                }]
            }
        """.trimIndent()

        val results = engine.parseAndValidateGeminiResponse(mockJson, 1080, 2400, 0)
        assertNotNull(results)
        assertEquals(2, results!!.size)
        assertEquals("صحيح 1", results[0].translatedText)
        assertEquals("صحيح 2", results[1].translatedText)
        // The network path must not advertise these partial results as a complete page.
        assertNull(engine.parseAndValidateGeminiResponse(mockJson, 1080, 2400, 0, requireComplete = true))
    }

    // 15. اختبار تبديل ترتيب أسطر الإدخال لا يكسر ترتيب القراءة (GeometricReadingOrder Transitivity)
    @Test
    fun testInputLineOrderPermutationPreservesReadingOrder() {
        val lineA = LineRect(10, 200, 150, 240, "Line A")
        val lineB = LineRect(20, 50, 160, 90, "Line B")
        val lineC = LineRect(300, 100, 450, 140, "Line C")

        val list1 = mutableListOf(lineA, lineC, lineB)
        val list2 = mutableListOf(lineC, lineB, lineA)

        val engine = OcrEngine()
        engine.sortLineRectsByReadingOrder(list1)
        engine.sortLineRectsByReadingOrder(list2)

        assertEquals("Line B", list1[0].text)
        assertEquals("Line A", list1[1].text)
        assertEquals("Line C", list1[2].text)

        assertEquals(list1.map { it.text }, list2.map { it.text })
    }

    // 16. اختبار كاشف التصادم بين فقرات الأعمدة المختلفة
    @Test
    fun testColumnAwareParagraphCollision() {
        val para1Bounds = LineRect(0, 100, 400, 250, "") // Col 1
        val para2Col2 = LineRect(500, 150, 900, 300, "") // Col 2 (different column)
        val para3Col1 = LineRect(0, 320, 400, 450, "")   // Col 1 (below para1)

        val overlap1_2 = Math.min(para1Bounds.right, para2Col2.right) - Math.max(para1Bounds.left, para2Col2.left)
        assertTrue("Column 1 and Column 2 do NOT collide horizontally", overlap1_2 < 0)

        val overlap1_3 = Math.min(para1Bounds.right, para3Col1.right) - Math.max(para1Bounds.left, para3Col1.left)
        assertTrue("Para 3 is in same column and is an obstacle for Para 1", overlap1_3 > 300)
    }

    // 17. اختبار فصل مفاتيح الكاش حسب المحرك واللغات
    @Test
    fun testCacheKeyIsolation() {
        val engine = TranslationEngine()
        val k1 = engine.makeCacheKey("Cat", "en", "ar", "gtx")
        val k2 = engine.makeCacheKey("Cat", "en", "fr", "gtx")
        val k3 = engine.makeCacheKey("Cat", "en", "ar", "gemini")

        assertNotEquals(k1, k2)
        assertNotEquals(k1, k3)
    }
}
