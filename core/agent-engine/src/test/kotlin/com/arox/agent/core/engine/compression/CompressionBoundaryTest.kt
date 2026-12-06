package com.arox.agent.core.engine.compression

import com.arox.agent.core.engine.orchestrator.FakeLlmClient
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.ToolCall
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CompressionBoundary] —— 两个压缩器共用的切点与头部规则（滚动摘要 /
 * 轮次对齐 / 当前任务原文重注入 / 孤儿 ToolResult 回扩）。
 */
class CompressionBoundaryTest {

    /** 若干工具轮：Assistant(tool_calls) + ToolResult。 */
    private fun pairs(prefix: String, count: Int, resultChars: Int = 400): List<LlmMessage> = buildList {
        repeat(count) { index ->
            add(LlmMessage.Assistant("", listOf(ToolCall("$prefix-$index", "Read", "{}"))))
            add(LlmMessage.ToolResult("$prefix-$index", "x".repeat(resultChars)))
        }
    }

    private fun summaryCount(history: List<LlmMessage>) = history.count { CompressionBoundary.isCompressionSummary(it) }

    /** 任意消息的文本（LlmMessage 是 sealed 接口，content 不是公共属性）。 */
    private fun textOf(message: LlmMessage): String = when (message) {
        is LlmMessage.System -> message.content
        is LlmMessage.User -> message.content
        is LlmMessage.Assistant -> message.content
        is LlmMessage.ToolResult -> message.content
    }

    @Test
    fun `preserve start aligns to a nearby user turn and never splits a tool pair`() {
        // 下标：0 System；1 用户一；2..9 四个工具对；10 用户二；11..20 五个工具对；21 结论
        val history = buildList {
            add(LlmMessage.System("note"))
            add(LlmMessage.User("task one"))
            addAll(pairs("a", 4))
            add(LlmMessage.User("task two"))
            addAll(pairs("b", 5))
            add(LlmMessage.Assistant("final"))
        }
        // 保留 2 条 → 切点 20 是 ToolResult → 回扩到配对的 Assistant(19)；
        // 回看 8 条内没有 User（用户二在 10，距离 9）→ 维持 19
        val start = CompressionBoundary.resolvePreserveStart(history, systemEnd = 1, preserveRecent = 2)
        assertFalse("保留窗首条不得是孤儿 ToolResult", history[start] is LlmMessage.ToolResult)
        assertEquals(19, start)

        // 保留 4 条 → 回扩到 17；回看 7 条即到用户二（10）→ 整轮保留
        val aligned = CompressionBoundary.resolvePreserveStart(history, systemEnd = 1, preserveRecent = 4)
        assertEquals("task two", (history[aligned] as LlmMessage.User).content)
    }

    @Test
    fun `far-away user turn is not chased beyond the lookback`() {
        val history = buildList {
            add(LlmMessage.User("single long task"))
            addAll(pairs("a", 12))
        }
        val start = CompressionBoundary.resolvePreserveStart(history, systemEnd = 0, preserveRecent = 4)
        assertTrue("超窗任务中段切（当前任务原文由 rebuild 重注入）", start > 0)
        assertFalse(history[start] is LlmMessage.ToolResult)
        assertTrue(start >= history.size - 4 - 1)
    }

    @Test
    fun `repeated sliding-window compression folds the earlier summary instead of stacking it`() = runTest {
        val history = buildList {
            add(LlmMessage.User("task one"))
            addAll(pairs("a", 4))
            add(LlmMessage.User("task two"))
            addAll(pairs("b", 4))
            add(LlmMessage.User("task three"))
            add(LlmMessage.Assistant("final answer"))
        }.toMutableList()
        val compressor = SlidingWindowCompressor()

        val first = compressor.compress(history, preserveRecent = 3)
        assertEquals(CompressionStrategy.SLIDING_WINDOW, first.strategy)
        assertTrue("轮次对齐：保留段从最近的用户轮首开始", history[1] is LlmMessage.User)
        assertEquals("task two", (history[1] as LlmMessage.User).content)
        assertEquals(1, summaryCount(history))

        // 推进若干轮，并模拟归档装饰器在头部插入的检索单
        history.add(1, LlmMessage.System("[CONTEXT ARCHIVE] 9 earlier message(s) were compressed out of the live context."))
        history.addAll(pairs("c", 3))

        val second = compressor.compress(history, preserveRecent = 3)
        assertEquals(CompressionStrategy.SLIDING_WINDOW, second.strategy)
        assertEquals("头部永远只有一条摘要", 1, summaryCount(history))
        assertEquals("旧摘要与归档检索单计入移除数（9 条被压 + 2 条头部产物）", 11, second.messagesRemoved)
        assertFalse("归档检索单交由装饰器重新 upsert，压缩器不保留旧的", history.any { CompressionBoundary.isArchiveNote(it) })
        val summary = textOf(history.first())
        assertTrue("旧摘要折进新摘要", summary.contains("Earlier summary"))
        assertTrue(summary.contains("task one"))
        // 新推进的轮次进入摘要，保留段从「task three」开始
        assertTrue(history[1] is LlmMessage.User && (history[1] as LlmMessage.User).content == "task three")
        assertTrue(summary.contains("task two"))
    }

    @Test
    fun `current task is re-injected verbatim when the preserved window has no user message`() = runTest {
        val history = buildList {
            add(LlmMessage.User("do the long task with many steps"))
            addAll(pairs("a", 6))
        }.toMutableList()
        SlidingWindowCompressor().compress(history, preserveRecent = 4)
        assertEquals(1, summaryCount(history))
        assertEquals(
            "[CURRENT TASK]\ndo the long task with many steps\n[END CURRENT TASK]",
            textOf(history[1])
        )
        assertFalse("保留段首条不是孤儿 ToolResult", history[2] is LlmMessage.ToolResult)
    }

    @Test
    fun `llm summary receives the earlier summary for folding and replaces it`() = runTest {
        val client = FakeLlmClient(
            responses = listOf(FakeLlmClient.ScriptedResponse.Ok(content = "## Task\nmerged summary"))
        )
        val compressor = LlmSummaryCompressor(client)
        val history = buildList {
            add(
                LlmMessage.System(
                    "[COMPRESSED CONTEXT - Summary of previous conversation]\n" +
                        "OLD-SUMMARY-FACT: chose Retrofit for networking\n" +
                        "[END COMPRESSED CONTEXT - Recent messages follow]"
                )
            )
            add(LlmMessage.User("continue the migration"))
            addAll(pairs("x", 3))
            add(LlmMessage.Assistant("done"))
        }.toMutableList()

        val report = compressor.compress(history, preserveRecent = 3)
        assertEquals(CompressionStrategy.LLM_SUMMARY, report.strategy)
        val prompt = client.callLog.single().first.filterIsInstance<LlmMessage.User>().single().content
        assertTrue("旧摘要文本进入摘要提示词", prompt.contains("OLD-SUMMARY-FACT"))
        assertEquals("旧摘要被新摘要取代（不累积）", 1, summaryCount(history))
        assertTrue(textOf(history.first()).contains("merged summary"))
        assertFalse(history.any { textOf(it).contains("OLD-SUMMARY-FACT") })
        assertEquals("保留窗内无用户消息 → 任务原文逐字重注入", "[CURRENT TASK]\ncontinue the migration\n[END CURRENT TASK]", textOf(history[1]))
        assertFalse(history[2] is LlmMessage.ToolResult)
    }

    @Test
    fun `leading non-compression system notes survive as head`() = runTest {
        val history = buildList {
            add(LlmMessage.System("session note"))
            add(LlmMessage.User("task"))
            addAll(pairs("a", 5))
        }.toMutableList()
        SlidingWindowCompressor().compress(history, preserveRecent = 4)
        assertEquals("session note", (history[0] as LlmMessage.System).content)
        assertTrue(CompressionBoundary.isCompressionSummary(history[1]))
    }
}
