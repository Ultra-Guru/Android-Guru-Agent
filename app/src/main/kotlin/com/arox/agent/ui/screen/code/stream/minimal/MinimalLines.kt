package com.arox.agent.ui.screen.code.stream.minimal

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.arox.agent.R
import com.arox.agent.core.code.stream.LlmRetryInfo
import com.arox.agent.core.code.stream.StreamEntry
import com.arox.agent.ui.component.MarkdownText
import com.arox.agent.ui.screen.code.stream.GitOpVisualCard
import com.arox.agent.ui.screen.code.stream.formatCapsuleDuration
import com.arox.agent.ui.theme.LocalExtendedColors

/**
 * # Minimal Lines — 极简文字式的条目分派与轻量文字行
 *
 * [MinimalEntry] 把时间轴条目逐条映射为文字行（一步一行、无卡片容器）：
 *
 * | 条目 | 形态 |
 * |------|------|
 * | 用户输入 | 右对齐的轻底色文本 |
 * | 结论正文 | 直铺 Markdown + 流式光标 |
 * | 思考 | [MinimalThinkingLine]（点击展开推理） |
 * | 工具调用 | [MinimalToolLine]（点击展开 diff / 日志） |
 * | 验证轮次 | 一行「验证 · 第 N 轮 · 通过/未通过」，展开见轮内步骤行 |
 * | Git 操作 | 一行「Git · 摘要」，展开见结构化可视化卡 |
 * | 状态 / 系统 / 中止 | 弱化的小字说明行 |
 * | 错误 | 左侧色条 + 文案 +「继续完成」 |
 * | 文件清单 / 运行统计 | 一行汇总文字 |
 */
@Composable
internal fun MinimalEntry(
    entry: StreamEntry,
    showWaiting: Boolean,
    activeTerminalCallId: String?,
    terminalContent: String,
    llmRetry: LlmRetryInfo?,
    onRetryRun: (() -> Unit)?,
    onStructureChange: () -> Unit
) {
    when (entry) {
        is StreamEntry.UserEntry -> MinimalUserLine(entry.text)
        is StreamEntry.AssistantEntry ->
            if (entry.text.isNotBlank()) {
                MinimalAssistantText(text = entry.text, isStreaming = entry.isStreaming)
            } else if (showWaiting) {
                // 首个响应到来前的等待位（仅末条空占位且上方无在飞步骤行时）
                MinimalWaitingDots(waitingText = stringResource(R.string.minimal_thinking_running))
            }
        is StreamEntry.ThinkingEntry ->
            MinimalThinkingLine(entry = entry, llmRetry = llmRetry, onStructureChange = onStructureChange)
        is StreamEntry.ToolCapsuleEntry ->
            MinimalToolLine(
                call = entry.call,
                // 实时终端尾窗只喂给当前活跃的命令行（其它行传空串，尾窗增长不重组）
                liveLog = if (entry.call.id == activeTerminalCallId) terminalContent else "",
                onStructureChange = onStructureChange
            )
        is StreamEntry.VerifyCycleEntry ->
            MinimalVerifyLine(
                entry = entry,
                activeTerminalCallId = activeTerminalCallId,
                terminalContent = terminalContent,
                onStructureChange = onStructureChange
            )
        is StreamEntry.StatusEntry -> MinimalMutedLine(text = entry.text, emphasized = false)
        is StreamEntry.SystemEntry -> MinimalMutedLine(text = entry.text, emphasized = true)
        is StreamEntry.ErrorEntry -> MinimalErrorLine(entry = entry, onRetryRun = onRetryRun)
        is StreamEntry.StopEntry -> MinimalStopLine(reason = entry.reason)
        is StreamEntry.FileChipsEntry -> MinimalFilesLine(files = entry.files)
        is StreamEntry.GitOpEntry -> MinimalGitLine(entry = entry, onStructureChange = onStructureChange)
        is StreamEntry.RunStatsEntry -> MinimalRunStatsLine(entry = entry)
    }
}

// ═══ 用户输入（右对齐轻底色文本） ═══

@Composable
private fun MinimalUserLine(text: String) {
    Row(
        horizontalArrangement = Arrangement.End,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier
                .widthIn(max = 320.dp)
                .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 6.dp, bottomStart = 16.dp, bottomEnd = 16.dp))
                .background(MaterialTheme.colorScheme.primaryContainer)
                .padding(horizontal = 12.dp, vertical = 8.dp)
        )
    }
}

// ═══ 结论正文（Markdown 直铺 + 流式光标） ═══

/** 流式期渲染的尾部切片上限（字符）；收束后渲染全文（与胶囊时间轴同口径）。 */
private const val STREAM_ASSISTANT_TAIL_LIMIT = 16_000

@Composable
private fun MinimalAssistantText(text: String, isStreaming: Boolean) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        MarkdownText(
            markdown = if (isStreaming && text.length > STREAM_ASSISTANT_TAIL_LIMIT) {
                "…" + text.takeLast(STREAM_ASSISTANT_TAIL_LIMIT)
            } else {
                text
            }
        )
        if (isStreaming) {
            MinimalStreamingCursor()
        }
    }
}

// ═══ 状态 / 系统 / 中止（弱化小字行） ═══

@Composable
private fun MinimalMutedLine(text: String, emphasized: Boolean) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = if (emphasized) MaterialTheme.colorScheme.tertiary
        else MaterialTheme.colorScheme.outline,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    )
}

@Composable
private fun MinimalStopLine(reason: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Icon(
            imageVector = Icons.Default.StopCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.outline,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = reason,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ═══ 错误（左侧色条 + 文案 + 继续完成） ═══

@Composable
private fun MinimalErrorLine(entry: StreamEntry.ErrorEntry, onRetryRun: (() -> Unit)?) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(width = 3.dp, height = 40.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.error)
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = entry.message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            maxLines = 4,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (onRetryRun != null) {
            TextButton(onClick = onRetryRun) {
                Text(text = stringResource(R.string.code_stream_error_continue))
            }
        }
    }
}

// ═══ 受影响文件 / 运行统计（一行汇总文字） ═══

@Composable
private fun MinimalFilesLine(files: List<String>) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Text(
            text = stringResource(R.string.code_stream_files_touched, files.size),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = files.joinToString("  ") { it.substringAfterLast('/') },
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
    }
}

@Composable
private fun MinimalRunStatsLine(entry: StreamEntry.RunStatsEntry) {
    val failed = entry.failedCalls > 0
    val parts = buildList {
        add(stringResource(R.string.code_stream_run_iterations_fmt, entry.iterations))
        add(stringResource(R.string.code_stream_run_tools_fmt, entry.toolCalls))
        if (entry.filesTouched > 0) add(stringResource(R.string.code_stream_run_files_fmt, entry.filesTouched))
        if (failed) add(stringResource(R.string.code_stream_run_failed_fmt, entry.failedCalls))
        add(formatCapsuleDuration(entry.durationMs))
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
    ) {
        Icon(
            imageVector = if (failed) Icons.Default.BugReport else Icons.Default.CheckCircle,
            contentDescription = null,
            tint = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(15.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = stringResource(R.string.minimal_done_fmt, parts.joinToString(" · ")),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// ═══ 验证轮次（一行 + 展开见轮内步骤行） ═══

@Composable
private fun MinimalVerifyLine(
    entry: StreamEntry.VerifyCycleEntry,
    activeTerminalCallId: String?,
    terminalContent: String,
    onStructureChange: () -> Unit
) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val passed = entry.cycle.passed
    val tint = when (passed) {
        true -> LocalExtendedColors.current.success
        false -> MaterialTheme.colorScheme.error
        null -> MaterialTheme.colorScheme.outline
    }
    val stateText = stringResource(
        when (passed) {
            true -> R.string.code_stream_verify_passed
            false -> R.string.code_stream_verify_failed
            null -> R.string.code_stream_verify_unknown
        }
    )
    val title = stringResource(R.string.code_stream_verify_round_fmt, entry.cycle.round)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.minimalStepRow(
                expanded = expanded,
                description = "$title, $stateText",
                stateExpanded = stringResource(R.string.minimal_state_expanded),
                stateCollapsed = stringResource(R.string.minimal_state_collapsed),
                onToggle = {
                    expanded = !expanded
                    onStructureChange()
                }
            )
        ) {
            Icon(
                imageVector = when (passed) {
                    false -> Icons.Default.Cancel
                    null -> Icons.Outlined.ErrorOutline
                    true -> Icons.Default.CheckCircle
                },
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stateText,
                style = MaterialTheme.typography.labelMedium,
                color = tint,
                modifier = Modifier.weight(1f)
            )
            MinimalChevron(expanded = expanded)
        }
        AnimatedVisibility(
            visible = expanded,
            enter = minimalExpandIn(),
            exit = minimalCollapseOut(),
            modifier = Modifier.padding(bottom = 6.dp)
        ) {
            Column {
                entry.calls.forEach { call ->
                    MinimalToolLine(
                        call = call,
                        liveLog = if (call.id == activeTerminalCallId) terminalContent else "",
                        onStructureChange = onStructureChange
                    )
                }
                if (entry.calls.isEmpty()) {
                    Text(
                        text = stringResource(R.string.code_stream_verify_details_gone),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

// ═══ Git 操作（一行 + 展开见结构化可视化卡） ═══

@Composable
private fun MinimalGitLine(entry: StreamEntry.GitOpEntry, onStructureChange: () -> Unit) {
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val failed = entry.summary.failed
    val title = stringResource(R.string.minimal_git_fmt, entry.summary.headline)
    val statusDesc = stringResource(
        if (failed) R.string.code_stream_status_failed else R.string.code_stream_status_success
    )
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.minimalStepRow(
                expanded = expanded,
                description = "$title, $statusDesc",
                stateExpanded = stringResource(R.string.minimal_state_expanded),
                stateCollapsed = stringResource(R.string.minimal_state_collapsed),
                onToggle = {
                    expanded = !expanded
                    onStructureChange()
                }
            )
        ) {
            Icon(
                imageVector = if (failed) Icons.Default.Cancel else Icons.Default.CheckCircle,
                contentDescription = null,
                tint = if (failed) MaterialTheme.colorScheme.error else LocalExtendedColors.current.success,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            MinimalChevron(expanded = expanded)
        }
        AnimatedVisibility(
            visible = expanded,
            enter = minimalExpandIn(),
            exit = minimalCollapseOut(),
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
        ) {
            GitOpVisualCard(entry = entry)
        }
    }
}
