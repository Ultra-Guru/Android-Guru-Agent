package com.arox.agent.core.code.standard

import com.arox.agent.core.engine.AgentEvent
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [closeThinkingSegments] —— 标准线事件流的思考段收口（kit 侧思考链路契约）。 */
class KitThinkingContractTest {

    private fun flowOf(vararg events: AgentEvent) = kotlinx.coroutines.flow.flowOf(*events)

    @Test
    fun `thinking segment is closed before the first response chunk`() = runTest {
        val out = flowOf(
            AgentEvent.IterationStart(1),
            AgentEvent.ThinkingChunk("想一"),
            AgentEvent.ThinkingChunk("想二"),
            AgentEvent.ResponseChunk("答"),
            AgentEvent.ResponseComplete("答")
        ).closeThinkingSegments().toList()

        assertEquals(
            listOf(
                AgentEvent.IterationStart(1),
                AgentEvent.ThinkingChunk("想一"),
                AgentEvent.ThinkingChunk("想二"),
                AgentEvent.ThinkingComplete("想一" + "想二"),
                AgentEvent.ResponseChunk("答"),
                AgentEvent.ResponseComplete("答")
            ),
            out
        )
    }

    @Test
    fun `tool start closes the thinking segment and the next iteration opens a new one`() = runTest {
        val toolStart = AgentEvent.ToolCallStart("c1", "Read", "{}")
        val out = flowOf(
            AgentEvent.ThinkingChunk("先读文件"),
            toolStart,
            AgentEvent.IterationStart(2),
            AgentEvent.ThinkingChunk("看完了"),
            AgentEvent.ResponseComplete("结论")
        ).closeThinkingSegments().toList()

        val completes = out.filterIsInstance<AgentEvent.ThinkingComplete>()
        assertEquals(listOf("先读文件", "看完了"), completes.map { it.fullThought })
        // 收口事件紧跟在挂起段之后、收尾信号之前
        assertEquals(AgentEvent.ThinkingComplete("先读文件"), out[1])
        assertEquals(toolStart, out[2])
    }

    @Test
    fun `an upstream complete is passed through without a synthetic duplicate`() = runTest {
        val upstream = AgentEvent.ThinkingComplete("上游收口")
        val out = flowOf(AgentEvent.ThinkingChunk("推理"), upstream, AgentEvent.ResponseChunk("答"))
            .closeThinkingSegments().toList()
        assertEquals(1, out.count { it is AgentEvent.ThinkingComplete })
        assertEquals(listOf(AgentEvent.ThinkingChunk("推理"), upstream, AgentEvent.ResponseChunk("答")), out)
    }

    @Test
    fun `a segment still open at normal stream end is flushed`() = runTest {
        val out = flowOf(AgentEvent.ThinkingChunk("没收尾的推理")).closeThinkingSegments().toList()
        assertEquals(listOf(AgentEvent.ThinkingChunk("没收尾的推理"), AgentEvent.ThinkingComplete("没收尾的推理")), out)
    }

    @Test
    fun `an upstream failure surfaces unchanged with nothing flushed`() = runTest {
        val failing = flow<AgentEvent> {
            emit(AgentEvent.ThinkingChunk("半截"))
            throw IllegalStateException("kit exploded")
        }.closeThinkingSegments()
        try {
            failing.toList()
            throw AssertionError("上游异常必须原样上浮")
        } catch (e: IllegalStateException) {
            assertEquals("kit exploded", e.message)
        }
    }

    @Test
    fun `a stream without thinking chunks is event-for-event identical`() = runTest {
        val source = listOf(
            AgentEvent.IterationStart(1),
            AgentEvent.ToolCallStart("c1", "Read", "{}"),
            AgentEvent.ResponseChunk("答"),
            AgentEvent.Complete(summary = "答", totalIterations = 1, totalToolCalls = 1, totalDurationMs = 5)
        )
        assertEquals(source, flowOf(*source.toTypedArray()).closeThinkingSegments().toList())
        assertTrue(source.none { it is AgentEvent.ThinkingComplete })
    }
}
