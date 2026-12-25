package com.jerica.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jerica.agent.model.ModelStatus

data class ChipInfo(val text: String, val color: Color)

fun primaryChip(status: ModelStatus): ChipInfo = when (status) {
    ModelStatus.NotConfigured -> ChipInfo("主模型 · 未导入", JericaColors.Muted)
    is ModelStatus.Unloaded -> ChipInfo("主模型 · 待加载", JericaColors.Accent)
    is ModelStatus.Loading -> ChipInfo("主模型 · 加载中", JericaColors.Accent)
    is ModelStatus.Ready -> ChipInfo("主模型 · 就绪", JericaColors.Primary)
    is ModelStatus.Failed -> ChipInfo("主模型 · 加载失败", JericaColors.Danger)
}

fun secondaryChip(status: ModelStatus, enabled: Boolean): ChipInfo {
    if (!enabled) return ChipInfo("副模型 · 已关闭", JericaColors.Muted)
    return when (status) {
        ModelStatus.NotConfigured -> ChipInfo("副模型 · 未导入", JericaColors.Muted)
        is ModelStatus.Unloaded -> ChipInfo("副模型 · 待加载", JericaColors.Accent)
        is ModelStatus.Loading -> ChipInfo("副模型 · 加载中", JericaColors.Accent)
        is ModelStatus.Ready -> ChipInfo("副模型 · 就绪", JericaColors.Primary)
        is ModelStatus.Failed -> ChipInfo("副模型 · 加载失败", JericaColors.Danger)
    }
}

fun modelStatusDetail(status: ModelStatus): String = when (status) {
    ModelStatus.NotConfigured -> "未导入模型文件"
    is ModelStatus.Unloaded -> "已导入，首次推理时自动加载"
    is ModelStatus.Loading -> "正在加载模型…"
    is ModelStatus.Ready -> "已就绪 · 上下文 ${status.nCtx} · ${status.threads} 线程"
    is ModelStatus.Failed -> "加载失败：${status.message}"
}

@Composable
fun StatusChip(info: ChipInfo, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(50)
    Row(
        modifier = modifier
            .clip(shape)
            .background(info.color.copy(alpha = 0.12f))
            .border(1.dp, info.color.copy(alpha = 0.3f), shape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(info.color),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = info.text,
            color = JericaColors.Text,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = JericaColors.Muted,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.2.sp,
        modifier = modifier.padding(start = 4.dp, top = 6.dp),
    )
}

@Composable
fun SettingCard(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    titleColor: Color = JericaColors.Text,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(JericaColors.Surface)
            .border(1.dp, JericaColors.OutlineSoft, RoundedCornerShape(18.dp))
            .padding(14.dp),
    ) {
        Text(text = title, color = titleColor, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
        if (!subtitle.isNullOrBlank()) {
            Spacer(Modifier.size(4.dp))
            Text(text = subtitle, color = JericaColors.Muted, fontSize = 12.5.sp, lineHeight = 18.sp)
        }
        Spacer(Modifier.size(10.dp))
        content()
    }
}

@Composable
fun SelectChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(50)
    Row(
        modifier = modifier
            .clip(shape)
            .background(if (selected) JericaColors.Primary.copy(alpha = 0.16f) else JericaColors.SurfaceVariant)
            .border(1.dp, if (selected) JericaColors.Primary.copy(alpha = 0.55f) else JericaColors.Outline, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = JericaColors.Primary, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
        }
        Text(
            text = label,
            color = if (selected) Color(0xFFC8F7E8) else JericaColors.TextSoft,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}
