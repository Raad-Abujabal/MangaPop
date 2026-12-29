package com.raad.mangatranslator.engine

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okio.BufferedSource

/** One SSE event may contain multiple data fields. Join them with the required
 * newline before decoding the provider envelope. Never repair generated JSON. */
internal fun BufferedSource.nextVisionEvent(recordParse: (Long) -> Unit): JsonObject? {
    fun decode(value: String): JsonObject {
        val start = System.nanoTime()
        return try { JsonParser.parseString(value).asJsonObject }
        finally { recordParse(System.nanoTime() - start) }
    }
    var joined: StringBuilder? = null
    while (true) {
        val line = readUtf8Line() ?: break
        if (line.isEmpty()) {
            if (joined != null) break
            continue
        }
        if (!line.startsWith("data:")) continue
        val part = line.substring(5).trim()
        if (joined == null && part.isEmpty()) continue
        if (joined == null && part == "[DONE]") return null
        require((joined?.length ?: 0) + part.length <= 4 * 1024 * 1024)
        if (joined == null) {
            // A complete single-line STOP must finish even if the provider
            // pauses before sending the blank line or closing the connection.
            if (part.endsWith('}')) {
                try { return decode(part) }
                catch (_: com.google.gson.JsonSyntaxException) { /* may end at a nested object */ }
            }
            joined = StringBuilder(part)
        } else {
            joined.append('\n').append(part)
        }
    }
    return joined?.let { decode(it.toString()) }
}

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

    fun accept(event: String): List<JsonObject> = accept(JsonParser.parseString(event).asJsonObject)

    fun accept(root: JsonObject): List<JsonObject> {
        require(!stopped)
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
