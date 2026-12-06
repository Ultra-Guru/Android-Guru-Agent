package com.arox.agent.core.mcode.context

import com.arox.agent.core.mcode.RkConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CarryChecker 契约锁（卷04 §2.3 / M-13）：上一轮 must_carry 键任一缺失即 LOST；
 * 降级为非 must_carry 等同丢失；校验点周期复用 deliberate_every。
 */
class CarryCheckerTest {

    private val checker = CarryChecker()

    private fun item(key: String, mustCarry: Boolean = true, source: String = "src-17") =
        CarryItem(key = key, value = "v-$key", source = source, mustCarry = mustCarry)

    private fun carry(vararg items: CarryItem) = StateCarry(carryId = "sc-t42", runId = "run-9f2c", items = items.toList())

    @Test
    fun `全部 must_carry 键仍在时 OK`() {
        val current = carry(item("order.amount_from_email"), item("target.account"), item("hint.optional", mustCarry = false))
        assertEquals(CarryCheck.OK, checker.check(current, setOf("order.amount_from_email", "target.account"), currentStep = 5))
        assertEquals(CarryCheck.OK, checker.check(current, setOf("order.amount_from_email"), currentStep = 5))
    }

    @Test
    fun `任一 must_carry 键缺失即 LOST`() {
        val current = carry(item("order.amount_from_email"))
        assertEquals(CarryCheck.LOST, checker.check(current, setOf("order.amount_from_email", "target.account"), currentStep = 5))
        assertEquals(CarryCheck.LOST, checker.check(current, setOf("target.account"), currentStep = 5))
        assertEquals(CarryCheck.OK, checker.check(current, setOf("order.amount_from_email"), currentStep = 5))
        assertEquals(setOf("target.account"), checker.lostKeys(current, setOf("order.amount_from_email", "target.account")))
        assertEquals("NEEDS_CLARIFICATION", current.onLoss)
    }

    @Test
    fun `条目被降级为非 must_carry 等同丢失`() {
        val current = carry(item("order.amount_from_email"), item("target.account", mustCarry = false))
        assertEquals(CarryCheck.LOST, checker.check(current, setOf("target.account"), currentStep = 10))
        assertEquals(setOf("target.account"), current.lostKeys(setOf("target.account")))
    }

    @Test
    fun `previous 为空集时 OK 且 lostKeys 为空`() {
        val current = carry()
        assertEquals(CarryCheck.OK, checker.check(current, emptySet(), currentStep = 0))
        assertEquals(emptySet<String>(), checker.lostKeys(current, emptySet()))
        assertEquals(emptySet<String>(), current.mustCarryKeys())
    }

    @Test
    fun `withCheckedStep 去重并升序记录校验步`() {
        var c = carry(item("k"))
        c = checker.withCheckedStep(c, 8)
        c = checker.withCheckedStep(c, 3)
        c = checker.withCheckedStep(c, 8)
        c = checker.withCheckedStep(c, 14)
        assertEquals(listOf(3, 8, 14), c.checkedAtSteps)
        assertEquals("sc-t42", c.carryId)
    }

    @Test
    fun `isCheckpoint 按 deliberate_every 周期判定`() {
        val every = RkConstants.DEFAULT.deliberateEvery
        assertEquals(5, every)
        assertEquals(listOf(5, 10, 15), (0..15).filter { CarryChecker.isCheckpoint(it, every) })
        assertTrue(CarryChecker.isCheckpoint(5, every))
    }

    @Test
    fun `check 与 withCheckedStep 拒绝负数 step`() {
        val current = carry(item("k"))
        assertThrows(IllegalArgumentException::class.java) { checker.check(current, setOf("k"), currentStep = -1) }
        assertThrows(IllegalArgumentException::class.java) { checker.withCheckedStep(current, -1) }
    }
}
