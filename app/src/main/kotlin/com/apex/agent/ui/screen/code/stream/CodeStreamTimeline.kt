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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.apex.agent.R
import com.apex.agent.core.code.stream.CodeStreamSnapshot
import com.apex.agent.core.code.stream.StreamEntry
import com.apex.agent.core.code.stream.StreamEntryGroup
import com.apex.agent.core.code.stream.StreamToolCall
import com.apex.agent.core.code.stream.ToolCallStatus
import com.apex.agent.core.code.stream.ToolKind
import com.apex.agent.ui.component.imeDismissOnTap
import com.apex.agent.ui.component.rememberImeDismisser
import com.apex.agent.ui.screen.code.CodeOutputMode
import com.apex.agent.ui.screen.code.completeModeVisibleEntries
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * # Code Stream Timeline — 胶囊时间轴主列表
 *
 * ## 渲染单元（同族聚合防刷屏）
 *
 * 快照 entries 先经 [groupConsecutive] 分段：**同族连续**胶囊 ≥2 个的
 * 一段 → 折叠为「聚合胶囊」（折叠态只显最新 + ×N，展开态平铺全部、
 * 头行可收起；活跃胶囊流式期间自动展开，[GroupExpandable] 生命周期）；
 * 其余逐条渲染。
 *
 * ## 内联终端胶囊（2026-10 用户反馈）
 *
 * 终端尾窗不再悬浮于输入栏上方遮挡流水内容 —— 改为时间轴末尾的**内联
 * 条目**（[terminal]）：命令运行时随输出增长被锚定逻辑跟随（贴尾），
 * 完成后折叠成头行胶囊留在流内，与思考/工具胶囊同一套流水生命周期。
 *
 * ## 双锚定之一（时间轴侧）
 *
 * [rememberStreamAnchor]：流式即时跟随 + 阅读模式保护 + 收尾动画；
 * 底部 FAB（不在底部时出现）一键回底。
 *
 * ## 输出展示档（v1.5 双档：[CodeOutputMode]）
 *
 * [renderMode] = COMPLETE 且生成中：本轮运行的过程条目（思考/胶囊/
 * 终端尾窗/结论）全部静默——可见切片只保留到最后一条用户输入，末尾
 * 以 [CompleteModeGeneratingCard]（加载进度卡）占位；run 收束后
 * 切片解除，完整时间轴一次性渲染并由锚定收尾动画滚动一次到底
 * （规格书：「完成后渲染完整内容 + 完成后滚动一次」）。STREAMING 档
 * 零变化（既有实时渲染；Rikka 风格时间轴见 RikkaStreamTimeline）。
 *
 * ## v5 玻璃接线
 *
 * - [backdrop]：时间轴 = 玻璃采样源（悬浮输入栏 GlassCard 的 backdrop
 *   来源；null = 不接线，独立预览场景用）；
 * - [bottomInset]：底部悬浮栈（输入栏等）高度 —— 列表
 *   contentPadding 与 FAB 底部偏移同步补偿，最后一条不被遮挡。
 */
@Composable
internal fun CodeStreamTimeline(
    snapshot: CodeStreamSnapshot,
    isStreaming: Boolean,
    onToolClick: (StreamToolCall) -> Unit,
    bottomInset: Dp = 0.dp,
    backdrop: LayerBackdrop? = null,
    // 玻璃幕帘（GlassModalVeil）：提问卡挂起时由调用方传入 blur 修饰 ——
    // 根 Box 接收，LazyColumn 的 layerBackdrop 采样源保持原样不失真。
    modifier: Modifier = Modifier,
    // ═══ 内联终端胶囊（跟随流水式输出；null = 无活跃/历史终端会话）═══
    terminal: TerminalPanelState? = null,
    onToggleTerminalCollapse: () -> Unit = {},
    // ═══ 输出展示档（v1.5）：COMPLETE + 生成中 = 过程条目静默 + 加载卡；
    // 由 CodeScreen 从会话快照 conversationSkin.active.renderMode 传入═══
    renderMode: CodeOutputMode = CodeOutputMode.STREAMING,
    // ═══ 失败结尾「继续完成」（用户规格 2026-11）：ErrorCard 尾部的播放入口，
    // 重放本任务输入；null = 不渲染动作行 ═══
    onRetryRun: (() -> Unit)? = null
) {
    val listState = rememberLazyListState()
    // ═══ 完整档切片：生成中只留用户输入及更早的终态内容，本轮过程条目
    // 静默（切片是纯派生视图——session 侧数据不变，切换不丢任何条目）═══
    val completeActive = isStreaming && renderMode == CodeOutputMode.COMPLETE
    // SPE-07 P1-4：完整档切片缓存 —— remember 键用 (entries.size, completeActive)：
    // 流式文本分片走 replaceEntry 原位合并（size 不变）→ 不再每拍全量重扫切片；
    // beginRun 追加 UserEntry / 新条目（size 变化）自动失效重算。流式档恒
    // 直读快照（零切片零缓存——remember 键含快照实例会退化为每拍重算）。
    val visibleEntries = if (completeActive) {
        remember(snapshot.entries.size, completeActive) { completeModeVisibleEntries(snapshot.entries) }
    } else {
        snapshot.entries
    }
    // 完整档聚合（聚合抽屉）：收束后的连续工具胶囊段折叠为聚合卡
    //（技能 / MCP / 内置三分类摘要 + 可展开明细）；生成中同款适用——历史轮
    // 的胶囊段也收进抽屉，时间轴只剩结论与抽屉。流式档零变化（平铺 + 同族
    // 折叠的既有行为）。
    val aggregateTools = renderMode == CodeOutputMode.COMPLETE
    val grouped = remember(visibleEntries, aggregateTools) { groupConsecutive(visibleEntries, aggregateTools) }
    // 终端输出计入锚定素材：尾窗在末条目内增长也要触发贴尾跟随
    // （完整档生成中 terminal 恒为 null——调用方 CodeScreen 同档门控）
    val terminalLength = terminal?.content?.length ?: 0
    val contentLength = remember(visibleEntries, terminalLength) {
        visibleEntries.sumOf { entryContentLength(it) } + terminalLength
    }
    val anchor = rememberStreamAnchor(
        listState = listState,
        // 终端胶囊的结构位（无=0 / 静默=1 / 运行中=2）并入结构 key ——
        // 尾窗出现/开跑（展开）时视同结构变化触发跟随，收束折叠不追问。
        // ×3 展开编码保证 (entries.size, 结构位) 二元组无碰撞。
        // 完整档收束瞬间切片解除 → 可见条目数跳变 → 锚定收尾动画滚一次到底
        itemCountKey = visibleEntries.size * 3 + terminalStructureKey(terminal),
        contentTickKey = anchorFollowTick(contentLength),
        isStreaming = isStreaming
    )
    val scope = rememberCoroutineScope()
    // 点时间轴空白/非交互区域收起输入法（与 Agent 聊天屏同款 IME 纪律，
    // 2026-10 用户反馈三连修；见 ImeDismiss.kt）。
    val imeDismisser = rememberImeDismisser()
    // FAB 可见性只依赖可追踪的 derived state（阅读模式锁存 + 贴底派生）：
    // 流式跟随期间的「内容增长 → snap 落定」瞬态不再闪 FAB（20261031
    // 滚动锚重构：旧判据 !isAtBottom 在每个 25ms 攒批拍之间都会瞬时翻
    // 假）；entries 判空放到组合处——原实现把首次组合时的空 snapshot
    // 闭包进 derivedStateOf，普通属性读取不被追踪 → FAB 永远不出现（P0）
    val showFab by remember { derivedStateOf { anchor.isDetachedFromBottom } }

    // ═══ 展开动画补锚（内联终端胶囊）═══
    // busy 翻转触发的结构 snap 落在 AnimatedVisibility 高度动画早期 ——
    // maxScroll 随动画逐步增长，单次 snap 会落在半途，展开态尾窗下半截
    // 可能悬在视口外直到下个内容档位。延时补一次贴尾（覆盖弹簧收敛）；
    // 阅读模式守卫照常生效（用户上翻过则不追）。
    LaunchedEffect(terminal?.busy, terminal?.collapsed) {
        val term = terminal
        if (term != null && !term.collapsed) {
            delay(EXPAND_SETTLE_MS)
            if (anchor.shouldFollow()) anchor.snapToLast()
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        // ═══ #243 大屏阅读列：可用宽超过分档门槛时限宽条目内容（720dp 居中）═══
        // LazyColumn 自身保持满宽 —— 玻璃采样源（layerBackdrop）与回底 FAB
        // 的覆盖域不缩水；窄屏零包裹，视觉 100% 不变。
        val itemCapWidth = timelineReadingCap(maxWidth)
        // ═══ 空态占位（2026-10 用户实测反馈）：新会话/清空后时间轴此前是
        // 纯空白大区（重度玻璃采样失败的机型上甚至呈纯黑）—— 给一个诚实
        // 的引导位：图标 + 一句话 + 历史入口方向，空工作区不再「无响应」。
        // 判据只看渲染素材（entries + 终端尾窗），流式标志不参与 —— 用户
        // 消息入列即占位消失，无闪烁窗口。
        // 完整档生成中切片可能短暂为空（首帧快照未推）——占位不闪现，
        // 由末尾的加载进度卡接住视觉。
        if (grouped.isEmpty() && terminal == null && !completeActive) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 32.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Terminal,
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
                // 点时间轴空白收起输入法（在采样源接线之前 = 覆盖全域；
                // 卡片/链接等可点击子项与滚动手势不会误触）。
                .imeDismissOnTap(imeDismisser)
                .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier),
            // v5：底部悬浮栈（输入栏/选择器行等）动态补偿 —— 最后一条不被遮挡
            // v6 紧凑化：12 → 8dp（悬浮栈自身已瘦身）
            contentPadding = PaddingValues(bottom = 8.dp + bottomInset)
        ) {
            grouped.forEach { segment ->
                when (segment) {
                    is Segment.Single ->
                        item(key = segment.entry.id) {
                            TimelineReadingColumn(itemCapWidth) {
                                StreamCard(
                                    entry = segment.entry,
                                    onToolClick = onToolClick,
                                    llmRetry = snapshot.llmRetry,
                                    onRetryRun = onRetryRun
                                )
                            }
                        }

                    is Segment.Group -> {
                        item(key = segment.groupKey) {
                            TimelineReadingColumn(itemCapWidth) {
                                GroupExpandable(
                                    calls = segment.calls,
                                    onToolClick = onToolClick
                                )
                            }
                        }
                    }

                    is Segment.ToolAggregate -> {
                        item(key = segment.groupKey) {
                            TimelineReadingColumn(itemCapWidth) {
                                ToolAggregateCard(
                                    calls = segment.calls,
                                    onToolClick = onToolClick
                                )
                            }
                        }
                    }
                }
            }
            // ═══ 内联终端胶囊：时间轴末条（尾哨兵之前）═══
            // 跟随流水式输出执行（用户反馈「不要悬浮在输入框上」）：尾窗
            // 作为普通列表条目参与布局 —— 运行时随输出增长贴尾，完成后
            // 折叠成胶囊留在流内；不遮任何卡片，不再吃悬浮栈高度。
            // backdrop 不接线：时间轴自身就是玻璃采样源，内联条目不自采样
            // （与 AssistantBubble/ThinkingCard 的 GlassCard Frosted 档同规）。
            terminal?.let { term ->
                item(key = KEY_TERMINAL_INLINE) {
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
            // 置于尾哨兵之前（贴近列表末尾，与未来出现的完整内容同位）；
            // 计数取快照实时值——静默不等于黑箱，推进感由真实工具计数提供。
            if (completeActive) {
                item(key = KEY_COMPLETE_GENERATING) {
                    TimelineReadingColumn(itemCapWidth) {
                        CompleteModeGeneratingCard(
                            toolUsage = snapshot.toolUsage,
                            llmRetry = snapshot.llmRetry
                        )
                    }
                }
            }
            // 尾哨兵：snapToLast 锚到末条顶部而非尾部——长气泡流式时新内容
            // 在视口外不可见；1dp 哨兵恒为末条，贴它即贴底（P1）
            item(key = "stream-tail-sentinel") {
                Spacer(modifier = Modifier.height(1.dp))
            }
        }

        AnimatedVisibility(
            visible = showFab && snapshot.entries.isNotEmpty(),
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            // v6 紧凑化：ExtendedFAB(56dp+文字) → SmallFAB(40dp 纯图标) ——
            // 回底是时间轴高频小操作，缩小视觉质量但不减可达性（CD 保留语义）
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

/** 分组行 + 展开态（remember 自持）+ 流水式生命周期。 */
@Composable
private fun GroupExpandable(
    calls: List<StreamToolCall>,
    onToolClick: (StreamToolCall) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    // 手动干预守护：用户点过展开/收起后，本轮流式周期内不再自动翻转
    //（与终端面板/思考卡同款语义——自动展开永远给新内容让位给用户意愿）
    var manual by remember { mutableStateOf(false) }
    // 活跃胶囊（参数生成中/执行中）出现 → 自动展开（写入过程可见：折叠态
    // 只显最新摘要，会遮住实时代码窗）；全部收束且未手动干预 → 自动收回
    // 成聚合胶囊。新流式周期开始时重置手动态（下一轮自动展开照常生效）。
    val hasLive = calls.any { it.isLive }
    LaunchedEffect(hasLive) {
        if (hasLive) {
            manual = false
            expanded = true
        } else if (!manual) {
            expanded = false
        }
    }
    CodeCapsuleGroupRow(
        calls = calls,
        expanded = expanded,
        onToggle = {
            expanded = !expanded
            manual = true
        },
        onClick = onToolClick
    )
}

/** 内联终端胶囊的稳定 item key。 */
private const val KEY_TERMINAL_INLINE = "stream-terminal-inline"

/** 完整档加载进度卡的稳定 item key。 */
private const val KEY_COMPLETE_GENERATING = "stream-complete-generating"

/** 展开弹簧收敛时长（补锚延时）： AnimatedVisibility 默认 spring ≈ 300ms。 */
private const val EXPAND_SETTLE_MS = 350L

/**
 * 内联终端胶囊状态 —— 由 CodeScreen 从 CodeStreamSnapshot 装配，
 * 经 [CodeStreamTimeline] 的 `terminal` 参数在时间轴末尾渲染。
 * null = 无活跃且无历史终端输出（不渲染条目）。
 */
internal data class TerminalPanelState(
    val content: String,
    val activeCommand: String?,
    val busy: Boolean,
    val exitCode: Int?,
    val collapsed: Boolean
)

/**
 * 终端胶囊结构位（并入锚定 itemCountKey）：无 = 0 / 静默 = 1 / 运行中 = 2。
 * 出现与开跑（展开）都算结构变化 → 触发一次贴尾跟随。
 *
 * internal：Rikka 风格时间轴（RikkaStreamTimeline）同款锚定复用。
 */
internal fun terminalStructureKey(terminal: TerminalPanelState?): Int = when {
    terminal == null -> 0
    terminal.busy -> 2
    else -> 1
}

// ═══ 分段逻辑（纯函数）═══

/** 渲染分段：单条 / 同族连续胶囊组 / 完整档跨族聚合段。 */
internal sealed interface Segment {
    data class Single(val entry: StreamEntry) : Segment
    data class Group(val groupKey: String, val kind: ToolKind, val calls: List<StreamToolCall>) : Segment

    /** 完整档聚合段：跨族连续胶囊 ≥2 收进一张聚合卡（ToolAggregateCard）。 */
    data class ToolAggregate(val groupKey: String, val calls: List<StreamToolCall>) : Segment
}

/**
 * 同族**连续**胶囊聚合：仅当相邻且同 [ToolKind] 的胶囊数超过阈值时
 * 成组（分组键 = 族名 + 首胶囊 id，保稳定）。
 *
 * [aggregateTools]（完整档）：跨族连片不拆段——连续胶囊 ≥2 即收进
 * [Segment.ToolAggregate]（族信息降级为聚合卡展开态的分组摘要）；
 * 单颗胶囊不包卡（已是极简形态）。
 */
internal fun groupConsecutive(
    entries: List<StreamEntry>,
    aggregateTools: Boolean = false
): List<Segment> {
    val out = mutableListOf<Segment>()
    var bufferKind: ToolKind? = null
    val buffer = mutableListOf<StreamEntry.ToolCapsuleEntry>()

    fun flush() {
        val kind = bufferKind
        when {
            aggregateTools && buffer.size > AGGREGATE_THRESHOLD -> out += Segment.ToolAggregate(
                groupKey = "agg-${buffer.first().id}",
                calls = buffer.map { it.call }
            )
            kind != null && buffer.size > StreamEntryGroup.GROUP_THRESHOLD -> out += Segment.Group(
                groupKey = "group-${kind.toString().lowercase()}-${buffer.first().id}",
                kind = kind,
                calls = buffer.map { it.call }
            )
            else -> buffer.forEach { out += Segment.Single(it) }
        }
        buffer.clear()
        bufferKind = null
    }

    entries.forEach { entry ->
        if (entry is StreamEntry.ToolCapsuleEntry) {
            // 用户规格 2026-11(PR#921 动效球入驻后):工具未开始运行
            // (WAITING)不出胶囊——「任务进行中」信号由输入栏左下动效球
            // 承担,胶囊开始运行才入场;被中止而停留在 WAITING 的调用不回放。
            if (entry.call.status == ToolCallStatus.WAITING) return@forEach
            // 聚合模式跨族连片（族切换不拆段）；流式模式按族分段（同族 ≥2
            // 折叠为聚合胶囊行——防刷屏且最新命令可见的既有语义）。
            if (!aggregateTools && bufferKind != null && bufferKind != entry.call.kind) flush()
            bufferKind = entry.call.kind
            buffer += entry
        } else {
            flush()
            out += Segment.Single(entry)
        }
    }
    flush()
    return out
}

/** 完整档聚合阈值：连续胶囊数 > 此值（即 ≥2）才包聚合卡。 */
private const val AGGREGATE_THRESHOLD = 1

/** 条目内容长度（节流档位 key 的素材；Rikka 时间轴同款锚定复用）。 */
internal fun entryContentLength(entry: StreamEntry): Int = when (entry) {
    is StreamEntry.UserEntry -> entry.text.length
    is StreamEntry.AssistantEntry -> entry.text.length
    is StreamEntry.ThinkingEntry -> entry.text.length
    // 实时代码窗随分片增长：预览长度计入锚定素材，代码流入时贴尾跟随
    is StreamEntry.ToolCapsuleEntry -> entry.call.logTail.length +
        (entry.call.streamingPreview?.let {
            (it.writeContent?.length ?: 0) + (it.editOld?.length ?: 0) + (it.editNew?.length ?: 0)
        } ?: 0) + 40
    is StreamEntry.VerifyCycleEntry -> entry.calls.size * 40
    is StreamEntry.StatusEntry -> entry.text.length
    is StreamEntry.SystemEntry -> entry.text.length
    is StreamEntry.ErrorEntry -> entry.message.length
    is StreamEntry.StopEntry -> entry.reason.length
    is StreamEntry.FileChipsEntry -> entry.files.size * 20
    is StreamEntry.GitOpEntry -> 120
    is StreamEntry.RunStatsEntry -> 160
}

internal fun anchorFollowTick(contentLength: Int): Int = contentLength / 50

// ═══ #243 大屏适配：时间轴阅读列分档（胶囊 + Rikka 两风格共用）═══

/** #243 分档门槛：时间轴可用宽超过此值才启用阅读列限宽（避开 720~840dp 档的窄边距）。 */
internal val TIMELINE_WIDE_TIER_DP = 840.dp

/** #243 阅读度量：宽屏时间轴条目内容列的宽度上限（配合外层居中取位）。 */
internal val TIMELINE_READING_MAX_DP = 720.dp

/** 可用宽到阅读列上限的映射：超过分档门槛给上限值，否则 null（零约束）。 */
internal fun timelineReadingCap(maxWidth: Dp): Dp? =
    if (maxWidth > TIMELINE_WIDE_TIER_DP) TIMELINE_READING_MAX_DP else null

/**
 * 时间轴条目阅读列：宽屏给条目内容包一层宽度上限 + 居中（外层满宽取位、
 * 内层限宽）；capWidth 为 null（窄屏）时零包裹，视觉 100% 不变。
 * LazyColumn 自身保持满宽 —— 玻璃采样源（layerBackdrop）与回底 FAB
 * 的覆盖域不受影响。
 */
@Composable
internal fun TimelineReadingColumn(
    capWidth: Dp?,
    content: @Composable () -> Unit
) {
    if (capWidth == null) {
        content()
    } else {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = capWidth)) { content() }
        }
    }
}
