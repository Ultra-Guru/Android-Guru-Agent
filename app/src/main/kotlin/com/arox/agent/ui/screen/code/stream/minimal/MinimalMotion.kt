package com.arox.agent.ui.screen.code.stream.minimal

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.arox.agent.ui.screen.code.stream.formatCapsuleDuration
import kotlinx.coroutines.delay

/**
 * # Minimal Motion — 极简文字式的动效语言（「绝对丝滑」的全部来源）
 *
 * - **展开 / 收起**：高度走弹簧（微欠阻尼 0.85，自然减速收敛而非匀速
 *   tween 的机械感）叠加短淡入 / 淡出——行内详情不是「弹出来」，是「长出来」。
 * - **行尾箭头**：`rotationZ` 弹簧旋转 180°，动画值只在 `graphicsLayer`
 *   块内读取（零重组零重测，perf-20261114 纪律）。
 * - **让位**：行高变化时，下方条目由 `Modifier.animateItem()` 的位移动画
 *   顺滑推开（见 MinimalStreamTimeline 的 item 装配）。
 * - **活体信号**：呼吸点 / 流式光标 / 实时耗时都隔离在各自的最小组合域，
 *   高频刷新不牵动整行。
 */

/** 行内详情展开：弹簧高度 + 淡入。 */
internal fun minimalExpandIn(): EnterTransition =
    expandVertically(
        animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)
    ) + fadeIn(tween(durationMillis = 180))

/** 行内详情收起：弹簧高度 + 淡出（略快于展开——收起不拖沓）。 */
internal fun minimalCollapseOut(): ExitTransition =
    shrinkVertically(
        animationSpec = spring(dampingRatio = 0.9f, stiffness = Spring.StiffnessMedium)
    ) + fadeOut(tween(durationMillis = 120))

/** 步骤行的最小高度（触控友好：≥44dp）。 */
private const val MIN_STEP_ROW_HEIGHT = 44

/** 步骤行公共修饰：满宽 + 最小高度 + 圆角涟漪 + 无障碍状态描述。 */
internal fun Modifier.minimalStepRow(
    expanded: Boolean,
    description: String,
    stateExpanded: String,
    stateCollapsed: String,
    onToggle: () -> Unit
): Modifier = this
    .fillMaxWidth()
    .heightIn(min = MIN_STEP_ROW_HEIGHT.dp)
    .clip(RoundedCornerShape(10.dp))
    .clickable(role = Role.Button, onClick = onToggle)
    .semantics {
        contentDescription = description
        stateDescription = if (expanded) stateExpanded else stateCollapsed
    }
    .padding(start = 16.dp, end = 12.dp, top = 6.dp, bottom = 6.dp)

/** 行尾展开箭头：展开态旋转 180°，弹簧驱动、绘制期读取。 */
@Composable
internal fun MinimalChevron(expanded: Boolean, modifier: Modifier = Modifier) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "minimal-chevron"
    )
    Icon(
        imageVector = Icons.Default.ExpandMore,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.outline,
        modifier = modifier
            .size(16.dp)
            .graphicsLayer { rotationZ = rotation }
    )
}

/** 实时耗时文本：200ms 步进自刷新，重组域只有这一个 Text。 */
@Composable
internal fun MinimalLiveDuration(startAt: Long, modifier: Modifier = Modifier) {
    var now by remember(startAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(LIVE_DURATION_TICK_MS)
        }
    }
    Text(
        text = formatCapsuleDuration((now - startAt).coerceAtLeast(0L)),
        style = MaterialTheme.typography.labelSmall,
        fontFamily = FontFamily.Monospace,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
    )
}

/** 呼吸实心点（在飞信号：思考中 / 命令执行前的预热）。 */
@Composable
internal fun MinimalPulsingDot(size: Int = 8, modifier: Modifier = Modifier) {
    val pulse = rememberInfiniteTransition(label = "minimal-pulse-dot").animateFloat(
        initialValue = 0.25f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "minimal-pulse-dot-alpha"
    )
    Box(
        modifier = modifier
            .size(size.dp)
            .graphicsLayer { alpha = pulse.value }
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primary)
    )
}

/** 流式光标「▍」：呼吸透明度（与其它两档同字符，颜色取主题主色）。 */
@Composable
internal fun MinimalStreamingCursor() {
    val blink = rememberInfiniteTransition(label = "minimal-cursor").animateFloat(
        initialValue = 0.15f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 650, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "minimal-cursor-alpha"
    )
    Text(
        text = "▍",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.graphicsLayer { alpha = blink.value }
    )
}

/** 首个响应到来前的三点等待位（相位错开的呼吸点）。 */
@Composable
internal fun MinimalWaitingDots(waitingText: String) {
    val transition = rememberInfiniteTransition(label = "minimal-waiting")
    Row(
        horizontalArrangement = Arrangement.spacedBy(5.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .padding(start = 19.dp, top = 14.dp, bottom = 14.dp)
            .semantics { contentDescription = waitingText }
    ) {
        repeat(3) { index ->
            val dotAlpha = transition.animateFloat(
                initialValue = 0.25f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = 600,
                        delayMillis = index * 160,
                        easing = LinearEasing
                    ),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "minimal-waiting-dot-$index"
            )
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .graphicsLayer { alpha = dotAlpha.value }
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
    }
}

/** 实时耗时刷新步进（2.5Hz：肉眼够顺，重组开销可忽略）。 */
private const val LIVE_DURATION_TICK_MS = 200L
