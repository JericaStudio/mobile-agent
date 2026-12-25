package com.jerica.agent.agent

enum class AgentPhase(val label: String) {
    IDLE("空闲"),
    THINKING("主模型思考中"),
    ACTING("执行操作"),
    OBSERVING("观察界面"),
    DISTILLING("副模型筛选界面"),
    VERIFYING("副模型核验中"),
    REFLECTING("副模型分析中"),
    WAITING_CONFIRM("等待你确认"),
    WAITING_USER("等待你的回答"),
    STOPPING("正在停止"),
    FINISHED("已完成"),
    STOPPED("已停止"),
    ERROR("出错了"),
}

/** A sensitive step paused for explicit user approval. */
data class ConfirmRequest(
    val id: Long,
    val category: String,
    val actionSummary: String,
    val detail: String,
)

/** A question the main model asked via the `ask_user` action. */
data class UserQuestion(
    val id: Long,
    val question: String,
)

/** Everything the UI and the floating overlay need to reflect the live run. */
data class AgentUiState(
    val running: Boolean = false,
    val phase: AgentPhase = AgentPhase.IDLE,
    val step: Int = 0,
    val maxSteps: Int = 0,
    val headline: String = "",
    val goal: String? = null,
    val streaming: String = "",
    val pendingConfirm: ConfirmRequest? = null,
    val pendingQuestion: UserQuestion? = null,
    val tokensPerSecond: Double? = null,
    val secondaryActivity: String? = null,
)

enum class OverlayMode { HIDDEN, PILL, CONFIRM }

/** Compact projection consumed by the accessibility-service floating overlay. */
data class OverlayUi(
    val mode: OverlayMode = OverlayMode.HIDDEN,
    val title: String = "",
    val detail: String = "",
    val confirmId: Long = -1L,
    val waitingReply: Boolean = false,
    val canStop: Boolean = false,
)

fun AgentUiState.toOverlayUi(): OverlayUi {
    val confirm = pendingConfirm
    if (confirm != null) {
        return OverlayUi(
            mode = OverlayMode.CONFIRM,
            title = "需要你确认这一步操作",
            detail = buildString {
                append(confirm.actionSummary)
                append("\n风险类型：").append(confirm.category)
                append('\n').append(confirm.detail)
            }.take(700),
            confirmId = confirm.id,
            canStop = true,
        )
    }
    if (!running) return OverlayUi()
    val question = pendingQuestion
    return if (question != null) {
        OverlayUi(
            mode = OverlayMode.PILL,
            title = "Jerica 在等你的回答 · 点按返回",
            detail = question.question.take(60),
            waitingReply = true,
            canStop = phase != AgentPhase.STOPPING,
        )
    } else {
        OverlayUi(
            mode = OverlayMode.PILL,
            title = if (maxSteps > 0) "Jerica · 步骤 $step / $maxSteps" else "Jerica",
            detail = if (phase == AgentPhase.STOPPING) "正在停止…" else headline.ifBlank { phase.label },
            canStop = phase != AgentPhase.STOPPING,
        )
    }
}
