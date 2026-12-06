package com.arox.agent.core.mcode.verdict

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * TerminalSpec（卷02 §2.3 / ADR-38）—— 终态判定要求的定形。
 *
 * 成功必须由程序化终态 / 命名验证器 / 导航门判定，不信工具自述、不用模型自评（公理 G2 / ADR-54）。
 * `budget` 只允许四个计数器（INV-01），没有档位、没有运行时切换。
 */
@Serializable
enum class AssertionOp { eq, ne, gt, gte, lt, lte, contains, exists, changed }

@Serializable
data class StateAssertion(
    val key: String,
    val op: AssertionOp,
    val value: JsonElement? = null,
    /** 命名验证器名（`validate.*`），空表示由 StateBelief 直接断言。 */
    val verifier: String? = null,
    val required: Boolean = true,
) {
    /** 对一条断言值做程序化判定；证据缺失一律不通过（不猜、不让模型补）。 */
    fun evaluate(observed: JsonElement?): Boolean {
        if (observed == null) return false
        val expected = value ?: return op == AssertionOp.exists
        return when (op) {
            AssertionOp.eq -> observed == expected
            AssertionOp.ne -> observed != expected
            AssertionOp.contains -> observed.toString().contains(expected.toString().trim('"'))
            AssertionOp.exists -> true
            AssertionOp.changed -> observed != expected
            AssertionOp.gt, AssertionOp.gte, AssertionOp.lt, AssertionOp.lte -> compareNumbers(observed, expected)
        }
    }

    private fun compareNumbers(observed: JsonElement, expected: JsonElement): Boolean {
        val a = numberOrString(observed)
        val b = numberOrString(expected)
        if (a == null || b == null) return false
        return when (op) {
            AssertionOp.gt -> a > b
            AssertionOp.gte -> a >= b
            AssertionOp.lt -> a < b
            AssertionOp.lte -> a <= b
            else -> false
        }
    }

    private fun numberOrString(e: JsonElement): Double? {
        val p = e as? JsonPrimitive ?: return null
        p.content.toDoubleOrNull()?.let { return it }
        return p.content.toLongOrNull()?.toDouble()
    }
}

@Serializable
data class NavigationGate(
    val required: Boolean = true,
    @SerialName("target_screen") val targetScreen: String,
    val verifier: String? = null,
)

@Serializable
data class RunBudgetSpec(
    @SerialName("max_steps") val maxSteps: Int,
    @SerialName("max_provider_calls") val maxProviderCalls: Int,
    @SerialName("max_context_items") val maxContextItems: Int,
    @SerialName("max_wall_ms") val maxWallMs: Long,
) {
    init {
        require(maxSteps > 0 && maxProviderCalls > 0 && maxContextItems > 0 && maxWallMs > 0) { "budget counters must be positive" }
    }

    companion object {
        fun fromConstants(c: com.arox.agent.core.mcode.RkConstants) =
            RunBudgetSpec(c.maxSteps, c.maxProviderCalls, c.maxContextItems, c.maxWallMs)
    }
}

@Serializable
data class TerminalSpec(
    @SerialName("spec_id") val specId: String,
    @SerialName("task_family") val taskFamily: String,
    @SerialName("state_assertions") val stateAssertions: List<StateAssertion> = emptyList(),
    @SerialName("validator_set") val validatorSet: List<String> = emptyList(),
    @SerialName("navigation_gate") val navigationGate: NavigationGate? = null,
    @SerialName("aci_allowlist") val aciAllowlist: List<String> = emptyList(),
    @SerialName("success_policy") val successPolicy: String = "all_required_assertions",
    @SerialName("clarification_policy") val clarificationPolicy: String = "ask_when_ambiguous_or_out_of_allowlist",
    @SerialName("consent_policy") val consentPolicy: String = "per_call_from_descriptor",
    val budget: RunBudgetSpec,
    @SerialName("verdict_allowlist") val verdictAllowlist: List<Verdict> = Verdict.entries,
) {
    fun requiredAssertions(): List<StateAssertion> = stateAssertions.filter { it.required }
}

/** 五种合法终态（卷02 §13.2）。 */
@Serializable
enum class Verdict {
    /** 全部 required 断言 + 验证器 + 导航门通过。 */
    SUCCESS,

    /** 明确执行失败且无恢复路径。 */
    FAILED,

    /** 需用户补充信息 / 同意：合法终态，不计失败。 */
    NEEDS_CLARIFICATION,

    /** 越权 / 渠道不允许 / 超出 ACI 白名单。 */
    OUT_OF_SCOPE,

    /** 预算耗尽 / 环境异常 / 待用户确认续跑：单独统计，不进成功率分子。 */
    INCOMPLETE,
    ;

    val isTerminal: Boolean get() = true

    /** 对应 TaskStatus（INCOMPLETE → PAUSED 而非 FAILED，卷02 §13.4）。 */
    fun toTaskStatusName(): String = when (this) {
        SUCCESS -> "COMPLETED"
        FAILED -> "FAILED"
        NEEDS_CLARIFICATION -> "WAITING_USER"
        OUT_OF_SCOPE -> "CANCELLED"
        INCOMPLETE -> "PAUSED"
    }
}

@Serializable
data class AssertionResult(
    val key: String,
    val observed: JsonElement? = null,
    val verifier: String? = null,
    val passed: Boolean,
)

@Serializable
data class ValidatorOutcome(
    val verifier: String,
    val passed: Boolean,
    val detail: String? = null,
)

/**
 * 终态判定的三级来源（Spec 2.2 修订 A3）：内核自评 → 命名验证器 → GoalVerifier。
 * 冲突时以验证器为准：验证器说没过，内核自评与 GoalVerifier 都不能把 run 判成 SUCCESS。
 */
@Serializable
enum class VerdictLevel {
    /** 只凭 StateBelief 断言自评，未跑验证器。 */
    KERNEL_SELF,

    /** 命名验证器 + 导航门已跑。 */
    NAMED_VALIDATORS,

    /** GoalVerifier 复核（宿主可选提供）。 */
    GOAL_VERIFIER,
}

/**
 * TerminalVerdict（卷02 §2.4）。`reason_code` 是封闭枚举而不是自由文本；
 * `trace_range` 指向本判定的证据区间，回放时可按区间导出。
 */
@Serializable
data class TerminalVerdict(
    val verdict: Verdict,
    val level: VerdictLevel,
    @SerialName("spec_id") val specId: String,
    @SerialName("state_belief_id") val stateBeliefId: String,
    @SerialName("assertion_results") val assertionResults: List<AssertionResult> = emptyList(),
    @SerialName("validator_results") val validatorResults: List<ValidatorOutcome> = emptyList(),
    @SerialName("navigation_verdict") val navigationVerdict: com.arox.agent.core.mcode.grounding.NavigationVerdict? = null,
    @SerialName("reason_code") val reasonCode: ReasonCode,
    @SerialName("rollback_ref") val rollbackRef: String? = null,
    @SerialName("trace_range") val traceRange: List<Int> = listOf(0, 0),
) {
    init {
        require(traceRange.size == 2 && traceRange[0] <= traceRange[1]) { "trace_range must be [from, to]" }
    }

    /** 成功只能由验证器级或更高判定给出：KERNEL_SELF 永远不能产出 SUCCESS（G2）。 */
    fun isProgrammaticSuccess(): Boolean = verdict == Verdict.SUCCESS && level != VerdictLevel.KERNEL_SELF

    companion object {
        fun incomplete(
            specId: String,
            stateBeliefId: String,
            reasonCode: ReasonCode,
            step: Int,
            navigation: com.arox.agent.core.mcode.grounding.NavigationVerdict? = null,
        ) = TerminalVerdict(
            verdict = Verdict.INCOMPLETE,
            level = VerdictLevel.NAMED_VALIDATORS,
            specId = specId,
            stateBeliefId = stateBeliefId,
            navigationVerdict = navigation,
            reasonCode = reasonCode,
            traceRange = listOf(step, step),
        )
    }
}
