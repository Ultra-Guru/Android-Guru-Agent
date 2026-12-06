package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.kernel.KernelHostFixtures.assembly
import com.arox.agent.core.engine.kernel.KernelHostFixtures.request
import com.arox.agent.core.engine.kernel.KernelHostFixtures.runtime
import com.arox.agent.core.engine.orchestrator.FakeLlmClient
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.LlmStreamChunk
import com.arox.agent.core.llm.ToolCall
import com.arox.agent.core.llm.Usage
import com.arox.agent.core.mcode.contract.Purpose
import com.arox.agent.core.mcode.grounding.InitialGroundSnapshot
import com.arox.agent.core.mcode.stream.AdapterProfile
import com.arox.agent.core.mcode.stream.StreamAccumulator
import com.arox.agent.core.mcode.stream.StreamStatus
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineModelGatewayTest {

    private fun planCallChunks(args: String): List<LlmStreamChunk> = listOf(
        LlmStreamChunk(content = "thinking aloud"),
        LlmStreamChunk(toolCalls = listOf(ToolCall("call_1", "plan_delta", args.substring(0, 10), 0))),
        LlmStreamChunk(toolCalls = listOf(ToolCall("", "", args.substring(10), 0))),
        LlmStreamChunk(reasoningContent = "reason"),
        LlmStreamChunk(usage = Usage(11, 7, 18, 3), isFinish = true, finishReason = "tool_calls"),
    )

    private fun scopeWithTools(): KernelRunScope = KernelRunScope().also {
        it.registerAssembly(assembly("read_file", "write_file"), mapOf("read_file" to "reads a file", "write_file" to "writes a file"))
    }

    @Test
    fun `chunks are re-encoded into the shape the kernel accumulator assembles`() = runTest {
        val args = "{\"plan_delta_id\":\"pd-1\"}"
        val client = FakeLlmClient(listOf(FakeLlmClient.ScriptedResponse.Stream(planCallChunks(args))))
        val scope = scopeWithTools()
        val gateway = EngineModelGateway(com.arox.agent.core.llm.runtime.SingleClientModelRuntime(client), scope)

        val encoded = gateway.stream(request()).toList()

        val accumulator = StreamAccumulator(AdapterProfile.openAiLike())
        encoded.forEach(accumulator::feed)
        accumulator.close(streamEnd = true)
        val result = accumulator.result()
        assertEquals(StreamStatus.PASS, result.status)
        assertEquals(1, result.toolCalls.size)
        assertEquals("plan_delta", result.toolCalls[0].name)
        assertEquals("call_1", result.toolCalls[0].id)
        assertEquals(args, result.toolCalls[0].arguments.toString())
        assertEquals("tool_calls", result.finishReason)
        assertTrue(result.runUsage.usageComplete)
        val thinking = ((encoded[3]["choices"] as JsonArray)[0] as JsonObject).let { it["delta"] as JsonObject }["thinking"]
        assertEquals("reason", thinking.toString().trim('"'))
        val turn = scope.transcript().single()
        assertEquals("thinking aloud", turn.content)
        assertEquals(1, turn.toolCalls.size)
    }

    @Test
    fun `messages carry the query, verbatim reference fields and plan_delta as the first tool`() = runTest {
        val scope = scopeWithTools().also {
            it.query = "list the files"
            it.systemContext = "workspace: /tmp/repo"
            it.registerGround(InitialGroundSnapshot("gs-7", "run-1", 0L, 60_000L, assemblyRef = "asm-t"), "privilege=ROOT; assembled=2 tool(s)")
        }
        val client = FakeLlmClient(listOf(FakeLlmClient.ScriptedResponse.Stream(listOf(LlmStreamChunk(isFinish = true)))))
        EngineModelGateway(com.arox.agent.core.llm.runtime.SingleClientModelRuntime(client), scope).stream(request(groundRef = "gs-7", epoch = 3)).toList()

        val (messages, tools) = client.callLog.single()
        val system = (messages[0] as LlmMessage.System).content
        assertTrue(system.contains("list the files"))
        assertTrue(system.contains("- run_id: run-1"))
        assertTrue(system.contains("- step: 1"))
        assertTrue(system.contains("- plan_epoch: 3"))
        assertTrue(system.contains("- assembly_id: asm-t"))
        assertTrue(system.contains("- ground_snapshot_ref: gs-7"))
        assertTrue(system.contains("privilege=ROOT"))
        assertTrue(system.contains("read_file — reads a file"))
        assertTrue(system.contains("workspace: /tmp/repo"))
        assertEquals(LlmMessage.User("list the files"), messages[1])
        assertEquals(EngineModelGateway.PLAN_DELTA_TOOL_NAME, tools[0].name)
        assertEquals(setOf("read_file", "write_file"), tools.drop(1).map { it.name }.toSet())
        assertTrue(tools[0].parameters.contains("candidate_actions"))
        assertFalse("tool parameters must not carry \$schema", tools[0].parameters.contains("\"\$schema\""))
        assertTrue(tools[1].parameters.contains("\"path\""))
    }

    @Test
    fun `a missing ground snapshot is stated instead of invented`() = runTest {
        val client = FakeLlmClient(listOf(FakeLlmClient.ScriptedResponse.Stream(listOf(LlmStreamChunk(isFinish = true)))))
        EngineModelGateway(com.arox.agent.core.llm.runtime.SingleClientModelRuntime(client), scopeWithTools()).stream(request()).toList()
        val system = (client.callLog.single().first[0] as LlmMessage.System).content
        assertTrue(system.contains("none. Do not assume device state"))
    }

    @Test
    fun `transcript turns come back as the tool result of the plan_delta call`() {
        val scope = KernelRunScope().also { it.query = "read a.txt" }
        scope.recordAssistantCall("mc-1", "", listOf(com.arox.agent.core.mcode.contract.ToolCall(0, "call_9", "plan_delta", true, buildJsonObject { put("intent", "read") })))
        scope.recordObservation("rc-1", "read_file", ok = true, exitCode = 0, errorKind = null, excerpt = "file contents")
        scope.recordAssistantCall("mc-2", "I will write it back.", emptyList())
        val gateway = EngineModelGateway(runtime(), scope)

        val messages = gateway.buildMessages(request(step = 2), null, emptyList())

        assertEquals(5, messages.size)
        val assistant = messages[2] as LlmMessage.Assistant
        assertEquals("call_9", assistant.toolCalls.single().id)
        val result = messages[3] as LlmMessage.ToolResult
        assertEquals("call_9", result.toolCallId)
        assertTrue(result.content.contains("receipt rc-1 | tool read_file | ok"))
        assertTrue(result.content.contains("file contents"))
        assertEquals(LlmMessage.Assistant("I will write it back."), messages[4])

        // 迟到回执挂回最近一个带调用的回合：text-only 回合不会被伪造成 tool result
        scope.recordObservation("rc-late", "write_file", ok = false, exitCode = 1, errorKind = "NONZERO_EXIT", excerpt = "Error: disk full")
        val late = gateway.buildMessages(request(step = 3), null, emptyList())[3] as LlmMessage.ToolResult
        assertTrue(late.content.contains("rc-late"))
        assertTrue(late.content.contains("FAILED | reason=NONZERO_EXIT"))
    }

    @Test
    fun `a plan call without observations says nothing was executed and derives a unique call id`() {
        val scope = KernelRunScope()
        scope.recordAssistantCall("mc-1", "", listOf(com.arox.agent.core.mcode.contract.ToolCall(0, null, "plan_delta", true, buildJsonObject {})))
        val messages = EngineModelGateway(runtime(), scope).buildMessages(request(), null, emptyList())
        val result = messages[3] as LlmMessage.ToolResult
        assertEquals("mc-1-0", result.toolCallId)
        assertTrue(result.content.startsWith("No actions were executed"))
    }

    @Test
    fun `data envelopes are resolved from the blob and rendered as validator feedback`() = runTest {
        val scope = KernelRunScope()
        scope.blob.put("blob://repair-mc-1", "[{\"code\":\"STALE_ASSEMBLY\",\"path\":\"plan_epoch\",\"message\":\"expected 0\"}]".toByteArray())
        val client = FakeLlmClient(listOf(FakeLlmClient.ScriptedResponse.Stream(listOf(LlmStreamChunk(isFinish = true)))))
        EngineModelGateway(com.arox.agent.core.llm.runtime.SingleClientModelRuntime(client), scope).stream(request(envelopes = listOf("blob://repair-mc-1", "blob://missing"))).toList()
        val system = (client.callLog.single().first[0] as LlmMessage.System).content
        assertTrue(system.contains("Validator feedback"))
        assertTrue(system.contains("STALE_ASSEMBLY"))
        assertTrue("unresolvable envelopes keep their reference", system.contains("blob://missing"))
    }

    @Test
    fun `diagnostics-only chunks are dropped and a stream without finish still registers the turn`() = runTest {
        assertNull(EngineModelGateway.encodeChunk(LlmStreamChunk()))
        val scope = scopeWithTools()
        val client = FakeLlmClient(listOf(FakeLlmClient.ScriptedResponse.Stream(listOf(LlmStreamChunk(toolCalls = listOf(ToolCall("", "plan_delta", "{\"intent\":\"x\"}", -1)))))))
        val encoded = EngineModelGateway(com.arox.agent.core.llm.runtime.SingleClientModelRuntime(client), scope).stream(request()).toList()
        assertEquals(1, encoded.size)
        assertTrue(encoded[0].toString().contains("\"index\":0"))
        assertEquals(1, scope.transcript().size)
        assertEquals(1, scope.transcript().single().toolCalls.size)
    }

    @Test
    fun `purpose selects the runtime request context`() {
        assertEquals("kernel_deliberate", EngineModelGateway.defaultContext(request(purpose = Purpose.PRIMARY)).reason)
        assertEquals("kernel_deliberate", EngineModelGateway.defaultContext(request(purpose = Purpose.REPAIR)).reason)
        assertEquals("kernel_summarize", EngineModelGateway.defaultContext(request(purpose = Purpose.SUMMARIZE)).reason)
        assertEquals("kernel_verify_explain", EngineModelGateway.defaultContext(request(purpose = Purpose.VERIFY_EXPLAIN)).reason)
        assertEquals("run-1", EngineModelGateway.defaultContext(request()).taskId)
        assertEquals("1", EngineModelGateway.defaultContext(request()).stepId)
    }

    @Test
    fun `plan delta schema is loadable as a tool definition without provider-only keys`() {
        val schema = PlanDeltaSchema.forToolDefinition()
        assertFalse(schema.containsKey("\$schema"))
        assertFalse(schema.containsKey("\$id"))
        assertTrue(schema.containsKey("\$defs"))
        assertTrue(schema.containsKey("required"))
    }
}
