package com.arox.agent.core.mcode.grounding

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.error.CauseCode
import com.arox.agent.core.mcode.verdict.StateAssertion
import com.arox.agent.core.mcode.verdict.TerminalSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.put

/**
 * 接地器（卷02 §3 S1 / §4，ADR-39 / ADR-51 / ADR-58）—— 纯函数。
 *
 * 把结构化证据（执行器回执 / 接地快照 / 宿主补充断言）编译成 [StateBelief] + [GoalDelta]：
 * - 证据优先级固定：ExecutorReceipt > Assembly/Snapshot > Provider 自述 > 模型推断，冲突留痕；
 * - 置信只允许三档枚举，不做数值加权；
 * - `belief_hash` 由同一批 observation_refs 计算：同 refs 不同 hash = BELIEF_INCONSISTENT；
 * - `distance` 只数未满足断言，且只是 trace 字段（RK-1.1），不参与 GOAL_DRIFT 裁决。
 */
class Grounder(private val constants: RkConstants = RkConstants.DEFAULT) {

    /** 一次接地的输入。 */
    data class Input(
        val runId: String,
        val step: Int,
        val assembly: AssemblyPlan,
        val snapshot: InitialGroundSnapshot?,
        val observations: List<Observation> = emptyList(),
        val hostAssertions: List<BeliefAssertion> = emptyList(),
        val previous: StateBelief? = null,
        val beliefId: String,
        val now: Long,
        val perceptionChannels: List<String> = emptyList(),
    )

    /** 接地结果：信念 + 目标增量 + 漂移信号。 */
    data class Output(val belief: StateBelief, val delta: GoalDelta, val drift: DriftSignal)

    /** 历史签名窗口（GOAL_DRIFT 判据 ①：连续 W 步同一 `(screen_signature, action_signature)`）。 */
    class SignatureWindow(private val size: Int) {
        private val window = ArrayDeque<String>()
        fun push(signature: String) {
            window.addLast(signature)
            while (window.size > size) window.removeFirst()
        }

        fun repeated(): Boolean = window.size == size && window.distinct().size == 1
        fun current(): String? = window.lastOrNull()
        fun snapshot(): List<String> = window.toList()
    }

    private val signatures = SignatureWindow(constants.driftWindow)
    private var lastMilestone: String? = null
    private var visitedMilestones = mutableListOf<String>()

    fun ground(input: Input, spec: TerminalSpec, goalDeltaId: String): Output {
        val assertions = LinkedHashMap<String, BeliefAssertion>()
        val obsRefs = input.observations.map { it.receiptId }

        // 1. 执行器回执（authoritative）：最近的回执决定 last.ok / exit / ui_tree_hash / foreground
        val last = input.observations.lastOrNull()
        if (last != null) {
            assertions["last.ok"] = BeliefAssertion("last.ok", JsonPrimitive(last.ok), listOf(evidenceRef(last.receiptId)), Confidence.authoritative)
            last.exitCode?.let { assertions["last.exit_code"] = BeliefAssertion("last.exit_code", JsonPrimitive(it), listOf(evidenceRef(last.receiptId)), Confidence.authoritative) }
            last.uiTreeHash?.let { assertions["ui_tree_hash"] = BeliefAssertion("ui_tree_hash", JsonPrimitive(it), listOf(evidenceRef(last.receiptId)), Confidence.authoritative) }
            last.errorSignature?.let { assertions["last.error_signature"] = BeliefAssertion("last.error_signature", JsonPrimitive(it), listOf(evidenceRef(last.receiptId)), Confidence.authoritative) }
            assertions["last.reason_code"] = BeliefAssertion("last.reason_code", JsonPrimitive(last.finalReasonCode.name), listOf(evidenceRef(last.receiptId)), Confidence.authoritative)
        }
        // 2. 接地快照（authoritative）：前台包名 / 屏幕 / 电量 / ui_tree_hash
        input.snapshot?.let { s ->
            s.foregroundPackage?.let { assertions["foreground.package"] = BeliefAssertion("foreground.package", JsonPrimitive(it), listOf(EvidenceRef(EvidenceKind.CAPABILITY_SNAPSHOT, s.snapshotId)), Confidence.authoritative) }
            s.uiTreeHash?.let { assertions["ui_tree_hash"] = BeliefAssertion("ui_tree_hash", JsonPrimitive(it), listOf(EvidenceRef(EvidenceKind.CAPABILITY_SNAPSHOT, s.snapshotId)), Confidence.authoritative) }
            s.screenMetrics?.let { m ->
                assertions["screen.metrics"] = BeliefAssertion("screen.metrics", JsonObject(mapOf("w" to JsonPrimitive(m.w), "h" to JsonPrimitive(m.h))), listOf(EvidenceRef(EvidenceKind.CAPABILITY_SNAPSHOT, s.snapshotId)), Confidence.authoritative)
            }
            assertions["ground.freshness"] = BeliefAssertion("ground.freshness", JsonPrimitive(s.freshness(input.now).name), listOf(EvidenceRef(EvidenceKind.CAPABILITY_SNAPSHOT, s.snapshotId)), Confidence.authoritative)
        }
        // 3. 宿主补充断言（结构化 UI 树 → high；OCR / 视觉 → low 必须二次确认）
        for (a in input.hostAssertions) {
            val admitted = a.confidence != Confidence.low || !constants.lowConfidenceRecheck || a.reconfirmed
            if (admitted) assertions[a.key] = a
        }
        // 4. 上一轮信念中未过期的 open_assertions 继续携带
        val openKeys = (input.previous?.openAssertions.orEmpty() + assertions.keys.filter { assertions[it]?.confidence == Confidence.low && !assertions.getValue(it).reconfirmed }).distinct()
        val beliefHash = StateBelief.computeBeliefHash(obsRefs, assertions.values.toList())
        val belief = StateBelief(
            stateBeliefId = input.beliefId,
            runId = input.runId,
            step = input.step,
            assemblyId = input.assembly.assemblyId,
            capabilitySnapshotVersion = input.assembly.capabilitySnapshotVersion,
            slotGeneration = input.assembly.slotGeneration,
            protocolVersion = input.assembly.protocolVersion,
            assertions = assertions.values.toList(),
            openAssertions = openKeys,
            observationRefs = obsRefs,
            perceptionChannels = input.perceptionChannels,
            beliefHash = beliefHash,
            supersedes = input.previous?.stateBeliefId,
            createdAt = input.now,
        )
        val (satisfied, unmet) = evaluateGoals(belief, spec, input.previous, input.step)
        val drift = detectDrift(belief, input, spec)
        val navigation = spec.navigationGate?.let { gate ->
            val target = gate.targetScreen
            val arrived = belief.assertionValue("foreground.package")?.let { it.toString().trim('"') == target } ?: false
            NavigationVerdict(arrived = arrived, targetScreen = target, evidence = listOfNotNull(belief.assertion("foreground.package")?.evidence?.firstOrNull()?.ref))
        }
        val delta = GoalDelta(
            goalDeltaId = goalDeltaId,
            stateBeliefId = belief.stateBeliefId,
            unmet = unmet,
            satisfied = satisfied,
            distance = unmet.size,
            monotonicOk = unmet.size <= (input.previous?.let { p -> evaluateGoals(p, spec, null, input.step).second.size } ?: unmet.size),
            driftSignal = drift,
            navigationVerdict = navigation,
        )
        return Output(belief, delta, drift)
    }

    private fun evidenceRef(receiptId: String) = EvidenceRef(EvidenceKind.OBSERVATION, receiptId)

    /** 对 spec 的全部 state_assertions 做程序化评估：satisfied / unmet（带 since_step 与 attempts）。 */
    fun evaluateGoals(belief: StateBelief, spec: TerminalSpec, previous: StateBelief?, step: Int): Pair<List<String>, List<UnmetAssertion>> {
        val satisfied = mutableListOf<String>()
        val unmet = mutableListOf<UnmetAssertion>()
        for (assertion in spec.stateAssertions) {
            val passed = assertion.evaluate(belief.assertionValue(assertion.key))
            if (passed) {
                satisfied += assertion.key
            } else {
                val previousUnmet = previous?.let { p -> evaluateGoals(p, spec, null, step).second.firstOrNull { it.assertion == assertion.key } }
                unmet += UnmetAssertion(assertion.key, previousUnmet?.sinceStep ?: step, (previousUnmet?.attempts ?: 0) + 1)
            }
        }
        return satisfied to unmet
    }

    /** 三类漂移信号（卷02 §4.2）：BELIEF_INCONSISTENT / GOAL_DRIFT / CAPABILITY_DRIFT。 */
    fun detectDrift(belief: StateBelief, input: Input, spec: TerminalSpec): DriftSignal {
        // CAPABILITY_DRIFT：回执带 cap 事件
        if (input.observations.any { it.capEvents.isNotEmpty() }) return DriftSignal.CAPABILITY_DRIFT
        // BELIEF_INCONSISTENT：同 refs 不同 hash，或回执与断言相反
        val previous = input.previous
        if (previous != null && previous.observationRefs == belief.observationRefs && previous.beliefHash != belief.beliefHash) {
            return DriftSignal.BELIEF_INCONSISTENT
        }
        if (previous != null && input.observations.any { !it.ok } && spec.stateAssertions.all { a -> a.evaluate(previous.assertionValue(a.key)) }) {
            return DriftSignal.BELIEF_INCONSISTENT
        }
        // GOAL_DRIFT：① 连续 W 步同一 (screen, action) 签名 ② 无标注 milestone 回退 ③ 预算耗尽（由调用方传入）
        val screen = belief.assertionValue("foreground.package")?.toString() ?: belief.assertionValue("ui_tree_hash")?.toString() ?: "-"
        val action = belief.assertionValue("last.reason_code")?.toString() ?: "-"
        signatures.push("$screen|$action")
        val repeated = signatures.repeated()
        val milestone = spec.navigationGate?.targetScreen
        if (milestone != null) {
            val current = belief.assertionValue("foreground.package")?.toString()?.trim('"')
            if (current == milestone && visitedMilestones.lastOrNull() != milestone) visitedMilestones += milestone
            if (lastMilestone != null && current != null && current != lastMilestone && visitedMilestones.contains(current)) {
                // 回到了访问过的里程碑而上一轮在别处：若无 allows_backtrack_to 正当性即漂移
                val anchorAllows = input.previous?.openAssertions?.any { it.startsWith("allows_backtrack:") } == true
                if (!anchorAllows && constants.milestoneBacktrackPolicy == "explicit_allows_backtrack_to") return DriftSignal.GOAL_DRIFT
            }
            if (current != null) lastMilestone = current
        }
        if (repeated) return DriftSignal.GOAL_DRIFT
        return DriftSignal.none
    }

    /** 预算耗尽也是 GOAL_DRIFT 判据 ③；由循环在预算耗尽时调用。 */
    fun driftOnBudgetExhausted(): DriftSignal = DriftSignal.GOAL_DRIFT

    companion object {
        /** 把验证器失败的键标为歧义候选（AMBIGUOUS_ASSERTION 由 judge 决定）。 */
        fun ambiguousKeys(belief: StateBelief, spec: TerminalSpec): List<String> =
            spec.requiredAssertions().filter { it.verifier != null && belief.assertionValue(it.key) == null }.map { it.key }

        fun causeForDrift(drift: DriftSignal): CauseCode? = when (drift) {
            DriftSignal.BELIEF_INCONSISTENT -> CauseCode.BELIEF_INCONSISTENT
            DriftSignal.GOAL_DRIFT -> CauseCode.GOAL_DRIFT
            DriftSignal.CAPABILITY_DRIFT -> CauseCode.CAPABILITY_LOST
            DriftSignal.none -> null
        }

    }
}
