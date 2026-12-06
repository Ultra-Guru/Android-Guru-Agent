package com.arox.agent.ui.screen.code.stream.minimal

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import com.arox.agent.core.code.stream.StreamToolCall
import com.arox.agent.core.code.stream.ToolCallStatus
import com.arox.agent.core.code.stream.ToolKind
import com.arox.agent.core.engine.ToolCallOrigin
import com.arox.agent.ui.screen.code.stream.CodeDiffView
import com.arox.agent.ui.screen.code.stream.StreamingCodeWindow
import com.arox.agent.ui.screen.code.stream.capsuleDisplayTarget
import com.arox.agent.ui.screen.code.stream.formatCapsuleDuration
import com.arox.agent.ui.screen.code.stream.statusColor
import com.arox.agent.ui.screen.code.stream.stripTerminalAnsi
import com.arox.agent.ui.theme.LocalExtendedColors

/**
 * # Minimal Tool Line — 一步一行文字的工具调用（极简文字式的主角）
 *
 * 行形态：`状态符号 | 动词 | 对象 | …… | 结果元数据 | 展开箭头`
 *
 * 示例（动词按族与状态给，见 [toolVerb]；对象取主色等宽，一眼定位）：
 *
 * | 状态       | 行文字                                              |
 * |------------|-----------------------------------------------------|
 * | 命令执行中 | 调用命令中 · ./gradlew testDebug                  12.4s |
 * | 命令收束   | 已执行命令 · ./gradlew testDebug          exit 0 · 12.4s |
 * | 编辑收束   | 编辑 · LoginViewModel.kt                 +12 −3 · 0.4s |
 * | 测试失败   | 测试 · app                      失败 · exit 1 · 9.8s |
 * | MCP 调用   | 调用工具 · web_search（展开区见 MCP · 服务器名）      |
 *
 * 动词按族与状态给：命令执行中 =「调用命令中」，收束 =「已执行命令」；
 * MCP / 技能统一「调用工具 + 工具名」；文件三族在飞时带「中」。
 *
 * ## 点击行内展开
 *
 * 不弹层：详情就地长出（弹簧高度 + 淡入），再点收起。展开区按族路由——
 * 编辑 / 写入 = diff（[CodeDiffView]），命令 / Git = 终端尾窗，其余 =
 * 工具输出尾窗；末行是完整路径 · 耗时 · 退出码 · 溯源 · 参数摘要。
 *
 * ## 流水生命周期（与其它两档的内联终端 / 实时代码窗同语义）
 *
 * - **自动展开**：参数流式期的实时代码窗、命令执行期的实时日志——过程
 *   可见是流水式输出的立身之本；
 * - **自动折叠**：调用收束即收回（详情留待点击），时间轴不被日志刷屏；
 * - **手动优先**：用户点过展开 / 收起后，本调用的剩余生命周期内不再自动
 *   翻转（新一轮调用是新的 callId，状态天然重置）。
 *
 * @param liveLog 活跃终端尾窗（仅当本行是当前活跃 BASH 时由时间轴传入
 *   `snapshot.terminalContent`，其余行传空串——尾窗更新不重组无关行）。
 * @param onStructureChange 展开 / 收起时回调（时间轴据此在动画收敛后补锚）。
 */
@Composable
internal fun MinimalToolLine(
    call: StreamToolCall,
    liveLog: String,
    modifier: Modifier = Modifier,
    onStructureChange: () -> Unit = {}
) {
    val hasLiveCode = call.isLive && call.streamingPreview?.hasCode == true
    // 自动展开跟随只给终端形态的族（命令 / Git）：其余族的流式分片留在展开区
    // 供点击回看——极简立场下台面不被过程文本刷屏
    val terminalLike = call.kind == ToolKind.BASH || call.kind == ToolKind.GIT
    val liveOutput = if (call.status == ToolCallStatus.RUNNING && terminalLike) {
        liveLog.ifBlank { call.logTail }
    } else {
        ""
    }
    val wantsLive = hasLiveCode || liveOutput.isNotBlank()
    // 展开态可保存：列表滚动导致条目离屏销毁再回来，用户点开的行不丢状态
    var expanded by rememberSaveable(call.id) { mutableStateOf(false) }
    var manual by rememberSaveable(call.id) { mutableStateOf(false) }
    LaunchedEffect(wantsLive, call.isLive) {
        when {
            wantsLive && !expanded -> {
                manual = false
                expanded = true
                onStructureChange()
            }
            // 收束自动折叠（用户未干预时）；手动展开过的保持原样
            !call.isLive && !manual && expanded -> {
                expanded = false
                onStructureChange()
            }
        }
    }
    val onToggle = {
        manual = true
        expanded = !expanded
        onStructureChange()
    }

    val verb = toolVerb(call)
    val target = capsuleDisplayTarget(call).takeUnless { it.isBlank() || it == UNKNOWN_TARGET }
    val failed = call.status == ToolCallStatus.FAILED
    val stateExpanded = stringResource(R.string.minimal_state_expanded)
    val stateCollapsed = stringResource(R.string.minimal_state_collapsed)
    val statusDesc = stringResource(statusTextRes(call.status))

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.minimalStepRow(
                expanded = expanded,
                description = "${verb}${target?.let { " $it" } ?: ""}, $statusDesc",
                stateExpanded = stateExpanded,
                stateCollapsed = stateCollapsed,
                onToggle = onToggle
            )
        ) {
            MinimalStatusGlyph(status = call.status)
            Spacer(Modifier.width(10.dp))
            Text(
                text = verb,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
            if (target != null) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = target,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = if (failed) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            ToolLineMeta(call = call)
            Spacer(Modifier.width(6.dp))
            MinimalChevron(expanded = expanded)
        }

        AnimatedVisibility(
            visible = expanded,
            enter = minimalExpandIn(),
            exit = minimalCollapseOut(),
            modifier = Modifier.padding(start = 26.dp, end = 16.dp, bottom = 10.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val preview = call.streamingPreview
                when {
                    call.isLive && preview != null && preview.hasCode ->
                        StreamingCodeWindow(
                            preview = preview,
                            kind = call.kind,
                            status = call.status,
                            modifier = Modifier.fillMaxWidth()
                        )
                    call.isEditFamily && !call.diffText.isNullOrBlank() ->
                        CodeDiffView(
                            diffText = call.diffText,
                            modifier = Modifier.fillMaxWidth(),
                            maxHeight = 260.dp
                        )
                    else -> OutputBlock(raw = liveOutput.ifBlank { call.logTail })
                }
                DetailMeta(call = call)
            }
        }
    }
}

// ═══ 行内片段 ═══

/** 状态符号：在飞 = 旋转环；成功 = 对勾；失败 = 叉；中断 = 警示。 */
@Composable
private fun MinimalStatusGlyph(status: ToolCallStatus, modifier: Modifier = Modifier) {
    Crossfade(
        targetState = status,
        animationSpec = tween(durationMillis = 180),
        label = "minimal-status-glyph",
        modifier = modifier.size(16.dp)
    ) { current ->
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when (current) {
                ToolCallStatus.WAITING, ToolCallStatus.RUNNING ->
                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                ToolCallStatus.FAILED ->
                    Icon(
                        imageVector = Icons.Default.Cancel,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                ToolCallStatus.PARTIAL ->
                    Icon(
                        imageVector = Icons.Default.ErrorOutline,
                        contentDescription = null,
                        tint = LocalExtendedColors.current.warning,
                        modifier = Modifier.size(16.dp)
                    )
                ToolCallStatus.SUCCESS, ToolCallStatus.APPLIED ->
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = statusColor(current),
                        modifier = Modifier.size(16.dp)
                    )
            }
        }
    }
}

/** 行尾结果元数据：失败/中断 · 增删行 · 退出码 · 耗时（在飞 = 实时计时）。 */
@Composable
private fun ToolLineMeta(call: StreamToolCall) {
    val meta = buildString {
        when (call.status) {
            ToolCallStatus.FAILED -> append(stringResource(R.string.code_stream_status_failed))
            ToolCallStatus.PARTIAL -> append(stringResource(R.string.code_stream_status_partial))
            else -> Unit
        }
        if (call.linesAdded > 0 || call.linesRemoved > 0) {
            if (isNotEmpty()) append(SEP)
            append("+${call.linesAdded}")
            if (call.linesRemoved > 0) append(" $MINUS${call.linesRemoved}")
        }
        call.exitCode?.let { code ->
            if (isNotEmpty()) append(SEP)
            append("exit $code")
        }
    }
    if (meta.isNotEmpty()) {
        Text(
            text = meta,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = if (call.status == ToolCallStatus.FAILED) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
        Spacer(Modifier.width(6.dp))
    }
    if (call.isLive) {
        // 运行中实时耗时（≥100ms 才显示，避免一闪而过）
        val now = System.currentTimeMillis()
        if (call.startAt > 0 && now - call.startAt >= MIN_LIVE_DURATION_MS) {
            MinimalLiveDuration(startAt = call.startAt)
        }
    } else {
        val duration = call.displayDuration(call.endAt)
        if (duration > 0) {
            Text(
                text = formatCapsuleDuration(duration),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** 展开区输出块：等宽尾窗（取末尾，跟随最新输出；ANSI 清洗）。 */
@Composable
private fun OutputBlock(raw: String) {
    val emptyText = stringResource(R.string.code_stream_terminal_empty)
    val text = remember(raw, emptyText) { stripTerminalAnsi(raw.ifBlank { emptyText }) }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = text.takeLast(OUTPUT_TAIL_CHARS),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = OUTPUT_MAX_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp)
        )
    }
}

/** 展开区末行：完整对象 · 耗时 · 退出码 · 溯源 · 参数摘要。 */
@Composable
private fun DetailMeta(call: StreamToolCall) {
    val parts = buildList {
        call.target.takeIf { it.isNotBlank() && it != UNKNOWN_TARGET }?.let { add(it) }
        val duration = call.displayDuration(if (call.isLive) System.currentTimeMillis() else call.endAt)
        if (duration > 0) add(formatCapsuleDuration(duration))
        call.exitCode?.let { add("exit $it") }
        call.originLabel?.let { label ->
            add(
                when (call.origin) {
                    ToolCallOrigin.SKILL -> stringResource(R.string.code_stream_detail_origin_skill) + " $label"
                    ToolCallOrigin.MCP -> stringResource(R.string.code_stream_detail_origin_mcp) + " $label"
                    ToolCallOrigin.BUILTIN -> label
                }
            )
        }
        call.argsSummary.takeIf { it.isNotBlank() && it != call.target }?.let { add(it) }
    }
    if (parts.isNotEmpty()) {
        Text(
            text = parts.joinToString(SEP),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

// ═══ 文案 ═══

/** 动词：族 + 在飞状态 → 一行文字的动作部分（见类注释示例）。 */
@Composable
private fun toolVerb(call: StreamToolCall): String {
    val live = call.isLive
    return when (call.kind) {
        ToolKind.BASH ->
            stringResource(if (live) R.string.minimal_tool_bash_running else R.string.minimal_tool_bash_done)
        // MCP / 技能：「调用工具 + 工具名」（对象位即工具名，服务器 / 技能 id 进展开区）
        ToolKind.MCP_CUSTOM, ToolKind.SKILL -> stringResource(R.string.minimal_tool_call)
        ToolKind.READ_FILE -> if (live) stringResource(R.string.minimal_tool_read_running) else call.displayName
        ToolKind.WRITE_FILE -> if (live) stringResource(R.string.minimal_tool_write_running) else call.displayName
        ToolKind.EDIT_FILE -> if (live) stringResource(R.string.minimal_tool_edit_running) else call.displayName
        ToolKind.GREP_SEARCH -> if (live) stringResource(R.string.minimal_tool_grep_running) else call.displayName
        ToolKind.WEB_SEARCH -> if (live) stringResource(R.string.minimal_tool_web_running) else call.displayName
        ToolKind.GIT -> if (live) stringResource(R.string.minimal_tool_git_running) else call.displayName
        ToolKind.LINT -> if (live) stringResource(R.string.minimal_tool_lint_running) else call.displayName
        ToolKind.TEST -> if (live) stringResource(R.string.minimal_tool_test_running) else call.displayName
        ToolKind.PLAN -> if (live) stringResource(R.string.minimal_tool_plan_running) else call.displayName
    }
}

private fun statusTextRes(status: ToolCallStatus): Int = when (status) {
    ToolCallStatus.WAITING -> R.string.code_stream_status_waiting
    ToolCallStatus.RUNNING -> R.string.code_stream_status_running
    ToolCallStatus.SUCCESS -> R.string.code_stream_status_success
    ToolCallStatus.FAILED -> R.string.code_stream_status_failed
    ToolCallStatus.APPLIED -> R.string.code_stream_status_applied
    ToolCallStatus.PARTIAL -> R.string.code_stream_status_partial
}

/** 会话侧「目标未知」占位（CodeStreamSession.UNKNOWN_TARGET 同值）。 */
private const val UNKNOWN_TARGET = "…"

/** 元数据分隔符（与「动词 · 对象」的间隔号同一字符）。 */
private const val SEP = " · "

/** 减号的排版形态（U+2212，与胶囊 summary 的增删行徽标同款）。 */
private const val MINUS = "−"

/** 展开区输出尾窗的字符上限 / 行数上限（长构建日志不撑爆时间轴）。 */
private const val OUTPUT_TAIL_CHARS = 1_800
private const val OUTPUT_MAX_LINES = 14

/** 运行中耗时的最低显示门槛（避免一闪而过）。 */
private const val MIN_LIVE_DURATION_MS = 100L
