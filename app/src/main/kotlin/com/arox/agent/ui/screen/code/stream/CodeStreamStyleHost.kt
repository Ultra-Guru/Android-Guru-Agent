package com.arox.agent.ui.screen.code.stream

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import com.arox.agent.core.code.stream.CodeStreamSnapshot
import com.arox.agent.core.code.stream.StreamToolCall
import com.arox.agent.ui.screen.code.CodeOutputMode
import com.arox.agent.ui.screen.code.CodeOutputStyle
import com.arox.agent.ui.screen.code.stream.minimal.MinimalStreamTimeline
import com.kyant.backdrop.backdrops.LayerBackdrop

/**
 * # Code Stream Style Host — 输出风格分派体（CodeScreen 的唯一接线点）
 *
 * 三风格共享同一份 [CodeStreamSnapshot] 数据通道、滚动锚定与输出方式档
 * 语义（[CodeOutputMode]），只差分段与皮肤：
 *
 * - [CodeOutputStyle.TIMELINE] → [CodeStreamTimeline]（经典胶囊时间轴）；
 * - [CodeOutputStyle.RIKKA] → [RikkaStreamTimeline]（聊天式气泡 + 工具聚合块）；
 * - [CodeOutputStyle.MINIMAL] → [MinimalStreamTimeline]（极简文字式：一步一行、
 *   点击行内展开）。
 *
 * 极简文字式不消费 [onToolClick] / [terminal] / [onToggleTerminalCollapse]
 * ——详情一律行内展开（不弹详情弹层），终端尾窗直接长在对应命令行的
 * 展开区里（取自 `snapshot.terminalContent`）。参数仍由本分派体统一承接，
 * CodeScreen 只认一个入口。
 *
 * 风格来源是会话快照（conversationSkin.active.outputStyle，H-5：当前对话内
 * 冻结，改动挂 pending 到会话边界或 idle 点提升）。
 */
@Composable
internal fun CodeStreamStyleHost(
    style: CodeOutputStyle,
    snapshot: CodeStreamSnapshot,
    isStreaming: Boolean,
    renderMode: CodeOutputMode,
    bottomInset: Dp,
    backdrop: LayerBackdrop?,
    onToolClick: (StreamToolCall) -> Unit,
    terminal: TerminalPanelState?,
    onToggleTerminalCollapse: () -> Unit,
    onRetryRun: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    when (style) {
        CodeOutputStyle.MINIMAL -> MinimalStreamTimeline(
            snapshot = snapshot,
            isStreaming = isStreaming,
            bottomInset = bottomInset,
            backdrop = backdrop,
            modifier = modifier,
            renderMode = renderMode,
            onRetryRun = onRetryRun
        )

        CodeOutputStyle.RIKKA -> RikkaStreamTimeline(
            snapshot = snapshot,
            isStreaming = isStreaming,
            onToolClick = onToolClick,
            bottomInset = bottomInset,
            backdrop = backdrop,
            modifier = modifier,
            terminal = terminal,
            onToggleTerminalCollapse = onToggleTerminalCollapse,
            renderMode = renderMode,
            onRetryRun = onRetryRun
        )

        CodeOutputStyle.TIMELINE -> CodeStreamTimeline(
            snapshot = snapshot,
            isStreaming = isStreaming,
            onToolClick = onToolClick,
            bottomInset = bottomInset,
            backdrop = backdrop,
            modifier = modifier,
            terminal = terminal,
            onToggleTerminalCollapse = onToggleTerminalCollapse,
            renderMode = renderMode,
            onRetryRun = onRetryRun
        )
    }
}
