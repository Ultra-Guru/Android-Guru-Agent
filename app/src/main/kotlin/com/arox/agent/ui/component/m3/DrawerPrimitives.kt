package com.arox.agent.ui.component.m3

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * 列表分区标题 —— M3「list section header」形态的小号标签。
 *
 * 字体取主题 labelLarge（本仓为等宽 Medium 13sp，终端质感），颜色取主题主色；
 * 间距与外边距由调用方的 [modifier] 决定，组件本身只负责文字样式。
 *
 * @param text 已本地化的分区名
 */
@Composable
fun SectionHeader(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
    )
}

/**
 * 抽屉项徽标文字 —— 放进 M3 NavigationDrawerItem 的 badge 槽位（位于标签下方）。
 *
 * 颜色有意不指定：badge 槽位由 NavigationDrawerItem 按选中态注入 contentColor，
 * 这里只约束字号与单行截断。
 *
 * @param text 已本地化的短文案（建议 2 到 4 个字）
 */
@Composable
fun DrawerBadge(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        maxLines = 1,
        modifier = modifier
    )
}
