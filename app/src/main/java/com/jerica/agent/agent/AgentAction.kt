package com.jerica.agent.agent

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class ActionType(val wire: String) {
    TAP("tap"),
    LONG_PRESS("long_press"),
    TYPE("type"),
    SWIPE("swipe"),
    BACK("back"),
    HOME("home"),
    RECENTS("recents"),
    NOTIFICATIONS("notifications"),
    WAIT("wait"),
    OPEN_APP("open_app"),
    OPEN_URL("open_url"),
    TAP_XY("tap_xy"),
    ASK_USER("ask_user"),
    FINISH("finish"),
}

data class AgentAction(
    val type: ActionType,
    val thought: String,
    val args: JsonObject,
    val summary: String,
    val canonicalJson: String,
    val visionHint: String? = null,
) {
    /** Identity of the action without its reasoning text, used to detect repeats. */
    val actionKey: String get() = type.wire + "|" + args.toString()
}

sealed interface ActionParseResult {
    data class Success(val action: AgentAction) : ActionParseResult
    data class Failure(val reason: String, val rawSnippet: String? = null) : ActionParseResult
}

/**
 * Parses the single-JSON-object protocol emitted by the main model. Real local
 * models occasionally wrap JSON in fences, add prose, use Chinese action names
 * or put arguments at the top level; all of those are normalised here.
 */
object ActionParser {
    private const val MAX_THOUGHT_CHARS = 1200

    private val META_KEYS = setOf(
        "thought", "thinking", "reason", "reasoning", "rationale", "analysis", "cot",
        "chain_of_thought", "想法", "思考", "分析",
        "vision_hint", "visionHint", "observe_hint", "visual_target", "识别目标", "视觉提示",
        "action", "tool", "action_type", "actionType", "tool_name", "name", "function", "tool_call",
        "args", "arguments", "parameters", "params",
    )

    private val aliases: Map<String, ActionType> = buildMap {
        fun putAll(type: ActionType, vararg names: String) = names.forEach { put(it, type) }
        putAll(
            ActionType.TAP, "tap", "click", "press", "click_element", "tap_element", "click_id",
            "click_button", "tap_button", "点击", "轻点", "点按", "单击", "点一下",
        )
        putAll(
            ActionType.LONG_PRESS, "long_press", "longpress", "long_click", "long_click_element",
            "press_long", "hold", "长按", "按住", "长点击",
        )
        putAll(
            ActionType.TYPE, "type", "input", "input_text", "type_text", "set_text", "fill", "fill_text",
            "write", "enter_text", "entertext", "输入", "输入文字", "填写", "键入", "填字",
        )
        putAll(ActionType.SWIPE, "swipe", "slide", "滑动", "滑屏", "划动")
        putAll(ActionType.BACK, "back", "go_back", "press_back", "navigate_back", "返回", "后退", "返回上一页")
        putAll(ActionType.HOME, "home", "go_home", "press_home", "go_home_screen", "主页", "主屏", "主屏幕", "桌面", "回到桌面")
        putAll(ActionType.RECENTS, "recents", "recent_apps", "app_switcher", "recent_tasks", "多任务", "最近任务", "后台")
        putAll(
            ActionType.NOTIFICATIONS, "notifications", "notification", "open_notifications",
            "pull_notifications", "notification_shade", "通知栏", "通知", "下拉通知栏",
        )
        putAll(ActionType.WAIT, "wait", "sleep", "pause", "delay", "等待", "稍等", "等一下")
        putAll(
            ActionType.OPEN_APP, "open_app", "openapp", "launch_app", "start_app", "open_application",
            "launch_application", "打开应用", "打开app", "启动应用", "启动app", "打开软件",
        )
        putAll(ActionType.OPEN_URL, "open_url", "open_link", "open_uri", "open_browser_url", "打开链接", "访问链接", "打开网址")
        putAll(ActionType.TAP_XY, "tap_xy", "click_xy", "tap_coordinate", "click_coordinate", "click_coordinates", "点击坐标")
        putAll(
            ActionType.ASK_USER, "ask_user", "ask", "ask_human", "request_user", "ask_for_help",
            "询问用户", "询问", "问用户", "向用户提问", "求助用户",
        )
        putAll(
            ActionType.FINISH, "finish", "done", "complete", "completed", "task_complete",
            "task_done", "answer", "respond", "final", "完成", "结束", "任务完成", "回答", "提交结果",
        )
    }

    private val directional: Map<String, String> = mapOf(
        "swipe_up" to "up", "slide_up" to "up", "scroll_down" to "up", "向上滑" to "up", "上滑" to "up", "向上滑动" to "up",
        "swipe_down" to "down", "slide_down" to "down", "scroll_up" to "down", "向下滑" to "down", "下滑" to "down", "向下滑动" to "down",
        "swipe_left" to "left", "slide_left" to "left", "left_swipe" to "left", "向左滑" to "left", "左滑" to "left", "向左滑动" to "left",
        "swipe_right" to "right", "slide_right" to "right", "right_swipe" to "right", "向右滑" to "right", "右滑" to "right", "向右滑动" to "right",
        "scroll" to "up", "滚动" to "up",
    )

    fun parse(raw: String): ActionParseResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ActionParseResult.Failure("模型返回了空内容")
        val objects = JsonLoose.allObjects(trimmed)
        if (objects.isEmpty()) {
            return ActionParseResult.Failure("没有找到合法的 JSON 对象", trimmed.take(180))
        }
        val preferred = objects.firstOrNull { obj ->
            obj.containsKey("action") || obj.containsKey("tool") || obj.containsKey("action_type") ||
                obj.containsKey("actionType") || obj.containsKey("tool_name") || obj.containsKey("function")
        } ?: objects.first()
        return parseObject(preferred, trimmed)
    }

    private fun parseObject(root: JsonObject, raw: String): ActionParseResult {
        val nested = (root["action"] as? JsonObject)
            ?: (root["tool"] as? JsonObject)
            ?: (root["tool_call"] as? JsonObject)
            ?: (root["function"] as? JsonObject)

        val rawName: String?
        val nestedArgs: JsonObject?
        if (nested != null) {
            rawName = nested.rawString("name", "action", "tool", "type", "tool_name")
            nestedArgs = (nested["args"] as? JsonObject)
                ?: (nested["arguments"] as? JsonObject)
                ?: (nested["parameters"] as? JsonObject)
                ?: (nested["params"] as? JsonObject)
        } else {
            rawName = root.rawString("action", "tool", "action_type", "actionType", "tool_name", "name")
            nestedArgs = null
        }
        if (rawName.isNullOrBlank()) {
            return ActionParseResult.Failure("JSON 缺少 action 字段", raw.take(180))
        }

        val thought = (root.rawString("thought", "thinking", "reason", "reasoning", "rationale", "analysis", "cot", "chain_of_thought", "想法", "思考", "分析") ?: "")
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .map { it.replace(Regex("[\\t ]+"), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .take(MAX_THOUGHT_CHARS)

        val topExtras = buildJsonObject {
            root.forEach { (k, v) -> if (k !in META_KEYS) put(k, v) }
        }
        val explicitArgs = nestedArgs
            ?: (root["args"] as? JsonObject)
            ?: (root["arguments"] as? JsonObject)
            ?: (root["parameters"] as? JsonObject)
            ?: (root["params"] as? JsonObject)
        val args = buildJsonObject {
            topExtras.forEach { (k, v) -> put(k, v) }
            explicitArgs?.forEach { (k, v) -> put(k, v) }
        }

        val normalizedName = rawName.trim().lowercase()
            .replace(Regex("[\\s\\-]+"), "_")
            .trim('_')
            .replace(Regex("_+"), "_")

        val impliedDirection = directional[normalizedName]
        val type = aliases[normalizedName]
            ?: if (impliedDirection != null) ActionType.SWIPE else null
        if (type == null) {
            return ActionParseResult.Failure("不支持的动作「${rawName.trim().take(30)}」", raw.take(180))
        }

        val visionHint = root.rawString("vision_hint", "visionHint", "observe_hint", "visual_target", "识别目标", "视觉提示")
            ?.trim()?.take(180)?.takeIf { it.isNotBlank() }

        val result = when (type) {
            ActionType.TAP -> {
                val id = args.intOrNull("id", "element_id", "elementId", "element", "index", "target", "target_id", "node_id", "编号")
                    ?: return ActionParseResult.Failure("tap 缺少元素编号 id")
                success(type, thought, buildJsonObject { put("id", id) })
            }

            ActionType.LONG_PRESS -> {
                val id = args.intOrNull("id", "element_id", "elementId", "element", "index", "target", "target_id", "node_id", "编号")
                    ?: return ActionParseResult.Failure("long_press 缺少元素编号 id")
                val duration = (args.intOrNull("duration_ms", "durationMs", "ms", "duration", "time") ?: 700).coerceIn(300, 3000)
                success(type, thought, buildJsonObject {
                    put("id", id)
                    put("duration_ms", duration)
                })
            }

            ActionType.TYPE -> {
                val id = args.intOrNull("id", "element_id", "elementId", "element", "index", "target", "target_id", "node_id", "编号")
                    ?: return ActionParseResult.Failure("type 缺少输入框编号 id")
                val text = args.rawString("text", "value", "content", "input", "input_text", "文字", "内容")
                    ?: return ActionParseResult.Failure("type 缺少要输入的文字 text")
                if (text.length > 4000) return ActionParseResult.Failure("type 的 text 过长（最多 4000 字）")
                val submit = args.boolOrNull("submit", "enter", "press_enter", "ime_enter") ?: false
                success(type, thought, buildJsonObject {
                    put("id", id)
                    put("text", text)
                    put("submit", submit)
                })
            }

            ActionType.SWIPE -> {
                val rawDirection = args.rawString("direction", "dir", "方向") ?: impliedDirection ?: "up"
                val direction = normalizeDirection(rawDirection)
                    ?: return ActionParseResult.Failure("swipe 的 direction 必须是 up/down/left/right")
                var distance = args.floatOrNull("distance", "ratio", "amount", "distance_ratio", "比例") ?: 0.45f
                if (distance > 1f) distance /= 100f
                distance = distance.coerceIn(0.15f, 0.85f)
                success(type, thought, buildJsonObject {
                    put("direction", direction)
                    put("distance", (Math.round(distance * 100f) / 100f))
                })
            }

            ActionType.WAIT -> {
                var ms = args.intOrNull("ms", "milliseconds", "duration_ms", "durationMs", "duration", "time", "等待时间")
                if (ms == null) {
                    val seconds = args.floatOrNull("seconds", "sec", "秒")
                    if (seconds != null) ms = (seconds * 1000).toInt()
                }
                ms = (ms ?: 800).coerceIn(100, 5000)
                success(type, thought, buildJsonObject { put("ms", ms) })
            }

            ActionType.OPEN_APP -> {
                val pkg = args.rawString("package", "package_name", "pkg", "packageName", "包名")?.trim().orEmpty()
                val name = args.rawString("name", "app", "app_name", "appName", "application", "label", "应用", "应用名")?.trim().orEmpty()
                if (pkg.isBlank() && name.isBlank()) {
                    return ActionParseResult.Failure(
                        "open_app 需要 name（应用名）或 package（包名）",
                        raw.take(240),
                    )
                }
                success(type, thought, buildJsonObject {
                    if (pkg.isNotBlank()) put("package", pkg)
                    if (name.isNotBlank()) put("name", name)
                })
            }

            ActionType.OPEN_URL -> {
                var url = args.rawString("url", "uri", "link", "address", "链接")?.trim().orEmpty()
                if (url.isBlank()) return ActionParseResult.Failure("open_url 缺少 url")
                if (!url.contains("://")) url = "https://$url"
                val scheme = url.substringBefore("://").lowercase()
                if (scheme != "http" && scheme != "https") {
                    return ActionParseResult.Failure("open_url 只支持 http/https 链接")
                }
                success(type, thought, buildJsonObject { put("url", url) })
            }

            ActionType.TAP_XY -> {
                val x = args.intOrNull("x", "X", "横坐标") ?: return ActionParseResult.Failure("tap_xy 缺少 x")
                val y = args.intOrNull("y", "Y", "纵坐标") ?: return ActionParseResult.Failure("tap_xy 缺少 y")
                success(type, thought, buildJsonObject {
                    put("x", x)
                    put("y", y)
                })
            }

            ActionType.ASK_USER -> {
                val question = args.rawString("question", "message", "prompt", "text", "问题")?.trim().orEmpty()
                if (question.isBlank()) return ActionParseResult.Failure("ask_user 缺少 question")
                success(type, thought, buildJsonObject { put("question", question.take(500)) })
            }

            ActionType.FINISH -> {
                val summary = args.rawString("summary", "answer", "message", "result", "report", "response", "总结", "结果")
                    ?.trim()?.takeIf { it.isNotBlank() }
                    ?: thought.takeIf { it.isNotBlank() }
                    ?: "任务已结束。"
                success(type, thought, buildJsonObject { put("summary", summary.take(2000)) })
            }

            ActionType.BACK, ActionType.HOME, ActionType.RECENTS, ActionType.NOTIFICATIONS ->
                success(type, thought, buildJsonObject { })
        }
        return if (result is ActionParseResult.Success) {
            result.copy(action = result.action.copy(visionHint = visionHint))
        } else {
            result
        }
    }

    private fun success(type: ActionType, thought: String, args: JsonObject): ActionParseResult.Success {
        val canonical = buildJsonObject {
            put("thought", thought)
            put("action", type.wire)
            put("args", args)
        }.toString()
        return ActionParseResult.Success(
            AgentAction(
                type = type,
                thought = thought,
                args = args,
                summary = describe(type, args),
                canonicalJson = canonical,
            ),
        )
    }

    private fun normalizeDirection(raw: String): String? {
        return when (raw.trim().lowercase()) {
            "up", "上", "向上", "顶部", "上滑", "向上滑", "向上滑动" -> "up"
            "down", "下", "向下", "底部", "下滑", "向下滑", "向下滑动" -> "down"
            "left", "左", "向左", "左滑", "向左滑", "向左滑动" -> "left"
            "right", "右", "向右", "右滑", "向右滑", "向右滑动" -> "right"
            else -> null
        }
    }

    fun describe(type: ActionType, args: JsonObject): String {
        val id = args.intOrNull("id")
        return when (type) {
            ActionType.TAP -> "点击元素 [$id]"
            ActionType.LONG_PRESS -> "长按元素 [$id]"
            ActionType.TYPE -> {
                val text = (args.rawString("text") ?: "").replace(Regex("\\s+"), " ").let {
                    if (it.length > 22) it.take(22) + "…" else it
                }
                val submit = if (args.boolOrNull("submit") == true) " 并提交" else ""
                "在 [$id] 输入「$text」$submit"
            }

            ActionType.SWIPE -> {
                val direction = args.rawString("direction") ?: "up"
                val word = when (direction) {
                    "up" -> "上滑"
                    "down" -> "下滑"
                    "left" -> "左滑"
                    else -> "右滑"
                }
                "${word}屏幕"
            }

            ActionType.BACK -> "返回上一页"
            ActionType.HOME -> "回到桌面"
            ActionType.RECENTS -> "打开最近任务"
            ActionType.NOTIFICATIONS -> "打开通知栏"
            ActionType.WAIT -> "等待 ${args.intOrNull("ms") ?: 800} 毫秒"
            ActionType.OPEN_APP -> {
                val name = args.rawString("name")
                val pkg = args.rawString("package")
                if (!name.isNullOrBlank()) "打开应用「$name」" else "打开应用 $pkg"
            }

            ActionType.OPEN_URL -> "打开链接 ${args.rawString("url")?.take(48).orEmpty()}"
            ActionType.TAP_XY -> "点击坐标 (${args.intOrNull("x")}, ${args.intOrNull("y")})"
            ActionType.ASK_USER -> "询问用户"
            ActionType.FINISH -> "完成任务"
        }
    }
}
