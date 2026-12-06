package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentConfig
import com.arox.agent.core.engine.goal.GoalCheckResult
import com.arox.agent.core.engine.goal.GoalVerifier
import com.arox.agent.core.engine.kernel.KernelHostFixtures.EXECUTOR
import com.arox.agent.core.engine.kernel.KernelHostFixtures.request
import com.arox.agent.core.engine.orchestrator.FakeLlmClient
import com.arox.agent.core.engine.orchestrator.FakeToolExecutor
import com.arox.agent.core.engine.orchestrator.FakeToolRegistry
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.LlmStreamChunk
import com.arox.agent.core.llm.ToolCall
import com.arox.agent.core.mcode.grounding.StateBelief
import com.arox.agent.core.mcode.loop.KernelControl
import com.arox.agent.core.mcode.loop.KernelEvent
import com.arox.agent.core.mcode.loop.SgcKernel
import com.arox.agent.core.mcode.verdict.TerminalSpec
import com.arox.agent.core.mcode.verdict.Verdict
import com.arox.agent.core.tools.ToolAnnotations
import com.arox.agent.core.tools.ToolCategory
import com.arox.agent.core.tools.ToolMetadata
import com.arox.agent.core.tools.ToolRisk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineKernelHostTest {

    private var now = 100L
    private val clock = { now.also { now += 7 } }

    private fun planDeltaArgs(): String = buildJsonObject {
        put("plan_delta_id", "pd-1")
        put("run_id", "run-1")
        put("step", 1)
        put("plan_epoch", 0)
        put("assembly_id", "asm-any")
        put("ground_snapshot_ref", "gs-any")
        put("intent", "read the file the user asked for")
        put("candidate_actions", JsonArray(listOf(buildJsonObject { put("tool_id", "read_file"); put("args", buildJsonObject { put("path", "a.txt") }) })))
        put("incremental_note", null as String?)
    }.toString()

    private fun planResponse(): FakeLlmClient.ScriptedResponse.Stream = FakeLlmClient.ScriptedResponse.Stream(
        listOf(
            LlmStreamChunk(toolCalls = listOf(ToolCall("call_1", "plan_delta", planDeltaArgs(), 0))),
            LlmStreamChunk(isFinish = true, finishReason = "tool_calls"),
        ),
    )

    private fun host(client: FakeLlmClient, executor: FakeToolExecutor, goalVerifier: GoalVerifier? = null): Pair<EngineKernelHost, FakeToolRegistry> {
        val registry = FakeToolRegistry()
        registry.register(MetaTool("read_file", metadata = ToolMetadata("read_file", ToolCategory.FILE, ToolRisk.LOW, annotations = ToolAnnotations(readOnlyHint = true))))
        return EngineKernelHost(
            config = AgentConfig(exposeAllTools = true, maxIterations = 4),
            registry = registry,
            executor = executor,
            runtime = com.arox.agent.core.llm.runtime.SingleClientModelRuntime(client),
            identity = EXECUTOR,
            goalVerifier = goalVerifier,
            clock = clock,
        ) to registry
    }

    @Test
    fun `golden path through the real kernel - plan_delta call, dispatch, goal verifier, success`() = runTest {
        val client = FakeLlmClient(listOf(planResponse(), planResponse()))
        val executor = FakeToolExecutor().also { it.registerSuccess("read_file", "hello from file") }
        val goal = GoalVerifier { _, report -> GoalCheckResult(achieved = report.contains("hello from file"), reason = "checked") }
        val (kernelHost, _) = host(client, executor, goal)
        val bundle = kernelHost.newRun()
        val request = bundle.request("read a.txt", systemContext = "cwd=/tmp")

        val events = SgcKernel(bundle.ports, bundle.settings).run(request, KernelControl()).toList()

        val completed = events.filterIsInstance<KernelEvent.Completed>().single()
        assertEquals(Verdict.SUCCESS, completed.result.terminalVerdict.verdict)
        assertEquals(com.arox.agent.core.mcode.verdict.VerdictLevel.GOAL_VERIFIER, completed.result.terminalVerdict.level)
        assertEquals(1, completed.result.sideEffectsCommitted)
        assertEquals(listOf("read_file" to "{\"path\":\"a.txt\"}"), executor.callLog)
        val receipts = events.filterIsInstance<KernelEvent.ObservationReceived>()
        assertEquals(1, receipts.size)
        assertTrue(receipts.single().observation.ok)
        assertEquals("hello from file", bundle.scope.blob.get(receipts.single().observation.outputRef!!)!!.decodeToString())
        assertTrue(events.filterIsInstance<KernelEvent.Grounded>().isNotEmpty())

        val (messages, tools) = client.callLog.first()
        val system = (messages[0] as LlmMessage.System).content
        assertTrue(system.contains("read a.txt"))
        assertTrue(system.contains("cwd=/tmp"))
        assertTrue(system.contains("- plan_epoch: 0"))
        assertTrue(system.contains("telemetry=none"))
        assertEquals("plan_delta", tools.first().name)
        assertTrue("the assembled tool is exposed for its schema", tools.any { it.name == "read_file" })
    }

    @Test
    fun `without a goal verifier the first successful receipt completes the run`() = runTest {
        val client = FakeLlmClient(listOf(planResponse()))
        val executor = FakeToolExecutor().also { it.registerSuccess("read_file", "done") }
        val (kernelHost, _) = host(client, executor)
        val bundle = kernelHost.newRun()
        val events = SgcKernel(bundle.ports, bundle.settings).run(bundle.request("read a.txt"), KernelControl()).toList()
        val completed = events.filterIsInstance<KernelEvent.Completed>().single()
        assertEquals(Verdict.SUCCESS, completed.result.terminalVerdict.verdict)
        assertNull(bundle.goalVerifier)
    }

    @Test
    fun `a failing tool is reported back and the goal verifier refuses to declare success`() = runTest {
        val client = FakeLlmClient(listOf(planResponse(), planResponse(), planResponse()))
        val executor = FakeToolExecutor().also { it.registerError("read_file", "Error: not found: a.txt") }
        val goal = GoalVerifier { _, report -> GoalCheckResult(achieved = false, reason = "work unfinished") }
        val (kernelHost, _) = host(client, executor, goal)
        val bundle = kernelHost.newRun()

        val events = SgcKernel(bundle.ports, bundle.settings).run(bundle.request("read a.txt"), KernelControl()).toList()

        val receipt = events.filterIsInstance<KernelEvent.ObservationReceived>().first()
        assertFalse(receipt.observation.ok)
        assertEquals(com.arox.agent.core.mcode.verdict.ReasonCode.PRECONDITION_FAILED, receipt.observation.finalReasonCode)
        assertEquals("NOT_FOUND", receipt.observation.errorKind)
        val completed = events.filterIsInstance<KernelEvent.Completed>().single()
        assertFalse(completed.result.terminalVerdict.verdict == Verdict.SUCCESS)
        assertTrue("the model saw the failure as the tool result of its plan call", client.callLog.size >= 2)
        val second = client.callLog[1].first
        assertTrue(second.any { it is LlmMessage.ToolResult && it.content.contains("FAILED | reason=NOT_FOUND") })
    }

    @Test
    fun `request builds the budget from the config and refuses blank queries`() = runTest {
        val (kernelHost, _) = host(FakeLlmClient(listOf(planResponse())), FakeToolExecutor())
        val bundle = kernelHost.newRun()
        val request = bundle.request("hello", taskFamily = "coding")
        assertEquals(4, request.terminalSpec.budget.maxSteps)
        assertEquals("coding", request.terminalSpec.taskFamily)
        assertEquals("coding", request.query.taskFamily)
        assertTrue(request.terminalSpec.stateAssertions.isEmpty())
        assertNotNull(request.assembly.assemblyId)
        assertEquals(request.assembly, bundle.scope.assembly)
        assertTrue(runCatching { bundle.request("  ") }.isFailure)
        assertEquals("hello", bundle.scope.query)

        val unlimited = EngineTerminalSpec.forRun("s", "t", AgentConfig(maxIterations = 0))
        assertEquals(EngineTerminalSpec.DEFAULT_UNLIMITED_STEPS, unlimited.budget.maxSteps)
    }

    @Test
    fun `goal verifier maps no work to not achieved and verifier failures to undetermined`() = runTest {
        val scope = KernelRunScope().also { it.query = "do it" }
        val spec = EngineTerminalSpec.forRun("s", "t", AgentConfig())
        var calls = 0
        val port = EngineGoalVerifierPort(GoalVerifier { _, _ -> calls += 1; GoalCheckResult(true, "ok") }, scope)

        assertEquals(false, port.verify(spec, belief(), "trace://x")!!.achieved)
        assertEquals(0, calls)

        scope.recordAssistantCall("mc-1", "reading", listOf(com.arox.agent.core.mcode.contract.ToolCall(0, "call_1", "plan_delta", true, buildJsonObject {})))
        scope.recordObservation("rc-1", "read_file", ok = true, exitCode = 0, errorKind = null, excerpt = "contents")
        val outcome = port.verify(spec, belief(), "trace://x")
        assertEquals(true, outcome!!.achieved)
        assertEquals(1, calls)

        val failing = EngineGoalVerifierPort(GoalVerifier { _, _ -> throw IllegalStateException("fast model down") }, scope)
        assertNull(failing.verify(spec, belief(), "trace://x")!!.achieved)
    }

    @Test
    fun `withConfig keeps the shared dependencies and the run scope stays per run`() = runTest {
        val (kernelHost, _) = host(FakeLlmClient(listOf(planResponse())), FakeToolExecutor())
        val first = kernelHost.newRun()
        val second = kernelHost.newRun()
        assertFalse(first.scope === second.scope)
        assertFalse(first.ports.blob === second.ports.blob)
        assertEquals(first.settings.executor, second.settings.executor)
        val updated = kernelHost.withConfig(AgentConfig(maxIterations = 2))
        assertEquals(2, updated.config.maxIterations)
        assertEquals(4, kernelHost.config.maxIterations)
    }

    private fun belief(): StateBelief = StateBelief(
        stateBeliefId = "belief-1",
        runId = "run-1",
        step = 1,
        assemblyId = "asm-t",
        capabilitySnapshotVersion = 1,
        slotGeneration = 0,
        protocolVersion = 1,
        beliefHash = "h",
        createdAt = 0L,
    )
}
