package com.jerica.agent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject

data class VisionScreenObservation(
    val summary: String,
    val elements: List<PromptElement>,
    val visibleTexts: List<String>,
    val hasScrollable: Boolean,
)

/**
 * Parses the bounded pixel-coordinate description emitted by the vision model.
 * The model may hit its generation limit after emitting several complete items;
 * in that case retain the complete prefix instead of discarding the whole screen.
 */
object VisionObservationParser {
    private val json = Json {
        isLenient = true
        ignoreUnknownKeys = true
        allowTrailingComma = true
    }

    fun parse(raw: String, width: Int, height: Int, maxElements: Int = 80): VisionScreenObservation {
        require(width > 0 && height > 0) { "屏幕尺寸无效" }
        val root = parseRoot(raw)
        val rawElements = root["elements"] as? JsonArray
            ?: root["controls"] as? JsonArray
            ?: root["items"] as? JsonArray
            ?: JsonArray(emptyList())
        val seenIds = HashSet<Int>()
        val elements = ArrayList<PromptElement>()
        for ((index, value) in rawElements.withIndex()) {
            if (elements.size >= maxElements) break
            val item = value as? JsonObject ?: continue
            val center = item["center"] as? JsonObject
            val cx = item.int("center_x", "centerX", "cx", "x")
                ?: center?.int("x")
                ?: continue
            val cy = item.int("center_y", "centerY", "cy", "y")
                ?: center?.int("y")
                ?: continue
            if (cx !in 0 until width || cy !in 0 until height) continue
            var id = item.int("id", "index") ?: index
            while (!seenIds.add(id)) id++
            val role = item.string("role", "type")?.take(32)?.ifBlank { null } ?: "界面元素"
            val text = item.string("text", "label", "title")?.take(100).orEmpty()
            val desc = item.string("desc", "description", "content_description")?.take(80).orEmpty()
            val clickable = item.bool("clickable", "is_clickable") ?: (
                role.contains("按钮") || role.contains("可点击") || role.contains("图标")
            )
            elements += PromptElement(
                id = id,
                role = role,
                text = text,
                desc = desc,
                cx = cx,
                cy = cy,
                clickable = clickable,
                editable = item.bool("editable", "is_editable") ?: role.contains("输入框"),
                scrollable = item.bool("scrollable", "is_scrollable") ?: role.contains("滚动"),
                longClickable = item.bool("long_clickable", "longClickable") ?: false,
                enabled = item.bool("enabled") ?: true,
            )
        }
        val visible = (root.array("visible_texts", "visibleTexts", "texts"))
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.take(120) }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            ?.take(24)
            .orEmpty()
        val textFallback = elements.map { it.text }.filter { it.isNotBlank() }
        val visibleTexts = if (visible.isNotEmpty()) visible else textFallback
        return VisionScreenObservation(
            summary = root.string("screen_summary", "summary")?.take(500).orEmpty(),
            elements = elements,
            visibleTexts = visibleTexts.distinct().take(24),
            hasScrollable = root.bool("has_scrollable", "hasScrollable") ?: elements.any { it.scrollable },
        )
    }

    private fun parseRoot(raw: String): JsonObject {
        val start = raw.indexOf('{')
        require(start >= 0) { "视觉模型没有返回 JSON 对象" }
        val source = raw.substring(start).trim()
        val lastClose = source.lastIndexOf('}')
        if (lastClose >= 0) {
            runCatching { json.parseToJsonElement(source.substring(0, lastClose + 1)).jsonObject }
                .getOrNull()
                ?.let { return it }
        }
        val repaired = repairTruncatedObject(source)
        if (repaired != null) {
            runCatching { json.parseToJsonElement(repaired).jsonObject }
                .getOrNull()
                ?.let { return it }
        }
        throw IllegalArgumentException("视觉模型 JSON 不完整或格式错误")
    }

    /**
     * Close unfinished containers. If generation stopped inside a string/value,
     * roll back to the last comma outside strings, preserving only complete fields/items.
     */
    private fun repairTruncatedObject(source: String): String? {
        val expectedClosers = ArrayList<Char>()
        var inString = false
        var escaped = false
        var lastBoundary = -1
        var boundaryClosers: List<Char> = emptyList()

        for (i in source.indices) {
            val c = source[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> expectedClosers.add('}')
                '[' -> expectedClosers.add(']')
                '}', ']' -> {
                    if (expectedClosers.lastOrNull() == c) expectedClosers.removeAt(expectedClosers.lastIndex)
                    else return null
                }
                ',' -> {
                    lastBoundary = i
                    boundaryClosers = expectedClosers.toList()
                }
            }
        }

        val prefix: String
        val closers: List<Char>
        if (inString) {
            if (lastBoundary < 0) return null
            prefix = source.substring(0, lastBoundary).trimEnd().removeSuffix(",")
            closers = boundaryClosers
        } else {
            prefix = source.trimEnd().removeSuffix(",")
            closers = expectedClosers
        }
        if (!prefix.startsWith("{")) return null
        return prefix + closers.asReversed().joinToString("")
    }

    private fun JsonObject.string(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { key -> (this[key] as? JsonPrimitive)?.contentOrNull }

    private fun JsonObject.int(vararg keys: String): Int? =
        keys.firstNotNullOfOrNull { key -> (this[key] as? JsonPrimitive)?.intOrNull }

    private fun JsonObject.bool(vararg keys: String): Boolean? =
        keys.firstNotNullOfOrNull { key -> (this[key] as? JsonPrimitive)?.booleanOrNull }

    private fun JsonObject.array(vararg keys: String): JsonArray? =
        keys.firstNotNullOfOrNull { key -> this[key] as? JsonArray }
}
