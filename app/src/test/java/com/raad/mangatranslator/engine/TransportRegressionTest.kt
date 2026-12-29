package com.raad.mangatranslator.engine

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class TransportRegressionTest {
    @Test fun scriptFallbackRequiresScriptEvidence() {
        assertTrue(AutoScript.matches("ko", "잠깐만 기다려 주세요."))
        assertTrue(AutoScript.matches("ja", "明日また会いましょう。"))
        assertFalse(AutoScript.matches("ja", "잠깐만"))
        assertFalse(AutoScript.matches("ko", "明日"))
        for (lang in AutoScript.retryOrder) assertFalse(AutoScript.matches(lang, "0123 | -- [ ] ..."))
    }

    @Test fun offlineBatchIsBoundedAndRemainsRetryable() = runBlocking {
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            attempts.incrementAndGet()
            throw IOException("offline fixture")
        }.build()
        val engine = TranslationEngine(httpClient = client, enableSingleRequestCoalescing = true)
        val result = withTimeout(6000) { engine.translateBatchDetailed(List(8) { "balloon $it" }) }
        assertTrue(result is TranslationBatchResult.Failure)
        assertEquals(3, attempts.get())
        assertEquals(0, engine.getCacheSize())
    }

    @Test fun sseFinishesAtStopWithoutWaitingForAnotherNetworkChunk() = runBlocking {
        MockWebServer().use { server ->
            val terminal = """data: {"candidates":[{"content":{"parts":[{"text":"[]"}]},"finishReason":"STOP"}]}""" + "\n\n"
            val padding = ": " + "x".repeat(5000)
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                .setBody(terminal + padding)
                .throttleBody(terminal.length.toLong(), 4, java.util.concurrent.TimeUnit.SECONDS))
            val request = Request.Builder().url(server.url("/stream")).build()
            val result = withTimeout(2000) { TranslationEngine().streamVision(request, 100, 100, 0) { fail() } }
            assertNotNull(result.items)
            assertTrue(result.items!!.isEmpty())
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun stalledVisionEndsAfterUploadWithNoSecondRequest() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            val trace = PageTrace(1L)
            val request = trace.request(Request.Builder().url(server.url("/stream"))
                .post(ByteArray(76_000).toRequestBody()), "vision")
            val begin = System.nanoTime()
            val result = withTimeout(19_000) {
                TranslationEngine().streamVision(request, 100, 100, 0) { fail() }
            }
            val elapsed = (System.nanoTime() - begin) / 1_000_000
            println("Vision after silent upload $elapsed ms")
            assertTrue(elapsed in 14_400L..18_999L)
            assertNull(result.items)
            assertEquals(1, server.requestCount)
        }
    }
}
