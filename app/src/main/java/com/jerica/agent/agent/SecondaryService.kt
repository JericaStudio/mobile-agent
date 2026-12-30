package com.jerica.agent.agent

import com.jerica.agent.core.AppSettings
import com.jerica.agent.core.SettingsStore
import com.jerica.agent.model.ChatMessage
import com.jerica.agent.model.GenerationConfig
import com.jerica.agent.model.ModelManager
import com.jerica.agent.model.ModelRole
import com.jerica.agent.model.contextFor
import com.jerica.agent.model.pathFor
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The secondary (small, fast) model's three collaboration jobs:
 *  1. distill a crowded screen into the elements worth showing the main model;
 *  2. verify that the main model's "finished" claim matches the final screen;
 *  3. suggest a way out when the main model is stuck.
 * Every method fails soft (returns null) so the main loop can continue.
 */
class SecondaryService(
    private val models: ModelManager,
    private val settingsStore: SettingsStore,
) {
    data class DistillResult(
        val summary: String,
        val keepIds: Set<Int>?,
        val note: String,
    )

    data class VerifyResult(val done: Boolean, val reason: String)

    @Volatile
    var lastError: String? = null
        private set

    /** Returns and clears the most recent soft failure (e.g. load failure). */
    fun consumeError(): String? {
        val e = lastError
        lastError = null
        return e
    }

    private suspend fun generateSafe(messages: List<ChatMessage>, config: GenerationConfig): String? =
        try {
            models.secondary.generate(messages = messages, config = config).text
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            lastError = t.message?.takeIf { it.isNotBlank() } ?: "副模型推理失败"
            null
        }

    private val settings: AppSettings get() = settingsStore.settings.value

    private fun configured(): Boolean {
        val s = settings
        return s.secondaryEnabled && !s.pathFor(ModelRole.SECONDARY).isNullOrBlank()
    }

    private fun budget(outputTokens: Int): Int =
        AgentPrompts.screenBudgetChars(settings.contextFor(ModelRole.SECONDARY), outputTokens)

    suspend fun distill(goal: String, appLabel: String, elements: List<PromptElement>): DistillResult? {
        if (!configured()) return null
        val result = generateSafe(
            messages = AgentPrompts.buildDistillMessages(
                goal = goal,
                appLabel = appLabel,
                elements = elements,
                maxKeep = 18,
                budgetChars = budget(192),
            ),
            config = GenerationConfig(
                maxTokens = 192,
                temperature = 0.2f,
                topP = 0.9f,
                topK = 20,
                minP = 0.05f,
                repeatPenalty = 1.05f,
            ),
        ) ?: return null

        val obj = JsonLoose.firstObject(result) ?: return null
        val summary = obj.rawString("summary", "screen_summary", "description", "概述", "摘要")
            ?.replace(Regex("\\s+"), " ")?.trim()?.take(80).orEmpty()
        val note = obj.rawString("note", "reason", "说明", "理由")
            ?.replace(Regex("\\s+"), " ")?.trim()?.take(60).orEmpty()
        val validIds = elements.map { it.id }.toSet()
        val keepElement = obj["keep"] ?: obj["ids"] ?: obj["elements"] ?: obj["relevant"] ?: obj["relevant_ids"]
        val keepIds: Set<Int>? = when (keepElement) {
            is JsonArray -> keepElement.mapNotNull { element ->
                when (element) {
                    is JsonPrimitive -> {
                        Regex("\\d+").find(element.content ?: "")?.value?.toIntOrNull()
                    }

                    is JsonObject -> element.intOrNull("id", "element_id", "index", "编号")
                    else -> null
                }
            }.filter { it in validIds }.toSet().takeIf { it.isNotEmpty() }

            is JsonPrimitive -> Regex("\\d+").findAll(keepElement.content ?: "")
                .mapNotNull { it.value.toIntOrNull() }.filter { it in validIds }.toSet().takeIf { it.isNotEmpty() }

            else -> null
        }
        if (summary.isBlank() && note.isBlank() && keepIds == null) return null
        return DistillResult(summary = summary, keepIds = keepIds, note = note)
    }

    suspend fun verify(
        goal: String,
        summary: String,
        appLabel: String,
        elements: List<PromptElement>,
    ): VerifyResult? {
        if (!configured()) return null
        val result = generateSafe(
            messages = AgentPrompts.buildVerifyMessages(
                goal = goal,
                summary = summary,
                appLabel = appLabel,
                elements = elements,
                budgetChars = budget(112),
            ),
            config = GenerationConfig(
                maxTokens = 112,
                temperature = 0.15f,
                topP = 0.9f,
                topK = 20,
                minP = 0.05f,
                repeatPenalty = 1.05f,
            ),
        ) ?: return null

        val obj = JsonLoose.firstObject(result)
        val done = obj?.boolOrNull("done", "completed", "passed", "ok", "完成", "通过")
            ?: Regex("\"done\"\\s*:\\s*(true|false)", RegexOption.IGNORE_CASE).find(result)?.groupValues?.get(1)?.equals("true", ignoreCase = true)
            ?: return null
        var reason = obj?.rawString("reason", "evidence", "comment", "explanation", "原因", "依据")
            ?.replace(Regex("\\s+"), " ")?.trim()?.take(80).orEmpty()
        if (reason.isBlank()) {
            reason = Regex("\"reason\"\\s*:\\s*\"([^\"]*)\"").find(result)?.groupValues?.get(1)?.trim().orEmpty()
        }
        if (reason.isBlank()) reason = if (done) "屏幕与报告一致" else "屏幕未能证明任务已完成"
        return VerifyResult(done = done, reason = reason)
    }

    suspend fun reflect(
        goal: String,
        recentSteps: List<String>,
        appLabel: String,
        elements: List<PromptElement>,
        isSelf: Boolean = false,
    ): String? {
        if (!configured() || recentSteps.isEmpty()) return null
        val result = generateSafe(
            messages = AgentPrompts.buildReflectMessages(
                goal = goal,
                recentSteps = recentSteps,
                appLabel = appLabel,
                elements = elements,
                budgetChars = budget(96),
                isSelf = isSelf,
            ),
            config = GenerationConfig(
                maxTokens = 96,
                temperature = 0.35f,
                topP = 0.9f,
                topK = 30,
                minP = 0.05f,
                repeatPenalty = 1.05f,
            ),
        ) ?: return null

        val advice = cleanAdvice(result)
        return advice.takeIf { it.isNotBlank() }?.take(140)
    }

    private fun cleanAdvice(raw: String): String {
        val text = JsonLoose.stripFences(raw)
            .lineSequence()
            .map { it.trim().trimStart('-', '*', '•', ' ').trim('"', '“', '”') }
            .filter { it.isNotEmpty() }
            .take(3)
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
        return text
    }
}


/**
 * A finish decision only needs a second opinion when the main model's report
 * is not corroborated by the visible screen, or a previous verification
 * already rejected the finish action.
 */
internal fun shouldVerifyFinish(
    summary: String,
    appLabel: String,
    elements: List<PromptElement>,
    visibleTexts: List<String>,
    previousRejections: Int,
): Boolean {
    if (previousRejections > 0) return true

    val genericLabels = setOf("确定", "取消", "返回", "更多", "首页", "关闭", "完成", "下一步", "搜索")
    val summaryText = summary.replace(Regex("\\s+"), " ").trim()
    if (summaryText.isBlank()) return true

    val evidence = sequence {
        yield(appLabel)
        yieldAll(visibleTexts)
        for (element in elements) {
            yield(element.text)
            yield(element.desc)
        }
    }.map { it.replace(Regex("\\s+"), " ").trim() }
        .filter { it.length >= 2 && it !in genericLabels }
        .distinct()

    // With no readable screen evidence, do not trust a completion claim alone.
    if (!evidence.any()) return true

    // A report that names visible content or the current app is corroborated.
    return evidence.none { summaryText.contains(it, ignoreCase = true) }
}
