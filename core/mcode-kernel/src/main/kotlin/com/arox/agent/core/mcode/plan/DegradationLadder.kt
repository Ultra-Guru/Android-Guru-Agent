package com.arox.agent.core.mcode.plan

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.contract.PlanDelta
import kotlinx.serialization.Serializable

/** 四级降级阶梯（N-03：级数固定，不可由模型自选）。 */
@Serializable
enum class DegradeLevel {
    /** 正常：完整装配 + 完整 PlanDelta。 */
    L0_NORMAL,

    /** 只保留核心工具的装配（缩小 selected），仍要求完整 PlanDelta。 */
    L1_CORE_ONLY,

    /** 最小 PlanDelta：不派发任何候选动作，动作降级为 ask_user_clarify / read_only 探针。 */
    L2_MINIMAL_DELTA,

    /** 终止：Verdict = INCOMPLETE。 */
    L3_TERMINATE,
}

/**
 * 降级阶梯（卷02 A2-10）—— 有界的自环处置，状态机本身不做 I/O、不调模型。
 *
 * 四级阶梯（每级都是内核决策，永不来自模型选择）：
 * 1. L1 / L2 校验失败 → 有界重采样 ≤ 1 次（N-02，[canResample] / [consumeResample]），
 *    把结构化错误（path / validator / message）回传模型，调用 purpose = REPAIR；
 * 2. 重采样后仍失败 → 降一级到 L2_MINIMAL_DELTA：[minimalPlanDelta] 产出最小 PlanDelta 并发 InvalidOutput 事件；
 * 3. 字段名无法映射（profile 里没有对应路径）→ 不派发，回 Align 请求澄清；
 *    绝不换成近名工具再试、绝不放宽 schema、绝不自行提权；
 * 4. 连续两次降级（[consecutiveDegradations] ≥ 2）→ Verdict = INCOMPLETE；到 L3_TERMINATE 即 [shouldTerminate]。
 *
 * 成功即复位（A2-10）：[onValid] 把级别、连续降级计数、本次调用已用重采样全部归零。
 * 非线程安全：由内核循环单线程驱动。
 */
class DegradationLadder(private val constants: RkConstants = RkConstants.DEFAULT) {

    var level: DegradeLevel = DegradeLevel.L0_NORMAL
        private set

    /** 自上次成功以来连续降级次数；≥ 2 即 Verdict = INCOMPLETE（阶梯第 4 条）。 */
    var consecutiveDegradations: Int = 0
        private set

    /** 本次模型调用已用掉的重采样次数；循环在新一次调用开始时可自行置零。 */
    var resamplesUsedThisCall: Int = 0

    /** N-02：本次调用还能否重采样（默认上限 1，常量表 require 恒为 1）。 */
    fun canResample(): Boolean = resamplesUsedThisCall < constants.resampleMaxPerCall

    /** 消耗一次重采样额度；无额度返回 false（调用方必须走降级而不是再问模型）。 */
    fun consumeResample(): Boolean {
        if (!canResample()) return false
        resamplesUsedThisCall += 1
        return true
    }

    /** 成功即复位（A2-10）：回 L0_NORMAL，连续降级与本次调用重采样计数归零。 */
    fun onValid(): DegradeLevel {
        level = DegradeLevel.L0_NORMAL
        consecutiveDegradations = 0
        resamplesUsedThisCall = 0
        return level
    }

    /** 校验失败且重采样额度用尽：只升一级，到 L3_TERMINATE 后保持；返回新级别。 */
    fun onInvalid(): DegradeLevel {
        level = when (level) {
            DegradeLevel.L0_NORMAL -> DegradeLevel.L1_CORE_ONLY
            DegradeLevel.L1_CORE_ONLY -> DegradeLevel.L2_MINIMAL_DELTA
            DegradeLevel.L2_MINIMAL_DELTA, DegradeLevel.L3_TERMINATE -> DegradeLevel.L3_TERMINATE
        }
        consecutiveDegradations += 1
        return level
    }

    /** 最小 PlanDelta：只保留意图 / 目标 / 子目标，剥离全部候选动作并清掉 consent_required。 */
    fun minimalPlanDelta(delta: PlanDelta): PlanDelta =
        delta.copy(candidateActions = emptyList(), consentRequired = false)

    fun shouldTerminate(): Boolean = level == DegradeLevel.L3_TERMINATE

    /** 阶梯第 4 条：连续两次降级 → INCOMPLETE。 */
    fun incompleteVerdictDue(): Boolean = consecutiveDegradations >= 2
}
