package com.arox.agent.core.engine.compression

import com.arox.agent.core.engine.ToolOutputEnvelope
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.ToolCall
import com.arox.agent.core.tools.builtin.context.InMemoryContextArchive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [EmergencyContextTrimmer] —— 溢出恢复的三级硬裁剪（够用即停、丢弃先归档）。 */
class EmergencyContextTrimmerTest {

    private fun turn(callId: String, resultChars: Int): List<LlmMessage> = listOf(
        LlmMessage.Assistant("", listOf(ToolCall(callId, "Read", "{}"))),
        LlmMessage.ToolResult(callId, ToolOutputEnvelope.wrap("Read", callId, "x".repeat(resultChars)))
    )

    private fun resultLength(history: List<LlmMessage>, callId: String): Int =
        ToolOutputEnvelope.unwrapOrNull(history.filterIsInstance<LlmMessage.ToolResult>().first { it.toolCallId == callId }.content)!!
            .payload.length

    @Test
    fun `already within target is a no-op`() {
        val history = buildList { addAll(turn("c0", 3_000)) }.toMutableList()
        val report = EmergencyContextTrimmer.trim(history, targetTokens = 1_000_000, archive = null)
        assertEquals(EmergencyContextTrimmer.Report.NONE, report)
        assertEquals(3_000, resultLength(history, "c0"))
    }

    @Test
    fun `level a truncates only old tool results and keeps envelopes closed`() {
        val history = buildList {
            add(LlmMessage.User("go"))
            repeat(3) { addAll(turn("c$it", 5_000)) }
        }.toMutableList()
        // 目标落在「A 级之后」：最近一轮原样（≈1250 token）+ 两条硬截断（各 ≈160 token）
        val report = EmergencyContextTrimmer.trim(history, targetTokens = 2_500, archive = null)
        assertEquals(2, report.truncatedResults)
        assertEquals(0, report.droppedMessages)
        assertTrue(resultLength(history, "c0") < 1_000)
        assertTrue(resultLength(history, "c1") < 1_000)
        assertEquals("最近一轮工具结果原样", 5_000, resultLength(history, "c2"))
        val truncated = history.filterIsInstance<LlmMessage.ToolResult>().first()
        assertTrue(truncated.content.endsWith(ToolOutputEnvelope.CLOSE_TAG))
        assertTrue(truncated.content.contains("truncated to recover from context overflow"))
    }

    @Test
    fun `level b drops whole old turns before the latest user message and archives them`() {
        val archive = InMemoryContextArchive()
        val history = buildList {
            add(LlmMessage.System("[CONTEXT COMPRESSED]\nsummary"))
            add(LlmMessage.User("first task"))
            addAll(turn("c0", 300))
            add(LlmMessage.User("second task"))
            addAll(turn("c1", 300))
        }.toMutableList()
        val report = EmergencyContextTrimmer.trim(history, targetTokens = 0, archive = archive)
        assertEquals("首轮 + 一个工具对被丢弃（头部摘要保留）", 3, report.droppedMessages)
        assertFalse(report.taskNoteInjected)
        assertEquals(
            listOf("system", "user", "assistant", "toolresult"),
            history.map { it::class.simpleName!!.lowercase() }
        )
        assertEquals("second task", (history[1] as LlmMessage.User).content)
        assertEquals(3, archive.size())
        assertTrue(archive.archivedRecords().any { it.content.contains("first task") })
    }

    @Test
    fun `level c splits an oversized last turn and re-injects the task verbatim`() {
        val archive = InMemoryContextArchive()
        val history = buildList {
            add(LlmMessage.User("one huge task"))
            repeat(4) { addAll(turn("c$it", 300)) }
        }.toMutableList()
        val report = EmergencyContextTrimmer.trim(history, targetTokens = 0, archive = archive)
        assertTrue(report.taskNoteInjected)
        // 用户消息 + 前两个工具对被丢弃归档；最近两个工具对原样保留
        assertEquals(5, report.droppedMessages)
        assertEquals(
            CompressionBoundary.currentTaskNote("one huge task").content,
            (history[0] as LlmMessage.System).content
        )
        assertFalse("保留段首条不是孤儿 ToolResult", history[1] is LlmMessage.ToolResult)
        assertEquals(listOf("c2", "c3"), history.filterIsInstance<LlmMessage.ToolResult>().map { it.toolCallId })
        assertEquals(5, archive.size())
    }

    @Test
    fun `a single short turn cannot be split so nothing is dropped`() {
        val history = buildList {
            add(LlmMessage.User("tiny"))
            addAll(turn("c0", 200))
        }.toMutableList()
        val report = EmergencyContextTrimmer.trim(history, targetTokens = 0, archive = InMemoryContextArchive())
        assertEquals(0, report.droppedMessages)
        assertEquals(3, history.size)
    }
}
