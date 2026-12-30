package com.jerica.agent.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jerica.agent.agent.AgentController
import com.jerica.agent.core.AppSettings
import com.jerica.agent.model.ModelCatalog
import com.jerica.agent.model.ModelImportState
import com.jerica.agent.model.ModelRole
import com.jerica.agent.model.ModelStatus
import com.jerica.agent.model.TransferSource
import com.jerica.agent.model.contextFor
import com.jerica.agent.model.formatSize
import com.jerica.agent.model.nameFor
import com.jerica.agent.model.pathFor
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import java.io.File

@Composable
fun SettingsScreen(
    controller: AgentController,
    settings: AppSettings,
    primaryStatus: ModelStatus,
    secondaryStatus: ModelStatus,
    importState: ModelImportState,
    connected: Boolean,
    onBack: () -> Unit,
    onImportModel: (ModelRole) -> Unit,
    onOpenLink: (String) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(JericaColors.Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = 12.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Rounded.ArrowBack, contentDescription = "返回", tint = JericaColors.Text)
            }
            Text(
                text = "设置",
                color = JericaColors.Text,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(top = 4.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionTitle("模型")
            ModelRoleCard(
                role = ModelRole.PRIMARY,
                status = primaryStatus,
                importState = importState,
                settings = settings,
                controller = controller,
                onImport = { onImportModel(ModelRole.PRIMARY) },
                onOpenLink = { onOpenLink(ModelLinks.PRIMARY) },
            )
            ModelRoleCard(
                role = ModelRole.SECONDARY,
                status = secondaryStatus,
                importState = importState,
                settings = settings,
                controller = controller,
                onImport = { onImportModel(ModelRole.SECONDARY) },
                onOpenLink = { onOpenLink(ModelLinks.SECONDARY) },
            )

            SectionTitle("视觉模型（可选）")
            ModelRoleCard(
                role = ModelRole.VISION,
                status = modelFileStatus(settings.visionModelPath),
                importState = importState,
                settings = settings,
                controller = controller,
                onImport = { onImportModel(ModelRole.VISION) },
                onOpenLink = { onOpenLink("https://hf-mirror.com/Qwen/Qwen3-VL-2B-Instruct-GGUF") },
            )
            ModelRoleCard(
                role = ModelRole.VISION_PROJECTOR,
                status = modelFileStatus(settings.visionMmprojPath),
                importState = importState,
                settings = settings,
                controller = controller,
                onImport = { onImportModel(ModelRole.VISION_PROJECTOR) },
                onOpenLink = { onOpenLink("https://hf-mirror.com/Qwen/Qwen3-VL-2B-Instruct-GGUF") },
            )

            SettingCard(
                title = "主模型上下文",
                subtitle = "越大能记住越多步骤和界面元素，但占用更多内存。修改后会在下次推理时自动重新加载模型。",
            ) {
                ChoiceRow(
                    options = settings.primaryContextOptions,
                    selected = settings.primaryContext,
                    label = { "${it / 1024}K" },
                    onSelect = { value -> controller.settingsStore.update { it.copy(primaryContext = value) } },
                )
            }

            SettingCard(
                title = "副模型上下文",
                subtitle = "副模型只处理筛选、核验和排障的短提示，一般 4096 足够。",
            ) {
                ChoiceRow(
                    options = settings.secondaryContextOptions,
                    selected = settings.secondaryContext,
                    label = { "${it / 1024}K" },
                    onSelect = { value -> controller.settingsStore.update { it.copy(secondaryContext = value) } },
                )
            }

            SettingCard(
                title = "推理线程",
                subtitle = "自动会使用 2–4 个性能核心对应的线程数。线程过多可能反而变慢或发热。",
            ) {
                ChoiceRow(
                    options = settings.threadOptions,
                    selected = settings.threads,
                    label = { if (it == 0) "自动" else "$it" },
                    onSelect = { value -> controller.settingsStore.update { it.copy(threads = value) } },
                )
            }

            SettingCard(
                title = "视觉识别模式",
                subtitle = "开启后通过无障碍截图 + Qwen3-VL 识别界面，不再用无障碍节点作为屏幕内容来源。每次操作后都会重新截图；视觉模型或截图失败时任务会明确停止，不会偷偷切回节点模式。",
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (settings.visualModeEnabled) "截图视觉识别" else "无障碍节点识别",
                        color = JericaColors.Text,
                        fontSize = 14.sp,
                    )
                    Switch(
                        checked = settings.visualModeEnabled,
                        enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            !settings.visionModelPath.isNullOrBlank() &&
                            !settings.visionMmprojPath.isNullOrBlank(),
                        onCheckedChange = { enabled ->
                            controller.settingsStore.update { it.copy(visualModeEnabled = enabled) }
                        },
                    )
                }
                if (settings.visionModelPath.isNullOrBlank() || settings.visionMmprojPath.isNullOrBlank()) {
                    Text(
                        "请先分别下载视觉模型和 mmproj 文件，再开启视觉模式。",
                        color = JericaColors.Muted,
                        fontSize = 12.sp,
                    )
                }
            }

            SettingCard(
                title = "GPU 加速（实验）",
                subtitle = "尝试将模型层卸载到手机 GPU。Adreno 740 尚未验证；未检测到可用 GPU 后端或 GPU 加载失败时会自动使用 CPU。修改后重新加载模型。",
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (settings.gpuAcceleration) "尝试 GPU" else "仅使用 CPU",
                        color = JericaColors.Text,
                        fontSize = 14.sp,
                    )
                    Switch(
                        checked = settings.gpuAcceleration,
                        onCheckedChange = { enabled ->
                            controller.settingsStore.update { it.copy(gpuAcceleration = enabled) }
                        },
                    )
                }
            }

            SectionTitle("执行")
            SettingCard(
                title = "最大步数",
                subtitle = "单个任务最多允许模型决策的步数；达到上限会自动停止并提示。",
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Slider(
                        value = settings.maxSteps.toFloat(),
                        onValueChange = { v ->
                            val next = (v / 5f).roundToInt().coerceIn(1, 10) * 5
                            if (next != settings.maxSteps) {
                                controller.settingsStore.update { it.copy(maxSteps = next.coerceIn(5, 50)) }
                            }
                        },
                        valueRange = 5f..50f,
                        steps = 8,
                        modifier = Modifier.weight(1f),
                        colors = SliderDefaults.colors(
                            thumbColor = JericaColors.Primary,
                            activeTrackColor = JericaColors.Primary,
                            inactiveTrackColor = JericaColors.SurfaceVariant,
                            activeTickColor = JericaColors.OnPrimary.copy(alpha = 0.35f),
                            inactiveTickColor = JericaColors.Outline,
                        ),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "${settings.maxSteps} 步",
                        color = JericaColors.Primary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.End,
                        modifier = Modifier.widthIn(min = 52.dp),
                    )
                }
            }

            SettingCard(
                title = "动作间隔",
                subtitle = "每个动作执行后等待界面稳定的最短时间；较慢的手机可以调大。",
            ) {
                ChoiceRow(
                    options = settings.delayOptions,
                    selected = settings.delayMsClosest(),
                    label = { String.format(java.util.Locale.US, "%.1f 秒", it / 1000f) },
                    onSelect = { value -> controller.settingsStore.update { it.copy(stepDelayMs = value) } },
                )
            }

            SettingCard(
                title = "敏感操作前询问我",
                subtitle = "开启后，点击“支付 / 删除 / 卸载 / 退出登录”等提交类操作前会暂停，并通过悬浮确认面板询问你。",
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Rounded.Shield,
                        contentDescription = null,
                        tint = if (settings.confirmSensitive) JericaColors.Primary else JericaColors.Muted,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (settings.confirmSensitive) "已开启保护" else "已关闭（不推荐）",
                        color = if (settings.confirmSensitive) JericaColors.Text else JericaColors.Danger,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = settings.confirmSensitive,
                        onCheckedChange = { value ->
                            controller.settingsStore.update { it.copy(confirmSensitive = value) }
                        },
                        colors = JericaColors.switchColors(),
                    )
                }
                Spacer(Modifier.height(4.dp))
                TextButton(
                    onClick = { controller.runSafetyCheck() },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Rounded.Shield, contentDescription = null, tint = JericaColors.Accent, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "测试安全确认面板（不执行任何操作）",
                        color = JericaColors.Accent,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            SectionTitle("权限")
            SettingCard(
                title = "无障碍服务",
                subtitle = "Jerica 依靠无障碍服务读取屏幕元素并执行点击、输入、滑动。所有操作都在本机完成。",
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusChip(
                        if (connected) ChipInfo("已开启", JericaColors.Primary)
                        else ChipInfo("未开启", JericaColors.Danger),
                    )
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = onOpenAccessibilitySettings,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (connected) JericaColors.SurfaceVariant else JericaColors.Primary,
                            contentColor = if (connected) JericaColors.Text else JericaColors.OnPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(if (connected) "查看系统设置" else "去开启", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "在系统设置中找到「Jerica」或“已下载的应用 → Jerica → Jerica 屏幕操控”，打开开关即可。",
                    color = JericaColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }

            SettingCard(
                title = "通知",
                subtitle = "任务运行时 Jerica 会显示常驻通知，展示当前阶段并提供“停止任务”按钮。Android 13 及以上需要通知权限。",
            ) {
                OutlinedButton(
                    onClick = onOpenNotificationSettings,
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, JericaColors.Outline),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Notifications, contentDescription = null, tint = JericaColors.Text, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("打开系统通知设置", color = JericaColors.Text, fontSize = 13.sp)
                }
            }

            SectionTitle("关于")
            SettingCard(
                title = "Jerica 1.0.0",
                subtitle = "原生 Android 本地双模型手机智能体 · Kotlin + Jetpack Compose + llama.cpp",
            ) {
                Text(
                    text = "• 主模型：负责任务规划与每一步操作决策\n" +
                        "• 副模型：负责屏幕元素筛选、完成核验与卡点分析\n" +
                        "• 推荐主模型：Qwen2.5-3B-Instruct Q4_K_M（约 1.96 GB）\n" +
                        "• 推荐副模型：Qwen2.5-0.5B-Instruct Q4_K_M（约 469 MB）\n" +
                        "• 所有对话、模型权重与推理都在本机完成，不上传云端",
                    color = JericaColors.TextSoft,
                    fontSize = 12.5.sp,
                    lineHeight = 19.sp,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "模型下载：点“选择模型 / 更换模型”会列出常用备选模型，可直接从 hf-mirror.com 镜像下载并导入；也可以自己下载 GGUF 文件后通过系统文件选择器从本地导入。网络权限只用于下载模型。",
                    color = JericaColors.Muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
        }
    }
}

private fun AppSettings.delayMsClosest(): Int = delayOptions.minByOrNull { kotlin.math.abs(it - stepDelayMs) } ?: stepDelayMs

private fun modelFileStatus(path: String?): ModelStatus {
    val file = path?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }
    return file?.let { ModelStatus.Unloaded(it) } ?: ModelStatus.NotConfigured
}

@Composable
private fun JericaColors.switchColors() = SwitchDefaults.colors(
    checkedThumbColor = OnPrimary,
    checkedTrackColor = Primary,
    uncheckedThumbColor = Muted,
    uncheckedTrackColor = SurfaceVariant,
    uncheckedBorderColor = Outline,
)

@Composable
private fun ModelRoleCard(
    role: ModelRole,
    status: ModelStatus,
    importState: ModelImportState,
    settings: AppSettings,
    controller: AgentController,
    onImport: () -> Unit,
    onOpenLink: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val configured = !settings.pathFor(role).isNullOrBlank()
    val importing = (importState as? ModelImportState.Importing)?.takeIf { it.role == role }
    val failed = (importState as? ModelImportState.Failed)?.takeIf { it.role == role }
    val statusInfo = when (status) {
        ModelStatus.NotConfigured -> ChipInfo("未导入", JericaColors.Muted)
        is ModelStatus.Unloaded -> ChipInfo("已导入 · 待加载", JericaColors.Accent)
        is ModelStatus.Loading -> ChipInfo("加载中…", JericaColors.Accent)
        is ModelStatus.Ready -> ChipInfo(if (status.gpuEnabled) "已就绪 · GPU尝试" else "已就绪 · CPU", JericaColors.Primary)
        is ModelStatus.Failed -> ChipInfo("加载失败", JericaColors.Danger)
    }
    val recommendation = when (role) {
        ModelRole.PRIMARY -> "推荐：Qwen2.5-3B-Instruct Q4_K_M（约 1.96 GB）；内存较小可选 Qwen2.5-1.5B-Instruct Q4_K_M（约 1.04 GB）。点上方按钮可直接从 hf-mirror.com 镜像下载，也可导入本地文件。"
        ModelRole.SECONDARY -> "推荐：Qwen2.5-0.5B-Instruct Q4_K_M（约 469 MB）；内存充裕也可选 Qwen2.5-1.5B-Instruct Q4_K_M（约 1.04 GB）。"
        ModelRole.VISION -> "推荐：Qwen3-VL-2B-Instruct Q4_K_M（约 1.11 GB）。视觉模式必须同时下载下面的 mmproj 文件。"
        ModelRole.VISION_PROJECTOR -> "必需配套文件：mmproj-Qwen3VL-2B-Instruct-Q8_0.gguf（约 445 MB）。必须与上面的 Qwen3-VL-2B 模型配套。"
    }
    val paused = (importState as? ModelImportState.Paused)?.takeIf { it.role == role }
    val pausedOption = paused?.let { ModelCatalog.find(role, it.fileName) }

    SettingCard(title = "${role.displayName} · ${role.purpose}") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusChip(statusInfo)
            Spacer(Modifier.width(8.dp))
            Text(
                text = modelStatusDetail(status),
                color = if (status is ModelStatus.Failed) JericaColors.Danger else JericaColors.Muted,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.weight(1f),
            )
        }
        if (configured) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "文件：${settings.nameFor(role) ?: "${role.key}.gguf"}",
                color = JericaColors.TextSoft,
                fontSize = 12.sp,
            )
        }

        if (importing != null) {
            Spacer(Modifier.height(10.dp))
            val progress = importing.progress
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
            Spacer(Modifier.height(6.dp))
            Text(
                text = importing.progressLabel(),
                color = JericaColors.TextSoft,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
            TextButton(
                onClick = { controller.models.cancelTransfer() },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp),
            ) {
                Text(
                    text = if (importing.source == TransferSource.MIRROR) "暂停下载" else "取消导入",
                    color = JericaColors.Accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        if (paused != null) {
            Spacer(Modifier.height(10.dp))
            val progress = paused.progress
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
                Spacer(Modifier.height(6.dp))
            }
            Text(
                text = paused.pausedDetail(),
                color = JericaColors.Accent,
                fontSize = 12.sp,
                lineHeight = 17.sp,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (pausedOption != null) {
                    Button(
                        onClick = { controller.models.startDownload(role, pausedOption) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = JericaColors.Primary,
                            contentColor = JericaColors.OnPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text("继续下载", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(8.dp))
                }
                TextButton(onClick = { controller.models.discardPartial(role) }) {
                    Text("放弃已下载部分", color = JericaColors.Muted, fontSize = 12.5.sp)
                }
            }
        }
        if (failed != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "${if (failed.source == TransferSource.MIRROR) "下载失败" else "导入失败"}：${failed.message}",
                color = JericaColors.Danger,
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
            )
        }

        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = onImport,
                enabled = importing == null,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (configured) JericaColors.SurfaceVariant else JericaColors.Primary,
                    contentColor = if (configured) JericaColors.Text else JericaColors.OnPrimary,
                    disabledContainerColor = JericaColors.SurfaceVariant,
                    disabledContentColor = JericaColors.Muted,
                ),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
            ) {
                Text(if (configured) "更换模型" else "选择模型", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            if (configured) {
                Spacer(Modifier.width(8.dp))
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            if (role == ModelRole.PRIMARY || role == ModelRole.SECONDARY) {
                                controller.models.engine(role).unload()
                            } else {
                                controller.models.vision.unload()
                            }
                        }
                    },
                    enabled = importing == null && status !is ModelStatus.Loading,
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, JericaColors.Outline),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
                ) {
                    Text("释放内存", color = JericaColors.Text, fontSize = 13.sp)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(text = recommendation, color = JericaColors.Muted, fontSize = 12.sp, lineHeight = 17.sp)
        TextButton(
            onClick = onOpenLink,
            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
        ) {
            Text("在浏览器打开 hf-mirror 模型页", color = JericaColors.Accent, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.width(4.dp))
            Icon(Icons.Rounded.OpenInNew, contentDescription = null, tint = JericaColors.Accent, modifier = Modifier.size(14.dp))
        }

        if (role == ModelRole.SECONDARY) {
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("启用副模型协作", color = JericaColors.Text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Text(
                        "关闭后仅用主模型工作（更省内存，但少了筛选、核验与排障）",
                        color = JericaColors.Muted,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = settings.secondaryEnabled,
                    onCheckedChange = { value ->
                        controller.settingsStore.update { it.copy(secondaryEnabled = value) }
                    },
                    colors = JericaColors.switchColors(),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ChoiceRow(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            SelectChip(
                label = label(option),
                selected = option == selected,
                onClick = { onSelect(option) },
            )
        }
    }
}
