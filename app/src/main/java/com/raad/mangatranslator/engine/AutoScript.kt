package com.raad.mangatranslator.engine

/** Bounded fallback for an empty Latin scan. Explicit script selection bypasses this. */
internal object AutoScript {
    val retryOrder = listOf("ko", "ja")

    // Count distinctive script evidence, not just the first recognizer to
    // produce a plausible glyph. Han characters alone are ambiguous.
    fun evidence(script: String, texts: List<String>): Int {
        val text = texts.joinToString("")
        val distinctive = when (script) {
            "ko" -> text.filter { it in '\uAC00'..'\uD7A3' }
            "ja" -> text.filter { it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FA' }
            else -> ""
        }
        val han = if (script == "ja") text.count { it in '\u4E00'..'\u9FFF' } else 0
        return distinctive.length * 2 + distinctive.toSet().size + han
    }

    fun matches(script: String, text: String): Boolean = when (script) {
        "ko" -> text.any { it in '\uAC00'..'\uD7A3' }
        "ja" -> text.any { it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FA' || it in '\u4E00'..'\u9FFF' }
        else -> false
    }
}
