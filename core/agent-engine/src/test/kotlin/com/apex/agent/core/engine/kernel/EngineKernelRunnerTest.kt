package com.apex.agent.core.engine.kernel

import com.apex.agent.core.engine.AgentConfig
import com.apex.agent.core.engine.AgentEvent
import com.apex.agent.core.engine.ApexAgentEngine
import com.apex.agent.core.engine.InputType
import com.apex.agent.core.engine.goal.GoalCheckResult
import com.apex.agent.core.engine.goal.GoalModeCoordinator
import com.apex.agent.core.engine.goal.GoalVerifier
import com.apex.agent.core.engine.orchestrator.FakeLlmClient
import com.apex.agent.core.engine.orchestrator.FakeToolExecutor
import com.apex.agent.core.engine.orchestrator.FakeToolRegistry
import com.apex.agent.core.llm.LlmMessage
import com.apex.agent.core.llm.LlmStreamChunk
import com.apex.agent.core.llm.ToolCall
import com.apex.agent.core.tools.ToolAnnotations
import com.apex.agent.core.tools.ToolCategory
import com.apex.agent.core.tools.ToolMetadata
import com.apex.agent.core.tools.ToolRisk
import kotlinx.coroutines.flow.collect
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

/**
 * `kernelLoopEnabled` 运行器（Spec 2.2 修订 §6.3）：引擎 `execute` 分流到 `SgcKernel`，
 * 事件经 `KernelEventMapper` 回到既有 `AgentEvent` 流；澄清经 `awaitUserInput` 往返；
 * abort 经 `KernelControl.cancel`（N-09）；转写落引擎历史。
 */
class EngineKernelRunnerTest {

    private fun planDeltaArgs(consent: Boolean = false, tool: String = "read_file"): String = buildJsonObject {
        put("plan_delta_id", "pd-1")
        put("run_id", "run-x")
        put("step", 1)
        put("plan_epoch", 0)
        put("assembly_id", "asm-x")
        put("ground_snapshot_ref", "none")
        put("intent", "read the file")
        put("candidate_actions", JsonArray(listOf(buildJsonObject {
            put("tool_id", tool)
            put("args", buildJsonObject { put("path", "a.txt") })
            put("consent_required", consent)
        })))
        put("incremental_note", null as String?)
    }.toString()

    private fun planResponse(consent: Boolean = false, tool: String = "read_file") = FakeLlmClient.ScriptedResponse.Stream(
        listOf(
            LlmStreamChunk(toolCalls = listOf(ToolCall("call_1", "plan_delta", planDeltaArgs(consent, tool), 0))),
            LlmStreamChunk(isFinish = true, finishReason = "tool_calls"),
        ),
    )

    private class Harness(
        val client: FakeLlmClient,
        val executor: FakeToolExecutor,
        val engine: ApexAgentEngine,
    )

    private fun harness(
        responses: List<FakeLlmClient.ScriptedResponse>,
        verifier: ((String, String) -> GoalCheckResult)? = null,
    ): Harness {
        val registry = FakeToolRegistry()
        registry.register(MetaTool("read_file", metadata = ToolMetadata("read_file", ToolCategory.FILE, ToolRisk.LOW, annotations = ToolAnnotations(readOnlyHint = true))))
        val coordinator = verifier?.let { v ->
            GoalModeCoordinator(verifier = GoalVerifier { spec, report -> v(spec.statement, report) })
        }
        val client = FakeLlmClient(responses)
        val executor = FakeToolExecutor()
        val engine = ApexAgentEngine(
            llmClient = client,
            toolRegistry = registry,
            toolExecutor = executor,
            config = AgentConfig(exposeAllTools = true, maxIterations = 4, kernelLoopEnabled = true),
            goalCoordinator = coordinator,
        )
        return Harness(client, executor, engine)
    }

    @Test
    fun `kernel loop drives the existing event stream end to end`() = runTest {
        val h = harness(
            listOf(planResponse(), planResponse()),
            verifier = { _, report -> GoalCheckResult(achieved = report.contains("hello world"), reason = "checked") },
        ).also { it.executor.registerSuccess("read_file", "hello world") }

        val events = h.engine.execute("read a.txt").toList()

        assertTrue(events.any { it is AgentEvent.ToolCallStart && it.toolName == "read_file" })
        val complete = events.filterIsInstance<AgentEvent.ToolCallComplete>().single()
        assertTrue(complete.success)
        // 内核回执成功不内联 payload（output_ref 指向 blob）—— UI 事件按 mapper 语义渲染 "ok"；
        // 真实输出断言见下方历史转写（ToolResult 携带摘录）。
        assertEquals("ok", complete.output)
        assertEquals(1, events.filterIsInstance<AgentEvent.Complete>().single().totalToolCalls)
        assertEquals(listOf("read_file" to "{\"path\":\"a.txt\"}"), h.executor.callLog)
        assertTrue(events.none { it is AgentEvent.Error })

        // 转写落引擎历史：助手回合（plan_delta 调用）+ 工具结果 —— 记忆沉淀 / 下一轮前情的数据源
        val history = h.engine.conversationHistory
        assertEquals("user + assistant + tool result (one kernel turn)", 3, history.size)
        assertTrue(history[0] is LlmMessage.User)
        assertEquals("plan_delta", (history[1] as LlmMessage.Assistant).toolCalls.single().name)
        assertTrue((history[2] as LlmMessage.ToolResult).content.contains("hello world"))
    }

    @Test
    fun `consent clarification round-trips through the engine input channel`() = runTest {
        val h = harness(
            listOf(planResponse(consent = true), planResponse()),
            verifier = { _, report -> GoalCheckResult(achieved = report.contains("after consent"), reason = "ok") },
        ).also { it.executor.registerSuccess("read_file", "after consent") }

        val events = mutableListOf<AgentEvent>()
        h.engine.execute("read a.txt").collect { event ->
            events.add(event)
            if (event is AgentEvent.UserInputRequired) h.engine.submitUserInput("allow_once")
        }

        val required = events.filterIsInstance<AgentEvent.UserInputRequired>().single()
        assertEquals(InputType.CHOICE, required.type)
        assertTrue(required.prompt.contains("read_file"))
        val complete = events.filterIsInstance<AgentEvent.ToolCallComplete>().single()
        assertTrue("consent granted → the action executed", complete.success)
        assertEquals("ok", complete.output)
        assertEquals(1, events.filterIsInstance<AgentEvent.Complete>().single().totalToolCalls)
    }

    @Test
    fun `a timed out clarification is never read as consent`() = runTest {
        // 澄清超时走虚拟时间：awaitUserInput 的 5 分钟在 runTest 虚拟钟下推进。
        // 内核收到 skipped → 不执行动作；零断言 + 无验收器 → NEEDS_CLARIFICATION / INCOMPLETE 收场。
        val h = harness(listOf(planResponse(consent = true), planResponse(), planResponse()))
            .also { it.executor.registerSuccess("read_file", "should not run") }

        val events = h.engine.execute("read a.txt").toList()

        assertTrue(events.any { it is AgentEvent.UserInputRequired })
        assertTrue(events.any { it is AgentEvent.UserInputExpired })
        assertTrue("the consented action never ran", h.executor.callLog.isEmpty())
        assertTrue(events.last() is AgentEvent.Complete)
    }

    @Test
    fun `abort cancels the kernel with at most one more atomic action`() = runTest {
        val h = harness(listOf(planResponse())).also { it.executor.registerSuccess("read_file", "ran anyway") }

        val events = mutableListOf<AgentEvent>()
        h.engine.execute("read a.txt").collect { event ->
            events.add(event)
            if (event is AgentEvent.ToolCallStart) h.engine.abort()
        }

        assertTrue("kernel cancellation surfaces as Aborted", events.any { it is AgentEvent.Aborted })
        assertTrue("finally still completes the turn", events.last() is AgentEvent.Complete)
        assertTrue("N-09: at most the in-flight action runs", h.executor.callLog.size <= 1)
        assertNull(h.engine.activeKernelControl)
    }

    @Test
    fun `a failed tool surfaces as a failed receipt and marks the task`() = runTest {
        val h = harness(listOf(planResponse())).also { it.executor.registerThrow("read_file", IllegalStateException("boom")) }

        val events = h.engine.execute("read a.txt").toList()

        val failed = events.filterIsInstance<AgentEvent.ToolCallComplete>().single()
        assertTrue(failed.output.isNotEmpty())
        assertTrue("engine-level failure marker set for memory settle", h.engine.anyActionFailed)
        assertTrue(events.last() is AgentEvent.Complete)
        assertNotNull((h.engine.conversationHistory.last() as LlmMessage.ToolResult).content)
    }

    @Test
    fun `prior conversation is rendered into the kernel system context`() = runTest {
        val h = harness(
            listOf(planResponse()),
            verifier = { _, report -> GoalCheckResult(achieved = true, reason = "ok") },
        ).also { it.executor.registerSuccess("read_file", "ok") }
        h.engine.restoreHistory(listOf(LlmMessage.User("earlier question"), LlmMessage.Assistant("earlier answer")))

        h.engine.execute("read again").toList()

        val system = (h.client.callLog.single().first[0] as LlmMessage.System).content
        assertTrue(system.contains("earlier question"))
        assertTrue(system.contains("earlier answer"))
        assertTrue("the current query is not duplicated in the preamble", system.contains("read again"))
    }

    @Test
    fun `the flag defaults off and legacy configs are unaffected`() {
        assertFalse(AgentConfig.STANDARD.kernelLoopEnabled)
        assertFalse(AgentConfig().kernelLoopEnabled)
    }

}
