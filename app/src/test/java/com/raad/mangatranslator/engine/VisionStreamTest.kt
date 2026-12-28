package com.raad.mangatranslator.engine

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class VisionStreamTest {
    private val item = """{"box_2d":[10,20,30,40],"translation":"قال: \"أهلاً } بك\""}"""
    private fun event(chunk: String, stop: String? = null): String {
        val finish = stop?.let { ""","finishReason":"$it"""" } ?: ""
        return """{"candidates":[{"content":{"parts":[{"text":${Gson().toJson(chunk)}}]}$finish}]}"""
    }
    @Test fun everySplitPointPreservesArabicEscapesAndOrder() {
        val body = "[$item,$item]"
        for (cut in 0..body.length) {
            val stream = VisionStream()
            val first = stream.accept(event(body.substring(0, cut)))
            val rest = stream.accept(event(body.substring(cut), "STOP"))
            assertEquals(2, first.size + rest.size)
            assertEquals(2, stream.finish().size())
        }
    }
    @Test fun previewBeforeEndDoesNotRequireClosingArray() {
        val s = VisionStream()
        assertEquals(1, s.accept(event("[$item,")).size)
        assertTrue(runCatching { s.finish() }.isFailure)
        assertEquals(1, s.accept(event("$item]", "STOP")).size)
        assertEquals(2, s.finish().size())
    }
    @Test fun incompleteOrTruncatedOutputIsNotACompletePage() {
        listOf(null,"MAX_TOKENS","SAFETY").forEach { reason ->
            assertTrue(runCatching {
                val s = VisionStream()
                s.accept(event("[$item]", reason))
                s.finish()
            }.isFailure)
        }
        val broken = VisionStream()
        broken.accept(event("[$item", "STOP"))
        assertTrue(runCatching { broken.finish() }.isFailure)
    }
}
