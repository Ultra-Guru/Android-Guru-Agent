package com.arox.agent.core.mcode.loop

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.context.CognitiveContext
import com.arox.agent.core.mcode.grounding.GoalDelta
import com.arox.agent.core.mcode.grounding.StateBelief

/**
 * `shouldDeliberate()` 确定性闸门（卷02 §9.2，ADR-42）。
 *
 * 返回值是**推理调用频率**（完整推理 / 展开已验证程序），不是模式、不是档位：
 * 不进 UI、不进日志、不进对外口径、不可由用户运行时切换（K-03）。
 * 任一条件为真即走完整推理；只有「有可展开程序 + 无漂移 + 无低置信断言 + 装配未变 + 笔记齐全 + 非周期校验点」才走快速路径。
 */
class ShouldDeliberate(private val constants: RkConstants = RkConstants.DEFAULT) {

    enum class Cadence { FULL_REASONING, FAST_PATH }

    data class Input(
        val belief: StateBelief,
        val delta: GoalDelta,
        val context: CognitiveContext,
        val budget: RunBudget,
        val stepIndex: Int,
        val assemblyChangedSinceLastStep: Boolean,
        val hasVerifiedProcedure: Boolean,
        val fastPathEnabled: Boolean,
        val requiredNoteKeys: Set<String> = emptySet(),
        val forceFullReasoning: Boolean = false,
    )

    fun decide(input: Input): Cadence {
        val full = !input.budget.reflectionAvailable() ||
            input.delta.driftSignal != com.arox.agent.core.mcode.grounding.DriftSignal.none ||
            input.belief.hasLowConfidenceAssertion() ||
            input.assemblyChangedSinceLastStep ||
            missingRequiredNote(input) ||
            input.stepIndex % constants.deliberateEvery == 0 ||
            !input.hasVerifiedProcedure ||
            !input.fastPathEnabled ||
            input.forceFullReasoning
        return if (full) Cadence.FULL_REASONING else Cadence.FAST_PATH
    }

    private fun missingRequiredNote(input: Input): Boolean =
        input.requiredNoteKeys.isNotEmpty() && input.context.planNotes.entries.none { n -> input.requiredNoteKeys.any { it == n.entryId || n.text.startsWith(it) } }
}
