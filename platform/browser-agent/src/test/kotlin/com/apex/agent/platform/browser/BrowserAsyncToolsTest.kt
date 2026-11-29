package com.apex.agent.platform.browser

import com.apex.browser.core.DomDiff
import com.apex.browser.core.DomElement
import com.apex.browser.core.DomParser
import com.apex.browser.engine.DiffResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #785（零测试破冰）：BrowserAsyncTools 纯函数契约锁 —— focus 策略解析与
 * DIFF 结果渲染（BrowserSnapshot 增量模式 v2.1.0 的两个公共纯函数）。
 *
 * 与 [BrowserNavigateUrlGuardTest] 同款纪律：只测 companion 纯函数 ——
 * BrowserEngine 为 final + 私有构造（android Context 工厂单例），JVM 单测
 * 不越权实例化引擎；工具实例级行为（guard/任务编排）属浏览器库仓与真机
 * 回归的管辖面。
 *
 * 断言值先读 apex-kit-browser 源码核实（gradle/browser-kit.lock 锁定版本）：
 * - strategyFor：focus 小写化后映射 form/content，其余一律 INTERACTIVE_ONLY；
 * - renderDiff：Ok → 「文档 {docId} 增量变化：」+ DomDiff.Diff.render 行级
 *   输出（+/-/~ 前缀）；Stale → 「⚠ {reason}」给模型可执行指引。
 */
class BrowserAsyncToolsTest {

    // ─── strategyFor：focus 参数 → 快照剪枝策略 ──────────────────────

    @Test
    fun `strategyFor maps focus tokens to snapshot strategies`() {
        assertEquals(DomParser.SnapshotStrategy.FORM_FIELDS, BrowserAsyncTools.strategyFor("form"))
        assertEquals(DomParser.SnapshotStrategy.CONTENT_SUMMARY, BrowserAsyncTools.strategyFor("content"))
    }

    @Test
    fun `strategyFor defaults to interactive only for null, all and unknown tokens`() {
        assertEquals(DomParser.SnapshotStrategy.INTERACTIVE_ONLY, BrowserAsyncTools.strategyFor(null))
        assertEquals(DomParser.SnapshotStrategy.INTERACTIVE_ONLY, BrowserAsyncTools.strategyFor("all"))
        assertEquals(DomParser.SnapshotStrategy.INTERACTIVE_ONLY, BrowserAsyncTools.strategyFor("bogus"))
    }

    @Test
    fun `strategyFor is case insensitive`() {
        assertEquals(DomParser.SnapshotStrategy.FORM_FIELDS, BrowserAsyncTools.strategyFor("FORM"))
        assertEquals(DomParser.SnapshotStrategy.CONTENT_SUMMARY, BrowserAsyncTools.strategyFor("Content"))
        assertEquals(DomParser.SnapshotStrategy.INTERACTIVE_ONLY, BrowserAsyncTools.strategyFor("ALL"))
    }

    // ─── renderDiff：DIFF 结果 → 模型文本 ────────────────────────────

    @Test
    fun `renderDiff renders ok diff as change lines with doc header`() {
        val diff = DomDiff.Diff(
            baseDocId = "d1",
            currentDocId = "d2",
            changes = listOf(
                DomDiff.Change.Added(
                    DomElement(bid = 1, ref = "r_ab12", tag = "button", label = "登录"),
                ),
                DomDiff.Change.Removed(ref = "r_cd34", label = "搜索框"),
                DomDiff.Change.Updated(
                    ref = "r_ef56", label = "用户名输入", oldText = "旧值", newText = "新值",
                ),
            ),
        )

        val out = BrowserAsyncTools.renderDiff(DiffResult.Ok(diff, currentDocId = "d2"))

        // 头部指明当前文档（模型下一步动作的 expected_doc_id 来源）
        assertTrue("out was: $out", out.startsWith("文档 d2 增量变化："))
        // 三类变更的行级前缀契约（DomDiff.Diff.render 的紧凑格式）
        assertTrue(out.contains("+ [r_ab12] 登录"))
        assertTrue(out.contains("- [r_cd34] 搜索框"))
        assertTrue(out.contains("~ [r_ef56] 用户名输入: \"旧值\" → \"新值\""))
    }

    @Test
    fun `renderDiff names the base explicitly when change set is empty`() {
        val emptyDiff = DomDiff.Diff(baseDocId = "d1", currentDocId = "d2", changes = emptyList())

        val out = BrowserAsyncTools.renderDiff(DiffResult.Ok(emptyDiff, currentDocId = "d2"))

        assertEquals("文档 d2 增量变化：\n(与基准 d1 相比无变化)", out)
    }

    @Test
    fun `renderDiff stale surfaces the actionable reason verbatim`() {
        val out = BrowserAsyncTools.renderDiff(
            DiffResult.Stale("基准过期：缓存基准 d1 ≠ 请求基准 d9（文档已切换）", currentDocId = "d9"),
        )

        // Stale 原文透传 —— reason 即模型可执行指引（先取 FULL 快照重建基准）
        assertEquals("⚠ 基准过期：缓存基准 d1 ≠ 请求基准 d9（文档已切换）", out)
    }
}
