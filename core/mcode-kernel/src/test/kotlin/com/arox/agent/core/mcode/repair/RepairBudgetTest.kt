package com.arox.agent.core.mcode.repair

import com.arox.agent.core.mcode.RkConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RepairBudget] 测试（卷02 A2-15）：同签名连续 3 次退出、failing_set 不缩小退出、总次数 12 退出，
 * 三级升级随同签名计数 1→1 / 2→2 / 3→3，成功步骤 [RepairBudget.resetOnProgress] 清零同签名计数但不清总次数。
 */
class RepairBudgetTest {

    @Test
    fun `three consecutive repairs with the same signature exhaust the budget with escalation three`() {
        val budget = RepairBudget()
        val failing = setOf("validate.aci", "validate.screen")

        val first = budget.record("TIMEOUT|waitForIdle", failing)
        assertEquals(RepairBudget.Outcome(exhausted = null, escalation = 1), first)
        assertEquals(1, budget.sameSignatureCount)
        assertEquals(1, budget.totalRepairs)

        val second = budget.record("TIMEOUT|waitForIdle", failing - "validate.aci")
        assertEquals(RepairBudget.Outcome(exhausted = null, escalation = 2), second)
        assertEquals(2, budget.sameSignatureCount)

        val third = budget.record("TIMEOUT|waitForIdle", emptySet())
        assertEquals(RepairBudget.Outcome(exhausted = RepairExhaustion.SAME_SIGNATURE, escalation = 3), third)
        assertEquals(3, budget.totalRepairs)
        assertEquals("TIMEOUT|waitForIdle", budget.lastSignature)
        assertEquals(RkConstants.DEFAULT.repairMaxPerSignature, 3)
        assertEquals(3, budget.maxPerSignature)
        assertEquals(12, budget.maxTotal)
    }

    @Test
    fun `a non shrinking failing set exhausts the budget even with a fresh signature`() {
        val budget = RepairBudget()
        val first = budget.record("SIG-A|boom", setOf("a", "b"))
        assertNull(first.exhausted)

        val same = budget.record("SIG-B|boom", setOf("a", "b"))
        assertEquals(RepairExhaustion.FAILING_SET_NOT_SHRINKING, same.exhausted)
        assertEquals(3, same.escalation)

        val growing = RepairBudget()
        growing.record("SIG-A|boom", setOf("a"))
        val worse = growing.record("SIG-B|boom", setOf("a", "b", "c"))
        assertEquals(RepairExhaustion.FAILING_SET_NOT_SHRINKING, worse.exhausted)
    }

    @Test
    fun `a strictly shrinking failing set keeps the budget open until the total cap`() {
        val budget = RepairBudget()
        var failing = (0..12).map { "v$it" }.toSet()
        var last: RepairBudget.Outcome? = null
        for (i in 1..12) {
            failing = failing.drop(1).toSet()
            last = budget.record("SIG-$i|boom", failing)
            if (i < 12) {
                assertNull("repair $i must not exhaust", last?.exhausted)
            }
        }
        assertEquals(RepairExhaustion.TOTAL, last?.exhausted)
        assertEquals(3, last?.escalation)
        assertEquals(12, budget.totalRepairs)
        assertEquals(1, failing.size)
    }

    @Test
    fun `resetOnProgress clears the same-signature streak but never the total`() {
        val budget = RepairBudget()
        budget.record("SIG-A|boom", setOf("a"))
        budget.record("SIG-A|boom", setOf("a")) // 若再来一次同签名即退出
        budget.resetOnProgress()

        val afterProgress = budget.record("SIG-A|boom", setOf("a", "b"))
        assertNull(afterProgress.exhausted)
        assertEquals(1, afterProgress.escalation)
        assertEquals(1, budget.sameSignatureCount)
        assertEquals(3, budget.totalRepairs)

        // 「中间不得有成功步骤」：清零后再次连续三次同签名才退出。
        budget.record("SIG-A|boom", setOf("a"))
        val third = budget.record("SIG-A|boom", setOf("a"))
        assertEquals(RepairExhaustion.SAME_SIGNATURE, third.exhausted)
        assertEquals(5, budget.totalRepairs)
    }

    @Test
    fun `a different signature restarts the consecutive count`() {
        val budget = RepairBudget()
        budget.record("SIG-A|boom", setOf("a", "b", "c"))
        budget.record("SIG-A|boom", setOf("a", "b"))
        val switched = budget.record("SIG-B|other", setOf("a"))
        assertNull(switched.exhausted)
        assertEquals(1, switched.escalation)
        assertEquals(1, budget.sameSignatureCount)
        assertEquals("SIG-B|other", budget.lastSignature)
        assertEquals(3, budget.totalRepairs)

        budget.resetOnProgress()
        assertNull(budget.lastSignature)
        assertEquals(0, budget.sameSignatureCount)
        assertNull(budget.previousFailingSetSnapshot)
        assertEquals(3, budget.totalRepairs)
    }

    @Test
    fun `escalation follows the same-signature count and blank signatures are rejected`() {
        val budget = RepairBudget()
        assertEquals(RepairBudget.ESCALATION_NONE, 0)
        assertEquals(RepairBudget.ESCALATION_IN_PLACE_FIX, 1)
        assertEquals(RepairBudget.ESCALATION_CHANGE_PERCEPTION, 2)
        assertEquals(RepairBudget.ESCALATION_EXIT_ASK_USER, 3)
        budget.record("SIG-A|boom", setOf("a", "b", "c"))
        assertEquals(RepairBudget.ESCALATION_IN_PLACE_FIX, budget.sameSignatureCount)
        assertEquals(RepairBudget.ESCALATION_CHANGE_PERCEPTION, budget.record("SIG-A|boom", setOf("a", "b")).escalation)
        assertEquals(2, budget.sameSignatureCount)
        assertEquals(
            RepairBudget.Outcome(exhausted = RepairExhaustion.SAME_SIGNATURE, escalation = RepairBudget.ESCALATION_EXIT_ASK_USER),
            budget.record("SIG-A|boom", emptySet()),
        )
        assertThrows(IllegalArgumentException::class.java) { budget.record("  ", setOf("a")) }
    }
}
