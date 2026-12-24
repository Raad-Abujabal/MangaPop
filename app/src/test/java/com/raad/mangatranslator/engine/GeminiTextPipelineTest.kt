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
}
