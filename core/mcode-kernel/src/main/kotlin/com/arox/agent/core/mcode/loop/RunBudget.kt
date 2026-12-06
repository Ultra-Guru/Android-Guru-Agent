package com.arox.agent.core.mcode.loop

import com.arox.agent.core.mcode.contract.RunBudgetUsage
import com.arox.agent.core.mcode.verdict.RunBudgetSpec

/**
 * RunBudget（卷02 §10 / ADR-43）—— 四类连续计数量：步数 / provider 调用数 / 上下文条目 / 墙钟。
 *
 * 没有档位、没有运行时切换；只用于终止与降级，不折钱、不累计成对外账户、不进效率轴报告（S-16）。
 * 它只依赖本地可确定的量，与 provider usage 解耦（usage 缺失不影响预算）。
 * [reflectionUsed] 是 run 级计数器（S-21）：续跑不重置、重放不回退。
 */
class RunBudget(
    val spec: RunBudgetSpec,
    private val clock: () -> Long,
) {
    var steps: Int = 0
        private set
    var providerCalls: Int = 0
        private set
    var contextItems: Int = 0
        private set
    private val startedAt: Long = clock()
    private var elapsedMs: Long = 0
    var reflectionUsed: Boolean = false
        private set

    /** 降级阶梯（卷02 §10.4，确定性，不可由模型自选）：DELIBERATE → 已验证程序 → 剪枝上下文 → 检查点等用户 → INCOMPLETE。 */
    enum class Exhaustion { NONE, STEPS, PROVIDER_CALLS, CONTEXT, WALL_MS }

    fun consumeStep(durationMs: Long, toolCount: Int, contextItemCount: Int) {
        steps += 1
        elapsedMs += maxOf(0, durationMs)
        contextItems = contextItemCount
    }

    fun consumeProviderCall(): Boolean {
        if (providerCalls >= spec.maxProviderCalls) return false
        providerCalls += 1
        return true
    }

    fun markReflectionUsed() {
        reflectionUsed = true
    }

    fun reflectionAvailable(): Boolean = !reflectionUsed

    /** 墙钟：取注入钟的读数与已累计时长的较大者（假钟不前进时仍能按累计时长判定）。 */
    fun wallClockMs(): Long = maxOf(elapsedMs, clock() - startedAt)

    fun stepsLeft(): Int = (spec.maxSteps - steps).coerceAtLeast(0)

    fun providerCallsLeft(): Int = (spec.maxProviderCalls - providerCalls).coerceAtLeast(0)

    fun budgetLeft(): Int = minOf(stepsLeft(), providerCallsLeft())

    /** 第一项耗尽的计数器；都没耗尽为 NONE。判定顺序固定：步数 → 调用 → 上下文 → 墙钟。 */
    fun exhausted(): Exhaustion = when {
        steps >= spec.maxSteps -> Exhaustion.STEPS
        providerCalls >= spec.maxProviderCalls -> Exhaustion.PROVIDER_CALLS
        contextItems > spec.maxContextItems -> Exhaustion.CONTEXT
        wallClockMs() >= spec.maxWallMs -> Exhaustion.WALL_MS
        else -> Exhaustion.NONE
    }

    fun usage(): RunBudgetUsage = RunBudgetUsage(
        steps = steps,
        providerCalls = providerCalls,
        contextItems = contextItems,
        wallMs = wallClockMs(),
    )

    /** 从 ResumeBundle 恢复 reflection_used（S-21：不重置）。 */
    fun restoreReflectionUsed(used: Boolean) {
        reflectionUsed = used
    }
}
