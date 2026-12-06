package com.arox.agent.ui.component.m3

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.arox.agent.ui.theme.LocalExtendedColors

/**
 * 状态标签的语义色调 —— 决定前景 / 底色 / 描边的取色来源。
 *
 * 语义色（成功 / 警告）在两种界面风格下都保持原色：它们承载状态语义而非装饰
 * （见 UiStyle 设计约束第 4 条），取自 [LocalExtendedColors] 的明暗成对色板。
 */
enum class StatusTone {
    /** 中性：onSurfaceVariant（未连接 / 普通信息）。 */
    NEUTRAL,

    /** 成功：扩展色板 success（已连接 / 在线）。 */
    SUCCESS,

    /** 警告：扩展色板 warning（离线 / 降级）。 */
    WARNING,

    /** 强调：主题主色 primary（品牌态）。 */
    ACCENT,
}

/**
 * 只读状态标签（chip 形态，不可点击）—— 适合头部 / 列表里的轻量实时状态展示。
 *
 * 有意不走 [androidx.compose.material3.AssistChip]：后者必须携带 onClick，纯展示
 * 场景会渲染出「可点击涟漪但无动作」的假按钮。本组件是 Surface + 描边的静态
 * 标签，颜色全部来自 MaterialTheme 与扩展色板，MINIMAL / LIQUID_GLASS 两种风格
 * 下观感一致。
 *
 * @param label 状态文案（调用方负责传入已本地化的字符串）
 * @param modifier 外部布局修饰（尺寸 / 间距由调用方决定）
 * @param icon 可选的前置图标（仅装饰，语义由文案承载）
 * @param tone 语义色调，见 [StatusTone]
 */
@Composable
fun StatusChip(
    label: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    tone: StatusTone = StatusTone.NEUTRAL
) {
    val scheme = MaterialTheme.colorScheme
    val contentColor = when (tone) {
        StatusTone.NEUTRAL -> scheme.onSurfaceVariant
        StatusTone.SUCCESS -> LocalExtendedColors.current.success
        StatusTone.WARNING -> LocalExtendedColors.current.warning
        StatusTone.ACCENT -> scheme.primary
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        // 前景色低透明度叠在容器色上 = 与色调同族的浅底，无需再维护一套容器色
        color = contentColor.copy(alpha = 0.12f).compositeOver(scheme.surfaceContainerHigh),
        border = BorderStroke(1.dp, contentColor.copy(alpha = 0.35f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = contentColor
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
