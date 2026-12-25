package com.jerica.agent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull as jsonIntOrNull

/** Shared lenient JSON helpers for parsing small on-device model outputs. */
object JsonLoose {
    val json: Json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        allowTrailingComma = true
    }

    /**
     * Finds the first structurally balanced JSON object in a raw completion.
     * Handles markdown fences and prose around the object without requiring
     * the whole reply to be valid JSON.
     */
    fun firstObject(raw: String): JsonObject? = allObjects(raw).firstOrNull()

    fun allObjects(raw: String): List<JsonObject> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val results = ArrayList<JsonObject>()
        var start = text.indexOf('{')
        var attempts = 0
        while (start >= 0 && attempts < 24) {
            attempts++
            val end = findBalancedEnd(text, start)
            if (end > start) {
                val candidate = text.substring(start, end + 1)
                val parsed = runCatching { json.parseToJsonElement(candidate) }.getOrNull()
                if (parsed is JsonObject) results.add(parsed)
            }
            start = text.indexOf('{', start + 1)
        }
        if (results.isEmpty()) {
            val parsed = runCatching { json.parseToJsonElement(stripFences(text)) }.getOrNull()
            if (parsed is JsonObject) results.add(parsed)
        }
        return results
    }

    fun stripFences(raw: String): String {
        var t = raw.trim()
        if (t.startsWith("```")) {
            t = t.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
        }
        if (t.endsWith("```")) t = t.removeSuffix("```")
        return t.trim()
    }

    private fun findBalancedEnd(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }
}

fun JsonObject.stringOrNull(vararg keys: String): String? {
    for (key in keys) {
        val element = this[key] ?: continue
        val primitive = element as? JsonPrimitive ?: continue
        val content = primitive.contentOrNull ?: continue
        if (content.isNotBlank() && !primitive.isString && element.toString() == "null") continue
        return content
    }
    return null
}

fun JsonObject.rawString(vararg keys: String): String? {
    for (key in keys) {
        val element = this[key] ?: continue
        if (element is JsonPrimitive) return element.contentOrNull
    }
    return null
}

fun JsonObject.intOrNull(vararg keys: String): Int? {
    for (key in keys) {
        val element = this[key] ?: continue
        val primitive = element as? JsonPrimitive ?: continue
        primitive.jsonIntOrNull?.let { return it }
        val text = primitive.contentOrNull ?: continue
        Regex("-?\\d+").find(text)?.value?.toIntOrNull()?.let { return it }
    }
    return null
}

fun JsonObject.floatOrNull(vararg keys: String): Float? {
    for (key in keys) {
        val element = this[key] ?: continue
        val primitive = element as? JsonPrimitive ?: continue
        primitive.contentOrNull?.trim()?.toFloatOrNull()?.let { return it }
        Regex("-?\\d+(?:\\.\\d+)?").find(primitive.contentOrNull ?: "")?.value?.toFloatOrNull()?.let { return it }
    }
    return null
}

fun JsonObject.boolOrNull(vararg keys: String): Boolean? {
    for (key in keys) {
        val element = this[key] ?: continue
        val primitive = element as? JsonPrimitive ?: continue
        primitive.booleanOrNull?.let { return it }
        when (primitive.contentOrNull?.trim()?.lowercase()) {
            "true", "yes", "1", "是", "对", "完成", "通过", "done" -> return true
            "false", "no", "0", "否", "不", "未完成", "未通过", "not done" -> return false
        }
    }
    return null
}

fun JsonElement.asText(): String? = (this as? JsonPrimitive)?.contentOrNull
