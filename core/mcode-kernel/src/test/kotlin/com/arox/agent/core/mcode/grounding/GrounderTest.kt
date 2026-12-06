package com.arox.agent.core.mcode.grounding

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.DescriptorOrigin
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.error.CauseCode
import com.arox.agent.core.mcode.verdict.AssertionOp
import com.arox.agent.core.mcode.verdict.NavigationGate
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.mcode.verdict.RunBudgetSpec
import com.arox.agent.core.mcode.verdict.StateAssertion
import com.arox.agent.core.mcode.verdict.TerminalSpec
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/**
 * Grounder 契约测试（卷02 §3 S1 / §4）：证据 → StateBelief（键值 + 证据引用 + 三档置信）、GoalDelta、三类漂移信号。
 * Grounder 的 SignatureWindow 跨调用存活，所以每个序列都用一个专用实例。
 */
class GrounderTest {

    private val now = 10_000L
    private val readTool = ToolDescriptor(
        id = "mcode.local.read",
        namespace = "mcode.local",
        source = DescriptorOrigin.builtin("read", "1.0.0"),
        capability = "DEVICE_READ",
        inputSchema = buildJsonObject { put("type", "object") },
        definitionHash = "sha256:read",
    )
    private val assembly = AssemblyPlan(
        assemblyId = "asm-1",
        selected = listOf("mcode.local.read"),
        capabilitySnapshotVersion = 3,
        channel = Channel.sideload,
        slotGeneration = 1,
        protocolVersion = 2,
        planEpoch = 7,
        descriptors = mapOf("mcode.local.read" to readTool),
    )
    private val budgetSpec = RunBudgetSpec.fromConstants(RkConstants.DEFAULT)
    private val emptySpec = TerminalSpec(specId = "spec-1", taskFamily = "generic", budget = budgetSpec)
    private val goalSpec = TerminalSpec(
        specId = "spec-2",
        taskFamily = "navigation",
        stateAssertions = listOf(
            StateAssertion("last.ok", AssertionOp.eq, JsonPrimitive(true)),
            StateAssertion("foreground.package", AssertionOp.eq, JsonPrimitive("com.target")),
        ),
        budget = budgetSpec,
    )
    private val okSpec = goalSpec.copy(
        stateAssertions = listOf(StateAssertion("last.ok", AssertionOp.eq, JsonPrimitive(true))),
    )

    private fun okObs(id: String, uiTreeHash: String? = null, exitCode: Int? = 0) = Observation(
        ok = true,
        exitCode = exitCode,
        receiptId = id,
        finalReasonCode = ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED,
        uiTreeHash = uiTreeHash,
    )

    private fun failObs(
        id: String,
        reason: ReasonCode = ReasonCode.SCHEMA_INVALID,
        exitCode: Int? = 1,
        errorSignature: String? = null,
        capEvents: List<String> = emptyList(),
    ) = Observation.failure(id, reason, exitCode = exitCode, errorSignature = errorSignature, capEvents = capEvents)

    private fun snapshot(
        pkg: String? = "com.example.app",
        capturedAt: Long = now - 100,
        ttlMs: Long = 1_000,
        id: String = "snap-1",
        metrics: ScreenMetrics? = ScreenMetrics(1080, 2400, 2.75f),
        uiTreeHash: String? = null,
    ) = InitialGroundSnapshot(
        snapshotId = id,
        runId = "run-1",
        capturedAt = capturedAt,
        ttlMs = ttlMs,
        foregroundPackage = pkg,
        assemblyRef = "asm-1",
        screenMetrics = metrics,
        uiTreeHash = uiTreeHash,
    )

    private fun input(
        step: Int = 1,
        obs: List<Observation> = emptyList(),
        snap: InitialGroundSnapshot? = null,
        host: List<BeliefAssertion> = emptyList(),
        previous: StateBelief? = null,
        beliefId: String = "b-$step",
        channels: List<String> = emptyList(),
    ) = Grounder.Input(
        runId = "run-1",
        step = step,
        assembly = assembly,
        snapshot = snap,
        observations = obs,
        hostAssertions = host,
        previous = previous,
        beliefId = beliefId,
        now = now,
        perceptionChannels = channels,
    )

    // ── StateBelief from evidence ─────────────────────────────────────────────

    @Test
    fun stateBeliefFromAnObservationIsAuthoritativeWithObservationEvidence() {
        val out = Grounder().ground(input(obs = listOf(okObs("r-1", uiTreeHash = "uih-1"))), emptySpec, "gd-1")
        val b = out.belief
        assertEquals(listOf("last.ok", "last.exit_code", "ui_tree_hash", "last.reason_code"), b.assertions.map { it.key })
        assertEquals(JsonPrimitive(true), b.assertionValue("last.ok"))
        assertEquals(JsonPrimitive(0), b.assertionValue("last.exit_code"))
        assertEquals(JsonPrimitive("uih-1"), b.assertionValue("ui_tree_hash"))
        assertEquals(JsonPrimitive("ALL_REQUIRED_ASSERTIONS_PASSED"), b.assertionValue("last.reason_code"))
        for (a in b.assertions) {
            assertEquals(Confidence.authoritative, a.confidence)
            assertEquals(listOf(EvidenceRef(EvidenceKind.OBSERVATION, "r-1")), a.evidence)
        }
        assertEquals(listOf("r-1"), b.observationRefs)
        assertEquals("b-1", b.stateBeliefId)
        assertEquals("run-1", b.runId)
        assertEquals(1, b.step)
        assertEquals("asm-1", b.assemblyId)
        assertEquals(3, b.capabilitySnapshotVersion)
        assertEquals(1, b.slotGeneration)
        assertEquals(2, b.protocolVersion)
        assertNull(b.supersedes)
        assertEquals(now, b.createdAt)
        assertTrue(b.beliefHash.startsWith("sha256:"))
        assertEquals(StateBelief.computeBeliefHash(listOf("r-1"), b.assertions), b.beliefHash)
        assertFalse(b.hasLowConfidenceAssertion())

        assertEquals("gd-1", out.delta.goalDeltaId)
        assertEquals("b-1", out.delta.stateBeliefId)
        assertEquals(DriftSignal.none, out.delta.driftSignal)
        assertEquals(DriftSignal.none, out.drift)
        assertNull(out.delta.navigationVerdict)
        assertEquals(0, out.delta.distance)
        assertTrue(out.delta.monotonicOk)
    }

    @Test
    fun optionalObservationFieldsOnlyProduceAssertionsWhenPresent() {
        val minimal = Grounder().ground(input(obs = listOf(okObs("r-1", exitCode = null))), emptySpec, "gd-1").belief
        assertEquals(listOf("last.ok", "last.reason_code"), minimal.assertions.map { it.key })

        val failed = Grounder().ground(
            input(obs = listOf(failObs("r-2", reason = ReasonCode.TIMEOUT, exitCode = 7, errorSignature = "sig:timeout"))),
            emptySpec,
            "gd-1",
        )
        assertEquals(JsonPrimitive(false), failed.belief.assertionValue("last.ok"))
        assertEquals(JsonPrimitive(7), failed.belief.assertionValue("last.exit_code"))
        assertEquals(JsonPrimitive("TIMEOUT"), failed.belief.assertionValue("last.reason_code"))
        assertEquals(JsonPrimitive("sig:timeout"), failed.belief.assertionValue("last.error_signature"))
        assertEquals(DriftSignal.none, failed.drift)
    }

    @Test
    fun theLastObservationDecidesTheLastAssertions() {
        val out = Grounder().ground(input(obs = listOf(okObs("r-1", "uih-1"), okObs("r-2", "uih-2", exitCode = 3))), emptySpec, "gd-1")
        assertEquals(JsonPrimitive("uih-2"), out.belief.assertionValue("ui_tree_hash"))
        assertEquals(JsonPrimitive(3), out.belief.assertionValue("last.exit_code"))
        assertEquals(listOf("r-1", "r-2"), out.belief.observationRefs)
        assertEquals(listOf(EvidenceRef(EvidenceKind.OBSERVATION, "r-2")), out.belief.assertion("last.ok")!!.evidence)
    }

    @Test
    fun initialGroundSnapshotContributesAuthoritativeAssertionsWithSnapshotEvidence() {
        val snap = snapshot(uiTreeHash = "uih-snap")
        val out = Grounder().ground(input(obs = listOf(okObs("r-1", "uih-obs")), snap = snap), emptySpec, "gd-1")
        val b = out.belief
        assertEquals(JsonPrimitive("com.example.app"), b.assertionValue("foreground.package"))
        assertEquals(JsonPrimitive("fresh"), b.assertionValue("ground.freshness"))
        // The snapshot is processed after the receipt and therefore owns the shared ui_tree_hash key.
        assertEquals(JsonPrimitive("uih-snap"), b.assertionValue("ui_tree_hash"))
        assertEquals(buildJsonObject { put("w", 1080); put("h", 2400) }, b.assertionValue("screen.metrics"))
        for (key in listOf("foreground.package", "ground.freshness", "ui_tree_hash", "screen.metrics")) {
            val a = b.assertion(key)!!
            assertEquals(Confidence.authoritative, a.confidence)
            assertEquals(listOf(EvidenceRef(EvidenceKind.CAPABILITY_SNAPSHOT, "snap-1")), a.evidence)
        }
        assertEquals(Freshness.fresh, snap.freshness(now))
        assertEquals(Freshness.stale, snap.copy(capturedAt = now - 1_001).freshness(now))
    }

    @Test
    fun freshnessBoundaryIsInclusiveAndAMinimalSnapshotOnlyYieldsFreshness() {
        val atTtl = Grounder().ground(input(snap = snapshot(capturedAt = now - 1_000, ttlMs = 1_000, metrics = null)), emptySpec, "gd-1").belief
        assertEquals(JsonPrimitive("fresh"), atTtl.assertionValue("ground.freshness"))
        val beyond = Grounder().ground(input(snap = snapshot(capturedAt = now - 1_001, ttlMs = 1_000, metrics = null)), emptySpec, "gd-1").belief
        assertEquals(JsonPrimitive("stale"), beyond.assertionValue("ground.freshness"))
        val bare = Grounder().ground(input(snap = snapshot(pkg = null, metrics = null)), emptySpec, "gd-1").belief
        assertEquals(listOf("ground.freshness"), bare.assertions.map { it.key })
    }

    @Test
    fun lowConfidenceHostAssertionsNeedASecondStructuredConfirmation() {
        val low = BeliefAssertion("host.ocr", JsonPrimitive("Settings"), confidence = Confidence.low, reconfirmed = false)
        val dropped = Grounder().ground(input(host = listOf(low)), emptySpec, "gd-1").belief
        assertNull(dropped.assertion("host.ocr"))
        assertFalse(dropped.hasLowConfidenceAssertion())
        assertFalse(dropped.openAssertions.contains("host.ocr"))

        val reconfirmed = low.copy(reconfirmed = true)
        val kept = Grounder().ground(input(host = listOf(reconfirmed)), emptySpec, "gd-1").belief
        assertEquals(reconfirmed, kept.assertion("host.ocr"))
        assertTrue(kept.hasLowConfidenceAssertion())

        val high = BeliefAssertion("host.tree", JsonPrimitive("Home"), confidence = Confidence.high)
        assertEquals(high, Grounder().ground(input(host = listOf(high)), emptySpec, "gd-1").belief.assertion("host.tree"))
        assertFalse(Grounder().ground(input(host = listOf(high)), emptySpec, "gd-1").belief.hasLowConfidenceAssertion())

        // S-12 switched off at assembly time: the low assertion is admitted but stays open until reconfirmed.
        val relaxed = Grounder(RkConstants(lowConfidenceRecheck = false)).ground(input(host = listOf(low)), emptySpec, "gd-1").belief
        assertEquals(low, relaxed.assertion("host.ocr"))
        assertEquals(listOf("host.ocr"), relaxed.openAssertions)
    }

    @Test
    fun openAssertionsOfThePreviousBeliefAreCarriedForwardAndSuperseded() {
        val first = Grounder().ground(input(step = 1, obs = listOf(okObs("r-1"))), emptySpec, "gd-1").belief
        val previous = first.copy(openAssertions = listOf("carry.me"))
        val out = Grounder().ground(input(step = 2, obs = listOf(okObs("r-2")), previous = previous), emptySpec, "gd-2")
        assertEquals(listOf("carry.me"), out.belief.openAssertions)
        assertEquals("b-1", out.belief.supersedes)
        assertEquals(2, out.belief.step)
        assertEquals("b-2", out.belief.stateBeliefId)
        assertEquals(listOf("r-2"), out.belief.observationRefs)
        assertEquals("b-2", out.delta.stateBeliefId)
        assertEquals("gd-2", out.delta.goalDeltaId)
        assertEquals(DriftSignal.none, out.drift)
    }

    @Test
    fun perceptionChannelsFlowIntoTheBelief() {
        val out = Grounder().ground(input(obs = listOf(okObs("r-1")), channels = listOf("a11y.tree", "screenshot")), emptySpec, "gd-1")
        assertEquals(listOf("a11y.tree", "screenshot"), out.belief.perceptionChannels)
        assertTrue(out.belief.dataEnvelopes.isEmpty())
    }

    // ── belief_hash ───────────────────────────────────────────────────────────

    @Test
    fun beliefHashIsStableOrderInsensitiveAndCoversValues() {
        val a1 = BeliefAssertion("a", JsonPrimitive(1))
        val a2 = BeliefAssertion("b", buildJsonObject { put("y", 1); put("x", 2) })
        val h1 = StateBelief.computeBeliefHash(listOf("r-2", "r-1"), listOf(a2, a1))
        val h2 = StateBelief.computeBeliefHash(listOf("r-1", "r-2"), listOf(a1, a2.copy(value = buildJsonObject { put("x", 2); put("y", 1) })))
        assertEquals(h1, h2)
        assertTrue(h1.startsWith("sha256:"))
        assertEquals("sha256:".length + 64, h1.length)
        assertNotEquals(h1, StateBelief.computeBeliefHash(listOf("r-1", "r-2"), listOf(a1, a2.copy(value = buildJsonObject { put("x", 2); put("y", 3) }))))
        assertNotEquals(h1, StateBelief.computeBeliefHash(listOf("r-1", "r-2"), listOf(a1.copy(value = JsonPrimitive(1.0)), a2)))
        assertNotEquals(h1, StateBelief.computeBeliefHash(listOf("r-1"), listOf(a1, a2)))
        // Evidence and confidence are provenance, not belief content.
        assertEquals(
            h1,
            StateBelief.computeBeliefHash(
                listOf("r-1", "r-2"),
                listOf(a1.copy(evidence = listOf(EvidenceRef(EvidenceKind.TASK_JOURNAL, "j-1")), confidence = Confidence.low), a2),
            ),
        )
        // Two groundings of the same evidence with different ids / steps share the hash: that is what makes BELIEF_INCONSISTENT detectable.
        val g1 = Grounder().ground(input(step = 1, obs = listOf(okObs("r-1")), beliefId = "b-first"), emptySpec, "gd-1").belief
        val g2 = Grounder().ground(input(step = 9, obs = listOf(okObs("r-1")), beliefId = "b-second"), emptySpec, "gd-2").belief
        assertEquals(g1.beliefHash, g2.beliefHash)
    }

    // ── GoalDelta ─────────────────────────────────────────────────────────────

    @Test
    fun goalDeltaSplitsSatisfiedAndUnmetAndCountsDistance() {
        val partial = Grounder().ground(input(obs = listOf(okObs("r-1")), snap = snapshot(pkg = "com.other")), goalSpec, "gd-1")
        assertEquals(listOf("last.ok"), partial.delta.satisfied)
        assertEquals(listOf(UnmetAssertion("foreground.package", sinceStep = 1, attempts = 1)), partial.delta.unmet)
        assertEquals(1, partial.delta.distance)
        assertTrue(partial.delta.monotonicOk)

        val all = Grounder().ground(input(obs = listOf(okObs("r-1")), snap = snapshot(pkg = "com.target")), goalSpec, "gd-1")
        assertEquals(listOf("last.ok", "foreground.package"), all.delta.satisfied)
        assertTrue(all.delta.unmet.isEmpty())
        assertEquals(0, all.delta.distance)

        val none = Grounder().ground(input(), goalSpec, "gd-1")
        assertTrue(none.delta.satisfied.isEmpty())
        assertEquals(listOf("last.ok", "foreground.package"), none.delta.unmet.map { it.assertion })
        assertEquals(2, none.delta.distance)
        assertTrue(none.delta.unmet.all { it.attempts == 1 && it.sinceStep == 1 })
    }

    @Test
    fun unmetAttemptsAccumulateAcrossStepsAndMonotonicFlagDetectsRegression() {
        val g = Grounder()
        val first = g.ground(input(step = 1), goalSpec, "gd-1")
        val second = g.ground(input(step = 2, previous = first.belief), goalSpec, "gd-2")
        assertEquals(listOf("last.ok" to 2, "foreground.package" to 2), second.delta.unmet.map { it.assertion to it.attempts })
        assertTrue(second.delta.monotonicOk)

        val recovered = g.ground(
            input(step = 3, obs = listOf(okObs("r-1")), snap = snapshot(pkg = "com.target"), previous = second.belief),
            goalSpec,
            "gd-3",
        )
        assertTrue(recovered.delta.unmet.isEmpty())
        assertEquals(0, recovered.delta.distance)
        assertTrue(recovered.delta.monotonicOk)

        val regressed = g.ground(input(step = 4, previous = recovered.belief), goalSpec, "gd-4")
        assertFalse(regressed.delta.monotonicOk)
        assertEquals(listOf("last.ok" to 1, "foreground.package" to 1), regressed.delta.unmet.map { it.assertion to it.attempts })
        assertEquals(2, regressed.delta.distance)
        assertEquals(DriftSignal.none, regressed.drift)
    }

    // BUG Grounder.kt:138-139 - evaluateGoals() re-evaluates the previous belief with the CURRENT step, so the carried
    // since_step is always the current step instead of the step at which the assertion first became unmet (卷02 §2.2
    // UnmetAssertion.since_step). attempts accumulates correctly; only since_step is wrong.
    @Ignore("BUG Grounder.kt:138 - unmet since_step is re-stamped with the current step on every ground()")
    @Test
    fun unmetSinceStepAnchorsAtTheStepTheAssertionFirstBecameUnmet() {
        val g = Grounder()
        val first = g.ground(input(step = 3), goalSpec, "gd-1")
        val second = g.ground(input(step = 4, previous = first.belief), goalSpec, "gd-2")
        val third = g.ground(input(step = 5, previous = second.belief), goalSpec, "gd-3")
        for (d in listOf(first.delta, second.delta, third.delta)) {
            for (u in d.unmet) assertEquals("since_step of ${u.assertion}", 3, u.sinceStep)
        }
        assertEquals(listOf(3, 3), third.delta.unmet.map { it.attempts })
    }

    @Test
    fun evaluateGoalsIsPure() {
        val belief = Grounder().ground(input(obs = listOf(okObs("r-1")), snap = snapshot(pkg = "com.target")), goalSpec, "gd-1").belief
        val a = Grounder().evaluateGoals(belief, goalSpec, null, 5)
        val b = Grounder().evaluateGoals(belief, goalSpec, null, 9)
        assertEquals(a, b)
        assertEquals(listOf("last.ok", "foreground.package") to emptyList<UnmetAssertion>(), a)
        val missing = Grounder().evaluateGoals(belief.copy(assertions = emptyList()), goalSpec, null, 5)
        assertEquals(2, missing.second.size)
        assertTrue(missing.first.isEmpty())
    }

    // ── NavigationVerdict ─────────────────────────────────────────────────────

    @Test
    fun navigationVerdictReportsArrivalAgainstTheGate() {
        val gated = goalSpec.copy(navigationGate = NavigationGate(required = true, targetScreen = "com.target"))
        val arrived = Grounder().ground(input(snap = snapshot(pkg = "com.target")), gated, "gd-1")
        assertEquals(NavigationVerdict(arrived = true, targetScreen = "com.target", evidence = listOf("snap-1")), arrived.delta.navigationVerdict)
        assertEquals(listOf("foreground.package"), arrived.delta.satisfied)
        assertEquals(listOf("last.ok"), arrived.delta.unmet.map { it.assertion })

        val elsewhere = Grounder().ground(input(snap = snapshot(pkg = "com.other")), gated, "gd-1")
        assertEquals(NavigationVerdict(arrived = false, targetScreen = "com.target", evidence = listOf("snap-1")), elsewhere.delta.navigationVerdict)

        val unknown = Grounder().ground(input(), gated, "gd-1")
        assertEquals(NavigationVerdict(arrived = false, targetScreen = "com.target", evidence = emptyList()), unknown.delta.navigationVerdict)
        assertEquals(listOf("last.ok", "foreground.package"), unknown.delta.unmet.map { it.assertion })
    }

    // ── drift ─────────────────────────────────────────────────────────────────

    @Test
    fun capabilityDriftWhenAnyReceiptCarriesCapabilityEvents() {
        val out = Grounder().ground(
            input(obs = listOf(failObs("r-1", reason = ReasonCode.CAPABILITY_UNAVAILABLE, capEvents = listOf("cap_revoke")))),
            emptySpec,
            "gd-1",
        )
        assertEquals(DriftSignal.CAPABILITY_DRIFT, out.drift)
        assertEquals(DriftSignal.CAPABILITY_DRIFT, out.delta.driftSignal)
        assertEquals(CauseCode.CAPABILITY_LOST, Grounder.causeForDrift(DriftSignal.CAPABILITY_DRIFT))
        // A cap event on an otherwise successful batch still counts.
        val withCap = okObs("r-2").copy(capEvents = listOf("cap_grant"))
        assertEquals(DriftSignal.CAPABILITY_DRIFT, Grounder().ground(input(obs = listOf(okObs("r-1"), withCap)), emptySpec, "gd-1").drift)
    }

    @Test
    fun goalDriftAfterTheSameSignatureRepeatsForTheWholeDriftWindow() {
        val window = RkConstants.DEFAULT.driftWindow
        val g = Grounder()
        val drifts = (1..window).map { step ->
            g.ground(input(step = step, obs = listOf(okObs("r-$step", "uih-same"))), emptySpec, "gd-$step").drift
        }
        assertEquals(List(window - 1) { DriftSignal.none } + DriftSignal.GOAL_DRIFT, drifts)
        assertEquals(DriftSignal.GOAL_DRIFT, g.ground(input(step = window + 1, obs = listOf(okObs("r-x", "uih-same"))), emptySpec, "gd-x").drift)

        val moving = Grounder()
        for (step in 1..window + 2) {
            assertEquals("step $step", DriftSignal.none, moving.ground(input(step = step, obs = listOf(okObs("r-$step", "uih-$step"))), emptySpec, "gd-$step").drift)
        }
        assertEquals(CauseCode.GOAL_DRIFT, Grounder.causeForDrift(DriftSignal.GOAL_DRIFT))
    }

    @Test
    fun driftWindowIsAnAssemblyTimeConstant() {
        val tight = Grounder(RkConstants(driftWindow = 2))
        assertEquals(DriftSignal.none, tight.ground(input(step = 1, obs = listOf(okObs("r-1", "uih-1"))), emptySpec, "gd-1").drift)
        assertEquals(DriftSignal.GOAL_DRIFT, tight.ground(input(step = 2, obs = listOf(okObs("r-2", "uih-1"))), emptySpec, "gd-2").drift)
        assertEquals(DriftSignal.none, tight.ground(input(step = 3, obs = listOf(okObs("r-3", "uih-3"))), emptySpec, "gd-3").drift)
    }

    @Test
    fun signatureWindowIsAFixedSlidingWindow() {
        val w = Grounder.SignatureWindow(3)
        assertFalse(w.repeated())
        assertNull(w.current())
        assertTrue(w.snapshot().isEmpty())
        w.push("a")
        w.push("a")
        assertFalse(w.repeated())
        assertEquals("a", w.current())
        assertEquals(listOf("a", "a"), w.snapshot())
        w.push("a")
        assertTrue(w.repeated())
        w.push("b")
        assertFalse(w.repeated())
        assertEquals(listOf("a", "a", "b"), w.snapshot())
        assertEquals("b", w.current())
        w.push("b")
        w.push("b")
        assertEquals(listOf("b", "b", "b"), w.snapshot())
        assertTrue(w.repeated())
    }

    @Test
    fun beliefInconsistentWhenAPreviousSatisfyingBeliefIsContradictedByAFailedReceipt() {
        val g = Grounder()
        val first = g.ground(input(step = 1, obs = listOf(okObs("r-1"))), okSpec, "gd-1")
        assertEquals(listOf("last.ok"), first.delta.satisfied)
        val second = g.ground(input(step = 2, obs = listOf(failObs("r-2")), previous = first.belief), okSpec, "gd-2")
        assertEquals(DriftSignal.BELIEF_INCONSISTENT, second.drift)
        assertEquals(DriftSignal.BELIEF_INCONSISTENT, second.delta.driftSignal)
        assertEquals(CauseCode.BELIEF_INCONSISTENT, Grounder.causeForDrift(DriftSignal.BELIEF_INCONSISTENT))

        // A previous belief that did not satisfy the spec is not contradicted by a new failure.
        val g2 = Grounder()
        val empty = first.belief.copy(assertions = emptyList(), observationRefs = emptyList())
        val fromNothing = g2.ground(input(step = 2, obs = listOf(failObs("r-2")), previous = empty), okSpec, "gd-2")
        assertEquals(DriftSignal.none, fromNothing.drift)
    }

    @Test
    fun beliefInconsistentWhenTheSameRefsProduceADifferentHash() {
        val g = Grounder()
        val first = g.ground(input(step = 1, obs = listOf(okObs("r-1"))), emptySpec, "gd-1")
        val same = g.ground(input(step = 2, obs = listOf(okObs("r-1")), previous = first.belief), emptySpec, "gd-2")
        assertEquals(DriftSignal.none, same.drift)
        assertEquals(first.belief.beliefHash, same.belief.beliefHash)
        val extra = g.ground(
            input(step = 3, obs = listOf(okObs("r-1")), host = listOf(BeliefAssertion("host.extra", JsonPrimitive("x"))), previous = first.belief),
            emptySpec,
            "gd-3",
        )
        assertEquals(DriftSignal.BELIEF_INCONSISTENT, extra.drift)
        assertNotEquals(first.belief.beliefHash, extra.belief.beliefHash)
        assertEquals(first.belief.observationRefs, extra.belief.observationRefs)
    }

    @Test
    fun returningToAVisitedMilestoneWithoutBacktrackAnnotationIsGoalDrift() {
        val gated = emptySpec.copy(navigationGate = NavigationGate(targetScreen = "B"))
        // Each step carries its own receipt so that the BELIEF_INCONSISTENT (same refs, different hash) check does not fire.
        fun at(step: Int, pkg: String, previous: StateBelief? = null, open: List<String> = emptyList()) =
            input(step = step, obs = listOf(okObs("r-$step", "uih-$step")), snap = snapshot(pkg = pkg, id = "s-$step"), previous = previous?.copy(openAssertions = open))

        val g = Grounder()
        assertEquals(DriftSignal.none, g.ground(at(1, "B"), gated, "gd-1").drift)
        assertEquals(DriftSignal.none, g.ground(at(2, "A"), gated, "gd-2").drift)
        assertEquals(DriftSignal.GOAL_DRIFT, g.ground(at(3, "B"), gated, "gd-3").drift)

        // S-18: an explicit allows_backtrack annotation on the previous belief legitimises the backtrack.
        val g2 = Grounder()
        val atB = g2.ground(at(1, "B"), gated, "gd-1").belief
        val atA = g2.ground(at(2, "A", atB), gated, "gd-2").belief
        val exempt = g2.ground(at(3, "B", atA, open = listOf("allows_backtrack:B")), gated, "gd-3")
        assertEquals(DriftSignal.none, exempt.drift)
        // Only an allows_backtrack annotation counts; other open assertions do not.
        val atA2 = g2.ground(at(4, "A", exempt.belief), gated, "gd-4").belief
        val unannotated = g2.ground(at(5, "B", atA2, open = listOf("other")), gated, "gd-5")
        assertEquals(DriftSignal.GOAL_DRIFT, unannotated.drift)

        // The policy itself is an assembly-time constant.
        val lax = Grounder(RkConstants(milestoneBacktrackPolicy = "anything_goes"))
        lax.ground(at(1, "B"), gated, "gd-1")
        lax.ground(at(2, "A"), gated, "gd-2")
        assertEquals(DriftSignal.none, lax.ground(at(3, "B"), gated, "gd-3").drift)
    }

    // BUG Grounder.kt:164-170 - visitedMilestones receives the milestone BEFORE the backtrack check, so the first
    // arrival at the target milestone coming from another screen satisfies `visitedMilestones.contains(current)` and is
    // reported as GOAL_DRIFT. S-18 only declares an *unannotated backtrack* (returning to a visited milestone) as drift;
    // a first arrival must yield DriftSignal.none.
    @Ignore("BUG Grounder.kt:164-170 - first arrival at the milestone from another screen is flagged as backtrack drift")
    @Test
    fun firstArrivalAtTheMilestoneIsNotBacktrackDrift() {
        val gated = emptySpec.copy(navigationGate = NavigationGate(targetScreen = "B"))
        val g = Grounder()
        val atA = g.ground(
            input(step = 1, obs = listOf(okObs("r-1", "uih-1")), snap = snapshot(pkg = "A", id = "s-1")),
            gated,
            "gd-1",
        )
        assertEquals(DriftSignal.none, atA.drift)
        val arrived = g.ground(
            input(step = 2, obs = listOf(okObs("r-2", "uih-2")), snap = snapshot(pkg = "B", id = "s-2"), previous = atA.belief),
            gated,
            "gd-2",
        )
        assertEquals(DriftSignal.none, arrived.drift)
    }

    @Test
    fun budgetExhaustionIsGoalDriftAndCauseMappingIsClosed() {
        assertEquals(DriftSignal.GOAL_DRIFT, Grounder().driftOnBudgetExhausted())
        assertEquals(CauseCode.BELIEF_INCONSISTENT, Grounder.causeForDrift(DriftSignal.BELIEF_INCONSISTENT))
        assertEquals(CauseCode.GOAL_DRIFT, Grounder.causeForDrift(DriftSignal.GOAL_DRIFT))
        assertEquals(CauseCode.CAPABILITY_LOST, Grounder.causeForDrift(DriftSignal.CAPABILITY_DRIFT))
        assertNull(Grounder.causeForDrift(DriftSignal.none))
        assertEquals(listOf(DriftSignal.none, DriftSignal.BELIEF_INCONSISTENT, DriftSignal.GOAL_DRIFT, DriftSignal.CAPABILITY_DRIFT), DriftSignal.entries)
    }

    @Test
    fun ambiguousKeysListsRequiredVerifierBackedAssertionsWithoutAnObservedValue() {
        val spec = emptySpec.copy(
            stateAssertions = listOf(
                StateAssertion("validate.aci", AssertionOp.eq, JsonPrimitive(true), verifier = "validate.aci"),
                StateAssertion("validate.optional", AssertionOp.eq, JsonPrimitive(true), verifier = "validate.optional", required = false),
                StateAssertion("last.ok", AssertionOp.eq, JsonPrimitive(true)),
                StateAssertion("validate.ran", AssertionOp.eq, JsonPrimitive(true), verifier = "validate.ran"),
            ),
        )
        assertEquals(listOf("validate.aci", "last.ok", "validate.ran"), spec.requiredAssertions().map { it.key })
        val belief = Grounder().ground(
            input(obs = listOf(okObs("r-1")), host = listOf(BeliefAssertion("validate.ran", JsonPrimitive(true)))), spec, "gd-1",
        ).belief
        assertEquals(listOf("validate.aci"), Grounder.ambiguousKeys(belief, spec))
        // Direct (verifier-less) assertions are never ambiguous candidates even when their value is missing.
        val withoutLastOk = belief.copy(assertions = belief.assertions.filter { it.key != "last.ok" })
        assertEquals(listOf("validate.aci"), Grounder.ambiguousKeys(withoutLastOk, spec))
        // A present value is a clear verdict either way (the judge decides), not an ambiguity.
        val complete = belief.copy(assertions = belief.assertions + BeliefAssertion("validate.aci", JsonPrimitive(false)))
        assertEquals(emptyList<String>(), Grounder.ambiguousKeys(complete, spec))
    }

    @Test
    fun stateBeliefHelpersLookUpAssertionsAndLowConfidence() {
        val belief = Grounder().ground(input(obs = listOf(okObs("r-1"))), emptySpec, "gd-1").belief
        assertEquals("last.ok", belief.assertion("last.ok")!!.key)
        assertNull(belief.assertion("missing"))
        assertNull(belief.assertionValue("missing"))
        assertEquals(JsonPrimitive(true), belief.assertionValue("last.ok"))
        assertFalse(belief.hasLowConfidenceAssertion())
        assertTrue(belief.copy(assertions = belief.assertions + BeliefAssertion("x", JsonPrimitive(1), confidence = Confidence.low)).hasLowConfidenceAssertion())
        assertTrue(StateBelief.computeBeliefHash(emptyList(), emptyList()).startsWith("sha256:"))
    }
}
