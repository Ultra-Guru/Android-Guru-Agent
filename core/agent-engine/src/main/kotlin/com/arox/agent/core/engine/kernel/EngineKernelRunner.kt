package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentEvent
import com.arox.agent.core.engine.ApexAgentEngine
import com.arox.agent.core.engine.UserInput
import com.arox.agent.core.engine.awaitUserInput
import com.arox.agent.core.engine.plan.PLAN_CONFIRMATION_TIMEOUT_MS
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.ToolCall
import com.arox.agent.core.mcode.journal.ExecutorIdentity
import com.arox.agent.core.mcode.loop.ClarificationAnswer
import com.arox.agent.core.mcode.loop.KernelControl
import com.arox.agent.core.mcode.loop.KernelEvent
import com.arox.agent.core.mcode.loop.SgcKernel
import com.arox.agent.core.mcode.verdict.Verdict

/**
 * ═══ Mcode 内核运行器（Spec 2.2 修订 §6.3；`AgentConfig.kernelLoopEnabled` 的执行体）═══
 *
 * 开启开关时 [ApexAgentEngine.execute] 分流到这里：`EngineKernelHost.newRun()` 装配端口 →
 * `SgcKernel.run` → `KernelEventMapper` 翻译回既有 [AgentEvent] 流 —— UI / ViewModel / 记忆
 * 侧零改动（ADR-60：内核发事件、产品做解释）。旧 ReAct 循环不受任何影响（K8 迁移开关纪律）。
 *
 * 三个桥：
 * 1. **澄清**：内核 `ClarificationRequested` → 复用引擎的 `awaitUserInput`（#340 注册先行 +
 *    5 分钟超时 + abort 收口一并继承）；`beforeWait` 里发映射后的 `UserInputRequired`（注册之后
 *    才 emit，窗口结构性消除）。答案回填 `KernelControl.submitClarification`；超时 / 取消 →
 *    `skipped`（模型不会把沉默读成默许）。内核澄清超时比 UI 输入超时长一档，宿主永远先收场。
 * 2. **取消**：`ApexAgentEngine.abort()` 触发 `KernelControl.cancel`（N-09：至多再跑 1 个原子
 *    动作），内核以 `Cancelled` 事件优雅收尾（映射 `Aborted`），finally 的 `Complete` 照常。
 * 3. **历史**：run 结束把内核转写（助手回合 + 回执）追加进 `conversationHistory` —— 记忆沉淀、
 *    压缩门、下一轮上下文（经 systemContext 的会话前情）全部照旧工作；先前历史以文本前情形式
 *    进内核提示词（`additionalSystemContext` 等价注入点，R8）。
 * 4. **叙述**（2026-12 思考逻辑重构）：模型的正文 / 思考分片经 [EngineNarrativeQueue] 交给
 *    [KernelNarrativePresenter]，映射成 `ResponseChunk` / `ThinkingChunk` 并在收尾补发
 *    `ResponseComplete` / `ThinkingComplete` —— 内核路径此前只有工具步骤没有回答气泡
 *    （#820 的「chunk 流必有 Complete」契约在内核路径同样成立）。
 */
internal suspend fun ApexAgentEngine.executeKernelLoop(
    input: UserInput,
    emit: suspend (AgentEvent) -> Unit,
): Int {
    val narrative = EngineNarrativeQueue()
    val presenter = KernelNarrativePresenter()
    val host = EngineKernelHost(
        config = config,
        registry = toolRegistry,
        executor = toolExecutor,
        runtime = runtime,
        identity = RUNNER_EXECUTOR_IDENTITY,
        activation = toolActivation,
        environment = environmentInfoProvider,
        privilege = privilegeInfoProvider,
        connected = connectedServicesProvider,
        goalVerifier = goalCoordinator?.verifier,
        clarificationTimeoutMs = PLAN_CONFIRMATION_TIMEOUT_MS + CLARIFICATION_GRACE_MS,
        narrative = narrative,
    )
    val bundle = host.newRun()
    val control = KernelControl()
    val mapper = KernelEventMapper()
    activeKernelControl = control
    var steps = 0
    var transcriptAppended = false
    // ── 叙述呈现：网关入队的正文 / 思考分片在每个内核事件之前排空（时序 = 模型产出）──
    suspend fun flushNarrative() {
        narrative.drain().forEach { (thinking, delta) ->
            presenter.onDelta(thinking, delta)?.let { emit(it) }
        }
    }
    suspend fun emitMapped(event: KernelEvent) {
        flushNarrative()
        val mapped = mapper.map(event)
        if (mapped.any { it is AgentEvent.ToolCallStart }) presenter.onToolStart()
        mapped.forEach { emit(it) }
    }
    try {
        val request = bundle.request(
            query = input.text,
            systemContext = buildKernelSystemContext(),
        )
        SgcKernel(bundle.ports, bundle.settings).run(request, control).collect { event ->
            when (event) {
                is KernelEvent.ClarificationRequested -> {
                    flushNarrative()
                    answerClarification(event, control, mapper, emit)
                }
                is KernelEvent.Failed -> {
                    anyActionFailed = true
                    emitMapped(event)
                }
                is KernelEvent.Completed -> {
                    flushNarrative()
                    steps = event.result.budgetUsage.steps
                    if (event.result.terminalVerdict.verdict == Verdict.FAILED) anyActionFailed = true
                    // mapper 会把 Completed 映成又一条 Complete —— 丢弃：execute 的 finally
                    // 统一收口（每回合恰一条 Complete），终态本身已由 VerdictReady 呈现。
                    // 收尾补发：仍挂着的思考卡 / 回答气泡各一条 Complete（chunk 流必有 Complete）。
                    val closed = presenter.closeOut()
                    closed.forEach { emit(it) }
                    // 转写先落历史（工具回合在前），再按 ReAct 同款语义补最终回答：
                    // 末段没有悬着的正文 → 收尾报告调用（见 EngineKernelClosingReport）。
                    appendKernelTranscriptToHistory(bundle.scope)
                    transcriptAppended = true
                    if (closed.none { it is AgentEvent.ResponseComplete }) {
                        emitKernelClosingReport(input.text, bundle.scope, event.result.terminalVerdict, emit)
                    }
                }
                is KernelEvent.ObservationReceived -> {
                    if (!event.observation.ok) anyActionFailed = true
                    emitMapped(event)
                }
                else -> emitMapped(event)
            }
        }
    } finally {
        activeKernelControl = null
        if (!transcriptAppended) appendKernelTranscriptToHistory(bundle.scope)
    }
    return steps
}

/** 澄清回合：注册先行（awaitUserInput 内部）→ emit 映射事件 → 等答案 → 回填内核。 */
private suspend fun ApexAgentEngine.answerClarification(
    event: KernelEvent.ClarificationRequested,
    control: KernelControl,
    mapper: KernelEventMapper,
    emit: suspend (AgentEvent) -> Unit,
) {
    val answer = awaitUserInput(
        onExpired = { emit(AgentEvent.UserInputExpired) },
        beforeWait = { mapper.map(event).forEach { emit(it) } },
    )
    val text = answer?.trim().orEmpty()
    val option = event.options.firstOrNull { it.equals(text, ignoreCase = true) }
    control.submitClarification(
        ClarificationAnswer(
            requestId = event.requestId,
            text = text.takeIf { it.isNotEmpty() && option == null },
            option = option,
            skipped = text.isEmpty(),
        ),
    )
}

/**
 * 会话前情 + 宿主附加上下文 → 内核 systemContext（R8 等价注入点）。
 * 先前历史（含旧路径轮次与既往内核轮次）渲染成有界文本；本轮用户输入除外
 * （内核网关以 `scope.query` 单独成一条 User 消息，不重复）。
 */
private fun ApexAgentEngine.buildKernelSystemContext(): String = buildString {
    config.additionalSystemContext.takeIf { it.isNotBlank() }?.let {
        append(it.trim()).append("\n\n")
    }
    val prior = synchronized(historyLock) { conversationHistory.toList().dropLast(1) }
    if (prior.isNotEmpty()) {
        append("## Conversation so far (earlier turns, most recent last)\n")
        prior.takeLast(PREAMBLE_TURNS).joinToString("\n") { message ->
            val role = when (message) {
                is LlmMessage.System -> "system"
                is LlmMessage.User -> "user"
                is LlmMessage.Assistant -> "assistant"
                is LlmMessage.ToolResult -> "tool"
            }
            val body = when (message) {
                is LlmMessage.User -> message.content
                is LlmMessage.Assistant -> message.content.ifBlank { "(tool calls)" }
                is LlmMessage.ToolResult -> message.content
                is LlmMessage.System -> message.content
            }.replace('\n', ' ').trim()
            "$role: ${body.take(PREAMBLE_TURN_BUDGET)}"
        }.also { append(it) }
    }
}

/** 内核转写 → 引擎历史（记忆沉淀 / 压缩 / 下一轮前情的同一数据源）。 */
private fun ApexAgentEngine.appendKernelTranscriptToHistory(scope: KernelRunScope) {
    for (turn in scope.transcript()) {
        if (turn.content.isBlank() && turn.toolCalls.isEmpty()) continue
        val engineCalls = turn.toolCalls.mapIndexed { i, call ->
            ToolCall(
                id = call.id?.takeIf { it.isNotBlank() } ?: "${turn.callId}-$i",
                name = call.name,
                arguments = call.arguments.toString(),
                index = call.index,
            )
        }
        addMessage(LlmMessage.Assistant(turn.content, engineCalls))
        engineCalls.forEachIndexed { i, call ->
            val observation = turn.observations.getOrNull(i)
            addMessage(
                LlmMessage.ToolResult(
                    toolCallId = call.id,
                    content = observation?.let { obs ->
                        if (obs.ok) obs.excerpt.ifBlank { "ok" } else "failed (${obs.errorKind ?: "unknown"}): ${obs.excerpt}"
                    } ?: "not executed",
                ),
            )
        }
    }
}

/** 运行器身份（无 journal 时仅作设置携带；协议版本与装配端口常量一致）。 */
private val RUNNER_EXECUTOR_IDENTITY = ExecutorIdentity(
    versionCode = 1,
    sha256 = "apex-agent-engine",
    slotGeneration = 0,
    protocolVersion = EngineAssemblyRefresher.DEFAULT_PROTOCOL_VERSION,
    capabilitySnapshotVersion = EngineAssemblyRefresher.UNMANAGED_SNAPSHOT_VERSION,
)

private const val CLARIFICATION_GRACE_MS: Long = 30_000L
private const val PREAMBLE_TURNS: Int = 12
private const val PREAMBLE_TURN_BUDGET: Int = 400
