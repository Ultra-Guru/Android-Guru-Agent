package com.arox.agent.core.engine

import com.arox.agent.core.engine.plan.PlanExecutionDigest
import com.arox.agent.core.engine.plan.PlanGraph
import com.arox.agent.core.engine.plan.awaitPlanConfirmationDecision
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.runtime.LlmRequestContext

/**
 * PLAN 模式执行流（自 [ApexAgentEngine] 迁出 —— God-file 预算拆分，同包扩展 +
 * internal 成员直调，与 EngineAskUserFlow / EngineToolExecution 同一模式）。
 *
 * 流程：Think → 生成计划（流式）→ 解析 → 等待确认 → 锁定执行 → 反思。
 * 引用的引擎成员（config/runtime/tagged/addMessage/trackUsageSilently/
 * isRunning/executeBuildLoop/conversationHistory）均为 internal，模块内可见。
 */
internal suspend fun ApexAgentEngine.executePlanMode(
    input: String,
    emit: suspend (AgentEvent) -> Unit
): Int {
    // Phase 1: think + generate plan (streamed as ThinkingChunk).规划期只读显式化（#169）：planningPhase=true 注入「仅产出计划 JSON、
    // 不执行任何工具/写操作」约束段；本阶段本就不携带 tools。
    emit(AgentEvent.ThinkingStart(0, config.thinkingLevel))

    val planResponseBuilder = StringBuilder()
    val planReasoningBuilder = StringBuilder()

    // B1：不再显式传 temperature —— 哨兵（-1）回退到 Profile 值，设置页/小大脑菜单改参数对下一次请求真实生效。
    runtime.chatStream(
        context = tagged(LlmRequestContext.reasoning("plan_generation")),
        messages = listOf(LlmMessage.System(buildSystemPrompt(planningPhase = true))) +
            LlmMessage.User(EnginePrompts.buildPlanPrompt(input, toolRegistry.getAllTools()))
    ).collect { chunk ->
        chunk.content?.let {
            planResponseBuilder.append(it)
            emit(AgentEvent.ThinkingChunk(it))
        }
        chunk.reasoningContent?.takeIf { it.isNotEmpty() }?.let {
            planReasoningBuilder.append(it)
            emit(AgentEvent.ThinkingChunk(it))
        }
        // 真实用量：规划期请求只进会话累计，不发射 UsageUpdated（其 prompt是计划提示词而非会话上下文，发射会污染上下文圆环分子）。
        trackUsageSilently(chunk.usage)
    }

    // reasoning-only 兜底（EngineReasoningFallback 同族）：思考型模型把计划整体写进 reasoning_content、正文恒空 → 旧实现退化为单步 fallback 计划。
    val planResponse = reasoningOnlyPlanText("计划流", planResponseBuilder.toString(), planReasoningBuilder.toString())
        ?: planResponseBuilder.toString()
    emit(AgentEvent.ThinkingComplete(planResponse))

    // Phase 2: parse plan
    val plan = EngineResponseParsers.parseExecutionPlan(planResponse, input)
    emit(AgentEvent.PlanGenerated(plan))

    // Phase 3: await user confirmation（#169：Boolean → PlanDecision，可携带步骤勾选 enabledSteps 与重排 order，见 plan/PlanConfirmationRequest）。
    // #340：注册先行——emit 必须发生在 deferred 注册之后，否则 submit 在注册前到达（tap 快速消费使 emit 立即返回）→ complete 落空 → 引擎挂满
    // 5 分钟。改走 beforeWait 回调（注册 → emit → 等待）。
    val decision = awaitPlanConfirmationDecision(
        beforeWait = { emit(AgentEvent.PlanAwaitingConfirmation(plan)) }
    )
    if (!decision.confirmed) {
        emit(AgentEvent.Aborted)
        return 0
    }

    // Phase 3.5 (#169)：应用用户勾选/重排 + dependsOn 拓扑排序 → 锁定计划。locked 为局部 val，执行期间不可变（“计划锁定”语义）；锁定播报经addMessage 写入历史（自动持久化 ConversationMemory），后续每轮 LLM
    // 请求都能看到这份不可变契约。
    val locked = PlanGraph.lock(plan, decision.enabledSteps, decision.order)
    addMessage(LlmMessage.System(locked.lockMessage))
    emit(AgentEvent.PlanConfirmed(locked.plan))

    // Phase 4: execute each step in locked order.
    // Each step is a single iteration of the Build loop with a step-scoped user message.
    var iterations = 0
    // #828（#962）：步骤结果采集 —— Phase 5 反思的 ground truth（旧反思请求不含任何执行结果，模型被要求汇报交付物却只能凭计划文本编造）。
    val stepOutcomes = mutableListOf<String>()
    // #828（#960）：逐步骤收集执行记录切片（步骤 User 消息落盘后取起点），Phase 5反思经 PlanExecutionDigest 蒸煮成有界摘要 —— 反思有真实产出可依据。
    val stepRecordLines = mutableListOf<String>()
    for ((index, step) in locked.plan.steps.withIndex()) {
        if (!isRunning) {
            stepOutcomes += EnginePrompts.renderStepOutcome(index, step.description, null, null, true)
            continue
        }
        emit(AgentEvent.StepStart(index, step.description))

        addMessage(LlmMessage.User(EnginePrompts.buildStepExecutionPrompt(locked.plan, step, index)))
        val stepHistoryStart = conversationHistory.size

        var stepFinalText: String? = null
        var stepError: String? = null
        val stepIters = executeBuildLoop { event ->
            if (event is AgentEvent.ResponseComplete) stepFinalText = event.fullText
            if (event is AgentEvent.Error) stepError = event.message
            emit(event)
        }
        iterations += stepIters
        stepOutcomes += EnginePrompts.renderStepOutcome(index, step.description, stepFinalText, stepError, false)
        stepRecordLines += PlanExecutionDigest.stepRecords(
            index + 1, conversationHistory.drop(stepHistoryStart)
        )
    }

    // Phase 5: reflection（只读总结，同样生效 planningPhase 约束）#828：反思请求携带 Phase 4 执行记录摘要（总量 8KB 封顶）—— 旧版
    // 只发 System + User(goal/步骤描述)，模型被迫凭空编造交付结果。
    val executionDigest = PlanExecutionDigest.boundedDigest(stepRecordLines)
    val reflectionBuilder = StringBuilder()
    val reflectionReasoningBuilder = StringBuilder()
    runtime.chatStream(
        context = tagged(LlmRequestContext.primary("plan_reflection")),
        messages = listOf(LlmMessage.System(buildSystemPrompt(planningPhase = true))) +
            LlmMessage.User(
                EnginePrompts.buildReflectionPrompt(
                    locked.plan, executionDigest, stepOutcomes
                )
            )
    ).collect { chunk ->
        chunk.content?.let {
            reflectionBuilder.append(it)
            emit(AgentEvent.ResponseChunk(it))
        }
        chunk.reasoningContent?.takeIf { it.isNotEmpty() }?.let { reflectionReasoningBuilder.append(it) }
        // 同规划期：反思流不是会话上下文请求，静默记账不发射。
        trackUsageSilently(chunk.usage)
    }
    val reflectionContent = reflectionBuilder.toString()
    // reasoning-only 反思兜底：先补 chunk 再 complete（无 chunk 就没有气泡）。
    val reflectionText = reasoningOnlyPlanText("反思流", reflectionContent, reflectionReasoningBuilder.toString()) ?: reflectionContent
    if (reflectionText != reflectionContent) emit(AgentEvent.ResponseChunk(reflectionText))
    emit(AgentEvent.ResponseComplete(reflectionText))

    return iterations
}
