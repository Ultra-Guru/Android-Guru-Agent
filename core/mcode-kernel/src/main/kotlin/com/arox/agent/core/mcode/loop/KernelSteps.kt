package com.arox.agent.core.mcode.loop

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.RkConstants
import com.arox.agent.core.mcode.align.EmitConsent
import com.arox.agent.core.mcode.assembly.CapabilityCheck
import com.arox.agent.core.mcode.assembly.ConsentPolicy
import com.arox.agent.core.mcode.assembly.DescriptorRisk
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.mcode.context.PlanNote
import com.arox.agent.core.mcode.context.ProcedureStatus
import com.arox.agent.core.mcode.contract.Action
import com.arox.agent.core.mcode.contract.ActionBatch
import com.arox.agent.core.mcode.contract.AssertSource
import com.arox.agent.core.mcode.contract.CandidateAction
import com.arox.agent.core.mcode.contract.ConsentEntry
import com.arox.agent.core.mcode.contract.ConsentRisk
import com.arox.agent.core.mcode.contract.ConsentScope
import com.arox.agent.core.mcode.contract.ConsentState
import com.arox.agent.core.mcode.contract.ModelCallRecord
import com.arox.agent.core.mcode.contract.ModelRequest
import com.arox.agent.core.mcode.contract.ModelLayout
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.contract.ParamsFingerprint
import com.arox.agent.core.mcode.contract.PlanDelta
import com.arox.agent.core.mcode.contract.Purpose
import com.arox.agent.core.mcode.contract.ReflectionNote
import com.arox.agent.core.mcode.contract.ResponseContract
import com.arox.agent.core.mcode.contract.StrictSchema
import com.arox.agent.core.mcode.contract.TraceKind
import com.arox.agent.core.mcode.contract.Phase
import com.arox.agent.core.mcode.error.CauseCode
import com.arox.agent.core.mcode.grounding.Grounder
import com.arox.agent.core.mcode.hooks.HookContext
import com.arox.agent.core.mcode.hooks.HookDecision
import com.arox.agent.core.mcode.hooks.KernelHook
import com.arox.agent.core.mcode.journal.ReplayTraceEvent
import com.arox.agent.core.mcode.model.ModelCallRecorder
import com.arox.agent.core.mcode.plan.PlanDeltaValidator
import com.arox.agent.core.mcode.plan.ValidatorContext
import com.arox.agent.core.mcode.plan.ValidatorDecision
import com.arox.agent.core.mcode.plan.ValidatorDecisionKind
import com.arox.agent.core.mcode.plan.ValidatorError
import com.arox.agent.core.mcode.plan.ValidatorLayer
import com.arox.agent.core.mcode.repair.ErrorSignature
import com.arox.agent.core.mcode.stream.StreamAccumulator
import com.arox.agent.core.mcode.stream.StreamStatus
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.mcode.verdict.TerminalVerdict
import com.arox.agent.core.mcode.verdict.Verdict
import com.arox.agent.core.mcode.verdict.ValidatorInput
import com.arox.agent.core.mcode.verdict.ValidatorOutcome
import com.arox.agent.core.mcode.verdict.VerdictLevel
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * SGC-Loop 各阶段的实现（RunSession 的扩展函数；主循环见 [RunSession.run]）。
 * 拆文件只为可读性：所有函数共享同一个 run 的可变状态，不跨 run。
 */

internal class Emitted(val cancelled: Boolean, val dispatched: Int, val durationMs: Long)

// ── DELIBERATE ────────────────────────────────────────────────────────────────

/** 快速路径候选程序：valid 且能在当前装配内展开（模板工具全部仍在 selected）。 */
internal fun RunSession.candidateProcedure(): com.arox.agent.core.mcode.context.ExecutableProcedure? =
    procedures.all().firstOrNull { p ->
        p.status == ProcedureStatus.valid && procedures.isExpandableIn(p, assembly) &&
            (p.intentKey == request.query.text || p.functionalKey == spec.taskFamily)
    }

internal fun RunSession.validatorContext(): ValidatorContext {
    val constraints = HashMap<String, Map<String, String>>()
    for ((id, d) in assembly.descriptors) {
        val props = d.inputSchema["properties"] as? JsonObject ?: continue
        val bools = props.mapNotNull { (k, v) ->
            val type = ((v as? JsonObject)?.get("type") as? JsonPrimitive)?.content
            if (type == "boolean") k to "boolean" else null
        }.toMap()
        if (bools.isNotEmpty()) constraints[id] = bools
    }
    val ledgerByTool = HashMap<String, String>()
    for (e in consent.state.entries) {
        val tool = e.idempotencyKey.getOrNull(2) ?: continue
        ledgerByTool[tool] = e.state.name
    }
    return ValidatorContext(
        assemblySelected = assembly.selected.toSet(),
        deviceEpoch = deviceEpoch,
        argConstraints = constraints,
        consentLedger = ledgerByTool,
        budgetLeft = budget.budgetLeft(),
        channelAllowlist = assembly.descriptors.values.flatMap { it.channelAllowlist }.map { it.name }.distinct(),
    )
}

/** 从模型响应里取 PlanDelta JSON：优先 `plan_delta` 工具调用的参数，其次文本块里的 strict JSON。 */
internal fun extractPlanDeltaJson(response: com.arox.agent.core.mcode.contract.ModelResponse): JsonObject? {
    response.toolCallsAssembled.firstOrNull { it.name.lowercase().endsWith("plan_delta") }
        ?.takeIf { it.arguments is JsonObject }?.let { return it.arguments as JsonObject }
    for (block in response.contentBlocksRaw) {
        val obj = block as? JsonObject ?: continue
        val text = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
        val trimmed = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        if (!trimmed.startsWith("{")) continue
        runCatching { RkJson.parseObject(trimmed) }.getOrNull()?.let { return it }
    }
    return null
}

internal suspend fun RunSession.callModel(emit: suspend (KernelEvent) -> Unit, purpose: Purpose, repairAttempt: Int, errors: List<ValidatorError>): com.arox.agent.core.mcode.contract.ModelResponse? {
    val callId = settings.ids.newId("mc")
    var repairRef: String? = null
    if (errors.isNotEmpty()) {
        repairRef = "blob://repair-$callId"
        val payload = buildJsonArray { errors.forEach { e -> add(buildJsonObject { put("code", e.code); put("path", e.path); put("message", e.message) }) } }
        ports.blob.put(repairRef, RkJson.canonical(payload).toByteArray(Charsets.UTF_8))
    }
    val request = ModelRequest(
        callId = callId,
        runId = runId,
        step = stepIndex,
        purpose = purpose,
        provider = ports.model.provider,
        modelActualId = null,
        layout = ModelLayout(
            assemblyRef = assembly.assemblyId,
            planEpoch = assembly.planEpoch,
            groundSnapshotRef = snapshot?.snapshotId ?: "none",
            cognitiveContextRef = context.contextId,
            planDeltaSchemaRef = RkJson.PLAN_DELTA_SCHEMA_REF,
            dataEnvelopes = listOfNotNull(repairRef),
        ),
        paramsFingerprint = ParamsFingerprint(toolsHash = RkJson.hashRef(assembly.selected.joinToString(","))),
        responseContract = ResponseContract(strictSchema = StrictSchema.OFF, streaming = true),
    )
    val fingerprint = ModelCallRecorder.fingerprint(request)
    val startedAt = now()
    responses[fingerprint]?.let { cached ->
        // 重放命中（I3）：注入缓存结果，绝不重问模型
        trace(TraceKind.model_call, Phase.DELIBERATE) { copy(requestFingerprint = fingerprint, meter = meter.copy(tokens = null, tools = 0, wallMs = 0)) }
        replayEvent("model_call") { it.copy(requestFingerprint = fingerprint) }
        return cached
    }
    if (!budget.consumeProviderCall()) return null
    val accumulator = StreamAccumulator(adapterProfile)
    val rawChunks = mutableListOf<JsonElement>()
    try {
        ports.model.stream(request).collect { chunk ->
            rawChunks += chunk
            accumulator.feed(chunk)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        trace(TraceKind.model_call, Phase.DELIBERATE) { copy(requestFingerprint = fingerprint, reasonCode = CauseCode.IPC_PARTIAL.name) }
        return null
    }
    accumulator.close(streamEnd = true)
    val result = accumulator.result()
    val response = result.toModelResponse(callId, JsonArray(rawChunks))
    val rawRef = "blob://$callId"
    ports.blob.put(rawRef, RkJson.canonical(JsonArray(rawChunks)).toByteArray(Charsets.UTF_8))
    val record = ModelCallRecord(
        recordId = settings.ids.newId("mcr"),
        callId = callId,
        runId = runId,
        step = stepIndex,
        purpose = purpose,
        provider = ports.model.provider,
        modelActualId = null,
        modelVersion = null,
        requestFingerprint = fingerprint,
        responseRawRef = rawRef,
        thinkingSignaturePresent = response.thinkingSignaturePresent,
        finishReason = response.finishReason,
        runUsage = response.runUsage,
        latencyMs = (now() - startedAt).coerceAtLeast(0),
        errorClass = null,
        repairAttempt = repairAttempt,
        prunedHash = null,
    )
    modelCalls.record(record)
    responses[fingerprint] = response
    emit(KernelEvent.ModelCalled(record, stepIndex))
    trace(TraceKind.model_call, Phase.DELIBERATE) {
        copy(
            requestFingerprint = fingerprint,
            meter = meter.copy(tokens = null, tools = 0, wallMs = record.latencyMs),
            providerUsageRaw = response.runUsage.usageRaw,
            reasonCode = result.status.name.takeIf { it != StreamStatus.PASS.name },
        )
    }
    replayEvent("model_call") { it.copy(requestFingerprint = fingerprint) }
    return response
}

internal fun RunSession.replayEvent(kind: String, transform: (ReplayTraceEvent) -> ReplayTraceEvent = { it }): ReplayTraceEvent {
    val base = ReplayTraceEvent(
        eventId = settings.ids.newId("rev"),
        kind = kind,
        step = stepIndex,
        recordedAt = java.time.Instant.ofEpochMilli(now()).toString(),
    )
    val event = transform(base)
    replayTrace += event
    return event
}

internal suspend fun RunSession.deliberate(emit: suspend (KernelEvent) -> Unit): DeliberateOutcome {
    val currentBelief = belief ?: return DeliberateOutcome.Incomplete(ReasonCode.ENV_ANOMALY)
    val currentDelta = delta ?: return DeliberateOutcome.Incomplete(ReasonCode.ENV_ANOMALY)

    // PRE_COMPACT：剪枝前落全量 trace 引用并留 pruned_hash
    if (curator.shouldPrune(context)) {
        val compact = hooks.fire(HookContext(KernelHook.PRE_COMPACT, stepIndex, assembly, belief = currentBelief))
        if (compact is HookDecision.Proceed) {
            val before = context.recentObservations.items
            context = curator.prune(context)
            trace(TraceKind.phase, Phase.DELIBERATE) { copy(prunedHash = context.recentObservations.prunedHash.takeIf { before.size != context.recentObservations.items.size }) }
        }
    }

    val procedure = candidateProcedure()
    val cadence = gate.decide(
        ShouldDeliberate.Input(
            belief = currentBelief,
            delta = currentDelta,
            context = context,
            budget = budget,
            stepIndex = stepIndex,
            assemblyChangedSinceLastStep = forceFullReasoning,
            hasVerifiedProcedure = procedure != null,
            fastPathEnabled = settings.fastPathEnabled,
        ),
    )
    forceFullReasoning = false
    ladder.resamplesUsedThisCall = 0
    var repairErrors: List<ValidatorError> = emptyList()
    var lastParsed: PlanDelta? = null
    val maxAttempts = 1 + constants.resampleMaxPerCall
    for (attempt in 0 until maxAttempts) {
        if (control.isCancelled()) return DeliberateOutcome.Cancelled
        if (cadence == ShouldDeliberate.Cadence.FAST_PATH && procedure != null && attempt == 0) {
            val expanded = expandProcedure(procedure)
            emit(KernelEvent.PlanAccepted(expanded))
            trace(TraceKind.phase, Phase.DELIBERATE) { copy(procedureId = procedure.procedureId) }
            return DeliberateOutcome.Planned(expanded)
        }
        val purpose = if (attempt == 0) Purpose.PRIMARY else Purpose.REPAIR
        val response = callModel(emit, purpose, attempt, repairErrors) ?: return DeliberateOutcome.Incomplete(ReasonCode.ENV_ANOMALY)
        val json = extractPlanDeltaJson(response)
        val decision = if (json == null) {
            ValidatorDecision(ValidatorDecisionKind.RESAMPLE, ValidatorLayer.L1, listOf(ValidatorError(code = "NO_PLAN_DELTA", message = "response carried no parseable PlanDelta")))
        } else {
            PlanDeltaValidator.validate(json, validatorContext())
        }
        PlanDeltaValidator.parse(json ?: JsonObject(emptyMap()))?.let { lastParsed = it }
        when (decision.decision) {
            ValidatorDecisionKind.PASS -> {
                val parsed = checkNotNull(lastParsed)
                ladder.onValid()
                context = context.copy(
                    planNotes = parsed.incrementalNote?.let { note ->
                        val text = note["text"]?.let { RkJson.canonical(it) } ?: RkJson.canonical(note)
                        curator.applyNoteDelta(context.planNotes, PlanNote(settings.ids.newId("note"), text, source = "plan_delta"))
                    } ?: context.planNotes,
                )
                emit(KernelEvent.PlanAccepted(parsed))
                trace(TraceKind.phase, Phase.DELIBERATE) { copy(procedureId = parsed.procedureRef) }
                return DeliberateOutcome.Planned(parsed)
            }
            ValidatorDecisionKind.TERMINATE -> return DeliberateOutcome.Incomplete(ReasonCode.BUDGET_EXHAUSTED)
            ValidatorDecisionKind.CONSENT -> {
                // L3 不重采样：INTERACTIVE 策略下交给 align 走唯一账本请求同意；TERMINAL 直接终态
                val parsed = lastParsed ?: return DeliberateOutcome.Clarify
                if (settings.clarificationPolicy == ClarificationPolicy.TERMINAL) return DeliberateOutcome.Clarify
                emit(KernelEvent.PlanRejected(decision, resampled = attempt > 0, step = stepIndex))
                return DeliberateOutcome.Planned(parsed)
            }
            ValidatorDecisionKind.RESAMPLE -> {
                emit(KernelEvent.PlanRejected(decision, resampled = attempt > 0, step = stepIndex))
                trace(TraceKind.phase, Phase.DELIBERATE) { copy(reasonCode = decision.errors.firstOrNull()?.code) }
                repairErrors = decision.errors
                if ((decision.layer == ValidatorLayer.L1 || decision.layer == ValidatorLayer.L2) && ladder.canResample() && attempt < maxAttempts - 1) {
                    ladder.consumeResample()
                    continue
                }
                val level = ladder.onInvalid()
                return when {
                    ladder.shouldTerminate() || ladder.incompleteVerdictDue() || level == com.arox.agent.core.mcode.plan.DegradeLevel.L3_TERMINATE ->
                        DeliberateOutcome.Incomplete(ReasonCode.VALIDATOR_FAILED)
                    lastParsed != null -> DeliberateOutcome.Planned(ladder.minimalPlanDelta(lastParsed))
                    else -> DeliberateOutcome.Clarify
                }
            }
        }
    }
    return DeliberateOutcome.Incomplete(ReasonCode.VALIDATOR_FAILED)
}

private fun RunSession.expandProcedure(procedure: com.arox.agent.core.mcode.context.ExecutableProcedure): PlanDelta {
    val revalidated = procedures.revalidate(
        procedure, assembly,
        changedToolIds = emptySet(), changedCapabilities = emptySet(),
        currentSnapshotVersion = assembly.capabilitySnapshotVersion,
        currentSlotGeneration = assembly.slotGeneration,
        currentProtocolVersion = assembly.protocolVersion,
    )
    val candidates = procedures.expand(revalidated).filter { assembly.isSelected(it.toolId) }
    return PlanDelta(
        planDeltaId = settings.ids.newId("pd"),
        runId = runId,
        step = stepIndex,
        planEpoch = assembly.planEpoch,
        assemblyId = assembly.assemblyId,
        groundSnapshotRef = snapshot?.snapshotId ?: "none",
        intent = revalidated.intentKey,
        target = revalidated.functionalKey,
        candidateActions = candidates,
        procedureRef = revalidated.procedureId,
        consentRequired = candidates.any { it.consentRequired },
    )
}

// ── ALIGN + CONSENT ───────────────────────────────────────────────────────────

internal suspend fun RunSession.align(emit: suspend (KernelEvent) -> Unit, delta: PlanDelta): List<CandidateAction>? {
    val currentBelief = belief ?: return null
    val survivors = mutableListOf<CandidateAction>()
    var askedClarification = false
    for (candidate in delta.candidateActions) {
        val checkId = settings.ids.newId("align")
        val consentId = consent.state.entries.firstOrNull { it.idempotencyKey.getOrNull(2) == candidate.toolId && it.state == ConsentState.granted && !it.consumed }?.consentId
        val check = aligner.align(checkId, currentBelief.stateBeliefId, delta.intent, candidate, assembly, deviceEpoch, consent.state, delta.consentRequired, consentId)
        trace(TraceKind.phase, Phase.ALIGN) {
            copy(
                alignmentCheckId = checkId,
                stateBeliefId = currentBelief.stateBeliefId,
                intentConsistencyHint = check.checks.firstFailingHint()?.name,
                consentId = consentId,
            )
        }
        // 单一裁决点（A2-2）：hint 不终止流程。只有「工具不在 selected」与「参数不合 schema」会改变候选集；
        // 能力 / 渠道 / 槽位由装配与执行端 OCC 确定性裁决，同意由唯一账本（下方循环）处理。
        when {
            !check.checks.intentTool.ok -> {
                val fallback = planner.fallbackFor(assembly, candidate.toolId)
                if (fallback != null) survivors += candidate.copy(toolId = fallback)
                else trace(TraceKind.phase, Phase.ALIGN) { copy(reasonCode = CauseCode.NOT_ASSEMBLED.name) }
            }
            !check.checks.argsSchema.ok -> {
                // FIX_ARGS 的一次纠正机会交给下一轮推理（S-11）；本条不派发
                trace(TraceKind.phase, Phase.ALIGN) { copy(reasonCode = CauseCode.SCHEMA_REJECTED.name) }
            }
            else -> survivors += candidate
        }
    }
    if (survivors.isEmpty()) {
        if (!askedClarification) return emptyList()
        val answer = requestClarification(emit, "动作无法与意图对齐（${delta.intent}），请澄清要做什么", emptyList(), clarifyRounds)
        if (answer == null || !answer.answered) return null
        context = context.copy(planNotes = curator.applyNoteDelta(context.planNotes, PlanNote(settings.ids.newId("note"), "clarified_intent: ${answer.text ?: answer.option}", source = "clarification")))
        forceFullReasoning = true
        return emptyList()
    }
    // ACI 白名单（越权即 OUT_OF_SCOPE）
    if (spec.aciAllowlist.isNotEmpty()) {
        val allowed = survivors.filter { s -> spec.aciAllowlist.any { it == "*" || s.toolId.startsWith(it) } }
        val dropped = survivors.filterNot { it in allowed }
        if (dropped.isNotEmpty()) outsideAllowlist = dropped.joinToString(",") { it.toolId }
        if (allowed.isEmpty()) return null
        survivors.clear()
        survivors += allowed
    }
    // 同意只有一本账（A2-16）
    for (s in survivors.toList()) {
        val descriptor = assembly.descriptor(s.toolId) ?: continue
        val needsConsent = s.consentRequired || delta.consentRequired || (descriptor.risk != DescriptorRisk.read && descriptor.consent == ConsentPolicy.per_call)
        if (!needsConsent) continue
        val existing = consent.state.entries.firstOrNull { it.idempotencyKey.getOrNull(2) == s.toolId && it.state == ConsentState.granted && !it.consumed }?.consentId
        val validity = consent.assertValidBeforeEmit(s.toolId, existing)
        if (validity == EmitConsent.OK) continue
        if (settings.clarificationPolicy == ClarificationPolicy.TERMINAL) return null
        val granted = requestConsent(emit, descriptor, s)
        if (!granted) {
            consentDenied = true
            return null
        }
    }
    return survivors
}

/** 交互式请求同意：弹窗 → 用户允许 / 拒绝；同一幂等键复用 consent_id，不弹第二次（N-06）。 */
private suspend fun RunSession.requestConsent(emit: suspend (KernelEvent) -> Unit, descriptor: ToolDescriptor, candidate: CandidateAction): Boolean {
    val requestId = settings.ids.newId("cr")
    val risk = when (descriptor.risk) {
        DescriptorRisk.read -> ConsentRisk.read
        DescriptorRisk.write -> ConsentRisk.write
        DescriptorRisk.external -> ConsentRisk.external
        DescriptorRisk.payment -> ConsentRisk.payment
    }
    val key = ConsentEntry.idempotencyKey(runId, "step-$stepIndex", candidate.toolId, RkJson.canonical(candidate.args))
    val existing = consent.state.entries.firstOrNull { it.idempotencyKey == key && it.state == ConsentState.granted && !it.consumed }
    if (existing != null) return true
    val answer = requestClarification(emit, "允许执行 ${candidate.toolId}（${descriptor.capability}，风险 ${risk.name}）？", listOf("allow_once", "allow_session", "deny"), clarifyRounds, limited = false)
    val choice = answer?.option ?: if (answer?.answered == true) "allow_once" else "deny"
    val state = if (choice == "deny") ConsentState.denied else ConsentState.granted
    val scope = if (choice == "allow_session") ConsentScope.session else ConsentScope.one_shot
    val entry = ConsentEntry(
        requestId = requestId,
        idempotencyKey = key,
        scope = scope,
        risk = risk,
        ttlMs = if (scope == ConsentScope.one_shot) constants.consentOneShotTtlMs else 0L,
        issuer = com.arox.agent.core.mcode.contract.ConsentIssuer.PlanGraph_user_confirm,
        state = state,
        consumed = false,
        consentId = settings.ids.newId("cs"),
    )
    consent.request(entry)
    trace(TraceKind.phase, Phase.ALIGN) { copy(consentId = entry.consentId, reasonCode = "CONSENT_" + state.name.uppercase()) }
    return state == ConsentState.granted
}

// ── EMIT + OBSERVE ────────────────────────────────────────────────────────────

internal suspend fun RunSession.emitAndObserve(emit: suspend (KernelEvent) -> Unit, candidates: List<CandidateAction>, procedureRef: String? = null): Emitted {
    val currentBelief = belief ?: return Emitted(cancelled = false, dispatched = 0, durationMs = 0)
    val compiled = mutableListOf<Action>()
    val alignmentId = settings.ids.newId("align")
    for ((index, candidate) in candidates.withIndex()) {
        val descriptor = assembly.descriptor(candidate.toolId) ?: continue
        val receiptId = Action.receiptId(runId, "step-$stepIndex-$index", 0)
        if (receipts.isCommitted(receiptId)) continue // G12：副作用单次
        val consentId = consent.state.entries.lastOrNull { it.idempotencyKey.getOrNull(2) == candidate.toolId && it.state == ConsentState.granted }?.consentId
        compiled += Action(
            tool = candidate.toolId,
            args = candidate.args,
            namespace = descriptor.namespace,
            receiptId = receiptId,
            assemblyId = assembly.assemblyId,
            stateBeliefId = currentBelief.stateBeliefId,
            alignmentCheckId = alignmentId,
            consentId = consentId,
            procedureId = procedureRef,
            capabilitySnapshotVersion = assembly.capabilitySnapshotVersion,
            step = stepIndex,
        )
    }
    val batch = ActionBatch(
        batchId = settings.ids.newId("bt"),
        assemblyId = assembly.assemblyId,
        actions = compiled,
        checkpoints = emptyList(),
    )
    val preDispatch = hooks.fire(HookContext(KernelHook.PRE_DISPATCH, stepIndex, assembly, actions = compiled, belief = currentBelief))
    if (preDispatch is HookDecision.Block) {
        trace(TraceKind.phase, Phase.EMIT) { copy(reasonCode = preDispatch.causeCode) }
        undispatched += compiled.size
        return Emitted(cancelled = false, dispatched = 0, durationMs = 0)
    }
    emit(KernelEvent.ActionsEmitted(batch))
    for (a in compiled) {
        actions += a
        trace(TraceKind.tool_call, Phase.EMIT) {
            copy(
                stateBeliefId = a.stateBeliefId,
                alignmentCheckId = a.alignmentCheckId,
                consentId = a.consentId,
                idempotencyKey = a.receiptId,
                action = com.arox.agent.core.mcode.contract.TraceAction(a.tool, a.args),
            )
        }
        replayEvent("tool_call") { it.copy(idempotencyKey = a.receiptId) }
    }
    val snapshotNow = currentSnapshot()
    val journalEntry = ports.journal?.beginStep(runId, stepIndex, settings.executor, compiled.firstOrNull()?.consentId, RkJson.hashRef(RkJson.canonical(buildJsonArray { compiled.forEach { add(it.args) } })))
    val startedAt = now()
    val observations = mutableListOf<Observation>()
    var dispatched = 0
    for (action in compiled) {
        if (control.isCancelled() && actionsAfterCancel >= constants.cancelMaxAtomicActions) {
            undispatched += 1
            continue
        }
        val descriptor = assembly.descriptor(action.tool)
        val occ = ports.capabilities?.check(action.capabilitySnapshotVersion, descriptor?.requiredCapabilities.orEmpty())
        val receipt = if (occ is CapabilityCheck.Lost) {
            // 在途「未发返回 CAPABILITY_LOST」（B1 乐观并发控制）
            Observation.failure(action.receiptId, ReasonCode.CAPABILITY_LOST, errorKind = "CAPABILITY_LOST", capEvents = listOf(occ.reason))
        } else {
            val started = now()
            val result = ports.dispatcher.dispatch(
                ActionBatch(batch.batchId, assembly.assemblyId, listOf(action), emptyList()),
                snapshotNow,
            )
            dispatched += 1
            if (control.isCancelled()) actionsAfterCancel += 1
            result.firstOrNull() ?: Observation.failure(action.receiptId, ReasonCode.ENV_ANOMALY, durationMs = now() - started, errorKind = "NO_RECEIPT")
        }
        observations += receipt
        lastObservations = observations.toList()
        if (receipt.ok) {
            if (receipts.commit(receipt.receiptId)) sideEffectsCommitted += 1
            // A2-16：one_shot 授权在动作执行后消费；下一次同类写操作必须重新取得同意
            action.consentId?.let { consent.consume(it) }
        } else {
            hooks.fire(HookContext(KernelHook.ON_FAILURE, stepIndex, assembly, listOf(action), receipt, currentBelief))
        }
        hooks.fire(HookContext(KernelHook.POST_RESULT, stepIndex, assembly, listOf(action), receipt, currentBelief))
        emit(KernelEvent.ObservationReceived(receipt, stepIndex))
        trace(TraceKind.observation, Phase.OBSERVE) {
            copy(
                idempotencyKey = receipt.receiptId,
                observation = com.arox.agent.core.mcode.contract.TraceObservation(receipt.ok, receipt.exitCode, receipt.stderrExcerpt, receipt.durationMs),
                reasonCode = receipt.finalReasonCode.name,
            )
        }
        replayEvent("observation") { it.copy(recordedAt = java.time.Instant.ofEpochMilli(now()).toString()) }
        context = curator.recordObservation(context, receipt.receiptId)
    }
    val duration = now() - startedAt
    if (journalEntry != null) {
        checkNotNull(ports.journal).commit(
            journalEntry,
            observationRef = observations.lastOrNull()?.outputRef ?: observations.lastOrNull()?.let { "journal://$runId/step-$stepIndex" },
            wallMs = duration,
            receiptIds = observations.map { it.receiptId },
            reflectionUsed = if (budget.reflectionUsed) 1 else 0,
        )
    }
    return Emitted(cancelled = false, dispatched = dispatched, durationMs = duration)
}

// ── VERDICT ───────────────────────────────────────────────────────────────────

internal suspend fun RunSession.judgeAndVerify(emit: suspend (KernelEvent) -> Unit): TerminalVerdict {
    val currentBelief = belief ?: return incomplete(ReasonCode.ENV_ANOMALY)
    val lastObservation = lastObservations.lastOrNull()
    val lastAction = actions.lastOrNull()
    val outcomes = ports.registry.forSet(spec.validatorSet).map { v ->
        v.verify(ValidatorInput(currentBelief, spec, lastObservation, lastAction?.let { assembly.descriptor(it.tool) }))
    }
    // 一级：内核自评（只凭断言，不跑验证器）——永远不能以 SUCCESS 存活
    val requiredPass = spec.requiredAssertions().all { it.evaluate(currentBelief.assertionValue(it.key)) }
    val kernelSelf = TerminalVerdict(
        verdict = if (requiredPass) Verdict.SUCCESS else Verdict.INCOMPLETE,
        level = VerdictLevel.KERNEL_SELF,
        specId = spec.specId,
        stateBeliefId = currentBelief.stateBeliefId,
        assertionResults = spec.stateAssertions.map { com.arox.agent.core.mcode.verdict.AssertionResult(it.key, currentBelief.assertionValue(it.key), it.verifier, it.evaluate(currentBelief.assertionValue(it.key))) },
        navigationVerdict = delta?.navigationVerdict,
        reasonCode = if (requiredPass) ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED else ReasonCode.VALIDATOR_FAILED,
        traceRange = listOf(stepIndex, stepIndex),
    )
    // 二级：命名验证器 + judge 顺序
    val judged = judge.judge(
        currentBelief, spec, outcomes, delta?.navigationVerdict, budgetExhausted(),
        Grounder.ambiguousKeys(currentBelief, spec), consentDenied, outsideAllowlist, stepIndex,
    )
    val preVerdict = hooks.fire(
        HookContext(KernelHook.PRE_VERDICT, stepIndex, assembly, belief = currentBelief, validatorsRan = outcomes.map { it.verifier }, validatorSetRequired = spec.validatorSet),
    )
    val verified = if (preVerdict is HookDecision.Block) {
        judged.copy(verdict = Verdict.INCOMPLETE, reasonCode = ReasonCode.VALIDATOR_FAILED, validatorResults = judged.validatorResults + ValidatorOutcome(preVerdict.causeCode, false, preVerdict.detail))
    } else {
        judged
    }
    // 三级：只有验证器级 SUCCESS 才交给 GoalVerifier 复核；冲突以验证器为准
    lastValidatorOutcomes = outcomes
    val final = if (verified.verdict == Verdict.SUCCESS) {
        val goal = ports.goalVerifier?.verify(spec, currentBelief, "trace://$runId")
        judge.adjudicate(kernelSelf, outcomes, goal)
    } else {
        verified
    }
    trace(TraceKind.phase, Phase.VERDICT) {
        copy(
            stateBeliefId = currentBelief.stateBeliefId,
            reasonCode = final.reasonCode.name,
            intentConsistencyHint = null,
            meter = meter.copy(tokens = null, tools = lastObservations.size, wallMs = lastObservations.sumOf { it.durationMs }),
            budgetUsage = budget.usage(),
        )
    }
    return final
}

// ── REFLECT + REPAIR ──────────────────────────────────────────────────────────

/** 有界反思（ADR-41）：整个 run 至多一次，归因由确定性规则从回执生成，不调用模型。 */
internal suspend fun RunSession.reflectIfNeeded(emit: suspend (KernelEvent) -> Unit) {
    if (!budget.reflectionAvailable()) return
    val last = lastObservations.lastOrNull()
    val drift = delta?.driftSignal
    val cause = when {
        last != null && !last.ok && ReflectionNote.TRIGGERS_ALLOWING_REFLECTION.contains(last.errorKind ?: last.finalReasonCode.name) -> last.errorKind ?: last.finalReasonCode.name
        drift == com.arox.agent.core.mcode.grounding.DriftSignal.BELIEF_INCONSISTENT -> CauseCode.BELIEF_INCONSISTENT.name
        drift == com.arox.agent.core.mcode.grounding.DriftSignal.GOAL_DRIFT -> CauseCode.GOAL_DRIFT.name
        else -> return
    }
    val note = ReflectionNote(
        noteId = settings.ids.newId("note"),
        trigger = if (last?.ok == false) "OBSERVATION_MISMATCH" else drift!!.name,
        causeCode = cause,
        evidenceRefs = last?.let { listOf(it.receiptId) }.orEmpty(),
        statement = ReflectionNote.statementFor(cause, last?.errorSignature, constants.reflectionMaxChars),
        maxChars = constants.reflectionMaxChars,
        appliedTo = "next",
    )
    context = context.copy(planNotes = curator.applyNoteDelta(context.planNotes, PlanNote(note.noteId, note.statement, source = "reflection")))
    budget.markReflectionUsed()
    emit(KernelEvent.Grounded(belief ?: return, delta ?: return))
    trace(TraceKind.phase, Phase.REFLECT) { copy(reasonCode = cause, reflectionUsed = 1) }
}

internal suspend fun RunSession.recordRepair(emit: suspend (KernelEvent) -> Unit): TerminalVerdict? {
    val failed = lastObservations.filter { !it.ok }
    if (failed.isEmpty()) {
        repair.resetOnProgress()
        return null
    }
    val last = failed.last()
    val signature = ErrorSignature.normalize(last.errorKind, last.stderrExcerpt ?: last.errorSignature)
    val failing = ErrorSignature.failingSet(last.validatorResults)
    val outcome = repair.record(signature, failing)
    trace(TraceKind.phase, Phase.OBSERVE) { copy(reasonCode = "REPAIR:${outcome.escalation}") }
    if (outcome.exhausted != null) {
        // 退出并问用户：三段摘要（发生了什么 / 做到哪 / 你能怎么办）由产品层按模板渲染，不额外调模型
        trace(TraceKind.phase, Phase.REFLECT) { copy(reasonCode = "REPAIR_BUDGET_EXHAUSTED:" + outcome.exhausted.name) }
        return incomplete(ReasonCode.VALIDATOR_FAILED)
    }
    return null
}
