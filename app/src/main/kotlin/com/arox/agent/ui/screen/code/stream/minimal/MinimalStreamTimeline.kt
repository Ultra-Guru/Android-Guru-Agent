package com.arox.agent.ui.screen.code.stream.minimal

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.arox.agent.R
import com.arox.agent.core.code.stream.CodeStreamSnapshot
import com.arox.agent.core.code.stream.StreamEntry
import com.arox.agent.ui.component.imeDismissOnTap
import com.arox.agent.ui.component.rememberImeDismisser
import com.arox.agent.ui.screen.code.CodeOutputMode
import com.arox.agent.ui.screen.code.completeModeVisibleEntries
import com.arox.agent.ui.screen.code.stream.CompleteModeGeneratingCard
import com.arox.agent.ui.screen.code.stream.anchorFollowTick
import com.arox.agent.ui.screen.code.stream.entryContentLength
import com.arox.agent.ui.screen.code.stream.rememberStreamAnchor
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * # Minimal Stream Timeline — 极简文字式流水输出
 *
 * CodeOutputStyle.MINIMAL 档的渲染主体。与胶囊时间轴 / Rikka 时间轴共享
 * 同一份 [CodeStreamSnapshot] 数据通道、滚动锚定（[rememberStreamAnchor]）
 * 与输出方式档语义（COMPLETE 生成中过程静默 + [CompleteModeGeneratingCard]
 * 占位）——只差**呈现语言**：
 *
 * - **一步一行文字**：每次工具调用是一行「动词 + 对象」——
 *   「调用命令中 · ./gradlew test」「读取 · LoginViewModel.kt」；思考是一行
 *   「思考中 · 4.2s」；结论是直铺的 Markdown。没有卡片、没有胶囊容器。
 * - **点击文字行内展开**：任何一行都可点，详情（diff / 日志 / 推理全文）
 *   就地展开——弹簧高度 + 淡入、行尾箭头旋转、下方条目随位移动画顺滑
 *   让位（`Modifier.animateItem`），不弹层、不跳转。
 * - **流水生命周期**：命令执行期间行内日志自动展开跟随、完成自动折叠；
 *   写入/编辑的实时代码窗同理；思考行默认收起，点开即见实时推理。
 *
 * 终端尾窗不作为独立末条（其它两档是时间轴末尾的内联终端胶囊）——它就
 * 长在对应命令行的展开区里（`snapshot.terminalContent`），时序与归属
 * 一目了然。
 */
@Composable
internal fun MinimalStreamTimeline(
    snapshot: CodeStreamSnapshot,
    isStreaming: Boolean,
    bottomInset: Dp = 0.dp,
    backdrop: LayerBackdrop? = null,
    modifier: Modifier = Modifier,
    renderMode: CodeOutputMode = CodeOutputMode.STREAMING,
    // 失败结尾「继续完成」（与其它两档同款入口；null = 不渲染动作）
    onRetryRun: (() -> Unit)? = null
) {
    val listState = rememberLazyListState()
    // 完整档切片：生成中只留用户输入及更早的终态内容（切片是纯派生视图，
    // session 数据不变；缓存键同款——流式分片 size 不变不重算）。
    val completeActive = isStreaming && renderMode == CodeOutputMode.COMPLETE
    val visibleEntries = if (completeActive) {
        remember(snapshot.entries.size, completeActive) { completeModeVisibleEntries(snapshot.entries) }
    } else {
        snapshot.entries
    }
    // 命令行实时日志计入锚定素材：尾窗在行内增长同样触发贴尾跟随。
    val terminalLength = snapshot.terminalContent.length
    val contentLength = remember(visibleEntries, terminalLength) {
        visibleEntries.sumOf { entryContentLength(it) } + terminalLength
    }
    val anchor = rememberStreamAnchor(
        listState = listState,
        itemCountKey = visibleEntries.size * 3 + terminalStructureKey(snapshot),
        contentTickKey = anchorFollowTick(contentLength),
        isStreaming = isStreaming
    )
    val scope = rememberCoroutineScope()
    val imeDismisser = rememberImeDismisser()
    val showFab by remember { derivedStateOf { anchor.isDetachedFromBottom } }

    // 行内展开/收起后的补锚：高度弹簧收敛（≈350ms）后内容底边才落定，
    // 跟随态下再贴一次底——展开的最后一条不会半截悬在视口外。
    var structureTick by remember { mutableIntStateOf(0) }
    // 回调实例跨重组稳定：行组件的参数不变即可被跳过（流式风暴下无关行零重组）
    val onStructureChange: () -> Unit = remember { { structureTick++ } }
    LaunchedEffect(structureTick) {
        if (structureTick == 0) return@LaunchedEffect
        delay(EXPAND_SETTLE_MS)
        if (anchor.shouldFollow()) anchor.snapToLast()
    }

    // 首个响应到来前的等待位：仅在「末条是空的正文占位、且其上方没有任何
    // 在飞的步骤行（思考/工具）」时显示——思考行/工具行本身就是活动信号。
    val lastEntry = visibleEntries.lastOrNull()
    val showWaiting = !completeActive && isStreaming &&
        lastEntry is StreamEntry.AssistantEntry && lastEntry.text.isBlank() &&
        visibleEntries.none { it.isLiveStep() }

    Box(modifier = modifier.fillMaxSize()) {
        if (visibleEntries.isEmpty() && !completeActive) {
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
            visibleEntries.forEach { entry ->
                item(key = entry.id) {
                    Box(modifier = Modifier.animateItem()) {
                        MinimalEntry(
                            entry = entry,
                            showWaiting = showWaiting,
                            activeTerminalCallId = snapshot.activeTerminalCallId,
                            terminalContent = snapshot.terminalContent,
                            llmRetry = snapshot.llmRetry,
                            onRetryRun = onRetryRun,
                            onStructureChange = onStructureChange
                        )
                    }
                }
            }
            if (completeActive) {
                item(key = KEY_COMPLETE_GENERATING) {
                    Box(modifier = Modifier.animateItem()) {
                        CompleteModeGeneratingCard(
                            toolUsage = snapshot.toolUsage,
                            llmRetry = snapshot.llmRetry
                        )
                    }
                }
            }
            // 1dp 尾哨兵：贴它即贴底（与其它两档同款锚定约定）
            item(key = KEY_TAIL_SENTINEL) {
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

/**
 * 终端结构位（并入锚定 itemCountKey，与 TerminalPanelState 版同编码）：
 * 无 = 0 / 有尾窗 = 1 / 命令运行中 = 2。命令开跑视同结构变化 → 跟随一次。
 */
private fun terminalStructureKey(snapshot: CodeStreamSnapshot): Int = when {
    snapshot.activeTerminalCallId == null && snapshot.terminalContent.isBlank() -> 0
    snapshot.terminalBusy -> 2
    else -> 1
}

/** 在飞的步骤行：流式思考 / 参数生成中 / 执行中的工具。 */
private fun StreamEntry.isLiveStep(): Boolean = when (this) {
    is StreamEntry.ThinkingEntry -> isStreaming
    is StreamEntry.ToolCapsuleEntry -> call.isLive
    else -> false
}

private const val KEY_COMPLETE_GENERATING = "minimal-complete-generating"
private const val KEY_TAIL_SENTINEL = "minimal-tail-sentinel"

/** 展开/收起弹簧收敛时长（补锚延时；与其它两档同值）。 */
private const val EXPAND_SETTLE_MS = 350L
