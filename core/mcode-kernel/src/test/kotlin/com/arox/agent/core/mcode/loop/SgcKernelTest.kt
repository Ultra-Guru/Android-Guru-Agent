package com.arox.agent.core.mcode.loop

import com.arox.agent.core.mcode.RkJson
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.CapabilitySnapshot
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.assembly.ConsentPolicy
import com.arox.agent.core.mcode.assembly.DescriptorOrigin
import com.arox.agent.core.mcode.assembly.DescriptorRisk
import com.arox.agent.core.mcode.assembly.ToolDescriptor
import com.arox.agent.core.mcode.context.ActionTemplate
import com.arox.agent.core.mcode.context.DependencyDeclaration
import com.arox.agent.core.mcode.context.ExecutableProcedure
import com.arox.agent.core.mcode.context.PayloadType
import com.arox.agent.core.mcode.context.ProcedureBindings
import com.arox.agent.core.mcode.context.ProcedureLibrary
import com.arox.agent.core.mcode.contract.ActionBatch
import com.arox.agent.core.mcode.contract.AuthoritativeSources
import com.arox.agent.core.mcode.contract.ModelCallRecord
import com.arox.agent.core.mcode.contract.ModelRequest
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.contract.Purpose
import com.arox.agent.core.mcode.contract.ResumeBundle
import com.arox.agent.core.mcode.contract.RunLifecycleState
import com.arox.agent.core.mcode.contract.RunUsage
import com.arox.agent.core.mcode.contract.TraceKind
import com.arox.agent.core.mcode.contract.ValidatorResult
import com.arox.agent.core.mcode.grounding.InitialGroundSnapshot
import com.arox.agent.core.mcode.hooks.KernelHooks
import com.arox.agent.core.mcode.journal.ExecutorIdentity
import com.arox.agent.core.mcode.journal.InMemoryJournalStore
import com.arox.agent.core.mcode.journal.ReplayCheck
import com.arox.agent.core.mcode.journal.ReplayToolRecord
import com.arox.agent.core.mcode.journal.ReplayTraceEvent
import com.arox.agent.core.mcode.journal.TaskJournal
import com.arox.agent.core.mcode.verdict.AssertionOp
import com.arox.agent.core.mcode.verdict.CapabilityLayer
import com.arox.agent.core.mcode.verdict.NamedValidator
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.mcode.verdict.RunBudgetSpec
import com.arox.agent.core.mcode.verdict.StateAssertion
import com.arox.agent.core.mcode.verdict.TerminalSpec
import com.arox.agent.core.mcode.verdict.Verdict
import com.arox.agent.core.mcode.verdict.VerdictJudge
import com.arox.agent.core.mcode.verdict.VerdictLevel
import com.arox.agent.core.mcode.verdict.ValidatorInput
import com.arox.agent.core.mcode.verdict.ValidatorOutcome
import com.arox.agent.core.mcode.verdict.ValidatorRegistry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SGC-Loop 内核协议 v2 的契约测试（卷02 A2-14 顺序、Spec 2.2 A1 闭合、Q-03 / Q-05 / Q-07 / Q-11 / N-06 / N-09）。
 * 全部手写 fake：网关按脚本吐 SSE 片段，派发器按脚本回执；假钟；只用 runTest 与注入时钟。
 */
class SgcKernelTest {

    private val readTool = ToolDescriptor(
        id = "mcode.local.device.read",
        namespace = "mcode.local.device",
        source = DescriptorOrigin.builtin("read", "1.0.0"),
        capability = "DEVICE_READ",
        inputSchema = buildJsonObject { put("type", "object"); put("properties", buildJsonObject { }); put("additionalProperties", false) },
        definitionHash = "sha256:read",
        requiredCapabilities = emptyList(),
        risk = DescriptorRisk.read,
        consent = ConsentPolicy.never,
    )
    private val toggleTool = ToolDescriptor(
        id = "mcode.local.device.toggle",
        namespace = "mcode.local.device",
        source = DescriptorOrigin.builtin("toggle", "1.0.0"),
        capability = "DEVICE_WRITE",
        inputSchema = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { put("value", buildJsonObject { put("type", "boolean") }) })
            put("required", JsonArray(listOf(JsonPrimitive("value"))))
            put("additionalProperties", false)
        },
        definitionHash = "sha256:toggle",
        requiredCapabilities = listOf("a11y.enabled"),
        risk = DescriptorRisk.write,
        consent = ConsentPolicy.per_call,
        verify = listOf("validate.page_state"),
    )
    private val executor = ExecutorIdentity(versionCode = 42, sha256 = "sha256:" + "a".repeat(64), slotGeneration = 42, protocolVersion = 3, capabilitySnapshotVersion = 17)

    private fun assembly(selected: List<String> = listOf(readTool.id, toggleTool.id), epoch: Int = 17) = AssemblyPlan(
        assemblyId = "asm-9",
        selected = selected,
        capabilitySnapshotVersion = 17,
        channel = Channel.sideload,
        slotGeneration = 42,
        protocolVersion = 3,
        planEpoch = epoch,
        descriptors = listOf(readTool, toggleTool).associateBy { it.id },
    )

    private fun snapshot(runId: String, capturedAt: Long, ttl: Long = 1500) = InitialGroundSnapshot(
        snapshotId = "gs-1", runId = runId, capturedAt = capturedAt, ttlMs = ttl,
        foregroundPackage = "com.example", assemblyRef = "asm-9", uiTreeHash = "sha256:tree",
    )

    private fun spec(
        assertions: List<StateAssertion> = listOf(StateAssertion("last.ok", AssertionOp.eq, JsonPrimitive(true))),
        validators: List<String> = emptyList(),
        maxSteps: Int = 4,
    ) = TerminalSpec(
        specId = "ts-1",
        taskFamily = "device.read",
        stateAssertions = assertions,
        validatorSet = validators,
        navigationGate = null,
        budget = RunBudgetSpec(maxSteps, 8, 64, 600_000),
    )

    private class FakeGateway(private val respond: (ModelRequest, Int) -> List<JsonObject>) : ModelGateway {
        override val provider = "fake"
        val requests = mutableListOf<ModelRequest>()
        override fun stream(request: ModelRequest): Flow<JsonObject> = flow {
            requests += request
            respond(request, requests.size).forEach { emit(it) }
        }
    }

    private class FakeDispatcher(private val receipt: (ActionBatch, CapabilitySnapshot) -> List<Observation>) : ToolDispatcher {
        var calls = 0
        override suspend fun dispatch(batch: ActionBatch, snapshot: CapabilitySnapshot): List<Observation> {
            calls += 1
            return receipt(batch, snapshot)
        }
    }

    private class FakeRefresher(private val fallback: AssemblyPlan) : AssemblyRefresher {
        var calls = 0
        override suspend fun refresh(current: AssemblyPlan?, hint: RefreshHint): AssemblyPlan {
            calls += 1
            return current ?: fallback
        }
    }

    private class FakeGrounding(private val factory: (String) -> InitialGroundSnapshot?) : GroundingPort {
        var calls = 0
        override suspend fun captureSnapshot(runId: String, assembly: AssemblyPlan): InitialGroundSnapshot? {
            calls += 1
            return factory(runId)
        }
    }

    private class SeqIds : KernelIds {
        private var n = 0
        override fun newId(prefix: String): String = "$prefix-${++n}"
    }

    private fun settings(clock: () -> Long, policy: ClarificationPolicy = ClarificationPolicy.INTERACTIVE, fastPath: Boolean = true) = KernelSettings(
        clock = clock,
        ids = SeqIds(),
        executor = executor,
        clarificationPolicy = policy,
        clarificationTimeoutMs = 60_000,
        fastPathEnabled = fastPath,
    )

    private fun planDeltaJson(request: ModelRequest, actions: List<JsonObject>, consent: Boolean = false): JsonObject = buildJsonObject {
        put("plan_delta_id", "pd-${request.callId}")
        put("run_id", request.runId)
        put("step", request.step)
        put("plan_epoch", 17)
        put("assembly_id", "asm-9")
        put("ground_snapshot_ref", "gs-1")
        put("intent", "read device state")
        put("target", null as String?)
        put("subgoals", JsonArray(emptyList()))
        put("candidate_actions", JsonArray(actions))
        put("incremental_note", null as String?)
        put("procedure_ref", null as String?)
        put("consent_required", consent)
    }

    /** OpenAI 兼容档的一片 tool_call：name 以 plan_delta 结尾，arguments 为 PlanDelta 的 JSON 字符串。 */
    private fun toolCallChunk(index: Int, id: String, name: String, arguments: String, finish: String? = null): JsonObject = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("delta", buildJsonObject {
                    put("tool_calls", buildJsonArray {
                        add(buildJsonObject {
                            put("index", index)
                            put("id", id)
                            put("function", buildJsonObject { put("name", name); put("arguments", arguments) })
                        })
                    })
                })
                if (finish != null) put("finish_reason", finish) else put("finish_reason", null as String?)
            })
        })
    }

    private fun finishChunk(reason: String = "tool_calls"): JsonObject =
        buildJsonObject { put("choices", buildJsonArray { add(buildJsonObject { put("delta", buildJsonObject { }); put("finish_reason", reason) }) }) }

    private fun readAction(): JsonObject = buildJsonObject {
        put("tool_id", readTool.id)
        put("args", buildJsonObject { })
        put("consent_required", false)
    }

    private fun toggleAction(): JsonObject = buildJsonObject {
        put("tool_id", toggleTool.id)
        put("args", buildJsonObject { put("value", false) })
        put("consent_required", true)
    }

    private fun deltaChunks(request: ModelRequest, actions: List<JsonObject>, consent: Boolean = false): List<JsonObject> = listOf(
        toolCallChunk(0, "call_A", "submit_plan_delta", RkJson.encode(planDeltaJson(request, actions, consent))),
        finishChunk(),
    )

    private fun successReceipt(batch: ActionBatch): Observation =
        Observation.success(batch.actions.first().receiptId, durationMs = 10, validators = listOf(ValidatorResult("validate.page_state", true)))

    private suspend fun collectRun(
        kernel: SgcKernel,
        request: KernelRequest,
        control: KernelControl,
        onEvent: suspend (KernelEvent) -> Unit = {},
    ): Pair<List<KernelEvent>, KernelRunResult> {
        val events = mutableListOf<KernelEvent>()
        var result: KernelRunResult? = null
        kernel.run(request, control).collect { e ->
            events += e
            onEvent(e)
            if (e is KernelEvent.Completed) result = e.result
        }
        return events to checkNotNull(result)
    }

    // ── 1. 快乐路径：动作先发出再派发；trace 带 G1 前驱；验证器级 SUCCESS ─────────

    @Test
    fun `happy path emits actions before observation and finishes with validator level success`() = runTest {
        val clock = arrayOf(1000L)
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(readAction())) }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(successReceipt(batch)) }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 1000) })
        val kernel = SgcKernel(ports, settings({ clock[0] }))
        val (events, result) = collectRun(kernel, KernelRequest(UserQuery("read"), assembly(), spec()), KernelControl())

        assertEquals(Verdict.SUCCESS, result.terminalVerdict.verdict)
        assertEquals(VerdictLevel.NAMED_VALIDATORS, result.terminalVerdict.level)
        assertEquals(ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED, result.terminalVerdict.reasonCode)
        assertEquals(1, result.actions.size)
        assertEquals(1, result.modelCalls)
        assertEquals(1, dispatcher.calls)
        val emittedAt = events.indexOfFirst { it is KernelEvent.ActionsEmitted }
        val observedAt = events.indexOfFirst { it is KernelEvent.ObservationReceived }
        assertTrue("ActionsEmitted must precede ObservationReceived (streaming protocol)", emittedAt in 0 until observedAt)
        val toolCalls = result.trace.filter { it.kind == TraceKind.tool_call }
        assertEquals(1, toolCalls.size)
        assertNotNull("every action trace has state_belief_id (G1)", toolCalls[0].stateBeliefId)
        assertNotNull("every action trace has alignment_check_id (G1)", toolCalls[0].alignmentCheckId)
        assertEquals(1, result.sideEffectsCommitted)
        assertEquals(RunLifecycleState.COMPLETED, result.lifecycle)
        assertEquals(1, result.terminalVerdict.traceRange[1])
    }

    // ── 2. 三级终态：验证器失败则 GoalVerifier 也不能判 SUCCESS ────────────────────

    @Test
    fun `validator failure blocks success even when the goal verifier agrees`() = runTest {
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(toggleAction()), consent = true) }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(Observation.success(batch.actions.first().receiptId, 5)) }
        val failing = object : NamedValidator {
            override val name = "validate.page_state"
            override val layer = CapabilityLayer.L1
            override suspend fun verify(input: ValidatorInput): ValidatorOutcome = ValidatorOutcome(name, false, "page mismatch")
        }
        val ports = KernelPorts(
            gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) },
            registry = ValidatorRegistry(listOf(failing)),
            goalVerifier = { _, _, _ -> VerdictJudge.GoalVerifierOutcome(achieved = true, reason = "model says done") },
        )
        val kernel = SgcKernel(ports, settings({ 0L }), hooks = KernelHooks())
        val control = KernelControl()
        val (events, result) = collectRun(kernel, KernelRequest(UserQuery("toggle"), assembly(), spec(validators = listOf("validate.page_state"))), control) { e ->
            if (e is KernelEvent.ClarificationRequested) control.submitClarification(ClarificationAnswer(e.requestId, option = "allow_once"))
        }
        assertTrue("a failing named validator must keep the run away from SUCCESS", result.terminalVerdict.verdict != Verdict.SUCCESS)
        assertTrue(result.terminalVerdict.validatorResults.any { !it.passed })
        assertTrue(events.any { it is KernelEvent.VerdictReady })
    }

    // ── 3. 取消：CANCEL 后至多再跑 1 个原子动作，未派发计数为剩余数（N-09 / Q-05）─────────

    @Test
    fun `cancel stops after at most one more atomic action`() = runTest {
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(readAction(), readAction())) }
        val control = KernelControl()
        val dispatcher = FakeDispatcher { batch, _ ->
            control.cancel("USER_CANCELLED")
            listOf(successReceipt(batch))
        }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) })
        val kernel = SgcKernel(ports, settings({ 0L }))
        val (events, result) = collectRun(kernel, KernelRequest(UserQuery("read twice"), assembly(), spec()), control)

        assertEquals(RunLifecycleState.CANCELLED, result.lifecycle)
        assertEquals(1, dispatcher.calls)
        assertEquals(1, result.undispatchedActions)
        val cancelled = events.filterIsInstance<KernelEvent.Cancelled>().single()
        assertEquals(1, cancelled.actionsAfterCancel)
        assertEquals(1, cancelled.undispatched)
    }

    // ── 4. 同意只有一本账：同一写操作只弹一次（N-06 / Q-11）────────────────────────

    @Test
    fun `interactive consent prompts exactly once per write and threads the consent id`() = runTest {
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(toggleAction()), consent = true) }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(successReceipt(batch)) }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) })
        val kernel = SgcKernel(ports, settings({ 0L }))
        val control = KernelControl()
        var prompts = 0
        val (events, result) = collectRun(kernel, KernelRequest(UserQuery("toggle"), assembly(), spec()), control) { e ->
            if (e is KernelEvent.ClarificationRequested) {
                prompts += 1
                control.submitClarification(ClarificationAnswer(e.requestId, option = "allow_once"))
            }
        }
        assertEquals(1, prompts)
        assertEquals(Verdict.SUCCESS, result.terminalVerdict.verdict)
        val toolTrace = result.trace.first { it.kind == TraceKind.tool_call }
        assertNotNull("action trace carries consent_id", toolTrace.consentId)
        assertTrue(events.any { it is KernelEvent.ClarificationAnswered })
    }

    // ── 5. 续跑：旧检查点必须用户确认（STALE_CHECKPOINT_AWAITING_USER）──────────────

    @Test
    fun `stale checkpoint under TERMINAL policy ends INCOMPLETE without silent resume`() = runTest {
        val journal = TaskJournal(InMemoryJournalStore(), { 0L })
        journal.beginStep("run-old", 1, executor.copy(versionCode = 41, sha256 = "sha256:" + "b".repeat(64)), null, "sha256:d")
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(readAction())) }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(successReceipt(batch)) }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) }, journal = journal)
        val kernel = SgcKernel(ports, settings({ 0L }, policy = ClarificationPolicy.TERMINAL))
        val resume = ResumeBundle(
            resumeId = "rb-1", runId = "run-old", checkpointSeq = 1,
            authoritativeSources = AuthoritativeSources("TaskJournal@chk-1", "trace://run-old", "sha256:x"),
            assemblyVersion = "asm-9@17", planEpoch = 17, reflectionUsed = 0, receiptIdsCommitted = emptyList(),
        )
        val (events, result) = collectRun(kernel, KernelRequest(UserQuery("read"), assembly(), spec(), resume = resume), KernelControl())
        assertEquals(Verdict.INCOMPLETE, result.terminalVerdict.verdict)
        assertEquals(ReasonCode.STALE_CHECKPOINT_AWAITING_USER, result.terminalVerdict.reasonCode)
        assertEquals(0, dispatcher.calls)
        assertFalse(events.any { it is KernelEvent.ActionsEmitted })
    }

    @Test
    fun `stale checkpoint under INTERACTIVE policy proceeds only when the user continues`() = runTest {
        val journal = TaskJournal(InMemoryJournalStore(), { 0L })
        journal.beginStep("run-old", 1, executor.copy(slotGeneration = 41), null, "sha256:d")
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(readAction())) }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(successReceipt(batch)) }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) }, journal = journal)
        val kernel = SgcKernel(ports, settings({ 0L }))
        val resume = ResumeBundle("rb-1", "run-old", 1, AuthoritativeSources("j", "t", "sha256:x"), "asm-9@17", 17, reflectionUsed = 0)
        val control = KernelControl()
        val (_, result) = collectRun(kernel, KernelRequest(UserQuery("read"), assembly(), spec(), resume = resume), control) { e ->
            if (e is KernelEvent.ClarificationRequested) control.submitClarification(ClarificationAnswer(e.requestId, option = "continue"))
        }
        assertEquals(Verdict.SUCCESS, result.terminalVerdict.verdict)
        assertEquals(1, dispatcher.calls)
    }

    // ── 6. 接地真源：取不到快照即 GROUND_STALE，不伪造状态（Q-03）───────────────────

    @Test
    fun `missing ground snapshot ends INCOMPLETE without dispatching`() = runTest {
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(readAction())) }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(successReceipt(batch)) }
        val grounding = FakeGrounding { null }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), grounding)
        val kernel = SgcKernel(ports, settings({ 0L }))
        val (_, result) = collectRun(kernel, KernelRequest(UserQuery("read"), assembly(), spec()), KernelControl())
        assertEquals(Verdict.INCOMPLETE, result.terminalVerdict.verdict)
        assertEquals(ReasonCode.ENV_ANOMALY, result.terminalVerdict.reasonCode)
        assertEquals(2, grounding.calls)
        assertEquals(0, gateway.requests.size)
    }

    // ── 7. 预算：步数耗尽 → INCOMPLETE / BUDGET_EXHAUSTED（RunBudget 四类计数）──────────

    @Test
    fun `step budget exhaustion ends INCOMPLETE with BUDGET_EXHAUSTED`() = runTest {
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(readAction())) }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(successReceipt(batch)) }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) })
        val kernel = SgcKernel(ports, settings({ 0L }))
        val neverSatisfied = spec(assertions = listOf(StateAssertion("done", AssertionOp.eq, JsonPrimitive(true))), maxSteps = 1)
        val (_, result) = collectRun(kernel, KernelRequest(UserQuery("read"), assembly(), neverSatisfied), KernelControl())
        assertEquals(Verdict.INCOMPLETE, result.terminalVerdict.verdict)
        assertEquals(ReasonCode.BUDGET_EXHAUSTED, result.terminalVerdict.reasonCode)
        assertEquals(1, result.budgetUsage.steps)
        assertTrue(result.budgetUsage.providerCalls in 1..2)
    }

    // ── 8. 流式截断：有界重采样一次（purpose=REPAIR），再失败进降级阶梯 ──────────────

    @Test
    fun `truncated stream triggers exactly one bounded resample recorded as REPAIR`() = runTest {
        val gateway = FakeGateway { req, n ->
            if (n == 1) listOf(toolCallChunk(0, "call_A", "submit_plan_delta", "{\"plan_delta_id\":\"pd-tru")) else deltaChunks(req, listOf(readAction()))
        }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(successReceipt(batch)) }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) })
        val kernel = SgcKernel(ports, settings({ 0L }))
        val (events, result) = collectRun(kernel, KernelRequest(UserQuery("read"), assembly(), spec()), KernelControl())
        val rejected = events.filterIsInstance<KernelEvent.PlanRejected>()
        assertEquals(1, rejected.size)
        assertFalse(rejected[0].resampled)
        val calls = events.filterIsInstance<KernelEvent.ModelCalled>()
        assertEquals(listOf(Purpose.PRIMARY, Purpose.REPAIR), calls.map { it.record.purpose })
        assertEquals(1, calls[1].record.repairAttempt)
        assertEquals(Verdict.SUCCESS, result.terminalVerdict.verdict)
    }

    // ── 9. 快速路径：展开已验证程序的那一步不调模型；仍经聚合层、仍产 trace ────────────

    @Test
    fun `fast path expands a verified procedure without a model call`() = runTest {
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(readAction())) }
        var stepCount = 0
        val dispatcher = FakeDispatcher { batch, _ ->
            stepCount += 1
            // 第 1 步：回执失败（非反思触发类错误）→ INCOMPLETE 继续；第 2 步：快速路径成功
            if (stepCount == 1) listOf(Observation.failure(batch.actions.first().receiptId, ReasonCode.PRECONDITION_FAILED, 5, errorKind = "APP_ERROR"))
            else listOf(successReceipt(batch))
        }
        val procedure = ExecutableProcedure(
            procedureId = "proc-read@1", version = 1, functionalKey = "device.read", intentKey = "read",
            actionTemplate = listOf(ActionTemplate(readTool.id, buildJsonObject { })),
            verifiedCount = 3, provenance = listOf("run-a", "run-b"),
            dependencyDeclaration = DependencyDeclaration(emptyList(), "mcode.local.device.read@1.0.0", "sha256:read", listOf(Channel.sideload)),
            bindings = ProcedureBindings(17, 42, 3, "2.1", "sha256:read"),
            payloadType = PayloadType.steps,
        )
        val library = ProcedureLibrary().also { assertTrue(it.register(procedure)) }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) }, procedures = library)
        val kernel = SgcKernel(ports, settings({ 0L }))
        val (_, result) = collectRun(kernel, KernelRequest(UserQuery("read"), assembly(), spec(maxSteps = 3)), KernelControl())
        assertEquals(Verdict.SUCCESS, result.terminalVerdict.verdict)
        assertEquals("step 1 reasons fully; step 2 expands the procedure without a model call", 1, gateway.requests.size)
        assertEquals(2, dispatcher.calls)
        assertTrue("fast path still produces trace with procedure_id", result.trace.any { it.procedureId != null })
        assertTrue("fast path still passes through the aggregator (action carries assembly_id)", result.actions.all { it.assemblyId == "asm-9" })
    }

    // ── 10. 重放：内核产出的 trace + 记录满足六不变量（Q-07）─────────────────────────

    @Test
    fun `produced trace and records satisfy the replay invariants without re-asking the model`() = runTest {
        val gateway = FakeGateway { req, _ -> deltaChunks(req, listOf(readAction())) }
        val dispatcher = FakeDispatcher { batch, _ -> listOf(successReceipt(batch)) }
        val ports = KernelPorts(gateway, dispatcher, FakeRefresher(assembly()), FakeGrounding { snapshot(it, 0) })
        val kernel = SgcKernel(ports, settings({ 0L }))
        val (_, result) = collectRun(kernel, KernelRequest(UserQuery("read"), assembly(), spec()), KernelControl())
        val trace = result.trace.map { e ->
            ReplayTraceEvent(
                eventId = e.eventId, kind = e.kind.name.lowercase(), step = e.step,
                requestFingerprint = e.requestFingerprint, idempotencyKey = e.idempotencyKey,
                recordedAt = e.recordedAt ?: "", freshObservation = e.freshObservation,
            )
        }
        val records = result.trace.filter { it.kind == TraceKind.model_call }.mapIndexed { i, e ->
            ModelCallRecord(
                recordId = "mcr-$i", callId = "mc-$i", runId = result.runId, step = e.step, purpose = Purpose.PRIMARY,
                provider = "fake", requestFingerprint = checkNotNull(e.requestFingerprint), responseRawRef = "blob://mc-$i",
                thinkingSignaturePresent = false, runUsage = RunUsage.NOT_PROVIDED, latencyMs = 1,
            )
        }
        val tools = result.trace.filter { it.kind == TraceKind.tool_call }.map { ReplayToolRecord(checkNotNull(it.idempotencyKey), it.idempotencyKey!!, true) }
        val bundle = ResumeBundle(
            "rb", result.runId, 1, AuthoritativeSources("journal", "trace", ReplayCheck.canonicalHash(trace)), "asm-9@17", 17,
            reflectionUsed = 0, receiptIdsCommitted = result.actions.map { it.receiptId },
        )
        val report = ReplayCheck.check(bundle, trace, records, tools)
        assertTrue("replay invariants must all pass: " + report.checks.filterNot { it.ok }, report.allPass)
        assertEquals(0, report.counters.newModelCalls)
        assertEquals(0, report.counters.newSideEffects)
    }
}
