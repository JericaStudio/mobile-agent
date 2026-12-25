package com.jerica.agent.agent

/**
 * Deterministic safety net that runs *before* an action that could commit a
 * payment, deletion, uninstall or account change. The primary model is also
 * instructed to ask the user first, but small on-device models are not
 * trustworthy enough to be the only line of defence.
 */
object SensitiveGuard {
    data class Risk(
        val category: String,
        val keyword: String,
        val source: String,
    )

    private data class Rule(
        val category: String,
        val keywords: List<String>,
        val english: Regex,
    )

    private val RULES = listOf(
        Rule(
            category = "资金 / 支付相关操作",
            keywords = listOf(
                "确认支付", "立即支付", "去支付", "支付", "付款", "确认付款", "转账", "充值",
                "提现", "立即购买", "去购买", "购买", "下单", "提交订单", "确认订单", "结算",
                "打赏", "开通会员", "续费", "发红包", "塞红包",
            ),
            english = Regex(
                "\\b(pay|payment|purchase|buy now|checkout|order now|transfer|top up|withdraw|subscribe)\\b",
                RegexOption.IGNORE_CASE,
            ),
        ),
        Rule(
            category = "删除 / 卸载 / 清空类操作",
            keywords = listOf(
                "删除", "清空", "格式化", "卸载", "清除数据", "恢复出厂", "抹除", "永久删除",
                "移除设备", "解除安装",
            ),
            english = Regex(
                "\\b(delete|erase|wipe|format|uninstall|factory reset|clear data|clear all)\\b",
                RegexOption.IGNORE_CASE,
            ),
        ),
        Rule(
            category = "账号 / 退出登录类操作",
            keywords = listOf(
                "注销", "退出登录", "退出帐号", "退出账号", "解除绑定", "解绑", "停用账号",
                "删除账号", "切换账号",
            ),
            english = Regex(
                "\\b(log out|logout|sign out|deactivate|unlink)\\b",
                RegexOption.IGNORE_CASE,
            ),
        ),
    )

    /**
     * Returns a risk when [action] commits something sensitive. Only actions
     * that "commit" (taps, long presses, coordinate taps and text entry with
     * submit=true) are inspected, so merely opening an app or a page is never
     * interrupted.
     */
    fun assess(
        action: AgentAction,
        target: PromptElement?,
        nearby: List<PromptElement> = emptyList(),
    ): Risk? {
        val commits = when (action.type) {
            ActionType.TAP, ActionType.LONG_PRESS, ActionType.TAP_XY -> true
            ActionType.TYPE -> action.args.boolOrNull("submit") == true
            else -> false
        }
        if (!commits) return null

        val sources = ArrayList<Pair<String, String>>() // (origin, text)
        target?.let {
            if (it.text.isNotBlank()) sources.add("目标元素文字「${it.text}」" to it.text)
            if (it.desc.isNotBlank()) sources.add("目标元素描述「${it.desc}」" to it.desc)
        }
        if (action.thought.isNotBlank()) sources.add("主模型想法" to action.thought)
        if (action.type == ActionType.TAP_XY) {
            nearby.take(8).forEach { e ->
                if (e.text.isNotBlank()) sources.add("坐标附近文字「${e.text}」" to e.text)
                if (e.desc.isNotBlank()) sources.add("坐标附近描述「${e.desc}」" to e.desc)
            }
        }
        if (action.type == ActionType.TYPE) {
            action.args.rawString("text")?.takeIf { it.isNotBlank() && it.length <= 40 }?.let {
                sources.add("输入内容「$it」" to it)
            }
        }

        for (rule in RULES) {
            for ((origin, text) in sources) {
                val keyword = rule.keywords.firstOrNull { text.contains(it, ignoreCase = true) }
                if (keyword != null) return Risk(rule.category, keyword, origin)
                val match = rule.english.find(text)
                if (match != null) return Risk(rule.category, match.value, origin)
            }
        }
        return null
    }

    /** Elements whose center is close to the coordinate, used to judge tap_xy. */
    fun elementsNear(elements: List<PromptElement>, x: Int, y: Int, radius: Int = 140): List<PromptElement> =
        elements.map { it to ((it.cx - x) * (it.cx - x) + (it.cy - y) * (it.cy - y)) }
            .filter { it.second <= radius * radius }
            .sortedBy { it.second }
            .map { it.first }
}
