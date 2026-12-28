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
}
