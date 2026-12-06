package com.apex.agent.core.code.stream

import com.apex.agent.core.engine.AgentEvent
import com.apex.agent.core.engine.ThinkingLevel
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 思考链路完善（2026-12）—— 思考条目态势元数据测试。
 *
 * 契约：[StreamEntry.ThinkingEntry] 携带轮次 / 生效档位 / 起表时刻 / 收束
 * 时长；数据源是引擎每轮都发的 IterationStart / ThinkingStart（旧实现一律
 * 丢弃）。时钟经 [CodeStreamSession] 构造参数注入，时长断言确定性成立。
 */
class CodeStreamThinkingMetaTest {

    /** 可拨动的假时钟（本身就是 `() -> Long`，可直接作会话构造参数）。 */
    private class FakeClock(var now: Long = 1_000L) : () -> Long {
        override fun invoke(): Long = now
    }

    @Test
    fun `thinking entry carries iteration level and start from ThinkingStart`() {
        val clock = FakeClock(now = 5_000L)
        val s = CodeStreamSession(clock)
        s.beginRun("重构登录模块")
        s.onEvent(AgentEvent.IterationStart(3))
        clock.now = 6_400L
        s.onEvent(AgentEvent.ThinkingStart(3, ThinkingLevel.DEEP))
        clock.now = 7_000L
        s.onEvent(AgentEvent.ThinkingChunk("先看调用方"))

        val entry = s.snapshot().entries.filterIsInstance<StreamEntry.ThinkingEntry>().single()
        assertEquals(3, entry.iteration)
        assertEquals("DEEP", entry.level)
        // 起表取 ThinkingStart 时刻（不是首个分片到达时刻）：首 token 之前的
        // 等待也是思考时间的一部分。
        assertEquals(6_400L, entry.startedAt)
        assertEquals(0L, entry.durationMs)
        assertTrue(entry.isStreaming)
    }

    @Test
    fun `ThinkingComplete freezes the duration measured from ThinkingStart`() {
        val clock = FakeClock()
        val s = CodeStreamSession(clock)
        s.beginRun("任务")
        s.onEvent(AgentEvent.IterationStart(1))
        s.onEvent(AgentEvent.ThinkingStart(1, ThinkingLevel.STANDARD))
        clock.now = 2_000L
        s.onEvent(AgentEvent.ThinkingChunk("想一想"))
        clock.now = 9_750L
        s.onEvent(AgentEvent.ThinkingComplete("想一想"))

        val entry = s.snapshot().entries.filterIsInstance<StreamEntry.ThinkingEntry>().single()
        assertFalse(entry.isStreaming)
        assertEquals(8_750L, entry.durationMs)
    }

    @Test
    fun `defensive close on tool start also freezes the duration`() {
        val clock = FakeClock()
        val s = CodeStreamSession(clock)
        s.beginRun("任务")
        s.onEvent(AgentEvent.IterationStart(1))
        s.onEvent(AgentEvent.ThinkingStart(1, ThinkingLevel.LIGHT))
        clock.now = 1_500L
        s.onEvent(AgentEvent.ThinkingChunk("需要读文件"))
        clock.now = 4_000L
        s.onEvent(AgentEvent.ToolCallStart("c1", "CodeRead", """{"path":"A.kt"}"""))

        val entry = s.snapshot().entries.filterIsInstance<StreamEntry.ThinkingEntry>().single()
        assertFalse(entry.isStreaming)
        assertEquals(3_000L, entry.durationMs)
    }

    @Test
    fun `stale ThinkingStart never leaks across iterations`() {
        val clock = FakeClock()
        val s = CodeStreamSession(clock)
        s.beginRun("任务")
        // 第 1 轮声明了思考，但模型没吐推理（reasoning 通道全程为空）
        s.onEvent(AgentEvent.IterationStart(1))
        s.onEvent(AgentEvent.ThinkingStart(1, ThinkingLevel.MAXIMUM))
        // 第 2 轮：IterationStart 清挂起态势；本轮一个降级 notice 分片到达
        clock.now = 20_000L
        s.onEvent(AgentEvent.IterationStart(2))
        clock.now = 27_000L
        s.onEvent(AgentEvent.ThinkingChunk("⚠ 服务端拒绝了完整工具集"))

        val entry = s.snapshot().entries.filterIsInstance<StreamEntry.ThinkingEntry>().single()
        assertEquals(2, entry.iteration)
        assertNull("上一轮的档位声明不跨轮", entry.level)
        assertEquals("起表不借用上一轮时刻", 27_000L, entry.startedAt)
    }

    @Test
    fun `second thinking segment in one iteration gets its own start`() {
        val clock = FakeClock()
        val s = CodeStreamSession(clock)
        s.beginRun("任务")
        s.onEvent(AgentEvent.IterationStart(1))
        s.onEvent(AgentEvent.ThinkingStart(1, ThinkingLevel.STANDARD))
        s.onEvent(AgentEvent.ThinkingChunk("第一段"))
        s.onEvent(AgentEvent.ThinkingComplete("第一段"))
        // 同轮再思考（思考 → 工具 → 再思考的多段时序）
        clock.now = 11_000L
        s.onEvent(AgentEvent.ThinkingChunk("第二段"))

        val entries = s.snapshot().entries.filterIsInstance<StreamEntry.ThinkingEntry>()
        assertEquals(2, entries.size)
        assertEquals(1_000L, entries[0].startedAt)
        assertEquals("挂起起表时刻已被首段消费", 11_000L, entries[1].startedAt)
        assertEquals(1, entries[1].iteration)
    }

    @Test
    fun `complete thought without leading chunk still records iteration and level`() {
        val clock = FakeClock()
        val s = CodeStreamSession(clock)
        s.beginRun("任务")
        s.onEvent(AgentEvent.IterationStart(4))
        s.onEvent(AgentEvent.ThinkingStart(4, ThinkingLevel.AUTO))
        clock.now = 12_000L
        // 非流式 / 降级 provider：只有整段 Complete，没有先导 Chunk
        s.onEvent(AgentEvent.ThinkingComplete("一次性完整思考"))

        val entry = s.snapshot().entries.filterIsInstance<StreamEntry.ThinkingEntry>().single()
        assertEquals("一次性完整思考", entry.text)
        assertFalse(entry.isStreaming)
        assertEquals(4, entry.iteration)
        assertEquals("AUTO", entry.level)
        // 时长 = 自 ThinkingStart 起的整段 LLM 调用耗时（非流式 provider 的思考耗时口径）
        assertEquals(11_000L, entry.durationMs)
    }

    @Test
    fun `checkpoint round trip preserves thinking meta`() {
        val clock = FakeClock()
        val s = CodeStreamSession(clock)
        s.beginRun("任务")
        s.onEvent(AgentEvent.IterationStart(2))
        s.onEvent(AgentEvent.ThinkingStart(2, ThinkingLevel.DEEP))
        clock.now = 3_000L
        s.onEvent(AgentEvent.ThinkingChunk("推理正文"))
        clock.now = 8_000L
        s.onEvent(AgentEvent.ThinkingComplete("推理正文"))

        val restored = CodeStreamCheckpoint.toEntries(CodeStreamCheckpoint.fromSession(s, "ws"))
        val entry = restored.filterIsInstance<StreamEntry.ThinkingEntry>().single()
        assertEquals("推理正文", entry.text)
        assertEquals(2, entry.iteration)
        assertEquals("DEEP", entry.level)
        assertEquals(1_000L, entry.startedAt)
        assertEquals(7_000L, entry.durationMs)
        assertFalse(entry.isStreaming)
    }

    @Test
    fun `legacy checkpoint without thinking meta restores with unknown defaults`() {
        // 2026-12 之前落盘的档案：thinking 条目只有 type/id/text/isStreaming 四键。
        val legacy = """
            {"type":"thinking","id":"e-2","text":"旧思考","isStreaming":false}
        """.trimIndent()
        val storable = Json { ignoreUnknownKeys = true }
            .decodeFromString(CodeStreamCheckpoint.StorableStreamEntry.serializer(), legacy)
        val entry = CodeStreamCheckpoint.toEntries(
            CodeStreamCheckpoint.StorableCheckpoint(
                workspaceId = "ws",
                entries = listOf(storable)
            )
        ).filterIsInstance<StreamEntry.ThinkingEntry>().single()

        assertEquals("旧思考", entry.text)
        assertEquals(0, entry.iteration)
        assertNull(entry.level)
        assertEquals(0L, entry.startedAt)
        assertEquals(0L, entry.durationMs)
        assertTrue("旧档恢复为终态", !entry.isStreaming)
    }
}
