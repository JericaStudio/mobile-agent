package com.jerica.agent.agent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.jerica.agent.MainActivity
import com.jerica.agent.access.AgentAccessibilityService
import com.jerica.agent.access.OverlayHost
import com.jerica.agent.access.ScreenSnapshot
import com.jerica.agent.core.SettingsStore
import com.jerica.agent.core.TimelineItem
import com.jerica.agent.core.TimelineKind
import com.jerica.agent.core.TimelineStore
import com.jerica.agent.device.ActionResult
import com.jerica.agent.device.AppRepository
import com.jerica.agent.model.ChatMessage
import com.jerica.agent.model.GenerationConfig
import com.jerica.agent.model.LlamaEngine
import com.jerica.agent.model.ModelException
import com.jerica.agent.model.ModelManager
import com.jerica.agent.service.AgentForegroundService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * Application-scoped orchestrator that owns the agent loop, the conversation
 * with the primary model and the "pause and ask the human" handshakes used by
 * both the Compose UI and the accessibility overlay.
 */
class AgentController(
    context: Context,
    val settingsStore: SettingsStore,
    val timeline: TimelineStore,
    val models: ModelManager,
    val apps: AppRepository,
    val secondary: SecondaryService,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _live = MutableStateFlow(AgentUiState())
    val live: StateFlow<AgentUiState> = _live.asStateFlow()

    /** Only emits when something the floating overlay renders has changed. */
    val overlay: StateFlow<OverlayUi> = _live
        .map { it.toOverlayUi() }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, OverlayUi())

    private val conversation = ArrayList<ChatMessage>()
    private var job: Job? = null
    private var confirmDeferred: CompletableDeferred<Boolean>? = null
    private var questionDeferred: CompletableDeferred<String>? = null
    private var requestSeq = 0L

    // ---------------------------------------------------------------------
    // Public controls (called from the UI / overlay / notification)
    // ---------------------------------------------------------------------

    fun startTask(rawGoal: String) {
        val goal = rawGoal.trim().take(1000)
        if (goal.isEmpty()) return
        if (job?.isActive == true) {
            notice("任务正在进行中", "请等当前任务结束，或先点击停止按钮。", ok = false)
            return
        }
        val settings = settingsStore.settings.value
        Log.i(TAG, "task_start goalChars=${goal.length} maxSteps=${settings.maxSteps} visual=${settings.visualModeEnabled} gpu=${settings.gpuAcceleration}")
        if (!AgentAccessibilityService.connected.value || AgentAccessibilityService.instance == null) {
            notice(
                "尚未开启无障碍服务",
                "请先点击顶部“设置”或下方按钮开启「Jerica 屏幕操控」，否则 Jerica 无法读取屏幕和执行点击。",
                ok = false,
            )
            return
        }
        if (settings.primaryModelPath.isNullOrBlank()) {
            notice(
                "尚未导入主模型",
                "请先在设置中导入主模型 GGUF 文件（推荐 Qwen2.5-3B-Instruct Q4_K_M）。",
                ok = false,
            )
            return
        }

        // A pending safety self-check (no task running) is superseded by this task.
        confirmDeferred?.let { if (!it.isCompleted) it.cancel() }
        confirmDeferred = null

        conversation.clear()
        _live.value = AgentUiState(
            running = true,
            phase = AgentPhase.THINKING,
            maxSteps = settings.maxSteps,
            goal = goal,
            headline = "准备开始…",
        )
        timeline.add(TimelineItem(kind = TimelineKind.USER, body = goal))
        AgentForegroundService.start(appContext)

        job = scope.launch(Dispatchers.Main.immediate) {
            try {
                runTask(goal, settings.maxSteps)
            } catch (e: CancellationException) {
                finalizeStopped()
                throw e
            } catch (t: Throwable) {
                failTask(t)
            }
        }
    }

    /** Stops the running task as soon as the native decoder lets go. */
    fun stop() {
        val j = job
        if (j == null || !j.isActive) {
            // No task is running; the only thing that can still be waiting is
            // the standalone safety self-check panel.
            val d = confirmDeferred
            if (d != null && !d.isCompleted) d.cancel()
            return
        }
        if (_live.value.phase == AgentPhase.STOPPING) return
        _live.update {
            it.copy(
                phase = AgentPhase.STOPPING,
                headline = "正在停止…",
                pendingConfirm = null,
                pendingQuestion = null,
            )
        }
        confirmDeferred?.cancel()
        questionDeferred?.cancel()
        models.cancelAll()
        j.cancel()
    }

    fun respondToQuestion(rawText: String) {
        val answer = rawText.trim()
        if (answer.isEmpty()) return
        val deferred = questionDeferred ?: return
        val pending = _live.value.pendingQuestion ?: return
        if (deferred.isCompleted) return
        _live.update {
            it.copy(
                pendingQuestion = null,
                phase = AgentPhase.THINKING,
                headline = "已收到你的回答，继续思考…",
            )
        }
        deferred.complete(answer)
    }

    fun confirmSensitive(requestId: Long, allow: Boolean) {
        val pending = _live.value.pendingConfirm ?: return
        val deferred = confirmDeferred ?: return
        if (pending.id != requestId || deferred.isCompleted) return
        _live.update {
            it.copy(
                pendingConfirm = null,
                phase = if (allow) AgentPhase.ACTING else AgentPhase.THINKING,
                headline = if (allow) "已确认，正在执行…" else "已拒绝该操作",
            )
        }
        deferred.complete(allow)
    }

    /**
     * Shows the real sensitive-action confirmation panel (floating overlay, or
     * the in-app dialog when no overlay is available) without executing
     * anything. Lets the user verify that the safety net is working before
     * trusting it with payments or deletions.
     */
    fun runSafetyCheck() {
        if (job?.isActive == true) {
            notice("任务正在进行中", "请等当前任务结束后再测试安全确认。", ok = false)
            return
        }
        if (confirmDeferred != null) return
        val request = ConfirmRequest(
            id = ++requestSeq,
            category = "安全确认自检（不会执行任何真实操作）",
            actionSummary = "确认敏感操作保护",
            detail = "这是一次自检：能看到这个面板，说明遇到付款、删除、卸载、退出登录等敏感操作时，Jerica 会先暂停并请你确认。\n无论选择“允许执行”还是“拒绝”，都不会对手机做任何操作。",
        )
        val deferred = CompletableDeferred<Boolean>()
        confirmDeferred = deferred
        _live.update {
            it.copy(
                phase = AgentPhase.WAITING_CONFIRM,
                headline = "等待你确认：${request.actionSummary}",
                pendingConfirm = request,
                streaming = "",
            )
        }
        scope.launch {
            var result: Boolean? = null
            var stoppedByUser = false
            try {
                result = deferred.await()
            } catch (e: CancellationException) {
                stoppedByUser = _live.value.pendingConfirm?.id == request.id
            } finally {
                if (confirmDeferred === deferred) confirmDeferred = null
                if (result == null && _live.value.pendingConfirm?.id == request.id) {
                    _live.update { it.copy(pendingConfirm = null, phase = AgentPhase.IDLE, headline = "") }
                } else if (result != null && job?.isActive != true && _live.value.pendingConfirm == null) {
                    _live.update { it.copy(phase = AgentPhase.IDLE, headline = "") }
                }
            }
            if (result == null && !stoppedByUser) return@launch
            val body = when (result) {
                true -> "你选择了「允许执行」。在真实任务中，只有你同意后 Jerica 才会执行这一步。"
                false -> "你选择了「拒绝」。在真实任务中，被拒绝的操作不会执行。"
                else -> "自检被停止，没有执行任何操作。"
            }
            timeline.add(TimelineItem(kind = TimelineKind.NOTICE, title = "安全确认自检完成", body = body, ok = true))
        }
    }

    /** Clears the visible timeline and the in-memory conversation. */
    fun clearConversation() {
        if (job?.isActive == true) return
        timeline.clear()
        conversation.clear()
        _live.value = AgentUiState()
    }

    // ---------------------------------------------------------------------
    // Agent loop
    // ---------------------------------------------------------------------

    private suspend fun CoroutineScope.runTask(goal: String, maxSteps: Int) {
        val service = AgentAccessibilityService.instance
            ?: throw ModelException("无障碍服务已断开，请重新开启后再试")

        // Load the primary model before the first observation so the user sees
        // why the first step can take a few seconds.
        updateLive { it.copy(phase = AgentPhase.THINKING, headline = "正在加载主模型（首次加载需要几秒）…", streaming = "") }
        val modelLoadStart = SystemClock.elapsedRealtime()
        models.primary.ensureLoaded()
        Log.i(TAG, "model_ready role=primary elapsedMs=${SystemClock.elapsedRealtime() - modelLoadStart}")
        val initialSettings = settingsStore.settings.value
        val visualMode = initialSettings.visualModeEnabled
        if (visualMode) {
            val visionPath = initialSettings.visionModelPath
                ?: throw ModelException("视觉模式已开启，但尚未导入 Qwen3-VL-2B 视觉模型")
            val mmprojPath = initialSettings.visionMmprojPath
                ?: throw ModelException("视觉模式已开启，但尚未导入配套 mmproj 文件")
            updateLive { it.copy(phase = AgentPhase.OBSERVING, headline = "正在加载视觉模型和 mmproj…") }
            val visionLoadStart = SystemClock.elapsedRealtime()
            models.vision.load(
                modelPath = visionPath,
                mmprojPath = mmprojPath,
                nCtx = 4096,
                nThreads = if (initialSettings.threads > 0) initialSettings.threads else 4,
                nBatch = 512,
                useGpu = initialSettings.gpuAcceleration,
            )
            Log.i(TAG, "model_ready role=vision elapsedMs=${SystemClock.elapsedRealtime() - visionLoadStart}")
        }

        val dm = service.resources.displayMetrics
        val installed = withContext(Dispatchers.Default) { apps.promptLabels(32) }
        conversation.add(
            ChatMessage(
                "system",
                AgentPrompts.buildSystemPrompt(
                    installed,
                    dm.widthPixels.coerceAtLeast(1),
                    dm.heightPixels.coerceAtLeast(1),
                    androidVersion = "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
                ),
            ),
        )
        // The very first user turn carries the actual task goal. It sits right
        // after the system prompt so the KV-cache prefix stays stable while
        // every later observation can refer back to the task.
        conversation.add(ChatMessage("user", AgentPrompts.buildTaskMessage(goal)))

        var step = 0
        var parseFailures = 0
        var invalidTargetStreak = 0
        var lastInvalidTargetActionKey: String? = null
        var finishRejections = 0
        var unchangedStreak = 0
        var reflectUsed = false
        var lastActionKey: String? = null
        var pendingFeedback: String? = null
        var visionHint: String? = null
        var secondaryNote: String? = null
        var systemNote: String? = null
        var secondaryBlocked = false
        var emptyScreenReflectedPackage: String? = null
        val recentSteps = ArrayList<String>()

        while (isActive) {
            if (step >= maxSteps) {
                finishWithLimit(maxSteps, step)
                return
            }
            step++

            // --- 1. Observe the screen -------------------------------------
            updateLive {
                it.copy(
                    phase = AgentPhase.OBSERVING,
                    step = step,
                    headline = "正在读取当前屏幕…",
                    streaming = "",
                    secondaryActivity = null,
                )
            }
            val settings = settingsStore.settings.value
            val observeStart = SystemClock.elapsedRealtime()
            val snapshot = captureObservation(service, visualMode, goal, visionHint)
            Log.i(
                TAG,
                "screen_observed step=$step mode=${if (snapshot.visualMode) "screenshot" else "accessibility"} " +
                    "app=${snapshot.appLabel} elements=${snapshot.elements.size} texts=${snapshot.visibleTexts.size} " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - observeStart}",
            )
            var secondaryUsable = settings.secondaryEnabled &&
                !settings.secondaryModelPath.isNullOrBlank() && !secondaryBlocked

            if (snapshot.elements.isNotEmpty() || snapshot.visibleTexts.isNotEmpty()) {
                emptyScreenReflectedPackage = null
            } else if (!snapshot.isSelf && secondaryUsable &&
                emptyScreenReflectedPackage != snapshot.packageName
            ) {
                emptyScreenReflectedPackage = snapshot.packageName
                updateLive { it.copy(phase = AgentPhase.REFLECTING, headline = "页面没有可读取内容，副模型正在诊断…") }
                val advice = withContext(Dispatchers.Default) {
                    secondary.reflect(
                        goal,
                        recentSteps + "第 $step 步：当前应用页面没有可读取的无障碍元素或文字，无法可靠判断操作目标",
                        snapshot.appLabel,
                        snapshot.elements,
                        isSelf = snapshot.isSelf,
                    )
                }
                val err = secondary.consumeError()
                if (err != null) {
                    secondaryBlocked = true
                    secondaryUsable = false
                    notice("副模型暂时不可用", "$err。本次任务将只使用主模型继续。", ok = false)
                }
                if (!advice.isNullOrBlank()) {
                    secondaryNote = "当前页面没有可读取的元素或文字。副模型建议：$advice"
                    timeline.add(
                        TimelineItem(
                            kind = TimelineKind.NOTICE,
                            title = "页面观察异常：副模型诊断",
                            body = advice,
                            meta = "应用：${snapshot.appLabel}（${snapshot.packageName}）",
                            ok = false,
                            step = step,
                        ),
                    )
                }
            }

            var elementsForPrompt = snapshot.elements
            var distillNote: String? = null
            val obsSecondaryNote = secondaryNote
            secondaryNote = null
            val obsSystemNote = systemNote
            systemNote = null

            // --- 2. Secondary model distills crowded screens ----------------
            if (secondaryUsable && snapshot.elements.size > elementLimitFor(settings.primaryContext)) {
                updateLive { it.copy(phase = AgentPhase.DISTILLING, headline = "副模型正在筛选界面元素…") }
                val distilled = withContext(Dispatchers.Default) {
                    secondary.distill(goal, snapshot.appLabel, snapshot.elements)
                }
                val err = secondary.consumeError()
                if (err != null) {
                    secondaryBlocked = true
                    secondaryUsable = false
                    notice("副模型暂时不可用", "$err。本次任务将只使用主模型继续。", ok = false)
                }
                if (distilled != null) {
                    val keepIds = distilled.keepIds
                    if (!keepIds.isNullOrEmpty()) {
                        val keep = snapshot.elements.filter { it.id in keepIds }
                        val rest = snapshot.elements.filter { it.id !in keepIds }
                        elementsForPrompt = (keep + rest).take(elementLimitFor(settings.primaryContext))
                    } else if (snapshot.elements.size > elementLimitFor(settings.primaryContext)) {
                        // The secondary model failed to pick ids; fall back to the
                        // top-of-screen elements the main model would see anyway.
                        elementsForPrompt = snapshot.elements.take(elementLimitFor(settings.primaryContext))
                    }
                    val parts = ArrayList<String>(2)
                    if (distilled.summary.isNotBlank()) parts.add("画面：${distilled.summary}")
                    if (distilled.note.isNotBlank()) parts.add("筛选理由：${distilled.note}")
                    distillNote = parts.joinToString("；").takeIf { it.isNotBlank() }
                    if (distillNote != null) {
                        updateLive { it.copy(secondaryActivity = "副模型：$distillNote") }
                    }
                }
            }

            // --- 3. Build this turn's observation ---------------------------
            val observation = AgentPrompts.buildObservation(
                appLabel = snapshot.appLabel,
                packageName = snapshot.packageName,
                width = snapshot.width,
                height = snapshot.height,
                elements = elementsForPrompt,
                isSelf = snapshot.isSelf,
                visualMode = snapshot.visualMode,
                visibleTexts = snapshot.visibleTexts,
                imeVisible = snapshot.imeVisible,
                hasScrollable = snapshot.hasScrollable,
                feedback = pendingFeedback,
                secondaryNote = listOfNotNull(obsSecondaryNote, distillNote?.let { "副模型已筛选界面：$it" })
                    .joinToString("；").takeIf { it.isNotBlank() },
                extraNote = listOfNotNull(
                    obsSystemNote,
                    if (snapshot.visualMode) {
                        "截图识别摘要：${snapshot.visualSummary}。当前屏幕内容来自截图视觉识别，元素坐标已换算为设备原始屏幕像素坐标。"
                    } else null,
                ).joinToString("；").takeIf { it.isNotBlank() },
                totalElements = snapshot.elements.size,
                truncated = snapshot.truncated || elementsForPrompt.size < snapshot.elements.size,
                goal = goal,
            )
            pendingFeedback = null
            conversation.add(ChatMessage("user", observation))
            // Only log non-sensitive counters so prompt regressions are visible in logcat.
            val attrTagCount = Regex("\\[(?:可点击|可输入|可滚动|可长按|可勾选)").findAll(observation).count()
            val scrollRegionCount = observation.lines().count { it.contains("滚动区域") }
            Log.d(
                TAG,
                "observation chars=${observation.length} elements=${elementsForPrompt.size} " +
                    "goalIncluded=${observation.contains("【用户任务】")} attrTags=$attrTagCount scrollRegions=$scrollRegionCount",
            )

            // --- 4. Primary model decides the next action -------------------
            updateLive { it.copy(phase = AgentPhase.THINKING, headline = "主模型正在思考下一步…", streaming = "") }
            val raw = generatePrimary(conversation)

            val parsed = ActionParser.parse(raw)
            if (parsed is ActionParseResult.Failure) {
                parseFailures++
                Log.w(
                    TAG,
                    "action_parse_failed attempt=$parseFailures step=$step reason=${parsed.reason} " +
                        "rawChars=${raw.length} rawSnippet=${(parsed.rawSnippet ?: raw).replace(Regex("\\s+"), " ").take(240)}",
                )
                conversation.add(ChatMessage("assistant", raw.trim().take(1200)))
                timeline.add(
                    TimelineItem(
                        kind = TimelineKind.NOTICE,
                        title = "模型输出无法解析（第 $parseFailures 次）",
                        body = parsed.reason,
                        meta = parsed.rawSnippet,
                        ok = false,
                        step = step,
                    ),
                )
                if (parseFailures >= 3) {
                    failTask(
                        ModelException(
                            "主模型连续 3 次没有输出可执行的 JSON 动作，任务已停止。可以尝试更换模型、提高主模型上下文长度，或把任务描述得更具体。",
                        ),
                    )
                    return
                }
                if (secondaryUsable && parseFailures == 1) {
                    updateLive { it.copy(phase = AgentPhase.REFLECTING, headline = "主模型输出异常，副模型正在诊断…") }
                    val advice = withContext(Dispatchers.Default) {
                        secondary.reflect(
                            goal,
                            recentSteps + "第 $step 步：主模型输出无法解析（${parsed.reason}）",
                            snapshot.appLabel,
                            snapshot.elements,
                            isSelf = snapshot.isSelf,
                        )
                    }
                    val err = secondary.consumeError()
                    if (err != null) {
                        secondaryBlocked = true
                        secondaryUsable = false
                        notice("副模型暂时不可用", "$err。本次任务将只使用主模型继续。", ok = false)
                    }
                    if (!advice.isNullOrBlank()) {
                        pendingFeedback = "副模型诊断建议：$advice。请重新判断原始任务并输出合法 JSON。"
                    }
                }
                if (pendingFeedback == null) {
                    pendingFeedback =
                        "你上一条输出无法解析为动作（${parsed.reason}）。请根据用户原始目标重新判断是否需要操作手机；" +
                        "只有用户明确要求打开某个具体应用时才能使用 open_app，并且 args.name 或 args.package 至少一个非空。" +
                        "如果这是信息问答或解释请求，请直接使用 finish 回答，不要为了执行工具而虚构应用。"
                }
                continue
            }
            parseFailures = 0
            val action = (parsed as ActionParseResult.Success).action
            // The primary model chooses what the next screenshot should focus on.
            visionHint = action.visionHint
            Log.d(
                TAG,
                "action_decision step=$step action=${action.type.wire} args=${action.args} " +
                    "thought=\"${action.thought.replace(Regex("\\s+"), " ").take(160)}\" " +
                    "screen=${snapshot.appLabel} package=${snapshot.packageName} elements=${snapshot.elements.size}",
            )
            val args = action.args

            // --- 5. ask_user: pause until the human replies ------------------
            if (action.type == ActionType.ASK_USER) {
                val question = args.rawString("question")?.trim().orEmpty().ifBlank { "请告诉 Jerica 下一步该怎么做？" }
                conversation.add(ChatMessage("assistant", raw.trim().take(1200)))
                val qid = ++requestSeq
                timeline.add(
                    TimelineItem(
                        kind = TimelineKind.QUESTION,
                        title = "Jerica 想问你",
                        body = question,
                        step = step,
                    ),
                )
                questionDeferred = CompletableDeferred()
                updateLive {
                    it.copy(
                        phase = AgentPhase.WAITING_USER,
                        headline = "等待你的回答",
                        streaming = "",
                        pendingQuestion = UserQuestion(qid, question),
                    )
                }
                // The reply is typed in Jerica's own input bar, so surface the
                // app instead of leaving the user on another screen wondering
                // why nothing is happening.
                bringAppToFront()
                val answer = try {
                    questionDeferred!!.await()
                } finally {
                    questionDeferred = null
                    _live.update { if (it.pendingQuestion?.id == qid) it.copy(pendingQuestion = null) else it }
                }
                timeline.add(TimelineItem(kind = TimelineKind.USER, title = "你的回答", body = answer))
                pendingFeedback = "用户已回答你的问题：${answer.take(800)}"
                unchangedStreak = 0
                reflectUsed = false
                lastActionKey = null
                continue
            }

            // --- 6. finish: secondary model verifies before accepting --------
            if (action.type == ActionType.FINISH) {
                val summary = args.rawString("summary")?.trim().orEmpty().ifBlank {
                    action.thought.ifBlank { "任务已结束。" }
                }
                conversation.add(ChatMessage("assistant", raw.trim().take(1200)))

                var verifyNote: String? = null
                var rejectedBySecondary = false
                var rejectReason = ""

                val shouldVerify = shouldVerifyFinish(
                    summary = summary,
                    appLabel = snapshot.appLabel,
                    elements = snapshot.elements,
                    visibleTexts = snapshot.visibleTexts,
                    previousRejections = finishRejections,
                )
                if (secondaryUsable && shouldVerify) {
                    updateLive { it.copy(phase = AgentPhase.VERIFYING, headline = "副模型正在核验任务结果…", streaming = "") }
                } else if (secondaryUsable) {
                    Log.d(TAG, "secondary_verify_skipped step=$step reason=screen_evidence_matches_summary")
                }
                if (secondaryUsable && shouldVerify) {
                    val verification = withContext(Dispatchers.Default) {
                        secondary.verify(goal, summary, snapshot.appLabel, snapshot.elements)
                    }
                    val err = secondary.consumeError()
                    if (err != null) {
                        secondaryBlocked = true
                        secondaryUsable = false
                        notice("副模型暂时不可用", "$err。本次任务将只使用主模型继续。", ok = false)
                    }
                    if (verification != null) {
                        if (verification.done) {
                            verifyNote = "副模型已核验：${verification.reason}"
                        } else if (finishRejections < MAX_FINISH_REJECTIONS) {
                            finishRejections++
                            rejectedBySecondary = true
                            rejectReason = verification.reason
                            timeline.add(
                                TimelineItem(
                                    kind = TimelineKind.NOTICE,
                                    title = "副模型核验未通过（第 $finishRejections 次）",
                                    body = verification.reason,
                                    meta = "主模型报告：${summary.take(120)}",
                                    ok = false,
                                    step = step,
                                ),
                            )
                        } else {
                            verifyNote = "副模型仍有疑问：${verification.reason}（已多次未通过，按主模型报告结束）"
                        }
                    }
                }
                if (rejectedBySecondary) {
                    pendingFeedback = "副模型核验后认为任务还没有完成：$rejectReason。请根据当前界面继续操作，把目标结果真正做出来。" +
                        "如果确认已经完成，请通过新的操作让结果留在屏幕上，或再次 finish 并解释原因；不要只是重复同样的总结。"
                    continue
                }

                val answerTitle = if (verifyNote != null && verifyNote.startsWith("副模型仍有疑问")) "任务结束（有保留）" else "任务完成"
                timeline.add(
                    TimelineItem(
                        kind = TimelineKind.ANSWER,
                        title = answerTitle,
                        body = summary,
                        note = verifyNote,
                        ok = true,
                        step = step,
                    ),
                )
                _live.update {
                    AgentUiState(
                        running = false,
                        phase = AgentPhase.FINISHED,
                        step = step,
                        maxSteps = maxSteps,
                        headline = "任务完成",
                        goal = goal,
                        tokensPerSecond = it.tokensPerSecond,
                    )
                }
                Log.i(TAG, "task_finished step=$step verified=${verifyNote != null}")
                AgentForegroundService.stop(appContext)
                return
            }

            // --- 6b. Refuse to replay an action that already did nothing ------
            // Small local models sometimes repeat a failed call verbatim. Executing
            // it again cannot change the screen, so intercept it and make the
            // failure explicit instead of burning the remaining step budget.
            if (lastActionKey != null && action.actionKey == lastActionKey) {
                conversation.add(ChatMessage("assistant", raw.trim().take(1200)))
                timeline.add(
                    TimelineItem(
                        kind = TimelineKind.STEP,
                        title = "步骤 $step · ${action.summary}",
                        body = action.thought.ifBlank { "（主模型没有写下想法）" },
                        meta = "未执行（系统拦截）：刚才已经做过完全相同的动作「${action.summary}」，界面没有任何变化。请换一个动作或换一个参数。",
                        ok = false,
                        step = step,
                        action = action.type.wire,
                    ),
                )
                pendingFeedback = "系统拦截：你刚才已经执行过完全相同的动作「${action.summary}」，界面没有发生任何变化，再执行一次也没有用。" +
                    "不要重复它。请根据【当前界面】换一个不同的动作或不同的参数。"
                if (secondaryUsable && !reflectUsed) {
                    reflectUsed = true
                    updateLive { it.copy(phase = AgentPhase.REFLECTING, headline = "检测到重复动作，副模型正在诊断…") }
                    val advice = withContext(Dispatchers.Default) {
                        secondary.reflect(
                            goal,
                            recentSteps + "第 $step 步：重复动作「${action.summary}」已被系统拦截",
                            snapshot.appLabel,
                            snapshot.elements,
                            isSelf = snapshot.isSelf,
                        )
                    }
                    val err = secondary.consumeError()
                    if (err != null) {
                        secondaryBlocked = true
                        secondaryUsable = false
                        notice("副模型暂时不可用", "$err。本次任务将只使用主模型继续。", ok = false)
                    }
                    if (!advice.isNullOrBlank()) {
                        pendingFeedback += " 副模型诊断建议：$advice"
                    }
                }
                systemNote = "上一条动作「${action.summary}」被系统拦截了。必须换一种做法：换一个应用名称、换一个元素编号，或改用其他动作。"
                continue
            }

            // --- 7. Validate the action against the observed screen ----------
            val targetId = when (action.type) {
                ActionType.TAP, ActionType.LONG_PRESS, ActionType.TYPE -> args.intOrNull("id")
                else -> null
            }
            val target: PromptElement? = targetId?.let { id -> snapshot.elements.firstOrNull { it.id == id } }
            val targetRole = target?.role ?: "none"
            val targetCenter = target?.let { "${it.cx},${it.cy}" } ?: "none"
            val targetClickable = target?.clickable ?: false
            val targetEnabled = target?.enabled ?: false
            Log.d(
                TAG,
                "action_target step=$step targetId=${target?.id ?: -1} role=$targetRole " +
                    "center=$targetCenter clickable=$targetClickable enabled=$targetEnabled",
            )

            if (snapshot.isSelf && action.type in SELF_BLOCKED_ACTIONS) {
                conversation.add(ChatMessage("assistant", raw.trim().take(1200)))
                val fb = "当前界面是 Jerica 自己的界面，不能在这里执行「${action.type.wire}」。" +
                    "需要操作手机时请用 open_app 打开目标应用，args 的 name 填应用名称；不需要操作手机时直接 finish 回答用户。"
                timeline.add(
                    TimelineItem(
                        kind = TimelineKind.STEP,
                        title = "步骤 $step · ${action.summary}",
                        body = action.thought.ifBlank { "（主模型没有写下想法）" },
                        meta = "未执行：$fb",
                        ok = false,
                        step = step,
                        action = action.type.wire,
                    ),
                )
                pendingFeedback = fb
                continue
            }

            val targetRequired = action.type in setOf(ActionType.TAP, ActionType.LONG_PRESS, ActionType.TYPE)
            if (targetRequired && (targetId == null || target == null)) {
                invalidTargetStreak++
                val repeatedInvalidTarget = lastInvalidTargetActionKey == action.actionKey
                lastInvalidTargetActionKey = action.actionKey
                val available = if (snapshot.elements.isEmpty()) {
                    "当前界面没有任何可操作元素"
                } else {
                    "当前可用编号为 ${snapshot.elements.first().id}–${snapshot.elements.last().id}（共 ${snapshot.elements.size} 个）"
                }
                val targetDescription = targetId?.let { "元素编号 [$it] 不存在" } ?: "动作缺少有效元素编号"
                val fb = "$targetDescription，$available。当前屏幕没有可验证的操作目标，禁止猜测编号或改用坐标盲点；请先 wait 重新观察，若仍无界面信息则 ask_user 请求用户接管，或 finish 说明无法读取页面。"
                Log.w(
                    TAG,
                    "invalid_target step=$step id=$targetId streak=$invalidTargetStreak " +
                        "repeated=$repeatedInvalidTarget visual=${snapshot.visualMode} elements=${snapshot.elements.size}",
                )
                conversation.add(ChatMessage("assistant", raw.trim().take(1200)))
                timeline.add(
                    TimelineItem(
                        kind = TimelineKind.STEP,
                        title = "步骤 $step · ${action.summary}",
                        body = action.thought.ifBlank { "（主模型没有写下想法）" },
                        meta = "未执行：$fb",
                        ok = false,
                        step = step,
                        action = action.type.wire,
                    ),
                )
                if (repeatedInvalidTarget ||
                    (snapshot.visualMode && snapshot.elements.isEmpty()) ||
                    invalidTargetStreak >= MAX_INVALID_TARGET_STREAK
                ) {
                    val reason = when {
                        snapshot.visualMode && snapshot.elements.isEmpty() ->
                            "视觉识别没有返回带坐标的控件，文字描述不能作为点击坐标。"
                        repeatedInvalidTarget ->
                            "模型重复提出相同的无效目标 [$targetId]。"
                        else ->
                            "连续 $invalidTargetStreak 次收到不存在的界面元素编号。"
                    }
                    finishWithError(
                        "操作目标无法定位",
                        "$reason 已停止任务，避免盲目操作和重复消耗推理时间。当前应用：${snapshot.appLabel}（${snapshot.packageName}）。请确认页面可见，并重试；如果是视觉模式，请确保视觉模型能识别出带坐标的控件。",
                        step,
                    )
                    return
                }
                if (secondaryUsable && invalidTargetStreak == 1) {
                    updateLive { it.copy(phase = AgentPhase.REFLECTING, headline = "操作目标无效，副模型正在诊断…") }
                    val advice = withContext(Dispatchers.Default) {
                        secondary.reflect(
                            goal,
                            recentSteps + "第 $step 步：目标元素无效（$targetDescription；$available）",
                            snapshot.appLabel,
                            snapshot.elements,
                            isSelf = snapshot.isSelf,
                        )
                    }
                    val err = secondary.consumeError()
                    if (err != null) {
                        secondaryBlocked = true
                        secondaryUsable = false
                        notice("副模型暂时不可用", "$err。本次任务将只使用主模型继续。", ok = false)
                    }
                    if (!advice.isNullOrBlank()) {
                        pendingFeedback = "$fb 副模型诊断建议：$advice"
                    }
                }
                if (pendingFeedback == null || invalidTargetStreak > 1) pendingFeedback = fb
                continue
            } else if (targetRequired) {
                invalidTargetStreak = 0
                lastInvalidTargetActionKey = null
            }

            if (action.type == ActionType.TAP_XY &&
                snapshot.elements.none { it.clickable && it.enabled }
            ) {
                val fb = "当前屏幕没有识别到带有效坐标的可点击控件；可见文字不能作为点击坐标依据，系统已拦截。请 wait 后重新观察；如果仍无法识别，请 ask_user 请求用户接管或 finish 说明无法读取页面。"
                Log.w(TAG, "blind_coordinate_tap_blocked step=$step package=${snapshot.packageName} visual=${snapshot.visualMode} elements=${snapshot.elements.size}")
                conversation.add(ChatMessage("assistant", raw.trim().take(1200)))
                timeline.add(
                    TimelineItem(
                        kind = TimelineKind.STEP,
                        title = "步骤 $step · 坐标点击",
                        body = action.thought.ifBlank { "（主模型没有写下想法）" },
                        meta = "未执行：$fb",
                        ok = false,
                        step = step,
                        action = action.type.wire,
                    ),
                )
                pendingFeedback = fb
                continue
            }

            // --- 8. Safety net for sensitive commits -------------------------
            val nearby = if (action.type == ActionType.TAP_XY) {
                SensitiveGuard.elementsNear(
                    snapshot.elements,
                    args.intOrNull("x") ?: -1,
                    args.intOrNull("y") ?: -1,
                )
            } else {
                emptyList()
            }
            val risk = if (settings.confirmSensitive) SensitiveGuard.assess(action, target, nearby) else null

            val stepTitle = "步骤 $step · ${action.summary}"
            val stepCard = timeline.add(
                TimelineItem(
                    kind = TimelineKind.STEP,
                    title = if (risk != null) "$stepTitle（敏感操作）" else stepTitle,
                    body = action.thought.ifBlank { "（主模型没有写下想法）" },
                    meta = "参数：${action.args}",
                    note = distillNote?.let { "副模型：$it" },
                    ok = true,
                    step = step,
                    action = action.type.wire,
                ),
            )
            conversation.add(ChatMessage("assistant", raw.trim().take(1200)))

            if (risk != null) {
                val detail = buildString {
                    append("命中：").append(risk.keyword).append("（").append(risk.source).append("）\n")
                    if (target != null) {
                        append("目标元素：[").append(target.id).append("] ")
                            .append(target.text.ifBlank { target.desc }.ifBlank { target.role }).append('\n')
                    }
                    if (action.thought.isNotBlank()) append("主模型想法：").append(action.thought.take(120))
                }.trim()
                val request = ConfirmRequest(++requestSeq, risk.category, action.summary, detail)
                confirmDeferred = CompletableDeferred()
                updateLive {
                    it.copy(
                        phase = AgentPhase.WAITING_CONFIRM,
                        headline = "等待你确认：${action.summary}",
                        streaming = "",
                        pendingConfirm = request,
                    )
                }
                if (!OverlayHost.available.value) bringAppToFront()
                val approved = try {
                    confirmDeferred!!.await()
                } finally {
                    confirmDeferred = null
                    _live.update { if (it.pendingConfirm?.id == request.id) it.copy(pendingConfirm = null) else it }
                }
                if (!approved) {
                    val message = "你拒绝了该敏感操作，未执行"
                    timeline.update(stepCard.id) {
                        it.copy(ok = false, meta = "参数：${action.args}\n结果：$message")
                    }
                    pendingFeedback = "用户拒绝执行敏感操作「${action.summary}」（类型：${risk.category}）。不要再次尝试该操作；" +
                        "如果用户有别的需求请先询问，否则直接 finish 并如实说明用户拒绝了该操作。"
                    unchangedStreak = 0
                    reflectUsed = false
                    lastActionKey = null
                    continue
                }
                updateLive { it.copy(phase = AgentPhase.ACTING, headline = "已获确认，正在执行：${action.summary}") }
            } else {
                updateLive { it.copy(phase = AgentPhase.ACTING, headline = "正在执行：${action.summary}", streaming = "") }
            }

            // --- 9. Execute ---------------------------------------------------
            val actionStart = SystemClock.elapsedRealtime()
            val result = executeAction(service, snapshot, action, target)
            Log.i(
                TAG,
                "action_result step=$step action=${action.type.wire} ok=${result.ok} " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - actionStart}",
            )
            timeline.update(stepCard.id) {
                it.copy(ok = result.ok, meta = "参数：${action.args}\n结果：${result.message}")
            }
            recentSteps.add("第 $step 步：${action.summary} → ${result.message}")
            if (recentSteps.size > 12) recentSteps.removeAt(0)
            pendingFeedback = if (result.ok) result.message
            else "操作未成功：${result.message}。下一步请换一种做法，不要重复同样的参数。"

            if (action.type == ActionType.WAIT) {
                // A wait action already consumed its delay; the next observation
                // will show whether anything changed.
                continue
            }

            // --- 10. Let the UI settle, then track stuck states ----------------
            updateLive { it.copy(phase = AgentPhase.OBSERVING, headline = "正在确认操作后的界面…") }
            val settleDelayMs = observationDelayFor(action.type, settings.stepDelayMs)
            val after = awaitScreenStable(service, settleDelayMs, snapshot)
            val changed = after.signature() != snapshot.signature()
            Log.d(
                TAG,
                "action_observed step=$step action=${action.type.wire} resultOk=${result.ok} " +
                    "before=${snapshot.appLabel}/${snapshot.packageName} beforeElements=${snapshot.elements.size} " +
                    "after=${after.appLabel}/${after.packageName} afterElements=${after.elements.size} changed=$changed",
            )
            if (changed) {
                unchangedStreak = 0
                reflectUsed = false
                lastActionKey = null
            } else {
                unchangedStreak++
                val repeated = action.actionKey == lastActionKey
                lastActionKey = action.actionKey
                if (repeated) {
                    pendingFeedback = "${pendingFeedback ?: result.message}（你重复了与上一步相同的动作，界面没有变化，请换一种做法）"
                }
                if (unchangedStreak >= 2 && !reflectUsed) {
                    reflectUsed = true
                    if (secondaryUsable) {
                        updateLive {
                            it.copy(
                                phase = AgentPhase.REFLECTING,
                                headline = "界面没有变化，副模型正在分析原因…",
                            )
                        }
                        val advice = withContext(Dispatchers.Default) {
                            secondary.reflect(goal, recentSteps, after.appLabel, after.elements, isSelf = after.isSelf)
                        }
                        val err = secondary.consumeError()
                        if (err != null) {
                            secondaryBlocked = true
                            secondaryUsable = false
                            notice("副模型暂时不可用", "$err。本次任务将只使用主模型继续。", ok = false)
                        }
                        if (!advice.isNullOrBlank()) {
                            secondaryNote = "界面已连续 $unchangedStreak 步没有变化。副模型建议：$advice"
                            timeline.add(
                                TimelineItem(
                                    kind = TimelineKind.NOTICE,
                                    title = "副模型提示：换一种做法",
                                    body = advice,
                                    meta = "连续 $unchangedStreak 步界面没有变化",
                                    step = step,
                                ),
                            )
                        }
                    }
                }
                if (unchangedStreak >= 3 && secondaryNote == null) {
                    secondaryNote = "界面已经连续 $unchangedStreak 步没有变化。请不要再重复同样的动作，" +
                        "换一种做法：点击其他元素、滑动屏幕、返回上一页、用 open_app 重新打开应用，或 ask_user。"
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Primary model generation & context fitting
    // ---------------------------------------------------------------------

    private suspend fun generatePrimary(history: MutableList<ChatMessage>): String {
        val engine = models.primary
        val nCtx = engine.contextSize()
        val replyTokens = AgentPrompts.primaryReplyTokens(nCtx)
        val messages = fitConversationForPrimary(history, engine, nCtx, replyTokens)
        Log.d(
            TAG,
            "primary prompt nCtx=$nCtx replyTokens=$replyTokens " +
                "messages=${messages.size} promptChars=${messages.sumOf { it.content.length }}",
        )
        val buffer = StringBuilder()
        var lastEmit = 0L
        val result = engine.generate(
            messages = messages,
            config = GenerationConfig(
                maxTokens = replyTokens,
                temperature = 0.3f,
                topP = 0.9f,
                topK = 40,
                minP = 0.05f,
                repeatPenalty = 1.08f,
            ),
            onToken = { piece ->
                buffer.append(piece)
                val now = SystemClock.elapsedRealtime()
                if (now - lastEmit >= 80L) {
                    lastEmit = now
                    val preview = previewThought(buffer.toString())
                    _live.update { if (it.phase == AgentPhase.THINKING) it.copy(streaming = preview) else it }
                }
            },
        )
        val decodeMs = (result.durationMs - result.firstTokenMs).coerceAtLeast(0L)
        Log.d(
            TAG,
            "primary generation promptTokens=${result.promptTokens} generatedTokens=${result.generatedTokens} " +
                "prefillMs=${result.firstTokenMs} decodeMs=$decodeMs totalMs=${result.durationMs} " +
                "tokensPerSecond=${"%.2f".format(java.util.Locale.US, result.tokensPerSecond)}",
        )
        _live.update {
            it.copy(streaming = "", tokensPerSecond = result.tokensPerSecond.takeIf { v -> v > 0.0 } ?: it.tokensPerSecond)
        }
        return result.text
    }

    /**
     * Keeps the system prompt and original task fixed, compacts old interaction
     * history only when the prompt exceeds its budget, and persists that summary
     * so later turns do not repeatedly invalidate the native KV-cache prefix.
     * Only the newest observation is trimmed as a final fallback.
     */
    private suspend fun fitConversationForPrimary(
        full: MutableList<ChatMessage>,
        engine: LlamaEngine,
        nCtx: Int,
        replyTokens: Int,
    ): List<ChatMessage> {
        // Keep a small safety margin for chat-template tokens and avoid running
        // every turn right against the context boundary.
        val limit = (nCtx - replyTokens - 96).coerceAtLeast(256)
        suspend fun tokens(list: List<ChatMessage>): Int = engine.promptTokenCount(list)

        var promptTokens = tokens(full)
        if (promptTokens <= limit) return full

        val beforeCount = full.size
        val compacted = AgentPrompts.compactConversationHistory(
            full,
            keepRecentMessages = 4,
            maxSummaryChars = 900,
        )
        if (compacted != full) {
            full.clear()
            full.addAll(compacted)
            promptTokens = tokens(full)
            Log.i(
                TAG,
                "prompt_history_compacted oldMessages=$beforeCount newMessages=${full.size} " +
                    "summaryChars=${full.getOrNull(2)?.content?.length ?: 0} promptTokens=$promptTokens limit=$limit",
            )
        }

        // If the compacted summary is still too large, shrink only that summary.
        // It is persisted in the conversation so the prefix stays stable later.
        if (promptTokens > limit && full.size > 2 &&
            full[2].content.startsWith("【较早步骤摘要】")
        ) {
            var summary = full[2].content
            while (promptTokens > limit && summary.length > 120) {
                summary = summary.take((summary.length * 0.65f).toInt().coerceAtLeast(120)).trimEnd() + "…"
                full[2] = ChatMessage("user", summary)
                promptTokens = tokens(full)
            }
        }

        // Finally trim only the newest observation. Older messages are left
        // untouched, preventing a fresh cache-prefix break on every turn.
        while (promptTokens > limit) {
            val lastIndex = full.lastIndex
            if (lastIndex < 1 || full[lastIndex].role != "user") break
            val last = full[lastIndex].content
            if (last.length <= 240) break
            val cut = (last.length * 0.78f).toInt().coerceAtLeast(200)
            val shortened = last.take(cut).substringBeforeLast('\n').trimEnd() +
                "\n（界面元素过多，为适配上下文已省略后半部分）"
            if (shortened.length >= last.length) break
            full[lastIndex] = ChatMessage("user", shortened)
            promptTokens = tokens(full)
        }

        if (promptTokens > limit) {
            throw ModelException(
                "主模型上下文空间不足：提示词约 $promptTokens tokens，上下文上限 $nCtx（还需为回复预留 $replyTokens）。" +
                    "请在设置中把主模型上下文提高到 4096 或更高。",
            )
        }
        Log.d(
            TAG,
            "prompt_fit promptTokens=$promptTokens limit=$limit messages=${full.size}",
        )
        return full
    }

    private fun previewThought(raw: String): String {
        val match = Regex("\"thought\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.){0,1200})").find(raw)
        if (match != null) {
            return match.groupValues[1]
                .replace("\\n", " ")
                .replace("\\\"", "\"")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(260)
        }
        var text = raw.trimStart()
        if (text.startsWith("{")) text = text.removePrefix("{").trimStart()
        text = text.removePrefix("\"thought\"").trimStart().removePrefix(":").trimStart().trimStart('"')
        return text.replace(Regex("\\s+"), " ").take(260)
    }

    // ---------------------------------------------------------------------
    // Action execution
    // ---------------------------------------------------------------------

    private suspend fun executeAction(
        service: AgentAccessibilityService,
        snapshot: ScreenSnapshot,
        action: AgentAction,
        target: PromptElement?,
    ): ActionResult {
        val args: JsonObject = action.args
        return when (action.type) {
            ActionType.TAP -> {
                val el = target ?: return ActionResult(false, "目标元素不存在")
                val node = snapshot.nodesById[el.id]
                if (service.tapElement(el, node, longPress = false)) {
                    ActionResult(true, "已点击 [${el.id}] ${labelOf(el)}")
                } else {
                    ActionResult(false, "点击 [${el.id}] 未成功（系统未执行手势，或该元素不可点击）")
                }
            }

            ActionType.LONG_PRESS -> {
                val el = target ?: return ActionResult(false, "目标元素不存在")
                val node = snapshot.nodesById[el.id]
                val duration = (args.intOrNull("duration_ms") ?: 700).coerceIn(400, 2500).toLong()
                if (service.longPressElement(el, node, duration)) {
                    ActionResult(true, "已长按 [${el.id}] ${labelOf(el)}")
                } else {
                    ActionResult(false, "长按 [${el.id}] 未成功")
                }
            }

            ActionType.TYPE -> {
                val el = target ?: return ActionResult(false, "输入框不存在")
                val text = args.rawString("text").orEmpty()
                val submit = args.boolOrNull("submit") ?: false
                if (snapshot.visualMode) {
                    service.typeAtCoordinates(el.cx, el.cy, text, submit)
                } else {
                    service.typeInto(el, snapshot.nodesById[el.id], text, submit)
                }
            }

            ActionType.SWIPE -> {
                val direction = args.rawString("direction") ?: "up"
                val distance = args.floatOrNull("distance") ?: 0.45f
                if (service.swipe(direction, distance)) {
                    ActionResult(true, "已${swipeWord(direction)}屏幕")
                } else {
                    ActionResult(false, "滑动手势未被系统接受")
                }
            }

            ActionType.BACK ->
                if (service.globalAction(AccessibilityService.GLOBAL_ACTION_BACK)) ActionResult(true, "已返回上一页")
                else ActionResult(false, "返回操作失败")

            ActionType.HOME ->
                if (service.globalAction(AccessibilityService.GLOBAL_ACTION_HOME)) ActionResult(true, "已回到桌面")
                else ActionResult(false, "回到桌面失败")

            ActionType.RECENTS ->
                if (service.globalAction(AccessibilityService.GLOBAL_ACTION_RECENTS)) ActionResult(true, "已打开最近任务")
                else ActionResult(false, "打开最近任务失败")

            ActionType.NOTIFICATIONS ->
                if (service.globalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)) ActionResult(true, "已打开通知栏")
                else ActionResult(false, "打开通知栏失败")

            ActionType.WAIT -> {
                val ms = (args.intOrNull("ms") ?: 800).coerceIn(100, 5000)
                delay(ms.toLong())
                ActionResult(true, "已等待 $ms 毫秒")
            }

            ActionType.OPEN_APP -> withContext(Dispatchers.Default) {
                apps.launchApp(rawName = args.rawString("name"), rawPackage = args.rawString("package"))
            }

            ActionType.OPEN_URL -> {
                val url = args.rawString("url").orEmpty()
                if (url.isBlank() || (!url.startsWith("http://", true) && !url.startsWith("https://", true))) {
                    ActionResult(false, "链接无效：$url")
                } else {
                    openUrl(url)
                }
            }

            ActionType.TAP_XY -> {
                val x = args.intOrNull("x")
                val y = args.intOrNull("y")
                when {
                    x == null || y == null -> ActionResult(false, "缺少点击坐标")
                    x < 0 || y < 0 || x >= snapshot.width || y >= snapshot.height ->
                        ActionResult(false, "坐标 ($x, $y) 超出屏幕范围 ${snapshot.width}×${snapshot.height}")

                    service.tapCoordinates(x, y) -> ActionResult(true, "已点击坐标 ($x, $y)")
                    else -> ActionResult(false, "点击坐标 ($x, $y) 失败")
                }
            }

            ActionType.ASK_USER, ActionType.FINISH -> ActionResult(true, "无需界面操作")
        }
    }

    private fun labelOf(el: PromptElement): String =
        el.text.ifBlank { el.desc }.ifBlank { el.role }.replace(Regex("\\s+"), " ").take(24)

    private fun swipeWord(direction: String): String = when (direction) {
        "up" -> "上滑"
        "down" -> "下滑"
        "left" -> "左滑"
        "right" -> "右滑"
        else -> "滑动"
    }

    private fun openUrl(url: String): ActionResult = try {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
        ActionResult(true, "已请求系统打开链接 ${url.take(60)}")
    } catch (t: Throwable) {
        ActionResult(false, "没有应用可以打开该链接：${t.message ?: "未知错误"}")
    }

    private suspend fun captureObservation(
        service: AgentAccessibilityService,
        visualMode: Boolean,
        goal: String,
        visionHint: String? = null,
    ): ScreenSnapshot {
        if (!visualMode) return service.captureScreen()
        updateLive { it.copy(headline = "正在截图并识别屏幕…") }
        val metadata = service.currentScreenMetadata()
        // Qwen3-VL does not need the phone's full native resolution for UI controls.
        // Keep the original display dimensions for coordinate remapping after parsing.
        val visionMaxDimension = 1024
        val visionScale = minOf(
            1f,
            visionMaxDimension.toFloat() / maxOf(metadata.width, metadata.height).toFloat(),
        )
        val visionWidth = (metadata.width * visionScale).toInt().coerceAtLeast(1)
        val visionHeight = (metadata.height * visionScale).toInt().coerceAtLeast(1)
        val screenshotStart = SystemClock.elapsedRealtime()
        val jpeg = service.captureScreenshotJpeg(maxDimension = visionMaxDimension, quality = 82)
        Log.d(
            TAG,
            "screenshot_captured original=${metadata.width}x${metadata.height} " +
                "vision=${visionWidth}x${visionHeight} bytes=${jpeg.size} " +
                "elapsedMs=${SystemClock.elapsedRealtime() - screenshotStart}",
        )
        val visionMessages = listOf(
            ChatMessage(
                "system",
                """
                你是手机屏幕视觉识别器。只根据输入截图识别当前可见内容，不要执行操作，也不要猜测屏幕外的信息。
                截图像素尺寸：${visionWidth} x ${visionHeight}。
                只输出一个完整 JSON 对象，不要 Markdown、代码围栏、注释或解释文字。
                固定格式：
                {"screen_summary":"页面简述","elements":[{"id":0,"role":"按钮","text":"控件文字","cx":120,"cy":240,"clickable":true}],"visible_texts":["关键文字"],"has_scrollable":false}
                必须先输出 elements，再输出 visible_texts，不能把文字列表放在控件列表之前。
                最多 8 个元素、4 条文字。优先识别真实可操作控件；没有可确认坐标的控件时 elements 才返回空数组，不得猜测。
                坐标是当前缩放截图的整数像素中心点，cx/cy 必须是数字。字段只使用示例中的名称；id 从 0 连续递增。每个元素只保留必要字段。
                """.trimIndent(),
            ),
            ChatMessage(
                "user",
                buildString {
                    append("当前任务：").append(goal.take(500)).append('\n')
                    if (!visionHint.isNullOrBlank()) {
                        append("主模型给视觉模型的定向识别提示：")
                            .append(visionHint.take(180)).append('\n')
                    } else {
                        append("当前为首次观察，请根据用户任务识别最可能推进任务的入口和控件。\n")
                    }
                    append("只返回与任务/提示相关的元素，给出像素中心坐标。")
                },
            ),
        )
        val visionStart = SystemClock.elapsedRealtime()
        var rawVision = models.vision.generate(
            messages = visionMessages,
            imageJpeg = jpeg,
            config = GenerationConfig(maxTokens = 320, temperature = 0f, topP = 1f),
        )
        var inferenceMs = SystemClock.elapsedRealtime() - visionStart
        var visual = try {
            VisionObservationParser.parse(rawVision, visionWidth, visionHeight, maxElements = 8)
        } catch (firstError: Throwable) {
            // A vision model can occasionally answer in prose or stop before it
            // emits the opening JSON object. Retry once with a shorter, explicit
            // JSON-only request on the same frame instead of failing the whole task.
            val preview = rawVision.take(220).replace("\\n", " ").replace("\\r", " ")
            Log.w(
                TAG,
                "vision_parse_retry reason=invalid_json outputChars=${rawVision.length} " +
                    "error=${firstError.message ?: "unknown"} preview=${preview}",
            )
            val retryMessages = listOf(
                ChatMessage(
                    "system",
                    """你是屏幕识别器。只输出一个合法 JSON 对象，不要解释、Markdown 或代码围栏。
                    格式：{"screen_summary":"页面简述","elements":[{"id":0,"role":"按钮","text":"文字","cx":100,"cy":100,"clickable":true}],"visible_texts":[],"has_scrollable":false}
                    必须先输出 elements，再输出 visible_texts。最多 6 个元素和 4 条文字。cx/cy 必须是截图像素整数；没有可确认坐标的控件才返回空数组。""".trimIndent(),
                ),
                ChatMessage(
                    "user",
                    "请重新识别这张手机截图。任务：${goal.take(240)}。重点：${visionHint?.take(120).orEmpty()}。只返回完整 JSON。",
                ),
            )
            val retryStart = SystemClock.elapsedRealtime()
            rawVision = models.vision.generate(
                messages = retryMessages,
                imageJpeg = jpeg,
                config = GenerationConfig(maxTokens = 320, temperature = 0f, topP = 1f),
            )
            inferenceMs += SystemClock.elapsedRealtime() - retryStart
            try {
                VisionObservationParser.parse(rawVision, visionWidth, visionHeight, maxElements = 8)
            } catch (retryError: Throwable) {
                val retryPreview = rawVision.take(220).replace("\\n", " ").replace("\\r", " ")
                Log.e(
                    TAG,
                    "vision_parse_failed outputChars=${rawVision.length} " +
                        "error=${retryError.message ?: "unknown"} preview=${retryPreview}",
                )
                throw ModelException(
                    "视觉模型重试后仍无法解析 JSON：${retryError.message ?: "格式错误"}；输出：${retryPreview}",
                )
            }
        }
        // A missing coordinate-bearing control must not leave the agent blind. Retry once
        // on the same frame with a compact general scan, and only then report an empty screen.
        if (visual.elements.isEmpty()) {
            Log.w(TAG, "vision_fallback reason=missing_coordinate_controls focused=${!visionHint.isNullOrBlank()} hintChars=${visionHint?.length ?: 0}")
            val fallbackStart = SystemClock.elapsedRealtime()
            val fallbackMessages = visionMessages.dropLast(1) + ChatMessage(
                "user",
                "首次或定向识别没有返回带坐标的控件（即使已经识别到文字也需要继续寻找控件）。请重新检查整张截图，先输出最多 8 个最明显、真实可见的可操作控件及其像素中心坐标，再输出最多 4 条关键文字。不要猜测坐标。任务：${goal.take(300)}",
            )
            rawVision = models.vision.generate(
                messages = fallbackMessages,
                imageJpeg = jpeg,
                config = GenerationConfig(maxTokens = 256, temperature = 0f, topP = 1f),
            )
            inferenceMs += SystemClock.elapsedRealtime() - fallbackStart
            visual = try {
                VisionObservationParser.parse(rawVision, visionWidth, visionHeight, maxElements = 16)
            } catch (t: Throwable) {
                throw ModelException("视觉模型备用识别输出无法解析：${t.message ?: "JSON 格式错误"}")
            }
        }
        val mappedElements = visual.elements.map { element ->
            element.copy(
                cx = (element.cx.toLong() * metadata.width / visionWidth).toInt()
                    .coerceIn(0, metadata.width - 1),
                cy = (element.cy.toLong() * metadata.height / visionHeight).toInt()
                    .coerceIn(0, metadata.height - 1),
            )
        }
        Log.i(
            TAG,
            "vision_inference elapsedMs=$inferenceMs promptChars=${visionMessages.sumOf { it.content.length }} " +
                "outputChars=${rawVision.length} elements=${mappedElements.size} " +
                    "hintChars=${visionHint?.length ?: 0} focused=${!visionHint.isNullOrBlank()}",
        )
        return metadata.copy(
            elements = mappedElements,
            visibleTexts = visual.visibleTexts,
            hasScrollable = visual.hasScrollable,
            truncated = visual.elements.size >= 8,
            visualMode = true,
            visualSummary = visual.summary,
            visualFrameHash = jpeg.contentHashCode(),
        )
    }

    /** Uses shorter initial settling delays for quick gestures; stability polling remains enabled. */
    private fun observationDelayFor(action: ActionType, configuredDelayMs: Int): Int = when (action) {
        ActionType.TAP,
        ActionType.LONG_PRESS,
        ActionType.TYPE,
        ActionType.TAP_XY,
        ActionType.BACK,
        ActionType.HOME,
        ActionType.RECENTS,
        ActionType.NOTIFICATIONS -> configuredDelayMs.coerceAtMost(450)

        ActionType.SWIPE -> configuredDelayMs.coerceAtMost(600)
        else -> configuredDelayMs
    }

    /**
     * Waits at least [minWaitMs], then polls the screen until two consecutive
     * captures are identical (or [STABLE_MAX_WAIT_MS] elapses). Returns the
     * last snapshot so the caller can compare signatures.
     */
    private suspend fun awaitScreenStable(
        service: AgentAccessibilityService,
        minWaitMs: Int,
        previous: ScreenSnapshot,
    ): ScreenSnapshot {
        delay(minWaitMs.coerceIn(250, 2500).toLong())
        if (previous.visualMode) {
            var last = previous
            var previousHash = previous.visualFrameHash
            val start = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - start < STABLE_MAX_WAIT_MS) {
                delay(280L)
                val frame = service.captureScreenshotJpeg(maxDimension = 1024, quality = 82)
                val nextHash = frame.contentHashCode()
                val metadata = service.currentScreenMetadata()
                val next = previous.copy(
                    packageName = metadata.packageName,
                    appLabel = metadata.appLabel,
                    isSelf = metadata.isSelf,
                    visualFrameHash = nextHash,
                )
                if (nextHash == previousHash && next.packageName == last.packageName) return next
                previousHash = nextHash
                last = next
            }
            return last
        }

        var prev = service.captureScreen()
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < STABLE_MAX_WAIT_MS) {
            delay(280L)
            val next = service.captureScreen()
            if (next.signature() == prev.signature()) return next
            prev = next
        }
        return prev
    }

    // ---------------------------------------------------------------------
    // State transitions
    // ---------------------------------------------------------------------

    private fun updateLive(transform: (AgentUiState) -> AgentUiState) {
        _live.update(transform)
    }

    private fun finalizeStopped() {
        confirmDeferred = null
        questionDeferred = null
        val prev = _live.value
        _live.value = AgentUiState(
            running = false,
            phase = AgentPhase.STOPPED,
            step = prev.step,
            maxSteps = prev.maxSteps,
            headline = "任务已停止",
            goal = prev.goal,
            tokensPerSecond = prev.tokensPerSecond,
        )
        Log.i(TAG, "task_stopped step=${prev.step}")
        timeline.add(
            TimelineItem(
                kind = TimelineKind.NOTICE,
                title = "任务已停止",
                body = if (prev.step > 0) "你在第 ${prev.step} 步停止了任务。" else "任务已在你发出指令后被停止。",
                ok = false,
                step = prev.step,
            ),
        )
        AgentForegroundService.stop(appContext)
    }

    private fun failTask(t: Throwable) {
        val message = when (t) {
            is ModelException -> t.message?.takeIf { it.isNotBlank() } ?: "模型出错"
            is OutOfMemoryError -> "内存不足，请降低上下文长度、关闭其他应用，或换用更小的模型"
            else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        }
        Log.e(TAG, "task_failed step=${_live.value.step} type=${t.javaClass.simpleName} message=${message.take(160)}", t)
        finishWithError("任务中止", message, _live.value.step)
    }

    private fun finishWithLimit(maxSteps: Int, step: Int) {
        val message = "已达到最大步数限制（$maxSteps 步），任务自动停止。你可以在设置中提高“最大步数”，或把任务拆成更小的步骤再试。"
        finishWithError("达到步数上限", message, step)
    }

    private fun finishWithError(title: String, message: String, step: Int) {
        confirmDeferred = null
        questionDeferred = null
        val prev = _live.value
        _live.value = AgentUiState(
            running = false,
            phase = AgentPhase.ERROR,
            step = step,
            maxSteps = prev.maxSteps,
            headline = title,
            goal = prev.goal,
            tokensPerSecond = prev.tokensPerSecond,
        )
        timeline.add(TimelineItem(kind = TimelineKind.NOTICE, title = title, body = message, ok = false, step = step))
        AgentForegroundService.stop(appContext)
    }

    private fun notice(title: String, body: String = "", ok: Boolean = true) {
        timeline.add(TimelineItem(kind = TimelineKind.NOTICE, title = title, body = body, ok = ok))
    }

    private fun bringAppToFront() {
        runCatching {
            appContext.startActivity(
                Intent(appContext, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                ),
            )
        }
    }

    private fun elementLimitFor(primaryContext: Int): Int = when {
        primaryContext >= 8192 -> 64
        primaryContext >= 6144 -> 54
        primaryContext >= 4096 -> 42
        primaryContext >= 3072 -> 28
        else -> 16
    }

    private companion object {
        const val TAG = "JericaAgent"
        const val MAX_FINISH_REJECTIONS = 2
        const val MAX_INVALID_TARGET_STREAK = 2
        const val STABLE_MAX_WAIT_MS = 2600L

        val SELF_BLOCKED_ACTIONS = setOf(
            ActionType.TAP,
            ActionType.LONG_PRESS,
            ActionType.TYPE,
            ActionType.TAP_XY,
            ActionType.SWIPE,
        )
    }
}
