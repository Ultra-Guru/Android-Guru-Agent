package com.arox.agent.core.mcode.evidence

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [EvidencePrecedence] 测试：rank 最低者胜（执行器回执 > 装配/快照 > provider 自述 > 模型推断），
 * 同级冲突第一条胜但全部记录，mismatchCount 只统计与胜者取值不同的败者。
 */
class EvidencePrecedenceTest {

    private val screenFromReceipt = EvidenceClaim(EvidenceSource.EXECUTOR_RECEIPT, JsonPrimitive("Home"), ref = "journal://run-1/receipt/rc-1")
    private val screenFromSnapshot = EvidenceClaim(EvidenceSource.ASSEMBLY_OR_SNAPSHOT, JsonPrimitive("Home"), ref = "snapshot://snap-3")
    private val screenFromProvider = EvidenceClaim(EvidenceSource.PROVIDER_CLAIM, JsonPrimitive("Login"), ref = "blob://resp-9")
    private val screenFromModel = EvidenceClaim(EvidenceSource.MODEL_INFERENCE, JsonPrimitive("Settings"))

    @Test
    fun `ranks are ordered receipt then snapshot then provider then model`() {
        assertEquals(1, EvidenceSource.EXECUTOR_RECEIPT.rank)
        assertEquals(2, EvidenceSource.ASSEMBLY_OR_SNAPSHOT.rank)
        assertEquals(3, EvidenceSource.PROVIDER_CLAIM.rank)
        assertEquals(4, EvidenceSource.MODEL_INFERENCE.rank)
    }

    @Test
    fun `lowest rank wins regardless of input order and losers are ranked`() {
        val decision = EvidencePrecedence.resolve(listOf(screenFromModel, screenFromProvider, screenFromReceipt, screenFromSnapshot))
        assertEquals(screenFromReceipt, decision.winner)
        assertEquals(listOf(screenFromSnapshot, screenFromProvider, screenFromModel), decision.losers)
        assertEquals(2, decision.mismatchCount)
    }

    @Test
    fun `ties on the same rank keep the first claim and record every loser`() {
        val otherProvider = EvidenceClaim(EvidenceSource.PROVIDER_CLAIM, JsonPrimitive("Search"), ref = "blob://resp-10")
        val decision = EvidencePrecedence.resolve(listOf(screenFromProvider, otherProvider))
        assertEquals(screenFromProvider, decision.winner)
        assertEquals(listOf(otherProvider), decision.losers)
        assertEquals(1, decision.mismatchCount)

        val sameValueTwice = EvidencePrecedence.resolve(listOf(screenFromProvider, screenFromProvider.copy(ref = "blob://other")))
        assertEquals(screenFromProvider, sameValueTwice.winner)
        assertEquals(0, sameValueTwice.mismatchCount)
        assertEquals(1, sameValueTwice.losers.size)
    }

    @Test
    fun `mismatchCount ignores losers that agree with the winner and uses canonical json equality`() {
        val agreeingModel = screenFromModel.copy(value = JsonPrimitive("Home"))
        val decision = EvidencePrecedence.resolve(listOf(screenFromReceipt, agreeingModel, screenFromProvider))
        assertEquals(screenFromReceipt, decision.winner)
        assertEquals(1, decision.mismatchCount)

        // "1"（字符串）与 1（数字）是不同值；键序不同的对象是同一值。
        val numeric = EvidenceClaim(EvidenceSource.EXECUTOR_RECEIPT, buildJsonObject { put("a", 1); put("b", 2) })
        val reordered = EvidenceClaim(EvidenceSource.MODEL_INFERENCE, buildJsonObject { put("b", 2); put("a", 1) })
        val stringOne = EvidenceClaim(EvidenceSource.ASSEMBLY_OR_SNAPSHOT, buildJsonObject { put("a", "1"); put("b", 2) })
        val mixed = EvidencePrecedence.resolve(listOf(numeric, reordered, stringOne))
        assertEquals(1, mixed.mismatchCount)
        assertEquals(listOf(stringOne, reordered), mixed.losers)
    }

    @Test
    fun `a single claim wins with no losers and empty input is rejected`() {
        val decision = EvidencePrecedence.resolve(listOf(screenFromModel))
        assertEquals(screenFromModel, decision.winner)
        assertTrue(decision.losers.isEmpty())
        assertEquals(0, decision.mismatchCount)
        assertThrows(IllegalArgumentException::class.java) { EvidencePrecedence.resolve(emptyList()) }
        assertNotEquals(screenFromReceipt, screenFromSnapshot)
    }
}
