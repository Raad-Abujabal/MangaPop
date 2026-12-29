package com.raad.mangatranslator.engine

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class GeminiTextPipelineTest {
    private fun reply(values: List<String>): String {
        val array = JsonArray().apply { values.forEach { add(it) } }
        return JsonObject().apply {
            add("candidates", JsonArray().apply { add(JsonObject().apply {
                add("content", JsonObject().apply { add("parts", JsonArray().apply {
                    add(JsonObject().apply { addProperty("text", array.toString()) })
                }) })
            }) })
        }.toString()
    }

    @Test fun textOnlyBatchPreservesOrderDeduplicatesAndCaches() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(reply(listOf("مرحبا", "عالم"))))
            val engine = TranslationEngine(geminiBaseUrl = server.url("/").toString())
            val source = listOf("Hello", "World", "Hello")
            val result = engine.translateNovelWithGemini(source, "en", "fake-test-key")
            assertEquals(listOf("مرحبا", "عالم", "مرحبا"), result?.translations)
            val request = server.takeRequest()
            val body = request.body.readUtf8()
            assertTrue(body.contains("Hello"))
            assertFalse(body.contains("inline_data"))
            assertEquals(result?.translations, engine.translateNovelWithGemini(source, "en", "fake-test-key")?.translations)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun malformedOrIncompleteReplyFallsBackWithoutCaching() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody(reply(listOf("واحد"))))
            val engine = TranslationEngine(geminiBaseUrl = server.url("/").toString())
            assertNull(engine.translateNovelWithGemini(listOf("One", "Two"), "en", "fake-test-key"))
            assertEquals(0, engine.getCacheSize())
        }
    }

    @Test fun delayedProviderCancelsWithoutWritingLateResults() = runBlocking {
        MockWebServer().use { server ->
            val slow = MockResponse().setBody(reply(listOf("متأخر")))
                .setHeadersDelay(4, java.util.concurrent.TimeUnit.SECONDS)
            server.enqueue(slow)
            val engine = TranslationEngine(geminiBaseUrl = server.url("/").toString())
            val start = System.nanoTime()
            val result = kotlinx.coroutines.withTimeoutOrNull(TextRouteBackoff().requestBudgetMs(1, 4)) {
                engine.translateNovelWithGemini(listOf("late"), "en", "fixture")
            }
            val ms = (System.nanoTime() - start) / 1_000_000
            println("Stalled text cancelled after $ms ms")
            assertNull(result)
            assertTrue(ms in 2400L..4800L)
            assertEquals(1, server.requestCount)
            assertEquals(0, engine.getCacheSize())
        }
    }

    @Test fun quotaFailureDoesNotAmplifyProviderWork() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "10"))
            val engine = TranslationEngine(geminiBaseUrl = server.url("/").toString())
            repeat(3) { assertNull(engine.translateNovelWithGemini(listOf("late"), "en", "fixture")) }
            assertEquals(1, server.requestCount)
        }
    }
}
