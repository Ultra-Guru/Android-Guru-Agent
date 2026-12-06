package com.arox.agent.core.engine.kernel

import com.arox.agent.core.engine.AgentEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [KernelNarrativePresenter] / [EngineNarrativeQueue] —— 内核模型叙述 → UI 事件的
 * 开合状态机（与 CodeStreamSession 的收口语义对齐：不重复气泡、不重复思考卡）。
 */
class KernelNarrativePresenterTest {

    @Test
    fun `text and thinking deltas map to chunks and empty deltas are skipped`() {
        val p = KernelNarrativePresenter()
        assertNull(p.onDelta(thinking = false, delta = ""))
        assertEquals(AgentEvent.ThinkingChunk("想一想"), p.onDelta(thinking = true, delta = "想一想"))
        assertEquals(AgentEvent.ResponseChunk("答案"), p.onDelta(thinking = false, delta = "答案"))
        assertEquals(2 to 3, p.totals())
    }

    @Test
    fun `text after thinking closes the pending thinking so no duplicate complete is emitted`() {
        val p = KernelNarrativePresenter()
        p.onDelta(thinking = true, delta = "先想")
        p.onDelta(thinking = false, delta = "后答")
        // 正文流出时 UI 会话已收口思考卡：收尾只补发正文的 Complete
        val out = p.closeOut()
        assertEquals(listOf<AgentEvent>(AgentEvent.ResponseComplete("后答")), out)
        assertTrue("closeOut 幂等：再次调用无事件", p.closeOut().isEmpty())
    }

    @Test
    fun `tool start clears pending text and thinking`() {
        val p = KernelNarrativePresenter()
        p.onDelta(thinking = true, delta = "读之前")
        p.onDelta(thinking = false, delta = "我先读文件")
        p.onToolStart()
        assertTrue(p.closeOut().isEmpty())
        // 工具之后的新叙述照常累积
        p.onDelta(thinking = false, delta = "读完了")
        assertEquals(listOf<AgentEvent>(AgentEvent.ResponseComplete("读完了")), p.closeOut())
    }

    @Test
    fun `pending thinking and text at the end are closed in order`() {
        val p = KernelNarrativePresenter()
        p.onDelta(thinking = false, delta = "开头")
        p.onToolStart()
        p.onDelta(thinking = true, delta = "末段思考")
        val out = p.closeOut()
        assertEquals(listOf<AgentEvent>(AgentEvent.ThinkingComplete("末段思考")), out)
    }

    @Test
    fun `reasoning-only run falls back to thinking as the answer exactly like the ReAct loop`() {
        val p = KernelNarrativePresenter()
        p.onDelta(thinking = true, delta = "完整答案在思考里")
        val out = p.closeOut()
        assertEquals(
            listOf<AgentEvent>(
                AgentEvent.ThinkingComplete("完整答案在思考里"),
                AgentEvent.ResponseChunk("完整答案在思考里"),
                AgentEvent.ResponseComplete("完整答案在思考里")
            ),
            out
        )
    }

    @Test
    fun `narrative queue keeps arrival order and skips empty deltas`() {
        val q = EngineNarrativeQueue()
        q.onDelta(false, "")
        q.onDelta(true, "t1")
        q.onDelta(false, "a1")
        q.onDelta(true, "t2")
        assertEquals(listOf(true to "t1", false to "a1", true to "t2"), q.drain())
        assertTrue("排空后再取为空", q.drain().isEmpty())
    }
}
