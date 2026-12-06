package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentEvent
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * # Engine Narrative Sink —— 内核模型叙述的宿主出口
 *
 * Mcode 内核的模型调用以 `plan_delta` 为唯一行动通道；模型的**正文**与**思考**
 * 分片不参与内核状态机，但用户要在时间轴上看到它们。网关（[EngineModelGateway]）
 * 在消费模型流时把分片交给本出口，运行器在处理内核事件的间隙排空并映射成
 * [AgentEvent.ResponseChunk] / [AgentEvent.ThinkingChunk]。
 *
 * 非 suspend：网关的流可能被内核在子协程里收集，宿主的事件 `emit` 只能发生在
 * 运行器自己的收集协程——所以这里是「入队」，发事件由运行器统一做（顺序：
 * 某步的叙述分片恒在该步的内核事件之前排空，时序与模型产出一致）。
 */
fun interface EngineNarrativeSink {
    /** @param thinking true = 思考分片；false = 正文分片。 */
    fun onDelta(thinking: Boolean, delta: String)
}

/** 线程安全的叙述队列：网关入队，运行器排空。 */
class EngineNarrativeQueue : EngineNarrativeSink {
    private val queue = ConcurrentLinkedQueue<Pair<Boolean, String>>()

    override fun onDelta(thinking: Boolean, delta: String) {
        if (delta.isNotEmpty()) queue += thinking to delta
    }

    /** 取出当前已入队的全部分片（保持入队序）。 */
    fun drain(): List<Pair<Boolean, String>> {
        val out = mutableListOf<Pair<Boolean, String>>()
        while (true) {
            val head = queue.poll() ?: break
            out += head
        }
        return out
    }
}

/**
 * # Kernel Narrative Presenter —— 叙述分片 → UI 事件的开合状态机
 *
 * 与 UI 会话（CodeStreamSession）的收口语义严格对齐，避免「重复气泡 / 重复
 * 思考卡」：
 * - 正文分片 → [AgentEvent.ResponseChunk]（UI 会自动收口流式思考卡）；
 * - 思考分片 → [AgentEvent.ThinkingChunk]；
 * - 内核发出工具调用（[AgentEvent.ToolCallStart]）→ UI 收口当前气泡与思考卡，
 *   本状态机同步清空 pending（此后不再为其补发 Complete）；
 * - 运行收尾：仍有 pending 思考 → [AgentEvent.ThinkingComplete]；仍有 pending
 *   正文 → [AgentEvent.ResponseComplete]；
 * - 全程只有思考没有正文 → 推理兜底为回答（与 ReAct 循环的 reasoning-only
 *   兜底同语义）：思考卡收口后，同文以正文气泡呈现。
 *
 * 纯状态机（无 IO），可单测。
 */
class KernelNarrativePresenter {
    private val pendingText = StringBuilder()
    private val pendingThinking = StringBuilder()
    private val totalText = StringBuilder()
    private val totalThinking = StringBuilder()

    /** 叙述分片 → 应发射的事件（null = 空分片，跳过）。 */
    fun onDelta(thinking: Boolean, delta: String): AgentEvent? {
        if (delta.isEmpty()) return null
        return if (thinking) {
            pendingThinking.append(delta)
            totalThinking.append(delta)
            AgentEvent.ThinkingChunk(delta)
        } else {
            // 正文流出 = 思考阶段已过（UI 会话在 ResponseChunk 上收口思考卡）
            pendingThinking.setLength(0)
            pendingText.append(delta)
            totalText.append(delta)
            AgentEvent.ResponseChunk(delta)
        }
    }

    /** 内核事件即将透传：工具开跑 → UI 收口当前气泡与思考卡，本机同步清空。 */
    fun onToolStart() {
        pendingText.setLength(0)
        pendingThinking.setLength(0)
    }

    /** 运行收尾应补发的事件（顺序即发射序）。 */
    fun closeOut(): List<AgentEvent> {
        val out = mutableListOf<AgentEvent>()
        val text = pendingText.toString()
        val thinking = pendingThinking.toString()
        if (thinking.isNotBlank()) out += AgentEvent.ThinkingComplete(thinking)
        if (text.isNotBlank()) {
            out += AgentEvent.ResponseComplete(text)
        } else if (thinking.isNotBlank() && totalText.isBlank()) {
            // reasoning-only 兜底：末段思考就是回答（与 ReAct 循环同语义）
            out += AgentEvent.ResponseChunk(thinking)
            out += AgentEvent.ResponseComplete(thinking)
        }
        pendingText.setLength(0)
        pendingThinking.setLength(0)
        return out
    }

    /** 诊断：累计正文 / 思考字符数。 */
    fun totals(): Pair<Int, Int> = totalText.length to totalThinking.length
}
