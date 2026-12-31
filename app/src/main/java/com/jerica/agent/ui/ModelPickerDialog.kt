package com.jerica.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.jerica.agent.core.AppSettings
import com.jerica.agent.model.ModelCatalog
import com.jerica.agent.model.ModelChoice
import com.jerica.agent.model.ModelImportState
import com.jerica.agent.model.ModelManager
import com.jerica.agent.model.ModelOption
import com.jerica.agent.model.ModelRole
import com.jerica.agent.model.TransferSource
import com.jerica.agent.model.formatSpeed
import com.jerica.agent.model.nameFor
import com.jerica.agent.model.pathFor
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/** Compact byte formatting for progress text; unlike formatSize it shows 0 MB instead of "未知大小". */
internal fun formatBytesShort(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) String.format(Locale.US, "%.2f GB", gb)
    else String.format(Locale.US, "%.0f MB", bytes / (1024.0 * 1024.0))
}

/** One-line progress label shared by the onboarding step, the settings card and the picker. */
internal fun ModelImportState.Importing.progressLabel(): String {
    val verb = if (source == TransferSource.MIRROR) "正在下载" else "正在复制"
    val total = if (totalBytes > 0L) " / ${formatBytesShort(totalBytes)}" else ""
    val pct = progress?.let { "（${(it * 100f).roundToInt()}%）" } ?: ""
    val speed = if (source == TransferSource.MIRROR && bytesPerSecond > 0L) " · ${formatSpeed(bytesPerSecond)}" else ""
    return "$verb $fileName · ${formatBytesShort(bytesCopied)}$total$speed$pct"
}

internal fun ModelImportState.Paused.pausedLabel(): String {
    val pct = progress?.let { "（${(it * 100f).roundToInt()}%）" } ?: ""
    return "下载已暂停 · ${formatBytesShort(bytesCopied)} / ${formatBytesShort(totalBytes)}$pct"
}

/** Two-line paused detail so the file name never wraps after a dangling " · ". */
internal fun ModelImportState.Paused.pausedDetail(): String =
    "${pausedLabel()}\n文件：$fileName"

/**
 * Model chooser shown when the user taps "选择模型 / 更换模型". Lists the common
 * GGUF options for the requested role and downloads them straight from the
 * hf-mirror.com mirror, with the system file picker kept as a fallback.
 */
@Composable
fun ModelPickerDialog(
    role: ModelRole,
    settings: AppSettings,
    importState: ModelImportState,
    models: ModelManager,
    onDownload: (ModelRole, ModelOption) -> Unit,
    onPickLocalFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val choices = remember(role) { ModelCatalog.choices(role) }
    val freeBytes = remember {
        runCatching {
            val dir = File(context.filesDir, "models").apply { mkdirs() }
            dir.usableSpace
        }.getOrDefault(0L)
    }
    val importing = importState as? ModelImportState.Importing
    val failed = (importState as? ModelImportState.Failed)?.takeIf { it.role == role }
    val configured = !settings.pathFor(role).isNullOrBlank()

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp)
                .heightIn(max = 690.dp),
            shape = RoundedCornerShape(24.dp),
            color = JericaColors.Surface,
            border = BorderStroke(1.dp, JericaColors.OutlineSoft),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "选择${role.displayName}",
                            color = JericaColors.Text,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = when (role) {
                                ModelRole.PRIMARY -> "主模型负责规划每一步操作。选一个模型从 hf-mirror.com 镜像直接下载并自动导入。"
                                ModelRole.SECONDARY -> "副模型负责界面筛选、结果核验与排障。选一个模型从 hf-mirror.com 镜像直接下载并自动导入。"
                                ModelRole.VISION -> "视觉语言模型负责理解屏幕截图。视觉模式还必须安装配套的 mmproj 文件。"
                                ModelRole.VISION_PROJECTOR -> "mmproj 是视觉编码器文件，必须与 Qwen3-VL-2B 视觉语言模型配套。"
                            },
                            color = JericaColors.Muted,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = JericaColors.Muted)
                    }
                }
                Spacer(Modifier.height(8.dp))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (importing != null) {
                        TransferBanner(importing = importing, onPause = { models.cancelTransfer() })
                    }
                    if (failed != null) {
                        FailedBanner(failed = failed, onDismiss = { models.clearImportError() })
                    }
                    choices.forEach { choice ->
                        val option = choice.option
                        ModelChoiceCard(
                            role = role,
                            choice = choice,
                            current = configured && settings.nameFor(role) == option.fileName,
                            importState = importState,
                            partialBytes = models.partialBytes(role, option),
                            onDownload = { onDownload(role, option) },
                            onPause = { models.cancelTransfer() },
                            onDiscard = { models.discardPartial(role) },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = JericaColors.OutlineSoft)
                Spacer(Modifier.height(10.dp))

                val busy = importing != null
                OutlinedButton(
                    onClick = onPickLocalFile,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, JericaColors.Outline),
                    contentPadding = PaddingValues(vertical = 10.dp),
                ) {
                    Icon(
                        Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = if (busy) JericaColors.Muted else JericaColors.Text,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "从本地文件导入 GGUF（系统文件选择器）",
                        color = if (busy) JericaColors.Muted else JericaColors.Text,
                        fontSize = 13.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "下载源：${ModelCatalog.MIRROR_HOST}（Hugging Face 镜像）· 剩余空间约 ${formatBytesShort(freeBytes)}。" +
                        "下载可暂停，继续时从断点续传；文件会保存到应用私有目录，原文件可删。",
                    color = JericaColors.Muted,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}

@Composable
private fun Pill(text: String, color: Color) {
    val shape = RoundedCornerShape(50)
    Text(
        text = text,
        color = color,
        fontSize = 10.5.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        modifier = Modifier
            .clip(shape)
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.32f), shape)
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}

@Composable
private fun TransferProgressBar(progress: Float?) {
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
}

@Composable
private fun TransferBanner(importing: ModelImportState.Importing, onPause: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(JericaColors.Primary.copy(alpha = 0.07f))
            .border(1.dp, JericaColors.Primary.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "正在为${importing.role.displayName}${if (importing.source == TransferSource.MIRROR) "下载" else "导入"}",
                color = JericaColors.Text,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onPause,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text(
                    text = if (importing.source == TransferSource.MIRROR) "暂停下载" else "取消导入",
                    color = JericaColors.Accent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        TransferProgressBar(importing.progress)
        Spacer(Modifier.height(6.dp))
        Text(importing.progressLabel(), color = JericaColors.TextSoft, fontSize = 12.sp, lineHeight = 17.sp)
    }
}

@Composable
private fun FailedBanner(failed: ModelImportState.Failed, onDismiss: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(JericaColors.Danger.copy(alpha = 0.08f))
            .border(1.dp, JericaColors.Danger.copy(alpha = 0.3f), RoundedCornerShape(16.dp))
            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = if (failed.source == TransferSource.MIRROR) "下载失败" else "导入失败",
                color = JericaColors.Danger,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
            ) {
                Text("知道了", color = JericaColors.Muted, fontSize = 12.sp)
            }
        }
        Text(failed.message, color = JericaColors.TextSoft, fontSize = 12.sp, lineHeight = 17.sp)
    }
}

@Composable
private fun ModelChoiceCard(
    role: ModelRole,
    choice: ModelChoice,
    current: Boolean,
    importState: ModelImportState,
    partialBytes: Long,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onDiscard: () -> Unit,
) {
    val option = choice.option
    val importing = importState as? ModelImportState.Importing
    val importingHere = importing?.takeIf { it.role == role && it.fileName == option.fileName }
    val pausedHere = (importState as? ModelImportState.Paused)?.takeIf { it.role == role && it.fileName == option.fileName }
    // A paused partial on disk for this exact option (even after restarting the app).
    val resumableBytes = partialBytes.takeIf { pausedHere == null && importingHere == null } ?: 0L
    val otherActive = importing != null && importingHere == null
    val badgeColor = when {
        choice.highlight -> JericaColors.Primary
        choice.warning != null -> JericaColors.Accent
        else -> JericaColors.Muted
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(
                if (choice.highlight) JericaColors.Primary.copy(alpha = 0.05f)
                else JericaColors.SurfaceVariant.copy(alpha = 0.55f),
            )
            .border(
                1.dp,
                if (choice.highlight) JericaColors.Primary.copy(alpha = 0.35f) else JericaColors.OutlineSoft,
                RoundedCornerShape(16.dp),
            )
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = option.displayName,
                color = JericaColors.Text,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            if (current) {
                Pill("当前使用", JericaColors.Primary)
                Spacer(Modifier.width(6.dp))
            }
            Pill(choice.badge, badgeColor)
        }
        Spacer(Modifier.height(3.dp))
        Text(
            text = "${option.specLine} · GGUF",
            color = JericaColors.Muted,
            fontSize = 11.5.sp,
        )
        Spacer(Modifier.height(5.dp))
        Text(choice.note, color = JericaColors.TextSoft, fontSize = 12.5.sp, lineHeight = 18.sp)
        if (choice.warning != null) {
            Spacer(Modifier.height(4.dp))
            Text("注意：${choice.warning}", color = JericaColors.Accent, fontSize = 11.5.sp, lineHeight = 17.sp)
        }
        Spacer(Modifier.height(9.dp))

        when {
            importingHere != null -> {
                TransferProgressBar(importingHere.progress)
                Spacer(Modifier.height(6.dp))
                Text(importingHere.progressLabel(), color = JericaColors.TextSoft, fontSize = 12.sp, lineHeight = 17.sp)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = onPause,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = JericaColors.SurfaceHigh,
                            contentColor = JericaColors.Accent,
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = if (importingHere.source == TransferSource.MIRROR) "暂停下载" else "取消导入",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            pausedHere != null -> {
                TransferProgressBar(pausedHere.progress)
                Spacer(Modifier.height(6.dp))
                Text(pausedHere.pausedLabel(), color = JericaColors.Accent, fontSize = 12.sp, lineHeight = 17.sp)
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = onDownload,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = JericaColors.Primary,
                            contentColor = JericaColors.OnPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
                    ) {
                        Text("继续下载", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(8.dp))
                    TextButton(onClick = onDiscard) {
                        Text("放弃已下载部分", color = JericaColors.Muted, fontSize = 12.5.sp)
                    }
                }
            }

            else -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val highlight = choice.highlight && !current && resumableBytes <= 0L
                    Button(
                        onClick = onDownload,
                        enabled = !otherActive,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (highlight) JericaColors.Primary else JericaColors.SurfaceHigh,
                            contentColor = if (highlight) JericaColors.OnPrimary else JericaColors.Primary,
                            disabledContainerColor = JericaColors.SurfaceVariant,
                            disabledContentColor = JericaColors.Muted,
                        ),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 9.dp),
                    ) {
                        Text(
                            text = when {
                                current -> "重新下载并替换"
                                resumableBytes > 0L -> "继续下载（已下载 ${formatBytesShort(resumableBytes)}）"
                                else -> "从镜像下载并使用"
                            },
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (resumableBytes > 0L) {
                        Spacer(Modifier.width(4.dp))
                        TextButton(onClick = onDiscard) {
                            Text("放弃已下载部分", color = JericaColors.Muted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}
