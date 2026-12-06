package com.arox.agent.core.mcode.verdict

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.grounding.BeliefAssertion
import com.arox.agent.core.mcode.grounding.NavigationVerdict
import com.arox.agent.core.mcode.grounding.StateBelief
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 卷02 §13.1 判定顺序的每个分支 + Spec 2.2 修订 A3 三级终态的冲突规则。
 */
class VerdictJudgeTest {

    private val judge = VerdictJudge()

    private fun belief(vararg pairs: Pair<String, JsonElement>): StateBelief = StateBelief(
        stateBeliefId = "sb-1",
        runId = "run-1",
        step = 0,
        assemblyId = "asm-1",
        capabilitySnapshotVersion = 1,
        slotGeneration = 0,
        protocolVersion = 1,
        assertions = pairs.map { BeliefAssertion(it.first, it.second) },
        beliefHash = "sha256:belief",
        createdAt = 0,
    )

    private fun spec(
        assertions: List<StateAssertion> = emptyList(),
        gate: NavigationGate? = null,
        validatorSet: List<String> = emptyList(),
    ) = TerminalSpec(
        specId = "spec-1",
        taskFamily = "tf",
        stateAssertions = assertions,
        validatorSet = validatorSet,
        navigationGate = gate,
        budget = RunBudgetSpec.fromConstants(RkConstants.DEFAULT),
    )

    private val arrived = NavigationVerdict(arrived = true, targetScreen = "home")
    private val notArrived = NavigationVerdict(arrived = false, targetScreen = "home")
    private val ok = ValidatorOutcome("validate.page_state", true)
    private val bad = ValidatorOutcome("validate.aci", false, "tsc failed")
    private val home = StateAssertion("screen", AssertionOp.eq, JsonPrimitive("home"))
    private val atHome get() = belief("screen" to JsonPrimitive("home"))

    // ── judge：§13.1 顺序 ─────────────────────────────────────────────────────

    @Test
    fun `failing required assertion is INCOMPLETE VALIDATOR_FAILED with evidence`() {
        val v = judge.judge(belief("screen" to JsonPrimitive("settings")), spec(listOf(home)), listOf(ok), arrived, budgetExhausted = false, step = 3)
        assertEquals(Verdict.INCOMPLETE, v.verdict)
        assertEquals(ReasonCode.VALIDATOR_FAILED, v.reasonCode)
        assertEquals(VerdictLevel.NAMED_VALIDATORS, v.level)
        assertEquals(listOf(3, 3), v.traceRange)
        assertEquals("spec-1", v.specId)
        assertEquals("sb-1", v.stateBeliefId)
        val result = v.assertionResults.single()
        assertFalse(result.passed)
        assertEquals(JsonPrimitive("settings"), result.observed)
        assertEquals(listOf(ok), v.validatorResults)
        assertEquals(arrived, v.navigationVerdict)
    }

    @Test
    fun `budget exhausted wins over failing assertions`() {
        val v = judge.judge(belief("screen" to JsonPrimitive("settings")), spec(listOf(home)), listOf(ok), arrived, budgetExhausted = true)
        assertEquals(Verdict.INCOMPLETE, v.verdict)
        assertEquals(ReasonCode.BUDGET_EXHAUSTED, v.reasonCode)
    }

    @Test
    fun `failed validator outcome blocks success even when assertions pass`() {
        val v = judge.judge(atHome, spec(listOf(home)), listOf(ok, bad), arrived, budgetExhausted = false)
        assertEquals(Verdict.INCOMPLETE, v.verdict)
        assertEquals(ReasonCode.VALIDATOR_FAILED, v.reasonCode)
        assertEquals(listOf(ok, bad), v.validatorResults)
    }

    @Test
    fun `verifier backed assertion requires a passing receipt`() {
        val s = spec(listOf(StateAssertion("types", AssertionOp.exists, null, verifier = "validate.aci")))
        val missing = judge.judge(belief(), s, listOf(ok), arrived, budgetExhausted = false)
        assertEquals(ReasonCode.VALIDATOR_FAILED, missing.reasonCode)
        assertFalse(missing.assertionResults.single().passed)
        assertEquals("validate.aci", missing.assertionResults.single().verifier)

        val passed = judge.judge(belief(), s, listOf(ValidatorOutcome("validate.aci", true)), arrived, budgetExhausted = false)
        assertEquals(Verdict.SUCCESS, passed.verdict)
        assertTrue(passed.assertionResults.single().passed)

        val contradicted = judge.judge(belief("types" to JsonPrimitive("ok")), s, listOf(bad), arrived, budgetExhausted = false)
        assertEquals(ReasonCode.VALIDATOR_FAILED, contradicted.reasonCode)
        assertFalse(contradicted.assertionResults.single().passed)
    }

    @Test
    fun `navigation gate not arrived is NAVIGATION_NOT_ARRIVED`() {
        val s = spec(listOf(home), gate = NavigationGate(targetScreen = "home"))
        for (navigation in listOf(null, notArrived)) {
            val v = judge.judge(atHome, s, listOf(ok), navigation, budgetExhausted = false)
            assertEquals(Verdict.INCOMPLETE, v.verdict)
            assertEquals(ReasonCode.NAVIGATION_NOT_ARRIVED, v.reasonCode)
            assertEquals(navigation, v.navigationVerdict)
        }
        val exhausted = judge.judge(atHome, s, listOf(ok), notArrived, budgetExhausted = true)
        assertEquals(ReasonCode.BUDGET_EXHAUSTED, exhausted.reasonCode)
    }

    @Test
    fun `navigation gate is ignored when absent optional or arrived`() {
        val optional = spec(listOf(home), gate = NavigationGate(required = false, targetScreen = "home"))
        assertEquals(Verdict.SUCCESS, judge.judge(atHome, optional, listOf(ok), null, budgetExhausted = false).verdict)
        assertEquals(Verdict.SUCCESS, judge.judge(atHome, optional, listOf(ok), notArrived, budgetExhausted = false).verdict)

        val required = spec(listOf(home), gate = NavigationGate(targetScreen = "home"))
        assertEquals(Verdict.SUCCESS, judge.judge(atHome, required, listOf(ok), arrived, budgetExhausted = false).verdict)

        val noGate = spec(listOf(home))
        assertEquals(Verdict.SUCCESS, judge.judge(atHome, noGate, listOf(ok), notArrived, budgetExhausted = false).verdict)
    }

    @Test
    fun `consent denied and allowlist breach are OUT_OF_SCOPE`() {
        val denied = judge.judge(atHome, spec(listOf(home)), listOf(ok), arrived, budgetExhausted = false, consentDenied = true)
        assertEquals(Verdict.OUT_OF_SCOPE, denied.verdict)
        assertEquals(ReasonCode.CONSENT_DENIED, denied.reasonCode)
        assertEquals(Verdict.OUT_OF_SCOPE.toTaskStatusName(), "CANCELLED")

        val outside = judge.judge(atHome, spec(listOf(home)), listOf(ok), arrived, budgetExhausted = false, attemptedToolOutsideAllowlist = "mcp.local.shell")
        assertEquals(Verdict.OUT_OF_SCOPE, outside.verdict)
        assertEquals(ReasonCode.OUT_OF_ALLOWLIST, outside.reasonCode)

        val both = judge.judge(atHome, spec(listOf(home)), listOf(ok), arrived, budgetExhausted = false, consentDenied = true, attemptedToolOutsideAllowlist = "x")
        assertEquals(ReasonCode.CONSENT_DENIED, both.reasonCode)

        val scopeIgnoresBudget = judge.judge(atHome, spec(listOf(home)), listOf(ok), arrived, budgetExhausted = true, consentDenied = true)
        assertEquals(ReasonCode.CONSENT_DENIED, scopeIgnoresBudget.reasonCode)
    }

    @Test
    fun `ambiguous required assertion asks for clarification even without evidence`() {
        val s = spec(listOf(home, StateAssertion("tab", AssertionOp.eq, JsonPrimitive(1))))
        val v = judge.judge(atHome, s, listOf(ok), arrived, budgetExhausted = false, ambiguousKeys = listOf("tab"))
        assertEquals(Verdict.NEEDS_CLARIFICATION, v.verdict)
        assertEquals(ReasonCode.AMBIGUOUS_ASSERTION, v.reasonCode)
        assertEquals(Verdict.NEEDS_CLARIFICATION.toTaskStatusName(), "WAITING_USER")

        val ignored = judge.judge(atHome, spec(listOf(home)), listOf(ok), arrived, budgetExhausted = false, ambiguousKeys = listOf("unrelated"))
        assertEquals(Verdict.SUCCESS, ignored.verdict)

        val budgetDoesNotHideAmbiguity = judge.judge(atHome, s, listOf(ok), arrived, budgetExhausted = true, ambiguousKeys = listOf("tab"))
        assertEquals(ReasonCode.AMBIGUOUS_ASSERTION, budgetDoesNotHideAmbiguity.reasonCode)
    }

    @Test
    fun `ordering puts unsatisfied assertions before navigation scope and ambiguity`() {
        val s = spec(listOf(home), gate = NavigationGate(targetScreen = "home"))
        val everything = judge.judge(
            belief(),
            s,
            listOf(ok),
            notArrived,
            budgetExhausted = true,
            ambiguousKeys = listOf("screen"),
            consentDenied = true,
            attemptedToolOutsideAllowlist = "tool",
        )
        assertEquals(ReasonCode.BUDGET_EXHAUSTED, everything.reasonCode)

        val noBudget = judge.judge(belief(), s, listOf(ok), notArrived, budgetExhausted = false, ambiguousKeys = listOf("other"), consentDenied = true)
        assertEquals(ReasonCode.VALIDATOR_FAILED, noBudget.reasonCode)

        val navigation = judge.judge(atHome, s, listOf(ok), notArrived, budgetExhausted = false, consentDenied = true)
        assertEquals(ReasonCode.NAVIGATION_NOT_ARRIVED, navigation.reasonCode)

        val scopeBeforeAmbiguity = judge.judge(atHome, spec(listOf(home)), listOf(ok), arrived, budgetExhausted = false, consentDenied = true, ambiguousKeys = listOf("screen"))
        assertEquals(ReasonCode.CONSENT_DENIED, scopeBeforeAmbiguity.reasonCode)

        val validatorBeforeNavigation = judge.judge(atHome, s, listOf(bad), notArrived, budgetExhausted = false)
        assertEquals(ReasonCode.VALIDATOR_FAILED, validatorBeforeNavigation.reasonCode)
    }

    @Test
    fun `all passed is SUCCESS at NAMED_VALIDATORS`() {
        val v = judge.judge(atHome, spec(listOf(home), gate = NavigationGate(targetScreen = "home")), listOf(ok), arrived, budgetExhausted = false)
        assertEquals(Verdict.SUCCESS, v.verdict)
        assertEquals(ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED, v.reasonCode)
        assertEquals(VerdictLevel.NAMED_VALIDATORS, v.level)
        assertTrue(v.isProgrammaticSuccess())
        assertTrue(v.assertionResults.single().passed)

        val satisfiedDespiteBudget = judge.judge(atHome, spec(listOf(home)), listOf(ok), arrived, budgetExhausted = true)
        assertEquals(Verdict.SUCCESS, satisfiedDespiteBudget.verdict)
    }

    @Test
    fun `level stays NAMED_VALIDATORS with no validators configured`() {
        val v = judge.judge(atHome, spec(listOf(home), validatorSet = emptyList()), emptyList(), arrived, budgetExhausted = false)
        assertEquals(Verdict.SUCCESS, v.verdict)
        assertEquals(VerdictLevel.NAMED_VALIDATORS, v.level)
        assertTrue(v.validatorResults.isEmpty())
        assertTrue(v.isProgrammaticSuccess())
    }

    @Test
    fun `optional assertions are recorded but never block`() {
        val s = spec(listOf(home), validatorSet = emptyList()).copy(
            stateAssertions = listOf(home, StateAssertion("nice_to_have", AssertionOp.eq, JsonPrimitive("x"), required = false)),
        )
        val v = judge.judge(atHome, s, emptyList(), arrived, budgetExhausted = false)
        assertEquals(Verdict.SUCCESS, v.verdict)
        assertEquals(2, v.assertionResults.size)
        assertFalse(v.assertionResults.last().passed)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `judge refuses a negative step`() {
        judge.judge(atHome, spec(listOf(home)), emptyList(), arrived, budgetExhausted = false, step = -1)
    }

    // ── adjudicate：三级终态冲突规则 ──────────────────────────────────────────

    private fun selfSuccess() = TerminalVerdict(
        verdict = Verdict.SUCCESS,
        level = VerdictLevel.KERNEL_SELF,
        specId = "spec-1",
        stateBeliefId = "sb-1",
        reasonCode = ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED,
    )

    private fun selfIncomplete(reason: ReasonCode) = TerminalVerdict(
        verdict = Verdict.INCOMPLETE,
        level = VerdictLevel.KERNEL_SELF,
        specId = "spec-1",
        stateBeliefId = "sb-1",
        reasonCode = reason,
    )

    @Test
    fun `kernel self success alone is never a programmatic success`() {
        val self = selfSuccess()
        assertEquals(Verdict.SUCCESS, self.verdict)
        assertFalse(self.isProgrammaticSuccess())
    }

    @Test
    fun `adjudicate downgrades kernel self success when a validator fails`() {
        val v = judge.adjudicate(selfSuccess(), listOf(ok, bad), null)
        assertEquals(Verdict.INCOMPLETE, v.verdict)
        assertEquals(ReasonCode.VALIDATOR_FAILED, v.reasonCode)
        assertEquals(VerdictLevel.NAMED_VALIDATORS, v.level)
        assertFalse(v.isProgrammaticSuccess())
        assertEquals(listOf(ok, bad), v.validatorResults)
        assertEquals("spec-1", v.specId)
    }

    @Test
    fun `adjudicate keeps INCOMPLETE when goal verifier disagrees after validators pass`() {
        val v = judge.adjudicate(selfSuccess(), listOf(ok), VerdictJudge.GoalVerifierOutcome(achieved = false, reason = "toggle not visible"))
        assertEquals(Verdict.INCOMPLETE, v.verdict)
        assertEquals(ReasonCode.VALIDATOR_FAILED, v.reasonCode)
        assertEquals(VerdictLevel.GOAL_VERIFIER, v.level)
        val goal = v.validatorResults.last()
        assertEquals(VerdictJudge.GOAL_VERIFIER_NAME, goal.verifier)
        assertFalse(goal.passed)
        assertTrue(goal.detail ?: "", goal.detail!!.startsWith(VerdictJudge.GOAL_VERIFIER_DISAGREED))
        assertTrue(goal.detail ?: "", goal.detail!!.contains("toggle not visible"))
        assertEquals(2, v.validatorResults.size)
    }

    @Test
    fun `adjudicate promotes kernel self success to NAMED_VALIDATORS when validators pass`() {
        val v = judge.adjudicate(selfSuccess(), listOf(ok), null)
        assertEquals(Verdict.SUCCESS, v.verdict)
        assertEquals(VerdictLevel.NAMED_VALIDATORS, v.level)
        assertEquals(ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED, v.reasonCode)
        assertTrue(v.isProgrammaticSuccess())
        assertEquals(listOf(ok), v.validatorResults)
    }

    @Test
    fun `adjudicate records goal verifier confirmation and treats empty validators as passed`() {
        val confirmed = judge.adjudicate(selfSuccess(), listOf(ok), VerdictJudge.GoalVerifierOutcome(achieved = true))
        assertEquals(Verdict.SUCCESS, confirmed.verdict)
        assertEquals(VerdictLevel.GOAL_VERIFIER, confirmed.level)
        assertEquals(VerdictJudge.GOAL_VERIFIER_CONFIRMED, confirmed.validatorResults.last().detail)
        assertTrue(confirmed.validatorResults.last().passed)

        val undetermined = judge.adjudicate(selfSuccess(), emptyList(), VerdictJudge.GoalVerifierOutcome(achieved = null))
        assertEquals(Verdict.SUCCESS, undetermined.verdict)
        assertEquals(VerdictJudge.GOAL_VERIFIER_UNDETERMINED, undetermined.validatorResults.single().detail)
        assertTrue(undetermined.validatorResults.single().passed)

        val empty = judge.adjudicate(selfSuccess(), emptyList(), null)
        assertEquals(Verdict.SUCCESS, empty.verdict)
        assertEquals(VerdictLevel.NAMED_VALIDATORS, empty.level)
        assertTrue(empty.validatorResults.isEmpty())
    }

    @Test
    fun `adjudicate never lets goal verifier overturn a non-success kernel verdict`() {
        val v = judge.adjudicate(selfIncomplete(ReasonCode.NAVIGATION_NOT_ARRIVED), listOf(ok), VerdictJudge.GoalVerifierOutcome(achieved = true))
        assertEquals(Verdict.INCOMPLETE, v.verdict)
        assertEquals(ReasonCode.NAVIGATION_NOT_ARRIVED, v.reasonCode)
        assertEquals(VerdictLevel.GOAL_VERIFIER, v.level)
        assertFalse(v.isProgrammaticSuccess())
        assertEquals(listOf("validate.page_state", VerdictJudge.GOAL_VERIFIER_NAME), v.validatorResults.map { it.verifier })

        val scope = judge.adjudicate(selfIncomplete(ReasonCode.CONSENT_DENIED).copy(verdict = Verdict.OUT_OF_SCOPE), listOf(bad), null)
        assertEquals(Verdict.OUT_OF_SCOPE, scope.verdict)
        assertEquals(ReasonCode.CONSENT_DENIED, scope.reasonCode)
        assertEquals(VerdictLevel.NAMED_VALIDATORS, scope.level)
        assertEquals(listOf(bad), scope.validatorResults)
    }

    @Test
    fun `adjudicate merges validator results without duplicates and drops stale goal entries`() {
        val stale = selfSuccess().copy(
            validatorResults = listOf(
                ValidatorOutcome("validate.types", true),
                ValidatorOutcome("validate.aci", false, "stale failure"),
                ValidatorOutcome(VerdictJudge.GOAL_VERIFIER_NAME, false, VerdictJudge.GOAL_VERIFIER_DISAGREED),
            ),
        )
        val v = judge.adjudicate(stale, listOf(ValidatorOutcome("validate.aci", true)), null)
        assertEquals(Verdict.SUCCESS, v.verdict)
        assertEquals(listOf("validate.types", "validate.aci"), v.validatorResults.map { it.verifier })
        assertTrue(v.validatorResults.all { it.passed })
    }
}
