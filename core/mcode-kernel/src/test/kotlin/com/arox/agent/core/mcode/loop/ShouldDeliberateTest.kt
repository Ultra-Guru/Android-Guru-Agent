package com.arox.agent.core.mcode.loop

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.context.CognitiveContext
import com.arox.agent.core.mcode.context.PlanNote
import com.arox.agent.core.mcode.context.PlanNotes
import com.arox.agent.core.mcode.grounding.BeliefAssertion
import com.arox.agent.core.mcode.grounding.Confidence
import com.arox.agent.core.mcode.grounding.DriftSignal
import com.arox.agent.core.mcode.grounding.GoalDelta
import com.arox.agent.core.mcode.grounding.StateBelief
import com.arox.agent.core.mcode.loop.ShouldDeliberate.Cadence
import com.arox.agent.core.mcode.verdict.RunBudgetSpec
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Ignore
import org.junit.Test

/**
 * `shouldDeliberate()` 闸门（卷02 §9.2，ADR-42）：任一条件为真即 FULL_REASONING；
 * 只有全清才 FAST_PATH。每个条件单独翻转，确保没有条件被别的条件掩盖。
 */
class ShouldDeliberateTest {

    private val gate = ShouldDeliberate()
    private var now = 0L
    private val budget = RunBudget(RunBudgetSpec.fromConstants(RkConstants.DEFAULT)) { now }

    private fun belief(assertions: List<BeliefAssertion> = emptyList()) = StateBelief(
        stateBeliefId = "b-1",
        runId = "run-1",
        step = 7,
        assemblyId = "asm-1",
        capabilitySnapshotVersion = 1,
        slotGeneration = 0,
        protocolVersion = 1,
        assertions = assertions,
        beliefHash = "sha256:belief",
        createdAt = 0L,
    )

    private fun delta(drift: DriftSignal = DriftSignal.none) = GoalDelta(
        goalDeltaId = "gd-1",
        stateBeliefId = "b-1",
        unmet = emptyList(),
        satisfied = listOf("last.ok"),
        distance = 0,
        monotonicOk = true,
        driftSignal = drift,
    )

    private fun context(notes: List<PlanNote> = emptyList()) =
        CognitiveContext(contextId = "cx-1", runId = "run-1", planNotes = PlanNotes(entries = notes))

    /** 全清输入：默认 stepIndex = 7（非 deliberateEvery 周期点）。 */
    private fun input(
        b: StateBelief = belief(),
        d: GoalDelta = delta(),
        ctx: CognitiveContext = context(),
        stepIndex: Int = 7,
        assemblyChanged: Boolean = false,
        hasProcedure: Boolean = true,
        fastPath: Boolean = true,
        requiredNoteKeys: Set<String> = emptySet(),
        force: Boolean = false,
    ) = ShouldDeliberate.Input(
        belief = b,
        delta = d,
        context = ctx,
        budget = budget,
        stepIndex = stepIndex,
        assemblyChangedSinceLastStep = assemblyChanged,
        hasVerifiedProcedure = hasProcedure,
        fastPathEnabled = fastPath,
        requiredNoteKeys = requiredNoteKeys,
        forceFullReasoning = force,
    )

    @Test
    fun allClearTakesTheFastPath() {
        assertEquals(Cadence.FAST_PATH, gate.decide(input()))
        assertEquals(Cadence.FAST_PATH, gate.decide(input(stepIndex = 1)))
        assertEquals(Cadence.FAST_PATH, gate.decide(input(stepIndex = 9)))
    }

    @Test
    fun reflectionAlreadyUsedForcesFullReasoning() {
        budget.markReflectionUsed()
        assertEquals(Cadence.FULL_REASONING, gate.decide(input()))
        budget.restoreReflectionUsed(false)
        assertEquals(Cadence.FAST_PATH, gate.decide(input()))
    }

    @Test
    fun anyDriftSignalForcesFullReasoning() {
        for (drift in DriftSignal.entries) {
            val expected = if (drift == DriftSignal.none) Cadence.FAST_PATH else Cadence.FULL_REASONING
            assertEquals("drift=$drift", expected, gate.decide(input(d = delta(drift))))
        }
    }

    @Test
    fun lowConfidenceAssertionForcesFullReasoning() {
        val low = belief(listOf(BeliefAssertion("host.ocr", JsonPrimitive("Settings"), confidence = Confidence.low, reconfirmed = true)))
        val high = belief(listOf(BeliefAssertion("host.tree", JsonPrimitive("Settings"), confidence = Confidence.high)))
        val authoritative = belief(listOf(BeliefAssertion("last.ok", JsonPrimitive(true), confidence = Confidence.authoritative)))
        assertEquals(Cadence.FULL_REASONING, gate.decide(input(b = low)))
        assertEquals(Cadence.FAST_PATH, gate.decide(input(b = high)))
        assertEquals(Cadence.FAST_PATH, gate.decide(input(b = authoritative)))
    }

    @Test
    fun assemblyChangeSinceLastStepForcesFullReasoning() {
        assertEquals(Cadence.FULL_REASONING, gate.decide(input(assemblyChanged = true)))
        assertEquals(Cadence.FAST_PATH, gate.decide(input(assemblyChanged = false)))
    }

    @Test
    fun missingRequiredNoteForcesFullReasoningAndAnyMatchingNoteSatisfies() {
        val keys = setOf("note-1")
        assertEquals(Cadence.FULL_REASONING, gate.decide(input(requiredNoteKeys = keys)))
        assertEquals(
            Cadence.FULL_REASONING,
            gate.decide(input(ctx = context(listOf(PlanNote(entryId = "note-2", text = "unrelated"))), requiredNoteKeys = keys)),
        )
        // The key must match the entry id or the start of the text; a mention in the middle does not count.
        assertEquals(
            Cadence.FULL_REASONING,
            gate.decide(input(ctx = context(listOf(PlanNote(entryId = "note-2", text = "a note-1 inside"))), requiredNoteKeys = keys)),
        )
        assertEquals(
            Cadence.FAST_PATH,
            gate.decide(input(ctx = context(listOf(PlanNote(entryId = "note-1", text = "anything"))), requiredNoteKeys = keys)),
        )
        assertEquals(
            Cadence.FAST_PATH,
            gate.decide(input(ctx = context(listOf(PlanNote(entryId = "note-9", text = "note-1: keep the receipt id"))), requiredNoteKeys = keys)),
        )
        // Several required keys with only one present is covered by everyRequiredNoteKeyMustBePresent (BUG).
        val both = setOf("note-1", "note-2")
        assertEquals(
            Cadence.FAST_PATH,
            gate.decide(
                input(
                    ctx = context(listOf(PlanNote(entryId = "note-1", text = "a"), PlanNote(entryId = "note-2", text = "b"))),
                    requiredNoteKeys = both,
                ),
            ),
        )
        // An empty required set never counts as missing.
        assertEquals(Cadence.FAST_PATH, gate.decide(input(requiredNoteKeys = emptySet())))
    }

    // BUG ShouldDeliberate.kt:47 - missingRequiredNote() is true only when NO required key matches ANY note
    // (`entries.none { n -> requiredNoteKeys.any { ... } }`), i.e. it treats the requirement as "any" instead of "all".
    // The KDoc of decide() requires "笔记齐全" (notes complete): with requiredNoteKeys = {note-1, note-2} and only
    // note-1 present the gate must go FULL_REASONING, but it currently returns FAST_PATH.
    @Ignore("BUG ShouldDeliberate.kt:47 - missingRequiredNote is any-match instead of all-required")
    @Test
    fun everyRequiredNoteKeyMustBePresent() {
        val both = setOf("note-1", "note-2")
        assertEquals(
            Cadence.FULL_REASONING,
            gate.decide(input(ctx = context(listOf(PlanNote(entryId = "note-1", text = "a"))), requiredNoteKeys = both)),
        )
        assertEquals(
            Cadence.FULL_REASONING,
            gate.decide(input(ctx = context(listOf(PlanNote(entryId = "note-2", text = "b"))), requiredNoteKeys = both)),
        )
    }

    @Test
    fun periodicCheckpointEveryDeliberateEveryStepsForcesFullReasoning() {
        for (step in listOf(0, 5, 10, 15, 40)) {
            assertEquals("stepIndex=$step", Cadence.FULL_REASONING, gate.decide(input(stepIndex = step)))
        }
        for (step in listOf(1, 2, 4, 6, 7, 9, 11, 14, 16)) {
            assertEquals("stepIndex=$step", Cadence.FAST_PATH, gate.decide(input(stepIndex = step)))
        }
    }

    @Test
    fun periodicCheckpointHonoursAnAssemblyTimeOverrideOfDeliberateEvery() {
        val every3 = ShouldDeliberate(RkConstants(deliberateEvery = 3))
        assertEquals(Cadence.FULL_REASONING, every3.decide(input(stepIndex = 3)))
        assertEquals(Cadence.FULL_REASONING, every3.decide(input(stepIndex = 9)))
        assertEquals(Cadence.FULL_REASONING, every3.decide(input(stepIndex = 0)))
        assertEquals(Cadence.FAST_PATH, every3.decide(input(stepIndex = 5)))
        assertEquals(Cadence.FAST_PATH, every3.decide(input(stepIndex = 10)))
    }

    @Test
    fun noVerifiedProcedureForcesFullReasoning() {
        assertEquals(Cadence.FULL_REASONING, gate.decide(input(hasProcedure = false)))
        assertEquals(Cadence.FAST_PATH, gate.decide(input(hasProcedure = true)))
    }

    @Test
    fun fastPathDisabledForcesFullReasoning() {
        assertEquals(Cadence.FULL_REASONING, gate.decide(input(fastPath = false)))
        assertEquals(Cadence.FAST_PATH, gate.decide(input(fastPath = true)))
    }

    @Test
    fun forceFullReasoningFlagForcesFullReasoning() {
        assertEquals(Cadence.FULL_REASONING, gate.decide(input(force = true)))
    }

    @Test
    fun everySingleConditionIndependentlyFlipsTheOtherwiseAllClearInput() {
        val low = belief(listOf(BeliefAssertion("host.ocr", JsonPrimitive("x"), confidence = Confidence.low, reconfirmed = true)))
        val singleFlips = listOf(
            input(b = low),
            input(d = delta(DriftSignal.CAPABILITY_DRIFT)),
            input(assemblyChanged = true),
            input(stepIndex = 5),
            input(hasProcedure = false),
            input(fastPath = false),
            input(force = true),
            input(requiredNoteKeys = setOf("missing-note")),
        )
        assertEquals(Cadence.FAST_PATH, gate.decide(input()))
        for (i in singleFlips) assertEquals(Cadence.FULL_REASONING, gate.decide(i))
        // The reflection flag is a property of the budget, not of the input record.
        budget.markReflectionUsed()
        assertEquals(Cadence.FULL_REASONING, gate.decide(input()))
    }

    @Test
    fun cadenceHasExactlyTwoValuesAndConstantsDefaultIsFive() {
        assertEquals(listOf(Cadence.FULL_REASONING, Cadence.FAST_PATH), Cadence.entries)
        assertEquals(5, RkConstants.DEFAULT.deliberateEvery)
    }
}
