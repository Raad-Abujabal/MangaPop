package com.raad.mangatranslator.engine

import kotlinx.coroutines.async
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

    @Test fun multilineEventsKeepValidArabicButNeverPromoteATruncatedPage() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val page = """[{"box_2d":[20,10,70,400],"translation":"أين أنت؟"}]"""
            val text = com.google.gson.Gson().toJson(page)
            val event = ": ping\r\nevent: message\r\ndata: {\"candidates\":\r\n" +
                "data: [{\"content\":{\"parts\":[{\"text\":$text}]}}]}\r\n\r\n"
            val stop = """data: {"candidates":[{"finishReason":"STOP"}]}""" + "\n\n"
            val engine = TranslationEngine()
            suspend fun read(body: String): TranslationEngine.StreamReply {
                server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(body))
                val request = Request.Builder().url(server.url("/stream")).build()
                return engine.streamVision(request, 1080, 1925, 341) {}
            }
            assertEquals("أين أنت؟", read(event + stop).items?.single()?.translatedText)
            assertNull(read(event).items)
            assertNull(read(event + stop.replace("STOP", "MAX_TOKENS")).items)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun sseFinishesAtStopWithoutWaitingForAnotherNetworkChunk() = runBlocking {
        MockWebServer().use { server ->
            val terminal = """data: {"candidates":[{"content":{"parts":[{"text":"[]"}]},"finishReason":"STOP"}]}""" + "\n"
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

    @Test fun mediumSilentUploadOnLearnedRouteVersusColdRoute() = runBlocking<Unit> {
        MockWebServer().use { server ->
            val warm = TranslationEngine()
            val cold = TranslationEngine()
            val body = ByteArray(428_693).toRequestBody()
            val url = server.url("/stream")
            suspend fun probe(engine: TranslationEngine, index: Long) =
                engine.streamVision(PageTrace(index).request(Request.Builder().url(url).post(body),
                    "vision"), 1080, 1925, 0) {}
            val page = """[{"box_2d":[20,10,70,400],"translation":"انتظر هنا"}]"""
            val quoted = com.google.gson.Gson().toJson(page)
            val event = """data: {"candidates":[{"content":{"parts":[{"text":$quoted}]},"finishReason":"STOP"}]}"""
            repeat(3) {
                server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream")
                    .setBody(event + "\n\n"))
                assertEquals(1, probe(warm, it.toLong()).items?.size)
            }
            repeat(2) {
                server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            }
            suspend fun time(engine: TranslationEngine, index: Long): Long {
                val start = System.nanoTime()
                assertNull(withTimeout(26_000) { probe(engine, index) }.items)
                return (System.nanoTime() - start) / 1_000_000
            }
            val baseline = async { time(cold, 4) }
            val candidate = async { time(warm, 5) }
            val before = baseline.await()
            val after = candidate.await()
            println("Vision silent 428693B coldMs=$before trainedMs=$after calls=${server.requestCount}")
            assertTrue("warm=$after cold=$before", after in 14_400L..18_999L && before - after >= 1_000)
            assertEquals(5, server.requestCount)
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
