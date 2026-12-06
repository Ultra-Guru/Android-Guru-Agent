package com.arox.agent.core.code.standard

import com.arox.agent.core.engine.AgentEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * # Kit 思考段收口 —— 标准线事件流的思考链路契约补齐（2026-12）
 *
 * 标准线库（standard-loop）的事件集**没有思考完成事件**：推理分片
 * （`ThinkingChunk`）流出后由宿主自行推断「思考何时结束」。主循环侧的
 * 契约是「[AgentEvent.ThinkingStart] / [AgentEvent.ThinkingChunk] 之后
 * 必须有 [AgentEvent.ThinkingComplete]」（见 agent-engine 的
 * EngineThinkingCompleteContractTest），kit 路径在此对齐：
 *
 * - 凡收到「思考阶段显然已过」的信号（新一轮迭代 / 工具参数分片 / 工具
 *   开跑 / 正文流出 / 回复收尾 / 出错 / 运行收束 / 中止），先把挂起的
 *   思考段以 `ThinkingComplete(累积全文)` 收口，再透传该事件；
 * - 上游自己给了 `ThinkingComplete`（织造 / 信使线有）→ 原样透传并清空
 *   挂起段（不重复收口）；
 * - 流正常收尾时仍挂着思考段（事件集缺 Complete 且无任何收尾信号）→
 *   补发一次；上游异常 / 取消不补发（错误语义原样上浮）。
 *
 * 没有思考分片时输出流与输入**逐事件相同**（非思考会话零影响）。
 */
internal fun Flow<AgentEvent>.closeThinkingSegments(): Flow<AgentEvent> = flow {
    val pending = StringBuilder()
    collect { event ->
        when (event) {
            is AgentEvent.ThinkingChunk -> {
                pending.append(event.text)
                emit(event)
            }
            is AgentEvent.ThinkingComplete -> {
                pending.clear()
                emit(event)
            }
            is AgentEvent.IterationStart,
            is AgentEvent.ToolCallArgsDelta,
            is AgentEvent.ToolCallStart,
            is AgentEvent.ResponseChunk,
            is AgentEvent.ResponseComplete,
            is AgentEvent.Error,
            is AgentEvent.Complete,
            is AgentEvent.Aborted -> {
                if (pending.isNotEmpty()) {
                    emit(AgentEvent.ThinkingComplete(pending.toString()))
                    pending.clear()
                }
                emit(event)
            }
            else -> emit(event)
        }
    }
    // collect 正常返回 = 上游流收尾（异常 / 取消不会走到这里）
    if (pending.isNotEmpty()) {
        emit(AgentEvent.ThinkingComplete(pending.toString()))
    }
}
