package com.arox.agent.core.engine.compression

import com.arox.agent.core.engine.ToolOutputEnvelope
import com.arox.agent.core.llm.LlmMessage
import com.arox.agent.core.llm.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ToolResultClearer] —— 旧工具结果的视图层清理（Anthropic context editing
 * `clear_tool_uses` 同款参数的客户端落地）。
 */
class ToolResultClearerTest {

    /** 一个工具轮：Assistant(tool_calls) + 信封 ToolResult。 */
    private fun turn(callId: String, tool: String, resultChars: Int): List<LlmMessage> = listOf(
        LlmMessage.Assistant("", listOf(ToolCall(callId, tool, "{}"))),
        LlmMessage.ToolResult(callId, ToolOutputEnvelope.wrap(tool, callId, payload(resultChars)))
    )

    private fun payload(chars: Int): String = "line of tool output\n".repeat(chars / 20 + 1).take(chars)

    /** 用户任务 + N 个工具轮（默认保留最近 3 轮 → 前 N-3 个可清理）。 */
    private fun history(turns: Int, resultChars: Int = 3_000): List<LlmMessage> = buildList {
        add(LlmMessage.User("fix the login crash"))
        repeat(turns) { index -> addAll(turn("c$index", "Read", resultChars)) }
    }

    /** 强制触发：视当前估算远超触发线。 */
    private fun forceClear(history: List<LlmMessage>, scale: Float = 1f) =
        ToolResultClearer.clear(history, currentTokens = 1_000_000, triggerTokens = 100, scale = scale)

    @Test
    fun `below the trigger the view is the untouched same instance`() {
        val history = history(turns = 6)
        val result = ToolResultClearer.clear(history, currentTokens = 5_000, triggerTokens = 5_000)
        assertFalse(result.changed)
        assertSame("未触发零分配", history, result.messages)
    }

    @Test
    fun `clears only results older than the kept tool turns and keeps pairing`() {
        val history = history(turns = 6)
        val result = forceClear(history)
        assertTrue(result.changed)
        assertEquals("保留最近 3 个工具轮 → 前 3 个被清理", 3, result.clearedCount)
        assertEquals("消息数不变（只换正文，不增删）", history.size, result.messages.size)
        assertTrue("清理量如实上报（3 × 3000 字符 ASCII ≈ 2300 token）", result.clearedTokens > 2_000)

        val cleared = result.messages.filterIsInstance<LlmMessage.ToolResult>().take(3)
        cleared.forEachIndexed { index, toolResult ->
            assertEquals("c$index", toolResult.toolCallId)
            assertTrue(toolResult.content.startsWith("<tool_output tool=\"Read\" id=\"c$index\">"))
            assertTrue("信封闭合标签存活", toolResult.content.endsWith(ToolOutputEnvelope.CLOSE_TAG))
            assertTrue(toolResult.content.contains("[cleared: older tool result omitted"))
        }
        // 保留窗内的结果原样
        assertEquals(
            history.filterIsInstance<LlmMessage.ToolResult>().drop(3),
            result.messages.filterIsInstance<LlmMessage.ToolResult>().drop(3)
        )
        // Assistant(tool_calls) 全部原样 → 配对不变
        assertEquals(
            history.filterIsInstance<LlmMessage.Assistant>(),
            result.messages.filterIsInstance<LlmMessage.Assistant>()
        )
        // 历史本体未被修改（视图编辑，不是销毁）
        val original = history[2] as LlmMessage.ToolResult
        assertEquals(3_000, ToolOutputEnvelope.unwrapOrNull(original.content)!!.payload.length)
    }

    @Test
    fun `stub keeps tool attributes and a bounded single-line head preview`() {
        val history = buildList {
            add(LlmMessage.User("go"))
            add(LlmMessage.Assistant("", listOf(ToolCall("k1", "TerminalExec", "{}"))))
            add(LlmMessage.ToolResult("k1", ToolOutputEnvelope.wrap("TerminalExec", "k1", payload(5_000))))
            add(LlmMessage.Assistant("", listOf(ToolCall("k2", "Read", "{}"))))
            add(LlmMessage.ToolResult("k2", ToolOutputEnvelope.wrap("Read", "k2", payload(5_000))))
            repeat(3) { index -> addAll(turn("tail-$index", "Grep", 3_000)) }
        }
        val result = forceClear(history)
        val stub = ToolOutputEnvelope.unwrapOrNull(
            result.messages.filterIsInstance<LlmMessage.ToolResult>().first().content
        )!!
        assertEquals("TerminalExec", stub.toolName)
        assertEquals("k1", stub.toolCallId)
        assertEquals("清理桩是单行（预览里的换行折成空格）", 1, stub.payload.lines().size)
        val head = stub.payload.substringAfter("Head: \"").substringBefore("\". Re-run")
        assertTrue("预览不超过策略上限（折行空格另计）", head.length <= ToolResultClearingPolicy.DEFAULT_HEAD_PREVIEW_CHARS + 12)
        assertTrue(head.startsWith("line of tool output"))
        assertTrue(stub.payload.contains("5000 chars"))
    }

    @Test
    fun `clear-at-least gate skips negligible gains`() {
        // 3 个候选各 300 字符（≈ 75 token）→ 合计远低于 2000 token 门槛
        val history = history(turns = 6, resultChars = 300)
        val result = forceClear(history)
        assertFalse("清理量不足则不动（少扰动前缀缓存）", result.changed)
        assertSame(history, result.messages)
    }

    @Test
    fun `user answers without an envelope are never cleared`() {
        val history = buildList {
            add(LlmMessage.User("which approach do you prefer?"))
            add(LlmMessage.Assistant("", listOf(ToolCall("q1", "AskUserChoice", "{}"))))
            // AskUser 的回填不是工具输出——无信封
            add(LlmMessage.ToolResult("q1", "USER ANSWER: use approach B ".repeat(60)))
            repeat(7) { index -> addAll(turn("c$index", "Read", 3_000)) }
        }
        val result = forceClear(history)
        assertTrue(result.changed)
        // 8 个工具轮（q1 + 7 次读取），保留最近 3 轮 → 可清理的是 q1 与 c0..c3；
        // q1 无信封被排除 → 只清 4 条读取结果
        assertEquals(4, result.clearedCount)
        val answer = result.messages.filterIsInstance<LlmMessage.ToolResult>().first()
        assertEquals("q1", answer.toolCallId)
        assertTrue("用户原话永不被清", answer.content.startsWith("USER ANSWER"))
        assertNull(ToolOutputEnvelope.unwrapOrNull(answer.content))
    }

    @Test
    fun `excluded tools such as ContextFetch are never cleared`() {
        val history = buildList {
            add(LlmMessage.User("go"))
            addAll(turn("f1", "ContextFetch", 4_000))
            repeat(7) { index -> addAll(turn("c$index", "Read", 3_000)) }
        }
        val result = forceClear(history)
        assertTrue(result.changed)
        assertEquals("ContextFetch 轮在保留窗之外但不清理 → 只清 4 条读取结果", 4, result.clearedCount)
        val fetched = result.messages.filterIsInstance<LlmMessage.ToolResult>().first()
        assertEquals("f1", fetched.toolCallId)
        assertEquals("归档检索结果原样（防取 → 清 → 取空转）", 4_000, ToolOutputEnvelope.unwrapOrNull(fetched.content)!!.payload.length)
    }

    @Test
    fun `calibrated scale raises the reported savings without changing the decision rule`() {
        val history = history(turns = 6)
        val plain = forceClear(history, scale = 1f)
        val scaled = forceClear(history, scale = 2f)
        assertEquals(plain.clearedCount, scaled.clearedCount)
        assertTrue("估算口径随校准比例缩放", scaled.clearedTokens > plain.clearedTokens * 1.8f)
    }

    @Test
    fun `fewer tool turns than the keep window means nothing to clear`() {
        val history = history(turns = 3)
        val result = forceClear(history)
        assertFalse(result.changed)
        assertSame(history, result.messages)
    }
}
