package com.jerica.agent.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class VisionScreenObservation(
    val summary: String,
    val elements: List<PromptElement>,
    val visibleTexts: List<String>,
    val hasScrollable: Boolean,
)

/** Parses the vision model's bounded, pixel-coordinate screen description. */
object VisionObservationParser {
    private val json = Json { isLenient = true; ignoreUnknownKeys = true }

    fun parse(raw: String, width: Int, height: Int, maxElements: Int = 80): VisionScreenObservation {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        require(start >= 0 && end > start) { "视觉模型没有返回 JSON 对象" }
        val root = json.parseToJsonElement(raw.substring(start, end + 1)).jsonObject
        val rawElements = root["elements"] as? JsonArray
            ?: root["controls"] as? JsonArray
            ?: JsonArray(emptyList())
        val seenIds = HashSet<Int>()
        val elements = ArrayList<PromptElement>()
        for ((index, value) in rawElements.withIndex()) {
            if (elements.size >= maxElements) break
            val item = value as? JsonObject ?: continue
            val center = item["center"] as? JsonObject
            val cx = item.int("center_x")
                ?: item.int("cx")
                ?: center?.int("x")
                ?: continue
            val cy = item.int("center_y")
                ?: item.int("cy")
                ?: center?.int("y")
                ?: continue
            if (cx !in 0 until width || cy !in 0 until height) continue
            var id = item.int("id") ?: index
            while (!seenIds.add(id)) id++
            val role = item.string("role")?.take(32)?.ifBlank { null } ?: "界面元素"
            val text = item.string("text")?.take(100).orEmpty()
            val desc = item.string("desc")?.take(80).orEmpty()
            val clickable = item.bool("clickable") ?: (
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
                editable = item.bool("editable") ?: role.contains("输入框"),
                scrollable = item.bool("scrollable") ?: role.contains("滚动"),
                longClickable = item.bool("long_clickable") ?: false,
                enabled = item.bool("enabled") ?: true,
            )
        }
        val visible = (root["visible_texts"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.take(120) }
            ?.distinct()
            ?.take(100)
            .orEmpty()
        return VisionScreenObservation(
            summary = root.string("screen_summary")?.take(500).orEmpty(),
            elements = elements,
            visibleTexts = visible,
            hasScrollable = root.bool("has_scrollable") ?: elements.any { it.scrollable },
        )
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
