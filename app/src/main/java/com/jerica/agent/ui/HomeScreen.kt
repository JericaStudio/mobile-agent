package com.jerica.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Swipe
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jerica.agent.agent.ActionType
import com.jerica.agent.agent.AgentController
import com.jerica.agent.agent.AgentPhase
import com.jerica.agent.agent.AgentUiState
import com.jerica.agent.agent.ConfirmRequest
import com.jerica.agent.core.AppSettings
import com.jerica.agent.core.TimelineItem
import com.jerica.agent.core.TimelineKind
import com.jerica.agent.model.ModelCatalog
import com.jerica.agent.model.ModelImportState
import com.jerica.agent.model.ModelRole
import com.jerica.agent.model.ModelStatus
import com.jerica.agent.model.TransferSource
import com.jerica.agent.model.formatSize
import kotlinx.coroutines.launch
import java.util.Locale

/** Model pages on the hf-mirror.com mirror, offered as a browser fallback. */
object ModelLinks {
    const val PRIMARY = "https://hf-mirror.com/Qwen/Qwen2.5-3B-Instruct-GGUF"
    const val SECONDARY = "https://hf-mirror.com/Qwen/Qwen2.5-0.5B-Instruct-GGUF"
}

private val EXAMPLE_TASKS = listOf(
    "打开设置，查看 Android 版本",
    "打开计算器",
    "打开相机",
    "你能做什么？",
)

@Composable
fun HomeScreen(
    controller: AgentController,
    live: AgentUiState,
    items: List<TimelineItem>,
    settings: AppSettings,
    primaryStatus: ModelStatus,
    secondaryStatus: ModelStatus,
    importState: ModelImportState,
    connected: Boolean,
    onOpenSettings: () -> Unit,
    onImportModel: (ModelRole) -> Unit,
    onOpenLink: (String) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
) {
    val listState = rememberLazyListState()
    val showLive = live.running || live.pendingQuestion != null || live.pendingConfirm != null
    val waitingReply = live.pendingQuestion != null

    // Keep the newest item (and the live card) in view.
    LaunchedEffect(items.size, showLive, live.phase) {
        if (items.isNotEmpty()) {
            val target = if (showLive) items.size else items.lastIndex
            runCatching { listState.animateScrollToItem(target.coerceAtLeast(0)) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(JericaColors.Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .imePadding(),
    ) {
        HomeHeader(
            connected = connected,
            primaryStatus = primaryStatus,
            secondaryStatus = secondaryStatus,
            secondaryEnabled = settings.secondaryEnabled,
            running = live.running,
            canClear = items.isNotEmpty() && !live.running,
            onOpenSettings = onOpenSettings,
            onClear = { controller.clearConversation() },
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (items.isEmpty() && !live.running) {
                OnboardingContent(
                    controller = controller,
                    settings = settings,
                    connected = connected,
                    primaryStatus = primaryStatus,
                    secondaryStatus = secondaryStatus,
                    importState = importState,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onImportModel = onImportModel,
                    onOpenLink = onOpenLink,
                    onStartExample = { controller.startTask(it) },
                )
            } else {
                TimelineList(
                    items = items,
                    live = live,
                    showLive = showLive,
                    listState = listState,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        InputBar(
            live = live,
            onSend = { text ->
                if (waitingReply) controller.respondToQuestion(text) else controller.startTask(text)
            },
            onStop = { controller.stop() },
        )
    }
}

// ---------------------------------------------------------------------------
// Header
// ---------------------------------------------------------------------------

@Composable
private fun HomeHeader(
    connected: Boolean,
    primaryStatus: ModelStatus,
    secondaryStatus: ModelStatus,
    secondaryEnabled: Boolean,
    running: Boolean,
    canClear: Boolean,
    onOpenSettings: () -> Unit,
    onClear: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Brush.linearGradient(listOf(JericaColors.Primary, Color(0xFF59B8F5)))),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = Color(0xFF06251D),
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = "Jerica",
                    color = JericaColors.Text,
                    fontSize = 21.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.3.sp,
                )
                Text(
                    text = "本地双模型 · 手机智能体",
                    color = JericaColors.Muted,
                    fontSize = 11.5.sp,
                )
            }
            if (canClear) {
                IconButton(onClick = onClear) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "清空记录", tint = JericaColors.Muted)
                }
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Rounded.Settings, contentDescription = "设置", tint = JericaColors.Text)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusChip(
                if (connected) ChipInfo("无障碍 · 已开启", JericaColors.Primary)
                else ChipInfo("无障碍 · 未开启", JericaColors.Danger),
            )
            StatusChip(primaryChip(primaryStatus))
            StatusChip(secondaryChip(secondaryStatus, secondaryEnabled))
            if (running) {
                StatusChip(ChipInfo("执行中", JericaColors.Accent))
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Onboarding / empty state
// ---------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OnboardingContent(
    controller: AgentController,
    settings: AppSettings,
    connected: Boolean,
    primaryStatus: ModelStatus,
    secondaryStatus: ModelStatus,
    importState: ModelImportState,
    onOpenAccessibilitySettings: () -> Unit,
    onImportModel: (ModelRole) -> Unit,
    onOpenLink: (String) -> Unit,
    onStartExample: (String) -> Unit,
) {
    val primaryConfigured = !settings.primaryModelPath.isNullOrBlank()
    val secondaryConfigured = !settings.secondaryModelPath.isNullOrBlank()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Brush.linearGradient(listOf(Color(0xFF17262E), Color(0xFF121820))))
                .border(1.dp, JericaColors.OutlineSoft, RoundedCornerShape(22.dp))
                .padding(18.dp),
        ) {
            Text(
                text = "把手机交给 Jerica",
                color = JericaColors.Text,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "用一句话交代任务：它会看懂屏幕、打开应用、点击、输入和滑动。主模型负责每一步决策，副模型负责筛选界面、核验结果和卡点分析，全部在本机离线推理。",
                color = JericaColors.TextSoft,
                fontSize = 13.5.sp,
                lineHeight = 20.sp,
            )
        }

        OnboardingStep(
            number = 1,
            title = "开启无障碍服务",
            description = "用于读取当前屏幕的元素并执行点击、输入、滑动等手势。开启后回到 Jerica，顶部“无障碍”会变为已开启。",
            done = connected,
            actionLabel = if (connected) "已开启 · 查看设置" else "去开启",
            onAction = onOpenAccessibilitySettings,
        )

        ModelOnboardingStep(
            controller = controller,
            number = 2,
            role = ModelRole.PRIMARY,
            title = "选择主模型",
            description = "负责任务规划与每一步操作决策。可直接从 hf-mirror.com 镜像下载并自动导入，也可选择本机 GGUF 文件。推荐 Qwen2.5-3B-Instruct Q4_K_M（约 1.96 GB）；内存较小的手机可选 Qwen2.5-1.5B-Instruct Q4_K_M（约 1.04 GB）。",
            configured = primaryConfigured,
            currentName = settings.primaryModelName,
            status = primaryStatus,
            importState = importState,
            onImport = { onImportModel(ModelRole.PRIMARY) },
            linkUrl = ModelLinks.PRIMARY,
            onOpenLink = onOpenLink,
        )

        ModelOnboardingStep(
            controller = controller,
            number = 3,
            role = ModelRole.SECONDARY,
            title = "选择副模型（强烈推荐）",
            description = "负责屏幕元素筛选、结果核验与卡点分析，让主模型更专注。推荐 Qwen2.5-0.5B-Instruct Q4_K_M（约 469 MB），也可选 1.5B 版本。",
            configured = secondaryConfigured,
            currentName = settings.secondaryModelName,
            status = secondaryStatus,
            importState = importState,
            onImport = { onImportModel(ModelRole.SECONDARY) },
            linkUrl = ModelLinks.SECONDARY,
            onOpenLink = onOpenLink,
        )

        Column(Modifier.padding(top = 4.dp)) {
            Text(
                text = "试试这些任务",
                color = JericaColors.Muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.2.sp,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EXAMPLE_TASKS.forEach { task ->
                    val shape = RoundedCornerShape(50)
                    Text(
                        text = task,
                        color = JericaColors.TextSoft,
                        fontSize = 13.sp,
                        modifier = Modifier
                            .clip(shape)
                            .background(JericaColors.Surface)
                            .border(1.dp, JericaColors.Outline, shape)
                            .clickable { onStartExample(task) }
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                    )
                }
            }
        }

        Text(
            text = "提示：执行任务时请保持屏幕常亮并停留在目标应用；遇到付款、删除、卸载、退出登录等敏感操作时，Jerica 会先暂停并请你确认。副模型是可选组件，不导入也能仅用主模型工作。",
            color = JericaColors.Muted.copy(alpha = 0.85f),
            fontSize = 11.5.sp,
            lineHeight = 17.sp,
            modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 2.dp),
        )
    }
}

@Composable
private fun ModelOnboardingStep(
    controller: AgentController,
    number: Int,
    role: ModelRole,
    title: String,
    description: String,
    configured: Boolean,
    currentName: String?,
    status: ModelStatus,
    importState: ModelImportState,
    onImport: () -> Unit,
    linkUrl: String,
    onOpenLink: (String) -> Unit,
) {
    val importing = (importState as? ModelImportState.Importing)?.takeIf { it.role == role }
    val failed = (importState as? ModelImportState.Failed)?.takeIf { it.role == role }
    val paused = (importState as? ModelImportState.Paused)?.takeIf { it.role == role }
    val pausedOption = paused?.let { ModelCatalog.find(role, it.fileName) }
    val mirror = importing?.source == TransferSource.MIRROR
    OnboardingStep(
        number = number,
        title = title,
        description = description,
        done = configured,
        actionLabel = if (configured) "更换模型" else "选择模型",
        onAction = onImport,
        extra = when {
            failed != null -> "${if (failed.source == TransferSource.MIRROR) "下载失败" else "导入失败"}：${failed.message}"
            configured -> "当前：${currentName ?: "${role.key}.gguf"} · ${modelStatusDetail(status)}"
            else -> null
        },
        extraColor = if (failed != null) JericaColors.Danger else JericaColors.Muted,
        linkLabel = "在浏览器打开镜像页",
        onLink = { onOpenLink(linkUrl) },
        showProgress = importing != null,
        progress = importing?.progress,
        progressText = importing?.progressLabel(),
        busyLabel = if (mirror) "正在下载…" else "正在导入…",
        pauseLabel = if (mirror) "暂停下载" else "取消导入",
        onPause = if (importing != null) ({ controller.models.cancelTransfer() }) else null,
        pausedText = paused?.let { "${it.pausedLabel()} · ${it.fileName}" },
        onResume = if (paused != null && pausedOption != null) {
            ({ controller.models.startDownload(role, pausedOption) })
        } else null,
        onDiscard = if (paused != null) ({ controller.models.discardPartial(role) }) else null,
    )
}

@Composable
private fun OnboardingStep(
    number: Int,
    title: String,
    description: String,
    done: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    extra: String? = null,
    extraColor: Color = JericaColors.Muted,
    linkLabel: String? = null,
    onLink: (() -> Unit)? = null,
    showProgress: Boolean = false,
    progress: Float? = null,
    progressText: String? = null,
    busyLabel: String = "正在导入…",
    pauseLabel: String = "取消",
    onPause: (() -> Unit)? = null,
    pausedText: String? = null,
    onResume: (() -> Unit)? = null,
    onDiscard: (() -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(JericaColors.Surface)
            .border(
                1.dp,
                if (done) JericaColors.Primary.copy(alpha = 0.32f) else JericaColors.OutlineSoft,
                RoundedCornerShape(18.dp),
            )
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(if (done) JericaColors.Primary.copy(alpha = 0.18f) else JericaColors.SurfaceVariant),
                contentAlignment = Alignment.Center,
            ) {
                if (done) {
                    Icon(Icons.Rounded.Check, contentDescription = null, tint = JericaColors.Primary, modifier = Modifier.size(16.dp))
                } else {
                    Text("$number", color = JericaColors.Muted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = title,
                color = JericaColors.Text,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (done) {
                Text("已完成", color = JericaColors.Primary, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(text = description, color = JericaColors.Muted, fontSize = 12.5.sp, lineHeight = 18.sp)
        if (showProgress) {
            Spacer(Modifier.height(10.dp))
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = JericaColors.Primary,
                    trackColor = JericaColors.SurfaceVariant,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = JericaColors.Primary,
                    trackColor = JericaColors.SurfaceVariant,
                )
            }
            if (progressText != null) {
                Spacer(Modifier.height(6.dp))
                Text(progressText, color = JericaColors.TextSoft, fontSize = 12.sp, lineHeight = 17.sp)
            }
            if (onPause != null) {
                TextButton(
                    onClick = onPause,
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
                ) {
                    Text(pauseLabel, color = JericaColors.Accent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        } else if (extra != null) {
            Spacer(Modifier.height(8.dp))
            Text(extra, color = extraColor, fontSize = 12.sp, lineHeight = 17.sp)
        }
        if (!showProgress && pausedText != null) {
            Spacer(Modifier.height(8.dp))
            Text(pausedText, color = JericaColors.Accent, fontSize = 12.sp, lineHeight = 17.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onResume != null) {
                    Button(
                        onClick = onResume,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = JericaColors.Primary,
                            contentColor = JericaColors.OnPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text("继续下载", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(6.dp))
                }
                if (onDiscard != null) {
                    TextButton(onClick = onDiscard) {
                        Text("放弃已下载部分", color = JericaColors.Muted, fontSize = 12.5.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = onAction,
                enabled = !showProgress,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (done) JericaColors.SurfaceVariant else JericaColors.Primary,
                    contentColor = if (done) JericaColors.Text else JericaColors.OnPrimary,
                    disabledContainerColor = JericaColors.SurfaceVariant,
                    disabledContentColor = JericaColors.Muted,
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
            ) {
                Text(if (showProgress) busyLabel else actionLabel, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            if (linkLabel != null && onLink != null) {
                Spacer(Modifier.width(6.dp))
                TextButton(onClick = onLink, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                    Text(linkLabel, color = JericaColors.Accent, fontSize = 12.5.sp)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Timeline
// ---------------------------------------------------------------------------

@Composable
private fun TimelineList(
    items: List<TimelineItem>,
    live: AgentUiState,
    showLive: Boolean,
    listState: androidx.compose.foundation.lazy.LazyListState,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        state = listState,
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(items, key = { it.id }) { item ->
            TimelineCard(item)
        }
        if (showLive) {
            item(key = "__live__") { LiveCard(live) }
        }
    }
}

@Composable
private fun TimelineCard(item: TimelineItem) {
    when (item.kind) {
        TimelineKind.USER -> UserBubble(item)
        TimelineKind.STEP -> StepCard(item)
        TimelineKind.ANSWER -> AnswerCard(item)
        TimelineKind.QUESTION -> QuestionCard(item)
        else -> NoticeCard(item)
    }
}

@Composable
private fun UserBubble(item: TimelineItem) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
    ) {
        if (!item.title.isNullOrBlank()) {
            Text(
                text = item.title,
                color = JericaColors.Muted,
                fontSize = 11.sp,
                modifier = Modifier.padding(end = 6.dp, bottom = 3.dp),
            )
        }
        val shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 18.dp, bottomEnd = 6.dp)
        Text(
            text = item.body,
            color = JericaColors.Text,
            fontSize = 14.5.sp,
            lineHeight = 21.sp,
            modifier = Modifier
                .widthIn(max = 300.dp)
                .clip(shape)
                .background(JericaColors.Primary.copy(alpha = 0.14f))
                .border(1.dp, JericaColors.Primary.copy(alpha = 0.3f), shape)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}

private fun actionIcon(action: String): ImageVector = when (action) {
    ActionType.TAP.wire, ActionType.LONG_PRESS.wire, ActionType.TAP_XY.wire -> Icons.Rounded.TouchApp
    ActionType.TYPE.wire -> Icons.Rounded.Edit
    ActionType.SWIPE.wire -> Icons.Rounded.Swipe
    ActionType.OPEN_APP.wire -> Icons.Rounded.Apps
    ActionType.OPEN_URL.wire -> Icons.Rounded.Language
    ActionType.BACK.wire -> Icons.Rounded.ArrowBack
    ActionType.HOME.wire -> Icons.Rounded.Home
    ActionType.NOTIFICATIONS.wire -> Icons.Rounded.Notifications
    ActionType.RECENTS.wire -> Icons.Rounded.Apps
    ActionType.ASK_USER.wire -> Icons.Rounded.HelpOutline
    ActionType.FINISH.wire -> Icons.Rounded.CheckCircle
    else -> Icons.Rounded.TouchApp
}

@Composable
private fun StepCard(item: TimelineItem) {
    val ok = item.ok
    val iconTint = if (ok) JericaColors.Primary else JericaColors.Danger
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(JericaColors.Surface)
            .border(1.dp, if (ok) JericaColors.OutlineSoft else JericaColors.Danger.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
            .padding(13.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(iconTint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(actionIcon(item.action), contentDescription = null, tint = iconTint, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(9.dp))
            Text(
                text = item.title,
                color = JericaColors.Text,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (!ok) {
                Text("未生效", color = JericaColors.Danger, fontSize = 11.sp, fontWeight = FontWeight.Medium)
            }
        }
        if (item.body.isNotBlank()) {
            Spacer(Modifier.height(7.dp))
            Text(text = item.body, color = JericaColors.TextSoft, fontSize = 13.sp, lineHeight = 19.sp)
        }
        if (!item.meta.isNullOrBlank()) {
            Spacer(Modifier.height(7.dp))
            Text(
                text = item.meta,
                color = JericaColors.Muted,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
            )
        }
        if (!item.note.isNullOrBlank()) {
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = JericaColors.Accent,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(12.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = item.note,
                    color = Color(0xFFFFE1A3),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}

@Composable
private fun AnswerCard(item: TimelineItem) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Brush.linearGradient(listOf(Color(0xFF142A28), Color(0xFF121820))))
            .border(1.dp, JericaColors.Primary.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = JericaColors.Primary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                text = item.title.ifBlank { "任务完成" },
                color = JericaColors.Primary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.4.sp,
            )
        }
        Spacer(Modifier.height(9.dp))
        Text(
            text = item.body,
            color = JericaColors.Text,
            fontSize = 15.sp,
            lineHeight = 22.sp,
        )
        if (!item.note.isNullOrBlank()) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = JericaColors.Accent,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(13.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = item.note,
                    color = Color(0xFFFFE1A3),
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
        }
    }
}

@Composable
private fun QuestionCard(item: TimelineItem) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xFF1C1A13))
            .border(1.dp, JericaColors.Accent.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
            .padding(15.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.HelpOutline, contentDescription = null, tint = JericaColors.Accent, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = item.title.ifBlank { "Jerica 想问你" },
                color = JericaColors.Accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(text = item.body, color = JericaColors.Text, fontSize = 14.5.sp, lineHeight = 21.sp)
        Spacer(Modifier.height(8.dp))
        Text(
            text = "在下方输入框回复后，Jerica 会从这里继续执行。",
            color = JericaColors.Muted,
            fontSize = 11.5.sp,
        )
    }
}

@Composable
private fun NoticeCard(item: TimelineItem) {
    val secondaryHint = item.title.startsWith("副模型")
    val tint = when {
        !item.ok -> JericaColors.Danger
        secondaryHint -> JericaColors.Accent
        else -> JericaColors.Muted
    }
    val icon = when {
        !item.ok -> Icons.Rounded.ErrorOutline
        secondaryHint -> Icons.Rounded.AutoAwesome
        else -> Icons.Rounded.Info
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0F151D))
            .border(1.dp, if (item.ok) JericaColors.OutlineSoft else JericaColors.Danger.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Icon(
                icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(14.dp),
            )
            Spacer(Modifier.width(7.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = item.title,
                    color = if (item.ok) JericaColors.TextSoft else Color(0xFFFFB8B8),
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                if (item.body.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(text = item.body, color = JericaColors.Muted, fontSize = 12.5.sp, lineHeight = 18.sp)
                }
                if (!item.meta.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(text = item.meta, color = JericaColors.Muted.copy(alpha = 0.75f), fontSize = 11.sp, lineHeight = 15.sp)
                }
            }
        }
    }
}

@Composable
private fun LiveCard(live: AgentUiState) {
    val phase = live.phase
    val waiting = phase == AgentPhase.WAITING_USER || phase == AgentPhase.WAITING_CONFIRM || phase == AgentPhase.STOPPING
    val accent = when (phase) {
        AgentPhase.WAITING_CONFIRM, AgentPhase.WAITING_USER, AgentPhase.STOPPING, AgentPhase.VERIFYING, AgentPhase.REFLECTING, AgentPhase.DISTILLING -> JericaColors.Accent
        AgentPhase.ERROR -> JericaColors.Danger
        else -> JericaColors.Primary
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(JericaColors.Surface)
            .border(1.dp, accent.copy(alpha = 0.42f), RoundedCornerShape(18.dp))
            .padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (live.running && phase != AgentPhase.STOPPING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    color = accent,
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = accent, modifier = Modifier.size(15.dp))
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = live.headline.ifBlank { phase.label },
                color = JericaColors.Text,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (live.step > 0 && live.maxSteps > 0) {
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${live.step} / ${live.maxSteps}",
                    color = JericaColors.Muted,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        val confirm = live.pendingConfirm
        val question = live.pendingQuestion
        when {
            phase == AgentPhase.WAITING_CONFIRM && confirm != null -> {
                Spacer(Modifier.height(9.dp))
                Text(
                    text = "「${confirm.actionSummary}」 · ${confirm.category}",
                    color = JericaColors.Accent,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "请在悬浮确认面板（或下方弹窗）中选择“允许执行”或“拒绝”。",
                    color = JericaColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }

            phase == AgentPhase.WAITING_USER && question != null -> {
                Spacer(Modifier.height(9.dp))
                Text(
                    text = question.question,
                    color = Color(0xFFFFE1A3),
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
                Spacer(Modifier.height(5.dp))
                Text(
                    text = "在下方输入你的回答，Jerica 会从这里继续。",
                    color = JericaColors.Muted,
                    fontSize = 11.5.sp,
                )
            }

            else -> {
                if (live.streaming.isNotBlank() && phase == AgentPhase.THINKING) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = live.streaming,
                        color = JericaColors.TextSoft,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!live.secondaryActivity.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.Top) {
                        Icon(
                            Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = JericaColors.Accent,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(12.dp),
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            text = live.secondaryActivity,
                            color = Color(0xFFFFE1A3),
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(text = "阶段：${phase.label}", color = JericaColors.Muted, fontSize = 11.sp)
                    val tps = live.tokensPerSecond
                    if (tps != null && tps > 0.0) {
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = String.format(Locale.US, "主模型 %.1f tok/s", tps),
                            color = JericaColors.Muted,
                            fontSize = 11.sp,
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Input bar
// ---------------------------------------------------------------------------

@Composable
private fun InputBar(
    live: AgentUiState,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    val waitingReply = live.pendingQuestion != null
    val running = live.running
    val fieldEnabled = !running || waitingReply
    val placeholder = when {
        waitingReply -> "输入你的回答，Jerica 会继续执行…"
        running -> "Jerica 正在执行任务…"
        else -> "告诉 Jerica 你想让手机做什么…"
    }
    val focusManager = LocalFocusManager.current

    Surface(color = JericaColors.Bg) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 10.dp),
        ) {
            if (waitingReply) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 6.dp, bottom = 6.dp, end = 6.dp),
                ) {
                    Icon(
                        Icons.Rounded.HelpOutline,
                        contentDescription = null,
                        tint = JericaColors.Accent,
                        modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        text = "正在等待你的回答：${live.pendingQuestion?.question.orEmpty()}",
                        color = JericaColors.Accent,
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(verticalAlignment = Alignment.Bottom) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { if (it.length <= 1000) text = it },
                    modifier = Modifier.weight(1f),
                    enabled = fieldEnabled,
                    placeholder = { Text(placeholder, color = JericaColors.Muted, fontSize = 14.sp) },
                    textStyle = TextStyle(color = JericaColors.Text, fontSize = 15.sp, lineHeight = 21.sp),
                    maxLines = 4,
                    shape = RoundedCornerShape(22.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = JericaColors.Primary.copy(alpha = 0.55f),
                        unfocusedBorderColor = JericaColors.Outline,
                        focusedContainerColor = JericaColors.Surface,
                        unfocusedContainerColor = JericaColors.Surface,
                        disabledContainerColor = JericaColors.Surface,
                        disabledBorderColor = JericaColors.OutlineSoft,
                        disabledTextColor = JericaColors.Muted,
                        cursorColor = JericaColors.Primary,
                        focusedPlaceholderColor = JericaColors.Muted,
                        unfocusedPlaceholderColor = JericaColors.Muted,
                        disabledPlaceholderColor = JericaColors.Muted,
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            val trimmed = text.trim()
                            if (trimmed.isNotEmpty() && fieldEnabled) {
                                onSend(trimmed)
                                text = ""
                            }
                        },
                    ),
                )
                Spacer(Modifier.width(8.dp))
                if (running && !waitingReply) {
                    FilledIconButton(
                        onClick = onStop,
                        enabled = live.phase != AgentPhase.STOPPING,
                        modifier = Modifier.size(50.dp),
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = JericaColors.Danger.copy(alpha = 0.18f),
                            contentColor = JericaColors.Danger,
                            disabledContainerColor = JericaColors.SurfaceVariant,
                            disabledContentColor = JericaColors.Muted,
                        ),
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = "停止任务")
                    }
                } else {
                    FilledIconButton(
                        onClick = {
                            val trimmed = text.trim()
                            if (trimmed.isNotEmpty()) {
                                onSend(trimmed)
                                text = ""
                                focusManager.clearFocus()
                            }
                        },
                        enabled = text.isNotBlank(),
                        modifier = Modifier.size(50.dp),
                        shape = CircleShape,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = JericaColors.Primary,
                            contentColor = JericaColors.OnPrimary,
                            disabledContainerColor = JericaColors.SurfaceVariant,
                            disabledContentColor = JericaColors.Muted,
                        ),
                    ) {
                        Icon(Icons.Rounded.Send, contentDescription = "发送")
                    }
                }
            }
            Text(
                text = when {
                    waitingReply -> "回复将直接交给正在运行的任务"
                    running -> "任务执行中可以随时点击停止；悬浮条可拖动并返回 Jerica"
                    else -> "全部在本机离线推理 · 执行任务时请保持屏幕常亮"
                },
                color = JericaColors.Muted.copy(alpha = 0.8f),
                fontSize = 10.5.sp,
                modifier = Modifier.padding(start = 6.dp, top = 6.dp),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Fallback confirmation dialog (used only when the overlay is unavailable)
// ---------------------------------------------------------------------------

@Composable
fun ConfirmFallbackDialog(
    confirm: ConfirmRequest,
    onAllow: () -> Unit,
    onDeny: () -> Unit,
    onStop: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = {},
        containerColor = Color(0xFF141B24),
        shape = RoundedCornerShape(22.dp),
        icon = {
            Icon(
                Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = JericaColors.Accent,
                modifier = Modifier.size(24.dp),
            )
        },
        title = {
            Text(
                text = "敏感操作 · 需要你确认",
                color = JericaColors.Text,
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column {
                Text(confirm.actionSummary, color = JericaColors.Text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text("风险类型：${confirm.category}", color = JericaColors.Accent, fontSize = 12.5.sp)
                Spacer(Modifier.height(6.dp))
                Text(confirm.detail, color = JericaColors.TextSoft, fontSize = 13.sp, lineHeight = 19.sp)
                Spacer(Modifier.height(10.dp))
                Text(
                    "只有你同意后 Jerica 才会执行这一步；拒绝后该操作不会发生。",
                    color = JericaColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAllow,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = JericaColors.Primary, contentColor = JericaColors.OnPrimary),
            ) {
                Text("允许执行", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onStop) { Text("停止任务", color = JericaColors.Danger) }
                TextButton(onClick = onDeny) { Text("拒绝", color = JericaColors.Text) }
            }
        },
    )
}
