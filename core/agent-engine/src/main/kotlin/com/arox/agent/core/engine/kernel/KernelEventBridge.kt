package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentEvent
import com.arox.agent.core.engine.ExecutionPlan
import com.arox.agent.core.engine.InputType
import com.arox.agent.core.engine.PlanStep
import com.arox.agent.core.engine.RiskLevel
import com.arox.agent.core.engine.ToolCallOrigin
import com.arox.agent.core.mcode.loop.KernelEvent

/**
 * 内核事件 → 既有 UI 事件流的桥接（ADR-60：内核发事件、产品做解释；R8：接入方向 engine → kernel）。
 *
 * `:core:mcode-kernel` 只发结构化事件，不内置文案与 UI；现有 Chat / CodeStream 只认 [AgentEvent]。
 * 本桥把内核事件翻译成既有 UI 能渲染的最小集合，**不改变任何契约字段**：
 * - `Grounded` → `ThinkingChunk`（结构化接地摘要，不含任何档位名）；
 * - `PlanAccepted` → `PlanGenerated`（候选动作映射为 PlanStep）；
 * - `ActionsEmitted` → 每条动作一个 `ToolCallStart`（callId = receipt_id，G12 幂等可追踪）；
 * - `ObservationReceived` → `ToolCallComplete`（按 receipt_id 回填工具名与参数；errorKind = 执行器 final_reason_code 名）；
 * - `ClarificationRequested` → `UserInputRequired(CHOICE | CONFIRMATION)`；
 * - `Completed` → `Complete`；`Cancelled` → `Aborted`；`Failed` → `Error`。
 * 一个内核事件可以映射成零个、一个或多个 AgentEvent；顺序与内核发出顺序一致。
 * 每个 run 一个实例（按 receipt_id 记住动作，回执到达时回填）。
 */
class KernelEventMapper(
    private val renderGrounding: GroundingRenderer = DefaultGrounding,
) {
    /** 可选的接地摘要渲染器（宿主可按语言替换；默认中文结构化模板，不含档位词）。 */
    fun interface GroundingRenderer {
        fun render(beliefAssertions: Int, unmet: Int, drift: String): String
    }

    private val toolByReceipt = HashMap<String, Pair<String, String>>()

    fun map(event: KernelEvent): List<AgentEvent> = when (event) {
        is KernelEvent.Trace -> emptyList()
        is KernelEvent.AssemblyRefreshed -> listOf(AgentEvent.ThinkingChunk("装配已刷新：${event.plan.assemblyId}（${event.plan.selected.size} 项能力）"))
        is KernelEvent.Grounded -> listOf(
            AgentEvent.ThinkingChunk(renderGrounding.render(event.belief.assertions.size, event.delta.unmet.size, event.delta.driftSignal.name)),
        )
        is KernelEvent.ModelCalled -> event.record.runUsage.inputTokens?.let { input ->
            val output = event.record.runUsage.outputTokens ?: 0
            listOf(AgentEvent.UsageUpdated(input, output, input + output, event.record.runUsage.cacheTokens ?: 0))
        } ?: emptyList()
        is KernelEvent.PlanAccepted -> listOf(AgentEvent.PlanGenerated(KernelEventBridge.toExecutionPlan(event.delta)))
        is KernelEvent.PlanRejected -> listOf(
            AgentEvent.ThinkingChunk(
                "计划增量未通过校验（${event.decision.layer?.name ?: "-"} / ${event.decision.decision}）：" +
                    event.decision.errors.joinToString("; ") { it.code },
            ),
        )
        is KernelEvent.ActionsEmitted -> event.batch.actions.map { action ->
            val arguments = action.args.toString()
            toolByReceipt[action.receiptId] = action.tool to arguments
            AgentEvent.ToolCallStart(
                callId = action.receiptId,
                toolName = action.tool,
                arguments = arguments,
                origin = if (action.namespace.startsWith("mcp.")) ToolCallOrigin.MCP else ToolCallOrigin.BUILTIN,
                originLabel = action.namespace.takeIf { it.startsWith("mcp.") },
            )
        }
        is KernelEvent.ObservationReceived -> {
            val (tool, args) = toolByReceipt[event.observation.receiptId] ?: ("" to "")
            listOf(
                AgentEvent.ToolCallComplete(
                    callId = event.observation.receiptId,
                    toolName = tool,
                    arguments = args,
                    output = event.observation.stderrExcerpt ?: if (event.observation.ok) "ok" else "failed",
                    fullOutput = "",
                    success = event.observation.ok,
                    durationMs = event.observation.durationMs,
                    exitCode = event.observation.exitCode,
                    errorKind = event.observation.finalReasonCode.name,
                ),
            )
        }
        is KernelEvent.ClarificationRequested -> listOf(
            AgentEvent.UserInputRequired(
                prompt = event.prompt,
                type = if (event.options.size >= 2) InputType.CHOICE else InputType.CONFIRMATION,
            ),
        )
        is KernelEvent.ClarificationAnswered,
        is KernelEvent.BudgetUpdated,
        is KernelEvent.LifecycleChanged,
        -> emptyList()
        is KernelEvent.VerdictReady -> listOf(AgentEvent.ThinkingChunk("终态判定：${event.verdict.verdict}（${event.verdict.reasonCode}）"))
        is KernelEvent.Completed -> listOf(
            AgentEvent.Complete(
                summary = "${event.result.terminalVerdict.verdict} / ${event.result.terminalVerdict.reasonCode}",
                totalIterations = event.result.budgetUsage.steps,
                totalToolCalls = event.result.sideEffectsCommitted,
                totalDurationMs = event.result.budgetUsage.wallMs,
            ),
        )
        is KernelEvent.Cancelled -> listOf(AgentEvent.Aborted)
        is KernelEvent.Failed -> listOf(AgentEvent.Error(event.cause.message ?: event.cause.javaClass.simpleName, recoverable = false))
    }

    object DefaultGrounding : GroundingRenderer {
        override fun render(beliefAssertions: Int, unmet: Int, drift: String): String =
            if (drift == "none") "已接地：$beliefAssertions 条状态断言，$unmet 条目标未满足"
            else "已接地：$beliefAssertions 条状态断言，$unmet 条目标未满足，漂移信号 $drift"
    }
}

/** PlanDelta → ExecutionPlan（无状态部分）。 */
object KernelEventBridge {

    /** 候选动作一一映射为 PlanStep；风险按是否需要同意粗分。 */
    fun toExecutionPlan(delta: com.arox.agent.core.mcode.contract.PlanDelta): ExecutionPlan {
        val steps = delta.candidateActions.mapIndexed { index, action ->
            PlanStep(
                index = index,
                description = "${delta.intent} → ${action.toolId}",
                toolName = action.toolId,
                estimatedArgs = action.args.toString(),
                dependsOn = emptyList(),
            )
        }
        val risk = when {
            delta.candidateActions.any { it.consentRequired } -> RiskLevel.HIGH
            delta.candidateActions.isEmpty() -> RiskLevel.LOW
            else -> RiskLevel.MEDIUM
        }
        return ExecutionPlan(
            goal = delta.target ?: delta.intent,
            steps = steps,
            estimatedToolCalls = steps.size,
            riskLevel = risk,
            reasoning = delta.subgoals.joinToString("; ") { it.assertion },
        )
    }
}
