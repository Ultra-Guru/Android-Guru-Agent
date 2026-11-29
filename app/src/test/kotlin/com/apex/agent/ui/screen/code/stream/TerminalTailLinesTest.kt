package com.apex.agent.ui.screen.code.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [terminalTailLines] / [TerminalLineScrubber] 单测（Issue #865 按行渲染派生）。
 *
 * 口径基准：行拆分结果按换行拼回应与全文清洗（[stripTerminalAnsi]）
 * 逐字节一致（裁剪未触发的场景）；裁剪/回车覆写/缓存语义逐例钉住。
 * 纯 JVM（无 Compose / Android 依赖）。
 */
class TerminalTailLinesTest {

    // ═══ 与全文清洗的等价性（口径基准）═══

    @Test
    fun `line rendering joins back to whole text cleaning`() {
        val contents = listOf(
            "plain single line",
            "two\nlines",
            "\u001B[32mgreen\u001B[0m\n\u001B[31mred\u001B[0m",
            "[... 12345 字符已滚出（仅保留最新尾窗） ...]\nline-1\nline-2",
            "progress 10%\rprogress 20%\rdone",
            "crlf line\r\ncrlf next\r\n",
            "a\r\rb\ndef",
            "\n",
            "\n\nleading blanks",
            "trailing\n",
            "mixed \u001B[2K\rclear and write",
            "\u001B]0;title\u0007\ncmd output",
            "\r",
            "only\rcr",
            "\r\n",
            "abc\r",
            "tail \u001B[1;32mcolor\u001B[0m done\nnext"
        )
        for (content in contents) {
            val lines = terminalTailLines(content, TerminalLineScrubber())
            assertEquals("join-mismatch for: $content", stripTerminalAnsi(content), lines.joinToString("\n"))
        }
    }

    @Test
    fun `line rendering splits exactly like whole text split`() {
        // 与「全文清洗后 split」逐元素一致（CRLF / 孤立 CR / 首尾换行 / OSC 全覆盖）
        val content = "crlf line\r\ncrlf next\r\n"
        assertEquals(
            listOf("crlf line", "crlf next", ""),
            terminalTailLines(content, TerminalLineScrubber())
        )
        assertEquals(
            listOf("", "", "leading blanks"),
            terminalTailLines("\n\nleading blanks", TerminalLineScrubber())
        )
        assertEquals(
            listOf("", ""),
            terminalTailLines("\n", TerminalLineScrubber())
        )
        assertEquals(
            listOf("progress 10%", "progress 20%", "done"),
            terminalTailLines("progress 10%\rprogress 20%\rdone", TerminalLineScrubber())
        )
        assertEquals(
            listOf("", "cmd output"),
            terminalTailLines("\u001B]0;title\u0007\ncmd output", TerminalLineScrubber())
        )
    }

    // ═══ 尾窗裁剪 ═══

    @Test
    fun `tail cap keeps the last max lines`() {
        val content = (0 until 100).joinToString("\n") { "line-$it" }
        val lines = terminalTailLines(content, TerminalLineScrubber())
        assertEquals(TERMINAL_TAIL_MAX_LINES, lines.size)
        assertEquals("line-36", lines.first())
        assertEquals("line-99", lines.last())
    }

    @Test
    fun `tail cap truncates multi line segment from its head`() {
        // 单段经回车展开为多行时，余量只保留该段的尾部（尾窗语义取最新）
        val content = "a\nb\rc\nd"
        assertEquals(listOf("d"), terminalTailLines(content, TerminalLineScrubber(), maxLines = 1))
        assertEquals(listOf("c", "d"), terminalTailLines(content, TerminalLineScrubber(), maxLines = 2))
        assertEquals(listOf("b", "c", "d"), terminalTailLines(content, TerminalLineScrubber(), maxLines = 3))
        assertEquals(
            listOf("a", "b", "c", "d"),
            terminalTailLines(content, TerminalLineScrubber(), maxLines = 4)
        )
    }

    @Test
    fun `empty content and non-positive max lines yield empty list`() {
        val scrubber = TerminalLineScrubber()
        assertTrue(terminalTailLines("", scrubber).isEmpty())
        assertTrue(terminalTailLines("x", scrubber, maxLines = 0).isEmpty())
        assertTrue(terminalTailLines("x", scrubber, maxLines = -1).isEmpty())
    }

    // ═══ 行级清洗缓存 ═══

    @Test
    fun `scrubber returns same instance for repeated raw line`() {
        val scrubber = TerminalLineScrubber()
        val first = scrubber.scrub("some output line")
        val second = scrubber.scrub("some output line")
        // 同实例 = 未变行零正则零分配（渲染端内容相等即跳过重建）
        assertSame(first, second)
    }

    @Test
    fun `scrubber returns raw string itself when no escapes`() {
        val scrubber = TerminalLineScrubber()
        val raw = "plain line without any escape"
        val rendered = scrubber.scrub(raw)
        assertEquals(listOf(raw), rendered)
        assertSame(raw, rendered[0])
    }

    @Test
    fun `scrubber strips csi and osc per line`() {
        val scrubber = TerminalLineScrubber()
        assertEquals(listOf("green"), scrubber.scrub("\u001B[32mgreen\u001B[0m"))
        assertEquals(listOf("cmd"), scrubber.scrub("\u001B]0;title\u0007cmd"))
        assertEquals(listOf("10%", "20%"), scrubber.scrub("10%\r20%"))
    }

    @Test
    fun `scrubber cache is bounded and rebuilds after overflow`() {
        val scrubber = TerminalLineScrubber()
        val first = scrubber.scrub("anchor-line")
        // 灌满超过上限的互异键（裁剪告示行的计数变体同款形态）→ 缓存清空
        for (i in 0..TERMINAL_SCRUB_CACHE_LIMIT) {
            scrubber.scrub("filler-$i")
        }
        val recomputed = scrubber.scrub("anchor-line")
        assertEquals(first, recomputed)
        // 旧实例已被清空重算（防无界增长）
        assertNotSame(first, recomputed)
        // 清空后重建照常缓存
        assertSame(recomputed, scrubber.scrub("anchor-line"))
    }

    @Test
    fun `clip notice line passes through as a normal line`() {
        val content = "[... 999 字符已滚出（仅保留最新尾窗） ...]\nline-1\nline-2"
        val lines = terminalTailLines(content, TerminalLineScrubber())
        assertEquals(3, lines.size)
        assertTrue(lines[0].startsWith("[... 999"))
    }

    @Test
    fun `blank only tail keeps placeholder semantics observable`() {
        // 全空行（纯转义输出）→ 渲染层以 none isNotBlank 判占位文案
        val lines = terminalTailLines("\u001B[31m\u001B[0m", TerminalLineScrubber())
        assertFalse(lines.isEmpty())
        assertTrue(lines.none { it.isNotBlank() })
    }
}
