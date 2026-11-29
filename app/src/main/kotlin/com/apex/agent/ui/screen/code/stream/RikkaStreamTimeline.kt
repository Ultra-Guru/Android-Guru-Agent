package com.apex.agent.ui.screen.code.stream

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Chat
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.apex.agent.R
import com.apex.agent.core.code.stream.CodeStreamSnapshot
import com.apex.agent.core.code.stream.StreamEntry
import com.apex.agent.core.code.stream.StreamToolCall
import com.apex.agent.core.code.stream.ToolCallStatus
import com.apex.agent.ui.component.imeDismissOnTap
import com.apex.agent.ui.component.rememberImeDismisser
import com.apex.agent.ui.screen.code.CodeOutputMode
import com.apex.agent.ui.screen.code.completeModeVisibleEntries
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * # Rikka Stream Timeline — Rikka 风格聊天时间轴
 *
 * [CodeOutputStyle.RIKKA] 档的渲染主体（见 ui/screen/code/CodeOutputStyle.kt）。
 * 与胶囊时间轴（[CodeStreamTimeline]）共享：
 *
 * - 同一份 [CodeStreamSnapshot] 数据通道与滚动锚定（[rememberStreamAnchor]：
 *   流式贴尾跟随 / 阅读模式保护 / 收尾动画 / 回底 FAB）；
 * - 同一套输出方式档语义（[renderMode]：COMPLETE 生成中过程条目静默 +
 *   [CompleteModeGeneratingCard] 占位，收束后一次性揭示并滚动一次）；
 * - 同一个内联终端胶囊（[terminal]：运行时展开跟随、完成折叠）。
 *
 * 差异只在**分段与皮肤**：
 *
 * - 分段：连续工具胶囊（跨族）收进一张 [RikkaToolBlock]（聚合块）——
 *   流式「正在调用工具…」、收束「已调用 N 个工具」+ 三分类 chips，
 *   可展开每次调用明细（工具名 / 参数摘要 / 状态 / 耗时，点击进详情）；
 * - 皮肤：用户右对齐实色气泡、结论 Markdown 气泡、思考计时状态卡、
 *   居中状态 pill（RikkaCards）——聊天 App 的对话形态。
 */
@Composable
internal fun RikkaStreamTimeline(
    snapshot: CodeStreamSnapshot,
    isStreaming: Boolean,
    onToolClick: (StreamToolCall) -> Unit,
    bottomInset: Dp = 0.dp,
    backdrop: LayerBackdrop? = null,
    modifier: Modifier = Modifier,
    terminal: TerminalPanelState? = null,
    onToggleTerminalCollapse: () -> Unit = {},
    renderMode: CodeOutputMode = CodeOutputMode.STREAMING,
    // ═══ 失败结尾「继续完成」（用户规格 2026-11）：错误卡尾部播放入口 ═══
    onRetryRun: (() -> Unit)? = null
) {
    val listState = rememberLazyListState()
    // ═══ 完整档切片（与胶囊时间轴同款）：生成中只留用户输入及更早的
    // 终态内容，本轮过程条目静默——切片是纯派生视图，session 数据不变 ═══
    val completeActive = isStreaming && renderMode == CodeOutputMode.COMPLETE
    // SPE-07 P1-4：完整档切片缓存 —— remember 键用 (entries.size, completeActive)：
    // 流式文本分片走 replaceEntry 原位合并（size 不变）→ 不再每拍全量重扫切片；
    // beginRun 追加 UserEntry / 新条目（size 变化）自动失效重算。流式档走
    // rememberStableList 实例稳定（#864：快照每拍重建条目列表，结构等价时
    // 复用上一实例——下游派生与条目 lambda 的强跳过得以命中）。
    val visibleEntries = if (completeActive) {
        remember(snapshot.entries.size, completeActive) { completeModeVisibleEntries(snapshot.entries) }
    } else {
        // #864：快照每拍 toList() 重建条目列表（哪怕本拍只动了 terminalContent）
        // ——强跳过下 remember 键按身份（===）比较，实例翻新即让下游
        // remember(visibleEntries) 全部失效、所有可见条目 lambda 重执行。
        // 结构等价时复用上一实例：单遍 O(n) 结构比较远比全列表条目
        // lambda 重执行便宜；内容真变（末条目增长/状态翻转）才换新实例。
        rememberStableList(snapshot.entries)
    }
    // Rikka 分段：连续工具胶囊（跨族）聚合为一块——聊天形态下工具过程
    // 整体收进抽屉，台面只留结论气泡与聚合块头行。
    val segments = remember(visibleEntries) { rikkaSegments(visibleEntries) }
    // 终端输出计入锚定素材：尾窗在末条目内增长也要触发贴尾跟随
    val terminalLength = terminal?.content?.length ?: 0
    val contentLength = remember(visibleEntries, terminalLength) {
        visibleEntries.sumOf { entryContentLength(it) } + terminalLength
    }
    val anchor = rememberStreamAnchor(
        listState = listState,
        itemCountKey = visibleEntries.size * 3 + terminalStructureKey(terminal),
        contentTickKey = anchorFollowTick(contentLength),
        isStreaming = isStreaming
    )
    val scope = rememberCoroutineScope()
    // 点时间轴空白收起输入法（与胶囊时间轴同款 IME 纪律）
    val imeDismisser = rememberImeDismisser()
    val showFab by remember { derivedStateOf { anchor.isDetachedFromBottom } }
    // #864：低频字段提升为独立实例后供条目 lambda 捕获 —— 不再捕获整只
    // 快照（每拍新实例，捕获即所有可见条目 lambda 每拍重执行）。重试态/
    // 工具计数只在重试窗口与胶囊建立点翻转，实例低频翻新。
    val llmRetry = snapshot.llmRetry
    val toolUsage = snapshot.toolUsage

    // 展开动画补锚（终端尾窗 busy 翻转的弹簧收敛期再补一次贴尾）
    LaunchedEffect(terminal?.busy, terminal?.collapsed) {
        val term = terminal
        if (term != null && !term.collapsed) {
            delay(EXPAND_SETTLE_MS)
            if (anchor.shouldFollow()) anchor.snapToLast()
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        // ═══ #243 大屏阅读列：可用宽超过分档门槛时限宽条目内容（720dp 居中）═══
        // 复用胶囊时间轴同款分档（timelineReadingCap + TimelineReadingColumn，
        // 两风格同一阅读度量）；LazyColumn 自身保持满宽（玻璃采样源与
        // 回底 FAB 覆盖域不缩水），窄屏零包裹零变化。
        val itemCapWidth = timelineReadingCap(maxWidth)
        // ═══ 空态占位（与胶囊时间轴同判据：只看渲染素材）═══
        if (segments.isEmpty() && terminal == null && !completeActive) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Chat,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.outline,
                    modifier = Modifier.size(28.dp)
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.code_stream_empty_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .imeDismissOnTap(imeDismisser)
                .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier),
            contentPadding = PaddingValues(bottom = 8.dp + bottomInset)
        ) {
            segments.forEach { segment ->
                when (segment) {
                    is RikkaSegment.Single -> {
                        // #864：条目 lambda 只捕获实例稳定的 entry 与提升后的
                        // llmRetry——entry 只在该条目被 replaceEntry 替换时换实例，
                        // 其余条目（含末条目增长拍）=== 命中、整体跳过。
                        val entry = segment.entry
                        item(key = entry.id) {
                            TimelineReadingColumn(itemCapWidth) {
                                RikkaStreamCard(
                                    entry = entry,
                                    onToolClick = onToolClick,
                                    llmRetry = llmRetry,
                                    onRetryRun = onRetryRun
                                )
                            }
                        }
                    }

                    is RikkaSegment.ToolBlock -> {
                        // 同上：捕获 calls（分段实例稳定时同实例）而非 segment。
                        val calls = segment.calls
                        item(key = segment.blockKey) {
                            TimelineReadingColumn(itemCapWidth) {
                                RikkaToolBlock(
                                    calls = calls,
                                    onToolClick = onToolClick
                                )
                            }
                        }
                    }
                }
            }
            // ═══ 内联终端胶囊：时间轴末条（与胶囊时间轴同款接线）═══
            terminal?.let { term ->
                item(key = KEY_RIKKA_TERMINAL_INLINE) {
                    TimelineReadingColumn(itemCapWidth) {
                        CodeTerminalPanel(
                            content = term.content,
                            activeCommand = term.activeCommand,
                            busy = term.busy,
                            exitCode = term.exitCode,
                            collapsed = term.collapsed,
                            onToggleCollapse = onToggleTerminalCollapse
                        )
                    }
                }
            }
            // ═══ 完整档生成中：加载进度卡（本轮过程的唯一可见占位）═══
            if (completeActive) {
                item(key = KEY_RIKKA_COMPLETE_GENERATING) {
                    TimelineReadingColumn(itemCapWidth) {
                        CompleteModeGeneratingCard(
                            toolUsage = toolUsage,
                            llmRetry = llmRetry
                        )
                    }
                }
            }
            // 1dp 尾哨兵：贴它即贴底（与胶囊时间轴同款锚定约定）
            item(key = "rikka-tail-sentinel") {
                Spacer(modifier = Modifier.height(1.dp))
            }
        }

        AnimatedVisibility(
            visible = showFab && snapshot.entries.isNotEmpty(),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            SmallFloatingActionButton(
                onClick = { scope.launch { anchor.animateToLast() } },
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.padding(bottom = 8.dp + bottomInset)
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.code_stream_fab_bottom),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

// ═══ 分段逻辑（纯函数）═══

/** Rikka 渲染分段：单条 / 工具聚合块（连续胶囊跨族连片，≥1 即成块）。 */
internal sealed interface RikkaSegment {
    data class Single(val entry: StreamEntry) : RikkaSegment

    /** 连续工具胶囊聚合段（跨族不拆段——聊天形态把整段过程收进一块）。 */
    data class ToolBlock(val blockKey: String, val calls: List<StreamToolCall>) : RikkaSegment
}

/**
 * 连续 [StreamEntry.ToolCapsuleEntry]（跨族）聚合为 [RikkaSegment.ToolBlock]；
 * 其余条目逐条渲染。验证轮次卡（VerifyCycleEntry）在 session 侧已把轮内
 * 胶囊折叠替换，天然是 Single 段——展开态由卡片自持。
 */
internal fun rikkaSegments(entries: List<StreamEntry>): List<RikkaSegment> {
    val out = mutableListOf<RikkaSegment>()
    val buffer = mutableListOf<StreamEntry.ToolCapsuleEntry>()

    fun flush() {
        if (buffer.isNotEmpty()) {
            out += RikkaSegment.ToolBlock(
                blockKey = "rikka-block-${buffer.first().id}",
                calls = buffer.map { it.call }
            )
            buffer.clear()
        }
    }

    entries.forEach { entry ->
        if (entry is StreamEntry.ToolCapsuleEntry) {
            // 用户规格 2026-11:WAITING(未开始运行)不出胶囊,与默认皮肤
            // groupConsecutive 同口径——开始运行才入场,左下动效球承担
            // 「任务进行中」信号(PR#921)。
            if (entry.call.status == ToolCallStatus.WAITING) return@forEach
            buffer += entry
        } else {
            flush()
            out += RikkaSegment.Single(entry)
        }
    }
    flush()
    return out
}

/** 内联终端胶囊的稳定 item key。 */
private const val KEY_RIKKA_TERMINAL_INLINE = "rikka-terminal-inline"

/** 完整档加载进度卡的稳定 item key。 */
private const val KEY_RIKKA_COMPLETE_GENERATING = "rikka-complete-generating"

/** 展开弹簧收敛时长（补锚延时；与胶囊时间轴同值）。 */
private const val EXPAND_SETTLE_MS = 350L

// ═══ 派生结构实例稳定（Issue #864）═══

/** 上一稳定实例持有者（普通字段写不经快照系统，零重组副作用）。 */
private class StableListRef<T>(var value: List<T>? = null)

/**
 * 结构等价复用：内容未变时返回上一 List 实例（=== 命中 → 下游
 * remember(visibleEntries) 与 LazyColumn 条目 lambda 的强跳过不失效），
 * 内容真变才换新实例。单遍 O(n) 结构比较（数据类 equals），比「全列表
 * 条目 lambda 重执行」便宜几个数量级。
 *
 * 形态上等价于 remember(raw) 的结构键语义，但强跳过模式下不稳定类型的
 * remember 键按身份比较——本助手显式补上「身份翻新但内容等价」时的
 * 实例复用，两种键比较口径下行为一致。
 */
@Composable
private fun <T> rememberStableList(raw: List<T>): List<T> {
    val ref = remember { StableListRef<T>() }
    return remember(raw) {
        val prev = ref.value
        if (prev != null && prev == raw) prev else raw.also { ref.value = it }
    }
}
