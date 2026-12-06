package com.arox.agent.core.mcode.context

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.mcode.verdict.TerminalVerdict
import com.arox.agent.core.mcode.verdict.Verdict
import com.arox.agent.core.mcode.verdict.VerdictLevel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ContextCurator 契约锁（卷04 §8 + A4-1）：增量 delta 与冲突标记、use_count / 正负反馈的来源白名单、
 * 剪枝窗口与 pruned_hash、坍缩信号、剪枝触发条件。全部为确定性规则，不涉及 LLM。
 */
class ContextCuratorTest {

    private val curator = ContextCurator()

    private fun note(id: String, text: String, feedback: PlanNoteFeedback = PlanNoteFeedback()) = PlanNote(
        entryId = id,
        text = text,
        feedback = feedback,
    )

    private fun context(
        notes: List<PlanNote> = emptyList(),
        observations: List<String> = emptyList(),
        k: Int = 5,
        constraints: List<String> = emptyList(),
        stateCarryRef: String? = null,
        terminalSpecRef: String? = null,
    ) = CognitiveContext(
        contextId = "cx-1",
        runId = "run-1",
        planNotes = PlanNotes(entries = notes),
        recentObservations = RecentObservations(k = k, items = observations),
        openConstraints = constraints,
        stateCarryRef = stateCarryRef,
        terminalSpecRef = terminalSpecRef,
    )

    private fun verdict(
        verdict: Verdict,
        level: VerdictLevel = VerdictLevel.NAMED_VALIDATORS,
        reason: ReasonCode = ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED,
    ) = TerminalVerdict(verdict = verdict, level = level, specId = "ts-1", stateBeliefId = "sb-1", reasonCode = reason)

    private fun entry(notes: PlanNotes, id: String) = notes.entries.first { it.entryId == id }

    // ── applyNoteDelta ─────────────────────────────────────────────────────────

    @Test
    fun `applyNoteDelta 追加条目并保持 incremental_delta 模式`() {
        val notes = curator.applyNoteDelta(PlanNotes(), note("note-1", "notification.toggle 每次重新取树"))
        assertEquals(1, notes.entries.size)
        assertEquals(PlanNotes.MODE_INCREMENTAL_DELTA, notes.notesMode)
        assertEquals("notification.toggle", notes.entries[0].text.substringBefore(' '))
        assertFalse(notes.entries[0].conflict)
        assertEquals(0, notes.entries[0].useCount)
    }

    @Test
    fun `applyNoteDelta 同 functional_key 的两条都保留并标 conflict`() {
        val first = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha 开关在通知页"))
        val second = curator.applyNoteDelta(first, note("note-2", "alpha 开关在显示页"))
        assertEquals(listOf("note-1", "note-2"), second.entries.map { it.entryId })
        assertTrue(second.entries.all { it.conflict })
    }

    @Test
    fun `applyNoteDelta 不同 functional_key 不标 conflict 且冲突标记按分组重算`() {
        var notes = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha 开关在通知页"))
        notes = curator.applyNoteDelta(notes, note("note-2", "beta 开关在显示页"))
        assertTrue(notes.entries.none { it.conflict })
        notes = curator.applyNoteDelta(notes, note("note-3", "alpha 开关在声音页"))
        assertTrue(entry(notes, "note-1").conflict)
        assertTrue(entry(notes, "note-3").conflict)
        assertFalse(entry(notes, "note-2").conflict)
    }

    @Test
    fun `applyNoteDelta 同 entry_id 原位替换不产生重复`() {
        val first = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha 旧说法"))
        val second = curator.applyNoteDelta(first, note("note-1", "alpha 新说法"))
        assertEquals(1, second.entries.size)
        assertEquals("alpha 新说法", second.entries[0].text)
        assertFalse(second.entries[0].conflict)
    }

    @Test
    fun `applyNoteDelta 拒绝空 entry_id 与空 text`() {
        assertThrows(IllegalArgumentException::class.java) { curator.applyNoteDelta(PlanNotes(), note("", "x")) }
        assertThrows(IllegalArgumentException::class.java) { curator.applyNoteDelta(PlanNotes(), note("note-1", "   ")) }
    }

    @Test
    fun `functionalKey 取首个空白前 token`() {
        assertEquals("alpha", ContextCurator.functionalKey("alpha beta gamma"))
        assertEquals("alpha", ContextCurator.functionalKey("  alpha\tbeta"))
        assertEquals("", ContextCurator.functionalKey("   "))
    }

    // ── onUse / onTerminal（A4-1）──────────────────────────────────────────────

    @Test
    fun `onUse 仅在执行器返回非 SCHEMA_INVALID 时 use_count 加一并记 execution_receipt`() {
        val notes = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha 开关"))
        val used = curator.onUse(notes, "note-1", executorOutcomeWasSchemaInvalid = false)
        assertEquals(1, entry(used, "note-1").useCount)
        assertEquals("execution_receipt", entry(used, "note-1").feedback.source)
        val twice = curator.onUse(used, "note-1", executorOutcomeWasSchemaInvalid = false)
        assertEquals(2, entry(twice, "note-1").useCount)
    }

    @Test
    fun `onUse 在 SCHEMA_INVALID 或未命中 entry_id 时原样返回`() {
        val notes = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha 开关"))
        assertSame(notes, curator.onUse(notes, "note-1", executorOutcomeWasSchemaInvalid = true))
        assertSame(notes, curator.onUse(notes, "missing", executorOutcomeWasSchemaInvalid = false))
        assertEquals(0, notes.entries[0].useCount)
    }

    @Test
    fun `onUse 只传播 M-15 白名单内的 feedback 来源`() {
        val modelPraised = PlanNote(entryId = "note-1", text = "alpha", feedback = PlanNoteFeedback(positive = 5, source = "model_self"))
        val notes = PlanNotes(entries = listOf(modelPraised))
        val used = curator.onUse(notes, "note-1", executorOutcomeWasSchemaInvalid = false)
        assertEquals("execution_receipt", entry(used, "note-1").feedback.source)
        assertEquals(5, entry(used, "note-1").feedback.positive)
        val mixed = PlanNotes(entries = listOf(modelPraised.copy(feedback = PlanNoteFeedback(source = "terminal_verdict+model_self"))))
        assertEquals("execution_receipt+terminal_verdict", entry(curator.onUse(mixed, "note-1", false), "note-1").feedback.source)
    }

    @Test
    fun `onTerminal 程序化 SUCCESS 才加 positive 并记 terminal_verdict`() {
        val notes = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha"))
        val praised = curator.onTerminal(notes, verdict(Verdict.SUCCESS))
        assertEquals(1, entry(praised, "note-1").feedback.positive)
        assertEquals(0, entry(praised, "note-1").feedback.negative)
        assertEquals("terminal_verdict", entry(praised, "note-1").feedback.source)
        assertEquals(0, entry(praised, "note-1").useCount)
    }

    @Test
    fun `onTerminal KERNEL_SELF 自评 SUCCESS 与非通过码的 SUCCESS 都不计反馈`() {
        val notes = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha"))
        val selfEvaluated = curator.onTerminal(notes, verdict(Verdict.SUCCESS, level = VerdictLevel.KERNEL_SELF))
        assertSame(notes, selfEvaluated)
        val wrongReason = curator.onTerminal(notes, verdict(Verdict.SUCCESS, reason = ReasonCode.VALIDATOR_FAILED))
        assertSame(notes, wrongReason)
    }

    @Test
    fun `onTerminal 非 SUCCESS 终态按 reason_code 加 negative`() {
        val base = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha"))
        for (v in Verdict.entries.filter { it != Verdict.SUCCESS }) {
            val result = curator.onTerminal(base, verdict(v, reason = ReasonCode.VALIDATOR_FAILED))
            assertEquals("negative for $v", 1, entry(result, "note-1").feedback.negative)
            assertEquals("positive untouched for $v", 0, entry(result, "note-1").feedback.positive)
            assertEquals("reason_code", entry(result, "note-1").feedback.source)
        }
    }

    @Test
    fun `onTerminal 来源 token 累积并按白名单顺序输出`() {
        val notes = curator.applyNoteDelta(PlanNotes(), note("note-1", "alpha"))
        val used = curator.onUse(notes, "note-1", executorOutcomeWasSchemaInvalid = false)
        val praised = curator.onTerminal(used, verdict(Verdict.SUCCESS))
        assertEquals("execution_receipt+terminal_verdict", entry(praised, "note-1").feedback.source)
        val failed = curator.onTerminal(praised, verdict(Verdict.FAILED, reason = ReasonCode.CONSENT_DENIED))
        val fb = entry(failed, "note-1").feedback
        assertEquals(1, fb.positive)
        assertEquals(1, fb.negative)
        assertEquals("execution_receipt+terminal_verdict+reason_code", fb.source)
    }

    // ── prune / recordObservation / shouldPrune（§8.4）─────────────────────────

    @Test
    fun `prune 只留最近 K 条并记录被剪 id 列表的规范哈希`() {
        val ctx = context(observations = listOf("e-1", "e-2", "e-3", "e-4", "e-5", "e-6", "e-7", "e-8"))
        assertTrue(curator.shouldPrune(ctx))
        val pruned = curator.prune(ctx)
        assertEquals(listOf("e-4", "e-5", "e-6", "e-7", "e-8"), pruned.recentObservations.items)
        assertEquals(5, pruned.recentObservations.k)
        val expected = RkJson.hashRef(RkJson.canonical(JsonArray(listOf("e-1", "e-2", "e-3").map { JsonPrimitive(it) })))
        assertEquals(expected, pruned.recentObservations.prunedHash)
        assertEquals(ContextCurator.prunedHashRef(listOf("e-1", "e-2", "e-3")), pruned.recentObservations.prunedHash)
        assertFalse(curator.shouldPrune(pruned))
    }

    @Test
    fun `prune 不修改入参并保留 open_constraints 与 state_carry_ref`() {
        val ctx = context(
            observations = listOf("e-1", "e-2", "e-3", "e-4", "e-5", "e-6"),
            constraints = listOf("no_cross_app_credential_reuse", "per_call_consent_required"),
            stateCarryRef = "sc-t42",
            terminalSpecRef = "ts-t42",
        )
        val pruned = curator.prune(ctx)
        assertEquals(6, ctx.recentObservations.items.size)
        assertNull(ctx.recentObservations.prunedHash)
        assertEquals(ctx.openConstraints, pruned.openConstraints)
        assertEquals("sc-t42", pruned.stateCarryRef)
        assertEquals("ts-t42", pruned.terminalSpecRef)
        assertEquals("cx-1", pruned.contextId)
    }

    @Test
    fun `prune 与 recordObservation 把 item_count 更新为 notes + observations + constraints`() {
        val ctx = context(
            notes = listOf(note("n-1", "a"), note("n-2", "b"), note("n-3", "c")),
            observations = listOf("e-1", "e-2", "e-3", "e-4", "e-5", "e-6", "e-7"),
            constraints = listOf("c-1", "c-2"),
        )
        assertEquals(12, curator.itemCount(ctx))
        val pruned = curator.prune(ctx)
        assertEquals(10, pruned.itemCount)
        assertEquals(10, curator.itemCount(pruned))
        val recorded = curator.recordObservation(pruned, "e-8")
        assertEquals(10, recorded.itemCount)
        assertEquals(listOf("e-4", "e-5", "e-6", "e-7", "e-8"), recorded.recentObservations.items)
    }

    @Test
    fun `prune 在窗口合规时幂等且不覆盖已有 pruned_hash`() {
        val ctx = context(observations = listOf("e-1", "e-2"))
        val pruned = curator.prune(ctx)
        assertEquals(ctx, pruned.copy(itemCount = ctx.itemCount))
        assertNull(pruned.recentObservations.prunedHash)
        val withHash = ctx.copy(recentObservations = RecentObservations(k = 5, items = listOf("e-1", "e-2"), prunedHash = "sha256:old"))
        assertEquals("sha256:old", curator.prune(withHash).recentObservations.prunedHash)
    }

    @Test
    fun `prune 采用上下文自带的 K 而非常量默认`() {
        val ctx = context(observations = listOf("e-1", "e-2", "e-3", "e-4", "e-5"), k = 2)
        assertTrue(curator.shouldPrune(ctx))
        val pruned = curator.prune(ctx)
        assertEquals(2, pruned.recentObservations.k)
        assertEquals(listOf("e-4", "e-5"), pruned.recentObservations.items)
        assertEquals(ContextCurator.prunedHashRef(listOf("e-1", "e-2", "e-3")), pruned.recentObservations.prunedHash)
    }

    @Test
    fun `recordObservation 追加到窗口并在超出 K 时淘汰最旧一条留哈希`() {
        var ctx = context()
        repeat(5) { i -> ctx = curator.recordObservation(ctx, "e-${i + 1}") }
        assertEquals(listOf("e-1", "e-2", "e-3", "e-4", "e-5"), ctx.recentObservations.items)
        assertNull(ctx.recentObservations.prunedHash)
        assertEquals(5, ctx.itemCount)
        ctx = curator.recordObservation(ctx, "e-6")
        assertEquals(listOf("e-2", "e-3", "e-4", "e-5", "e-6"), ctx.recentObservations.items)
        assertEquals(ContextCurator.prunedHashRef(listOf("e-1")), ctx.recentObservations.prunedHash)
        assertEquals(5, ctx.itemCount)
        assertEquals(0, curator.collapseSignals(ctx).size)
    }

    @Test
    fun `recordObservation 拒绝空引用`() {
        assertThrows(IllegalArgumentException::class.java) { curator.recordObservation(context(), " ") }
    }

    // ── collapseSignals（§8.5）─────────────────────────────────────────────────

    @Test
    fun `collapseSignals 检出笔记冲突（标记或重算）`() {
        val marked = context(notes = listOf(note("n-1", "alpha x").copy(conflict = true)))
        assertEquals(listOf(CollapseSignal.CONTRADICTORY_NOTES), curator.collapseSignals(marked))
        val notes = curator.applyNoteDelta(curator.applyNoteDelta(PlanNotes(), note("n-1", "alpha x")), note("n-2", "alpha y"))
        val recomputed = notes.copy(entries = notes.entries.map { it.copy(conflict = false) })
        assertEquals(listOf(CollapseSignal.CONTRADICTORY_NOTES), curator.collapseSignals(context(notes = recomputed.entries)))
        assertTrue(curator.collapseSignals(context(notes = notes.entries)).contains(CollapseSignal.CONTRADICTORY_NOTES))
    }

    @Test
    fun `collapseSignals 检出 open_constraints 丢失`() {
        val noConstraintsWithSpec = context(terminalSpecRef = "ts-t42")
        assertEquals(listOf(CollapseSignal.OPEN_CONSTRAINTS_LOST), curator.collapseSignals(noConstraintsWithSpec))
        val fewerThanExpected = context(constraints = listOf("c-1", "c-2"))
        assertTrue(curator.collapseSignals(fewerThanExpected, expectedConstraintCount = 3).contains(CollapseSignal.OPEN_CONSTRAINTS_LOST))
        assertTrue(curator.collapseSignals(fewerThanExpected, expectedConstraintCount = 2).isEmpty())
        assertTrue(curator.collapseSignals(context()).isEmpty())
    }

    @Test
    fun `collapseSignals 在期望携带却无 state_carry_ref 时报警`() {
        val ctx = context()
        assertTrue(curator.collapseSignals(ctx, expectStateCarry = true).contains(CollapseSignal.STATE_CARRY_LOST))
        val carried = ctx.copy(stateCarryRef = "sc-t42")
        assertTrue(curator.collapseSignals(carried, expectStateCarry = true).isEmpty())
    }

    @Test
    fun `collapseSignals 信号顺序固定且正常上下文无信号`() {
        val conflicting = curator.applyNoteDelta(curator.applyNoteDelta(PlanNotes(), note("n-1", "alpha x")), note("n-2", "alpha y"))
        val healthy = context(notes = listOf(note("n-1", "alpha x")), observations = listOf("e-1", "e-2"), constraints = listOf("c-1"), stateCarryRef = "sc-1", terminalSpecRef = "ts-1")
        assertTrue(curator.collapseSignals(healthy, expectedConstraintCount = 1, expectStateCarry = true).isEmpty())
        val collapsed = healthy.copy(
            planNotes = conflicting,
            openConstraints = emptyList(),
            stateCarryRef = null,
        )
        assertEquals(
            listOf(CollapseSignal.CONTRADICTORY_NOTES, CollapseSignal.OPEN_CONSTRAINTS_LOST, CollapseSignal.STATE_CARRY_LOST),
            curator.collapseSignals(collapsed, expectedConstraintCount = 1, expectStateCarry = true),
        )
        assertNotNull(collapsed.terminalSpecRef)
    }

    // ── shouldPrune（S-04 / M-06）──────────────────────────────────────────────

    @Test
    fun `shouldPrune 仅在超过 max_context_items 或窗口超限时为真`() {
        val small = ContextCurator(RkConstants(maxContextItems = 4))
        val within = context(notes = listOf(note("n-1", "a"), note("n-2", "b")), observations = listOf("e-1", "e-2"))
        assertFalse(small.shouldPrune(within.copy(itemCount = small.itemCount(within))))
        val overByItems = context(notes = listOf(note("n-1", "a"), note("n-2", "b"), note("n-3", "c")), observations = listOf("e-1", "e-2"))
        assertTrue(small.shouldPrune(overByItems))
        assertTrue(small.shouldPrune(within.copy(itemCount = 5)))
        val overByWindow = context(observations = listOf("e-1", "e-2", "e-3", "e-4", "e-5", "e-6"))
        assertTrue(curator.shouldPrune(overByWindow))
        assertFalse(curator.shouldPrune(overByWindow.copy(recentObservations = RecentObservations(k = 6, items = overByWindow.recentObservations.items))))
        assertEquals(64, RkConstants.DEFAULT.maxContextItems)
        assertEquals(5, RkConstants.DEFAULT.recentObservationsK)
    }
}
