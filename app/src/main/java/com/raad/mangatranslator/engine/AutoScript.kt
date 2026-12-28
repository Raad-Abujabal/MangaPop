package com.raad.mangatranslator.engine

/** Bounded fallback for an empty Latin scan. Explicit script selection bypasses this. */
internal object AutoScript {
    val retryOrder = listOf("ko", "ja")

    fun matches(script: String, text: String): Boolean = when (script) {
        "ko" -> text.any { it in '\uAC00'..'\uD7A3' }
        "ja" -> text.any { it in '\u3041'..'\u3096' || it in '\u30A1'..'\u30FA' || it in '\u4E00'..'\u9FFF' }
        else -> false
    }
}
