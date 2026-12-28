package com.raad.mangatranslator.engine

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Parses the model's output across SSE events. A preview must contain a complete
 * object. The final array and STOP reason are verified separately before caching.
 */
internal class VisionStream {
    private val text = StringBuilder()
    private var quoted = false
    private var escaped = false
    private var depth = 0
    private var start = -1
    var stopped = false
        private set
    private val items = mutableListOf<JsonObject>()

    fun accept(event: String): List<JsonObject> {
        require(!stopped)
        val root = JsonParser.parseString(event).asJsonObject
        check(!root.has("error"))
        val candidate = root.getAsJsonArray("candidates")?.firstOrNull()?.asJsonObject
            ?: return emptyList()
        val before = items.size
        candidate.getAsJsonObject("content")?.getAsJsonArray("parts")?.forEach { part ->
            val obj = part.asJsonObject
            if (obj.get("thought")?.asBoolean != true) obj.get("text")?.asString?.let(::append)
        }
        candidate.get("finishReason")?.asString?.let {
            require(it == "STOP" || it == "FINISH_REASON_UNSPECIFIED")
            stopped = it == "STOP"
        }
        return if (before == items.size) emptyList() else items.drop(before)
    }

    private fun append(chunk: String) {
        require(text.length + chunk.length <= 512 * 1024)
        for (c in chunk) {
            val pos = text.length
            text.append(c)
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{' -> if (depth++ == 0) start = pos
                '}' -> {
                    require(depth > 0)
                    if (--depth == 0) {
                        require(items.size < 256)
                        items += JsonParser.parseString(text.substring(start)).asJsonObject
                    }
                }
            }
        }
    }

    fun finish(): JsonArray {
        require(stopped && !quoted && depth == 0)
        val body = text.toString().trim()
        // Some endpoints wrap otherwise valid JSON even when MIME is specified.
        // Accept exactly one complete fence. Never repair a partial array.
        val raw = when {
            body.startsWith("```json", true) && body.endsWith("```") && body.length >= 10 ->
                body.substring(7, body.length - 3).trim()
            body.startsWith("```") && body.endsWith("```") && body.length >= 6 ->
                body.substring(3, body.length - 3).trim()
            else -> body
        }
        require(raw.startsWith("[") && raw.endsWith("]"))
        val result = JsonParser.parseString(raw).asJsonArray
        require(result.size() == items.size && result.toList() == items)
        return result
    }
}
