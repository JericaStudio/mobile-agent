package com.jerica.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class SensitiveGuardTest {

    private fun action(type: ActionType, thought: String, args: String = "{}"): AgentAction {
        val result = ActionParser.parse("""{"thought":"$thought","action":"${type.wire}","args":$args}""")
        return (result as ActionParseResult.Success).action
    }

    private fun el(text: String = "", desc: String = "", x: Int = 100, y: Int = 100): PromptElement =
        PromptElement(id = 1, role = "可点击", text = text, desc = desc, cx = x, cy = y, clickable = true)

    @Test
    fun flagsPaymentButtonTap() {
        val risk = SensitiveGuard.assess(action(ActionType.TAP, "点击支付按钮", """{"id":1}"""), el(text = "立即支付"))
        assertNotNull(risk)
        assertEquals("资金 / 支付相关操作", risk!!.category)
    }

    @Test
    fun flagsDeleteAndUninstall() {
        assertNotNull(SensitiveGuard.assess(action(ActionType.TAP, "删除它", """{"id":1}"""), el(text = "删除")))
        assertNotNull(SensitiveGuard.assess(action(ActionType.TAP, "确认", """{"id":1}"""), el(text = "卸载")))
        val english = SensitiveGuard.assess(action(ActionType.LONG_PRESS, "remove", """{"id":1}"""), el(desc = "Delete file"))
        assertEquals("删除 / 卸载 / 清空类操作", english!!.category)
    }

    @Test
    fun flagsLogoutTap() {
        val risk = SensitiveGuard.assess(action(ActionType.TAP, "退出账号", """{"id":1}"""), el(text = "退出登录"))
        assertNotNull(risk)
        assertEquals("账号 / 退出登录类操作", risk!!.category)
    }

    @Test
    fun flagsTapThoughtEvenWhenLabelIsGeneric() {
        val risk = SensitiveGuard.assess(action(ActionType.TAP, "现在点击确认支付", """{"id":1}"""), el(text = "确认"))
        assertNotNull(risk)
        assertEquals("资金 / 支付相关操作", risk!!.category)
    }

    @Test
    fun ignoresOrdinaryNavigation() {
        assertNull(SensitiveGuard.assess(action(ActionType.TAP, "打开设置", """{"id":1}"""), el(text = "设置")))
        assertNull(SensitiveGuard.assess(action(ActionType.BACK, "返回", "{}"), null))
        assertNull(SensitiveGuard.assess(action(ActionType.SWIPE, "向下滚动", """{"direction":"up"}"""), null))
        assertNull(SensitiveGuard.assess(action(ActionType.OPEN_APP, "打开支付宝", """{"name":"支付宝"}"""), null))
    }

    @Test
    fun ignoresTypingWithoutSubmit() {
        val typing = action(ActionType.TYPE, "在搜索框输入删除", """{"id":1,"text":"删除","submit":false}""")
        assertNull(SensitiveGuard.assess(typing, el(text = "搜索")))
    }

    @Test
    fun checksTypedTextWhenSubmitted() {
        val submit = action(ActionType.TYPE, "提交", """{"id":1,"text":"转账","submit":true}""")
        assertNotNull(SensitiveGuard.assess(submit, el(text = "输入框")))
        val harmless = action(ActionType.TYPE, "搜索天气", """{"id":1,"text":"上海天气","submit":true}""")
        assertNull(SensitiveGuard.assess(harmless, el(text = "搜索")))
    }

    @Test
    fun tapXyUsesNearbyElements() {
        val buy = el(text = "立即购买", x = 510, y = 1810)
        val far = el(text = "返回", x = 60, y = 120)
        val tap = action(ActionType.TAP_XY, "点击按钮", """{"x":520,"y":1800}""")
        val near = SensitiveGuard.elementsNear(listOf(buy, far), 520, 1800)
        assertEquals(listOf(buy), near)
        val risk = SensitiveGuard.assess(tap, null, near)
        assertNotNull(risk)
        assertEquals("资金 / 支付相关操作", risk!!.category)

        val safeTap = action(ActionType.TAP_XY, "点击这里", """{"x":70,"y":130}""")
        assertNull(SensitiveGuard.assess(safeTap, null, SensitiveGuard.elementsNear(listOf(buy, far), 70, 130)))
    }
}
