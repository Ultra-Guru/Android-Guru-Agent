package com.arox.agent.core.mcode.verdict

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** StateAssertion 的九种算子与 TerminalSpec / RunBudgetSpec 的构造约束（卷02 §2.3）。 */
class StateAssertionTest {

    private val expected = JsonPrimitive(true)
    private val observed = JsonPrimitive(true)

    @Test
    fun `eq and ne compare json equality including number literal forms`() {
        assertTrue(StateAssertion("last.ok", AssertionOp.eq, expected).evaluate(observed))
        assertFalse(StateAssertion("last.ok", AssertionOp.eq, JsonPrimitive("true")).evaluate(observed))
        assertTrue(StateAssertion("last.ok", AssertionOp.ne, JsonPrimitive(false)).evaluate(observed))
        assertFalse(StateAssertion("last.ok", AssertionOp.ne, expected).evaluate(observed))
    }

    @Test
    fun `missing evidence never passes and exists only requires presence`() {
        for (op in AssertionOp.entries) {
            assertFalse("$op must not pass without evidence", StateAssertion("k", op, expected).evaluate(null))
        }
        assertTrue(StateAssertion("k", AssertionOp.exists, null).evaluate(JsonPrimitive(0)))
        assertTrue(StateAssertion("k", AssertionOp.exists).evaluate(buildJsonObject { }))
        // 期望值缺失时除 exists 之外一律不通过（不猜）
        assertFalse(StateAssertion("k", AssertionOp.eq, null).evaluate(JsonPrimitive(1)))
    }

    @Test
    fun `ordering operators compare numerically across int and double literals`() {
        val five = JsonPrimitive(5)
        assertTrue(StateAssertion("n", AssertionOp.gt, JsonPrimitive(4.5)).evaluate(five))
        assertTrue(StateAssertion("n", AssertionOp.gte, JsonPrimitive(5.0)).evaluate(five))
        assertFalse(StateAssertion("n", AssertionOp.gt, JsonPrimitive(5)).evaluate(five))
        assertTrue(StateAssertion("n", AssertionOp.lt, JsonPrimitive(6)).evaluate(five))
        assertTrue(StateAssertion("n", AssertionOp.lte, JsonPrimitive(5)).evaluate(five))
        assertFalse(StateAssertion("n", AssertionOp.gt, JsonPrimitive("6")).evaluate(JsonPrimitive("5")))
        assertFalse(StateAssertion("n", AssertionOp.gt, JsonPrimitive(1)).evaluate(buildJsonArray { }))
    }

    @Test
    fun `contains works on string and array values`() {
        assertTrue(StateAssertion("pkg", AssertionOp.contains, JsonPrimitive("settings")).evaluate(JsonPrimitive("com.android.settings")))
        assertTrue(StateAssertion("list", AssertionOp.contains, JsonPrimitive("b")).evaluate(buildJsonArray { add(JsonPrimitive("a")); add(JsonPrimitive("b")) }))
        assertFalse(StateAssertion("pkg", AssertionOp.contains, JsonPrimitive("launcher")).evaluate(JsonPrimitive("com.android.settings")))
    }

    @Test
    fun `changed compares against the expected baseline`() {
        assertTrue(StateAssertion("ui_tree_hash", AssertionOp.changed, JsonPrimitive("sha256:before")).evaluate(JsonPrimitive("sha256:after")))
        assertFalse(StateAssertion("ui_tree_hash", AssertionOp.changed, JsonPrimitive("same")).evaluate(JsonPrimitive("same")))
    }

    @Test
    fun `verdict to task status maps incomplete to paused`() {
        assertEquals("COMPLETED", Verdict.SUCCESS.toTaskStatusName())
        assertEquals("FAILED", Verdict.FAILED.toTaskStatusName())
        assertEquals("WAITING_USER", Verdict.NEEDS_CLARIFICATION.toTaskStatusName())
        assertEquals("CANCELLED", Verdict.OUT_OF_SCOPE.toTaskStatusName())
        assertEquals("PAUSED", Verdict.INCOMPLETE.toTaskStatusName())
        assertEquals(5, Verdict.entries.size)
    }

    @Test
    fun `budget spec rejects non positive counters and defaults from constants`() {
        assertThrows(IllegalArgumentException::class.java) { RunBudgetSpec(0, 1, 1, 1) }
        assertThrows(IllegalArgumentException::class.java) { RunBudgetSpec(1, 1, 1, 0) }
        val fromConstants = RunBudgetSpec.fromConstants(com.arox.agent.core.mcode.RkConstants.DEFAULT)
        assertEquals(com.arox.agent.core.mcode.RkConstants.DEFAULT.maxSteps, fromConstants.maxSteps)
        assertEquals(com.arox.agent.core.mcode.RkConstants.DEFAULT.maxProviderCalls, fromConstants.maxProviderCalls)
        assertEquals(com.arox.agent.core.mcode.RkConstants.DEFAULT.maxContextItems, fromConstants.maxContextItems)
        assertEquals(com.arox.agent.core.mcode.RkConstants.DEFAULT.maxWallMs, fromConstants.maxWallMs)
    }

    @Test
    fun `terminal spec required assertions exclude optional ones and incomplete verdict never claims success`() {
        val spec = TerminalSpec(
            specId = "ts", taskFamily = "f",
            stateAssertions = listOf(StateAssertion("a", AssertionOp.exists), StateAssertion("b", AssertionOp.exists, required = false)),
            budget = RunBudgetSpec(1, 1, 1, 1),
        )
        assertEquals(listOf("a"), spec.requiredAssertions().map { it.key })
        val incomplete = TerminalVerdict.incomplete("ts", "belief", ReasonCode.BUDGET_EXHAUSTED, 3)
        assertEquals(Verdict.INCOMPLETE, incomplete.verdict)
        assertFalse(incomplete.isProgrammaticSuccess())
        assertThrows(IllegalArgumentException::class.java) { TerminalVerdict(Verdict.SUCCESS, VerdictLevel.KERNEL_SELF, "ts", "b", reasonCode = ReasonCode.VALIDATOR_FAILED, traceRange = listOf(3, 1)) }
    }

    @Test
    fun `reason codes are unique and reversible by code and name`() {
        val codes = ReasonCode.entries.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        assertEquals(ReasonCode.SLOT_STALE, ReasonCode.fromCode(8))
        assertEquals(ReasonCode.TIMEOUT, ReasonCode.fromName("TIMEOUT"))
        assertTrue(ReasonCode.SLOT_STALE.authoredBy(ReasonAuthor.KERNEL))
        assertTrue(ReasonCode.SLOT_STALE.authoredBy(ReasonAuthor.EXECUTOR))
        assertFalse(ReasonCode.TIMEOUT.authoredBy(ReasonAuthor.KERNEL))
    }
}
