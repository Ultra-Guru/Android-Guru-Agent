package com.arox.agent.ui.screen.code.stream.minimal

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.arox.agent.R
import com.arox.agent.core.code.stream.LlmRetryInfo
import com.arox.agent.core.code.stream.StreamEntry
import com.arox.agent.ui.screen.code.stream.formatCapsuleDuration
import kotlinx.coroutines.delay

/**
 * # Minimal Thinking Line — 思考行（一行文字，点击展开推理全文）
 *
 * 行形态：`[呼吸点/图标] 思考中 · 4.2s ……………………………… [箭头]`
 *
 * - 标题：在飞 =「思考中 · 实时秒表」；收束 =「思考了 N 秒」；短思考
 *   （<1s，多为降级 / 验收 / 退避类 notice 分片）直接显示正文首行——比
 *   「思考了 0.0 秒」有信息量；重试等待中切换为「重试中 · 第 N/T 次」。
 * - 计时数据来自会话态势元数据（`startedAt` / `durationMs`，归约见
 *   code-engine 的 ThinkingMetaTracker）：UI 不再自行起表，滚动重建 /
 *   检查点恢复不丢秒表。
 * - **默认收起**（极简立场：台面只留一行）；点击就地展开——在飞时显示
 *   推理**尾窗**实时跟随（最新的思路可见），收束后显示全文（限高可滚）。
 *   展开态完全由用户掌控：收束不自动翻转。
 *
 * @param onStructureChange 展开 / 收起时回调（时间轴据此在动画收敛后补锚）。
 */
@Composable
internal fun MinimalThinkingLine(
    entry: StreamEntry.ThinkingEntry,
    llmRetry: LlmRetryInfo?,
    modifier: Modifier = Modifier,
    onStructureChange: () -> Unit = {}
) {
    val live = entry.isStreaming
    val retrying = llmRetry != null
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val onToggle = {
        expanded = !expanded
        onStructureChange()
    }
    val thinkingLabel = stringResource(R.string.minimal_thinking_running)
    // 无障碍描述读推理首行（TalkBack 不必展开即知在想什么）
    val description = entry.text.lineSequence().firstOrNull { it.isNotBlank() }
        ?.trim()?.take(A11Y_DESCRIPTION_MAX_CHARS) ?: thinkingLabel

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.minimalStepRow(
                expanded = expanded,
                description = description,
                stateExpanded = stringResource(R.string.minimal_state_expanded),
                stateCollapsed = stringResource(R.string.minimal_state_collapsed),
                onToggle = onToggle
            )
        ) {
            Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                when {
                    live -> MinimalPulsingDot()
                    retrying -> Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    else -> Icon(
                        imageVector = Icons.Outlined.Psychology,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            ThinkingTitle(entry = entry, llmRetry = llmRetry, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(6.dp))
            MinimalChevron(expanded = expanded)
        }

        AnimatedVisibility(
            visible = expanded && entry.text.isNotBlank(),
            enter = minimalExpandIn(),
            exit = minimalCollapseOut(),
            modifier = Modifier.padding(start = 26.dp, end = 16.dp, bottom = 10.dp)
        ) {
            Column {
                if (live) {
                    // 在飞：推理尾窗实时跟随（最新思路可见；限行不撑爆时间轴）
                    Text(
                        text = entry.text.takeLast(LIVE_TAIL_CHARS),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = LIVE_TAIL_MAX_LINES,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = EXPANDED_MAX_HEIGHT)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                // 态势行：第 N 轮 · 档位 · 时长（旧档 / 无轮次事件时相应项省略）
                val meta = buildList {
                    if (entry.iteration > 0) {
                        add(stringResource(R.string.minimal_thinking_round_fmt, entry.iteration))
                    }
                    entry.level?.let { add(it) }
                    if (!live && entry.durationMs > 0) add(formatCapsuleDuration(entry.durationMs))
                }
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            }
        }
    }
}

// ═══ 标题 ═══

/** 思考行标题（独立组合域：秒表刷新只重组这一个 Text）。 */
@Composable
private fun ThinkingTitle(
    entry: StreamEntry.ThinkingEntry,
    llmRetry: LlmRetryInfo?,
    modifier: Modifier = Modifier
) {
    val live = entry.isStreaming
    var now by remember(entry.startedAt) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(entry.startedAt, live) {
        // 秒表步进（10Hz：0.1s 精度的读数不跳）；收束即停（协程随组合离开取消）
        while (live) {
            now = System.currentTimeMillis()
            delay(THINKING_TICK_MS)
        }
    }
    val text = when {
        // 重试等待中：与其它两档同款文案（重试成功后回到秒表口径）
        llmRetry != null ->
            stringResource(R.string.code_stream_retrying_fmt, llmRetry.attempt, llmRetry.totalRetries)
        live && entry.startedAt > 0 -> stringResource(
            R.string.minimal_thinking_running_fmt,
            formatCapsuleDuration((now - entry.startedAt).coerceAtLeast(0L))
        )
        live -> stringResource(R.string.minimal_thinking_running)
        entry.durationMs >= LONG_THINKING_MS ->
            stringResource(R.string.minimal_thinking_done_fmt, formatCapsuleDuration(entry.durationMs))
        // 短思考（notice 类分片）：正文首行即标题
        else -> entry.text.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(NOTICE_TITLE_MAX_CHARS)
            ?: stringResource(R.string.minimal_thinking_done_fmt, formatCapsuleDuration(entry.durationMs))
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium,
        color = when {
            llmRetry != null -> MaterialTheme.colorScheme.error
            live -> MaterialTheme.colorScheme.onSurface
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        },
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
    )
}

/** 秒表步进（10Hz）。 */
private const val THINKING_TICK_MS = 100L

/** 「思考了 N 秒」标题的最低时长门槛（低于此显示正文首行）。 */
private const val LONG_THINKING_MS = 1_000L

/** notice 类标题的最大字符数。 */
private const val NOTICE_TITLE_MAX_CHARS = 48

/** 无障碍描述（推理首行）的最大字符数。 */
private const val A11Y_DESCRIPTION_MAX_CHARS = 80

/** 在飞推理尾窗的字符 / 行数上限。 */
private const val LIVE_TAIL_CHARS = 800
private const val LIVE_TAIL_MAX_LINES = 10

/** 收束后展开全文的限高（超出内部滚动）。 */
private val EXPANDED_MAX_HEIGHT = 240.dp
