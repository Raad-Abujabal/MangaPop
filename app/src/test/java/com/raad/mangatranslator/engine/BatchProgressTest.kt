package com.raad.mangatranslator.engine

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class BatchProgressTest {
    private fun engine(server: MockWebServer, batch: Boolean = true) = TranslationEngine(
        gtxBaseUrl = server.url("/").toString().trimEnd('/'), enableSingleRequestCoalescing = batch
    )
    @Test fun progressPreservesPositionsAndDeduplicates() = runBlocking {
        MockWebServer().use { s ->
            s.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val text = request.requestUrl!!.queryParameter("q")
                    return MockResponse().setBody("""[[["$text"]]]""")
                        .setBodyDelay(if (text == "slow") 380L else 0L, TimeUnit.MILLISECONDS)
                }
            }
            val previews = mutableListOf<List<String?>>()
            val result = engine(s, false).translateBatchDetailed(listOf("slow", "quick", "quick")) {
                previews += it
            }
            assertEquals(listOf(null,"quick","quick"), previews.first())
            assertEquals(listOf("slow","quick","quick"), (result as TranslationBatchResult.FullSuccess).translations)
            assertEquals(2, s.requestCount)
        }
    }
    @Test fun malformedDelimiterDoesNotMisalignBubbles() = runBlocking {
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody("""[[["one result"]]]"""))
            repeat(2) { s.enqueue(MockResponse().setBody("""[[["ok"]]]""")) }
            val engine = engine(s)
            assertEquals(listOf("ok","ok"), engine.translateBatchFree(listOf("A","B")))
            assertEquals(3, s.requestCount)
            assertEquals(listOf("ok","ok"), engine.translateBatchFree(listOf("A","B")))
            assertEquals(3, s.requestCount)
        }
    }
    @Test fun disconnectedOrRefusedBatchDoesNotMultiplyRequests() = runBlocking {
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setResponseCode(403))
            val result = engine(s).translateBatchDetailed(List(8) { "test$it" })
            assertTrue(result is TranslationBatchResult.Failure)
            assertEquals(1, s.requestCount)
        }
    }
    @Test fun slowVisionCancellationDoesNotFillCache() = runBlocking {
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setHeadersDelay(1, TimeUnit.SECONDS))
            val engine = engine(s)
            val request = Request.Builder().url(s.url("/")).build()
            val result = withTimeoutOrNull(200) { engine.streamVision(request, 100, 100, 0) { fail() } }
            assertNull(result)
            assertEquals(0, engine.getCacheSize())
        }
    }
    @Test fun geminiThrottlingDoesNotDisableGoogle() = runBlocking {
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After","20"))
            s.enqueue(MockResponse().setBody("""[[["ok"]]]"""))
            val engine = engine(s)
            val request = Request.Builder().url(s.url("/")).build()
            assertNull(engine.streamVision(request, 100, 100, 0) { fail() }.items)
            assertEquals(listOf("ok"), engine.translateBatchFree(listOf("test")))
            assertEquals(2, s.requestCount)
        }
    }

    @Test fun indexedDensePagePreservesUnicodeAndUsesOneRequest() = runBlocking {
        val sources = listOf("Hello there", "明日また会いましょう。", "잠깐만 기다려 주세요.", "Wait!",
            "Go now", "Are you sure?", "A name: Noor", "Look at 12", "Oh no!", "Come back",
            "That is enough", "See you soon")
        val expected = listOf("مرحبًا", "لنلتقِ غدًا", "انتظر قليلًا", "انتظر!",
            "اذهب الآن", "هل أنت متأكد؟", "اسم: نور", "انظر إلى 12", "يا للأسف!", "عُد",
            "هذا يكفي", "أراك قريبًا")
        val gson = com.google.gson.Gson()
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody(gson.toJson(listOf(listOf(listOf(
                TranslationEngine.encodeBatch(expected)
            ))))))
            val engine = engine(s)
            val result = engine.translateBatchFree(sources)
            assertEquals(expected, result)
            assertEquals(1, s.requestCount)
            assertEquals(TranslationEngine.encodeBatch(sources), s.takeRequest().requestUrl!!.queryParameter("q"))
            assertEquals(expected, engine.translateBatchFree(sources))
            assertEquals(1, s.requestCount)
        }
    }

    @Test fun reorderedOrDuplicatedMarkersAreRejectedEvenWithCorrectCount() {
        assertEquals(listOf("أ", "ب", "ج"), TranslationEngine.decodeBatch(
            "أ\n|||MP_SEP_1|||\nب\n|||MP_SEP_2|||\nج", 3))
        assertNull(TranslationEngine.decodeBatch("أ|||MP_SEP_2|||ب|||MP_SEP_1|||ج", 3))
        assertNull(TranslationEngine.decodeBatch("أ|||MP_SEP_1|||ب|||MP_SEP_1|||ج", 3))
        assertNull(TranslationEngine.decodeBatch("أ|||MP_SEP_1|||ب MP_SEP_2|||MP_SEP_2|||ج", 3))
        assertNull(TranslationEngine.decodeBatch("أ|||MP_SEP_1||| |||MP_SEP_2|||ج", 3))
    }

    @Test fun corruptedDenseBatchRetriesIndividualPositionsAndNeverCachesCorruptReply() = runBlocking {
        val texts = listOf("first", "second", "third")
        val expected = mapOf("first" to "الأول", "second" to "الثاني", "third" to "الثالث")
        val gson = com.google.gson.Gson()
        MockWebServer().use { s ->
            s.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val q = request.requestUrl!!.queryParameter("q").orEmpty()
                    val translated = if (q.contains("MP_SEP_")) "خاطئ|||MP_SEP_2|||خاطئ|||MP_SEP_1|||خاطئ"
                        else expected.getValue(q)
                    return MockResponse().setBody(gson.toJson(listOf(listOf(listOf(translated)))))
                }
            }
            val engine = engine(s)
            val expectedValues = texts.map { expected.getValue(it) }
            assertEquals(expectedValues, engine.translateBatchFree(texts))
            assertEquals(4, s.requestCount)
            assertEquals(expectedValues, engine.translateBatchFree(texts))
            assertEquals(4, s.requestCount)
        }
    }

    @Test fun indexedRouteDoesNotReuseOldUnverifiedBatchCache() = runBlocking {
        val source = "This is a sufficiently long source sentence."
        MockWebServer().use { s ->
            s.enqueue(MockResponse().setBody("""[[["صحيح"]]]"""))
            val engine = engine(s)
            engine.putCachedTranslation(engine.makeCacheKey(source,"auto","ar"), "ترجمة مشوهة")
            assertEquals(listOf("صحيح"), engine.translateBatchFree(listOf(source)))
            assertEquals(1, s.requestCount)
            assertEquals(listOf("صحيح"), engine.translateBatchFree(listOf(source)))
            assertEquals(1, s.requestCount)
        }
    }
}
