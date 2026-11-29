package com.apex.agent.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * ═══ 统一空态组件（#781）═══
 *
 * 空态此前有三套并行实现（Market 的 MarketEmptyState / Browser 的
 * EmptyHint / Usage 的 UsageEmptyState），样式与交互各说各话。本组件以
 * MarketEmptyState 为视觉基准收敛：居中 Column、外边距 32dp、bodyMedium
 * 灰字（onSurfaceVariant）、可选动作 TextButton；并预留 icon 内容槽
 * （默认无 —— 传入即渲染在 hint 之上）。
 *
 * 文案纪律：hint 与 actionLabel 一律由调用点经 stringResource 传入，
 * 本组件不持有任何字符串资源；在可滚动父级内（纵向 scroll 的 Column）
 * fillMaxSize 因 max 高度无限退化为包裹内容 —— 卡内空态与整页空态同构。
 *
 * @param hint 空态说明文案（调用点已本地化的最终文案）
 * @param modifier 外层修饰（先于内部 fillMaxSize 生效，可传 height 约束高度）
 * @param actionLabel 可选动作按钮文案（与 onAction 成对出现才渲染）
 * @param onAction 可选动作回调
 * @param icon 可选图标内容槽，渲染在 hint 之上（装饰性，不参与朗读）
 */
@Composable
fun EmptyState(
    hint: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            icon?.invoke()
            Text(
                hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}
