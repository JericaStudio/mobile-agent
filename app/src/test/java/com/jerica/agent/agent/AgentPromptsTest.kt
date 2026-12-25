package com.jerica.agent.agent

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
        assertTrue(messages[0].content.contains("open_app"))
        assertTrue(messages[1].content.contains("Jerica 助手自己的界面"))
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
    fun systemPromptListsAppsAndRoleRules() {
        val prompt = AgentPrompts.buildSystemPrompt(listOf("设置", "相机", "微信"), 1080, 2400)
        assertTrue(prompt.contains("设置、相机、微信"))
        assertTrue(prompt.contains("1080×2400"))
        assertTrue(prompt.contains("ask_user"))
        assertTrue(prompt.contains("finish"))
        // Tiny local models only reliably emit JSON when the prompt shows a JSON
        // template; keep it abstract so the task's content is not echoed back.
        assertTrue(prompt.contains("""{"thought":"我的想法","action":"动作名","args":{...}}"""))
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
}
