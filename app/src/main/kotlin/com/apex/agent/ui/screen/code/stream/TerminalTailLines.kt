package com.apex.agent.ui.screen.code.stream

/**
 * # Terminal Tail Lines — 内联终端面板尾窗的按行渲染派生（Issue #865）
 *
 * ## 问题
 *
 * [CodeTerminalPanel] 旧实现用单 Text 承载 16KB 尾窗：每个输出脉冲
 * （[TerminalPulseBuffer] 120ms / 8 行 / 4KB 窗口）对全文重扫 ANSI
 * 正则 + MultiParagraph 全量重建（O(16K chars)），LaunchedEffect 又以
 * 清洗串为键——每拍新实例即每拍重启协程。
 *
 * ## 方案（纯 Kotlin，JVM 可测）
 *
 * - **按行渲染**：尾窗拆成行列表（默认末 64 行——168dp 视口约 10 行
 *   可见，64 行是回看滚动余量），每行独立 Text（等宽字体）；未变行
 *   文本内容相等（缓存命中时甚至同实例）→ Text 跳过重建，每拍只有
 *   末尾变动的一两行重排。
 * - **行级清洗缓存**（[TerminalLineScrubber]）：行原文为键缓存清洗
 *   产物，命中即零正则；缓存有上限（裁剪告示行的计数每拍变体，防
 *   无界增长），超限清空后随尾窗重填。
 * - **尾段逆向扫描**：从尾部按需取行，只为需要的行分配子串，不为
 *   全部 ~400 行做整串 split。
 *
 * ## 与全文清洗的口径
 *
 * 行清洗沿用 [stripTerminalAnsi] 同一正则 + 回车归一（CRLF 与孤立 CR
 * 都归 LF，进度条覆写展开为多行），逐行执行与全文执行在「转义序列
 * 不跨行」时逐字节等价（CRLF 被分段切开的场景已由段尾摘除还原）；
 * 跨行 OSC（标题序列理论上可含换行，实际终端实现原子发射不含）
 * 会退化为可见残迹——合成输入之外的实测输出中不可见。
 */

/** 尾窗保留行数（168dp 视口约 10 行可见，64 行 = 视口 6 倍回看余量）。 */
internal const val TERMINAL_TAIL_MAX_LINES = 64

/** 行清洗缓存条目上限（超出即清空重建；防裁剪告示行等变体行无界累积）。 */
internal const val TERMINAL_SCRUB_CACHE_LIMIT = 512

/**
 * 行级 ANSI 清洗缓存（键 = 行原文，值 = 清洗后行组）。
 * 相同原文返回同一 List 实例——渲染端 Text 按内容相等跳过重建，
 * String 内容相等比较走身份快路径，未变行全程零分配零正则。
 */
internal class TerminalLineScrubber {
    private val cache = HashMap<String, List<String>>()

    /**
     * 清洗一行：剥 ANSI（CSI / OSC）+ 回车归一（[stripTerminalAnsi] 内
     * 已含 CRLF 与孤立 CR → LF），再按换行展开（一行原文可产出多行
     * 渲染行——进度条覆写的常见形态）。无转义无回车的行返回原文自身
     * （正则无命中时 replace 返回原实例，零分配）。
     */
    fun scrub(raw: String): List<String> {
        cache[raw]?.let { return it }
        val rendered = stripTerminalAnsi(raw).split('\n')
        if (cache.size >= TERMINAL_SCRUB_CACHE_LIMIT) cache.clear()
        cache[raw] = rendered
        return rendered
    }
}

/**
 * 尾窗行列表（清洗后的末 [maxLines] 行）：从尾部逆向扫描，只为需要的
 * 行分配子串；[scrubber] 由调用方 remember 持有（跨脉冲复用缓存）。
 *
 * 空行段（连续换行 / 尾随换行）保留为空串占位（行高与旧整段渲染一致）；
 * [content] 为空返回空列表（渲染层回落占位文案）。
 */
internal fun terminalTailLines(
    content: String,
    scrubber: TerminalLineScrubber,
    maxLines: Int = TERMINAL_TAIL_MAX_LINES
): List<String> {
    if (content.isEmpty() || maxLines <= 0) return emptyList()
    val out = ArrayList<String>(maxLines.coerceAtMost(OUT_CAPACITY))
    var end = content.length
    var headReached = false
    while (!headReached && out.size < maxLines) {
        val newline = content.lastIndexOf('\n', startIndex = end - 1)
        val start = newline + 1
        if (start < end) {
            var segmentEnd = end
            // 段尾 \r 紧跟换行定界符 = CRLF 被分段切开——先摘除这一个 \r
            //（等价于全文清洗的 CRLF → LF 归一），段内其余孤立 \r 由 scrub 展开
            if (segmentEnd > start && end < content.length && content[segmentEnd - 1] == '\r') {
                segmentEnd--
            }
            appendRenderedTail(out, scrubber.scrub(content.substring(start, segmentEnd)), maxLines)
        } else {
            // 空段（newline 紧贴段尾 = 连续换行 / 尾随换行）
            out.add("")
        }
        when {
            // 首段之前再无换行：[0, end) 已并入，收尾
            newline < 0 -> headReached = true
            // 换行在第 0 位：其前的空段也是一个渲染行（仍有余量才保留）
            newline == 0 -> {
                if (out.size < maxLines) out.add("")
                headReached = true
            }
            else -> end = newline
        }
    }
    out.reverse()
    return out
}

/**
 * 一段清洗产物（回车展开可多行）从尾部取余量行并入（逆向扫描中，
 * 行内也按尾序压栈，最终整体 reverse 后恢复正序）。
 */
private fun appendRenderedTail(
    out: MutableList<String>,
    rendered: List<String>,
    maxLines: Int
) {
    if (out.size >= maxLines) return
    val room = maxLines - out.size
    val from = (rendered.size - room).coerceAtLeast(0)
    var i = rendered.size - 1
    while (i >= from) {
        out.add(rendered[i])
        i--
    }
}

/** 逆向累积的初始容量（尾窗常态十几行，64 行封顶）。 */
private const val OUT_CAPACITY = 16

/**
 * ANSI 转义序列清洗（与 AgentChatOutputCards.stripAnsi 同规则 + OSC 扩展）：
 * CSI（`\u001B[...` 字母结尾）与 OSC（`\u001B]0;title\u0007` / ST 结尾），
 * 以及进度条残留的 `\r`（保留 `\n` 语义）。
 */
internal fun stripTerminalAnsi(text: String): String =
    ANSI_ESCAPE_REGEX.replace(text, "").replace("\r\n", "\n").replace("\r", "\n")

private val ANSI_ESCAPE_REGEX =
    Regex("\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\))")
