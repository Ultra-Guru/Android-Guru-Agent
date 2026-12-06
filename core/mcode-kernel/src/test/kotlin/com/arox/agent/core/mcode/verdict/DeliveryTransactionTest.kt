package com.arox.agent.core.mcode.verdict

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.contract.AssertSource
import com.arox.agent.core.mcode.contract.ValidatorResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DeliveryTransaction（卷02 A2-12）：前像、authorized_diff 对照、验证门、报告分列、用户合并 / 丢弃、清理与回滚计划。
 */
class DeliveryTransactionTest {

    private val tx = DeliveryTransaction(setOf("src/**", "README.md"))
    private val pre = listOf(
        AffsPreImage("src/a.kt", 10, "sha256:a", 1),
        AffsPreImage("README.md", 20, "sha256:b", 2),
    )
    private val ok = listOf(
        ValidatorOutcome("validate.types", true),
        ValidatorOutcome("validate.unit", true),
    )
    private val failed = listOf(ValidatorOutcome("validate.types", false, "tsc error"))

    @Test
    fun `apply records pre images and stages`() {
        assertEquals(DeliveryState.Staged, tx.state)
        assertEquals(DeliveryState.Staged, tx.apply(pre))
        assertEquals(pre, tx.beforeImages)
        assertNull(tx.lastDiff)
    }

    @Test
    fun `diff accepts changes inside directory prefix and exact paths`() {
        tx.apply(pre)
        val check = tx.diff(
            listOf(
                FileChange("src/a.kt", FileChange.OP_MODIFY),
                FileChange("src/deep/nested/B.kt", FileChange.OP_ADD),
                FileChange("README.md", FileChange.OP_DELETE),
            ),
        )
        assertTrue(check.ok)
        assertTrue(check.excess.isEmpty())
        assertTrue(check.unauthorized.isEmpty())
        assertEquals(check, tx.lastDiff)
    }

    @Test
    fun `diff rejects excess paths with the difference listed`() {
        tx.apply(pre)
        val check = tx.diff(
            listOf(
                FileChange("src/a.kt", "modify"),
                FileChange("build/out.o", "add"),
                FileChange("srcx/escape.kt", "modify"),
                FileChange("README.md.bak", "modify"),
            ),
        )
        assertFalse(check.ok)
        assertEquals(listOf("build/out.o", "srcx/escape.kt", "README.md.bak"), check.excess.map { it.path })
        assertTrue(check.unauthorized.isEmpty())
        assertFalse(tx.lastDiff!!.ok)
    }

    @Test
    fun `diff flags unknown operations as unauthorized`() {
        tx.apply(pre)
        val check = tx.diff(listOf(FileChange("src/a.kt", "chmod"), FileChange("src/b.kt", "modify")))
        assertFalse(check.ok)
        assertTrue(check.excess.isEmpty())
        assertEquals(listOf("chmod"), check.unauthorized.map { it.op })
        assertEquals(listOf("src/a.kt"), check.unauthorized.map { it.path })
    }

    @Test
    fun `directory prefix matches the directory itself but not sibling directories`() {
        val strict = DeliveryTransaction(setOf("src/**"))
        assertTrue(strict.diff(listOf(FileChange("src", "modify"))).ok)
        assertFalse(strict.diff(listOf(FileChange("srcx/a.kt", "add"))).ok)
        assertFalse(strict.diff(listOf(FileChange("README.md", "modify"))).ok)

        val exact = DeliveryTransaction(setOf("README.md"))
        assertTrue(exact.diff(listOf(FileChange("README.md", "modify"))).ok)
        assertFalse(exact.diff(listOf(FileChange("README.md.bak", "modify"))).ok)
        assertFalse(exact.diff(listOf(FileChange("README.md/child", "add"))).ok)
    }

    @Test
    fun `rejected diff blocks validate and un-verifies`() {
        tx.apply(pre)
        assertTrue(tx.validate(ok))
        assertEquals(DeliveryState.Verified, tx.state)
        assertFalse(tx.diff(listOf(FileChange("etc/hosts", "modify"))).ok)
        assertEquals(DeliveryState.Staged, tx.state)
        assertFalse(tx.validate(ok))
        assertEquals(DeliveryState.Staged, tx.state)
        // 重新 diff 干净后才能再验证
        assertTrue(tx.diff(listOf(FileChange("src/a.kt", "modify"))).ok)
        assertTrue(tx.validate(ok))
        assertEquals(DeliveryState.Verified, tx.state)
    }

    @Test
    fun `validate passes to Verified and fails back to Staged`() {
        tx.apply(pre)
        assertFalse(tx.validate(failed))
        assertEquals(DeliveryState.Staged, tx.state)
        assertTrue(tx.validate(emptyList()))
        assertEquals(DeliveryState.Verified, tx.state)
        assertTrue(tx.validate(ok))
        assertEquals(DeliveryState.Verified, tx.state)
        assertFalse(tx.validate(ok + failed))
        assertEquals(DeliveryState.Staged, tx.state)
    }

    @Test
    fun `report separates programmatic and user confirmed items`() {
        val results = listOf(
            ValidatorResult("validate.types", true, assertSource = AssertSource.PROGRAMMATIC),
            ValidatorResult("toggle.visible", true, "user checked the switch", AssertSource.USER_CONFIRMED),
            ValidatorResult("validate.unit", false, "1 failed", AssertSource.PROGRAMMATIC),
        )
        val report = tx.reportResults(results)
        assertEquals(listOf("validate.types", "validate.unit"), report.programmaticallyVerified.map { it.verifier })
        assertEquals(listOf("toggle.visible"), report.userConfirmed.map { it.verifier })
        assertTrue(report.bySource(AssertSource.PROGRAMMATIC).all { it.assertSource == AssertSource.PROGRAMMATIC })
        assertTrue(report.bySource(AssertSource.USER_CONFIRMED).all { it.assertSource == AssertSource.USER_CONFIRMED })
        assertFalse(report.allPassed)
        assertTrue(tx.reportResults(results.filter { it.passed }).allPassed)
    }

    @Test
    fun `report of validator outcomes is programmatic only`() {
        val report = tx.report(ok)
        assertEquals(2, report.programmaticallyVerified.size)
        assertTrue(report.userConfirmed.isEmpty())
        assertTrue(report.allPassed)
        assertTrue(report.programmaticallyVerified.all { it.assertSource == AssertSource.PROGRAMMATIC })
        assertEquals(ok, listOf(ValidatorResult("validate.types", true), ValidatorResult("validate.unit", true)).toOutcomes())
        assertEquals(ValidatorOutcome("validate.types", false, "x"), ValidatorResult("validate.types", false, "x").toOutcome())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `delivery report refuses mixed assert sources`() {
        DeliveryReport(programmaticallyVerified = listOf(ValidatorResult("x", true, assertSource = AssertSource.USER_CONFIRMED)))
    }

    @Test
    fun `pre images and file changes are serializable contract shapes`() {
        val json = RkJson.strict.encodeToString(AffsPreImage.serializer(), pre.first())
        assertEquals("{\"path\":\"src/a.kt\",\"size\":10,\"sha256\":\"sha256:a\",\"mtime\":1}", json)
        val change = RkJson.strict.encodeToString(FileChange.serializer(), FileChange("src/a.kt", "delete"))
        assertEquals("{\"path\":\"src/a.kt\",\"op\":\"delete\"}", change)
    }

    @Test
    fun `awaitUserMerge merges or discards according to the user`() = runTest {
        val merge = DeliveryTransaction(setOf("src/**")).apply { apply(pre) }
        merge.validate(ok)
        var asked = 0
        assertEquals(DeliveryState.Merged, merge.awaitUserMerge { asked++; UserMergeDecision.MERGE })
        assertEquals(1, asked)
        assertEquals(DeliveryState.Cleaned, merge.cleanup())
        assertEquals(DeliveryState.Cleaned, merge.cleanup())

        val discard = DeliveryTransaction(setOf("src/**")).apply { apply(pre) }
        assertEquals(DeliveryState.Discarded, discard.awaitUserMerge { UserMergeDecision.DISCARD })
        assertEquals(DeliveryState.Cleaned, discard.cleanup())
    }

    @Test
    fun `awaitUserMerge is allowed straight from Staged`() = runTest {
        val staged = DeliveryTransaction(setOf("src/**")).apply { apply(pre) }
        assertEquals(DeliveryState.Merged, staged.awaitUserMerge { UserMergeDecision.MERGE })
    }

    @Test
    fun `awaitUserMerge stays awaiting when the decision is aborted`() = runTest {
        val pending = DeliveryTransaction(setOf("src/**")).apply { apply(pre) }
        val result = runCatching { pending.awaitUserMerge { throw IllegalStateException("user closed the dialog") } }
        assertTrue(result.isFailure)
        assertEquals(DeliveryState.AwaitingUserMerge, pending.state)
        assertEquals(DeliveryState.AwaitingUserMerge, pending.cleanup())
        assertEquals(DeliveryState.Discarded, pending.awaitUserMerge { UserMergeDecision.DISCARD })
    }

    @Test
    fun `cleanup only after merged or discarded and terminal states are inert`() = runTest {
        assertEquals(DeliveryState.Staged, tx.cleanup())
        tx.apply(pre)
        tx.validate(ok)
        assertEquals(DeliveryState.Verified, tx.cleanup())
        tx.awaitUserMerge { UserMergeDecision.MERGE }
        assertEquals(DeliveryState.Cleaned, tx.cleanup())

        var asked = 0
        assertEquals(DeliveryState.Cleaned, tx.awaitUserMerge { asked++; UserMergeDecision.DISCARD })
        assertEquals(0, asked)
        assertEquals(DeliveryState.Cleaned, tx.apply(pre))
        assertFalse(tx.validate(ok))
        assertEquals(pre, tx.beforeImages)
        assertTrue(tx.diff(listOf(FileChange("etc/hosts", "modify"))).excess.isNotEmpty())
        assertEquals(DeliveryState.Cleaned, tx.state)
    }

    @Test
    fun `rollbackPlan keeps the earliest pre image per path in reverse order`() {
        tx.apply(listOf(AffsPreImage("src/a.kt", 10, "sha256:1", 1), AffsPreImage("src/b.kt", 10, "sha256:2", 2)))
        tx.apply(listOf(AffsPreImage("src/a.kt", 12, "sha256:3", 3), AffsPreImage("README.md", 5, "sha256:4", 4)))
        val plan = tx.rollbackPlan()
        assertEquals(listOf("README.md", "src/b.kt", "src/a.kt"), plan.map { it.path })
        assertEquals("sha256:1", plan.last().sha256)
        assertEquals(4, tx.beforeImages.size)
        assertTrue(DeliveryTransaction(setOf("src/**")).rollbackPlan().isEmpty())
    }

    @Test
    fun `restaging after verified returns to Staged and keeps earlier images`() {
        tx.apply(pre)
        tx.validate(ok)
        assertEquals(DeliveryState.Staged, tx.apply(listOf(AffsPreImage("src/c.kt", 1, "sha256:c", 3))))
        assertEquals(3, tx.beforeImages.size)
    }
}
