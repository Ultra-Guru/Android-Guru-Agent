package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentEvent
import com.arox.agent.core.engine.InputType
import com.arox.agent.core.engine.RiskLevel
import com.arox.agent.core.engine.ToolCallOrigin
import com.arox.agent.core.mcode.assembly.AssemblyPlan
import com.arox.agent.core.mcode.assembly.Channel
import com.arox.agent.core.mcode.contract.Action
import com.arox.agent.core.mcode.contract.ActionBatch
import com.arox.agent.core.mcode.contract.ModelCallRecord
import com.arox.agent.core.mcode.contract.Observation
import com.arox.agent.core.mcode.contract.PlanDelta
import com.arox.agent.core.mcode.contract.Purpose
import com.arox.agent.core.mcode.contract.RunBudgetUsage
import com.arox.agent.core.mcode.contract.RunUsage
import com.arox.agent.core.mcode.contract.TraceEvent
import com.arox.agent.core.mcode.contract.TraceKind
import com.arox.agent.core.mcode.loop.KernelEvent
import com.arox.agent.core.mcode.loop.KernelRunResult
import com.arox.agent.core.mcode.verdict.ReasonCode
import com.arox.agent.core.mcode.verdict.TerminalVerdict
import com.arox.agent.core.mcode.verdict.Verdict
import com.arox.agent.core.mcode.verdict.VerdictLevel
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** KernelEvent → AgentEvent 桥（ADR-60 / R8）：内核发事件、产品做解释。 */
class KernelEventMapperTest {

    private val mapper = KernelEventMapper()

    private fun action(receipt: String, tool: String = "mcode.local.device.read", namespace: String = "mcode.local.device") = Action(
        tool = tool, args = buildJsonObject { put("k", "v") }, namespace = namespace, receiptId = receipt,
        assemblyId = "asm-9", stateBeliefId = "belief-1", alignmentCheckId = "align-1", capabilitySnapshotVersion = 17, step = 1,
    )

    @Test
    fun `actions then observations map to tool call start and complete with backfilled tool name`() {
        val starts = mapper.map(KernelEvent.ActionsEmitted(ActionBatch("bt-1", "asm-9", listOf(action("rc-1"), action("rc-2", "mcp.github.search", "mcp.github")))))
        assertEquals(2, starts.size)
        val first = starts[0] as AgentEvent.ToolCallStart
        assertEquals("rc-1", first.callId)
        assertEquals("mcode.local.device.read", first.toolName)
        assertEquals(ToolCallOrigin.BUILTIN, first.origin)
        val second = starts[1] as AgentEvent.ToolCallStart
        assertEquals(ToolCallOrigin.MCP, second.origin)
        assertEquals("mcp.github", second.originLabel)

        val completes = mapper.map(KernelEvent.ObservationReceived(Observation.failure("rc-1", ReasonCode.SCHEMA_INVALID, 12, errorKind = "ARG"), 1))
        val complete = completes.single() as AgentEvent.ToolCallComplete
        assertEquals("rc-1", complete.callId)
        assertEquals("mcode.local.device.read", complete.toolName)
        assertEquals("{\"k\":\"v\"}", complete.arguments)
        assertEquals(false, complete.success)
        assertEquals("SCHEMA_INVALID", complete.errorKind)
        assertEquals(12L, complete.durationMs)
    }

    @Test
    fun `plan accepted maps to PlanGenerated with consent aware risk`() {
        val delta = PlanDelta(
            planDeltaId = "pd-1", runId = "run-1", step = 1, planEpoch = 17, assemblyId = "asm-9", groundSnapshotRef = "gs-1",
            intent = "关闭通知", target = "Settings/Notification",
            candidateActions = listOf(com.arox.agent.core.mcode.contract.CandidateAction("mcode.local.device.toggle", buildJsonObject { }, consentRequired = true)),
            consentRequired = true,
        )
        val plan = (mapper.map(KernelEvent.PlanAccepted(delta)).single() as AgentEvent.PlanGenerated).plan
        assertEquals("Settings/Notification", plan.goal)
        assertEquals(RiskLevel.HIGH, plan.riskLevel)
        assertEquals(1, plan.steps.size)
        assertEquals("mcode.local.device.toggle", plan.steps[0].toolName)
        assertEquals(RiskLevel.LOW, KernelEventBridge.toExecutionPlan(delta.copy(candidateActions = emptyList())).riskLevel)
    }

    @Test
    fun `clarification maps to user input required by option count`() {
        val withOptions = mapper.map(KernelEvent.ClarificationRequested("c-1", "允许执行？", listOf("allow_once", "deny"), 0, 2)).single()
        assertEquals(InputType.CHOICE, (withOptions as AgentEvent.UserInputRequired).type)
        val confirm = mapper.map(KernelEvent.ClarificationRequested("c-2", "继续上次任务？", emptyList(), 0, 0)).single()
        assertEquals(InputType.CONFIRMATION, (confirm as AgentEvent.UserInputRequired).type)
    }

    @Test
    fun `terminal events map to complete aborted and error`() {
        val result = KernelRunResult(
            runId = "run-1", actions = emptyList(),
            terminalVerdict = TerminalVerdict(Verdict.SUCCESS, VerdictLevel.NAMED_VALIDATORS, "ts", "belief", reasonCode = ReasonCode.ALL_REQUIRED_ASSERTIONS_PASSED),
            trace = emptyList(), budgetUsage = RunBudgetUsage(steps = 3, providerCalls = 2, contextItems = 10, wallMs = 900),
            lifecycle = com.arox.agent.core.mcode.contract.RunLifecycleState.COMPLETED, modelCalls = 2, sideEffectsCommitted = 1, undispatchedActions = 0,
        )
        val complete = mapper.map(KernelEvent.Completed(result)).single() as AgentEvent.Complete
        assertEquals("SUCCESS / ALL_REQUIRED_ASSERTIONS_PASSED", complete.summary)
        assertEquals(3, complete.totalIterations)
        assertEquals(1, complete.totalToolCalls)
        assertEquals(900L, complete.totalDurationMs)
        assertEquals(AgentEvent.Aborted, mapper.map(KernelEvent.Cancelled("USER_CANCELLED", 2, 1, 0)).single())
        val error = mapper.map(KernelEvent.Failed(IllegalStateException("boom"), 2)).single() as AgentEvent.Error
        assertEquals("boom", error.message)
        assertEquals(false, error.recoverable)
    }

    @Test
    fun `observability only events produce no ui events and usage is passthrough or absent`() {
        assertTrue(mapper.map(KernelEvent.Trace(TraceEvent("evt", "run-1", "ts", 1, kind = TraceKind.phase))).isEmpty())
        assertTrue(mapper.map(KernelEvent.BudgetUpdated(RunBudgetUsage(), 1)).isEmpty())
        assertTrue(mapper.map(KernelEvent.LifecycleChanged(com.arox.agent.core.mcode.contract.RunLifecycleState.ACTIVE, null, 1)).isEmpty())
        val missing = ModelCallRecord("mcr", "mc", "run-1", 1, Purpose.PRIMARY, provider = "fake", requestFingerprint = "sha256:x", responseRawRef = "blob://mc", thinkingSignaturePresent = false, finishReason = null, runUsage = RunUsage.NOT_PROVIDED, latencyMs = 1)
        assertTrue("usage 缺失时不得编造 TokenUpdated", mapper.map(KernelEvent.ModelCalled(missing, 1)).isEmpty())
        val present = missing.copy(runUsage = RunUsage(usageComplete = true, inputTokens = 10, outputTokens = 5, cacheTokens = 3))
        val usage = mapper.map(KernelEvent.ModelCalled(present, 1)).single() as AgentEvent.UsageUpdated
        assertEquals(10, usage.promptTokens)
        assertEquals(5, usage.completionTokens)
        assertEquals(15, usage.totalTokens)
        assertEquals(3, usage.cachedTokens)
    }

    @Test
    fun `assembly refreshed and grounded render structured summaries without tier words`() {
        val descriptor = com.arox.agent.core.mcode.assembly.ToolDescriptor(
            id = "a", namespace = "a", source = com.arox.agent.core.mcode.assembly.DescriptorOrigin.builtin("a", "1"),
            capability = "CAP", inputSchema = buildJsonObject { }, definitionHash = "sha256:a",
        )
        val plan = AssemblyPlan(
            "asm-10", listOf("a", "b"), capabilitySnapshotVersion = 18, channel = Channel.sideload, slotGeneration = 43,
            protocolVersion = 3, planEpoch = 18, descriptors = mapOf("a" to descriptor, "b" to descriptor.copy(id = "b")),
        )
        val text = (mapper.map(KernelEvent.AssemblyRefreshed(plan, "asm-9", 1)).single() as AgentEvent.ThinkingChunk).text
        assertTrue(text.contains("asm-10"))
        assertTrue(text.contains("2 项能力"))
    }
}
