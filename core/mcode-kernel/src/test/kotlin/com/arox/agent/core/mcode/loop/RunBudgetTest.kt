package com.arox.agent.core.mcode.loop

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.contract.RunBudgetUsage
import com.arox.agent.core.mcode.loop.RunBudget.Exhaustion
import com.arox.agent.core.mcode.verdict.RunBudgetSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * RunBudget（卷02 §10 / ADR-43）：四类连续计数量、固定判定顺序、假钟墙钟、S-21 的 reflection 计数器。
 */
class RunBudgetTest {

    private var now = 1_000L
    private val clock = { now }
    private val spec = RunBudgetSpec(maxSteps = 3, maxProviderCalls = 2, maxContextItems = 10, maxWallMs = 10_000L)

    private fun budget(s: RunBudgetSpec = spec) = RunBudget(s, clock)

    @Test
    fun startsAtZeroWithTheWallClockAnchoredAtConstruction() {
        now = 5_000L
        val b = RunBudget(spec) { now }
        assertEquals(0, b.steps)
        assertEquals(0, b.providerCalls)
        assertEquals(0, b.contextItems)
        assertEquals(0L, b.wallClockMs())
        assertEquals(Exhaustion.NONE, b.exhausted())
        assertFalse(b.reflectionUsed)
        assertTrue(b.reflectionAvailable())
        now = 5_250L
        assertEquals(250L, b.wallClockMs())
    }

    @Test
    fun consumeStepCountsStepsAccumulatesDurationAndReplacesContextItems() {
        val b = budget()
        b.consumeStep(durationMs = 100, toolCount = 2, contextItemCount = 4)
        b.consumeStep(durationMs = -50, toolCount = 1, contextItemCount = 7)
        assertEquals(2, b.steps)
        assertEquals(7, b.contextItems)
        // The injected clock did not advance, so the accumulated (clamped, non-negative) duration is the wall clock.
        assertEquals(100L, b.wallClockMs())
        assertEquals(1, b.stepsLeft())
        assertEquals(Exhaustion.NONE, b.exhausted())
    }

    @Test
    fun wallClockIsTheMaxOfAccumulatedDurationAndTheInjectedClock() {
        now = 0L
        val b = budget()
        b.consumeStep(300, 1, 0)
        assertEquals(300L, b.wallClockMs())
        now = 1_000L
        assertEquals(1_000L, b.wallClockMs())
        now = 100L
        assertEquals(300L, b.wallClockMs())
        now = 10_000L
        assertEquals(10_000L, b.wallClockMs())
        assertEquals(Exhaustion.WALL_MS, b.exhausted())
    }

    @Test
    fun consumeProviderCallReturnsFalseAtTheCapWithoutOverflowing() {
        val b = budget()
        assertTrue(b.consumeProviderCall())
        assertTrue(b.consumeProviderCall())
        assertFalse(b.consumeProviderCall())
        assertFalse(b.consumeProviderCall())
        assertEquals(2, b.providerCalls)
        assertEquals(0, b.providerCallsLeft())
        assertEquals(Exhaustion.PROVIDER_CALLS, b.exhausted())
    }

    @Test
    fun leftCountersNeverGoNegative() {
        val b = budget()
        assertEquals(3, b.stepsLeft())
        assertEquals(2, b.providerCallsLeft())
        assertEquals(2, b.budgetLeft())
        repeat(5) { b.consumeStep(0, 0, 0) }
        repeat(3) { b.consumeProviderCall() }
        assertEquals(0, b.stepsLeft())
        assertEquals(0, b.providerCallsLeft())
        assertEquals(0, b.budgetLeft())
        // Counters keep counting (audit only); they are not clamped.
        assertEquals(5, b.steps)
        assertEquals(2, b.providerCalls)
    }

    @Test
    fun exhaustedReportsStepsBeforeProviderCallsBeforeContextBeforeWallMs() {
        now = 0L
        val all = budget()
        repeat(3) { all.consumeStep(4_000, 0, 11) }
        repeat(2) { all.consumeProviderCall() }
        assertEquals(Exhaustion.STEPS, all.exhausted())

        val calls = RunBudget(RunBudgetSpec(maxSteps = 5, maxProviderCalls = 1, maxContextItems = 1, maxWallMs = 1_000), clock)
        calls.consumeProviderCall()
        calls.consumeStep(5_000, 0, 99)
        assertEquals(Exhaustion.PROVIDER_CALLS, calls.exhausted())

        val context = RunBudget(RunBudgetSpec(maxSteps = 5, maxProviderCalls = 5, maxContextItems = 1, maxWallMs = 1_000), clock)
        context.consumeStep(5_000, 0, 2)
        assertEquals(Exhaustion.CONTEXT, context.exhausted())

        val wall = RunBudget(RunBudgetSpec(maxSteps = 5, maxProviderCalls = 5, maxContextItems = 10, maxWallMs = 1_000), clock)
        wall.consumeStep(1_000, 0, 3)
        assertEquals(Exhaustion.WALL_MS, wall.exhausted())

        val none = RunBudget(RunBudgetSpec(maxSteps = 5, maxProviderCalls = 5, maxContextItems = 10, maxWallMs = 1_000), clock)
        none.consumeStep(999, 0, 3)
        none.consumeProviderCall()
        assertEquals(Exhaustion.NONE, none.exhausted())
    }

    @Test
    fun exhaustedBoundariesAreInclusiveExceptForContextItems() {
        val atSteps = RunBudget(RunBudgetSpec(2, 5, 10, 10_000), clock)
        atSteps.consumeStep(0, 0, 0)
        assertEquals(Exhaustion.NONE, atSteps.exhausted())
        atSteps.consumeStep(0, 0, 0)
        assertEquals(Exhaustion.STEPS, atSteps.exhausted())

        val atCalls = RunBudget(RunBudgetSpec(5, 1, 10, 10_000), clock)
        atCalls.consumeProviderCall()
        assertEquals(Exhaustion.PROVIDER_CALLS, atCalls.exhausted())

        // S-04: exceeding the capacity prunes; being exactly at capacity is still fine.
        val atContext = RunBudget(RunBudgetSpec(5, 5, 4, 10_000), clock)
        atContext.consumeStep(0, 0, 4)
        assertEquals(Exhaustion.NONE, atContext.exhausted())
        atContext.consumeStep(0, 0, 5)
        assertEquals(Exhaustion.CONTEXT, atContext.exhausted())

        now = 0L
        val atWall = RunBudget(RunBudgetSpec(5, 5, 10, 1_000), clock)
        atWall.consumeStep(1_000, 0, 0)
        assertEquals(Exhaustion.WALL_MS, atWall.exhausted())
    }

    @Test
    fun reflectionUsedIsARunLevelFlagThatSurvivesRestore() {
        val b = budget()
        assertTrue(b.reflectionAvailable())
        b.markReflectionUsed()
        assertTrue(b.reflectionUsed)
        assertFalse(b.reflectionAvailable())
        b.markReflectionUsed()
        assertFalse(b.reflectionAvailable())
        // S-21: a ResumeBundle restores the run-scoped counter instead of resetting it.
        b.restoreReflectionUsed(false)
        assertTrue(b.reflectionAvailable())
        b.restoreReflectionUsed(true)
        assertFalse(b.reflectionAvailable())
        assertTrue(b.reflectionUsed)
    }

    @Test
    fun usageReportsAllFourCounters() {
        now = 0L
        val b = budget()
        b.consumeStep(250, 3, 6)
        b.consumeProviderCall()
        now = 400L
        assertEquals(RunBudgetUsage(steps = 1, providerCalls = 1, contextItems = 6, wallMs = 400L), b.usage())
        b.consumeStep(500, 1, 2)
        // elapsed 250 + 500 beats the injected clock (400): the larger of the two wins.
        assertEquals(RunBudgetUsage(steps = 2, providerCalls = 1, contextItems = 2, wallMs = 750L), b.usage())
    }

    @Test
    fun budgetSpecDerivesFromConstantsAndValidatesCounters() {
        val s = RunBudgetSpec.fromConstants(RkConstants.DEFAULT)
        assertEquals(40, s.maxSteps)
        assertEquals(24, s.maxProviderCalls)
        assertEquals(64, s.maxContextItems)
        assertEquals(900_000L, s.maxWallMs)
        try {
            RunBudgetSpec(0, 1, 1, 1)
            fail("max_steps must be positive")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        try {
            RunBudgetSpec(1, 0, 1, 1)
            fail("max_provider_calls must be positive")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        try {
            RunBudgetSpec(1, 1, 0, 1)
            fail("max_context_items must be positive")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        try {
            RunBudgetSpec(1, 1, 1, 0)
            fail("max_wall_ms must be positive")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun exhaustionEnumIsOrderedByJudgementPriority() {
        assertEquals(
            listOf(Exhaustion.NONE, Exhaustion.STEPS, Exhaustion.PROVIDER_CALLS, Exhaustion.CONTEXT, Exhaustion.WALL_MS),
            Exhaustion.entries,
        )
    }
}
