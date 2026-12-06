package com.arox.agent.ui.screen.onboarding

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 新手引导 v3 —— 各页共用的 M3 小组件与入场动效。
 *
 * 页面骨架：Pager 之上悬浮顶部 chrome（页码 + 跳过 + 进度条）与底部 chrome
 * （分页指示器 + 主按钮），过渡页全幅不被切分，内容页按 [OnboardingTopChromeHeight]
 * / [OnboardingBottomChromeHeight] 预留上下内边距。入场动效走「组合即播放」的
 * MutableTransitionState（同 AboutSectionContainer 模式）：每页的 hero / 标题 /
 * 正文 / 卡片按 [PageEntrance] 的 step 错峰淡入 + 自下而上轻移。
 */

/** 顶部 chrome（页码 + 跳过 + 进度条）的预留高度：内容页顶部内边距。 */
internal val OnboardingTopChromeHeight = 72.dp

/**
 * 底部 chrome（分页指示器 32dp + 主按钮 48dp 触控高度 + 内边距）的预留高度：
 * 内容页底部内边距（比实际 chrome 多 8dp 余量）。
 */
internal val OnboardingBottomChromeHeight = 128.dp

/** 入场动画时长（毫秒）。 */
private const val ENTRANCE_DURATION_MS = 420

/** 相邻片段的错峰间隔（毫秒）：hero → 标题 → 正文 → 卡片逐级延后。 */
private const val ENTRANCE_STAGGER_MS = 70

/**
 * 页面入场状态：首次组合即从「不可见」过渡到「可见」。
 *
 * HorizontalPager 把某页组合进来时（滑入 / 跳页 / 回滑）动画重放，页面离开
 * 组合即丢弃 —— 不持有跨页状态。
 */
@Composable
internal fun rememberPageEntrance(): MutableTransitionState<Boolean> =
    remember { MutableTransitionState(false).apply { targetState = true } }

/**
 * 入场片段容器：淡入 + 自下而上轻移（不改布局尺寸，页面不跳动）。
 *
 * [step] 越大出现越晚，同一页的各片段按 0 / 1 / 2 ... 形成错峰；exit 固定为
 * 纯淡出 —— 入场状态只翻一次，这里只是避免默认 shrinkOut 改尺寸。
 */
@Composable
internal fun PageEntrance(
    entrance: MutableTransitionState<Boolean>,
    modifier: Modifier = Modifier,
    step: Int = 0,
    content: @Composable AnimatedVisibilityScope.() -> Unit
) {
    val delayMillis = ENTRANCE_STAGGER_MS * step
    AnimatedVisibility(
        visibleState = entrance,
        modifier = modifier,
        enter = fadeIn(tween(ENTRANCE_DURATION_MS, delayMillis = delayMillis)) +
            slideInVertically(
                animationSpec = tween(ENTRANCE_DURATION_MS, delayMillis = delayMillis),
                initialOffsetY = { it / 10 }
            ),
        exit = fadeOut(),
        content = content
    )
}

/**
 * 居中内容页骨架：Box 承托居中（内容不足视口时保持居中观感），Column 可
 * 滚动（横屏高度不足时不裁切 —— #225 的教训）；上下预留悬浮 chrome 的高度。
 */
@Composable
internal fun OnboardingCenteredPage(content: @Composable ColumnScope.() -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = 24.dp,
                    end = 24.dp,
                    top = OnboardingTopChromeHeight,
                    bottom = OnboardingBottomChromeHeight
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content
        )
    }
}

/**
 * 内容页页头：标题 + 一句说明（权限页 / 工作区页共用，与欢迎 / 能力页的
 * headlineMedium 标题同一字阶）。[badge] 为引导序号徽章，null 不渲染。
 */
@Composable
internal fun OnboardingPageHeader(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    badge: String? = null
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (badge != null) OnboardingStepBadge(text = badge)
            Text(
                text = title,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
    }
}

/**
 * 图标容器：圆形色调底（M3 hero 区与列表行 leading 的统一形态）。
 * 尺寸由调用方的 [modifier] 决定（如 40dp 行内 / 72dp hero），颜色全部取自
 * colorScheme（深浅主题自适应）。
 */
@Composable
internal fun OnboardingIconContainer(
    icon: Painter,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    iconSize: Dp = 24.dp
) {
    Surface(shape = CircleShape, color = containerColor, modifier = modifier) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painter = icon,
                contentDescription = contentDescription,
                tint = contentColor,
                modifier = Modifier.size(iconSize)
            )
        }
    }
}

/**
 * [ImageVector] 重载：图标族（能力 / 权限步骤 / 工作区选项）统一传矢量图标，
 * 圆形容器内经 [rememberVectorPainter] 渲染。
 */
@Composable
internal fun OnboardingIconContainer(
    icon: ImageVector,
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    contentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    iconSize: Dp = 24.dp
) = OnboardingIconContainer(
    icon = rememberVectorPainter(icon),
    modifier = modifier,
    contentDescription = contentDescription,
    containerColor = containerColor,
    contentColor = contentColor,
    iconSize = iconSize
)

/** 引导序号 / 「进阶」标签小徽章：labelSmall + accent 12% 底（沿 StatusPill 形态）。 */
@Composable
internal fun OnboardingStepBadge(
    text: String,
    accent: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    Surface(shape = CircleShape, color = accent.copy(alpha = 0.12f)) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = accent,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}
