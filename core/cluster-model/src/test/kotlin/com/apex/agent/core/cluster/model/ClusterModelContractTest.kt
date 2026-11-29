package com.apex.agent.core.cluster.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanGraphTest {

    private fun sub(id: String) = SubTask(
        id = SubTaskId(id),
        assignee = AgentSlotId("slot-a"),
        title = id,
        budget = Budget(BudgetId("w"), taskTokens = 1000, wallClockMillis = 60_000),
        idempotencyKey = "k-$id",
    )

    @Test
    fun `diamond dag has valid topological order`() {
        val g = PlanGraph(
            taskId = ClusterTaskId("t"),
            nodes = listOf(sub("a"), sub("b"), sub("c"), sub("d")),
            dependencies = mapOf("a" to setOf("b", "c"), "b" to setOf("d"), "c" to setOf("d")),
        )
        val order = g.topologicalOrder()
        assertNotNull(order)
        val idx = order!!.map { it.v }.withIndex().associate { it.value to it.index }
        assertTrue(idx["a"]!! < idx["b"]!!)
        assertTrue(idx["a"]!! < idx["c"]!!)
        assertTrue(idx["b"]!! < idx["d"]!!)
        assertTrue(idx["c"]!! < idx["d"]!!)
        assertFalse(g.isCyclic())
    }

    @Test
    fun `cycle is detected and topological order is null`() {
        val g = PlanGraph(
            taskId = ClusterTaskId("t"),
            nodes = listOf(sub("a"), sub("b")),
            dependencies = mapOf("a" to setOf("b"), "b" to setOf("a")),
        )
        assertTrue(g.isCyclic())
        assertNull(g.topologicalOrder())
    }

    @Test
    fun `dependency density matches edge count over max pairs`() {
        val g = PlanGraph(
            taskId = ClusterTaskId("t"),
            nodes = listOf(sub("a"), sub("b"), sub("c"), sub("d")),
            dependencies = mapOf("a" to setOf("b", "c")),
        )
        // n=4 → max pairs = 6, edges = 2 → 1/3
        assertEquals(1f / 3f, g.dependencyDensity(), 0.001f)
    }
}

class BudgetTest {

    @Test
    fun `usage accumulates per slot and total`() {
        var b = Budget(BudgetId("w"), taskTokens = 1000, wallClockMillis = 60_000)
        b = b.withUsage(AgentSlotId("s1"), 100)
        b = b.withUsage(AgentSlotId("s1"), 50)
        b = b.withUsage(AgentSlotId("s2"), 30)
        assertEquals(180, b.usedTokens)
        assertEquals(150, b.slotUsed(AgentSlotId("s1")))
        assertEquals(30, b.slotUsed(AgentSlotId("s2")))
        assertEquals(0.82f, b.headroom(), 0.001f)
    }

    @Test
    fun `hard stop triggers exhaustion while soft does not`() {
        val hard = Budget(BudgetId("w"), taskTokens = 100, usedTokens = 100, wallClockMillis = 1, hardStop = true)
        val soft = hard.copy(hardStop = false)
        assertTrue(hard.isExhausted())
        assertFalse(soft.isExhausted())
    }
}

class ContractBlockTest {

    @Test
    fun `overlapping file ownership is reported per glob`() {
        val block = ContractBlock(
            fileOwnership = mapOf(
                "slot-a" to listOf("src/a.kt", "src/shared.kt"),
                "slot-b" to listOf("src/b.kt", "src/shared.kt"),
            ),
        )
        val overlaps = block.ownershipOverlaps()
        assertEquals(1, overlaps.size)
        assertEquals(setOf("slot-a", "slot-b"), overlaps["src/shared.kt"])
    }

    @Test
    fun `disjoint ownership has no overlap`() {
        val block = ContractBlock(
            fileOwnership = mapOf("slot-a" to listOf("src/a.kt"), "slot-b" to listOf("src/b.kt")),
        )
        assertTrue(block.ownershipOverlaps().isEmpty())
    }
}

class UsageTest {

    @Test
    fun `billable applies cache weights`() {
        val u = Usage(inputTokens = 100, outputTokens = 50, cacheReadTokens = 200, cacheWriteTokens = 100)
        // 100 + 50 + 200*0.1 + 100*0.25 = 100 + 50 + 20 + 25 = 195
        assertEquals(195, u.billable())
    }

    @Test
    fun `usage merge sums all fields`() {
        val a = Usage(inputTokens = 10, outputTokens = 5)
        val b = Usage(inputTokens = 1, outputTokens = 2, mWh = 3)
        val c = a.plus(b)
        assertEquals(11, c.inputTokens)
        assertEquals(7, c.outputTokens)
        assertEquals(3, c.mWh)
    }
}

class GoalContractTest {

    @Test
    fun `goal without mapped evidence is not verifiable`() {
        val g = GoalContract(
            statement = "做点东西",
            criteria = listOf(AcceptanceCriterion("c1", "看起来不错", evidenceKind = null)),
        )
        assertFalse(g.verifiable)
    }

    @Test
    fun `goal with all criteria mapped is verifiable`() {
        val g = GoalContract(
            statement = "重构鉴权",
            criteria = listOf(AcceptanceCriterion("c1", "jvmTest 通过", EvidenceKind.TEST)),
        )
        assertTrue(g.verifiable)
    }
}
