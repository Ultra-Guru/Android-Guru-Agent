package com.arox.agent.core.mcode.loop

import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.align.AcaCorrection
import com.arox.agent.core.mcode.align.Aligner
import com.arox.agent.core.mcode.align.ConsentBook
import com.arox.agent.core.mcode.align.EmitConsent
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.CapabilityCheck
import com.arox.agent.core.mcode.assembly.CapabilitySnapshot
import com.arox.agent.core.mcode.assembly.ToolAggregatorPlanner
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.mcode.context.ContextCurator
import com.arox.agent.core.mcode.context.CognitiveContext
import com.arox.agent.core.mcode.context.PlanNote
import com.arox.agent.core.mcode.context.ProcedureLibrary
import com.arox.agent.core.mcode.contract.Action
import com.arox.agent.core.mcode.contract.ActionBatch
import com.arox.agent.core.mcode.contract.AssertSource
import com.arox.agent.core.mcode.contract.CandidateAction
import com.arox.agent.core.mcode.contract.ConsentEntry
import com.arox.agent.core.mcode.contract.ConsentLedger
import com.arox.agent.core.mcode.contract.ConsentRisk
import com.arox.agent.core.mcode.contract.ConsentScope
import com.arox.agent.core.mcode.contract.ConsentState
import com.arox.agent.core.mcode.contract.PlanDelta
import com.arox.agent.core.mcode.contract.RunEvent
import com.arox.agent.core.mcode.contract.RunEventType
import com.arox.agent.core.mcode.contract.RunLifecycleState
import com.arox.agent.core.mcode.contract.RunLifecycle
import com.arox.agent.core.mcode.contract.TraceEvent
import com.arox.agent.core.mcode.contract.TraceKind
import com.arox.agent.core.mcode.verdict.ValidatorOutcome
import com.arox.agent.core.mcode.error.CauseCode
import com.arox.agent.core.mcode.grounding.DriftSignal
import com.arox.agent.core.mcode.grounding.GoalDelta
import com.arox.agent.core.mcode.grounding.Grounder
import com.arox.agent.core.mcode.grounding.InitialGroundSnapshot
import com.arox.agent.core.mcode.grounding.StateBelief
import com.arox.agent.core.mcode.hooks.HookContext
import com.arox.agent.core.mcode.hooks.HookDecision
import com.arox.agent.core.mcode.hooks.KernelHook
import com.arox.agent.core.mcode.hooks.KernelHooks
import com.arox.agent.core.mcode.journal.ReceiptLedger
import com.arox.agent.core.mcode.journal.ReplayTraceEvent
import com.arox.agent.core.mcode.model.ModelCallRecorder
import com.arox.agent.core.mcode.plan.DegradationLadder
import com.arox.agent.core.mcode.plan.PlanDeltaValidator
import com.arox.agent.core.mcode.plan.ValidatorContext
import com.arox.agent.core.mcode.plan.ValidatorDecision
import com.arox.agent.core.mcode.plan.ValidatorDecisionKind
import com.arox.agent.core.mcode.repair.ErrorSignature
import com.arox.agent.core.mcode.repair.RepairBudget
import com.arox.agent.core.mcode.stream.AdapterProfile
import com.arox.agent.core.mcode.stream.StreamAccumulator
import com.arox.agent.core.mcode.stream.StreamStatus
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.mcode.verdict.TerminalSpec
import com.arox.agent.core.mcode.verdict.TerminalVerdict
import com.arox.agent.core.mcode.verdict.Verdict
import com.arox.agent.core.mcode.verdict.VerdictJudge
import com.arox.agent.core.mcode.verdict.VerdictLevel
import com.arox.agent.core.mcode.verdict.ValidatorInput
import com.arox.agent.core.mcode.verdict.ValidatorOutcome as VerdictOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

/**
 * SGC-Loop 内核实现（卷02 §3 + 附录 RK-1.2 A2-14「唯一实现依据」）。
 *
 * 一次 run 的实际执行顺序（每轮迭代）：
 * 1. 处理外部事件（每个 await 点）；
 * 2. 循环顶 RefreshAssembly：快照 / 槽位 / 账本 dirty → 整表重装配，旧 assembly_id 标 stale，陈旧 PlanDelta 丢弃且不计 RepairLoop；
 * 3. 预算判定；
 * 4. GROUND：执行器回执 + 接地快照 → StateBelief / GoalDelta（三类漂移信号）；
 * 5. StateCarry 校验；
 * 6. DELIBERATE 或快速路径：模型输出 → StreamAccumulator → PlanDeltaValidator L1/L2（重采样 ≤ 1）→ L3 → 四级降级；
 * 7. ALIGN：六判据 hint + ACA 三纠正 + ConsentLedger 唯一账本（S4 前最后一次 assertValidBeforeEmit）；
 * 8. EMIT / OBSERVE：编译 Action（receipt_id 幂等）→ 经聚合层逐条派发 → 回执；
 * 9. 重新接地（EXECUTOR_RECEIPT_FIRST）；
 * 10. VERDICT：命名验证器 → judge → 三级裁决；非 INCOMPLETE 即结束；
 * 11. REFLECT（至多一次，只写 working memory）+ REPAIR（RepairBudget）；
 * 12. 预算计数。
 *
 * 内核只持「装配计划的引用 + 调用意图」，不持工具句柄、不探测权限、不读系统时间、不调随机数；
 * 所有外部交互都经 [KernelPorts]。
 */
interface ReasoningKernel {
    fun run(request: KernelRequest, control: KernelControl): Flow<KernelEvent>

    /** 非流式入口：收集事件并返回终态结果（宿主不想消费事件流时使用）。 */
    suspend fun execute(request: KernelRequest, control: KernelControl): KernelRunResult
}

class SgcKernel(
    private val ports: KernelPorts,
    private val settings: KernelSettings,
    private val hooks: KernelHooks = KernelHooks.defaults(),
    private val adapterProfile: AdapterProfile = AdapterProfile.openAiLike(),
) : ReasoningKernel {

    override fun run(request: KernelRequest, control: KernelControl): Flow<KernelEvent> = flow {
        executeWith(request, control) { emit(it) }
    }

    override suspend fun execute(request: KernelRequest, control: KernelControl): KernelRunResult {
        var result: KernelRunResult? = null
        executeWith(request, control) { if (it is KernelEvent.Completed) result = it.result }
        return checkNotNull(result) { "kernel completed without a result event" }
    }

    private suspend fun executeWith(request: KernelRequest, control: KernelControl, emit: suspend (KernelEvent) -> Unit): KernelRunResult {
        val session = RunSession(ports, settings, hooks, adapterProfile, request, control)
        return try {
            session.run(emit)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val step = session.stepIndex
            emit(KernelEvent.Failed(t, step))
            session.finishFailed(t, step)
        }
    }
}

/** 单次 run 的全部可变状态（不跨 run；续跑经 ResumeBundle / TaskJournal 重建）。 */
internal class RunSession(
    val ports: KernelPorts,
    val settings: KernelSettings,
    val hooks: KernelHooks,
    val adapterProfile: AdapterProfile,
    val request: KernelRequest,
    val control: KernelControl,
) {
    val constants: RkConstants = settings.constants
    /** 续跑沿用同一 run_id（重放 ≠ 重做：真正重做需新 run_id，M-24）。 */
    val runId: String = request.resume?.runId ?: settings.ids.newId("run")
    val spec: TerminalSpec = request.terminalSpec
    val budget = RunBudget(spec.budget, settings.clock)
    val trace = mutableListOf<TraceEvent>()
    val replayTrace = mutableListOf<ReplayTraceEvent>()
    val actions = mutableListOf<Action>()
    val modelCalls = ModelCallRecorder()
    val responses = HashMap<String, com.arox.agent.core.mcode.contract.ModelResponse>()
    val receipts = ReceiptLedger()
    val consent = ConsentBook(ConsentLedger(settings.ids.newId("ledger"), runId), settings.clock, constants)
    val repair = RepairBudget(constants)
    val ladder = DegradationLadder(constants)
    val curator = ContextCurator(constants)
    val grounder = Grounder(constants)
    val judge = VerdictJudge(constants)
    val aligner = Aligner(constants) { cap -> ports.capabilities?.current?.grants(listOf(cap)) ?: true }
    val planner = ToolAggregatorPlanner(constants)
    val procedures: ProcedureLibrary = ports.procedures
    val gate = ShouldDeliberate(constants)

    var context: CognitiveContext = request.context ?: CognitiveContext(
        contextId = settings.ids.newId("cx"),
        runId = runId,
        assemblyRef = request.assembly.assemblyId,
        terminalSpecRef = spec.specId,
    )
    var assembly: AssemblyPlan = request.assembly
    var snapshot: InitialGroundSnapshot? = null
    var belief: StateBelief? = null
    var delta: GoalDelta? = null
    var lastObservations: List<com.arox.agent.core.mcode.contract.Observation> = emptyList()
    var lifecycle: RunLifecycleState = RunLifecycleState.CREATED
    var stepIndex: Int = 0
    var clarifyRounds: Int = 0
    var consentDenied: Boolean = false
    var outsideAllowlist: String? = null
    var actionsAfterCancel: Int = 0
    var undispatched: Int = 0
    var forceFullReasoning: Boolean = true
    var sideEffectsCommitted: Int = 0
    var deviceEpoch: Int = request.assembly.planEpoch
    private var seqCounter = 0L

    fun now(): Long = settings.clock()

    fun nextSeq(): Long = ++seqCounter

    fun trace(
        kind: TraceKind,
        phase: com.arox.agent.core.mcode.contract.Phase?,
        builder: TraceEvent.() -> TraceEvent = { this },
    ): TraceEvent {
        val base = TraceEvent(
            eventId = settings.ids.newId("evt"),
            runId = runId,
            taskId = spec.specId,
            step = stepIndex,
            kind = kind,
            phase = phase,
            assemblyId = assembly.assemblyId,
            capabilitySnapshotVersion = assembly.capabilitySnapshotVersion,
            slotGeneration = assembly.slotGeneration,
            protocolVersion = assembly.protocolVersion,
            recordedAt = java.time.Instant.ofEpochMilli(now()).toString(),
        ).builder()
        trace += base
        return base
    }

    fun currentSnapshot(): CapabilitySnapshot =
        ports.capabilities?.current ?: CapabilitySnapshot(
            snapshotVersion = assembly.capabilitySnapshotVersion,
            capturedAt = now(),
            channel = assembly.channel,
            slotGeneration = assembly.slotGeneration,
            granted = assembly.descriptors.values.flatMap { it.requiredCapabilities }.toSet(),
        )

    fun budgetExhausted(): Boolean = budget.exhausted() != RunBudget.Exhaustion.NONE

    fun result(verdict: TerminalVerdict, undispatchedCount: Int = undispatched): KernelRunResult = KernelRunResult(
        runId = runId,
        actions = actions.toList(),
        terminalVerdict = verdict,
        trace = trace.toList(),
        budgetUsage = budget.usage(),
        lifecycle = lifecycle,
        modelCalls = modelCalls.count,
        sideEffectsCommitted = sideEffectsCommitted,
        undispatchedActions = undispatchedCount,
    )

    fun finishFailed(t: Throwable, step: Int): KernelRunResult {
        lifecycle = RunLifecycleState.FAILED
        return result(
            TerminalVerdict(
                verdict = Verdict.FAILED,
                level = VerdictLevel.KERNEL_SELF,
                specId = spec.specId,
                stateBeliefId = belief?.stateBeliefId ?: "none",
                reasonCode = ReasonCode.ENV_ANOMALY,
                traceRange = listOf(0, maxOf(0, step)),
            ).let { it.copy(assertionResults = listOf(com.arox.agent.core.mcode.verdict.AssertionResult("kernel.exception", JsonPrimitive(t.javaClass.simpleName), null, false))) },
        )
    }

    // ── 主循环 ─────────────────────────────────────────────────────────────────

    suspend fun run(emit: suspend (KernelEvent) -> Unit): KernelRunResult {
        if (!begin(emit)) return finishWith(emit, lastVerdict!!)
        while (true) {
            stepIndex += 1
            when (handleExternalEvents(emit)) {
                EventOutcome.CANCELLED -> return finishCancelled(emit)
                EventOutcome.RESUMED_WITH_EDIT -> Unit
                EventOutcome.NONE -> Unit
            }
            refreshAssembly(emit)
            if (control.isCancelled()) return finishCancelled(emit)
            if (budgetExhausted()) {
                return finishWith(emit, incomplete(ReasonCode.BUDGET_EXHAUSTED))
            }
            if (!ground(emit)) return finishWith(emit, incomplete(ReasonCode.ENV_ANOMALY))
            val carry = checkCarry(emit)
            if (carry != null) return finishWith(emit, carry)
            when (val planned = deliberate(emit)) {
                is DeliberateOutcome.Incomplete -> return finishWith(emit, incomplete(planned.reason))
                DeliberateOutcome.Cancelled -> return finishCancelled(emit)
                DeliberateOutcome.Clarify -> return finishWith(emit, needsClarification())
                is DeliberateOutcome.Planned -> {
                    val aligned = align(emit, planned.delta)
                    if (aligned == null) {
                        return finishWith(emit, if (consentDenied) outOfScope() else needsClarification())
                    }
                    val emitted = emitAndObserve(emit, aligned, planned.delta.procedureRef)
                    // N-09：CANCEL 后至多再跑 1 个原子动作，之后立刻停止，不再接地 / 判定
                    if (emitted.cancelled || control.isCancelled()) return finishCancelled(emit)
                    if (!reground(emit)) return finishWith(emit, incomplete(ReasonCode.ENV_ANOMALY))
                    val verdict = judgeAndVerify(emit)
                    emit(KernelEvent.VerdictReady(verdict, stepIndex))
                    lastVerdict = verdict
                    if (verdict.verdict != Verdict.INCOMPLETE) return finishWith(emit, verdict)
                    reflectIfNeeded(emit)
                    val repairExit = recordRepair(emit)
                    if (repairExit != null) return finishWith(emit, repairExit)
                    budget.consumeStep(emitted.durationMs, emitted.dispatched, curator.itemCount(context))
                    emit(KernelEvent.BudgetUpdated(budget.usage(), stepIndex))
                    if (control.isCancelled()) return finishCancelled(emit)
                }
            }
        }
    }

    var lastVerdict: TerminalVerdict? = null
    var lastValidatorOutcomes: List<com.arox.agent.core.mcode.verdict.ValidatorOutcome> = emptyList()

    internal fun incomplete(reason: ReasonCode): TerminalVerdict =
        TerminalVerdict.incomplete(spec.specId, belief?.stateBeliefId ?: "none", reason, stepIndex, delta?.navigationVerdict)
            .let { v -> if (lastValidatorOutcomes.isEmpty()) v else v.copy(validatorResults = lastValidatorOutcomes) }

    internal fun needsClarification(): TerminalVerdict = TerminalVerdict(
        verdict = Verdict.NEEDS_CLARIFICATION,
        level = VerdictLevel.NAMED_VALIDATORS,
        specId = spec.specId,
        stateBeliefId = belief?.stateBeliefId ?: "none",
        reasonCode = ReasonCode.AMBIGUOUS_ASSERTION,
        traceRange = listOf(0, stepIndex),
    )

    internal fun outOfScope(): TerminalVerdict = TerminalVerdict(
        verdict = Verdict.OUT_OF_SCOPE,
        level = VerdictLevel.NAMED_VALIDATORS,
        specId = spec.specId,
        stateBeliefId = belief?.stateBeliefId ?: "none",
        reasonCode = if (outsideAllowlist != null) ReasonCode.OUT_OF_ALLOWLIST else ReasonCode.CONSENT_DENIED,
        traceRange = listOf(0, stepIndex),
    )

    suspend fun finishWith(emit: suspend (KernelEvent) -> Unit, verdict: TerminalVerdict): KernelRunResult {
        lifecycle = if (verdict.verdict == Verdict.FAILED) RunLifecycleState.FAILED else RunLifecycleState.COMPLETED
        emit(KernelEvent.LifecycleChanged(lifecycle, null, stepIndex))
        trace(TraceKind.phase, com.arox.agent.core.mcode.contract.Phase.VERDICT) {
            copy(reasonCode = verdict.reasonCode.name, reflectionUsed = if (budget.reflectionUsed) 1 else 0)
        }
        if (verdict.verdict == Verdict.SUCCESS) consolidate(verdict)
        val result = result(verdict.copy(traceRange = listOf(0, stepIndex)))
        emit(KernelEvent.Completed(result))
        return result
    }

    private suspend fun finishCancelled(emit: suspend (KernelEvent) -> Unit): KernelRunResult {
        lifecycle = RunLifecycleState.CANCELLED
        emit(KernelEvent.LifecycleChanged(lifecycle, RunEventType.CANCEL, stepIndex))
        val result = result(
            TerminalVerdict.incomplete(spec.specId, belief?.stateBeliefId ?: "none", ReasonCode.BUDGET_EXHAUSTED, stepIndex, delta?.navigationVerdict),
        )
        emit(KernelEvent.Cancelled(control.reason.value ?: "USER_CANCELLED", stepIndex, actionsAfterCancel, undispatched))
        emit(KernelEvent.Completed(result))
        return result
    }

    private suspend fun consolidate(verdict: TerminalVerdict) {
        val memory = ports.memory ?: return
        val pin = request.resume?.let { com.arox.agent.core.mcode.memory.MemoryVersionPin("sha256:" + assembly.assemblyId, "resume:" + it.resumeId, assembly.slotGeneration) }
        memory.consolidate(
            com.arox.agent.core.mcode.memory.ConsolidationInput(
                runId = runId,
                verdict = verdict.verdict,
                validatorsPassed = verdict.validatorResults.all { it.passed },
                receiptsPresent = receipts.committed().isNotEmpty() || actions.isEmpty(),
                traceRef = "trace://$runId",
                pin = pin,
            ),
        )
    }

    // ── 开始：生命周期、续跑校验、初始接地 ─────────────────────────────────────

    suspend fun begin(emit: suspend (KernelEvent) -> Unit): Boolean {
        lifecycle = RunLifecycle.transition(lifecycle, RunLifecycleState.ACTIVE)
        emit(KernelEvent.LifecycleChanged(lifecycle, null, 0))
        val resume = request.resume
        if (resume != null) {
            budget.restoreReflectionUsed(resume.reflectionUsed == 1)
            resume.receiptIdsCommitted.forEach { receipts.commit(it) }
            context = context.copy(reconstructed = true)
            val journal = ports.journal
            val checkpoint = journal?.lastCheckpoint(runId)
            if (checkpoint != null) {
                val stale = journal.staleCheckpoint(checkpoint, settings.executor)
                if (stale.stale) {
                    trace(TraceKind.phase, null) { copy(reasonCode = ReasonCode.STALE_CHECKPOINT_AWAITING_USER.name) }
                    val proceed = if (settings.clarificationPolicy == ClarificationPolicy.TERMINAL) {
                        false
                    } else {
                        val answer = requestClarification(emit, "检测到旧检查点（${stale.reasons.joinToString()}）：是否继续上次任务？", listOf("continue", "restart"), round = 0)
                        answer != null && answer.answered && answer.option == "continue"
                    }
                    if (!proceed) {
                        lastVerdict = incomplete(ReasonCode.STALE_CHECKPOINT_AWAITING_USER)
                        return false
                    }
                }
            }
        }
        forceFullReasoning = true
        refreshAssembly(emit, RefreshHint.LOOP_TOP)
        var snap = ports.grounding.captureSnapshot(runId, assembly)
        if (snap == null || snap.freshness(now()) != com.arox.agent.core.mcode.grounding.Freshness.fresh) {
            // A2-11：过期先只读重取一次；仍取不到即 GROUND_STALE，不伪造状态
            snap = ports.grounding.captureSnapshot(runId, assembly)
        }
        if (snap == null) {
            trace(TraceKind.phase, com.arox.agent.core.mcode.contract.Phase.GROUND) { copy(reasonCode = CauseCode.GROUND_STALE.name) }
            lastVerdict = incomplete(ReasonCode.ENV_ANOMALY)
            return false
        }
        snapshot = snap
        deviceEpoch = assembly.planEpoch
        val first = grounder.ground(
            Grounder.Input(runId, 0, assembly, snap, emptyList(), emptyList(), null, settings.ids.newId("belief"), now(), listOf(snap.source)),
            spec,
            settings.ids.newId("goal"),
        )
        belief = first.belief
        delta = first.delta
        context = context.copy(assemblyRef = assembly.assemblyId)
        emit(KernelEvent.Grounded(first.belief, first.delta))
        trace(TraceKind.phase, com.arox.agent.core.mcode.contract.Phase.GROUND) {
            copy(stateBeliefId = first.belief.stateBeliefId, goalDeltaId = first.delta.goalDeltaId)
        }
        return true
    }

    // ── 外部事件 ───────────────────────────────────────────────────────────────

    enum class EventOutcome { CANCELLED, RESUMED_WITH_EDIT, NONE }

    private suspend fun handleExternalEvents(emit: suspend (KernelEvent) -> Unit): EventOutcome {
        val events = control.drainEvents()
        if (control.isCancelled()) return EventOutcome.CANCELLED
        var outcome = EventOutcome.NONE
        for (event in events) {
            val next = RunLifecycle.onEvent(lifecycle, event.type) ?: continue
            when (event.type) {
                RunEventType.PAUSE, RunEventType.LOCK, RunEventType.LOW_MEMORY, RunEventType.PROCESS_DEATH, RunEventType.TAKEOVER -> {
                    lifecycle = RunLifecycle.transition(lifecycle, next)
                    emit(KernelEvent.LifecycleChanged(lifecycle, event.type, stepIndex))
                    trace(TraceKind.phase, null) { copy(reasonCode = event.reasonCode) }
                    val seen = control.resumeVersion.value
                    val resumed = withTimeoutOrNull(settings.clarificationTimeoutMs) {
                        control.resumeVersion.first { it > seen }
                    }
                    if (resumed == null && !control.isCancelled()) {
                        // 超时未恢复：保持挂起并落检查点，由宿主稍后 RESUME；本 run 以 INCOMPLETE 结束等待续跑
                        lastVerdict = incomplete(ReasonCode.STALE_CHECKPOINT_AWAITING_USER)
                        outcome = EventOutcome.CANCELLED
                        return outcome
                    }
                    if (!control.isCancelled()) {
                        lifecycle = RunLifecycleState.ACTIVE
                        emit(KernelEvent.LifecycleChanged(lifecycle, RunEventType.RESUME, stepIndex))
                    }
                }
                RunEventType.EDIT_INTENT, RunEventType.INSERT_TASK -> {
                    lifecycle = RunLifecycleState.SUSPENDED
                    emit(KernelEvent.LifecycleChanged(lifecycle, event.type, stepIndex))
                    trace(TraceKind.phase, null) { copy(reasonCode = event.reasonCode) }
                    val edited = event.payload?.get("text")?.toString()?.trim('"') ?: event.payloadRef
                    if (!edited.isNullOrBlank()) {
                        context = context.copy(
                            planNotes = curator.applyNoteDelta(
                                context.planNotes,
                                PlanNote(settings.ids.newId("note"), "edited_intent: $edited", source = "user_event"),
                            ),
                        )
                    }
                    forceFullReasoning = true
                    lifecycle = RunLifecycleState.ACTIVE
                    emit(KernelEvent.LifecycleChanged(lifecycle, RunEventType.RESUME, stepIndex))
                    outcome = EventOutcome.RESUMED_WITH_EDIT
                }
                else -> Unit
            }
            if (control.isCancelled()) return EventOutcome.CANCELLED
        }
        return outcome
    }

    // ── 循环顶刷新装配（Q06）──────────────────────────────────────────────────

    private suspend fun refreshAssembly(emit: suspend (KernelEvent) -> Unit, hint: RefreshHint = RefreshHint.LOOP_TOP) {
        if (hint == RefreshHint.LOOP_TOP) {
            val changed = ports.capabilities?.let { it.current.snapshotVersion != assembly.capabilitySnapshotVersion } == true
            if (!changed && !consent.dirty()) return
        }
        val previous = assembly
        var refreshed = ports.assemblies.refresh(previous, if (consent.dirty()) RefreshHint.LEDGER_DIRTY else hint)
        var attempts = 0
        while (refreshed.planEpoch != deviceEpoch && attempts < constants.refreshReassembleMax) {
            attempts += 1
            refreshed = ports.assemblies.refresh(refreshed, RefreshHint.LOOP_TOP)
        }
        if (refreshed.assemblyId != previous.assemblyId) {
            assembly = refreshed
            consent.clearDirty()
            trace(TraceKind.phase, null) { copy(staleAssemblyId = previous.assemblyId, assemblyId = refreshed.assemblyId) }
            emit(KernelEvent.AssemblyRefreshed(refreshed, previous.assemblyId, stepIndex))
            forceFullReasoning = true
        }
    }

    // ── 接地 ──────────────────────────────────────────────────────────────────

    private suspend fun ground(emit: suspend (KernelEvent) -> Unit): Boolean {
        val current = snapshot ?: return false
        val input = Grounder.Input(runId, stepIndex, assembly, current, lastObservations, emptyList(), belief, settings.ids.newId("belief"), now())
        val output = grounder.ground(input, spec, settings.ids.newId("goal"))
        belief = output.belief
        delta = output.delta
        emit(KernelEvent.Grounded(output.belief, output.delta))
        trace(TraceKind.phase, com.arox.agent.core.mcode.contract.Phase.GROUND) {
            copy(
                stateBeliefId = output.belief.stateBeliefId,
                goalDeltaId = output.delta.goalDeltaId,
                reasonCode = output.drift.name.takeIf { it != DriftSignal.none.name },
            )
        }
        return true
    }

    private suspend fun reground(emit: suspend (KernelEvent) -> Unit): Boolean {
        ports.grounding.captureSnapshot(runId, assembly)?.let { snapshot = it }
        return ground(emit)
    }

    /** StateCarry 校验（卷04 §2.3 / M-13）：每个校验点核对 must_carry 键；丢失即 NEEDS_CLARIFICATION。 */
    private suspend fun checkCarry(emit: suspend (KernelEvent) -> Unit): TerminalVerdict? {
        val carryRef = context.stateCarryRef ?: return null
        val carried = context.planNotes.entries.filter { it.text.startsWith("carry:") }
            .map { it.text.removePrefix("carry:").substringBefore('=') }
            .toSet()
        if (carried.isEmpty()) return null
        val carry = com.arox.agent.core.mcode.context.StateCarry(
            carryRef, runId,
            carried.map { com.arox.agent.core.mcode.context.CarryItem(it, "", "context") },
        )
        val check = com.arox.agent.core.mcode.context.CarryChecker().check(carry, carried, stepIndex)
        if (check == com.arox.agent.core.mcode.context.CarryCheck.LOST) {
            trace(TraceKind.phase, com.arox.agent.core.mcode.contract.Phase.GROUND) { copy(reasonCode = "STATE_CARRY_LOST") }
            return needsClarification()
        }
        return null
    }

    /** 澄清请求：TERMINAL 策略返回 null（调用方发终态）；INTERACTIVE 发事件并等待回答（超时 / 跳过 → skipped）。 */
    internal suspend fun requestClarification(emit: suspend (KernelEvent) -> Unit, prompt: String, options: List<String>, round: Int, limited: Boolean = true): ClarificationAnswer? {
        if (settings.clarificationPolicy == ClarificationPolicy.TERMINAL) return null
        // N-10 只约束「同一问题的澄清轮次」；逐次同意是 per_call 的新请求，不计入轮次上限
        if (limited && round >= constants.clarifyMaxRounds) return null
        val requestId = settings.ids.newId("clarify")
        // 先登记再发事件：宿主可能在 collect lambda 里同步回答，不能丢
        val deferred = control.registerClarification(requestId)
        emit(KernelEvent.ClarificationRequested(requestId, prompt, options, round, stepIndex))
        trace(TraceKind.phase, null) { copy(reasonCode = "CLARIFICATION_REQUESTED") }
        val answer = try {
            withTimeoutOrNull(settings.clarificationTimeoutMs) { deferred.await() }
        } finally {
            control.unregisterClarification(requestId)
        } ?: ClarificationAnswer(requestId, skipped = true)
        if (limited) clarifyRounds += 1
        emit(KernelEvent.ClarificationAnswered(requestId, answer, stepIndex))
        return answer
    }
}

/** 一次推理阶段的结局。 */
internal sealed interface DeliberateOutcome {
    data class Planned(val delta: PlanDelta) : DeliberateOutcome
    data class Incomplete(val reason: ReasonCode) : DeliberateOutcome
    data object Cancelled : DeliberateOutcome
    data object Clarify : DeliberateOutcome
}
