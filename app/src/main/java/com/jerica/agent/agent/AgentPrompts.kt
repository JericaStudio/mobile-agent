package com.jerica.agent.agent

import com.jerica.agent.model.ChatMessage

/** A pure, Android-free representation of one on-screen element. */
data class PromptElement(
    val id: Int,
    val role: String,
    val text: String = "",
    val desc: String = "",
    val states: List<String> = emptyList(),
    val cx: Int = 0,
    val cy: Int = 0,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val checkable: Boolean = false,
    val longClickable: Boolean = false,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    val selected: Boolean = false,
    val checked: Boolean = false,
)

object AgentPrompts {
    /** Upper bound for one primary-model reply; actions should be concise JSON. */
    const val PRIMARY_MAX_NEW_TOKENS = 512

    /**
     * Keeps local inference responsive while reserving enough room for a short
     * action rationale, the JSON arguments, or a concise final answer.
     */
    fun primaryReplyTokens(contextSize: Int): Int = when {
        contextSize >= 3072 -> PRIMARY_MAX_NEW_TOKENS
        contextSize >= 2048 -> 384
        else -> 256
    }.coerceAtMost((contextSize - 384).coerceAtLeast(128))

    private fun String.oneLine(max: Int): String =
        replace(Regex("[\\r\\n\\t]+"), " ").replace(Regex(" {2,}"), " ").trim().let { if (it.length > max) it.take(max) + "…" else it }

    private fun String.inline(max: Int): String =
        replace("\"", "”").replace(Regex("[\\r\\n\\t]+"), " ").replace(Regex(" {2,}"), " ").trim()
            .let { if (it.length > max) it.take(max) + "…" else it }

    private fun stateLabels(e: PromptElement): List<String> {
        val out = LinkedHashSet<String>()
        out.addAll(e.states)
        if (!e.enabled && "不可用" !in out) out.add("不可用")
        if (e.checkable && out.none { it == "已勾选" || it == "未勾选" }) {
            out.add(if (e.checked) "已勾选" else "未勾选")
        }
        if (e.selected && "已选中" !in out) out.add("已选中")
        if (e.focused && "输入中" !in out && "聚焦" !in out) {
            out.add(if (e.editable) "输入中" else "聚焦")
        }
        return out.toList()
    }

    private fun attributeLabels(e: PromptElement): List<String> {
        val out = ArrayList<String>(3)
        if (e.clickable && e.role != "可点击" && e.role != "可长按") out.add("可点击")
        if (e.editable) out.add("可输入")
        if (e.scrollable) out.add("可滚动")
        if (e.longClickable && e.role != "可长按") out.add("可长按")
        if (e.checkable) out.add("可勾选")
        return out
    }

    private fun appendStateAndAttrs(sb: StringBuilder, e: PromptElement) {
        val states = stateLabels(e)
        if (states.isNotEmpty()) sb.append("（").append(states.joinToString("，")).append("）")
        val attrs = attributeLabels(e)
        if (attrs.isNotEmpty()) sb.append('[').append(attrs.joinToString("，")).append(']')
    }

    fun formatElement(e: PromptElement): String {
        val sb = StringBuilder("[${e.id}] ${e.role}")
        if (e.role != "密码输入框") {
            val t = e.text.inline(60)
            if (t.isNotEmpty()) sb.append(" \"").append(t).append('"')
        }
        val d = e.desc.inline(40)
        if (d.isNotEmpty() && (e.role == "密码输入框" || d != e.text.inline(60))) {
            sb.append(" desc=\"").append(d).append('"')
        }
        appendStateAndAttrs(sb, e)
        sb.append(" @(").append(e.cx).append(',').append(e.cy).append(')')
        return sb.toString()
    }

    fun formatElementCompact(e: PromptElement): String {
        val sb = StringBuilder("[${e.id}] ${e.role}")
        if (e.role != "密码输入框") {
            val t = e.text.inline(36)
            if (t.isNotEmpty()) sb.append(" \"").append(t).append('"')
        }
        val d = e.desc.inline(24)
        if (d.isNotEmpty() && (e.role == "密码输入框" || d != e.text.inline(36))) {
            sb.append(" desc=\"").append(d).append('"')
        }
        appendStateAndAttrs(sb, e)
        return sb.toString()
    }

    /**
     * Fits elements into a character budget for a secondary-model prompt.
     * Returns the kept lines and how many elements were omitted.
     */
    fun compactElementsForSecondary(
        elements: List<PromptElement>,
        maxElements: Int = 70,
        maxChars: Int = 3500,
    ): Pair<List<String>, Int> {
        val lines = ArrayList<String>()
        var used = 0
        for (e in elements) {
            if (lines.size >= maxElements) break
            val line = formatElementCompact(e)
            if (lines.isNotEmpty() && used + line.length + 1 > maxChars) break
            lines.add(line)
            used += line.length + 1
        }
        return lines to (elements.size - lines.size)
    }

    /**
     * Replaces old interaction turns with one compact summary while keeping
     * the system prompt, original task, and newest two interaction pairs.
     * Call only when the prompt is over budget; the returned history should be
     * persisted by the caller so its prefix remains stable on later turns.
     */
    fun compactConversationHistory(
        messages: List<ChatMessage>,
        keepRecentMessages: Int = 4,
        maxSummaryChars: Int = 900,
    ): List<ChatMessage> {
        if (messages.size <= 2 + keepRecentMessages) return messages
        val keepCount = keepRecentMessages.coerceAtLeast(2)
        val keepFrom = (messages.size - keepCount).coerceAtLeast(2)
        if (keepFrom <= 2) return messages

        val oldMessages = messages.subList(2, keepFrom)
        val summaryLines = oldMessages.mapNotNull { message ->
            val content = message.content.trim()
            if (content.isBlank()) return@mapNotNull null
            when (message.role) {
                "assistant" -> "动作：${content.replace(Regex("[\\r\\n\\t]+"), " ").take(180)}"
                "user" -> if (content.startsWith("【较早步骤摘要】")) {
                    content.take(700)
                } else {
                    val lines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    val useful = lines.filterNot {
                        it.startsWith("【用户任务】") || it.startsWith("【任务边界】")
                    }
                    val head = (useful.ifEmpty { lines }).take(3).joinToString(" ")
                    val compact = if (head.length > 180) head.take(180).trimEnd() + "…" else head
                    "界面：$compact"
                }
                else -> null
            }
        }.takeLast(8)

        val summary = buildString {
            append("【较早步骤摘要】以下内容仅用于了解此前进度，当前界面以最新观察为准。\n")
            summaryLines.forEach { append(it).append('\n') }
        }.trimEnd().let {
            if (it.length > maxSummaryChars) it.take(maxSummaryChars).trimEnd() + "…"
            else it
        }
        return buildList(messages.size - keepFrom + 3) {
            add(messages[0])
            add(messages[1])
            add(ChatMessage("user", summary))
            addAll(messages.subList(keepFrom, messages.size))
        }
    }

    /**
     * Shortens an old observation message so it can stay in the history
     * without eating the context window. The newest observation is never
     * compacted.
     */
    fun compactObservation(text: String, maxChars: Int = 150): String {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val head = lines.take(3).joinToString(" ")
        val cut = if (head.length > maxChars) head.take(maxChars).trimEnd() + "…" else head
        return "$cut（较早步骤的界面元素已省略）"
    }

    fun screenBudgetChars(secondaryContext: Int, outputTokens: Int): Int {
        // Rough token/char allowance for Chinese + ASCII UI labels, leaving room
        // for system prompt and the requested JSON completion.
        val tokens = (secondaryContext - outputTokens - 380).coerceAtLeast(256)
        return (tokens * 1.25f).toInt().coerceIn(600, 6000)
    }

    fun buildTaskMessage(goal: String): String {
        val cleanGoal = goal.trim().take(1000)
        return "【用户任务】$cleanGoal\n" +
            "【任务边界】严格按用户明确要求的结果执行，不要擅自扩大任务范围。若用户只要求打开/进入某个应用或指定页面，当当前屏幕已经显示该目标应用/页面时，立即使用 finish 报告已到达；不要继续点击该页面内的签到、领取、浇水、施肥、广告、任务或其他功能。只有用户明确要求这些页面内操作时才继续。每一步动作前都要先判断目标是否已经完成。"
    }

    fun buildSystemPrompt(
        installedApps: List<String>,
        width: Int,
        height: Int,
        androidVersion: String = "未知",
    ): String {
        val appsText = installedApps.distinct().take(80).joinToString("、").ifBlank { "（未读取到应用列表，可直接尝试应用名称）" }
        return """
你是 Jerica，一个运行在安卓手机上的本地 AI 助手。你可以通过无障碍服务查看当前屏幕，并模拟点击、输入、滑动等操作来使用手机上的其他应用，帮用户完成任务。

## 输出格式
每次只输出一个 JSON 对象，不要输出 Markdown 代码块或 JSON 以外的任何文字。格式：
{"thought":"我的想法","action":"动作名","args":{...},"vision_hint":"下一次截图重点识别的控件或区域"}
- thought：用中文写一句简短的操作依据（建议 10～40 字），只说明当前界面证据和下一步动作；不要输出详细思维链，不要照抄 "我的想法"。
- action：必须是下面列出的动作之一。
- args：该动作的参数对象，没有参数时写 {}。
- vision_hint：每次动作都应填写的下一屏定向识别提示，最多 80 字。说明执行当前动作后，下一次截图最需要确认什么控件、文字或页面状态；例如“优先识别联系人搜索输入框和搜索结果”。不要重复用户整个任务，不要要求识别无关元素；若 action 为 finish/ask_user 或下一步无需观察，写空字符串。

## 可用动作
- tap: 点击元素。args: {"id": 12}
- long_press: 长按元素。args: {"id": 12}
- type: 在输入框中填入文字（会替换原内容）。args: {"id": 8, "text": "要输入的文字", "submit": false}。submit=true 会尝试触发键盘的搜索/回车键。
- swipe: 滑动屏幕。args: {"direction": "up|down|left|right", "distance": 0.45}。direction 是手指移动方向：想看下面的内容（列表向下滚动）用 up；想看上面的内容用 down。标有 [可滚动] 的区域可以滑动。
- back / home / recents / notifications: 返回、回桌面、最近任务、通知栏。args 为 {}
- wait: 等待页面或动画加载。args: {"ms": 1000}
- open_app: 打开手机上的其他应用。args: {"name": "应用名"}，也可用 {"package": "包名"}
- open_url: 用浏览器或对应应用打开网页。args: {"url": "https://..."}
- tap_xy: 点击屏幕坐标。只有当前观察明确提供了目标坐标、且没有对应元素编号时才可使用；禁止根据文字描述猜坐标。args: {"x": 540, "y": 1200}
- ask_user: 信息不足、需要用户选择，或需要用户亲自接管（验证码、密码、人脸识别等）时询问用户。args: {"question": "问题"}
- finish: 任务完成或确认无法完成时结束，并向用户报告结果。args: {"summary": "给用户的最终答复"}

## 规则
1. 只能使用【当前界面】列表中出现的元素编号 id，禁止编造 id。点击或输入前先确认编号对应的文字、属性和位置。
2. 每次只做一个动作。系统会执行动作并返回最新界面，必须根据新界面判断下一步，不要假设操作已经成功。
3. 用户要求输入的文字必须原样使用。搜索时先输入关键词，再点击“搜索”按钮或设置 submit=true。
4. 如果当前界面是 Jerica 自己的界面，不要点击其中的元素，也不要用 open_app 打开 Jerica 自己。需要操作手机时，用 open_app 打开用户任务里的目标应用，args 的 name 写应用名称而不是包名；不需要操作手机时直接 finish 回答用户。
5. 涉及付款、转账、充值、删除、卸载、注销、退出登录、下单购买等敏感操作时，必须先用 ask_user 说明并获得用户明确同意；用户未明确要求时不要执行。
6. 不要重复无效动作。界面没有变化时，换一个元素、滑动、返回，或使用 ask_user。
7. 遇到验证码、支付密码、人脸识别或需要用户个人选择时，用 ask_user 请用户接管。
8. 回答一般知识或无需操作手机的问题时，直接 finish，把完整答案写在 summary 中。
9. 用户询问本机 Android/安卓系统版本时，直接使用下方【设备信息】回答并 finish；禁止调用 open_app，也不要让用户去设置中查找。
10. 使用中文思考和回复。finish 的 summary 要简洁、如实说明结果。
11. 元素后的（状态）表示不可用、已勾选、未勾选、已选中、输入中或聚焦；[属性] 表示可点击、可输入、可滚动、可长按或可勾选。需要查看当前屏幕外的内容时，在 [可滚动] 区域上用 swipe 滑动，不要假设看不到的内容。
12. 严格遵守用户目标的范围。用户只要求打开应用或进入指定页面时，一旦当前屏幕明确显示目标页面（结合应用名称、页面标题和界面元素判断），立即输出 finish；不得继续点击目标页面内的签到、领取奖励、浇水、施肥、做任务、广告或其他功能，也不得把“进入页面”扩展成“完成页面内所有活动”。
13. 每次准备 tap、long_press、swipe 或其他操作前，先检查：这个动作是否仍然是到达用户目标所必需的？如果目标已经到达，必须 finish；如果页面只是加载中，可以 wait 后重新观察，不要连续盲目点击。
14. 如果当前观察没有列出带有效坐标的界面元素，不得猜测元素编号或坐标，也不得执行 tap、long_press、type、tap_xy。即使视觉模型识别到文字，文字本身也不代表按钮或可点击目标。只有观察明确显示可滚动区域时才可 swipe。先 wait 一次重新观察；仍没有带坐标的控件时，使用 ask_user 请求用户接管，或 finish 如实说明限制。

## 环境
屏幕尺寸：${width}×${height} 像素（坐标原点在左上角，x 向右，y 向下）。
【设备信息】Android 版本：$androidVersion
手机上可用的应用（部分）：$appsText
        """.trimIndent()
    }

    fun buildObservation(
        appLabel: String,
        packageName: String,
        width: Int,
        height: Int,
        elements: List<PromptElement>,
        isSelf: Boolean,
        visualMode: Boolean = false,
        visibleTexts: List<String> = emptyList(),
        imeVisible: Boolean = false,
        hasScrollable: Boolean = false,
        feedback: String? = null,
        secondaryNote: String? = null,
        extraNote: String? = null,
        totalElements: Int = elements.size,
        maxElements: Int? = null,
        truncated: Boolean = false,
        hideAppList: Boolean = false,
        goal: String? = null,
    ): String {
        val sb = StringBuilder()
        if (!goal.isNullOrBlank()) {
            sb.append("【用户任务】").append(goal.oneLine(300)).append("\n")
            sb.append("【任务边界】只要求打开/进入应用或页面时，目标页面一旦显示就立即 finish；不要继续操作页面内部功能，除非用户明确要求。\n")
        }
        if (!feedback.isNullOrBlank()) {
            sb.append("【上一步结果】").append(feedback.oneLine(220)).append("\n")
        }
        if (!secondaryNote.isNullOrBlank()) {
            sb.append("【副模型提示】").append(secondaryNote.oneLine(240)).append("\n")
        }
        if (isSelf) {
            sb.append("【当前界面】这是 Jerica 助手自己的界面，不是目标应用，这里没有可操作元素。")
            sb.append("只有用户目标确实要求打开或操作其他应用时，才使用 open_app，并提供 args.name 或 args.package；")
            sb.append("如果用户是在询问信息、寻求解释或要求直接回答，不要打开应用，使用 finish。")
        } else {
            sb.append("【当前界面】应用：").append(appLabel.ifBlank { "未知应用" })
                .append("（").append(packageName.ifBlank { "未知包名" }).append("）")
                .append("｜屏幕：").append(width).append('×').append(height)
            if (hasScrollable) sb.append("｜可滚动")
            if (imeVisible) sb.append("｜输入法已弹出（如遮挡内容，可先 back 收起）")
            sb.append('\n')
            val shown = if (maxElements != null) elements.take(maxElements) else elements
            if (shown.isEmpty()) {
                if (visualMode) {
                    sb.append("视觉观察：没有识别出带有效坐标的可操作控件。")
                    if (visibleTexts.isNotEmpty()) {
                        sb.append("识别到的可见文字：")
                            .append(visibleTexts.take(12).joinToString("、") { it.take(48) })
                            .append("。这些文字没有对应的控件坐标，不能据此推测按钮位置。")
                    }
                    sb.append("禁止 tap、long_press、type 和 tap_xy，不得猜测元素编号或坐标；")
                    if (hasScrollable) sb.append("当前明确存在可滚动区域，可以 swipe；")
                    sb.append("先 wait 一次重新观察；仍没有带坐标的控件时，使用 ask_user 请求用户接管，或 finish 如实说明限制。\\n")
                } else {
                    sb.append("界面元素：未发现可操作或可读元素。禁止 tap、long_press、type 和 tap_xy，不得猜测元素编号或坐标；只有明确显示可滚动区域时才可 swipe。可以先 wait 重新观察；仍无信息时应 ask_user 请求用户接管，或 finish 如实说明无法读取页面。\\n")
                }
            } else {
                sb.append("界面元素（格式：[编号] 类型 \\"文字\\" desc=\\"描述\\"（状态）[属性] @中心坐标）：\\n")
                shown.forEach { sb.append(formatElement(it)).append('\\n') }
                val omitted = if (shown.size < totalElements) totalElements - shown.size else 0
                if (omitted > 0 || truncated) {
                    sb.append("（当前界面共 ").append(totalElements).append(" 个元素，以上展示 ").append(shown.size).append(" 个）\\n")
                }
                if (visualMode && visibleTexts.isNotEmpty()) {
                    sb.append("视觉识别文字：")
                        .append(visibleTexts.take(12).joinToString("、") { it.take(48) })
                        .append('\\n')
                }
            }
        }
        // Repeat device-version routing in the newest observation so generic
        // empty-screen guidance cannot override the system prompt.
        val asksAndroidVersion = Regex(
            "(?i)(安卓|android).{0,12}(版本|version)|(版本|version).{0,12}(安卓|android)",
        ).containsMatchIn(goal.orEmpty())
        if (asksAndroidVersion) {
            sb.append("\n【任务约束】这是设备信息问答，不是手机操作任务。直接使用系统提示中的【设备信息】回答，并输出 finish；禁止输出 open_app、tap、swipe 等操作动作。")
        }
        if (!extraNote.isNullOrBlank()) {
            sb.append("【系统提示】").append(extraNote.oneLine(300)).append("\n")
        }
        return sb.toString().trimEnd()
    }

    fun buildDistillMessages(
        goal: String,
        appLabel: String,
        elements: List<PromptElement>,
        maxKeep: Int,
        budgetChars: Int,
    ): List<ChatMessage> {
        val (lines, omitted) = compactElementsForSecondary(elements, maxElements = 90, maxChars = budgetChars)
        val system = """
你是手机界面信息筛选助手。根据用户任务，从屏幕元素列表中挑出与任务相关或下一步可能要用的元素。
只输出一个 JSON 对象，不要输出其他内容：
{"summary":"一句话概括当前界面（不超过40字）","keep":[元素编号,...],"note":"筛选理由（不超过30字）"}
要求：
- keep 必须是最多 $maxKeep 个整数编号，必须来自列表；优先保留完成任务需要的元素，以及与当前步骤相关的导航、按钮和输入框。
- 如果几乎整个界面都相关，仍只保留最重要的 $maxKeep 个。
- summary 描述当前应用界面正在显示什么，而不是重复任务。
        """.trimIndent()
        val user = buildString {
            append("用户任务：").append(goal.take(500)).append('\n')
            append("当前应用：").append(appLabel).append('\n')
            append("界面元素：\n")
            lines.forEach { append(it).append('\n') }
            if (omitted > 0) append("（另有 ").append(omitted).append(" 个元素未列出）\n")
            append("请输出 JSON。")
        }
        return listOf(ChatMessage("system", system), ChatMessage("user", user))
    }

    fun buildVerifyMessages(
        goal: String,
        summary: String,
        appLabel: String,
        elements: List<PromptElement>,
        budgetChars: Int,
    ): List<ChatMessage> {
        val (lines, omitted) = compactElementsForSecondary(elements, maxElements = 32, maxChars = budgetChars.coerceAtMost(2200))
        val system = """
你是任务验收员。根据用户目标、主助手的完成报告和当前屏幕证据，判断任务是否真的完成。不要臆测，屏幕必须明确支持完成报告。
只输出一个 JSON 对象，不要输出其他内容：
{"done":true,"reason":"不超过40字的判断依据"}
判为未完成的情况：目标要求打开、输入、搜索、发送、设置或修改，但当前屏幕仍停在输入页、旧页面或报错页；或者完成报告与当前屏幕矛盾。
若屏幕已经显示目标页面或目标结果，判为完成。
        """.trimIndent()
        val user = buildString {
            append("用户目标：").append(goal.take(500)).append('\n')
            append("主助手完成报告：").append(summary.take(500)).append('\n')
            append("当前应用：").append(appLabel).append('\n')
            append("当前屏幕元素：\n")
            lines.forEach { append(it).append('\n') }
            if (omitted > 0) append("（另有 ").append(omitted).append(" 个元素未列出）\n")
            append("请输出 JSON。")
        }
        return listOf(ChatMessage("system", system), ChatMessage("user", user))
    }

    fun buildReflectMessages(
        goal: String,
        recentSteps: List<String>,
        appLabel: String,
        elements: List<PromptElement>,
        budgetChars: Int,
        isSelf: Boolean = false,
    ): List<ChatMessage> {
        val (lines, omitted) = compactElementsForSecondary(elements, maxElements = 36, maxChars = budgetChars.coerceAtMost(2400))
        val selfRule = if (isSelf) {
            "\n当前屏幕是 Jerica 助手自己的界面，屏幕上没有可操作元素。先判断用户目标是否明确要求打开或操作其他应用：只有确实需要时才建议 open_app，并提供应用名称；如果是信息问答、解释或无需操作手机的请求，应建议 finish，不能为了产生动作而虚构目标应用。"
        } else {
            ""
        }
        val system = """
你是手机操作排障顾问。主助手连续操作后界面没有进展。请根据任务、最近操作和当前界面，指出可能的问题，并给出一个具体、可执行的下一步建议。
只输出不超过60字的建议文本，不要输出 JSON、Markdown 或解释。$selfRule
        """.trimIndent()
        val user = buildString {
            append("用户目标：").append(goal.take(400)).append('\n')
            append("最近操作：\n")
            recentSteps.takeLast(6).forEach { append("- ").append(it.oneLine(120)).append('\n') }
            append("当前应用：").append(if (isSelf) "Jerica 助手自己的界面" else appLabel).append('\n')
            if (isSelf) {
                append("说明：现在是 Jerica 自己的界面，屏幕上没有可操作元素。只有用户目标确实要求操作其他应用时才使用 open_app；普通问答或无需操作手机的请求应 finish。\n")
            } else {
                append("当前界面元素：\n")
                lines.forEach { append(it).append('\n') }
                if (omitted > 0) append("（另有 ").append(omitted).append(" 个元素未列出）\n")
            }
            append("下一步建议：")
        }
        return listOf(ChatMessage("system", system), ChatMessage("user", user))
    }
}
