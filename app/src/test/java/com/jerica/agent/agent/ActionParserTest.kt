package com.jerica.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParserTest {

    private fun success(raw: String): AgentAction {
        val result = ActionParser.parse(raw)
        assertTrue("Expected success for: $raw -> $result", result is ActionParseResult.Success)
        return (result as ActionParseResult.Success).action
    }

    private fun failure(raw: String) {
        val result = ActionParser.parse(raw)
        assertTrue("Expected failure for: $raw -> $result", result is ActionParseResult.Failure)
    }

    @Test
    fun parsesCanonicalTap() {
        val action = success("""{"thought":"点击搜索按钮","action":"tap","args":{"id":7}}""")
        assertEquals(ActionType.TAP, action.type)
        assertEquals(7, action.args.intOrNull("id"))
        assertEquals("点击搜索按钮", action.thought)
        assertTrue(action.summary.contains("[7]"))
    }

    @Test
    fun parsesOptionalVisionHintWithoutAddingItToActionArguments() {
        val action = success(
            """{"thought":"打开搜索页","action":"tap","args":{"id":7},"vision_hint":"优先识别搜索输入框和联系人结果"}""",
        )
        assertEquals("优先识别搜索输入框和联系人结果", action.visionHint)
        assertEquals(7, action.args.intOrNull("id"))
        assertFalse(action.args.toString().contains("vision_hint"))
    }

    @Test
    fun parsesMarkdownFencesAndProse() {
        val action = success(
            "好的，我来操作：\n```json\n{\"thought\":\"打开设置\",\"action\":\"open_app\",\"args\":{\"name\":\"设置\"}}\n```\n",
        )
        assertEquals(ActionType.OPEN_APP, action.type)
        assertEquals("设置", action.args.rawString("name"))
    }

    @Test
    fun acceptsChineseActionNamesAndFlatArgs() {
        val action = success("""{"thought":"点一下","action":"点击","id":3}""")
        assertEquals(ActionType.TAP, action.type)
        assertEquals(3, action.args.intOrNull("id"))

        val typed = success("""{"thought":"输入","action":"输入文字","args":{"id":2,"文字":"你好"}}""")
        assertEquals(ActionType.TYPE, typed.type)
        assertEquals("你好", typed.args.rawString("text"))
    }

    @Test
    fun acceptsNestedOpenAiStyleToolCall() {
        val action = success(
            """{"action":{"name":"tap","arguments":{"id":"12"}}}""",
        )
        assertEquals(ActionType.TAP, action.type)
        assertEquals(12, action.args.intOrNull("id"))
    }

    @Test
    fun bracesInsideStringsDoNotConfuseJsonExtraction() {
        val action = success("""{"thought":"元素文字包含 } 和 { 字符","action":"back","args":{}}""")
        assertEquals(ActionType.BACK, action.type)
    }

    @Test
    fun typeValidatesTextAndSubmit() {
        val action = success("""{"action":"type","args":{"id":4,"text":"天气 上海","submit":true}}""")
        assertEquals(ActionType.TYPE, action.type)
        assertEquals("天气 上海", action.args.rawString("text"))
        assertEquals(true, action.args.boolOrNull("submit"))
        failure("""{"action":"type","args":{"id":4}}""")
        failure("""{"action":"type","args":{"text":"abc"}}""")
        failure("""{"action":"type","args":{"id":4,"text":"${"x".repeat(4001)}"}}""")
    }

    @Test
    fun swipeAliasesAndDirections() {
        val up = success("""{"action":"swipe_up","args":{}}""")
        assertEquals(ActionType.SWIPE, up.type)
        assertEquals("up", up.args.rawString("direction"))

        val down = success("""{"action":"swipe","args":{"direction":"向下"}}""")
        assertEquals("down", down.args.rawString("direction"))

        val ratio = success("""{"action":"swipe","args":{"direction":"left","ratio":60}}""")
        assertEquals("left", ratio.args.rawString("direction"))
        assertEquals(0.6f, ratio.args.floatOrNull("distance") ?: 0f, 0.001f)

        failure("""{"action":"swipe","args":{"direction":"sideways"}}""")
    }

    @Test
    fun openUrlNormalisesSchemeAndRejectsOthers() {
        val action = success("""{"action":"open_url","args":{"url":"example.com/a?b=1"}}""")
        assertEquals("https://example.com/a?b=1", action.args.rawString("url"))
        failure("""{"action":"open_url","args":{"url":"file:///etc/passwd"}}""")
        failure("""{"action":"open_url","args":{}}""")
    }

    @Test
    fun openAppNeedsNameOrPackage() {
        val named = success("""{"action":"open_app","args":{"name":"微信"}}""")
        assertEquals(ActionType.OPEN_APP, named.type)
        val pkg = success("""{"action":"open_app","args":{"package":"com.tencent.mm"}}""")
        assertEquals("com.tencent.mm", pkg.args.rawString("package"))
        failure("""{"action":"open_app","args":{}}""")
    }

    @Test
    fun invalidOpenAppIncludesRawOutputForDiagnostics() {
        val raw = """{"thought":"查看系统信息","action":"open_app","args":{}}"""
        val result = ActionParser.parse(raw)
        assertTrue(result is ActionParseResult.Failure)
        val failure = result as ActionParseResult.Failure
        assertTrue(failure.reason.contains("需要 name"))
        assertEquals(raw, failure.rawSnippet)
    }

    @Test
    fun askUserAndFinish() {
        val ask = success("""{"thought":"需要用户确认","action":"ask_user","args":{"question":"要用哪个账号？"}}""")
        assertEquals(ActionType.ASK_USER, ask.type)
        assertEquals("要用哪个账号？", ask.args.rawString("question"))
        failure("""{"action":"ask_user","args":{}}""")

        val finish = success("""{"thought":"已经打开设置","action":"finish"}""")
        assertEquals(ActionType.FINISH, finish.type)
        assertEquals("已经打开设置", finish.args.rawString("summary"))

        val explained = success("""{"action":"finish","args":{"summary":"已完成，屏幕显示设置页面"}}""")
        assertEquals("已完成，屏幕显示设置页面", explained.args.rawString("summary"))
    }

    @Test
    fun tapRequiresIdAndRejectsUnknownActions() {
        failure("""{"action":"tap","args":{}}""")
        failure("""{"action":"teleport","args":{}}""")
        failure("""{"action":"tap","args":{"id":1}""")
        failure("")
        failure("抱歉，我不能这样做。")
    }

    @Test
    fun waitAndTapXyBounds() {
        val wait = success("""{"action":"wait","args":{"seconds":1.5}}""")
        assertEquals(1500, wait.args.intOrNull("ms"))
        val clamped = success("""{"action":"wait","args":{"ms":99999}}""")
        assertEquals(5000, clamped.args.intOrNull("ms"))

        val xy = success("""{"action":"tap_xy","args":{"x":540,"y":1200}}""")
        assertEquals(ActionType.TAP_XY, xy.type)
        failure("""{"action":"tap_xy","args":{"x":540}}""")
    }

    @Test
    fun unknownJsonWithoutActionFails() {
        failure("""{"foo":"bar"}""")
        assertFalse(ActionParser.parse("""{"foo":"bar"}""") is ActionParseResult.Success)
    }

    @Test
    fun keepsLongChainOfThoughtWithNewlinesAndIgnoresItForActionIdentity() {
        val thought = "第一步：目标是打开设置并查看版本。\n第二步：当前在桌面，需要先打开设置应用。\n" + "继续分析界面和下一步计划。".repeat(30)
        val escaped = thought.replace("\n", "\\n")
        val action = success("""{"thought":"$escaped","action":"open_app","args":{"name":"设置"}}""")
        assertTrue(action.thought.contains("\n"))
        assertTrue(action.thought.length > 300)
        assertTrue(action.thought.length <= 1200)
        assertTrue(action.canonicalJson.contains("第一步"))
        assertEquals("open_app|{\"name\":\"设置\"}", action.actionKey)

        val sameActionDifferentThought = success("""{"thought":"这次换一段新的思考","action":"open_app","args":{"name":"设置"}}""")
        assertEquals(action.actionKey, sameActionDifferentThought.actionKey)
        assertFalse(action.canonicalJson == sameActionDifferentThought.canonicalJson)
    }
}
