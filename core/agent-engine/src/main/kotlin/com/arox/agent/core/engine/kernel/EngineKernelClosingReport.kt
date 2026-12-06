package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentEvent
import com.arox.agent.core.engine.ApexAgentEngine
import com.arox.agent.core.engine.tagged
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.runtime.LlmRequestContext
import com.arox.agent.core.logging.AppLogger
import com.arox.agent.core.logging.LogCategory
import com.arox.agent.core.mcode.verdict.TerminalVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

/**
 * # 内核收尾报告 —— 结构化内核跑完之后，给用户的那段话（2026-12 思考逻辑重构）
 *
 * Mcode 内核以 `plan_delta` 为唯一行动通道：每一步都必须产出动作，运行由验证器
 * 终态收场——**模型从不被要求「写下给用户的最终回答」**。旧接线直接把终态映射成
 * Complete：时间轴上只有工具步骤与「终态判定」，没有回答气泡（内核路径此前
 * 无法作为产品主路径使用的根因之一）。
 *
 * 对齐 ReAct 循环的收尾语义（纯文本轮 = 最终回答）：终态之后宿主补一次**收尾
 * 报告调用**——把本轮转写（叙述 / 工具调用 / 回执摘录）与终态判定交给模型，
 * 流出 `ResponseChunk` 并以 `ResponseComplete` 收口；报告同时写入会话历史
 * （下一轮前情 / 记忆沉淀与旧路径同款）。
 *
 * 失败纪律：报告生成失败绝不改写任务终态（降级为一句确定性文案）；取消原样
 * 重抛；模型空答不建空气泡、不写空历史。
 */
internal suspend fun ApexAgentEngine.emitKernelClosingReport(
    query: String,
    scope: KernelRunScope,
    verdict: TerminalVerdict,
    emit: suspend (AgentEvent) -> Unit,
) {
    val messages = listOf(
        LlmMessage.System(CLOSING_REPORT_SYSTEM),
        LlmMessage.User(
            "$query\n\n<run_transcript>\n${renderKernelTranscript(scope)}\n</run_transcript>\n" +
                "<verdict>${verdict.verdict} / ${verdict.reasonCode}</verdict>"
        ),
    )
    val text = StringBuilder()
    try {
        runtime.chatStream(
            context = tagged(LlmRequestContext.primary("kernel_closing_report")),
            messages = messages,
            tools = emptyList(),
            temperature = -1f,
            maxTokens = -1,
        ).collect { chunk ->
            chunk.content?.takeIf { it.isNotEmpty() }?.let {
                text.append(it)
                emit(AgentEvent.ResponseChunk(it))
            }
            recordAndEmitUsage(chunk.usage, emit)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.instance.warn(
            LogCategory.ENGINE, "ApexAgentEngine",
            "内核收尾报告生成失败（任务终态不受影响）: ${e.message}"
        )
    }
    val answer = text.toString().trim().ifBlank {
        // 模型空答 / 调用失败：确定性兜底，保证用户看到任务结论
        "任务已结束（${verdict.verdict} / ${verdict.reasonCode}）。"
    }
    // 调用成功但流出过半截文本时，以流式累积为准收口；否则整段兜底作为 chunk 流出
    if (text.isBlank()) emit(AgentEvent.ResponseChunk(answer))
    emit(AgentEvent.ResponseComplete(answer))
    addMessage(LlmMessage.Assistant(answer))
}

/** 转写渲染（有界）：每步的叙述 / 工具调用参数 / 回执摘录，总量封顶取尾部。 */
internal fun renderKernelTranscript(scope: KernelRunScope): String = buildString {
    for (turn in scope.transcript()) {
        if (turn.content.isNotBlank()) appendLine("(assistant) ${turn.content.take(NOTE_BUDGET)}")
        turn.toolCalls.forEachIndexed { index, call ->
            appendLine("(tool_call) ${call.name} ${call.arguments.toString().take(ARGS_BUDGET)}")
            val observation = turn.observations.getOrNull(index) ?: return@forEachIndexed
            val body = if (observation.ok) {
                observation.excerpt.ifBlank { "ok" }
            } else {
                "failed (${observation.errorKind ?: "unknown"}): ${observation.excerpt}"
            }
            appendLine("(tool_result) ${body.take(OBSERVATION_BUDGET)}")
        }
    }
}.let { full -> if (full.length > TRANSCRIPT_BUDGET) "…\n" + full.takeLast(TRANSCRIPT_BUDGET) else full.trimEnd() }

private const val NOTE_BUDGET = 600
private const val ARGS_BUDGET = 240
private const val OBSERVATION_BUDGET = 600
private const val TRANSCRIPT_BUDGET = 8_000

/** 收尾报告指令（英文硬约束，面向主模型；与 EnginePrompts 各段同惯例）。 */
internal val CLOSING_REPORT_SYSTEM: String =
    "You are the same agent that just finished the user's task through a structured reasoning kernel. " +
        "Write the FINAL ANSWER for the user now.\n" +
        "- State what was done, the result, and anything the user must do next; be concise and concrete.\n" +
        "- Use the user's language (Chinese for Chinese requests).\n" +
        "- Never invent results that are not in the run transcript or the verdict.\n" +
        "- If the verdict is not SUCCESS, say plainly what blocked you and offer the next step.\n" +
        "- Do not ask for permission to continue and do not describe your reasoning process."
