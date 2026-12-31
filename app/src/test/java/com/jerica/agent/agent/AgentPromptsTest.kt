package com.jerica.agent.agent

import com.jerica.agent.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPromptsTest {

    private fun sampleElements(count: Int): List<PromptElement> = (0 until count).map { i ->
        PromptElement(
            id = i,
            role = if (i % 3 == 0) "输入框" else "可点击",
            text = if (i % 4 == 0) "" else "按钮文字$i",
            desc = if (i % 5 == 0) "描述$i" else "",
            states = if (i == 2) listOf("已选中") else emptyList(),
            cx = 100 + i,
            cy = 200 + i,
            clickable = i % 3 != 0,
            editable = i % 3 == 0,
        )
    }

    @Test
    fun secondaryFinishVerificationRunsOnlyWhenEvidenceIsWeakOrPreviouslyRejected() {
        val visible = listOf("芭芭农场", "今日可领水果")
        val elements = listOf(
            PromptElement(id = 1, role = "文本", text = "芭芭农场"),
            PromptElement(id = 2, role = "可点击", text = "今日可领水果", clickable = true),
        )

        assertFalse(
            shouldVerifyFinish(
                summary = "已进入芭芭农场",
                appLabel = "支付宝",
                elements = elements,
                visibleTexts = visible,
                previousRejections = 0,
            ),
        )
        assertTrue(
            shouldVerifyFinish(
                summary = "任务完成",
                appLabel = "支付宝",
                elements = elements,
                visibleTexts = visible,
                previousRejections = 0,
            ),
        )
        assertTrue(
            shouldVerifyFinish(
                summary = "已进入芭芭农场",
                appLabel = "支付宝",
                elements = elements,
                visibleTexts = visible,
                previousRejections = 1,
            ),
        )
        assertTrue(
            shouldVerifyFinish(
                summary = "已进入芭芭农场",
                appLabel = "支付宝",
                elements = emptyList(),
                visibleTexts = emptyList(),
                previousRejections = 0,
            ),
        )
    }

    @Test
    fun formatsElementsWithIdTextAndCoordinates() {
        val line = AgentPrompts.formatElement(PromptElement(5, "可点击", "搜索", cx = 540, cy = 1200, clickable = true))
        assertTrue(line.startsWith("[5] 可点击 \"搜索\""))
        assertTrue(line.endsWith("@(540,1200)"))

        val password = AgentPrompts.formatElement(PromptElement(9, "密码输入框", "secret", cx = 1, cy = 2))
        assertFalse("password must not leak its text", password.contains("secret"))
        assertEquals("[9] 密码输入框 @(1,2)", password)
    }

    @Test
    fun observationMentionsTruncationAndFeedback() {
        val text = AgentPrompts.buildObservation(
            appLabel = "设置",
            packageName = "com.android.settings",
            width = 1080,
            height = 2400,
            elements = sampleElements(5),
            isSelf = false,
            feedback = "已点击 [1] 搜索",
            secondaryNote = "画面：设置首页",
            totalElements = 12,
            truncated = true,
        )
        assertTrue(text.contains("【上一步结果】已点击 [1] 搜索"))
        assertTrue(text.contains("【副模型提示】画面：设置首页"))
        assertTrue(text.contains("【当前界面】应用：设置（com.android.settings）"))
        assertTrue(text.contains("当前界面共 12 个元素，以上展示 5 个"))
        assertTrue(text.contains("[4] "))
    }

    @Test
    fun selfScreenHasNoOperableElements() {
        val text = AgentPrompts.buildObservation(
            appLabel = "Jerica",
            packageName = "com.jerica.agent",
            width = 1080,
            height = 2400,
            elements = sampleElements(3),
            isSelf = true,
        )
        assertTrue(text.contains("Jerica 助手自己的界面"))
        assertFalse(text.contains("[0]"))
        assertTrue(text.contains("open_app"))
        assertTrue(text.contains("finish"))
        assertTrue(text.contains("只有用户目标确实要求打开或操作其他应用时"))
        assertTrue(text.contains("如果用户是在询问信息、寻求解释或要求直接回答，不要打开应用，使用 finish"))
        // Weak local models tend to echo a bundle id that appears in the prompt
        // back as the app name, so the self-screen text must not contain one.
        assertFalse(text.contains("com.jerica.agent"))
    }

    @Test
    fun reflectPromptTellsTheModelWhenItIsOnJericasOwnScreen() {
        val messages = AgentPrompts.buildReflectMessages(
            goal = "打开计算器",
            recentSteps = listOf("第 1 步：打开应用 计算器 → 未找到应用"),
            appLabel = "Jerica",
            elements = emptyList(),
            budgetChars = 1200,
            isSelf = true,
        )
        assertTrue(messages[0].content.contains("只有确实需要时才建议 open_app"))
        assertTrue(messages[0].content.contains("信息问答、解释或无需操作手机的请求"))
        assertTrue(messages[1].content.contains("Jerica 助手自己的界面"))
        assertTrue(messages[1].content.contains("普通问答或无需操作手机的请求应 finish"))
        assertFalse(messages[1].content.contains("当前界面元素"))
    }

    @Test
    fun compactObservationIsShorterAndKeepsHead() {
        val full = AgentPrompts.buildObservation(
            appLabel = "设置",
            packageName = "com.android.settings",
            width = 1080,
            height = 2400,
            elements = sampleElements(20),
            isSelf = false,
        )
        val compact = AgentPrompts.compactObservation(full)
        assertTrue(compact.length < full.length / 2)
        assertTrue(compact.contains("设置"))
        assertTrue(compact.contains("较早步骤的界面元素已省略"))
    }

    @Test
    fun compactConversationHistoryPreservesStablePrefixAndRecentTurns() {
        val messages = listOf(
            ChatMessage("system", "固定系统提示"),
            ChatMessage("user", "固定原始任务"),
            ChatMessage("user", "旧界面观察一"),
            ChatMessage("assistant", """{"action":"tap","args":{"id":1}}"""),
            ChatMessage("user", "旧界面观察二"),
            ChatMessage("assistant", """{"action":"wait","args":{"ms":500}}"""),
            ChatMessage("user", "最近界面观察三"),
            ChatMessage("assistant", """{"action":"tap","args":{"id":3}}"""),
            ChatMessage("user", "当前界面观察四"),
        )
        val compacted = AgentPrompts.compactConversationHistory(messages)

        assertEquals("固定系统提示", compacted[0].content)
        assertEquals("固定原始任务", compacted[1].content)
        assertTrue(compacted[2].content.startsWith("【较早步骤摘要】"))
        assertTrue(compacted[2].content.contains("旧界面观察一"))
        assertTrue(compacted[2].content.contains("tap"))
        assertEquals(messages.takeLast(4), compacted.takeLast(4))
        assertEquals(7, compacted.size)
    }

    @Test
    fun compactConversationHistoryLeavesShortHistoryUnchanged() {
        val messages = listOf(
            ChatMessage("system", "固定系统提示"),
            ChatMessage("user", "固定原始任务"),
            ChatMessage("user", "当前观察"),
        )
        assertEquals(messages, AgentPrompts.compactConversationHistory(messages))
    }

    @Test
    fun systemPromptListsAppsAndRoleRules() {
        val prompt = AgentPrompts.buildSystemPrompt(listOf("设置", "相机", "微信"), 1080, 2400)
        assertTrue(prompt.contains("设置、相机、微信"))
        assertTrue(prompt.contains("1080×2400"))
        assertTrue(prompt.contains("ask_user"))
        assertTrue(prompt.contains("finish"))
        // Tiny local models only reliably emit JSON when the prompt shows a JSON
        // template; keep it abstract so the task's content is not echoed back.
        assertTrue(prompt.contains("""{"thought":"我的想法","action":"动作名","args":{...},"vision_hint":"下一次截图重点识别的控件或区域"}"""))
        assertTrue(prompt.contains("vision_hint：每次动作都应填写的下一屏定向识别提示"))
    }

    @Test
    fun distillMessagesBudgetAndKeepCount() {
        val elements = sampleElements(80)
        val messages = AgentPrompts.buildDistillMessages("打开设置查看版本", "设置", elements, maxKeep = 12, budgetChars = 900)
        assertEquals(2, messages.size)
        assertEquals("system", messages[0].role)
        assertTrue(messages[0].content.contains("最多 12 个"))
        val user = messages[1].content
        assertTrue(user.contains("打开设置查看版本"))
        assertTrue(user.contains("[0]"))
        assertTrue(user.contains("个元素未列出"))
        assertTrue(user.length < 1400)
    }

    @Test
    fun verifyAndReflectPromptsIncludeEvidence() {
        val elements = sampleElements(6)
        val verify = AgentPrompts.buildVerifyMessages("查看版本", "已打开设置页面", "设置", elements, budgetChars = 1200)
        assertTrue(verify[1].content.contains("主助手完成报告：已打开设置页面"))
        assertTrue(verify[1].content.contains("当前屏幕元素"))
        assertTrue(verify[0].content.contains("\"done\""))

        val reflect = AgentPrompts.buildReflectMessages("查看版本", listOf("第 1 步：点击 [2] → 已点击"), "设置", elements, budgetChars = 1200)
        assertTrue(reflect[1].content.contains("第 1 步：点击 [2] → 已点击"))
        assertTrue(reflect[0].content.contains("下一步建议") || reflect[1].content.contains("下一步建议"))
    }

    @Test
    fun secondaryBudgetIsClamped() {
        assertEquals(600, AgentPrompts.screenBudgetChars(512, 200))
        assertEquals(6000, AgentPrompts.screenBudgetChars(16384, 100))
        assertTrue(AgentPrompts.screenBudgetChars(4096, 200) in 1000..6000)
    }

    @Test
    fun taskMessageDefinesNavigationCompletionBoundary() {
        val task = AgentPrompts.buildTaskMessage("打开支付宝，进入芭芭农场")
        assertTrue(task.contains("打开/进入某个应用或指定页面"))
        assertTrue(task.contains("当前屏幕已经显示该目标应用/页面时，立即使用 finish"))
        assertTrue(task.contains("不要继续点击该页面内的签到、领取、浇水、施肥"))
        assertTrue(task.contains("只有用户明确要求这些页面内操作时才继续"))
    }

    @Test
    fun systemPromptDefinesNavigationTaskBoundary() {
        val prompt = AgentPrompts.buildSystemPrompt(listOf("支付宝"), 1080, 2400)
        assertTrue(prompt.contains("用户只要求打开应用或进入指定页面时"))
        assertTrue(prompt.contains("立即输出 finish"))
        assertTrue(prompt.contains("不得继续点击目标页面内的签到、领取奖励"))
        assertTrue(prompt.contains("这个动作是否仍然是到达用户目标所必需的"))
    }

    @Test
    fun taskGoalIsIncludedInTaskMessageAndEveryObservation() {
        val goal = "打开设置，查看 Android 版本"
        val task = AgentPrompts.buildTaskMessage(goal)
        assertTrue(task.contains("【用户任务】"))
        assertTrue(task.contains(goal))

        val observation = AgentPrompts.buildObservation(
            appLabel = "设置",
            packageName = "com.android.settings",
            width = 1080,
            height = 2400,
            elements = sampleElements(3),
            isSelf = false,
            goal = goal,
        )
        assertTrue(observation.contains("【用户任务】$goal"))
        assertTrue(observation.contains("目标页面一旦显示就立即 finish"))
        assertTrue(observation.indexOf("【用户任务】") < observation.indexOf("【当前界面】"))
    }

    @Test
    fun androidVersionQuestionAddsFinishOnlyConstraintToObservation() {
        val text = AgentPrompts.buildObservation(
            appLabel = "Jerica",
            packageName = "com.jerica.agent",
            width = 1080,
            height = 2400,
            elements = emptyList(),
            isSelf = true,
            goal = "本机的安卓版本是多少",
        )
        assertTrue(text.contains("这是设备信息问答"))
        assertTrue(text.contains("直接使用系统提示中的【设备信息】回答"))
        assertTrue(text.contains("输出 finish"))
        assertTrue(text.contains("禁止输出 open_app"))
    }

    @Test
    fun formatsElementAttributesAndStates() {
        val line = AgentPrompts.formatElement(
            PromptElement(
                id = 7,
                role = "文本",
                text = "列表项",
                cx = 10,
                cy = 20,
                clickable = true,
                scrollable = true,
                longClickable = true,
                checkable = true,
                checked = true,
                selected = true,
                focused = true,
                enabled = false,
            ),
        )
        assertTrue(line.contains("可点击"))
        assertTrue(line.contains("可滚动"))
        assertTrue(line.contains("可长按"))
        assertTrue(line.contains("可勾选"))
        assertTrue(line.contains("不可用"))
        assertTrue(line.contains("已勾选"))
        assertTrue(line.contains("已选中"))
        assertTrue(line.contains("聚焦"))

        val input = AgentPrompts.formatElement(
            PromptElement(8, "输入框", "搜索", cx = 100, cy = 200, editable = true, focused = true, clickable = true),
        )
        assertTrue(input.contains("（输入中）"))
        assertTrue(input.contains("[可点击，可输入]"))

        val unchecked = AgentPrompts.formatElement(PromptElement(9, "复选框", "同意", checkable = true))
        assertTrue(unchecked.contains("（未勾选）"))
        assertTrue(unchecked.contains("[可勾选]"))

        val scrollContainer = AgentPrompts.formatElement(PromptElement(10, "滚动区域", cx = 540, cy = 900, scrollable = true))
        assertTrue(scrollContainer.contains("[可滚动]"))
        assertTrue(AgentPrompts.formatElementCompact(PromptElement(11, "滚动区域", cx = 540, cy = 900, scrollable = true)).contains("可滚动"))
    }

    @Test
    fun primaryReplyBudgetIsCappedForFasterLocalInference() {
        assertEquals(AgentPrompts.PRIMARY_MAX_NEW_TOKENS, AgentPrompts.primaryReplyTokens(4096))
        assertEquals(AgentPrompts.PRIMARY_MAX_NEW_TOKENS, AgentPrompts.primaryReplyTokens(8192))
        assertEquals(384, AgentPrompts.primaryReplyTokens(2048))
        assertEquals(256, AgentPrompts.primaryReplyTokens(1024))
    }

    @Test
    fun systemPromptIncludesDeviceAndroidVersionAndDirectAnswerRule() {
        val prompt = AgentPrompts.buildSystemPrompt(
            listOf("设置"),
            1080,
            2400,
            androidVersion = "16 (API 36)",
        )
        assertTrue(prompt.contains("【设备信息】Android 版本：16 (API 36)"))
        assertTrue(prompt.contains("询问本机 Android/安卓系统版本时"))
        assertTrue(prompt.contains("禁止调用 open_app"))
    }

    @Test
    fun systemPromptRequestsConciseActionRationale() {
        val prompt = AgentPrompts.buildSystemPrompt(listOf("设置", "相机"), 1080, 2400)
        assertTrue(prompt.contains("简短的操作依据"))
        assertTrue(prompt.contains("不要输出详细思维链"))
        assertTrue(prompt.contains("不要照抄"))
        assertTrue(prompt.contains("[可滚动]"))
    }

    @Test
    fun visualTextWithoutCoordinatesCannotBeTreatedAsClickableTargets() {
        val text = AgentPrompts.buildObservation(
            appLabel = "系统界面",
            packageName = "com.android.systemui",
            width = 1080,
            height = 2400,
            elements = emptyList(),
            isSelf = false,
            visualMode = true,
            visibleTexts = listOf("绿色按钮", "继续"),
        )

        assertTrue(text.contains("视觉观察"))
        assertTrue(text.contains("绿色按钮、继续"))
        assertTrue(text.contains("没有对应的控件坐标"))
        assertTrue(text.contains("禁止 tap、long_press、type 和 tap_xy"))
    }

}
