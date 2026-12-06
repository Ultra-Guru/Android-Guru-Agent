package com.arox.agent.core.code.stream

/**
 * # Thinking Meta Tracker — 思考条目的态势元数据归约（思考链路完善 2026-12）
 *
 * ## 问题
 *
 * 引擎每轮都发 [AgentEvent.IterationStart] 与 [AgentEvent.ThinkingStart]
 * （轮次 + 生效档位），旧会话对两者一律 `Unit` —— 思考条目只认首个
 * `ThinkingChunk`，建成后除正文外一无所知：Rikka 秒表只能在组合期自行
 * 起表（`rememberSaveable` 兜滚动重建，但进程恢复 / 检查点回放后归零），
 * 极简文字式的「思考了 N 秒 · 第 N 轮」更是无数据可依。
 *
 * ## 做法
 *
 * 把轮次 / 档位 / 起表时刻作为**挂起态势**记在这里：首个思考分片建条目时
 * 一并落位，收束（ThinkingComplete 或任何防御性收口）时定格时长。
 *
 * 时序契约：
 * - `IterationStart(N)` → `ThinkingStart(N, level)` → `ThinkingChunk…` →
 *   `ThinkingComplete`，四者同轮相邻；轮次开始即清挂起态势——上一轮
 *   「声明了思考却没吐推理」的起表时刻不会泄漏进下一轮（否则降级提示
 *   类 notice 分片会被记成跨越整轮 LLM 调用的超长思考）。
 * - 非思考档位（NONE）没有 ThinkingStart：分片到达时以当前时刻起表。
 *
 * 纯状态机、无 IO；[clock] 可注入（测试确定性）。与 [CodeStreamSession]
 * 同线程串行调用，无需加锁。
 */
internal class ThinkingMetaTracker(
    private val clock: () -> Long = System::currentTimeMillis
) {

    /** 当前 ReAct 轮次（IterationStart 落位；0 = 尚无轮次事件）。 */
    private var iteration = 0

    /** 本轮 ThinkingStart 声明的生效档位名（null = 本轮未声明）。 */
    private var pendingLevel: String? = null

    /** 本轮 ThinkingStart 的起表时刻（0 = 本轮未声明）。 */
    private var pendingStartedAt = 0L

    /** 新一轮开始：清挂起态势（上一轮的声明不跨轮）。 */
    fun onIterationStart(iteration: Int) {
        this.iteration = iteration
        pendingLevel = null
        pendingStartedAt = 0L
    }

    /** 本轮声明思考：记档位并起表（迭代号以事件为准，容忍缺失的 IterationStart）。 */
    fun onThinkingStart(iteration: Int, level: String) {
        this.iteration = iteration
        pendingLevel = level
        pendingStartedAt = clock()
    }

    /** 首个思考分片建条目：挂起态势落位并消费（同轮第二个思考段不再复用起表时刻）。 */
    fun newEntry(id: String, text: String): StreamEntry.ThinkingEntry {
        val startedAt = if (pendingStartedAt > 0L) pendingStartedAt else clock()
        pendingStartedAt = 0L
        return StreamEntry.ThinkingEntry(
            id = id,
            text = text,
            isStreaming = true,
            iteration = iteration,
            level = pendingLevel,
            startedAt = startedAt,
            durationMs = 0L
        )
    }

    /**
     * 收束定格时长：以条目自身 startedAt 计（不依赖挂起态势——防御性收口
     * 可能发生在任何后续事件上）。已有时长 / 未起表 / 时钟回拨 → 原样返回。
     */
    fun finalize(entry: StreamEntry.ThinkingEntry): StreamEntry.ThinkingEntry {
        if (entry.startedAt <= 0L || entry.durationMs > 0L) return entry
        val elapsed = clock() - entry.startedAt
        return if (elapsed <= 0L) entry else entry.copy(durationMs = elapsed)
    }
}
