package com.arox.agent.core.engine

import com.arox.agent.core.engine.orchestrator.FakeLlmClient
import com.arox.agent.core.engine.orchestrator.FakeToolExecutor
import com.arox.agent.core.engine.orchestrator.FakeToolRegistry
import com.arox.agent.core.llm.LlmException
import com.arox.agent.core.llm.LlmStreamChunk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 思考链路契约（2026-12）—— ThinkingStart / ThinkingChunk 之后必须有
 * [AgentEvent.ThinkingComplete]。
 *
 * 旧实现只在「本轮有原生推理且正常走到流尾」时发 Complete；降级提示、
 * GOAL 验收提示、空响应退避提示、流中途异常四条路径都只发 Chunk ——
 * 事件流上的思考段永远没有终态，UI 只能靠「思考阶段显然已过」的信号做
 * 防御性收口，其它消费者（转写 / 桥接 / 遥测）无从得知思考何时结束。
 */
class EngineThinkingCompleteContractTest {

    private val registry = FakeToolRegistry(
        Triple("Read", "Read a file", """{"type":"object","properties":{}}""")
    )

    @Test
    fun `degradation notice chunk is closed by ThinkingComplete before the retry`() = runTest {
        val engine = ApexAgentEngine(
            llmClient = FakeLlmClient(
                responses = listOf(
                    FakeLlmClient.ScriptedResponse.Throw(
                        LlmException.Http(400, """{"error":{"message":"Invalid function name 'Read'"}}""")
                    ),
                    FakeLlmClient.ScriptedResponse.Ok(content = "recovered answer")
                )
            ),
            toolRegistry = registry,
            toolExecutor = FakeToolExecutor(),
            config = AgentConfig(mode = AgentMode.BUILD, thinkingLevel = ThinkingLevel.NONE, maxIterations = 5)
        )

        val events = engine.execute(UserInput.text("跑一下")).toList()
        val noticeIdx = events.indexOfFirst {
            it is AgentEvent.ThinkingChunk && it.text.contains("已降级")
        }
        assertTrue("降级提示分片应存在，events=$events", noticeIdx >= 0)
        val closed = events[noticeIdx + 1]
        assertTrue(
            "notice 分片后必须紧跟 ThinkingComplete，实际=${closed::class.simpleName}",
            closed is AgentEvent.ThinkingComplete && closed.fullThought == (events[noticeIdx] as AgentEvent.ThinkingChunk).text
        )
        // 任务照常收尾（收口不改变降级自愈语义）
        assertEquals("recovered answer", events.filterIsInstance<AgentEvent.ResponseComplete>().last().fullText)
    }

    @Test
    fun `reasoning streamed before a mid-stream failure is closed before the error`() = runTest {
        val engine = ApexAgentEngine(
            llmClient = FakeLlmClient(
                responses = listOf(
                    FakeLlmClient.ScriptedResponse.StreamThenThrow(
                        chunks = listOf(
                            LlmStreamChunk(reasoningContent = "先分析依赖关系"),
                            LlmStreamChunk(reasoningContent = "，再定位崩溃点")
                        ),
                        error = LlmException.Http(503, "upstream overloaded")
                    )
                )
            ),
            toolRegistry = registry,
            toolExecutor = FakeToolExecutor(),
            config = AgentConfig(mode = AgentMode.BUILD, thinkingLevel = ThinkingLevel.STANDARD, maxIterations = 3)
        )

        val events = engine.execute(UserInput.text("查崩溃")).toList()
        val completeIdx = events.indexOfFirst { it is AgentEvent.ThinkingComplete }
        assertTrue(
            "流中途失败也必须收口思考段（半截推理不能永远挂着），events=$events",
            completeIdx >= 0
        )
        assertEquals("先分析依赖关系，再定位崩溃点", (events[completeIdx] as AgentEvent.ThinkingComplete).fullThought)
        val errorIdx = events.indexOfFirst { it is AgentEvent.Error }
        assertTrue("失败最终以 Error 事件落定", errorIdx > completeIdx)
        // 契约形状：本轮恰好一次 ThinkingStart、一次 ThinkingComplete（前后配对）
        assertEquals(1, events.count { it is AgentEvent.ThinkingStart })
        assertEquals(1, events.count { it is AgentEvent.ThinkingComplete })
    }

    @Test
    fun `normal reasoning turn keeps a single paired Complete`() = runTest {
        val engine = ApexAgentEngine(
            llmClient = FakeLlmClient(
                responses = listOf(
                    FakeLlmClient.ScriptedResponse.Stream(
                        chunks = listOf(
                            LlmStreamChunk(reasoningContent = "想一想"),
                            LlmStreamChunk(content = "结论"),
                            LlmStreamChunk(isFinish = true)
                        )
                    )
                )
            ),
            toolRegistry = registry,
            toolExecutor = FakeToolExecutor(),
            config = AgentConfig(mode = AgentMode.BUILD, thinkingLevel = ThinkingLevel.STANDARD, maxIterations = 3)
        )

        val events = engine.execute(UserInput.text("问个问题")).toList()
        assertEquals(1, events.count { it is AgentEvent.ThinkingStart })
        assertEquals("正常路径不被补发逻辑放大", 1, events.count { it is AgentEvent.ThinkingComplete })
        assertEquals("想一想", events.filterIsInstance<AgentEvent.ThinkingComplete>().single().fullThought)
    }
}
