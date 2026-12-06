package com.arox.agent.core.mcode.verdict

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.grounding.NavigationVerdict
import com.arox.agent.core.mcode.grounding.StateBelief

/**
 * 终态裁决器（卷02 §13.1 判定顺序 + Spec 2.2 修订 A3 三级终态）。
 *
 * 只看程序化证据：StateBelief 断言值、命名验证器回执、导航判定；不看模型自述（公理 G2 / ADR-54）。
 * 五种合法终态见 [Verdict]；INCOMPLETE 不是失败，对应 PAUSED（§13.4）。
 */
class VerdictJudge(private val constants: RkConstants = RkConstants.DEFAULT) {

    /** GoalVerifier 复核结论：`achieved == null` 表示未给出意见；宿主可选提供。 */
    data class GoalVerifierOutcome(val achieved: Boolean?, val reason: String? = null)

    /**
     * 卷02 §13.1 判定顺序（先命中先返回）：
     *
     * 1. 任一 required 断言失败 / 回执缺失，或任一验证器失败 → INCOMPLETE(VALIDATOR_FAILED)；预算已耗尽时归 INCOMPLETE(BUDGET_EXHAUSTED)；
     * 2. 导航门要求到达但 `navigation` 缺失或未到达 → INCOMPLETE(NAVIGATION_NOT_ARRIVED)；预算已耗尽时同样归 BUDGET_EXHAUSTED；
     * 3. 同意被拒 → OUT_OF_SCOPE(CONSENT_DENIED)；动作越出 `aci_allowlist` → OUT_OF_SCOPE(OUT_OF_ALLOWLIST)；
     * 4. 断言歧义 → NEEDS_CLARIFICATION(AMBIGUOUS_ASSERTION)，走 AskUser 桥；
     * 5. 以上全部通过 → SUCCESS(ALL_REQUIRED_ASSERTIONS_PASSED)，level NAMED_VALIDATORS。
     *
     * 规则说明：
     * - `verifier` 为空的 required 断言直接对 `belief.assertionValue(key)` 做 [StateAssertion.evaluate]；带 `verifier` 的断言
     *   以同名验证器回执为准（缺失即失败，§13.1 第 1 步「verifier 回执缺失或失败」）。
     * - [ambiguousKeys] 里对应 required 断言的键视为「无法判定」而非「失败」：不触发第 1 步，落到第 4 步请求澄清；
     *   不在 spec required 断言里的键对终态没有影响，忽略。
     * - OUT_OF_SCOPE / NEEDS_CLARIFICATION 是策略终态，不受预算影响；全部满足即 SUCCESS，预算状态不改变已满足的事实。
     * - [validators] 非空与否都表示「验证器阶段已跑」：judge 产出的 level 恒为 NAMED_VALIDATORS；
     *   KERNEL_SELF 级别的自评由调用方在验证器之前单独构造并经 [adjudicate] 升级。
     * - 预算耗尽且断言 / 验证器 / 导航任一未满足 → INCOMPLETE(BUDGET_EXHAUSTED)：第 1 步的「除非预算耗尽」与第 6 步
     *   「预算耗尽且未满足」合并理解——没有预算时无论是重验证还是重导航都无法继续，先问用户是否续跑。
     */
    fun judge(
        belief: StateBelief,
        spec: TerminalSpec,
        validators: List<ValidatorOutcome>,
        navigation: NavigationVerdict?,
        budgetExhausted: Boolean,
        ambiguousKeys: List<String> = emptyList(),
        consentDenied: Boolean = false,
        attemptedToolOutsideAllowlist: String? = null,
        step: Int = 0,
    ): TerminalVerdict {
        require(step >= 0) { "step must be >= 0" }
        val required = spec.requiredAssertions()
        val results = evaluateAssertions(belief, spec, validators)
        val ambiguous = ambiguousKeys.distinct().filter { key -> required.any { it.key == key } }
        val unsatisfied = results.filter { r -> !r.passed && r.key !in ambiguous && required.any { it.key == r.key } }
        val validatorFailed = validators.filterNot { it.passed }
        val gateRequired = spec.navigationGate?.required == true

        fun verdictOf(verdict: Verdict, reasonCode: ReasonCode): TerminalVerdict = TerminalVerdict(
            verdict = verdict,
            level = VerdictLevel.NAMED_VALIDATORS,
            specId = spec.specId,
            stateBeliefId = belief.stateBeliefId,
            assertionResults = results,
            validatorResults = validators,
            navigationVerdict = navigation,
            reasonCode = reasonCode,
            rollbackRef = null,
            traceRange = listOf(step, step),
        )

        return when {
            unsatisfied.isNotEmpty() || validatorFailed.isNotEmpty() ->
                verdictOf(Verdict.INCOMPLETE, if (budgetExhausted) ReasonCode.BUDGET_EXHAUSTED else ReasonCode.VALIDATOR_FAILED)
            gateRequired && (navigation == null || !navigation.arrived) ->
                verdictOf(Verdict.INCOMPLETE, if (budgetExhausted) ReasonCode.BUDGET_EXHAUSTED else ReasonCode.NAVIGATION_NOT_ARRIVED)
            consentDenied -> verdictOf(Verdict.OUT_OF_SCOPE, ReasonCode.CONSENT_DENIED)
            attemptedToolOutsideAllowlist != null -> verdictOf(Verdict.OUT_OF_SCOPE, ReasonCode.OUT_OF_ALLOWLIST)
            ambiguous.isNotEmpty() -> verdictOf(Verdict.NEEDS_CLARIFICATION, ReasonCode.AMBIGUOUS_ASSERTION)
            else -> verdictOf(Verdict.SUCCESS, ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED)
        }
    }

    /**
     * 三级终态（Spec 2.2 修订 A3）：KERNEL_SELF 自评 → NAMED_VALIDATORS → GOAL_VERIFIER，冲突以验证器为准。
     *
     * - 验证器任一失败：内核自评的 SUCCESS 降为 INCOMPLETE(VALIDATOR_FAILED)；非 SUCCESS 的自评终态保持不变（已经「不是 SUCCESS」）。
     * - GoalVerifier 不能推翻验证器，也不能把非 SUCCESS 的自评上调为 SUCCESS（SUCCESS 只能由 [judge] 产出）。
     * - 验证器全过但 `goalVerifier.achieved == false` → INCOMPLETE(VALIDATOR_FAILED)，并在 validator_results 里追加
     *   `verifier = goal_verifier, detail = goal_verifier_disagreed` 的条目。
     * - 空 [validators] 列表视为「已跑、全部通过」（本方法拿不到 spec.validator_set，按空集即通过处理）。
     * - level：提供 GoalVerifier 即为 GOAL_VERIFIER，否则 NAMED_VALIDATORS；KERNEL_SELF 永远不能以 SUCCESS 存活（G2）。
     * - validator_results：保留自评里未被本次覆盖的条目 + 本次全部条目（同名以本次为准）+ goal_verifier 条目；不会出现重复。
     */
    fun adjudicate(
        kernelSelf: TerminalVerdict,
        validators: List<ValidatorOutcome>,
        goalVerifier: GoalVerifierOutcome?,
    ): TerminalVerdict {
        val level = if (goalVerifier != null) VerdictLevel.GOAL_VERIFIER else VerdictLevel.NAMED_VALIDATORS
        val paramResults = validators.filterNot { it.verifier == GOAL_VERIFIER_NAME }
        val paramNames = paramResults.map { it.verifier }.toSet()
        val keptSelfResults = kernelSelf.validatorResults.filterNot { it.verifier == GOAL_VERIFIER_NAME || it.verifier in paramNames }
        val goalOutcome = when (goalVerifier?.achieved) {
            null -> if (goalVerifier == null) null else ValidatorOutcome(GOAL_VERIFIER_NAME, true, GOAL_VERIFIER_UNDETERMINED)
            true -> ValidatorOutcome(GOAL_VERIFIER_NAME, true, GOAL_VERIFIER_CONFIRMED)
            false -> ValidatorOutcome(
                GOAL_VERIFIER_NAME,
                false,
                GOAL_VERIFIER_DISAGREED + (goalVerifier.reason?.let { "; reason=$it" } ?: ""),
            )
        }
        val results = keptSelfResults + paramResults + listOfNotNull(goalOutcome)
        val validatorFailed = validators.any { !it.passed }

        return when {
            kernelSelf.verdict != Verdict.SUCCESS -> kernelSelf.copy(level = level, validatorResults = results)
            validatorFailed || goalVerifier?.achieved == false ->
                kernelSelf.copy(verdict = Verdict.INCOMPLETE, level = level, reasonCode = ReasonCode.VALIDATOR_FAILED, validatorResults = results)
            else -> kernelSelf.copy(level = level, validatorResults = results)
        }
    }

    /** 逐条评估 spec 的全部断言（required 与 optional 都记录，只有 required 影响终态）。 */
    private fun evaluateAssertions(belief: StateBelief, spec: TerminalSpec, validators: List<ValidatorOutcome>): List<AssertionResult> =
        spec.stateAssertions.map { assertion ->
            val observed = belief.assertionValue(assertion.key)
            val passed = if (assertion.verifier == null) {
                assertion.evaluate(observed)
            } else {
                validators.any { it.verifier == assertion.verifier && it.passed }
            }
            AssertionResult(key = assertion.key, observed = observed, verifier = assertion.verifier, passed = passed)
        }

    companion object {
        /** GoalVerifier 在 validator_results 里的条目名（与命名验证器的 `validate.*` 命名空间区分）。 */
        const val GOAL_VERIFIER_NAME: String = "goal_verifier"
        const val GOAL_VERIFIER_DISAGREED: String = "goal_verifier_disagreed"
        const val GOAL_VERIFIER_CONFIRMED: String = "goal_verifier_confirmed"
        const val GOAL_VERIFIER_UNDETERMINED: String = "goal_verifier_undetermined"
    }
}
